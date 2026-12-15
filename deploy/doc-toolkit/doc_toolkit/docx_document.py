import posixpath
import re
import stat
from collections import Counter
from urllib.parse import unquote, urlsplit
from zipfile import ZIP_DEFLATED, ZIP_STORED, BadZipFile, ZipFile

from defusedxml.ElementTree import fromstring
from defusedxml.common import DefusedXmlException
from docx import Document
from docx.shared import Mm
from docx.table import Table
from lxml.etree import LxmlError
from xml.etree.ElementTree import ParseError

from .protocol import PublicError, json_bytes


WORD = "{http://schemas.openxmlformats.org/wordprocessingml/2006/main}"
TYPE = "{http://schemas.openxmlformats.org/package/2006/content-types}"
REL = "{http://schemas.openxmlformats.org/package/2006/relationships}"
MAIN = "application/vnd.openxmlformats-officedocument.wordprocessingml.document.main+xml"
PLACEHOLDER = re.compile(r"\{\{([A-Za-z][A-Za-z0-9_]{0,63})\}\}")
PLACEHOLDER_NAME = re.compile(r"[A-Za-z][A-Za-z0-9_]{0,63}")
XML_TEXT = re.compile(r"[\x09\x0a\x0d\x20-\ud7ff\ue000-\ufffd\U00010000-\U0010ffff]*")
HEADING = re.compile(r"Heading([1-6])")
CURSOR_WIDTH = 48
ACTIVE_WORD_ELEMENTS = {WORD + tag for tag in ("fldSimple", "fldChar", "instrText", "object", "altChunk")}
WORD_GRID_VALUES = {WORD + "gridSpan", WORD + "gridBefore", WORD + "gridAfter"}


def _invalid():
    return PublicError(400, "DOCUMENT_INVALID")


def _limit():
    return PublicError(413, "LIMIT_EXCEEDED")


def _validate_zip(entries, limits, main_part="word/document.xml"):
    if len(entries) > limits["maxMembers"]:
        raise _limit()
    names = set()
    seen = set()
    inflated = 0
    for item in entries:
        name = item.filename
        normalized = name.rstrip("/")
        if (
            not normalized or item.orig_filename != name
            or any(part in {"", ".", ".."} for part in normalized.split("/"))
            or "\\" in name or ":" in name
            or stat.S_IFMT(item.external_attr >> 16) == stat.S_IFLNK
            or item.flag_bits & 1
            or item.compress_type not in {ZIP_STORED, ZIP_DEFLATED}
            or normalized.casefold() in seen
            or any(part.casefold() in {"embeddings", "activex"} for part in name.split("/"))
            or posixpath.basename(normalized).casefold().startswith("vbaproject")
        ):
            raise _invalid()
        seen.add(normalized.casefold())
        if not item.is_dir():
            names.add(name)
        inflated += item.file_size
        if (
            item.file_size > limits["maxEntryInflatedBytes"]
            or inflated > limits["maxTotalInflatedBytes"]
            or item.file_size > max(item.compress_size, 1) * limits["maxExpansionRatio"]
        ):
            raise _limit()
    if not {"[Content_Types].xml", "_rels/.rels", main_part} <= names:
        raise _invalid()
    return names


def _member(archive, item, remaining, limits):
    collect = item.filename.casefold().endswith((".xml", ".rels"))
    data = bytearray()
    size = 0
    with archive.open(item) as stream:
        for chunk in iter(lambda: stream.read(65536), b""):
            size += len(chunk)
            if size > min(remaining, limits["maxEntryInflatedBytes"], item.file_size):
                raise _limit()
            if collect:
                data.extend(chunk)
    if size != item.file_size:
        raise _invalid()
    return (size, fromstring(bytes(data), forbid_dtd=True) if collect else None)


def _validate_relationships(xml, path, names):
    if xml.tag != REL + "Relationships":
        raise _invalid()
    base = "" if path == "_rels/.rels" else posixpath.dirname(posixpath.dirname(path))
    ids = set()
    for relation in xml:
        target = urlsplit(unquote(relation.attrib.get("Target", "")))
        mode = relation.attrib.get("TargetMode", "Internal")
        relation_id = relation.attrib.get("Id", "")
        if (
            relation.tag != REL + "Relationship" or mode != "Internal" or not target.path
            or target.scheme or target.netloc or target.query or "\\" in target.path
            or not relation_id or relation_id in ids
        ):
            raise _invalid()
        ids.add(relation_id)
        destination = target.path.lstrip("/") if target.path.startswith("/") else posixpath.join(base, target.path)
        if posixpath.normpath(destination) not in names:
            raise _invalid()


