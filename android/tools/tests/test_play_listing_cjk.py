import contextlib
import copy
import hashlib
import io
import json
from pathlib import Path
import tempfile
import unittest
from unittest import mock

from android.tools import play_listing_cjk as listing
from test_play_release import Response, Session


EDITS = "https://androidpublisher.googleapis.com/androidpublisher/v3/applications/ad.neko.cardbal.android/edits"
OWN = EDITS + "/test-edit"
CREATE = ("POST", EDITS)
LISTINGS = ("GET", OWN + "/listings")
CLEANUP = ("DELETE", OWN)
VALIDATE = ("POST", OWN + ":validate")
COMMIT = ("POST", OWN + ":commit")
COMMITTED_PAYLOAD = Path(__file__).resolve().parents[1] / "play_listing_cjk.json"


def put(language):
    return ("PUT", f"{OWN}/listings/{language}")


def sha(text):
    return hashlib.sha256(text.encode("utf-8")).hexdigest()


EN = {"language": "en-US", "title": "CardBal: Transit Card Reader", "shortDescription": "Read transit cards",
      "fullDescription": "Read cards.\n\nSEE WHERE YOU'VE BEEN\n• Ride Map", "video": "https://youtu.be/x"}
EN_SHAS = {"titleSha256": sha(EN["title"]), "shortDescriptionSha256": sha(EN["shortDescription"]),
           "fullDescriptionSha256": sha(EN["fullDescription"])}
JA = {"title": "CardBal 交通系ICカードリーダー", "shortDescription": "残高と履歴",
      "fullDescription": "カードを読む。\n\n乗車履歴を確認\n• 乗車マップ"}
KO = {"title": "CardBal 교통카드 리더", "shortDescription": "잔액과 내역", "fullDescription": "카드를 읽어요.\n• 승차 지도"}
PAYLOAD = {"expectedCurrent": {"en-US": EN_SHAS}, "add": {"ja-JP": JA, "ko-KR": KO}}


def row(language, texts):
    return {"language": language, **texts}


def listings(*rows):
    return Response({"kind": "androidpublisher#listingsListResponse", "listings": [dict(item) for item in rows]})


def created():
    return Response({"id": "test-edit"})


