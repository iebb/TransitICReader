"""Offline fixtures for the one-off iOS release gates."""

import copy
import hashlib
import io
import json
import os
from pathlib import Path
import tempfile
import unittest
from unittest.mock import Mock, patch
from urllib.parse import parse_qs, urlsplit

from tools.release import ios_release_4990 as release
from tools.release.app_store import ReleaseError

ROOT = Path(__file__).resolve().parents[2]
SHA = "b" * 40
RUN = {"id": 4990, "head_sha": SHA, "head_branch": release.BRANCH,
       "event": "workflow_dispatch", "run_attempt": 1}
PAYLOAD = {"total_count": 1, "workflow_runs": [RUN]}
TRAIN = {"type": "preReleaseVersions", "id": "train", "attributes": {"platform": "IOS", "version": "2.8.0"}}
APP = {"type": "apps", "id": "1234", "attributes": {"bundleId": "ad.neko.cardbal"}}


class DispatchTests(unittest.TestCase):
    def test_refuses_prior_or_unexpected_dispatch(self):
        release.verify_workflow_runs(PAYLOAD, "4990", SHA)
        for patch_data in ({"total_count": 0}, {"total_count": 2}, {"total_count": True}, {"workflow_runs": []},
                           {"workflow_runs": [RUN, RUN]}):
            with self.subTest(patch=patch_data), self.assertRaises(ReleaseError):
                release.verify_workflow_runs(PAYLOAD | patch_data, "4990", SHA)
        for patch_data in ({"id": 4991}, {"head_branch": "master"}, {"head_sha": "c" * 40},
                           {"event": "push"}, {"run_attempt": 2}):
            with self.subTest(patch=patch_data), self.assertRaises(ReleaseError):
                release.verify_workflow_runs(PAYLOAD | {"workflow_runs": [RUN | patch_data]}, "4990", SHA)

    def test_read_only_history_lookup_includes_other_shas(self):
        env = {"GITHUB_REPOSITORY": "nobody/cardbal", "GITHUB_SHA": SHA, "GITHUB_RUN_ID": "4990",
               "GITHUB_REF": f"refs/heads/{release.BRANCH}", "GITHUB_EVENT_NAME": "workflow_dispatch",
               "GITHUB_RUN_ATTEMPT": "1", "GITHUB_TOKEN": "mock-token"}
        opener = Mock()
        opener.open.return_value = io.BytesIO(json.dumps(PAYLOAD).encode())
        with patch.object(release, "build_opener", return_value=opener):
            release.require_sole_dispatch(env)
            req = opener.open.call_args.args[0]
            url = urlsplit(req.full_url)
            self.assertEqual((url.scheme, url.netloc, url.path), (
                "https", "api.github.com", "/repos/nobody/cardbal/actions/workflows/testflight.yml/runs"))
            self.assertEqual(parse_qs(url.query), {"branch": [release.BRANCH], "event": ["workflow_dispatch"], "per_page": ["2"]})
            self.assertEqual(req.get_method(), "GET")
            self.assertEqual(req.get_header("Authorization"), "Bearer mock-token")
            opener.open.side_effect = OSError("do not reveal raw transport details")
            with self.assertRaisesRegex(ReleaseError, "could not verify branch dispatch history"):
                release.require_sole_dispatch(env)


