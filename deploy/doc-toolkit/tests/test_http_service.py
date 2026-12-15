import hashlib
import io
import json
import sqlite3
import sys
import unittest
from concurrent.futures import ThreadPoolExecutor
from contextlib import closing, contextmanager
from http.client import HTTPConnection
from pathlib import Path
from tempfile import TemporaryDirectory
from threading import Event, Thread
from time import time

import jwt
from cryptography.hazmat.primitives.asymmetric import rsa
from docx import Document
from waitress import create_server
from waitress.wasyncore import loop as serve_events


DEPLOY = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(DEPLOY))

from doc_toolkit.service import Config, create_application, load_limits
from doc_toolkit.protocol import DOCX_PREVIEW, json_bytes


CONTRACTS = DEPLOY.parents[1] / "contracts" / "document-toolkit"
FIXTURES = CONTRACTS / "fixtures"
DOCX = "application/vnd.openxmlformats-officedocument.wordprocessingml.document"
ISSUER = "https://doc-toolkit-test.invalid/authority"
AUDIENCE = "urn:agent-platform:service:doc-toolkit"
CALLER = "skill"
RESOURCE_DIGEST = "b" * 64
WRITE = "doc-toolkit.docx.write"
READ = "doc-toolkit.docx.read"
RECEIPT = "doc-toolkit.receipt.read"
DOWNLOAD = "doc-toolkit.file.read"


def multipart(params, file=None, *, filename="fixture.docx", content_type=DOCX):
    boundary = "doc-toolkit-fixture-boundary"
    data = (
        f'--{boundary}\r\nContent-Disposition: form-data; name="params"\r\n'
        "Content-Type: application/json\r\n\r\n"
    ).encode("ascii") + json.dumps(params, ensure_ascii=False).encode("utf-8") + b"\r\n"
    if file is not None:
        data += (
            f'--{boundary}\r\nContent-Disposition: form-data; name="file"; filename="{filename}"\r\n'
            f"Content-Type: {content_type}\r\nContent-Length: {len(file)}\r\n\r\n"
        ).encode("ascii") + file + b"\r\n"
    data += f"--{boundary}--\r\n".encode("ascii")
    return data, f"multipart/form-data; boundary={boundary}"


def invocation_id(label):
    return "docx_" + hashlib.sha256(label.encode("ascii")).hexdigest()


