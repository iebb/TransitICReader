import contextlib
import hashlib
import io
import json
from pathlib import Path
import tempfile
import unittest
from unittest import mock

from android.tools import play_listing_5608 as listing
from test_play_release import Response, Session


EDITS = "https://androidpublisher.googleapis.com/androidpublisher/v3/applications/ad.neko.cardbal.android/edits"
OWN = EDITS + "/test-edit"
CREATE = ("POST", EDITS)
LISTINGS = ("GET", OWN + "/listings")
CLEANUP = ("DELETE", OWN)
VALIDATE = ("POST", OWN + ":validate")
COMMIT = ("POST", OWN + ":commit")


def one(language):
    return ("GET", f"{OWN}/listings/{language}")


def patch(language):
    return ("PATCH", f"{OWN}/listings/{language}")


def sha(text):
    return hashlib.sha256(text.encode("utf-8")).hexdigest()


EN = {"language": "en-US", "title": "CardBal", "shortDescription": "Transit card balances",
      "fullDescription": "Read cards.\n• Transit Atlas map\n• History", "video": "https://youtu.be/x"}
JA = {"language": "ja-JP", "title": "CardBal", "shortDescription": "残高",
      "fullDescription": "カードを読む。\n• 交通アトラス\n• 履歴"}
ZH = {"language": "zh-TW", "title": "CardBal", "shortDescription": "餘額", "fullDescription": "讀卡。"}
NEW_EN = "Read cards.\n• History"
NEW_JA = "カードを読む。\n• 履歴"
CHANGES = {"en-US": {"expected_sha256": sha(EN["fullDescription"]), "fullDescription": NEW_EN},
           "ja-JP": {"expected_sha256": sha(JA["fullDescription"]), "fullDescription": NEW_JA}}


def listings(*rows):
    return Response({"kind": "androidpublisher#listingsListResponse", "listings": [dict(row) for row in rows]})


def created():
    return Response({"id": "test-edit"})


