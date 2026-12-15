import json
import re
from dataclasses import dataclass
from datetime import UTC, datetime


DOCX = "application/vnd.openxmlformats-officedocument.wordprocessingml.document"
XLSX = "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"
PDF = "application/pdf"
PPTX = "application/vnd.openxmlformats-officedocument.presentationml.presentation"
AUDIENCE = "urn:agent-platform:service:doc-toolkit"
REQUEST_ID = re.compile(r"docx?_[a-f0-9]{64}")
PREVIEW_ID = re.compile(r"docprev_[a-f0-9]{64}")
DOCX_PREVIEW = "doc-toolkit.docx.preview"
DOCUMENT_PREVIEW = "doc-toolkit.preview"
RECEIPT = "doc-toolkit.receipt.read"
DOWNLOAD = "doc-toolkit.file.read"
FILE_ID = re.compile(r"f_[a-f0-9]{32}")
SHA256 = re.compile(r"[a-f0-9]{64}")


@dataclass(frozen=True)
class DocumentOperation:
    key: str
    mime: str

    @property
    def format(self):
        return self.key.split(".", 1)[0]

    @property
    def verb(self):
        return self.key.split(".", 1)[1]

    @property
    def writes(self):
        return self.verb == "write"

    @property
    def skill_code(self):
        return "doc_" + self.key.replace(".", "_")

    @property
    def action(self):
        return "doc-toolkit." + self.key

    @property
    def path(self):
        return "/v1/" + self.key.replace(".", "/")

    @property
    def filename(self):
        return "document." + self.format

    @property
    def request_prefix(self):
        return "docx_" if self.format == "docx" else "doc_"

    @property
    def preview_action(self):
        return DOCX_PREVIEW if self.format == "docx" else DOCUMENT_PREVIEW


OPERATIONS = tuple(DocumentOperation(key, mime) for key, mime in (
    ("docx.read", DOCX), ("docx.write", DOCX), ("xlsx.read", XLSX), ("xlsx.write", XLSX),
    ("pdf.extract", PDF), ("pptx.read", PPTX),
))
OPERATIONS_BY_PATH = {operation.path: operation for operation in OPERATIONS}
OPERATIONS_BY_SKILL = {operation.skill_code: operation for operation in OPERATIONS}
OPERATIONS_BY_KEY = {operation.key: operation for operation in OPERATIONS}

MESSAGES = {
    "DOCUMENT_INVALID": "The document or its parameters are invalid.",
    "FORMAT_UNSUPPORTED": "The requested document format is unsupported.",
    "LIMIT_EXCEEDED": "A document processing limit was exceeded.",
    "CURSOR_INVALID": "The cursor does not match this request.",
    "NO_PERMISSION": "A service ticket with the required scope is required.",
    "DOCUMENT_NOT_FOUND": "The document was not found.",
    "WRITE_RECEIPT_NOT_FOUND": "The write receipt was not found.",
    "WRITE_REQUEST_CONFLICT": "The write request cannot be sent again.",
    "WRITE_IN_PROGRESS": "The write request is awaiting a final result.",
    "TOOL_TIMEOUT": "The document processing deadline was exceeded.",
    "DEPENDENCY_UNAVAILABLE": "The document service could not complete the request.",
    "QUOTA": "The document service has no remaining capacity.",
}


class PublicError(Exception):
    def __init__(self, status, code):
        super().__init__(code)
        self.status = status
        self.code = code

    def response(self):
        return {"code": self.code, "message": MESSAGES[self.code]}


def _unique_object(items):
    data = {}
    for key, value in items:
        if key in data:
            raise ValueError("duplicate JSON key")
        data[key] = value
    return data


def _invalid_constant(_):
    raise ValueError("invalid JSON number")


def json_object(raw):
    data = json.loads(raw.decode("utf-8"), object_pairs_hook=_unique_object, parse_constant=_invalid_constant)
    if not isinstance(data, dict):
        raise ValueError("a JSON object is required")
    return data


def json_bytes(value):
    return json.dumps(value, ensure_ascii=False, allow_nan=False, sort_keys=True, separators=(",", ":")).encode("utf-8")


def utc_text(timestamp):
    return datetime.fromtimestamp(timestamp, tz=UTC).isoformat().replace("+00:00", "Z")
