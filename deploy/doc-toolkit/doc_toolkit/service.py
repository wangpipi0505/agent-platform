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
from .protocol import (DOCUMENT_PREVIEW, DOCX_PREVIEW, DOWNLOAD, FILE_ID, MESSAGES, OPERATIONS_BY_PATH,
                       OPERATIONS_BY_SKILL, RECEIPT, REQUEST_ID, PublicError, json_bytes, json_object)
from .spool import Spool
from .tickets import OfflineTicketVerifier, TicketVerifier


VERSION = "1.0.0"
PACKAGE_DIR = Path(__file__).resolve().parents[1]
RECEIPT_PATH = re.compile(f"/v1/receipts/({REQUEST_ID.pattern})")
FILE_PATH = re.compile(f"/v1/files/({FILE_ID.pattern})/download")
CURSOR = re.compile(r"[A-Za-z0-9_-]{48}")
PREVIEW_PATHS = {"/v1/docx/preview": DOCX_PREVIEW, "/v1/preview": DOCUMENT_PREVIEW}
LOG = logging.getLogger(__name__)


@dataclass(frozen=True)
class Config:
    issuer: str
    caller: str
    jwks_file: Path
    state_dir: Path
    authority_mode: str = "PORTAL"
    offline_tenant: str | None = None
    offline_app: str | None = None


def load_limits(path):
    return json_object(path.read_bytes())


def create_application(config, limits):
    return DocumentService(config, limits)


