import json
import sys
import unittest
from pathlib import Path
from tempfile import TemporaryDirectory

from openpyxl import Workbook, load_workbook
from openpyxl.styles import Font
from pptx import Presentation
from pptx.util import Inches
from pypdf import PdfWriter
from pypdf.generic import DecodedStreamObject, DictionaryObject, NameObject, NumberObject


DEPLOY = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(DEPLOY))

from doc_toolkit.office_formats import extract_pdf, read_pptx, read_xlsx, write_xlsx
from doc_toolkit.protocol import PublicError, json_bytes


CONTRACTS = DEPLOY.parents[1] / "contracts" / "document-toolkit"
LIMITS = json.loads((CONTRACTS / "limits.json").read_text(encoding="utf-8"))


def spreadsheet(path):
    book = Workbook()
    page = book.active
    page.title = "巡检"
    page["A1"], page["B1"], page["C1"] = "点位", 12.5, "=SUM(B1)"
    page["A2"], page["B2"], page["C2"] = "一号机", True, "=SUM(B1)"
    page["C2"].data_type = "s"
    page["A1"].font = Font(bold=True)
    book.save(path)


def pdf_report(path, *, attachment=False, encrypted=False):
    writer = PdfWriter()
    page = writer.add_blank_page(width=200, height=150)
    font = DictionaryObject({
        NameObject("/Type"): NameObject("/Font"), NameObject("/Subtype"): NameObject("/Type1"),
        NameObject("/BaseFont"): NameObject("/Helvetica"),
    })
    page[NameObject("/Resources")] = DictionaryObject({
        NameObject("/Font"): DictionaryObject({NameObject("/F1"): font}),
    })
    stream = DecodedStreamObject()
    stream.set_data(b"BT /F1 12 Tf 20 80 Td (Inspection passed) Tj ET")
    page.replace_contents(stream)
    page.compress_content_streams()
    scan = writer.add_blank_page(width=100, height=100)
    image = DecodedStreamObject()
    image.update({
        NameObject("/Type"): NameObject("/XObject"), NameObject("/Subtype"): NameObject("/Image"),
        NameObject("/Width"): NumberObject(1), NameObject("/Height"): NumberObject(1),
        NameObject("/ColorSpace"): NameObject("/DeviceGray"), NameObject("/BitsPerComponent"): NumberObject(8),
    })
    image.set_data(b"\x80")
    scan[NameObject("/Resources")] = DictionaryObject({NameObject("/XObject"): DictionaryObject({NameObject("/Im1"): image})})
    operators = DecodedStreamObject()
    operators.set_data(b"q 20 0 0 20 10 10 cm /Im1 Do Q")
    scan.replace_contents(operators)
    if attachment:
        writer.add_attachment("note.txt", b"author-supplied fixture attachment")
    if encrypted:
        writer.encrypt("local-fixture-password")
    writer.write(path)


def presentation(path):
    document = Presentation()
    first = document.slides.add_slide(document.slide_layouts[6])
    first.shapes.add_textbox(Inches(0.2), Inches(0.2), Inches(4), Inches(0.4)).text = "设备巡检"
    group = first.shapes.add_group_shape()
    group.shapes.add_textbox(Inches(0.2), Inches(0.8), Inches(4), Inches(0.4)).text = "合格"
    table = first.shapes.add_table(2, 2, Inches(0.2), Inches(1.3), Inches(4), Inches(1)).table
    for line, row in enumerate([["点位", "状态"], ["一号机", "合格"]]):
        for column, value in enumerate(row):
            table.cell(line, column).text = value
    document.slides.add_slide(document.slide_layouts[6])
    document.save(path)


