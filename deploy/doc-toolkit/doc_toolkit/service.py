import base64
import hashlib
import hmac
import logging
import os
import re
import subprocess
import sys
from dataclasses import dataclass
from http import HTTPStatus
from pathlib import Path
from tempfile import TemporaryDirectory
from threading import BoundedSemaphore
from time import time

from .docx_document import read_parameters, write_parameters
from .multipart import read_form
from .protocol import DOCX, DOCX_PREVIEW, FILE_ID, MESSAGES, REQUEST_ID, PublicError, json_bytes, json_object
from .spool import Spool
from .tickets import TicketVerifier


VERSION = "1.0.0"
PACKAGE_DIR = Path(__file__).resolve().parents[1]
RECEIPT_PATH = re.compile(f"/v1/receipts/({REQUEST_ID.pattern})")
FILE_PATH = re.compile(f"/v1/files/({FILE_ID.pattern})/download")
CURSOR = re.compile(r"[A-Za-z0-9_-]{48}")
LOG = logging.getLogger(__name__)


@dataclass(frozen=True)
class Config:
    issuer: str
    caller: str
    jwks_file: Path
    state_dir: Path


def load_limits(path):
    return json_object(path.read_bytes())


def create_application(config, limits):
    return DocumentService(config, limits)


class DocumentService:
    def __init__(self, config, limits):
        self.limits = limits
        self.tickets = TicketVerifier(config.issuer, config.caller, config.jwks_file)
        self.spool = Spool(config.state_dir, config.issuer, config.caller, limits)
        self.slots = BoundedSemaphore(limits["worker"]["maxConcurrentOperations"])

    def __call__(self, environ, start_response):
        code = "OK"
        try:
            status, media, body, extra = self.dispatch(environ)
        except PublicError as error:
            code = error.code
            status, media, body, extra = error.status, "application/json", json_bytes(error.response()), []
        except Exception as error:
            # Exception text can include document data, local paths or credentials.
            LOG.error("document_request_failed error_type=%s", type(error).__name__)
            error = PublicError(503, "DEPENDENCY_UNAVAILABLE")
            code = error.code
            status, media, body, extra = error.status, "application/json", json_bytes(error.response()), []
        audit = environ.get("doc_toolkit.audit")
        if audit:
            LOG.info("document_request action=%s request_id=%s owner_digest=%s status=%d code=%s", *audit, status, code)
        headers = [
            ("Content-Type", media),
            ("Content-Length", str(len(body))),
            ("Cache-Control", "no-store"),
            ("X-Content-Type-Options", "nosniff"),
            *extra,
        ]
        start_response(f"{status} {HTTPStatus(status).phrase}", headers)
        return [body]

    def dispatch(self, environ):
        method, path = environ["REQUEST_METHOD"], environ["PATH_INFO"]
        if environ.get("QUERY_STRING"):
            raise PublicError(400, "DOCUMENT_INVALID")
        if method == "GET" and path == "/healthz":
            return _json_response({"status": "ready", "version": VERSION})
        if method == "POST" and path == "/v1/docx/preview":
            return self.process(environ, "preview", self._authorize(environ, DOCX_PREVIEW))
        if method == "POST" and path in {"/v1/docx/read", "/v1/docx/write"}:
            operation = path.rsplit("/", 1)[1]
            grant = self._authorize(environ, f"doc-toolkit.docx.{operation}")
            return self.process(environ, operation, grant)
        if method == "GET":
            receipt = RECEIPT_PATH.fullmatch(path)
            if receipt:
                grant = self._authorize(environ, "doc-toolkit.receipt.read")
                if receipt[1] != grant.request_id:
                    raise PublicError(403, "NO_PERMISSION")
                return _json_response(self.spool.receipt(grant))
            file = FILE_PATH.fullmatch(path)
            if file:
                grant = self._authorize(environ, "doc-toolkit.file.read")
                return 200, DOCX, self.spool.download(grant, file[1]), [("Content-Disposition", 'attachment; filename="document.docx"')]
        raise PublicError(404, "DOCUMENT_NOT_FOUND")

    def _authorize(self, environ, action):
        grant = self.tickets.authorize(environ.get("HTTP_AUTHORIZATION", ""), action)
        owner_hash = hashlib.sha256(json_bytes([grant.issuer, grant.caller, grant.tenant, grant.principal])).hexdigest()
        environ["doc_toolkit.audit"] = (action, grant.request_id, owner_hash)
        return grant

    def process(self, environ, operation, grant):
        if operation == "preview" and "HTTP_IDEMPOTENCY_KEY" in environ:
            raise PublicError(400, "DOCUMENT_INVALID")
        if operation == "write":
            request_id = environ.get("HTTP_IDEMPOTENCY_KEY", "")
            if not REQUEST_ID.fullmatch(request_id) or request_id != grant.request_id:
                raise PublicError(403, "NO_PERMISSION")
        if not self.slots.acquire(blocking=False):
            raise PublicError(429, "QUOTA")
        try:
            with TemporaryDirectory(prefix="doc-toolkit-") as directory:
                work = Path(directory)
                params, digest = read_form(environ, work / "upload.docx", self.limits["multipart"])
                if operation == "write":
                    return _json_response(self._write(work, grant, params, digest))
                if operation == "preview":
                    return _json_response(self._preview(work, grant, params, digest))
                return _json_response(self._read(work, grant, params, digest))
        finally:
            self.slots.release()

    def _write(self, work, grant, params, digest):
        write_parameters(params, digest is not None, self.limits)
        fingerprint = hashlib.sha256(json_bytes(["docx.write", params, digest])).hexdigest()
        cached = self.spool.claim(grant, fingerprint)
        if cached is not None:
            return cached
        try:
            content = self._render_docx(work, grant, params, digest is not None)
        except PublicError:
            # The child can only write in the request's private directory and is now stopped.
            # This path still precedes the one transaction that can publish output.
            self.spool.not_applied(grant)
            raise
        return self.spool.complete(grant, content)

    def _render_docx(self, work, grant, params, has_template):
        work_order = {"operation": "write", "params": params, "hasTemplate": has_template}
        self._run_worker(work, grant, work_order, "longProcessingSeconds")
        with (work / "output.docx").open("rb") as output:
            content = output.read(self.limits["responses"]["maxOutputFileBytes"] + 1)
        if not content or len(content) > self.limits["responses"]["maxOutputFileBytes"]:
            raise PublicError(413, "LIMIT_EXCEEDED")
        return content

    def _preview(self, work, grant, params, digest):
        # Reuse the parser/renderer and limits, then discard all work with the private directory.
        # Preview grants cannot claim a persisted write or issue a file or receipt identifier.
        if grant.skill_code == "doc_docx_write":
            write_parameters(params, digest is not None, self.limits)
            self._render_docx(work, grant, params, digest is not None)
            operation = "write"
        else:
            limit, cursor = read_parameters(params, self.limits)
            if digest is None or cursor is not None:
                raise PublicError(400, "DOCUMENT_INVALID")
            self._run_worker(work, grant, {"operation": "read", "start": 0, "limit": limit}, "shortProcessingSeconds")
            operation = "read"
        return {"ok": True, "previewId": grant.request_id, "operation": operation,
                "skillVersionId": grant.skill_version_id, "contractSha256": grant.contract_sha256}

    def _read(self, work, grant, params, digest):
        if digest is None:
            raise PublicError(400, "DOCUMENT_INVALID")
        limit, cursor = read_parameters(params, self.limits)
        scope = json_bytes(["docx.read", grant.caller, grant.tenant, grant.principal, grant.resource_digest, digest, limit])
        start = 0 if cursor is None else self._decode_cursor(cursor, scope)
        work_order = {"operation": "read", "start": start, "limit": limit}
        result = self._run_worker(work, grant, work_order, "shortProcessingSeconds")
        if not result["meta"]["complete"]:
            result["meta"]["nextCursor"] = self._cursor(start + len(result["blocks"]), scope)
        return result

    def _run_worker(self, work, grant, request, budget):
        grant.require_live()
        request["limits"] = self.limits
        (work / "request.json").write_bytes(json_bytes(request))
        timeout = min(self.limits["worker"][budget], grant.expires_at - time())
        if timeout <= 0:
            raise PublicError(401, "NO_PERMISSION")
        # The parser process receives no deployment environment or service credential.
        environment = {
            name: os.environ[name]
            for name in ("SYSTEMROOT", "WINDIR", "PATH", "TEMP", "TMP", "TMPDIR", "LANG")
            if name in os.environ
        }
        environment["PYTHONDONTWRITEBYTECODE"] = "1"
        try:
            process = subprocess.run(
                [sys.executable, "-m", "doc_toolkit.worker", str(work)],
                cwd=PACKAGE_DIR, env=environment, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL,
                timeout=timeout, check=False,
            )
        except subprocess.TimeoutExpired as exc:
            raise PublicError(504, "TOOL_TIMEOUT") from exc
        if process.returncode:
            raise PublicError(503, "DEPENDENCY_UNAVAILABLE")
        with (work / "result.json").open("rb") as result:
            raw = result.read(self.limits["responses"]["maxJsonBytes"] + 1)
        if len(raw) > self.limits["responses"]["maxJsonBytes"]:
            raise PublicError(413, "LIMIT_EXCEEDED")
        value = json_object(raw)
        if "error" in value:
            if value["error"] not in MESSAGES or value.get("status") not in {400, 413, 415}:
                raise PublicError(503, "DEPENDENCY_UNAVAILABLE")
            raise PublicError(value["status"], value["error"])
        return value

    def _cursor(self, position, scope):
        offset = position.to_bytes(4, "big")
        signature = hmac.digest(self.spool.cursor_key, scope + offset, "sha256")
        return base64.urlsafe_b64encode(offset + signature).decode("ascii")

    def _decode_cursor(self, cursor, scope):
        if not isinstance(cursor, str) or not CURSOR.fullmatch(cursor):
            raise PublicError(400, "CURSOR_INVALID")
        position = int.from_bytes(base64.urlsafe_b64decode(cursor)[:4], "big")
        if position == 0 or not hmac.compare_digest(self._cursor(position, scope), cursor):
            raise PublicError(400, "CURSOR_INVALID")
        return position


def _json_response(value):
    return 200, "application/json", json_bytes(value), []
