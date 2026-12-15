import math
import re
from datetime import date, datetime, time, timedelta
from xml.etree.ElementTree import ParseError
from zipfile import BadZipFile, ZipFile

from defusedxml.common import DefusedXmlException
from lxml.etree import LxmlError
from openpyxl import Workbook, load_workbook
from openpyxl.formula import Tokenizer
from openpyxl.formula.tokenizer import Token, TokenizerError
from openpyxl.utils.cell import range_boundaries
from openpyxl.utils.exceptions import InvalidFileException
from pptx import Presentation
from pptx.enum.shapes import MSO_SHAPE_TYPE

from .docx_document import TYPE, _member, _text, _validate_relationships, _validate_zip
from .format_projection import bounded_projection
from .pdf_text import extract_pdf
from .protocol import PublicError


__all__ = ["extract_pdf", "read_pptx", "read_xlsx", "write_xlsx"]

XLSX_MAIN = "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet.main+xml"
PPTX_MAIN = "application/vnd.openxmlformats-officedocument.presentationml.presentation.main+xml"
SHEET_XML = "{http://schemas.openxmlformats.org/spreadsheetml/2006/main}"
SHEET_NAME = re.compile(r"[^\[\]:*?/\\]{1,31}")
COL_ROW = r"[A-Z]{1,3}[1-9][0-9]{0,4}"
RANGE = re.compile(rf"{COL_ROW}(?::{COL_ROW})?")
FORMULA_CELL = r"\$?[A-Z]{1,3}\$?[1-9][0-9]{0,4}"
FORMULA_REF = re.compile(rf"(?:(?:'(?:[^'\[\]!:*/?\\]|'')+'|[\w.]+)!)?({FORMULA_CELL}(?::{FORMULA_CELL})?)", re.IGNORECASE)
FORMULAS = {"ABS", "AND", "AVERAGE", "COUNT", "COUNTA", "IF", "MAX", "MIN", "NOT", "OR", "ROUND", "SUM"}
FORMULA_TAGS = {SHEET_XML + tag for tag in ("f", "definedName", "formula", "formula1", "formula2", "calculatedColumnFormula", "totalsRowFormula")}
ACTIVE_PARTS = {"externallinks", "connections.xml", "querytables", "oleobjects", "externalreferences"}


def _bad():
    return PublicError(400, "DOCUMENT_INVALID")


def _limit():
    return PublicError(413, "LIMIT_EXCEEDED")


def _unsupported():
    return PublicError(415, "FORMAT_UNSUPPORTED")


def _package(path, main_part, expected_type, limits):
    if path.stat().st_size > limits["multipart"]["maxInputFileBytes"]:
        raise _limit()
    ooxml = limits["ooxml"]
    try:
        with ZipFile(path) as archive:
            entries = archive.infolist()
            names = _validate_zip(entries, ooxml, main_part=main_part)
            remaining = ooxml["maxTotalInflatedBytes"]
            for item in entries:
                if item.is_dir():
                    continue
                if ACTIVE_PARTS.intersection(item.filename.casefold().split("/")):
                    raise _unsupported()
                size, xml = _member(archive, item, remaining, ooxml)
                remaining -= size
                if item.filename.endswith(".rels"):
                    _validate_relationships(xml, item.filename, names)
                elif item.filename == "[Content_Types].xml":
                    _content_types(xml, main_part, expected_type)
                elif xml is not None and expected_type == XLSX_MAIN and item.filename.startswith("xl/"):
                    _sheet_markup(xml, limits["xlsx"])
    except (BadZipFile, DefusedXmlException, ParseError, ValueError, TypeError, KeyError, RuntimeError) as exc:
        raise _bad() from exc


def _content_types(xml, main_part, expected):
    if xml.tag != TYPE + "Types":
        raise _bad()
    overrides = [entry.attrib.get("PartName") for entry in xml if entry.attrib.get("ContentType") == expected]
    if overrides != ["/" + main_part]:
        raise _unsupported()
    for entry in xml:
        media = entry.attrib.get("ContentType", "").lower()
        if any(active in media for active in ("macroenabled", "vbaproject", "activex", "oleobject")):
            raise _unsupported()


def _sheet_markup(tree, limits):
    for node in tree.iter():
        if node.tag == SHEET_XML + "c":
            _range(node.attrib.get("r", ""), limits)
        elif node.tag in FORMULA_TAGS:
            if node.attrib.get("t") in {"array", "dataTable"}:
                raise _unsupported()
            if node.text:
                _formula("=" + node.text.removeprefix("="), limits)


