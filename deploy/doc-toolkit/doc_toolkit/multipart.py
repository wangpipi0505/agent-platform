import hashlib
import re
from contextlib import ExitStack

from python_multipart import MultipartParser
from python_multipart.exceptions import MultipartParseError
from python_multipart.multipart import parse_options_header

from .protocol import PublicError, json_object


BOUNDARY = re.compile(rb"[A-Za-z0-9'()+_,./:=?\-]{1,70}")
HEADER_BOUND = 4096


class _Form:
    def __init__(self, files, upload, limits, content_type):
        self._files = files
        self._upload = upload
        self._limits = limits
        self._content_type = content_type.encode("ascii")
        self._seen = set()
        self._headers = {}
        self._name = bytearray()
        self._value = bytearray()
        self._part = None
        self._size = 0
        self._target = None
        self._declared_size = None
        self.params = bytearray()
        self.file_hash = None
        self.ended = False

    def callbacks(self):
        return {
            "on_part_begin": self.new_part,
            "on_header_field": self.header_field,
            "on_header_value": self.header_value,
            "on_header_end": self.header_end,
            "on_headers_finished": self.headers_finished,
            "on_part_data": self.part_data,
            "on_part_end": self.part_end,
            "on_end": self.end,
        }

    def new_part(self):
        if len(self._seen) >= self._limits["maxParts"]:
            raise PublicError(413, "LIMIT_EXCEEDED")
        self._headers.clear()
        self._part = None
        self._size = 0
        self._declared_size = None

    def header_field(self, data, start, end):
        self._name.extend(data[start:end])
        if len(self._name) > 64:
            raise PublicError(413, "LIMIT_EXCEEDED")

    def header_value(self, data, start, end):
        self._value.extend(data[start:end])
        if len(self._value) > HEADER_BOUND:
            raise PublicError(413, "LIMIT_EXCEEDED")

    def header_end(self):
        name = bytes(self._name).lower()
        if name not in {b"content-disposition", b"content-type", b"content-length"} or name in self._headers:
            raise PublicError(400, "DOCUMENT_INVALID")
        self._headers[name] = bytes(self._value)
        self._name.clear()
        self._value.clear()

    def headers_finished(self):
        disposition, options = parse_options_header(self._headers.get(b"content-disposition", b""))
        part = options.get(b"name")
        if disposition.lower() != b"form-data" or part not in {b"params", b"file"} or part in self._seen:
            raise PublicError(400, "DOCUMENT_INVALID")
        self._part = part
        self._seen.add(part)
        declared_size = self._headers.get(b"content-length")
        if declared_size is not None:
            if not declared_size.isdigit() or len(declared_size) > 9:
                raise PublicError(400, "DOCUMENT_INVALID")
            self._declared_size = int(declared_size)
        media, parameters = parse_options_header(self._headers.get(b"content-type", b""))
        if part == b"params":
            if b"filename" in options or media.lower() not in {b"", b"text/plain", b"application/json"}:
                raise PublicError(400, "DOCUMENT_INVALID")
            if parameters.get(b"charset", b"utf-8").lower() != b"utf-8":
                raise PublicError(400, "DOCUMENT_INVALID")
        else:
            if not options.get(b"filename") or media.lower() != self._content_type or parameters:
                raise PublicError(415, "FORMAT_UNSUPPORTED")
            self._target = self._files.enter_context(self._upload.open("xb"))
            self.file_hash = hashlib.sha256()

    def part_data(self, data, start, end):
        self._size += end - start
        if self._part == b"params":
            if self._size > self._limits["maxParamsBytes"]:
                raise PublicError(413, "LIMIT_EXCEEDED")
            self.params.extend(data[start:end])
        else:
            if self._size > self._limits["maxInputFileBytes"]:
                raise PublicError(413, "LIMIT_EXCEEDED")
            segment = data[start:end]
            self._target.write(segment)
            self.file_hash.update(segment)

    def part_end(self):
        if self._declared_size is not None and self._declared_size != self._size:
            raise PublicError(400, "DOCUMENT_INVALID")
        if self._target is not None:
            self._target.close()
            self._target = None

    def end(self):
        self.ended = True


def read_form(environ, upload, limits, file_type):
    try:
        length = int(environ.get("CONTENT_LENGTH", ""))
    except ValueError as exc:
        raise PublicError(400, "DOCUMENT_INVALID") from exc
    if length <= 0:
        raise PublicError(400, "DOCUMENT_INVALID")
    if length > limits["maxRequestBytes"]:
        raise PublicError(413, "LIMIT_EXCEEDED")
    content_type = environ.get("CONTENT_TYPE", "")
    if len(content_type) > 512:
        raise PublicError(400, "DOCUMENT_INVALID")
    media, options = parse_options_header(content_type)
    boundary = options.get(b"boundary", b"")
    if media.lower() != b"multipart/form-data" or not BOUNDARY.fullmatch(boundary):
        raise PublicError(415, "FORMAT_UNSUPPORTED")
    try:
        with ExitStack() as files:
            form = _Form(files, upload, limits, file_type)
            parser = MultipartParser(boundary, form.callbacks())
            remaining = length
            while remaining:
                chunk = environ["wsgi.input"].read(min(65536, remaining))
                if not chunk:
                    raise PublicError(400, "DOCUMENT_INVALID")
                parser.write(chunk)
                remaining -= len(chunk)
            parser.finalize()
            if not form.ended or not form.params:
                raise PublicError(400, "DOCUMENT_INVALID")
            parsed = json_object(bytes(form.params))
            digest = form.file_hash.hexdigest() if form.file_hash else None
            params_digest = hashlib.sha256(form.params).hexdigest()
    except (MultipartParseError, ValueError, UnicodeError, RecursionError) as exc:
        raise PublicError(400, "DOCUMENT_INVALID") from exc
    return parsed, digest, params_digest
