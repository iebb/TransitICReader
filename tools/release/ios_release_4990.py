"""Read-only one-off gates for the isolated CardBal 2.8.0 TestFlight workflow."""

import argparse
import hashlib
import hmac
import json
import os
from pathlib import Path
import re
import stat
import sys
from urllib.parse import urlencode
from urllib.request import Request, build_opener

from tools.release.app_store import NoRedirect, ReleaseError, identifier
from tools.release.ios_build_number import _with_api

BRANCH = "release/ios-2.8.0-4990"
VERSION = "2.8.0"
BUNDLE = "ad.neko.cardbal"
IPA = Path("build/ios/export/CardBal.ipa")


def require(condition, message):
    if not condition:
        raise ReleaseError(message)


def verify_workflow_runs(payload, run_id, sha):
    runs = payload["workflow_runs"]
    require(type(payload["total_count"]) is int and payload["total_count"] == 1
            and isinstance(runs, list) and len(runs) == 1,
            "expected exactly one workflow dispatch in this branch's history.")
    run = runs[0]
    require(type(run["id"]) is int and str(run["id"]) == run_id
            and run["event"] == "workflow_dispatch" and run["head_sha"] == sha
            and run["head_branch"] == BRANCH and type(run["run_attempt"]) is int
            and run["run_attempt"] == 1,
            "branch history does not match this exact fresh workflow run.")


def require_sole_dispatch(environ):
    repo, sha, run_id = (environ[key] for key in ("GITHUB_REPOSITORY", "GITHUB_SHA", "GITHUB_RUN_ID"))
    require(re.fullmatch(r"[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+", repo)
            and re.fullmatch(r"[0-9a-f]{40}", sha) and re.fullmatch(r"[1-9][0-9]*", run_id)
            and environ["GITHUB_REF"] == f"refs/heads/{BRANCH}"
            and environ["GITHUB_EVENT_NAME"] == "workflow_dispatch" and environ["GITHUB_RUN_ATTEMPT"] == "1",
            "invalid GitHub run context.")
    # Do not filter by SHA: an earlier dispatch at any commit consumes this branch.
    query = urlencode({"branch": BRANCH, "event": "workflow_dispatch", "per_page": 2})
    request = Request(f"https://api.github.com/repos/{repo}/actions/workflows/testflight.yml/runs?{query}",
                      headers={"Authorization": f"Bearer {environ['GITHUB_TOKEN']}",
                               "Accept": "application/vnd.github+json", "X-GitHub-Api-Version": "2022-11-28"},
                      method="GET")
    try:
        with build_opener(NoRedirect()).open(request, timeout=20) as result:
            payload = json.load(result)
    except (OSError, ValueError):
        raise ReleaseError("could not verify branch dispatch history; refusing to continue.") from None
    verify_workflow_runs(payload, run_id, sha)


def require_empty_ios_train(api, app_id):
    app = api.request("GET", f"/v1/apps/{identifier(app_id)}", params={"fields[apps]": "bundleId"})["data"]
    require(app["type"] == "apps" and app["id"] == app_id and app["attributes"]["bundleId"] == BUNDLE,
            "configured App Store app does not match CardBal.")
    trains, _ = api.collection("/v1/preReleaseVersions", {
        "filter[app]": app_id, "filter[platform]": "IOS", "filter[version]": VERSION,
        "fields[preReleaseVersions]": "platform,version", "limit": 200,
    })
    require(len(trains) <= 1, "expected at most one exact iOS 2.8.0 TestFlight train.")
    for train in trains:
        require(train["type"] == "preReleaseVersions" and train["attributes"]["platform"] == "IOS"
                and train["attributes"]["version"] == VERSION and isinstance(train["id"], str) and train["id"],
                "unexpected iOS prerelease metadata.")
        builds, _ = api.collection(f"/v1/preReleaseVersions/{identifier(train['id'])}/builds", {"limit": 200})
        require(not builds, "iOS 2.8.0 already has a TestFlight build.")


def ipa_digest(path=IPA):
    require(not any(p.is_symlink() for p in path.parents), "IPA path contains a symbolic link.")
    flags = os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK
    with os.fdopen(os.open(path, flags), "rb") as file:
        info = os.fstat(file.fileno())
        require(stat.S_ISREG(info.st_mode) and info.st_size > 0, "IPA is not a nonempty regular file.")
        digest = hashlib.file_digest(file, "sha256").hexdigest()
        after = path.lstat()
        require(stat.S_ISREG(after.st_mode) and
                (info.st_dev, info.st_ino, info.st_size, info.st_mtime_ns, info.st_ctime_ns) ==
                (after.st_dev, after.st_ino, after.st_size, after.st_mtime_ns, after.st_ctime_ns),
                "IPA changed during checksum calculation.")
    return digest


def verify_ipa(expected, path=IPA):
    require(re.fullmatch(r"[0-9a-f]{64}", expected) and hmac.compare_digest(ipa_digest(path), expected),
            "IPA does not match the recorded audited SHA-256.")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("gate", choices=("dispatch", "asc", "digest", "verify-ipa"))
    gate = parser.parse_args().gate
    try:
        if gate == "dispatch":
            require_sole_dispatch(os.environ)
            print("Single fresh workflow dispatch confirmed for the isolated branch.")
        elif gate == "asc":
            _with_api(os.environ, require_empty_ios_train)
            print("Live App Store Connect check: CardBal iOS 2.8.0 has no TestFlight builds.")
        elif gate == "digest":
            print(ipa_digest())
        else:
            verify_ipa(os.environ["EXPECTED_IPA_SHA256"])
            print("IPA still matches the recorded audited SHA-256.")
    except (ReleaseError, OSError, ValueError, KeyError, TypeError):
        # Never surface response bodies, credential values, or filesystem state.
        print(f"Release denied: {gate} verification did not pass.", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