class AdditionalFormatTest(unittest.TestCase):
    def setUp(self):
        directory = TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.path = Path(directory.name)

    def test_xlsx_bounded_projection_distinguishes_formula_literal_number_and_boolean(self):
        source = self.path / "input.xlsx"
        spreadsheet(source)
        result = read_xlsx(source, {"sheet": "巡检", "range": "A1:C2"}, 0, LIMITS)
        self.assertEqual(result["sheets"][0]["cells"], [
            {"row": 1, "column": 1, "type": "text", "value": "点位"},
            {"row": 1, "column": 2, "type": "number", "value": 12.5},
            {"row": 1, "column": 3, "type": "formula", "value": "=SUM(B1)"},
            {"row": 2, "column": 1, "type": "text", "value": "一号机"},
            {"row": 2, "column": 2, "type": "boolean", "value": True},
            {"row": 2, "column": 3, "type": "text", "value": "=SUM(B1)"},
        ])
        self.assertTrue(result["meta"]["complete"])
        for params in [{"sheet": "巡检"}, {"sheet": "巡检", "range": "A1:CV9000"}]:
            with self.subTest(params=params), self.assertRaises(PublicError):
                read_xlsx(source, params, 0, LIMITS)

    def test_xlsx_write_new_and_template_preserve_formula_types_and_style(self):
        source = self.path / "input.xlsx"
        spreadsheet(source)
        params = {"sheets": [{"name": "巡检", "cells": [
            {"row": 1, "column": 1, "type": "text", "value": "=SUM(B1)"},
            {"row": 1, "column": 2, "type": "number", "value": 4.5},
            {"row": 1, "column": 3, "type": "formula", "value": "=SUM(B1)"},
        ]}]}
        for template, name in [(None, "new.xlsx"), (source, "from-template.xlsx")]:
            destination = self.path / name
            write_xlsx(template, params, destination, LIMITS)
            book = load_workbook(destination, data_only=False)
            try:
                page = book["巡检"]
                self.assertEqual((page["A1"].data_type, page["A1"].value), ("s", "=SUM(B1)"))
                self.assertEqual((page["B1"].data_type, page["B1"].value), ("n", 4.5))
                self.assertEqual((page["C1"].data_type, page["C1"].value), ("f", "=SUM(B1)"))
                self.assertEqual(book.calculation.calcMode, "manual")
                if template:
                    self.assertIs(page["A1"].font.bold, True)
                    self.assertEqual(page["A2"].value, "一号机")
            finally:
                book.close()

    def test_xlsx_denies_duplicate_cells_and_nonlocal_formula(self):
        base = {"row": 1, "column": 1, "type": "text", "value": "A"}
        for cells in [[base, base], [{**base, "type": "formula", "value": "=NOT_SUPPORTED(1)"}]]:
            with self.subTest(cells=cells), self.assertRaises(PublicError):
                write_xlsx(None, {"sheets": [{"name": "巡检", "cells": cells}]}, self.path / "invalid.xlsx", LIMITS)
        self.assertFalse((self.path / "invalid.xlsx").exists())

    def test_xlsx_projection_respects_byte_budget_without_skipping_cells(self):
        source = self.path / "input.xlsx"
        spreadsheet(source)
        params = {"sheet": "巡检", "range": "A1:C2"}
        page_limits = {**LIMITS, "responses": {**LIMITS["responses"], "maxJsonBytes": 350}}
        expected = read_xlsx(source, params, 0, LIMITS)["sheets"][0]["cells"]
        offset = 0
        projected = []
        for _ in range(len(expected)):
            page = read_xlsx(source, params, offset, page_limits)
            cells = page["sheets"][0]["cells"]
            self.assertLessEqual(len(json_bytes(page)), 350)
            projected.extend(cells)
            offset += len(cells)
            if page["meta"]["complete"]:
                break
            self.assertIn("nextCursor", page["meta"])
        self.assertEqual(projected, expected)

    def test_pdf_selected_page_embedded_text_and_image_only_page(self):
        source = self.path / "input.pdf"
        pdf_report(source)
        result = extract_pdf(source, {"pages": [2, 1]}, 0, LIMITS)
        self.assertEqual(result["pages"], [{"no": 2, "text": ""}, {"no": 1, "text": "Inspection passed"}])
        self.assertTrue(result["meta"]["complete"])

    def test_pdf_denies_encryption_attachments_and_decoded_stream_excess(self):
        for label in ("attachment", "encrypted"):
            source = self.path / f"{label}.pdf"
            pdf_report(source, **{label: True})
            with self.subTest(label=label), self.assertRaises(PublicError) as denied:
                extract_pdf(source, {"pages": [1]}, 0, LIMITS)
            self.assertEqual(denied.exception.code, "FORMAT_UNSUPPORTED")
        source = self.path / "bounded.pdf"
        pdf_report(source)
        limits = {**LIMITS, "pdf": {**LIMITS["pdf"], "maxDecodedPageBytes": 24}}
        with self.assertRaises(PublicError) as too_large:
            extract_pdf(source, {"pages": [1]}, 0, limits)
        self.assertEqual((too_large.exception.status, too_large.exception.code), (413, "LIMIT_EXCEEDED"))

    def test_pptx_reads_grouped_text_and_table_in_order(self):
        source = self.path / "input.pptx"
        presentation(source)
        first = read_pptx(source, {"limit": 1}, 0, LIMITS)
        self.assertEqual(first["slides"], [{"no": 1, "shapes": [
            {"type": "text", "text": "设备巡检"}, {"type": "text", "text": "合格"},
            {"type": "table", "rows": [["点位", "状态"], ["一号机", "合格"]]},
        ]}])
        self.assertFalse(first["meta"]["complete"])
        self.assertEqual(read_pptx(source, {"limit": 1}, 1, LIMITS)["slides"], [{"no": 2, "shapes": []}])

    def test_formats_reject_broken_inputs_and_pptx_shape_overflow(self):
        damaged = self.path / "invalid"
        damaged.write_bytes(b"this fixture has no document structure")
        for operation, params in [(read_xlsx, {"sheet": "巡检", "range": "A1"}), (extract_pdf, {"pages": [1]}), (read_pptx, {})]:
            with self.subTest(operation=operation.__name__), self.assertRaises(PublicError):
                operation(damaged, params, 0, LIMITS)
        source = self.path / "input.pptx"
        presentation(source)
        limits = {**LIMITS, "pptx": {**LIMITS["pptx"], "maxShapesPerSlide": 2}}
        with self.assertRaises(PublicError) as too_large:
            read_pptx(source, {}, 0, limits)
        self.assertEqual(too_large.exception.code, "LIMIT_EXCEEDED")


if __name__ == "__main__":
    unittest.main()
