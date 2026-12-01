"""One-off CardBal track diagnostic: inspect one temporary Play edit; never commit it."""

from __future__ import annotations

import json
import sys
from typing import Any

from android.tools.play_release import PlayRelease, ReleaseError, authorized_session, version_code

TARGET = "3637929"
TRACKS = ("internal", "production")
STATUSES = ("draft", "inProgress", "halted", "completed")


def summarize(track: str, payload: dict[str, Any]) -> dict[str, Any]:
    releases = payload.get("releases", [])
    if payload.get("track") != track or not isinstance(releases, list):
        raise ReleaseError("Unexpected track data.")
    rows = []
    for release in releases:
        if not isinstance(release, dict):
            raise ReleaseError("Unexpected release data.")
        codes, status = release.get("versionCodes"), release.get("status")
        if not isinstance(codes, list) or status not in STATUSES:
            raise ReleaseError("Unexpected release data.")
        rows.append({"versionCodes": [str(version_code(code)) for code in codes], "status": status})
    return {"releases": rows, "contains3637929": any(TARGET in row["versionCodes"] for row in rows)}


def inspect(client: PlayRelease) -> dict[str, Any]:
    try:
        edit = client.create_edit()
    except Exception:
        # A lost response may mean Play created an edit whose ID we do not have.
        raise ReleaseError("Could not verify edit creation; check for an outstanding edit before retrying.") from None
    url = client.edit_url(edit)
    try:
        result = {}
        for track in TRACKS:
            payload = client.request("GET", f"{url}/tracks/{track}", operation="read track")
            result[track] = summarize(track, payload)
        return result
    except Exception:
        raise ReleaseError("Play track inspection failed.") from None
    finally:
        # Unlike PlayRelease.discard, cleanup failure must suppress all results.
        try:
            client.request("DELETE", url, operation="discard diagnostic edit")
        except Exception:
            raise ReleaseError("Could not confirm diagnostic edit cleanup; do not retry automatically.") from None


def main() -> int:
    try:
        # No automatic request replay after a 401, including the create POST.
        session = authorized_session(None, max_refresh_attempts=0)
        try:
            result = inspect(PlayRelease(session))
        finally:
            session.close()
    except ReleaseError as error:
        # inspect emits only fixed messages; authorized_session errors are sanitized.
        print(f"Error: {error}", file=sys.stderr)
        return 1
    except Exception:
        print("Error: Play track diagnostic failed.", file=sys.stderr)
        return 1
    print(json.dumps(result, indent=2))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