class AppStoreTests(unittest.TestCase):
    def api(self, trains=(), builds=(), app=APP):
        api = Mock()
        api.request.return_value = {"data": app}
        api.collection.side_effect = [(list(trains), []), (list(builds), [])]
        return api

    def test_no_train_or_empty_train_passes(self):
        for trains in ([], [TRAIN]):
            api = self.api(trains)
            release.require_empty_ios_train(api, "1234")
            api.request.assert_called_once_with("GET", "/v1/apps/1234", params={"fields[apps]": "bundleId"})
            args, _ = api.collection.call_args_list[0]
            self.assertEqual(args[0], "/v1/preReleaseVersions")
            self.assertEqual((args[1]["filter[app]"], args[1]["filter[platform]"], args[1]["filter[version]"]),
                             ("1234", "IOS", "2.8.0"))
            if trains:
                api.collection.assert_called_with("/v1/preReleaseVersions/train/builds", {"limit": 200})

    def test_wrong_app_train_or_existing_build_fails(self):
        wrong_bundle = copy.deepcopy(APP)
        wrong_bundle["attributes"]["bundleId"] = "ad.neko.other"
        for app in (wrong_bundle, APP | {"id": "456"}):
            with self.assertRaisesRegex(ReleaseError, "does not match CardBal"):
                release.require_empty_ios_train(self.api(app=app), "1234")
        wrong_train = TRAIN | {"attributes": {"platform": "MAC_OS", "version": "2.8.0"}}
        for trains in ([wrong_train], [TRAIN, TRAIN]):
            with self.assertRaises(ReleaseError):
                release.require_empty_ios_train(self.api(trains), "1234")
        with self.assertRaisesRegex(ReleaseError, "already has a TestFlight build"):
            release.require_empty_ios_train(self.api([TRAIN], [{"id": "any-build"}]), "1234")


class DigestTests(unittest.TestCase):
    def test_exact_match_and_regular_file_required(self):
        with tempfile.TemporaryDirectory() as tmp:
            dir = Path(tmp).resolve()
            payload = b"mock IPA"
            digest = hashlib.sha256(payload).hexdigest()
            ipa = dir / "CardBal.ipa"
            ipa.write_bytes(payload)
            self.assertEqual(release.ipa_digest(ipa), digest)
            release.verify_ipa(digest, ipa)
            ipa.write_bytes(b"edited after first hash")
            for expected in (digest, "", digest.upper()):
                with self.assertRaises(ReleaseError):
                    release.verify_ipa(expected, ipa)
            ipa.write_bytes(b"")
            with self.assertRaisesRegex(ReleaseError, "nonempty regular file"):
                release.ipa_digest(ipa)
            ipa.unlink()
            ipa.symlink_to(dir / "missing")
            with self.assertRaises(OSError):
                release.ipa_digest(ipa)
            ipa.unlink()
            os.mkfifo(ipa)
            with self.assertRaisesRegex(ReleaseError, "nonempty regular file"):
                release.ipa_digest(ipa)


class WorkflowContract(unittest.TestCase):
    def test_two_scoped_checks_and_digest_before_single_upload(self):
        workflow = (ROOT / ".github/workflows/testflight.yml").read_text()
        self.assertIn("actions: read", workflow)
        self.assertIn("contents: read", workflow)
        self.assertIn("group: cardbal-stores", workflow)
        dispatch = "python3 -m tools.release.ios_release_4990 dispatch"
        self.assertEqual(workflow.count(dispatch), 2)
        self.assertEqual(workflow.count("GITHUB_TOKEN: ${{ github.token }}"), 2)
        command = "python3 -m tools.release.testflight --ipa"
        self.assertEqual(workflow.count(command), 1)
        sequence = (dispatch, "ASC_PRIVATE_KEY:", "python3 -m tools.release.ios_release_4990 asc",
                    "python3 -m tools.release.ios_build_number --version 2.8.0", "bash tools/release/ios_archive.sh",
                    "python3 -m tools.release.ios_release_4990 digest", "name: Recheck sole dispatch",
                    "name: Upload the audited IPA once", "python3 -m tools.release.ios_release_4990 verify-ipa", command)
        offsets = [workflow.index(item) for item in sequence]
        self.assertEqual(offsets, sorted(offsets))
        upload = workflow.split("name: Upload the audited IPA once", 1)[1]
        self.assertNotIn("GITHUB_TOKEN", upload)
        self.assertNotIn("actions/upload-artifact", workflow)
