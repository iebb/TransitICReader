"""One-off CardBal store-listing change 5608: read every Play listing, or replace only
the fullDescription of selected languages after checking each current text's SHA-256.

`read` inspects one temporary edit and always deletes it (never commits).
`apply` patches only fullDescription, verifies that no other listing field or
language changed, validates, and commits. Credentials are never printed.
"""

from __future__ import annotations

import argparse
import difflib
import hashlib
import json
from pathlib import Path
import re
import sys
from typing import Any
import unicodedata
from urllib.parse import quote

from android.tools.play_release import LANGUAGE_TAG, PlayRelease, ReleaseError, authorized_session

MAX_FULL_DESCRIPTION = 4000
FIELDS = ("title", "shortDescription", "fullDescription")
# Compared to prove it is untouched, but not reported.
CHECKED = FIELDS + ("video",)
SHA256 = re.compile(r"[0-9a-f]{64}")


def sha256(text: str) -> str:
    return hashlib.sha256(text.encode("utf-8")).hexdigest()


def listing(payload: Any, language: str | None = None) -> dict[str, str]:
    """The public listing text fields of one Play Listing resource."""
    if not isinstance(payload, dict):
        raise ReleaseError("Play returned malformed listing data.")
    tag = payload.get("language")
    if not isinstance(tag, str) or not LANGUAGE_TAG.fullmatch(tag) or (language is not None and tag != language):
        raise ReleaseError("Play returned a listing with an unexpected language.")
    result = {"language": tag}
    for field in CHECKED:
        value = payload.get(field, "")
        if not isinstance(value, str):
            raise ReleaseError(f"Play returned a malformed {field} for {tag}.")
        result[field] = value
    return result


def all_listings(client: PlayRelease, url: str) -> dict[str, dict[str, str]]:
    payload = client.request("GET", f"{url}/listings", operation="read listings")
    rows = payload.get("listings", [])
    if not isinstance(rows, list):
        raise ReleaseError("Play returned malformed listing data.")
    result: dict[str, dict[str, str]] = {}
    for row in rows:
        item = listing(row)
        if item["language"] in result:
            raise ReleaseError("Play returned a language twice.")
        result[item["language"]] = item
    return result


def read_changes(path: Path) -> dict[str, dict[str, str]]:
    """Validate the change file before any credentials are loaded."""
    def unique(pairs: list[tuple[str, Any]]) -> dict[str, Any]:
        result = dict(pairs)
        if len(result) != len(pairs):
            raise ReleaseError("the listing change file repeats a key")
        return result

    try:
        value = json.loads(path.read_text(encoding="utf-8"), object_pairs_hook=unique)
    except OSError:
        raise ReleaseError("could not read the listing change file") from None
    except ValueError:
        raise ReleaseError("the listing change file must be UTF-8 JSON") from None
    if not isinstance(value, dict) or not value:
        raise ReleaseError("the listing change file must map language tags to changes")
    for language, change in value.items():
        if not LANGUAGE_TAG.fullmatch(language):
            raise ReleaseError("the listing change file has an invalid language tag")
        if not isinstance(change, dict) or set(change) != {"expected_sha256", "fullDescription"}:
            raise ReleaseError(f"{language}: give exactly expected_sha256 and fullDescription")
        if not isinstance(change["expected_sha256"], str) or not SHA256.fullmatch(change["expected_sha256"]):
            raise ReleaseError(f"{language}: expected_sha256 must be 64 lowercase hex digits")
        text = change["fullDescription"]
        if not isinstance(text, str) or not text.strip():
            raise ReleaseError(f"{language}: fullDescription must be nonempty text")
        if len(text) > MAX_FULL_DESCRIPTION:
            raise ReleaseError(f"{language}: fullDescription has {len(text)} characters; the limit is {MAX_FULL_DESCRIPTION}")
        if any(char != "\n" and unicodedata.category(char) in {"Cc", "Cs"} for char in text):
            raise ReleaseError(f"{language}: fullDescription contains control characters")
    return value


def create_edit(client: PlayRelease) -> str:
    try:
        return client.create_edit()
    except Exception:
        # A lost response may mean Play created an edit whose ID we do not have.
        raise ReleaseError("Could not verify edit creation; check for an outstanding edit before retrying.") from None


def delete_edit(client: PlayRelease, url: str) -> None:
    try:
        client.request("DELETE", url, operation="discard listing edit")
    except Exception:
        raise ReleaseError("Could not confirm listing edit cleanup; do not retry automatically.") from None