class ServiceHttpTest(unittest.TestCase):
    def setUp(self):
        self.created_at = {}

    @classmethod
    def setUpClass(cls):
        cls.key = rsa.generate_private_key(public_exponent=65537, key_size=2048)
        public = jwt.algorithms.RSAAlgorithm.to_jwk(cls.key.public_key(), as_dict=True)
        public.update(alg="RS256", kid="local-ephemeral-test", use="sig")
        cls.keys = {"keys": [public]}
        cls.limits = load_limits(CONTRACTS / "limits.json")
        cls.case = json.loads((FIXTURES / "docx-golden.json").read_text(encoding="utf-8"))

    @contextmanager
    def server(self, limits=None, state=None):
        with TemporaryDirectory() as directory:
            work = Path(directory)
            jwks = work / "public-jwks.json"
            jwks.write_text(json.dumps(self.keys), encoding="utf-8")
            selected = self.limits if limits is None else limits
            config = Config(issuer=ISSUER, caller=CALLER, jwks_file=jwks, state_dir=state or work / "state")
            sockets = {}
            listener = create_server(
                create_application(config, selected), map=sockets, host="127.0.0.1", port=0, threads=8
            )
            stop = Event()
            failures = []

            def serve():
                try:
                    while not stop.is_set():
                        serve_events(timeout=0.05, count=1, map=sockets)
                except Exception as failure:
                    failures.append(failure)
                finally:
                    listener.close()
                    listener.task_dispatcher.shutdown()

            loop = Thread(target=serve, daemon=True)
            loop.start()
            try:
                yield int(listener.effective_port)
            finally:
                stop.set()
                loop.join(3)
                self.assertFalse(loop.is_alive(), "loopback test listener did not stop")
                self.assertFalse(failures, failures)

    def ticket(self, action, request_id, *, subject="alice", tenant="tenant", issued=None, **overrides):
        now = int(time())
        resource = {"kind": "app-version", "id": "documents@3", "version_digest": RESOURCE_DIGEST}
        created = self.created_at.setdefault(request_id, now - 1 if issued is None else issued)
        claims = {
            "iss": ISSUER, "aud": AUDIENCE, "sub": subject, "tenant_id": tenant,
            "iat": now - 1, "nbf": now - 1, "exp": now + 90, "jti": "test-ticket",
            "target": "doc-toolkit", "caller": CALLER, "client_id": CALLER,
            "action": action, "scope": action, "token_use": "service", "authority_mode": "delegated",
            "resource": resource, "grant_ref": "test-grant", "grant_expires_at": now + 120,
            "operation": {
                "operation_id": "test-operation", "issued_at": now - 1, "expires_at": now + 120,
                "resource": resource, "tenant_id": tenant, "sub": subject, "grant_ref": "test-grant", "origin_kind": "PORTAL",
            },
            "document_invocation": {
                "request_id": invocation_id(request_id), "created_at": created, "skill_version_id": 1,
                "skill_code": "doc_docx_read" if action == READ else "doc_docx_write", "contract_sha256": "sha256:" + "c" * 64,
            },
        }
        claims.update(overrides)
        return jwt.encode(claims, self.key, algorithm="RS256", headers={"typ": "at+jwt", "kid": "local-ephemeral-test"})

    def request(self, port, method, path, *, token=None, form=None, key=None):
        headers = {}
        if token:
            headers["Authorization"] = "Bearer " + token
        if key:
            headers["Idempotency-Key"] = invocation_id(key)
        if path.startswith("/v1/receipts/"):
            path = "/v1/receipts/" + invocation_id(path.removeprefix("/v1/receipts/"))
        body = None
        if form:
            body, headers["Content-Type"] = form
        connection = HTTPConnection("127.0.0.1", port, timeout=8)
        try:
            connection.request(method, path, body, headers)
            response = connection.getresponse()
            payload = response.read()
            response_headers = dict(response.getheaders())
            if response_headers.get("Content-Type", "").startswith("application/json"):
                payload = json.loads(payload)
            return response.status, response_headers, payload
        finally:
            connection.close()

    def preview_ticket(self, skill, *, wrong_resource=False):
        claims = jwt.decode(self.ticket(DOCX_PREVIEW, "preview"), options={"verify_signature": False})
        claims.pop("document_invocation")
        identity = json_bytes([claims["tenant_id"], claims["sub"]])
        resource = {"kind": "platform-build", "id": hashlib.sha256(identity).hexdigest(),
                    "version_digest": hashlib.sha256(b"platform-build.v1:" + identity).hexdigest()}
        if wrong_resource:
            resource["id"] = "8" * 64
        claims["resource"] = resource
        claims["operation"]["resource"] = resource
        claims["operation"]["source_kind"] = "PORTAL"
        claims["document_preview"] = {"preview_id": "docprev_" + "a" * 64, "skill_code": skill,
                                      "skill_version_id": 54, "contract_sha256": "sha256:" + "d" * 64}
        return jwt.encode(claims, self.key, algorithm="RS256", headers={"typ": "at+jwt", "kid": "local-ephemeral-test"})

    def test_draft_preview_uses_temporary_renderer_without_any_write_receipt(self):
        preview_path = "/v1/docx/preview"
        read = self.preview_ticket("doc_docx_read")
        write = self.preview_ticket("doc_docx_write")
        read_form = multipart({"limit": 3}, (FIXTURES / "source.docx").read_bytes())
        write_form = multipart(self.case["source"])
        template_form = multipart({"replacements": self.case["template"]["replacements"]},
                                  (FIXTURES / "template.docx").read_bytes())
        with TemporaryDirectory() as directory:
            state = Path(directory)
            with self.server(state=state) as port:
                for operation, ticket, form in (("read", read, read_form), ("write", write, write_form),
                                                  ("write", write, template_form)):
                    status, _, receipt = self.request(port, "POST", preview_path, token=ticket, form=form)
                    self.assertEqual((status, receipt), (200, {"ok": True, "previewId": "docprev_" + "a" * 64,
                                                              "operation": operation, "skillVersionId": 54,
                                                              "contractSha256": "sha256:" + "d" * 64}))
                denied = self.request(port, "POST", "/v1/docx/write", token=write, form=write_form, key="real")
                self.assertEqual((denied[0], denied[2]["code"]), (403, "NO_PERMISSION"))
                denied = self.request(port, "POST", preview_path, token=self.ticket(WRITE, "real"), form=write_form)
                self.assertEqual((denied[0], denied[2]["code"]), (403, "NO_PERMISSION"))
                denied = self.request(port, "POST", preview_path, token=self.preview_ticket("doc_docx_write", wrong_resource=True),
                                      form=write_form)
                self.assertEqual((denied[0], denied[2]["code"]), (403, "NO_PERMISSION"))
                status, _, _ = self.request(port, "POST", preview_path, token=write, form=write_form, key="real")
                self.assertEqual(status, 400)
                status, _, error = self.request(port, "POST", preview_path, token=read, form=multipart({"limit": 1}, b"invalid"))
                self.assertEqual((status, error["code"]), (400, "DOCUMENT_INVALID"))
                status, _, _ = self.request(port, "GET", "/v1/receipts/real", token=self.ticket(RECEIPT, "real"))
                self.assertEqual(status, 404)
            with closing(sqlite3.connect((state / "document-receipts.sqlite").as_uri() + "?mode=ro", uri=True)) as database:
                self.assertEqual(database.execute("SELECT count(*) FROM document_receipt").fetchone(), (0,))

    def test_read_order_and_signed_cursor_stays_with_subject_and_file(self):
        request_id = "read-golden"
        file = (FIXTURES / "source.docx").read_bytes()
        with self.server() as port:
            read = self.ticket(READ, request_id)
            status, _, first = self.request(
                port, "POST", "/v1/docx/read", token=read, form=multipart({"limit": 2}, file)
            )
            self.assertEqual(status, 200, first)
            self.assertEqual(first["blocks"], self.case["source"]["blocks"][:2])
            self.assertEqual(first["meta"]["total"], 5)
            cursor = first["meta"]["nextCursor"]
            status, _, second = self.request(
                port, "POST", "/v1/docx/read", token=read, form=multipart({"limit": 2, "cursor": cursor}, file)
            )
            self.assertEqual(status, 200, second)
            self.assertEqual(second["blocks"], self.case["source"]["blocks"][2:4])
            for wrong_file, wrong_token in [
                ((FIXTURES / "template.docx").read_bytes(), read),
                (file, self.ticket(READ, request_id, subject="bob")),
            ]:
                with self.subTest(actor_changed=wrong_token != read):
                    status, _, error = self.request(
                        port, "POST", "/v1/docx/read", token=wrong_token,
                        form=multipart({"limit": 2, "cursor": cursor}, wrong_file),
                    )
                    self.assertEqual((status, error["code"]), (400, "CURSOR_INVALID"))

    def test_write_once_and_download_exact_bytes_with_distinct_get_ticket(self):
        key = "write-golden"
        params = self.case["source"]
        with self.server() as port:
            token = self.ticket(WRITE, key)
            def write():
                return self.request(port, "POST", "/v1/docx/write", token=token, key=key, form=multipart(params))
            with ThreadPoolExecutor(max_workers=2) as workers:
                results = list(workers.map(lambda _: write(), range(2)))
            successes = [result[2] for result in results if result[0] == 200]
            self.assertTrue(successes, results)
            self.assertTrue(all(result[0] in (200, 409) for result in results), results)
            created = successes[0]
            self.assertEqual(write()[2], created)
            self.assertEqual({item["outputFileId"] for item in successes}, {created["outputFileId"]})
            file_url = f"/v1/files/{created['outputFileId']}/download"
            receipt_url = f"/v1/receipts/{key}"
            receipt = self.request(port, "GET", receipt_url, token=self.ticket(RECEIPT, key))
            self.assertEqual((receipt[0], receipt[2]["state"], receipt[2]["result"]), (200, "SUCCEEDED", created))
            result, headers, payload = self.request(port, "GET", file_url, token=self.ticket(DOWNLOAD, key))
            self.assertEqual(result, 200)
            self.assertEqual(headers["Content-Type"], DOCX)
            self.assertRegex(headers["Content-Disposition"], r'^attachment; filename="[A-Za-z0-9_-]+\.docx"$')
            self.assertEqual((int(headers["Content-Length"]), hashlib.sha256(payload).hexdigest()), (created["size"], created["sha256"]))
            document = Document(io.BytesIO(payload))
            self.assertAlmostEqual(document.sections[0].page_width.mm, 210, places=1)
            self.assertEqual(document.paragraphs[0].text, self.case["source"]["blocks"][0]["text"])
            status, _, conflict = self.request(
                port, "POST", "/v1/docx/write", token=token, key=key,
                form=multipart({"blocks": [{"type": "paragraph", "text": "Different input"}]}),
            )
            self.assertEqual((status, conflict["code"]), (409, "WRITE_REQUEST_CONFLICT"))
            for action, url in [(RECEIPT, receipt_url), (DOWNLOAD, file_url)]:
                with self.subTest(action=action):
                    failure = self.request(port, "GET", url, token=self.ticket(action, key, subject="bob"))
                    self.assertEqual(failure[0], 404)
                    failure = self.request(port, "GET", url, token=self.ticket(action, key, tenant="different-tenant"))
                    self.assertEqual(failure[0], 404)
                    forbidden = self.request(port, "GET", url, token=token)
                    self.assertEqual(forbidden[0], 403)
            wrong_file = self.request(port, "GET", file_url, token=self.ticket(DOWNLOAD, "different-request"))
            self.assertEqual(wrong_file[0], 404)
            unauthorized = self.request(port, "GET", receipt_url, token=self.ticket(RECEIPT, "different-request"))
            self.assertEqual(unauthorized[0], 403)

    def test_optional_template_updates_split_runs_and_unaccepted_shapes_fail(self):
        template = (FIXTURES / "template.docx").read_bytes()
        replacements = {"replacements": self.case["template"]["replacements"]}
        with self.server() as port:
            status, _, result = self.request(
                port, "POST", "/v1/docx/write", key="template", token=self.ticket(WRITE, "template"),
                form=multipart(replacements, template),
            )
            self.assertEqual(status, 200, result)
            status, _, body = self.request(
                port, "GET", f"/v1/files/{result['outputFileId']}/download", token=self.ticket(DOWNLOAD, "template")
            )
            self.assertEqual(status, 200)
            document = Document(io.BytesIO(body))
            self.assertEqual(document.paragraphs[0].text, self.case["template"]["expectedParagraph"])
            self.assertIs(document.paragraphs[0].runs[1].bold, True)
            for params, file in [(replacements, None), (self.case["source"], template)]:
                status, _, error = self.request(
                    port, "POST", "/v1/docx/write", key="template-bad", token=self.ticket(WRITE, "template-bad"),
                    form=multipart(params, file),
                )
                self.assertEqual(status, 400, error)

    def test_admission_requires_valid_issuer_scope_and_file_limits(self):
        limits = {**self.limits, "multipart": {**self.limits["multipart"], "maxInputFileBytes": 1024}}
        read_url = "/v1/docx/read"
        with self.server(limits) as port:
            self.assertEqual(self.request(port, "GET", "/healthz")[0], 200)
            file = (FIXTURES / "source.docx").read_bytes()
            now = int(time())
            for token in [
                None, self.ticket(READ, "oversize", aud="urn:wrong"),
                self.ticket(READ, "oversize", iss="https://wrong.invalid"),
                self.ticket(READ, "oversize", iat=now - 60, nbf=now - 60, exp=now - 1),
            ]:
                self.assertEqual(self.request(port, "POST", read_url, token=token, form=multipart({}, file))[0], 401)
            self.assertEqual(self.request(port, "POST", read_url, token=self.ticket(WRITE, "oversize"), form=multipart({}, file))[0], 403)
            unbound = self.ticket(READ, "oversize", document_invocation=None)
            self.assertEqual(self.request(port, "POST", read_url, token=unbound, form=multipart({}, file))[0], 403)
            status, _, error = self.request(port, "POST", read_url, token=self.ticket(READ, "oversize"), form=multipart({}, file))
            self.assertEqual((status, error["code"]), (413, "LIMIT_EXCEEDED"))
            for content in (b"bad input document", None):
                status, _, error = self.request(
                    port, "POST", read_url, token=self.ticket(READ, "bad-document"), form=multipart({}, content)
                )
                self.assertEqual(status, 400, error)

    def test_worker_timeout_receipt_records_proven_no_output_and_denies_replay(self):
        limits = {**self.limits, "worker": {**self.limits["worker"], "longProcessingSeconds": 0.001}}
        key = "deadline"
        with self.server(limits) as port:
            response = self.request(
                port, "POST", "/v1/docx/write", token=self.ticket(WRITE, key), key=key, form=multipart(self.case["source"])
            )
            self.assertEqual((response[0], response[2]["code"]), (504, "TOOL_TIMEOUT"))
            status, _, receipt = self.request(port, "GET", f"/v1/receipts/{key}", token=self.ticket(RECEIPT, key))
            self.assertEqual((status, receipt["state"], receipt["reasonCode"]), (200, "NOT_APPLIED", "DOCUMENT_NOT_APPLIED"))
            self.assertNotIn("result", receipt)
            retry = self.request(
                port, "POST", "/v1/docx/write", token=self.ticket(WRITE, key), key=key, form=multipart(self.case["source"])
            )
            self.assertEqual((retry[0], retry[2]["code"]), (409, "WRITE_REQUEST_CONFLICT"))

    def test_receipt_survives_restart_and_expired_replay_is_denied(self):
        key = "persistent-result"
        issued = int(time()) - 2
        with TemporaryDirectory() as directory:
            state = Path(directory)
            with self.server(state=state) as port:
                first = self.request(
                    port, "POST", "/v1/docx/write", key=key, token=self.ticket(WRITE, key, issued=issued),
                    form=multipart(self.case["source"]),
                )
                self.assertEqual(first[0], 200, first)
            with self.server(state=state) as port:
                receipt = self.request(port, "GET", f"/v1/receipts/{key}", token=self.ticket(RECEIPT, key))
                self.assertEqual(receipt[2]["result"], first[2])
                older = int(time()) - self.limits["storage"]["fileAndReceiptRetentionSeconds"] - 1
                expired_token = self.ticket(WRITE, "expired", issued=older)
                expired = self.request(
                    port, "POST", "/v1/docx/write", key="expired", token=expired_token, form=multipart(self.case["source"])
                )
                self.assertEqual(expired[0], 403)
                missing = self.request(port, "GET", "/v1/receipts/expired", token=self.ticket(RECEIPT, "expired"))
                self.assertEqual((missing[0], missing[2]["code"]), (404, "WRITE_RECEIPT_NOT_FOUND"))

    def test_unconsumed_write_response_recovered_using_only_get(self):
        key = "lost-client-receipt"
        with TemporaryDirectory() as directory:
            state = Path(directory)
            with self.server(state=state) as port:
                body, media = multipart(self.case["source"])
                connection = HTTPConnection("127.0.0.1", port, timeout=8)
                try:
                    connection.request(
                        "POST", "/v1/docx/write", body,
                        {"Content-Type": media, "Authorization": "Bearer " + self.ticket(WRITE, key), "Idempotency-Key": invocation_id(key)},
                    )
                    with connection.getresponse() as response:
                        self.assertEqual(response.status, 200)
                        # The client never consumes the success body or learns the output ID here.
                finally:
                    connection.close()
                receipt = self.request(port, "GET", f"/v1/receipts/{key}", token=self.ticket(RECEIPT, key))[2]
                self.assertEqual(receipt["state"], "SUCCEEDED")
                file = receipt["result"]
                status, _, downloaded = self.request(
                    port, "GET", f"/v1/files/{file['outputFileId']}/download", token=self.ticket(DOWNLOAD, key)
                )
                self.assertEqual((status, hashlib.sha256(downloaded).hexdigest()), (200, file["sha256"]))
            with closing(sqlite3.connect((state / "document-receipts.sqlite").as_uri() + "?mode=ro", uri=True)) as database:
                self.assertEqual(database.execute("SELECT state, count(*) FROM document_receipt GROUP BY state").fetchall(),
                                 [("SUCCEEDED", 1)])

    def test_stale_processing_remains_unknown_after_restart(self):
        key = "interrupted-before-worker"
        with TemporaryDirectory() as directory:
            state = Path(directory)
            jwks = state / "keys.json"
            jwks.write_text(json.dumps(self.keys), encoding="utf-8")
            config = Config(issuer=ISSUER, caller=CALLER, jwks_file=jwks, state_dir=state)
            original = create_application(config, self.limits)
            grant = original.tickets.authorize("Bearer " + self.ticket(WRITE, key), WRITE)
            fingerprint = hashlib.sha256(json_bytes(["docx.write", self.case["source"], None])).hexdigest()
            self.assertIsNone(original.spool.claim(grant, fingerprint))
            with self.server(state=state) as port:
                status, _, receipt = self.request(port, "GET", f"/v1/receipts/{key}", token=self.ticket(RECEIPT, key))
                self.assertEqual((status, receipt["state"]), (200, "PROCESSING"))
                self.assertNotIn("result", receipt)
                status, _, error = self.request(
                    port, "POST", "/v1/docx/write", token=self.ticket(WRITE, key), key=key, form=multipart(self.case["source"])
                )
                self.assertEqual((status, error["code"]), (409, "WRITE_IN_PROGRESS"))


if __name__ == "__main__":
    unittest.main()