class PlayListing5608Tests(unittest.TestCase):
    def run_main(self, argv, session, expected_calls, expected_status):
        stdout, stderr = io.StringIO(), io.StringIO()
        with mock.patch.object(listing, "authorized_session", return_value=session) as auth, \
                contextlib.redirect_stdout(stdout), contextlib.redirect_stderr(stderr):
            self.assertEqual(listing.main(argv), expected_status)
        auth.assert_called_once_with(None, max_refresh_attempts=0)
        self.assertTrue(session.closed)
        self.assertEqual(session.responses, [])
        self.assertEqual([(call["method"], call["url"]) for call in session.calls], expected_calls)
        for call in session.calls:
            self.assertIs(call["allow_redirects"], False)
        for value in ("Bearer", "private_key", "PRIVATE_LABEL-secret"):
            self.assertNotIn(value, stdout.getvalue() + stderr.getvalue())
        return stdout.getvalue(), stderr.getvalue()

    def change_file(self, folder, changes=CHANGES):
        path = Path(folder) / "changes.json"
        path.write_text(json.dumps(changes, ensure_ascii=False), encoding="utf-8")
        return str(path)

    # read

    def test_read_prints_and_writes_all_languages_and_deletes_the_edit(self):
        session = Session(created(), listings(ZH, EN, JA), Response(status=204))
        with tempfile.TemporaryDirectory() as folder:
            out = Path(folder) / "nested" / "listings.json"
            stdout, stderr = self.run_main(["read", "--out", str(out)], session, [CREATE, LISTINGS, CLEANUP], 0)
            written = json.loads(out.read_text(encoding="utf-8"))
        self.assertEqual(stderr, "")
        self.assertEqual(json.loads(stdout), written)
        self.assertEqual([row["language"] for row in written], ["en-US", "ja-JP", "zh-TW"])
        self.assertEqual(written[0], {"language": "en-US", "title": "CardBal", "shortDescription": "Transit card balances",
                                      "fullDescription": EN["fullDescription"],
                                      "fullDescriptionSha256": sha(EN["fullDescription"])})
        self.assertIn("交通アトラス", stdout)
        self.assertFalse(any(call["method"] in {"PATCH", "PUT"} or ":commit" in call["url"] for call in session.calls))

    def test_read_failure_still_deletes_and_emits_nothing(self):
        for failure in (OSError("Bearer x"), Response({"listings": [{"language": "../x"}]}),
                        Response({"listings": [EN, EN]}), Response({"error": {"status": "DENIED"}}, status=403)):
            with self.subTest(failure=failure):
                session = Session(created(), failure, Response(status=204))
                stdout, stderr = self.run_main(["read"], session, [CREATE, LISTINGS, CLEANUP], 1)
                self.assertEqual(stdout, "")
                self.assertIn("Error:", stderr)

    def test_read_cleanup_failure_suppresses_results(self):
        session = Session(created(), listings(EN), Response({"error": {"status": "NOT_FOUND"}}, status=404))
        stdout, stderr = self.run_main(["read"], session, [CREATE, LISTINGS, CLEANUP], 1)
        self.assertEqual(stdout, "")
        self.assertIn("Could not confirm listing edit cleanup", stderr)

    def test_unknown_edit_is_not_retried_or_cleaned_up(self):
        stdout, stderr = self.run_main(["read"], Session(OSError("Bearer x")), [CREATE], 1)
        self.assertEqual(stdout, "")
        self.assertIn("Could not verify edit creation", stderr)

    # apply

    def apply_session(self, *tail):
        return Session(created(), listings(EN, JA, ZH), Response(dict(EN)), Response(dict(JA)), *tail)

    def test_apply_patches_only_full_description_validates_and_commits(self):
        session = self.apply_session(
            Response({**EN, "fullDescription": NEW_EN}), Response({**JA, "fullDescription": NEW_JA}),
            listings({**EN, "fullDescription": NEW_EN}, {**JA, "fullDescription": NEW_JA}, ZH),
            Response({}), Response({"id": "test-edit"}))
        with tempfile.TemporaryDirectory() as folder:
            out = Path(folder) / "apply.json"
            stdout, stderr = self.run_main(["apply", "--file", self.change_file(folder), "--out", str(out)], session, [
                CREATE, LISTINGS, one("en-US"), one("ja-JP"), patch("en-US"), patch("ja-JP"), LISTINGS, VALIDATE, COMMIT,
            ], 0)
            result = json.loads(out.read_text(encoding="utf-8"))
        self.assertEqual(stderr, "")
        patches = [call for call in session.calls if call["method"] == "PATCH"]
        self.assertEqual([call["json"] for call in patches], [{"fullDescription": NEW_EN}, {"fullDescription": NEW_JA}])
        for call in patches:
            self.assertEqual(set(call) - {"method", "url", "timeout", "allow_redirects"}, {"json"})
        self.assertEqual(session.calls[-1]["params"], {"changesInReviewBehavior": "ERROR_IF_IN_REVIEW"})
        self.assertNotIn("changesNotSentForReview", json.dumps(session.calls[-1], default=str))
        self.assertFalse(any(call["method"] in {"PUT", "DELETE"} for call in session.calls))
        self.assertTrue(result["committed"])
        self.assertEqual(result["untouchedLanguages"], ["zh-TW"])
        self.assertEqual([(row["language"], row["afterSha256"]) for row in result["changes"]],
                         [("en-US", sha(NEW_EN)), ("ja-JP", sha(NEW_JA))])
        self.assertIn("-• Transit Atlas map", result["changes"][0]["diff"])
        self.assertIn("-• Transit Atlas map", stdout)
        self.assertIn("Untouched languages: zh-TW", stdout)

    def test_sha_mismatch_aborts_before_any_patch_and_deletes_the_edit(self):
        changed = {**JA, "fullDescription": JA["fullDescription"] + "!"}
        session = Session(created(), listings(EN, changed, ZH), Response(dict(EN)), Response(changed), Response(status=204))
        with tempfile.TemporaryDirectory() as folder:
            stdout, stderr = self.run_main(["apply", "--file", self.change_file(folder)], session,
                                           [CREATE, LISTINGS, one("en-US"), one("ja-JP"), CLEANUP], 1)
        self.assertEqual(stdout, "")
        self.assertIn("ja-JP: current fullDescription SHA-256 is " + sha(changed["fullDescription"]), stderr)
        self.assertFalse(any(call["method"] == "PATCH" or ":commit" in call["url"] for call in session.calls))

    def test_missing_language_aborts(self):
        session = Session(created(), listings(EN, ZH), Response(dict(EN)), Response(dict(JA)), Response(status=204))
        with tempfile.TemporaryDirectory() as folder:
            _, stderr = self.run_main(["apply", "--file", self.change_file(folder)], session,
                                      [CREATE, LISTINGS, one("en-US"), one("ja-JP"), CLEANUP], 1)
        self.assertIn("ja-JP: the listing is missing", stderr)

    def test_patch_changing_another_field_aborts_without_commit(self):
        session = self.apply_session(Response({**EN, "fullDescription": NEW_EN, "title": "Other"}), Response(status=204))
        with tempfile.TemporaryDirectory() as folder:
            _, stderr = self.run_main(["apply", "--file", self.change_file(folder)], session,
                                      [CREATE, LISTINGS, one("en-US"), one("ja-JP"), patch("en-US"), CLEANUP], 1)
        self.assertIn("en-US: Play did not confirm only the full description changed", stderr)

    def test_untouched_language_change_aborts_without_commit(self):
        session = self.apply_session(
            Response({**EN, "fullDescription": NEW_EN}), Response({**JA, "fullDescription": NEW_JA}),
            listings({**EN, "fullDescription": NEW_EN}, {**JA, "fullDescription": NEW_JA}, {**ZH, "fullDescription": "x"}),
            Response(status=204))
        with tempfile.TemporaryDirectory() as folder:
            _, stderr = self.run_main(["apply", "--file", self.change_file(folder)], session, [
                CREATE, LISTINGS, one("en-US"), one("ja-JP"), patch("en-US"), patch("ja-JP"), LISTINGS, CLEANUP], 1)
        self.assertIn("differ from the intended change", stderr)

    def test_validation_or_commit_failure_deletes_the_edit(self):
        for validate, commit in ((Response({"error": {"status": "INVALID_ARGUMENT"}}, status=400), None),
                                 (Response({}), Response({"error": {"status": "FAILED_PRECONDITION"}}, status=400))):
            with self.subTest(commit=commit is not None):
                tail = [validate] + ([commit] if commit else []) + [Response(status=204)]
                session = self.apply_session(
                    Response({**EN, "fullDescription": NEW_EN}), Response({**JA, "fullDescription": NEW_JA}),
                    listings({**EN, "fullDescription": NEW_EN}, {**JA, "fullDescription": NEW_JA}, ZH), *tail)
                expected = [CREATE, LISTINGS, one("en-US"), one("ja-JP"), patch("en-US"), patch("ja-JP"), LISTINGS,
                            VALIDATE] + ([COMMIT] if commit else []) + [CLEANUP]
                with tempfile.TemporaryDirectory() as folder:
                    stdout, stderr = self.run_main(["apply", "--file", self.change_file(folder)], session, expected, 1)
                self.assertEqual(stdout, "")
                self.assertEqual(sum(":commit" in call["url"] for call in session.calls), 1 if commit else 0)

    def test_invalid_change_files_never_load_credentials(self):
        bad = [
            {},
            {"en_US": CHANGES["en-US"]},
            {"en-US": {"expected_sha256": "ABC", "fullDescription": "x"}},
            {"en-US": {"expected_sha256": sha("x"), "fullDescription": "x" * 4001}},
            {"en-US": {"expected_sha256": sha("x"), "fullDescription": "  "}},
            {"en-US": {"expected_sha256": sha("x"), "fullDescription": "a\tb"}},
            {"en-US": {"expected_sha256": sha("x"), "fullDescription": "x", "title": "Other"}},
        ]
        for changes in bad:
            with self.subTest(changes=changes), tempfile.TemporaryDirectory() as folder:
                stderr = io.StringIO()
                with mock.patch.object(listing, "authorized_session") as auth, contextlib.redirect_stderr(stderr):
                    self.assertEqual(listing.main(["apply", "--file", self.change_file(folder, changes)]), 1)
                auth.assert_not_called()
                self.assertIn("Error:", stderr.getvalue())

    def test_exactly_4000_characters_is_accepted(self):
        with tempfile.TemporaryDirectory() as folder:
            changes = {"en-US": {"expected_sha256": sha("x"), "fullDescription": "x" * 4000}}
            self.assertEqual(listing.read_changes(Path(self.change_file(folder, changes))), changes)


if __name__ == "__main__":
    unittest.main()
