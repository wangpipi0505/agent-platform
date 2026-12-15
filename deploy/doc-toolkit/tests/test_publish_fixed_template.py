import contextlib
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import io
import json
from pathlib import Path
import tempfile
import threading
import unittest

from doc_toolkit.fixed_templates import APPROVED, render
from doc_toolkit.publish_fixed_template import main


class PublishFixedTemplateTest(unittest.TestCase):
    def setUp(self):
        self.bundle = render(APPROVED.code, APPROVED.version, APPROVED.sha256,
                             {"module_name": "doc_fixture", "project_title": "文档工具"})
        self.artifact = "art_" + "1" * 32
        self.download = "/admin/artifacts/" + self.artifact + "/download"
        self.calls = []
        self.mutation = None
        self.redirected = 0
        self.uploaded = None

        fixture = self

        class Portal(BaseHTTPRequestHandler):
            def log_message(self, *args):
                pass

            def send_json(self, status, data):
                body = json.dumps(data).encode()
                self.send_response(status)
                self.send_header("Content-Type", "application/json")
                self.send_header("Content-Length", str(len(body)))
                self.end_headers()
                self.wfile.write(body)

            def do_POST(self):
                fixture.calls.append(("POST", self.path))
                fixture.uploaded = self.rfile.read(int(self.headers["Content-Length"]))
                if self.headers.get("Authorization") != "Bearer fixture-owner":
                    self.send_json(403, {"code": "SYS-APP-4031"})
                    return
                if fixture.mutation == "redirect":
                    self.send_response(307)
                    self.send_header("Location", "/unexpected")
                    self.end_headers()
                    return
                if self.path != "/admin/artifacts":
                    fixture.redirected += 1
                    self.send_json(404, {})
                    return
                body = {"artifactId": fixture.artifact, "downloadUrl": fixture.download, "contentType": "application/zip",
                        "sha256": fixture.bundle.sha256.removeprefix("sha256:"), "bytes": len(fixture.bundle.archive)}
                if fixture.mutation == "receipt":
                    body["sha256"] = "0" * 64
                self.send_json(200, body)

            def do_GET(self):
                fixture.calls.append(("GET", self.path))
                if self.path != fixture.download or self.headers.get("Authorization") != "Bearer fixture-owner":
                    self.send_json(404, {"code": "ARTIFACT_NOT_FOUND", "message": "private error text"})
                    return
                body = fixture.bundle.archive
                suffix = ".bin" if fixture.mutation == "filename" else ".zip"
                if fixture.mutation == "body":
                    body = body[:-1] + bytes([1 ^ body[-1]])
                self.send_response(200)
                self.send_header("Content-Type", "application/zip")
                self.send_header("Content-Disposition", f'attachment; filename="{fixture.artifact}{suffix}"')
                self.send_header("Content-Length", str(len(body)))
                self.end_headers()
                self.wfile.write(body)

        self.server = ThreadingHTTPServer(("127.0.0.1", 0), Portal)
        self.thread = threading.Thread(target=self.server.serve_forever, kwargs={"poll_interval": 0.05}, daemon=True)
        self.thread.start()
        self.addCleanup(self.close)
        self.location = tempfile.TemporaryDirectory()
        self.addCleanup(self.location.cleanup)
        self.parameters = Path(self.location.name) / "variables.json"
        self.parameters.write_text('{"module_name":"doc_fixture","project_title":"文档工具"}', encoding="utf-8")
        self.token = Path(self.location.name) / "portal"
        self.token.write_text("fixture-owner\n", encoding="ascii")

    def close(self):
        self.server.shutdown()
        self.server.server_close()
        self.thread.join()

    def invoke(self, *extra):
        stdout, stderr = io.StringIO(), io.StringIO()
        args = ["--portal", f"http://127.0.0.1:{self.server.server_port}", "--token-file", str(self.token),
                "--variables", str(self.parameters), *extra]
        with contextlib.redirect_stdout(stdout), contextlib.redirect_stderr(stderr):
            result = main(args)
        return result, stdout.getvalue(), stderr.getvalue()

    def test_publish_and_verify_existing_preserve_portal_receipt_and_archive(self):
        result, output, errors = self.invoke()
        self.assertEqual((0, ""), (result, errors))
        receipt = json.loads(output)
        self.assertEqual(self.artifact, receipt["artifactId"])
        self.assertEqual(self.artifact + ".zip", receipt["downloadFilename"])
        self.assertEqual(self.bundle.sha256, receipt["sha256"])
        self.assertEqual(APPROVED.sha256, receipt["templateSha256"])
        self.assertIn(b'filename="doc_fixture.zip"', self.uploaded)
        self.assertIn(b"Content-Type: application/zip", self.uploaded)
        self.assertIn(self.bundle.archive, self.uploaded)
        rerun = self.invoke("--artifact-id", self.artifact)
        self.assertEqual((0, receipt, ""), (rerun[0], json.loads(rerun[1]), rerun[2]))
        self.assertEqual([("POST", "/admin/artifacts"), ("GET", self.download), ("GET", self.download)], self.calls)

    def test_invalid_variables_prevent_network_calls(self):
        self.parameters.write_text('{"module_name":"../outside"}', encoding="utf-8")
        result, output, _ = self.invoke()
        self.assertEqual((1, "", []), (result, output, self.calls))

    def test_bad_receipt_body_or_filename_never_yields_a_success_receipt(self):
        for mutation, expected_calls in (("receipt", 1), ("filename", 2), ("body", 2)):
            with self.subTest(mutation=mutation):
                self.calls.clear()
                self.mutation = mutation
                result, output, error = self.invoke()
                self.assertEqual((1, "", expected_calls), (result, output, len(self.calls)))
                self.assertIn(self.artifact, error)

    def test_portal_denials_do_not_print_secrets_or_downstream_messages(self):
        self.token.write_text("fixture-other", encoding="ascii")
        result, output, error = self.invoke("--artifact-id", self.artifact)
        self.assertEqual((1, "", [("GET", self.download)]), (result, output, self.calls))
        self.assertIn("HTTP 404 ARTIFACT_NOT_FOUND", error)
        self.assertNotIn("fixture-other", error)
        self.assertNotIn("private error text", error)

    def test_does_not_forward_portal_credentials_through_redirects(self):
        self.mutation = "redirect"
        result, output, error = self.invoke()
        self.assertEqual((1, "", 0), (result, output, self.redirected))
        self.assertEqual([("POST", "/admin/artifacts")], self.calls)
        self.assertIn("HTTP 307", error)


if __name__ == "__main__":
    unittest.main()
