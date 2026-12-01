import contextlib
import io
import json
import unittest
from unittest import mock

from android.tools import play_track_4973 as diagnostic
from test_play_release import Response, Session


EDITS = "https://androidpublisher.googleapis.com/androidpublisher/v3/applications/ad.neko.cardbal.android/edits"
OWN = EDITS + "/test-edit"
CREATE = ("POST", EDITS)
INTERNAL = ("GET", OWN + "/tracks/internal")
PRODUCTION = ("GET", OWN + "/tracks/production")
CLEANUP = ("DELETE", OWN)


def released(track, *releases):
    return Response({"track": track, "releases": list(releases), "privateMetadata": "hidden-payload"})


class PlayTrack4973Tests(unittest.TestCase):
    def run_diagnostic(self, session, expected_calls, expected_status):
        stdout, stderr = io.StringIO(), io.StringIO()
        with mock.patch.object(diagnostic, "authorized_session", return_value=session) as auth, \
                contextlib.redirect_stdout(stdout), contextlib.redirect_stderr(stderr):
            self.assertEqual(diagnostic.main(), expected_status)
        auth.assert_called_once_with(None, max_refresh_attempts=0)
        self.assertTrue(session.closed)
        self.assertEqual(session.responses, [])
        self.assertEqual([(call["method"], call["url"]) for call in session.calls], expected_calls)
        for call in session.calls:
            self.assertIs(call["allow_redirects"], False)
            self.assertEqual(call.get("json"), {} if call["method"] == "POST" else None)
        for value in ("hidden-payload", "test-edit", "PRIVATE_LABEL", "Bearer", "malformed-secret"):
            self.assertNotIn(value, stdout.getvalue() + stderr.getvalue())
        return stdout.getvalue(), stderr.getvalue()

    def test_success_only_emits_status_codes_and_presence_for_all_releases(self):
        session = Session(Response({"id": "test-edit"}), released(
            "internal",
            {"versionCodes": [3637929, "3637928"], "status": "draft", "name": "hidden-payload"},
            {"versionCodes": ["1"], "status": "completed", "releaseNotes": [{"text": "hidden-payload"}]},
        ), released(
            "production",
            {"versionCodes": ["2"], "status": "inProgress", "userFraction": 0.3},
            {"versionCodes": ["3"], "status": "halted", "attachments": ["hidden-payload"]},
        ), Response(status=204))
        stdout, stderr = self.run_diagnostic(session, [CREATE, INTERNAL, PRODUCTION, CLEANUP], 0)
        self.assertEqual(stderr, "")
        self.assertEqual(json.loads(stdout), {
            "internal": {"contains3637929": True, "releases": [
                {"versionCodes": ["3637929", "3637928"], "status": "draft"},
                {"versionCodes": ["1"], "status": "completed"},
            ]},
            "production": {"contains3637929": False, "releases": [
                {"versionCodes": ["2"], "status": "inProgress"},
                {"versionCodes": ["3"], "status": "halted"},
            ]},
        })

    def test_empty_track_and_target_in_production(self):
        session = Session(Response({"id": "test-edit"}), Response({"track": "internal"}), released(
            "production", {"versionCodes": ["3637929"], "status": "completed"},
        ), Response(status=204))
        stdout, _ = self.run_diagnostic(session, [CREATE, INTERNAL, PRODUCTION, CLEANUP], 0)
        result = json.loads(stdout)
        self.assertEqual(result["internal"], {"contains3637929": False, "releases": []})
        self.assertTrue(result["production"]["contains3637929"])

    def test_unknown_edit_does_not_retry_or_attempt_cleanup(self):
        for create_failure in (OSError("Bearer hidden-payload"), Response({"id": "../../hidden-payload"}),
                               Response({"error": {"status": "PRIVATE_LABEL"}}, status=401)):
            with self.subTest(response=type(create_failure)):
                stdout, stderr = self.run_diagnostic(Session(create_failure), [CREATE], 1)
                self.assertEqual(stdout, "")
                self.assertIn("Could not verify edit creation", stderr)

    def test_read_failure_still_cleans_up_and_never_emits_partial_results(self):
        for failure in (OSError("Bearer hidden-payload"), Response(ValueError("hidden-payload")),
                        released("internal"), released("production", {"status": "malformed-secret", "versionCodes": ["1"]}),
                        released("production", {"status": "completed", "versionCodes": ["hidden-payload"]})):
            with self.subTest(response=type(failure)):
                session = Session(Response({"id": "test-edit"}), released("internal"), failure, Response(status=204))
                stdout, stderr = self.run_diagnostic(session, [CREATE, INTERNAL, PRODUCTION, CLEANUP], 1)
                self.assertEqual(stdout, "")
                self.assertIn("track inspection failed", stderr)

    def test_cleanup_failure_is_fatal_even_if_read_also_failed(self):
        for read in (released("production"), OSError("Bearer hidden-payload")):
            for cleanup in (Response({"error": {"status": "PRIVATE_LABEL"}}, status=404),
                            OSError("Bearer hidden-payload"), Response(status=307)):
                with self.subTest(read=type(read), cleanup=type(cleanup)):
                    session = Session(Response({"id": "test-edit"}), released("internal"), read, cleanup)
                    stdout, stderr = self.run_diagnostic(session, [CREATE, INTERNAL, PRODUCTION, CLEANUP], 1)
                    self.assertEqual(stdout, "")
                    self.assertIn("Could not confirm diagnostic edit cleanup", stderr)


if __name__ == "__main__":
    unittest.main()