def _range(value, limits):
    if not isinstance(value, str) or not RANGE.fullmatch(value):
        raise _bad()
    left, top, right, bottom = range_boundaries(value)
    if right < left or bottom < top:
        raise _bad()
    if right > limits["maxColumns"] or bottom > limits["maxRows"]:
        raise _limit()
    return left, top, right, bottom


def _formula(value, limits):
    if not isinstance(value, str) or not value.startswith("=") or not 2 <= len(value) <= 512:
        raise _bad()
    if not value[1:].strip():
        raise _bad()
    try:
        tokens = Tokenizer(value).items
    except (TokenizerError, IndexError, ValueError) as exc:
        raise _bad() from exc
    for token in tokens:
        if token.type == Token.FUNC and token.subtype == Token.OPEN:
            if token.value[:-1].upper() not in FORMULAS:
                raise _unsupported()
        elif token.type == Token.OPERAND and token.subtype == Token.RANGE:
            reference = FORMULA_REF.fullmatch(token.value)
            if reference is None:
                raise _unsupported()
            _range(reference[1].replace("$", "").upper(), limits)
        elif token.type in {Token.ARRAY, Token.LITERAL}:
            raise _unsupported()
    return value


def _sheet_name(name):
    if not isinstance(name, str) or not SHEET_NAME.fullmatch(name) or name.startswith("'") or name.endswith("'"):
        raise _bad()
    return _text(name, 31)


def _cursor_parameter(params, keys):
    if not params.keys() <= keys | {"cursor"}:
        raise _bad()
    if "cursor" in params and not isinstance(params["cursor"], str):
        raise PublicError(400, "CURSOR_INVALID")


def _sheet_projection(page, left, top, right, bottom):
    rows = page.iter_rows(min_row=top, max_row=bottom, min_col=left, max_col=right)
    for row_no in range(top, bottom + 1):
        cells = next(rows, ())
        for column in range(left, right + 1):
            position = column - left
            cell = cells[position] if position < len(cells) else None
            value = getattr(cell, "value", None)
            if value is None:
                kind = "blank"
            elif type(value) is bool:
                kind = "boolean"
            elif type(value) in (float, int) and math.isfinite(value):
                kind = "number"
            elif isinstance(value, str) and cell.data_type == "f":
                kind = "formula"
            else:
                if not isinstance(value, (str, date, datetime, time, timedelta)):
                    raise _bad()
                kind = "text"
                value = _text(value.isoformat() if isinstance(value, (date, datetime, time)) else str(value), 4000)
            yield {"row": row_no, "column": column, "type": kind, "value": value}


def read_xlsx(path, params, offset, limits):
    _cursor_parameter(params, {"sheet", "range"})
    name = _sheet_name(params.get("sheet"))
    bounded = _range(params.get("range"), limits["xlsx"])
    left, top, right, bottom = bounded
    count = (right - left + 1) * (bottom - top + 1)
    if count > limits["xlsx"]["maxCellsPerRequest"]:
        raise _limit()
    _package(path, "xl/workbook.xml", XLSX_MAIN, limits)
    try:
        with path.open("rb") as input_file:
            workbook = load_workbook(input_file, read_only=True, data_only=False, keep_links=False)
            try:
                if len(workbook.sheetnames) > limits["xlsx"]["maxSheets"]:
                    raise _limit()
                if name not in workbook or workbook[name] not in workbook.worksheets:
                    raise _bad()
                return bounded_projection(
                    _sheet_projection(workbook[name], *bounded), offset=offset, total=count, maximum=count, unit="cells",
                    wrap=lambda cells: {"sheets": [{"name": name, "cells": cells}]},
                    text_size=lambda cell: len(cell["value"]) if isinstance(cell["value"], str) else 0,
                    response_limits=limits["responses"],
                )
            finally:
                workbook.close()
    except (InvalidFileException, BadZipFile, ParseError, LxmlError, KeyError, TypeError, ValueError, IndexError, OverflowError) as exc:
        raise _bad() from exc


def _typed_cell(item, limits):
    if not isinstance(item, dict) or item.keys() != {"row", "column", "type", "value"}:
        raise _bad()
    row, column, kind, value = [item[field] for field in ("row", "column", "type", "value")]
    if type(row) is not int or type(column) is not int or min(row, column) < 1:
        raise _bad()
    if row > limits["maxRows"] or column > limits["maxColumns"]:
        raise _limit()
    if kind == "formula":
        _formula(value, limits)
    elif kind == "text":
        _text(value, 4000)
    elif not (
        (kind == "boolean" and type(value) is bool)
        or (kind == "blank" and value is None)
        or (kind == "number" and type(value) in (float, int) and abs(value) <= 1e308 and math.isfinite(value))
    ):
        raise _bad()
    return row, column, kind, value


