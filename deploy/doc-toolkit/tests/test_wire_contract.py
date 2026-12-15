import io
import json
import unittest
from pathlib import Path

from openpyxl import Workbook, load_workbook
from pptx import Presentation
from pypdf import PdfReader, PdfWriter


CONTRACT_DIR = Path(__file__).resolve().parents[3] / "contracts" / "document-toolkit"
OPENAPI = json.loads((CONTRACT_DIR / "openapi.json").read_text(encoding="utf-8"))
LIMITS = json.loads((CONTRACT_DIR / "limits.json").read_text(encoding="utf-8"))
DOCX = "application/vnd.openxmlformats-officedocument.wordprocessingml.document"
XLSX = "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"
PPTX = "application/vnd.openxmlformats-officedocument.presentationml.presentation"


def resolve(ref):
    if not ref.startswith("#/"):
        raise ValueError("all references must resolve within the checked-in contract")
    node = OPENAPI
    for key in ref[2:].split("/"):
        node = node[key]
    return node


def references(node):
    if isinstance(node, dict):
        for key, value in node.items():
            if key == "$ref":
                yield value
            else:
                yield from references(value)
    elif isinstance(node, list):
        for value in node:
            yield from references(value)


class WireContractTest(unittest.TestCase):
    def test_document_input_projects_one_params_scalar_and_one_typed_file(self):
        formats = {
            "/v1/docx/read": (DOCX, True),
            "/v1/docx/write": (DOCX, False),
            "/v1/xlsx/read": (XLSX, True),
            "/v1/xlsx/write": (XLSX, False),
            "/v1/pdf/extract": ("application/pdf", True),
            "/v1/pptx/read": (PPTX, True),
        }
        for path, (mime, file_required) in formats.items():
            with self.subTest(path=path):
                post = OPENAPI["paths"][path]["post"]
                request = resolve(post["requestBody"]["$ref"])["content"]["multipart/form-data"]
                self.assertEqual(request["encoding"]["file"]["contentType"], mime)
                parts = resolve(request["schema"]["$ref"])
                self.assertEqual(set(parts["properties"]), {"params", "file"})
                self.assertEqual(set(parts["required"]), {"params", "file"} if file_required else {"params"})
                self.assertEqual(parts["properties"]["params"]["contentMediaType"], "application/json")
                self.assertEqual(parts["properties"]["params"]["type"], "string")
                self.assertFalse(parts["additionalProperties"])
                if not file_required:
                    self.assertEqual(resolve(post["parameters"][0]["$ref"])["name"], "Idempotency-Key")

    def test_download_and_receipt_share_authenticated_contract_limits(self):
        self.assertEqual(OPENAPI["security"], [{"ServiceTicket": []}])
        paths = OPENAPI["paths"]
        receipt = paths["/v1/receipts/{requestId}"]["get"]
        download = paths["/v1/files/{outputFileId}/download"]["get"]
        self.assertNotIn("security", receipt)
        self.assertNotIn("security", download)
        self.assertEqual(paths["/healthz"]["get"]["security"], [])
        self.assertIn("404", receipt["responses"])
        self.assertEqual(set(download["responses"]["200"]["content"]), {DOCX, XLSX})
        file_limit = LIMITS["responses"]["maxOutputFileBytes"]
        self.assertEqual(download["responses"]["200"]["headers"]["Content-Length"]["schema"]["maximum"], file_limit)
        schemas = OPENAPI["components"]["schemas"]
        self.assertEqual(schemas["OutputFile"]["properties"]["size"]["maximum"], file_limit)
        self.assertEqual(schemas["WriteReceipt"]["properties"]["state"]["enum"], ["PROCESSING", "SUCCEEDED", "NOT_APPLIED"])
        for reference in references(OPENAPI):
            self.assertIsInstance(resolve(reference), dict)

    def test_pinned_xlsx_library_preserves_number_and_formula_on_reopen(self):
        workbook = Workbook()
        sheet = workbook.active
        sheet["A1"], sheet["A2"] = 12, "=SUM(A1)"
        data = io.BytesIO()
        workbook.save(data)
        data.seek(0)
        reopened = load_workbook(data, read_only=True, data_only=False)
        self.addCleanup(reopened.close)
        self.assertEqual(reopened.active["A1"].value, 12)
        self.assertEqual((reopened.active["A2"].value, reopened.active["A2"].data_type), ("=SUM(A1)", "f"))

    def test_pinned_pdf_and_pptx_libraries_open_authored_content(self):
        writer = PdfWriter()
        writer.add_blank_page(width=72, height=72)
        pdf = io.BytesIO()
        writer.write(pdf)
        pdf.seek(0)
        parsed = PdfReader(pdf, strict=True)
        self.assertEqual(len(parsed.pages), 1)
        self.assertEqual(parsed.pages[0].extract_text(), "")
        presentation = Presentation()
        slide = presentation.slides.add_slide(presentation.slide_layouts[0])
        slide.shapes.title.text = "巡检"
        pptx = io.BytesIO()
        presentation.save(pptx)
        pptx.seek(0)
        self.assertEqual(Presentation(pptx).slides[0].shapes.title.text, "巡检")


if __name__ == "__main__":
    unittest.main()