def _validate_content_types(xml):
    if xml.tag != TYPE + "Types":
        raise _invalid()
    if [part.attrib.get("ContentType") for part in xml if part.attrib.get("PartName") == "/word/document.xml"] != [MAIN]:
        raise PublicError(415, "FORMAT_UNSUPPORTED")
    for part in xml:
        media = part.attrib.get("ContentType", "").casefold()
        if any(active in media for active in ("macroenabled", "vbaproject", "activex", "oleobject")):
            raise PublicError(415, "FORMAT_UNSUPPORTED")


def _word_markup(xml, placeholders, max_columns):
    # Persisted templates must remain passive when opened after download. Reject fields
    # and active objects even when a parser could read their visible text safely.
    for element in xml.iter():
        if element.tag in ACTIVE_WORD_ELEMENTS:
            raise PublicError(415, "FORMAT_UNSUPPORTED")
        if element.tag in WORD_GRID_VALUES:
            value = element.attrib.get(WORD + "val", "")
            if not value.isdecimal() or len(value) > 3 or int(value) > max_columns:
                raise _limit()
    for paragraph in xml.iter(WORD + "p"):
        text = "".join(node.text or "" for node in paragraph.iter(WORD + "t"))
        placeholders.update(PLACEHOLDER.findall(text))


def _open_document(path, limits):
    ooxml = limits["ooxml"]
    placeholders = Counter()
    try:
        with ZipFile(path) as archive:
            entries = archive.infolist()
            names = _validate_zip(entries, ooxml)
            remaining = ooxml["maxTotalInflatedBytes"]
            for item in entries:
                if item.is_dir():
                    continue
                size, xml = _member(archive, item, remaining, ooxml)
                remaining -= size
                if item.filename == "[Content_Types].xml":
                    _validate_content_types(xml)
                elif item.filename.endswith(".rels"):
                    _validate_relationships(xml, item.filename, names)
                elif xml is not None and item.filename.startswith("word/"):
                    _word_markup(xml, placeholders, limits["docx"]["maxTableColumns"])
        return Document(path), placeholders
    except (BadZipFile, DefusedXmlException, ParseError, LxmlError, ValueError, TypeError, KeyError, RuntimeError) as exc:
        raise _invalid() from exc


def _text(value, maximum):
    if not isinstance(value, str) or not XML_TEXT.fullmatch(value):
        raise _invalid()
    if len(value) > maximum:
        raise _limit()
    return value


def read_parameters(params, limits):
    if not params.keys() <= {"limit", "cursor"}:
        raise _invalid()
    limit = params.get("limit", limits["docx"]["maxBlocksPerResponse"])
    if type(limit) is not int or not 1 <= limit <= limits["docx"]["maxBlocksPerResponse"]:
        raise _invalid()
    cursor = params.get("cursor")
    if "cursor" in params and not isinstance(cursor, str):
        raise PublicError(400, "CURSOR_INVALID")
    return limit, cursor


def write_parameters(params, has_template, limits):
    if has_template:
        replacements = params.get("replacements")
        if params.keys() != {"replacements"} or not isinstance(replacements, dict) or not 1 <= len(replacements) <= 64:
            raise _invalid()
        for name, value in replacements.items():
            if not PLACEHOLDER_NAME.fullmatch(name):
                raise _invalid()
            _text(value, 4000)
        return
    blocks = params.get("blocks")
    if params.keys() != {"blocks"} or not isinstance(blocks, list) or not 1 <= len(blocks) <= limits["docx"]["maxBlocksPerResponse"]:
        raise _invalid()
    for block in blocks:
        if not isinstance(block, dict):
            raise _invalid()
        if block.get("type") == "heading" and block.keys() == {"type", "text", "level"}:
            if type(block["level"]) is not int or not 1 <= block["level"] <= 6:
                raise _invalid()
            _text(block["text"], 4000)
        elif block.get("type") == "paragraph" and block.keys() == {"type", "text"}:
            _text(block["text"], 4000)
        elif block.get("type") == "table" and block.keys() == {"type", "rows"}:
            _table_rows(block["rows"], limits)
        else:
            raise _invalid()


def _table_rows(rows, limits):
    if not isinstance(rows, list) or not 1 <= len(rows) <= limits["docx"]["maxTableRows"]:
        raise _invalid()
    width = None
    for row in rows:
        if not isinstance(row, list) or not 1 <= len(row) <= limits["docx"]["maxTableColumns"]:
            raise _invalid()
        width = len(row) if width is None else width
        if len(row) != width:
            raise _invalid()
        for cell in row:
            _text(cell, 1000)