def _sheet_specs(params, limits):
    sheets = params.get("sheets")
    if params.keys() != {"sheets"} or not isinstance(sheets, list) or not 1 <= len(sheets) <= limits["maxSheets"]:
        raise _bad()
    names = set()
    planned = []
    total = 0
    for sheet in sheets:
        if not isinstance(sheet, dict) or sheet.keys() != {"name", "cells"} or not isinstance(sheet["cells"], list):
            raise _bad()
        name = _sheet_name(sheet["name"])
        if name.casefold() in names:
            raise _bad()
        names.add(name.casefold())
        total += len(sheet["cells"])
        if total > limits["maxCellsPerRequest"]:
            raise _limit()
        positions = set()
        cells = []
        for item in sheet["cells"]:
            cell = _typed_cell(item, limits)
            if cell[:2] in positions:
                raise _bad()
            positions.add(cell[:2])
            cells.append(cell)
        planned.append((name, cells))
    return planned


def write_xlsx(template, params, destination, limits):
    planned = _sheet_specs(params, limits["xlsx"])
    if template is not None:
        _package(template, "xl/workbook.xml", XLSX_MAIN, limits)
    try:
        if template:
            with template.open("rb") as input_file:
                workbook = load_workbook(input_file, data_only=False, keep_links=False)
        else:
            workbook = Workbook()
            workbook.remove(workbook.active)
        try:
            if template:
                existing = {sheet.title for sheet in workbook.worksheets}
                if len(workbook.sheetnames) > limits["xlsx"]["maxSheets"]:
                    raise _limit()
                if any(name not in existing for name, _ in planned):
                    raise _bad()
            for name, cells in planned:
                sheet = workbook[name] if template else workbook.create_sheet(name)
                for row, column, kind, value in cells:
                    cell = sheet.cell(row=row, column=column)
                    cell.value = value
                    if kind == "text":
                        cell.data_type = "s"
            workbook.calculation.calcMode = "manual"
            workbook.calculation.fullCalcOnLoad = False
            workbook.calculation.forceFullCalc = False
            workbook.save(destination)
            if destination.stat().st_size > limits["responses"]["maxOutputFileBytes"]:
                raise _limit()
        finally:
            workbook.close()
    except (InvalidFileException, BadZipFile, ParseError, LxmlError, KeyError, TypeError, ValueError, AttributeError, IndexError, OverflowError) as exc:
        raise _bad() from exc


def _shapes(slide, limits):
    stack = [iter(slide.shapes)]
    count = 0
    while stack:
        shape = next(stack[-1], None)
        if shape is None:
            stack.pop()
            continue
        count += 1
        if count > limits["pptx"]["maxShapesPerSlide"]:
            raise _limit()
        if shape.shape_type == MSO_SHAPE_TYPE.GROUP:
            stack.append(iter(shape.shapes))
        elif shape.has_table:
            table = shape.table
            if len(table.rows) > limits["docx"]["maxTableRows"] or len(table.columns) > limits["docx"]["maxTableColumns"]:
                raise _limit()
            yield {"type": "table", "rows": [[_text(cell.text, 1000) for cell in row.cells] for row in table.rows]}
        elif shape.has_text_frame:
            yield {"type": "text", "text": _text(shape.text, 4000)}


def _slide_text(slide):
    return sum(
        len(shape["text"]) if shape["type"] == "text" else sum(len(value) for row in shape["rows"] for value in row)
        for shape in slide["shapes"]
    )


def read_pptx(path, params, offset, limits):
    _cursor_parameter(params, {"limit"})
    page_size = params.get("limit", limits["pptx"]["maxSlidesPerResponse"])
    if type(page_size) is not int or not 1 <= page_size <= limits["pptx"]["maxSlidesPerResponse"]:
        raise _bad()
    _package(path, "ppt/presentation.xml", PPTX_MAIN, limits)
    try:
        document = Presentation(path)
        slides = document.slides
        if len(slides) > limits["pptx"]["maxDocumentSlides"]:
            raise _limit()
        items = ({"no": number, "shapes": list(_shapes(slide, limits))} for number, slide in enumerate(slides, 1))
        return bounded_projection(
            items, offset=offset, total=len(slides), maximum=page_size, unit="slides",
            wrap=lambda selected: {"slides": selected}, text_size=_slide_text, response_limits=limits["responses"],
        )
    except (BadZipFile, LxmlError, KeyError, TypeError, ValueError, AttributeError, IndexError) as exc:
        raise _bad() from exc
