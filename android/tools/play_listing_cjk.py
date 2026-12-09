"""One-off CardBal store-listing change (task af8ad184): read every Play listing, or add
new-language listings (title, short and full description) in one edit while proving
that every existing listing is exactly as expected and stays byte-for-byte unchanged.

`read` inspects one temporary edit and always deletes it (never commits).
`apply` checks the current listings against the payload's SHA-256s, PUTs only the new
languages, verifies the edit's listings, validates, and commits. It never touches
tracks, releases or graphics. Credentials are never printed.
"""

from __future__ import annotations

import argparse
import hashlib
import json
from pathlib import Path
import re
import sys
from typing import Any
import unicodedata
from urllib.parse import quote

from android.tools.play_release import LANGUAGE_TAG, PlayRelease, ReleaseError, authorized_session

# Play's limits, in Unicode characters.
LIMITS = {"title": 30, "shortDescription": 80, "fullDescription": 4000}
FIELDS = tuple(LIMITS)
# Compared to prove it is untouched, but not reported.
CHECKED = FIELDS + ("video",)
DIGESTS = {f"{field}Sha256": field for field in FIELDS}
SHA256 = re.compile(r"[0-9a-f]{64}")


def sha256(text: str) -> str:
    return hashlib.sha256(text.encode("utf-8")).hexdigest()


def digests(row: dict[str, str]) -> dict[str, str]:
    return {key: sha256(row[field]) for key, field in DIGESTS.items()}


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


def check_text(language: str, field: str, text: Any) -> None:
    if not isinstance(text, str) or not text.strip():
        raise ReleaseError(f"{language}: {field} must be nonempty text")
    if len(text) > LIMITS[field]:
        raise ReleaseError(f"{language}: {field} has {len(text)} characters; the limit is {LIMITS[field]}")
    if text != text.strip():
        raise ReleaseError(f"{language}: {field} has leading or trailing whitespace")
    allowed = {"\n"} if field == "fullDescription" else set()
    if any(char not in allowed and unicodedata.category(char) in {"Cc", "Cs"} for char in text):
        raise ReleaseError(f"{language}: {field} contains control characters or line breaks")


def read_payload(path: Path) -> dict[str, dict[str, dict[str, str]]]:
    """Validate the payload file before any credentials are loaded."""
    def unique(pairs: list[tuple[str, Any]]) -> dict[str, Any]:
        result = dict(pairs)
        if len(result) != len(pairs):
            raise ReleaseError("the listing payload repeats a key")
        return result

    try:
        value = json.loads(path.read_text(encoding="utf-8"), object_pairs_hook=unique)
    except OSError:
        raise ReleaseError("could not read the listing payload") from None
    except ValueError:
        raise ReleaseError("the listing payload must be UTF-8 JSON") from None
    if not isinstance(value, dict) or set(value) != {"expectedCurrent", "add"}:
        raise ReleaseError("the listing payload must have exactly expectedCurrent and add")
    current, add = value["expectedCurrent"], value["add"]
    if not isinstance(current, dict) or not current or not isinstance(add, dict) or not add:
        raise ReleaseError("expectedCurrent and add must map language tags to objects")
    for language, expected in current.items():
        if not LANGUAGE_TAG.fullmatch(language):
            raise ReleaseError("expectedCurrent has an invalid language tag")
        if not isinstance(expected, dict) or set(expected) != set(DIGESTS):
            raise ReleaseError(f"{language}: give exactly {', '.join(DIGESTS)}")
        if not all(isinstance(digest, str) and SHA256.fullmatch(digest) for digest in expected.values()):
            raise ReleaseError(f"{language}: SHA-256 values must be 64 lowercase hex digits")
    for language, texts in add.items():
        if not LANGUAGE_TAG.fullmatch(language):
            raise ReleaseError("add has an invalid language tag")
        if language in current:
            raise ReleaseError(f"{language}: a language cannot be both expected and added")
        if not isinstance(texts, dict) or set(texts) != set(FIELDS):
            raise ReleaseError(f"{language}: give exactly {', '.join(FIELDS)}")
        for field in FIELDS:
            check_text(language, field, texts[field])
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


def report(row: dict[str, str]) -> dict[str, Any]:
    return {"language": row["language"], **{field: row[field] for field in FIELDS}, **digests(row),
            **{f"{field}Length": len(row[field]) for field in FIELDS}}


def read(client: PlayRelease) -> list[dict[str, Any]]:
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
    return [report(rows[language]) for language in sorted(rows)]


def check_current(rows: dict[str, dict[str, str]], expected: dict[str, dict[str, str]], when: str) -> None:
    if set(rows) != set(expected):
        raise ReleaseError(f"{when}: Play has listings for {', '.join(sorted(rows)) or 'no language'}, "
                           f"not exactly {', '.join(sorted(expected))}; nothing was committed")
    for language, digest in expected.items():
        actual = digests(rows[language])
        if actual != digest:
            changed = ", ".join(key for key in DIGESTS if actual[key] != digest[key])
            raise ReleaseError(f"{when}: {language} {changed} differs from the expected SHA-256; nothing was committed")


def apply(client: PlayRelease, payload: dict[str, dict[str, dict[str, str]]]) -> dict[str, Any]:
    expected, add = payload["expectedCurrent"], payload["add"]
    edit = create_edit(client)
    url = client.edit_url(edit)
    committed = False
    try:
        before = all_listings(client, url)
        # The added languages must not exist yet, and every existing listing must match.
        check_current(before, expected, "before")
        new = {language: {"language": language, **{field: texts[field] for field in FIELDS}, "video": ""}
               for language, texts in add.items()}
        for language, row in new.items():
            body = {"language": language, **{field: row[field] for field in FIELDS}}
            put = listing(client.request("PUT", f"{url}/listings/{quote(language, safe='')}",
                                         operation=f"add {language} listing", json=body), language)
            if put != row:
                raise ReleaseError(f"{language}: Play did not confirm the listing exactly as sent")
        after = all_listings(client, url)
        # Existing listings (en-US) must be byte-for-byte unchanged before the commit.
        check_current({language: after[language] for language in expected if language in after},
                      expected, "after")
        if after != {**before, **new}:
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
    return {"committed": True,
            "unchanged": [{"language": language, **digests(after[language])} for language in sorted(expected)],
            "added": [{"language": language, **digests(after[language]),
                       **{f"{field}Length": len(after[language][field]) for field in FIELDS}}
                      for language in add]}


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    sub = parser.add_subparsers(dest="mode", required=True)
    sub.add_parser("read", help="print every language's listing text and SHA-256s; the edit is deleted")
    change = sub.add_parser("apply", help="add the listings in --file in one edit and commit")
    change.add_argument("--file", required=True, type=Path)
    for command in sub.choices.values():
        command.add_argument("--out", type=Path, help="also write the JSON result here")
    args = parser.parse_args(argv)
    try:
        payload = read_payload(args.file) if args.mode == "apply" else None
        # No automatic request replay after a 401, including the create POST.
        session = authorized_session(None, max_refresh_attempts=0)
        try:
            client = PlayRelease(session)
            result: Any = read(client) if payload is None else apply(client, payload)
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
    print(encoded, end="")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