def _blocks(document, limits):
    for index, item in enumerate(document.iter_inner_content()):
        if index >= limits["docx"]["maxDocumentBlocks"]:
            raise _limit()
        if isinstance(item, Table):
            if len(item.rows) > limits["docx"]["maxTableRows"] or len(item.columns) > limits["docx"]["maxTableColumns"]:
                raise _limit()
            rows = [[_text(cell.text, 1000) for cell in row.cells] for row in item.rows]
            if any(not row or len(row) > limits["docx"]["maxTableColumns"] for row in rows):
                raise _limit()
            yield {"type": "table", "rows": rows}
        else:
            style = HEADING.fullmatch(item.style.style_id)
            text = _text(item.text, 4000)
            yield {"type": "heading", "level": int(style[1]), "text": text} if style else {"type": "paragraph", "text": text}


def _flatten(block):
    if block["type"] != "table":
        return block["text"]
    return "\n".join("\t".join(row) for row in block["rows"])


def read_document(path, start, limit, limits):
    document, _ = _open_document(path, limits)
    blocks = []
    text = []
    visible = 0
    total = 0
    page_limit = limits["responses"]["maxJsonBytes"]
    char_limit = limits["responses"]["maxVisibleTextCodePoints"]
    for index, block in enumerate(_blocks(document, limits)):
        total += 1
        if index < start or index != start + len(blocks) or len(blocks) >= limit:
            continue
        value = _flatten(block)
        # The projection carries both structured blocks and plain text.
        visible += 2 * len(value) + 1
        blocks.append(block)
        text.append(value)
        max_blocks = limits["docx"]["maxDocumentBlocks"]
        metadata = {"total": max_blocks, "summary": _summary(len(blocks), max_blocks), "complete": False}
        metadata["nextCursor"] = "x" * CURSOR_WIDTH
        candidate = {"blocks": blocks, "text": "\n".join(text), "meta": metadata}
        if visible > char_limit or len(json_bytes(candidate)) > page_limit:
            blocks.pop()
            text.pop()
            if not blocks:
                raise _limit()
    complete = start + len(blocks) >= total
    if start > total or (start == total and start != 0):
        raise PublicError(400, "CURSOR_INVALID")
    meta = {"total": total, "summary": _summary(len(blocks), total), "complete": complete}
    if not complete:
        meta["nextCursor"] = "x" * CURSOR_WIDTH
    return {"blocks": blocks, "text": "\n".join(text), "meta": meta}


def _summary(count, total):
    return f"{count} of {total} document blocks"


def _new_document(blocks):
    document = Document()
    section = document.sections[0]
    section.page_width, section.page_height = Mm(210), Mm(297)
    for block in blocks:
        if block["type"] == "heading":
            document.add_heading(block["text"], level=block["level"])
        elif block["type"] == "paragraph":
            document.add_paragraph(block["text"])
        else:
            rows = block["rows"]
            table = document.add_table(rows=len(rows), cols=len(rows[0]))
            for table_row, row in zip(table.rows, rows, strict=True):
                for cell, text in zip(table_row.cells, row, strict=True):
                    cell.text = text
    return document


def _paragraphs(document, limits):
    yield from document.paragraphs
    for table in document.tables:
        if len(table.rows) > limits["docx"]["maxTableRows"] or len(table.columns) > limits["docx"]["maxTableColumns"]:
            raise _limit()
        visited = set()
        for row in table.rows:
            for cell in row.cells:
                if cell._tc not in visited:
                    visited.add(cell._tc)
                    yield from cell.paragraphs


def _replace_paragraph(paragraph, matches, replacements):
    offsets = []
    position = 0
    for run in paragraph.runs:
        finish = position + len(run.text)
        offsets.append((position, finish, run))
        position = finish
    if paragraph.text != "".join(run.text for run in paragraph.runs):
        raise _invalid()
    for match in reversed(matches):
        start, end = match.span()
        for begin, finish, run in offsets:
            if start >= finish or end <= begin:
                continue
            if any(child.tag not in {WORD + "rPr", WORD + "t"} for child in run._r):
                raise _invalid()
            # Later replacements do not change positions to their left within the runs.
            prefix = run.text[:start - begin] if begin <= start else ""
            suffix = run.text[end - begin:] if end <= finish else ""
            replacement = replacements[match[1]] if begin <= start else ""
            run.text = prefix + replacement + suffix


def write_document(template, params, destination, limits):
    if template is None:
        document = _new_document(params["blocks"])
    else:
        document, declared = _open_document(template, limits)
        replacements = params["replacements"]
        supported = Counter()
        collected = []
        for paragraph in _paragraphs(document, limits):
            matches = list(PLACEHOLDER.finditer(paragraph.text))
            if matches:
                collected.append((paragraph, matches))
                supported.update(match[1] for match in matches)
        if supported != declared or supported.keys() != replacements.keys():
            raise _invalid()
        for paragraph, matches in collected:
            _replace_paragraph(paragraph, matches, replacements)
    document.save(destination)
    if destination.stat().st_size > limits["responses"]["maxOutputFileBytes"]:
        raise _limit()
