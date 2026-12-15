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
from openpyxl import load_workbook
from waitress import create_server
from waitress.wasyncore import close_all
from waitress.wasyncore import loop as serve_events


DEPLOY = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(DEPLOY))

from doc_toolkit.service import Config, create_application, load_limits
from doc_toolkit.protocol import DOCUMENT_PREVIEW, DOCX_PREVIEW, PDF, PPTX, XLSX, json_bytes
from test_additional_formats import pdf_report, presentation, spreadsheet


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


def invocation_id(label, prefix="docx_"):
    return prefix + hashlib.sha256(label.encode("ascii")).hexdigest()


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
    def server(self, limits=None, state=None, *, offline=False):
        with TemporaryDirectory() as directory:
            work = Path(directory)
            jwks = work / "public-jwks.json"
            jwks.write_text(json.dumps(self.keys), encoding="utf-8")
            selected = self.limits if limits is None else limits
            mode = {"authority_mode": "OFFLINE", "offline_tenant": "tenant", "offline_app": "documents"} if offline else {}
            config = Config(issuer=ISSUER, caller=CALLER, jwks_file=jwks, state_dir=state or work / "state", **mode)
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
                    close_all(sockets)

            loop = Thread(target=serve, daemon=True)
            loop.start()
            try:
                yield int(listener.effective_port)
            finally:
                stop.set()
                loop.join(3)
                self.assertFalse(loop.is_alive(), "loopback test listener did not stop")
                self.assertFalse(failures, failures)

    def ticket(self, action, request_id, *, subject="alice", tenant="tenant", issued=None, skill=None, prefix=None, **overrides):
        now = int(time())
        resource = {"kind": "app-version", "id": "documents@3", "version_digest": RESOURCE_DIGEST}
        created = self.created_at.setdefault(request_id, now - 1 if issued is None else issued)
        skill = skill or ("doc_docx_read" if action == READ else "doc_docx_write")
        prefix = prefix or ("docx_" if skill.startswith("doc_docx_") else "doc_")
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
                "request_id": invocation_id(request_id, prefix), "created_at": created, "skill_version_id": 1,
                "skill_code": skill, "contract_sha256": "sha256:" + "c" * 64,
            },
        }
        claims.update(overrides)
        return jwt.encode(claims, self.key, algorithm="RS256", headers={"typ": "at+jwt", "kid": "local-ephemeral-test"})

    def request(self, port, method, path, *, token=None, form=None, key=None, prefix="docx_"):
        headers = {}
        if token:
            headers["Authorization"] = "Bearer " + token
        if key:
            headers["Idempotency-Key"] = invocation_id(key, prefix)
        if path.startswith("/v1/receipts/"):
            path = "/v1/receipts/" + invocation_id(path.removeprefix("/v1/receipts/"), prefix)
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

    def preview_ticket(self, skill, *, wrong_resource=False, action=DOCX_PREVIEW):
        claims = jwt.decode(self.ticket(action, "preview"), options={"verify_signature": False})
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

    def offline_ticket(self, action, key, params, *, document=None, file_id=None, subject="alice", skill="doc_docx_write", **overrides):
        now = int(time())
        claims = {
            "iss": ISSUER, "aud": AUDIENCE, "sub": subject, "tenant_id": "tenant",
            "iat": now, "nbf": now, "exp": now + 60, "jti": "offline-test",
            "target": "doc-toolkit", "caller": CALLER, "client_id": CALLER,
            "action": action, "scope": action, "token_use": "service", "authority_mode": "offline",
            "resource": {"kind": "standalone-app-release", "id": "documents", "version_digest": "sha256:" + RESOURCE_DIGEST},
            "document_invocation": {
                "request_id": invocation_id(key), "created_at": self.created_at.setdefault(key, now), "skill_version_id": 9,
                "skill_code": skill, "contract_sha256": "sha256:" + "c" * 64,
                "session_id": "s_" + "6" * 32, "run_id": "r_" + "7" * 32,
                "params_sha256": hashlib.sha256(json.dumps(params, ensure_ascii=False).encode()).hexdigest(),
                "input_file_sha256": hashlib.sha256(document).hexdigest() if document is not None else None,
            },
        }
        if file_id is not None:
            claims["file_id"] = file_id
        claims.update(overrides)
        return jwt.encode(claims, self.key, algorithm="RS256", headers={"typ": "at+jwt", "kid": "local-ephemeral-test"})

    def test_offline_receipt_and_file_require_original_release_owner_and_raw_payload(self):
        key, params = "offline-write", {"blocks": [{"type": "paragraph", "text": "Local write"}]}
        write = self.offline_ticket(WRITE, key, params)
        with self.server(offline=True) as port:
            for token, form in ((self.ticket(WRITE, key), multipart(params)),
                                (write, multipart({"content": []})),
                                (self.offline_ticket(WRITE, key, params, tenant_id="other"), multipart(params))):
                status, _, _ = self.request(port, "POST", "/v1/docx/write", token=token, form=form, key=key)
                self.assertEqual(status, 403)
            query = self.offline_ticket(RECEIPT, key, params)
            self.assertEqual(self.request(port, "GET", f"/v1/receipts/{key}", token=query)[0], 404)

            status, _, result = self.request(port, "POST", "/v1/docx/write", token=write, form=multipart(params), key=key)
            self.assertEqual(status, 200, result)
            self.assertEqual(self.request(port, "POST", "/v1/docx/write", token=write, form=multipart(params), key=key)[2], result)
            self.assertEqual(self.request(port, "GET", f"/v1/receipts/{key}", token=query)[2]["result"], result)
            file_id = result["outputFileId"]
            download = f"/v1/files/{file_id}/download"
            file_token = self.offline_ticket(DOWNLOAD, key, params, file_id=file_id)
            status, headers, blob = self.request(port, "GET", download, token=file_token)
            self.assertEqual((status, headers["Content-Type"]), (200, DOCX))
            self.assertTrue(blob.startswith(b"PK"))
            self.assertEqual(self.request(port, "GET", download, token=query)[0], 403)
            self.assertEqual(self.request(port, "GET", download, token=self.offline_ticket(DOWNLOAD, key, params))[0], 403)
            other_file = file_id[:-1] + ("b" if file_id[-1] == "a" else "a")
            self.assertEqual(self.request(port, "GET", f"/v1/files/{other_file}/download", token=file_token)[0], 403)
            other_user = self.offline_ticket(DOWNLOAD, key, params, file_id=file_id, subject="bob")
            self.assertEqual(self.request(port, "GET", download, token=other_user)[0], 404)
            other_release = {"kind": "standalone-app-release", "id": "documents", "version_digest": "sha256:" + "a" * 64}
            wrong_release = self.offline_ticket(DOWNLOAD, key, params, file_id=file_id, resource=other_release)
            self.assertEqual(self.request(port, "GET", download, token=wrong_release)[0], 404)
            read = self.offline_ticket(READ, "offline-read", {}, document=blob, skill="doc_docx_read")
            self.assertEqual(self.request(port, "POST", "/v1/docx/read", token=read, form=multipart({}, blob + b"tampered"))[0], 403)
            status, _, contents = self.request(port, "POST", "/v1/docx/read", token=read, form=multipart({}, blob))
            self.assertEqual(status, 200, contents)
            self.assertIn("Local write", str(contents.get("blocks")))
        with self.server() as port:
            self.assertEqual(self.request(port, "POST", "/v1/docx/write", token=write, form=multipart(params), key=key)[0], 403)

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

    def test_signed_new_read_routes_apply_exact_ticket_format_and_query_cursor(self):
        with TemporaryDirectory() as directory, self.server() as port:
            path = Path(directory)
            cases = (
                ("xlsx/read", "doc_xlsx_read", XLSX, spreadsheet, {"sheet": "巡检", "range": "A1:C2"}),
                ("pdf/extract", "doc_pdf_extract", PDF, pdf_report, {"pages": [1, 2]}),
                ("pptx/read", "doc_pptx_read", PPTX, presentation, {"limit": 1}),
            )
            for route, skill, mime, fixture, params in cases:
                with self.subTest(route=route):
                    source = path / ("synthetic." + route.split("/")[0])
                    fixture(source)
                    data = source.read_bytes()
                    endpoint = "/v1/" + route
                    action = "doc-toolkit." + route.replace("/", ".")
                    form = multipart(params, data, filename=source.name, content_type=mime)
                    token = self.ticket(action, skill, skill=skill)
                    status, _, output = self.request(port, "POST", endpoint, token=token, form=form)
                    self.assertEqual(status, 200, output)
                    preview = self.request(port, "POST", "/v1/preview",
                                           token=self.preview_ticket(skill, action=DOCUMENT_PREVIEW), form=form)
                    self.assertEqual((preview[0], preview[2]["operation"]), (200, route.split("/")[1]))
                    if route == "xlsx/read":
                        cells = output["sheets"][0]["cells"]
                        self.assertEqual([cell["type"] for cell in cells], ["text", "number", "formula", "text", "boolean", "text"])
                    elif route == "pdf/extract":
                        self.assertIn("Inspection passed", output["pages"][0]["text"])
                        self.assertEqual(output["pages"][1]["text"], "")
                    else:
                        self.assertEqual([slide["no"] for slide in output["slides"]], [1])
                        next_params = {**params, "cursor": output["meta"]["nextCursor"]}
                        next_form = multipart(next_params, data, filename=source.name, content_type=mime)
                        denied = self.request(port, "POST", endpoint,
                                              token=self.ticket(action, "other-reader", skill=skill, subject="bob"), form=next_form)
                        self.assertEqual((denied[0], denied[2]["code"]), (400, "CURSOR_INVALID"))
                        next_page = self.request(port, "POST", endpoint, token=token, form=next_form)
                        self.assertEqual([slide["no"] for slide in next_page[2]["slides"]], [2])
                    wrong_skill = self.ticket(action, "wrong-skill", skill="doc_docx_read")
                    wrong_prefix = self.ticket(action, "wrong-prefix", skill=skill, prefix="docx_")
                    for denied_token in (wrong_skill, wrong_prefix):
                        denied = self.request(port, "POST", endpoint, token=denied_token, form=form)
                        self.assertEqual((denied[0], denied[2]["code"]), (403, "NO_PERMISSION"))
                    wrong_mime = self.request(port, "POST", endpoint, token=token, form=multipart(params, data))
                    self.assertEqual((wrong_mime[0], wrong_mime[2]["code"]), (415, "FORMAT_UNSUPPORTED"))
                    invalid = self.request(port, "POST", endpoint, token=token,
                                           form=multipart(params, b"damaged", filename=source.name, content_type=mime))
                    self.assertEqual((invalid[0], invalid[2]["code"]), (400, "DOCUMENT_INVALID"))

    def test_xlsx_write_and_preview_are_separate_and_preserve_workbook_receipt(self):
        skill = "doc_xlsx_write"
        write_path = "/v1/xlsx/write"
        preview_path = "/v1/preview"
        write = "doc-toolkit.xlsx.write"
        params = {"sheets": [{"name": "巡检", "cells": [{"row": 1, "column": 1, "type": "text", "value": "保留"}]}]}
        with TemporaryDirectory() as directory:
            location = Path(directory)
            state = location / "live"
            source = location / "template.xlsx"
            spreadsheet(source)
            preview = self.preview_ticket(skill, action=DOCUMENT_PREVIEW)
            no_template = multipart(params)
            template = multipart(params, source.read_bytes(), filename=source.name, content_type=XLSX)
            with self.server(state=state) as port:
                check = self.request(port, "POST", preview_path, token=preview, form=template)
                self.assertEqual((check[0], check[2]["operation"]), (200, "write"))
                self.assertEqual(set(check[2]), {"ok", "previewId", "operation", "skillVersionId", "contractSha256"})
                for endpoint, token in ((write_path, preview), ("/v1/docx/preview", preview),
                                        (preview_path, self.preview_ticket("doc_docx_write", action=DOCUMENT_PREVIEW))):
                    denied = self.request(port, "POST", endpoint, token=token, form=template)
                    self.assertEqual((denied[0], denied[2]["code"]), (403, "NO_PERMISSION"))
                with closing(sqlite3.connect(state / "document-receipts.sqlite")) as db:
                    self.assertEqual(db.execute("select count(*) from document_receipt").fetchone(), (0,))
                for request_id, form in (("xlsx-new", no_template), ("xlsx-template", template)):
                    token = self.ticket(write, request_id, skill=skill)
                    actual = self.request(port, "POST", write_path, token=token, form=form, key=request_id, prefix="doc_")
                    self.assertEqual(actual[0], 200, actual[2])
                    output = actual[2]
                    replay = self.request(port, "POST", write_path, token=token, form=form, key=request_id, prefix="doc_")
                    self.assertEqual(replay[2], output)
                    receipt = self.request(port, "GET", "/v1/receipts/" + request_id,
                                           token=self.ticket(RECEIPT, request_id, skill=skill), prefix="doc_")
                    self.assertEqual(receipt[2]["result"], output)
                    file_path = "/v1/files/" + output["outputFileId"] + "/download"
                    fetch = self.request(port, "GET", file_path, token=self.ticket(DOWNLOAD, request_id, skill=skill))
                    self.assertEqual((fetch[0], fetch[1]["Content-Type"], fetch[1]["Content-Disposition"]),
                                     (200, XLSX, 'attachment; filename="document.xlsx"'))
                    self.assertEqual((output["mime"], output["filename"], output["size"], output["sha256"]),
                                     (XLSX, "document.xlsx", len(fetch[2]), hashlib.sha256(fetch[2]).hexdigest()))
                    with closing(load_workbook(io.BytesIO(fetch[2]), data_only=False)) as book:
                        self.assertEqual(book["巡检"]["A1"].value, "保留")
                        if form is template:
                            self.assertIs(book["巡检"]["A1"].font.bold, True)
                    denied = self.request(port, "GET", file_path,
                                          token=self.ticket(DOWNLOAD, request_id, skill=skill, tenant="elsewhere"))
                    self.assertEqual(denied[0], 404)
                    wrong_operation = self.request(port, "GET", file_path,
                                                   token=self.ticket(DOWNLOAD, request_id, skill="doc_xlsx_read"))
                    self.assertEqual(wrong_operation[0], 403)

    def test_additional_formats_apply_processing_and_document_limits(self):
        with TemporaryDirectory() as directory:
            source = Path(directory) / "local.pdf"
            pdf_report(source)
            action, skill = "doc-toolkit.pdf.extract", "doc_pdf_extract"
            token = self.ticket(action, "bounded-pdf", skill=skill)
            limited = {**self.limits, "pdf": {**self.limits["pdf"], "maxPagesPerRequest": 1}}
            with self.server(limits=limited) as port:
                reply = self.request(port, "POST", "/v1/pdf/extract", token=token,
                                     form=multipart({"pages": [1, 2]}, source.read_bytes(), filename="local.pdf", content_type=PDF))
                self.assertEqual((reply[0], reply[2]["code"]), (413, "LIMIT_EXCEEDED"))
            limited = {**self.limits, "worker": {**self.limits["worker"], "longProcessingSeconds": 0.001}}
            with self.server(limits=limited) as port:
                reply = self.request(port, "POST", "/v1/pdf/extract", token=token,
                                     form=multipart({"pages": [1]}, source.read_bytes(), filename="local.pdf", content_type=PDF))
                self.assertEqual((reply[0], reply[2]["code"]), (504, "TOOL_TIMEOUT"))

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