class DocumentService:
    def __init__(self, config, limits):
        self.limits = limits
        if config.authority_mode == "OFFLINE":
            self.tickets = OfflineTicketVerifier(config.issuer, config.caller, config.jwks_file, config.offline_tenant, config.offline_app)
        elif config.authority_mode == "PORTAL":
            self.tickets = TicketVerifier(config.issuer, config.caller, config.jwks_file)
        else:
            raise ValueError("DOC_TOOLKIT_AUTHORITY_MODE must be PORTAL or OFFLINE")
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
        if method == "POST" and path in PREVIEW_PATHS:
            return self.process(environ, self._authorize(environ, PREVIEW_PATHS[path]), preview=True)
        if method == "POST" and path in OPERATIONS_BY_PATH:
            return self.process(environ, self._authorize(environ, OPERATIONS_BY_PATH[path].action))
        if method == "GET":
            receipt = RECEIPT_PATH.fullmatch(path)
            if receipt:
                grant = self._authorize(environ, RECEIPT)
                if receipt[1] != grant.request_id:
                    raise PublicError(403, "NO_PERMISSION")
                return _json_response(self.spool.receipt(grant))
            file = FILE_PATH.fullmatch(path)
            if file:
                grant = self._authorize(environ, DOWNLOAD)
                if grant.file_id is not None and grant.file_id != file[1]:
                    raise PublicError(403, "NO_PERMISSION")
                operation = OPERATIONS_BY_SKILL[grant.skill_code]
                disposition = f'attachment; filename="{operation.filename}"'
                return 200, operation.mime, self.spool.download(grant, file[1]), [("Content-Disposition", disposition)]
        raise PublicError(404, "DOCUMENT_NOT_FOUND")

    def _authorize(self, environ, action):
        grant = self.tickets.authorize(environ.get("HTTP_AUTHORIZATION", ""), action)
        owner_hash = hashlib.sha256(json_bytes([grant.issuer, grant.caller, grant.tenant, grant.principal])).hexdigest()
        environ["doc_toolkit.audit"] = (action, grant.request_id, owner_hash)
        return grant

    def process(self, environ, grant, *, preview=False):
        operation = OPERATIONS_BY_SKILL[grant.skill_code]
        if preview and "HTTP_IDEMPOTENCY_KEY" in environ:
            raise PublicError(400, "DOCUMENT_INVALID")
        if operation.writes and not preview:
            request_id = environ.get("HTTP_IDEMPOTENCY_KEY", "")
            if not REQUEST_ID.fullmatch(request_id) or request_id != grant.request_id:
                raise PublicError(403, "NO_PERMISSION")
        if not self.slots.acquire(blocking=False):
            raise PublicError(429, "QUOTA")
        try:
            with TemporaryDirectory(prefix="doc-toolkit-") as directory:
                work = Path(directory)
                upload = work / ("upload." + operation.format)
                params, digest, params_digest = read_form(environ, upload, self.limits["multipart"], operation.mime)
                if preview:
                    return _json_response(self._preview(work, grant, operation, params, digest))
                grant.require_payload(params_digest, digest)
                if operation.writes:
                    return _json_response(self._write(work, grant, operation, params, digest))
                return _json_response(self._read(work, grant, operation, params, digest))
        finally:
            self.slots.release()

    def _write(self, work, grant, operation, params, digest):
        if operation.key == "docx.write":
            write_parameters(params, digest is not None, self.limits)
        fingerprint = hashlib.sha256(json_bytes([operation.key, params, digest])).hexdigest()
        cached = self.spool.claim(grant, fingerprint)
        if cached is not None:
            return cached
        try:
            content = self._render_file(work, grant, operation, params, digest is not None)
        except PublicError:
            # The child can only write in the request's private directory and is now stopped.
            # This path still precedes the one transaction that can publish output.
            self.spool.not_applied(grant)
            raise
        return self.spool.complete(grant, content)

    def _render_file(self, work, grant, operation, params, has_template):
        work_order = {"operation": operation.key, "params": params, "hasTemplate": has_template}
        self._run_worker(work, grant, work_order, "longProcessingSeconds")
        with (work / operation.filename).open("rb") as output:
            content = output.read(self.limits["responses"]["maxOutputFileBytes"] + 1)
        if not content or len(content) > self.limits["responses"]["maxOutputFileBytes"]:
            raise PublicError(413, "LIMIT_EXCEEDED")
        return content

    def _preview(self, work, grant, operation, params, digest):
        # Reuse the parser/renderer and limits, then discard all work with the private directory.
        # Preview grants cannot claim a persisted write or issue a file or receipt identifier.
        if operation.writes:
            if operation.key == "docx.write":
                write_parameters(params, digest is not None, self.limits)
            self._render_file(work, grant, operation, params, digest is not None)
        else:
            if digest is None or "cursor" in params:
                raise PublicError(400, "DOCUMENT_INVALID")
            self._run_worker(work, grant, self._read_order(operation, params, 0), _read_budget(operation))
        return {"ok": True, "previewId": grant.request_id, "operation": operation.verb,
                "skillVersionId": grant.skill_version_id, "contractSha256": grant.contract_sha256}

    def _read(self, work, grant, operation, params, digest):
        if digest is None:
            raise PublicError(400, "DOCUMENT_INVALID")
        if operation.key == "docx.read":
            query, cursor = read_parameters(params, self.limits)
        else:
            query = {key: value for key, value in params.items() if key != "cursor"}
            cursor = params.get("cursor")
        scope = json_bytes([operation.key, grant.caller, grant.tenant, grant.principal, grant.resource_digest, digest, query])
        start = 0 if cursor is None else self._decode_cursor(cursor, scope)
        work_order = self._read_order(operation, params, start)
        result = self._run_worker(work, grant, work_order, _read_budget(operation))
        if not result["meta"]["complete"]:
            result["meta"]["nextCursor"] = self._cursor(start + _projected_count(operation, result), scope)
        return result

    def _read_order(self, operation, params, start):
        if operation.key == "docx.read":
            limit = read_parameters(params, self.limits)[0]
            return {"operation": operation.key, "start": start, "limit": limit}
        return {"operation": operation.key, "start": start, "params": params}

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


def _projected_count(operation, result):
    if operation.key == "xlsx.read":
        return len(result["sheets"][0]["cells"])
    items = {"docx.read": "blocks", "pdf.extract": "pages", "pptx.read": "slides"}
    return len(result[items[operation.key]])


def _read_budget(operation):
    return "longProcessingSeconds" if operation.key == "pdf.extract" else "shortProcessingSeconds"