def read(client: PlayRelease) -> list[dict[str, str]]:
    url = client.edit_url(create_edit(client))
    try:
        rows = all_listings(client, url)
    except ReleaseError as error:
        delete_edit(client, url)
        raise error from None
    except Exception:
        delete_edit(client, url)
        raise ReleaseError("Play listing read failed.") from None
    # Cleanup failure suppresses all results.
    delete_edit(client, url)
    return [{"language": language, **{field: rows[language][field] for field in FIELDS},
             "fullDescriptionSha256": sha256(rows[language]["fullDescription"])} for language in sorted(rows)]


def apply(client: PlayRelease, changes: dict[str, dict[str, str]]) -> dict[str, Any]:
    edit = create_edit(client)
    url = client.edit_url(edit)
    committed = False
    try:
        before = all_listings(client, url)
        # Check every language before changing any.
        for language, change in changes.items():
            current = listing(client.request("GET", f"{url}/listings/{quote(language, safe='')}",
                                             operation=f"read {language} listing"), language)
            if current != before.get(language):
                raise ReleaseError(f"{language}: the listing is missing or inconsistent in this edit")
            actual = sha256(current["fullDescription"])
            if actual != change["expected_sha256"]:
                raise ReleaseError(f"{language}: current fullDescription SHA-256 is {actual}, not the expected "
                                   f"{change['expected_sha256']}; nothing was changed")
            if current["fullDescription"] == change["fullDescription"]:
                raise ReleaseError(f"{language}: the new fullDescription equals the current one")
        for language, change in changes.items():
            patched = listing(client.request("PATCH", f"{url}/listings/{quote(language, safe='')}",
                                             operation=f"update {language} full description",
                                             json={"fullDescription": change["fullDescription"]}), language)
            if patched != {**before[language], "fullDescription": change["fullDescription"]}:
                raise ReleaseError(f"{language}: Play did not confirm only the full description changed")
        after = all_listings(client, url)
        expected = {language: ({**row, "fullDescription": changes[language]["fullDescription"]}
                               if language in changes else row) for language, row in before.items()}
        if after != expected:
            raise ReleaseError("the edit's listings differ from the intended change; nothing was committed")
        client.request("POST", f"{url}:validate", operation="validate edit")
        try:
            client.commit(edit)
        except ReleaseError as error:
            raise ReleaseError(f"{error}. The commit failed or is unconfirmed; check Play Console before retrying.") from None
        committed = True
    except ReleaseError:
        if not committed:
            try:
                delete_edit(client, url)
            except ReleaseError as cleanup:
                print(f"Error: {cleanup}", file=sys.stderr)
        raise
    except Exception:
        delete_edit(client, url)
        raise ReleaseError("Play listing update failed; the edit was discarded.") from None
    return {"committed": True, "untouchedLanguages": sorted(set(before) - set(changes)), "changes": [
        {"language": language,
         "beforeSha256": sha256(before[language]["fullDescription"]),
         "afterSha256": sha256(after[language]["fullDescription"]),
         "beforeLength": len(before[language]["fullDescription"]),
         "afterLength": len(after[language]["fullDescription"]),
         "diff": "".join(difflib.unified_diff(
             before[language]["fullDescription"].splitlines(keepends=True),
             after[language]["fullDescription"].splitlines(keepends=True),
             f"{language}/before", f"{language}/after"))}
        for language in changes]}


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    sub = parser.add_subparsers(dest="mode", required=True)
    sub.add_parser("read", help="print every language's listing text; the edit is deleted")
    change = sub.add_parser("apply", help="replace fullDescription of the languages in --file and commit")
    change.add_argument("--file", required=True, type=Path)
    for command in sub.choices.values():
        command.add_argument("--out", type=Path, help="also write the JSON result here")
    args = parser.parse_args(argv)
    try:
        changes = read_changes(args.file) if args.mode == "apply" else None
        # No automatic request replay after a 401, including the create POST.
        session = authorized_session(None, max_refresh_attempts=0)
        try:
            client = PlayRelease(session)
            result: Any = read(client) if changes is None else apply(client, changes)
        finally:
            session.close()
    except ReleaseError as error:
        print(f"Error: {error}", file=sys.stderr)
        return 1
    except Exception:
        print("Error: Play listing diagnostic failed.", file=sys.stderr)
        return 1
    encoded = json.dumps(result, indent=2, ensure_ascii=False) + "\n"
    if args.out:
        args.out.parent.mkdir(parents=True, exist_ok=True)
        args.out.write_text(encoded, encoding="utf-8")
    if changes is not None:
        for row in result["changes"]:
            print(f"{row['language']}: {row['beforeLength']} -> {row['afterLength']} characters, "
                  f"sha256 {row['beforeSha256']} -> {row['afterSha256']}")
            print(row["diff"])
        print(f"Untouched languages: {', '.join(result['untouchedLanguages']) or 'none'}")
    print(encoded, end="")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