class PlayListingCjkTests(unittest.TestCase):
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

    def payload_file(self, folder, payload=PAYLOAD):
        path = Path(folder) / "payload.json"
        path.write_text(json.dumps(payload, ensure_ascii=False), encoding="utf-8")
        return str(path)

    # read

    def test_read_prints_and_writes_all_languages_with_sha256s_and_deletes_the_edit(self):
        session = Session(created(), listings(row("ja-JP", JA), EN), Response(status=204))
        with tempfile.TemporaryDirectory() as folder:
            out = Path(folder) / "nested" / "listings.json"
            stdout, stderr = self.run_main(["read", "--out", str(out)], session, [CREATE, LISTINGS, CLEANUP], 0)
            written = json.loads(out.read_text(encoding="utf-8"))
        self.assertEqual(stderr, "")
        self.assertEqual(json.loads(stdout), written)
        self.assertEqual([item["language"] for item in written], ["en-US", "ja-JP"])
        self.assertEqual(written[0], {"language": "en-US", "title": EN["title"], "shortDescription": EN["shortDescription"],
                                      "fullDescription": EN["fullDescription"], **EN_SHAS,
                                      "titleLength": len(EN["title"]), "shortDescriptionLength": len(EN["shortDescription"]),
                                      "fullDescriptionLength": len(EN["fullDescription"])})
        self.assertEqual(written[1]["titleLength"], 20)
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

    def new_rows(self):
        return {"ja-JP": {**row("ja-JP", JA), "video": ""}, "ko-KR": {**row("ko-KR", KO), "video": ""}}

    def test_apply_puts_only_new_languages_in_one_edit_validates_and_commits(self):
        new = self.new_rows()
        session = Session(created(), listings(EN), Response(new["ja-JP"]), Response(new["ko-KR"]),
                          listings(EN, new["ja-JP"], new["ko-KR"]), Response({}), Response({"id": "test-edit"}))
        with tempfile.TemporaryDirectory() as folder:
            out = Path(folder) / "apply.json"
            stdout, stderr = self.run_main(["apply", "--file", self.payload_file(folder), "--out", str(out)], session, [
                CREATE, LISTINGS, put("ja-JP"), put("ko-KR"), LISTINGS, VALIDATE, COMMIT,
            ], 0)
            result = json.loads(out.read_text(encoding="utf-8"))
        self.assertEqual(stderr, "")
        self.assertEqual(json.loads(stdout), result)
        puts = [call for call in session.calls if call["method"] == "PUT"]
        self.assertEqual([call["json"] for call in puts], [row("ja-JP", JA), row("ko-KR", KO)])
        for call in puts:
            self.assertEqual(set(call) - {"method", "url", "timeout", "allow_redirects"}, {"json"})
        self.assertEqual(session.calls[-1]["params"], {"changesInReviewBehavior": "ERROR_IF_IN_REVIEW"})
        self.assertNotIn("changesNotSentForReview", json.dumps(session.calls[-1], default=str))
        self.assertFalse(any(call["method"] in {"PATCH", "DELETE"} or "/tracks" in call["url"]
                             or "/images" in call["url"] for call in session.calls))
        self.assertTrue(result["committed"])
        self.assertEqual(result["unchanged"], [{"language": "en-US", **EN_SHAS}])
        self.assertEqual([(item["language"], item["fullDescriptionSha256"], item["titleLength"]) for item in result["added"]],
                         [("ja-JP", sha(JA["fullDescription"]), 20), ("ko-KR", sha(KO["fullDescription"]), 15)])

    def test_unexpected_current_state_aborts_before_any_put(self):
        changed_en = {**EN, "fullDescription": EN["fullDescription"] + "\n• Transit Atlas"}
        cases = {
            "fullDescriptionSha256 differs": listings(changed_en),
            "not exactly en-US": listings(EN, {**row("ja-JP", JA), "video": ""}),
            "no language": listings(),
        }
        for message, current in cases.items():
            with self.subTest(message=message):
                session = Session(created(), current, Response(status=204))
                with tempfile.TemporaryDirectory() as folder:
                    stdout, stderr = self.run_main(["apply", "--file", self.payload_file(folder)], session,
                                                   [CREATE, LISTINGS, CLEANUP], 1)
                self.assertEqual(stdout, "")
                self.assertIn(message, stderr)

    def test_put_echo_mismatch_aborts_without_commit(self):
        new = self.new_rows()
        session = Session(created(), listings(EN), Response({**new["ja-JP"], "title": "Other"}), Response(status=204))
        with tempfile.TemporaryDirectory() as folder:
            _, stderr = self.run_main(["apply", "--file", self.payload_file(folder)], session,
                                      [CREATE, LISTINGS, put("ja-JP"), CLEANUP], 1)
        self.assertIn("ja-JP: Play did not confirm the listing exactly as sent", stderr)

    def test_en_us_changed_inside_the_edit_aborts_without_commit(self):
        new = self.new_rows()
        for after_en, message in (({**EN, "title": "Changed"}, "after: en-US titleSha256 differs"),
                                  ({**EN, "video": ""}, "differ from the intended change")):
            with self.subTest(message=message):
                session = Session(created(), listings(EN), Response(new["ja-JP"]), Response(new["ko-KR"]),
                                  listings(after_en, new["ja-JP"], new["ko-KR"]), Response(status=204))
                with tempfile.TemporaryDirectory() as folder:
                    _, stderr = self.run_main(["apply", "--file", self.payload_file(folder)], session,
                                              [CREATE, LISTINGS, put("ja-JP"), put("ko-KR"), LISTINGS, CLEANUP], 1)
                self.assertIn(message, stderr)
                self.assertFalse(any(":commit" in call["url"] for call in session.calls))

    def test_missing_or_extra_listing_after_puts_aborts_without_commit(self):
        new = self.new_rows()
        for after in (listings(EN, new["ja-JP"]), listings(EN, new["ja-JP"], new["ko-KR"], {**row("zh-TW", KO)})):
            with self.subTest(after=after):
                session = Session(created(), listings(EN), Response(new["ja-JP"]), Response(new["ko-KR"]), after,
                                  Response(status=204))
                with tempfile.TemporaryDirectory() as folder:
                    _, stderr = self.run_main(["apply", "--file", self.payload_file(folder)], session,
                                              [CREATE, LISTINGS, put("ja-JP"), put("ko-KR"), LISTINGS, CLEANUP], 1)
                self.assertIn("differ from the intended change", stderr)

    def test_validation_or_commit_failure_deletes_the_edit(self):
        new = self.new_rows()
        for validate, commit in ((Response({"error": {"status": "INVALID_ARGUMENT"}}, status=400), None),
                                 (Response({}), Response({"error": {"status": "FAILED_PRECONDITION"}}, status=400))):
            with self.subTest(commit=commit is not None):
                tail = [validate] + ([commit] if commit else []) + [Response(status=204)]
                session = Session(created(), listings(EN), Response(new["ja-JP"]), Response(new["ko-KR"]),
                                  listings(EN, new["ja-JP"], new["ko-KR"]), *tail)
                expected = [CREATE, LISTINGS, put("ja-JP"), put("ko-KR"), LISTINGS, VALIDATE] + \
                    ([COMMIT] if commit else []) + [CLEANUP]
                with tempfile.TemporaryDirectory() as folder:
                    stdout, _ = self.run_main(["apply", "--file", self.payload_file(folder)], session, expected, 1)
                self.assertEqual(stdout, "")
                self.assertEqual(sum(":commit" in call["url"] for call in session.calls), 1 if commit else 0)

    # payload building and limits

    def mutated(self, change):
        payload = copy.deepcopy(PAYLOAD)
        change(payload)
        return payload

    def test_invalid_payloads_never_load_credentials(self):
        bad = [
            {},
            {"add": PAYLOAD["add"]},
            {**PAYLOAD, "extra": 1},
            self.mutated(lambda p: p["add"].update({"en_US": JA})),
            self.mutated(lambda p: p["add"].update({"en-US": JA})),
            self.mutated(lambda p: p["expectedCurrent"]["en-US"].update({"titleSha256": "ABC"})),
            self.mutated(lambda p: p["expectedCurrent"]["en-US"].pop("shortDescriptionSha256")),
            self.mutated(lambda p: p["add"]["ja-JP"].update({"title": "x" * 31})),
            self.mutated(lambda p: p["add"]["ja-JP"].update({"shortDescription": "あ" * 81})),
            self.mutated(lambda p: p["add"]["ja-JP"].update({"fullDescription": "あ" * 4001})),
            self.mutated(lambda p: p["add"]["ja-JP"].update({"title": "Card\nBal"})),
            self.mutated(lambda p: p["add"]["ja-JP"].update({"fullDescription": "a\tb"})),
            self.mutated(lambda p: p["add"]["ja-JP"].update({"fullDescription": "\nabc"})),
            self.mutated(lambda p: p["add"]["ja-JP"].update({"shortDescription": "  "})),
            self.mutated(lambda p: p["add"]["ja-JP"].update({"video": "https://youtu.be/x"})),
            self.mutated(lambda p: p["add"]["ja-JP"].pop("title")),
        ]
        for payload in bad:
            with self.subTest(payload=payload), tempfile.TemporaryDirectory() as folder:
                stderr = io.StringIO()
                with mock.patch.object(listing, "authorized_session") as auth, contextlib.redirect_stderr(stderr):
                    self.assertEqual(listing.main(["apply", "--file", self.payload_file(folder, payload)]), 1)
                auth.assert_not_called()
                self.assertIn("Error:", stderr.getvalue())

    def test_repeated_key_is_rejected(self):
        with tempfile.TemporaryDirectory() as folder:
            path = Path(folder) / "payload.json"
            path.write_text('{"expectedCurrent": {}, "expectedCurrent": {}, "add": {}}', encoding="utf-8")
            with self.assertRaisesRegex(listing.ReleaseError, "repeats a key"):
                listing.read_payload(path)

    def test_limits_are_counted_in_unicode_characters(self):
        payload = self.mutated(lambda p: p["add"]["ja-JP"].update(
            {"title": "あ" * 30, "shortDescription": "가" * 80, "fullDescription": "读" * 4000}))
        with tempfile.TemporaryDirectory() as folder:
            self.assertEqual(listing.read_payload(Path(self.payload_file(folder, payload))), payload)

    def test_committed_payload_is_the_approved_cjk_change(self):
        payload = listing.read_payload(COMMITTED_PAYLOAD)
        self.assertEqual(list(payload["add"]), ["ja-JP", "zh-CN", "ko-KR"])
        self.assertEqual(payload["expectedCurrent"], {"en-US": {
            "titleSha256": "325e4f850eb0ab83f1d6eb9e50cf49744ccc8555217cc2cd798745c195384ee8",
            "shortDescriptionSha256": "3285f49007e0d360ecd2f3ff4a6ce953fd26110f16ec2d0542a26b13e728ab45",
            "fullDescriptionSha256": "e1cb6181027f5ca8a4e0d2c5d03bb3acaddb31bd6639ab398910b53c359d9a9c"}})
        expected = {
            "ja-JP": ("62ce136d2d357e9b67e294fc3477554821c62343b7fb1469c3e3193417c98eda",
                      "2713a739940c4c7570312b73e08f44feb459bcfaaf6abdec7fd8c6d2f744faff",
                      "473bd3159e71def90febf51b3910e08d5d476462e4811423737a771397a8f11c"),
            "zh-CN": ("bf588a7781976e336f08d9318f7dbafc5119327cc6ca5508dced662427c1e171",
                      "5ed326698afbfe04e8c3bb8589138c93780d5a1ce3a1684ecb01a5c8eb4b050f",
                      "058e446dde179c4933877b7327bdd902dce2800ca483d46a99af55d81cee57ac"),
            "ko-KR": ("383c60411c4268ed5743a8b4522e8a97c32100c7c662ce70500c9d7a3a56e7f7",
                      "55bcb76a0d9b2668d22b148a1f0bbf1e51b92c491ebf2251bc389d309f79318e",
                      "d3663c49c79b48e302c80ceefdfd4c7774166e160f2b3f92e263a86c378948e5"),
        }
        for language, digests in expected.items():
            texts = payload["add"][language]
            self.assertEqual(tuple(sha(texts[field]) for field in listing.FIELDS), digests)


if __name__ == "__main__":
    unittest.main()
