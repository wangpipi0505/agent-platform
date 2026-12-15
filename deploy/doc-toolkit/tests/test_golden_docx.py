import hashlib
import io
import json
import re
import unittest
from pathlib import Path
from shutil import copyfileobj
from tempfile import TemporaryDirectory
from zipfile import BadZipFile, ZipFile

from defusedxml.ElementTree import fromstring
from docx import Document
from docx.shared import Mm
from docx.table import Table


REPO = Path(__file__).resolve().parents[3]
FIXTURES = REPO / "contracts" / "document-toolkit" / "fixtures"
CASE = json.loads((FIXTURES / "docx-golden.json").read_text(encoding="utf-8"))
PLACEHOLDER = re.compile(r"\{\{([A-Za-z][A-Za-z0-9_]*)\}\}")


def create_document(blocks):
    document = Document()
    section = document.sections[0]
    section.page_width, section.page_height = Mm(210), Mm(297)
    for block in blocks:
        if block["type"] == "heading":
            document.add_heading(block["text"], level=block["level"])
        elif block["type"] == "paragraph":
            document.add_paragraph(block["text"])
        elif block["type"] == "table":
            rows = block["rows"]
            table = document.add_table(rows=len(rows), cols=len(rows[0]))
            for row_num, row in enumerate(rows):
                for col_num, text in enumerate(row):
                    table.cell(row_num, col_num).text = text
        else:
            raise ValueError("unknown golden block type")
    return document


def read_blocks(document):
    blocks = []
    for block in document.iter_inner_content():
        if isinstance(block, Table):
            blocks.append({"type": "table", "rows": [[cell.text for cell in row.cells] for row in block.rows]})
        elif block.style.name.startswith("Heading "):
            level = int(block.style.name.removeprefix("Heading "))
            blocks.append({"type": "heading", "level": level, "text": block.text})
        else:
            blocks.append({"type": "paragraph", "text": block.text})
    return blocks


def render_golden_template(document, replacements):
    paragraphs = list(document.paragraphs)
    for table in document.tables:
        for row in table.rows:
            for cell in row.cells:
                paragraphs.extend(cell.paragraphs)
    matches = [list(PLACEHOLDER.finditer(paragraph.text)) for paragraph in paragraphs]
    keys = {match[1] for found in matches for match in found}
    if keys != replacements.keys():
        raise ValueError("template placeholders and replacement fields differ")
    for paragraph, found in zip(paragraphs, matches, strict=True):
        run_ranges = []
        offset = 0
        for run in paragraph.runs:
            run_ranges.append((offset, offset + len(run.text), run))
            offset += len(run.text)
        # Right-to-left edits keep the original positions of pending matches. The first run
        # keeps its style and receives the replacement, including when Word split the placeholder.
        for match in reversed(found):
            start, end = match.span()
            for begin, finish, run in run_ranges:
                if start >= finish or end <= begin:
                    continue
                prefix = run.text[:start - begin] if begin <= start else ""
                suffix = run.text[end - begin:] if end <= finish else ""
                value = replacements[match[1]] if begin <= start else ""
                run.text = prefix + value + suffix


def create_template():
    document = create_document([])
    paragraph = document.add_paragraph("设备：")
    paragraph.add_run("{{si").bold = True
    paragraph.add_run("te}}")
    table = document.add_table(rows=1, cols=2)
    table.cell(0, 0).text = "状态"
    table.cell(0, 1).text = "{{result}}"
    return document


class DocxGoldenTest(unittest.TestCase):
    def setUp(self):
        directory = TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.temp = Path(directory.name)

    def test_reads_authored_input_in_document_order(self):
        document = Document(FIXTURES / "source.docx")
        self.assertEqual(read_blocks(document), CASE["source"]["blocks"])

    def test_creates_new_file_and_round_trips_mime_size_digest_and_blocks(self):
        expected = CASE["expectedArtifact"]
        output = self.temp / "document.docx"
        create_document(CASE["source"]["blocks"]).save(output)
        archive = self.temp / "archived.docx"
        with output.open("rb") as original:
            expected_sha256 = hashlib.file_digest(original, "sha256").hexdigest()
            original.seek(0)
            with archive.open("wb") as stored:
                copyfileobj(original, stored)
        payload = archive.read_bytes()
        self.assertEqual(output.suffix, expected["extension"])
        self.assertEqual(len(payload), output.stat().st_size)
        self.assertEqual(hashlib.sha256(payload).hexdigest(), expected_sha256)
        with ZipFile(archive) as container:
            self.assertIsNone(container.testzip())
            declarations = fromstring(container.read("[Content_Types].xml"))
        main_part = next(part for part in declarations if part.attrib.get("PartName") == "/word/document.xml")
        self.assertEqual(main_part.attrib["ContentType"], expected["mime"].removesuffix(".document") + ".document.main+xml")
        document = Document(io.BytesIO(payload))
        self.assertEqual(read_blocks(document), CASE["source"]["blocks"])
        self.assertAlmostEqual(document.sections[0].page_width.mm, expected["pageWidthMm"], places=1)
        self.assertAlmostEqual(document.sections[0].page_height.mm, expected["pageHeightMm"], places=1)

    def test_fills_split_placeholder_and_keeps_template_and_style(self):
        source = (FIXTURES / "template.docx").read_bytes()
        document = Document(io.BytesIO(source))
        self.assertEqual([run.text for run in document.paragraphs[0].runs], ["设备：", "{{si", "te}}"])
        expected = CASE["template"]
        render_golden_template(document, expected["replacements"])
        output = self.temp / "rendered.docx"
        document.save(output)
        rendered = Document(output)
        self.assertEqual(rendered.paragraphs[0].text, expected["expectedParagraph"])
        self.assertIs(rendered.paragraphs[0].runs[1].bold, True)
        self.assertEqual([[cell.text for cell in row.cells] for row in rendered.tables[0].rows], expected["expectedTable"])
        self.assertEqual((FIXTURES / "template.docx").read_bytes(), source)
        self.assertNotEqual(output.read_bytes(), source)

    def test_rejects_missing_or_unknown_template_values(self):
        for fields in [{"site": "missing result"}, {"site": "南区", "result": "合格", "other": "unknown"}]:
            with self.subTest(fields=fields):
                document = Document(FIXTURES / "template.docx")
                with self.assertRaisesRegex(ValueError, "replacement fields differ"):
                    render_golden_template(document, fields)
                self.assertTrue(PLACEHOLDER.search(document.paragraphs[0].text))

    def test_library_rejects_invalid_zip(self):
        with self.assertRaises(BadZipFile):
            Document(io.BytesIO(b"invalid DOCX fixture"))


if __name__ == "__main__":
    unittest.main()
