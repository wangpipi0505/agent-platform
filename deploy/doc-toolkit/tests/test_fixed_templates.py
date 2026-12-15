import ast
import io
import json
from pathlib import Path
import tempfile
import unittest
from zipfile import ZIP_STORED, ZipFile

from doc_toolkit.fixed_templates import APPROVED, ApprovedTemplate, render, sha256


class FixedTemplatesTest(unittest.TestCase):
    def render(self, params):
        return render(APPROVED.code, APPROVED.version, APPROVED.sha256, params)

    def test_default_and_unicode_title_generate_stable_text_and_zip(self):
        default = self.render({"module_name": "sample_service"})
        title = self.render({"module_name": "sample_service", "project_title": "文档工具"})
        self.assertEqual("sample_service.zip", title.filename)
        self.assertEqual("application/zip", title.media_type)
        self.assertEqual(sha256(title.archive), title.sha256)
        self.assertEqual(title.archive, self.render({"project_title": "文档工具", "module_name": "sample_service"}).archive)
        with ZipFile(io.BytesIO(default.archive)) as archive:
            self.assertEqual(["README.md", "src/sample_service/__init__.py"], archive.namelist())
            for member in archive.infolist():
                self.assertEqual((ZIP_STORED, 3, (1980, 1, 1, 0, 0, 0)),
                                 (member.compress_type, member.create_system, member.date_time))
            self.assertIn("Generated Python Module", archive.read("README.md").decode())
            self.assertEqual(dict(default.files), {name: archive.read(name).decode() for name in archive.namelist()})
        source = dict(title.files)["src/sample_service/__init__.py"]
        self.assertIn("文档工具", source)
        self.assertEqual("get_project_title", ast.parse(source).body[1].name)

    def test_rejects_missing_extra_and_bad_path_variables(self):
        for args in ({}, {"module_name": "../other"}, {"module_name": "if"}, {"module_name": "valid", "hook": "x"},
                     {"module_name": "valid", "project_title": 'quote"\\'}, {"module_name": "valid", "project_title": " "},
                     {"module_name": "valid", "project_title": "x" * 81}):
            with self.subTest(args=args), self.assertRaises(ValueError):
                self.render(args)

    def test_rejects_unknown_revision_and_bad_digest(self):
        with self.assertRaisesRegex(ValueError, "approved template"):
            render(APPROVED.code, 2, APPROVED.sha256, {"module_name": "ok"})
        with self.assertRaisesRegex(ValueError, "approved template"):
            render(APPROVED.code, 1, "sha256:" + "0" * 64, {"module_name": "ok"})

    def test_rejects_tampered_file_and_execution_hook(self):
        with tempfile.TemporaryDirectory() as location:
            directory = Path(location)
            for path in APPROVED.directory.iterdir():
                (directory / path.name).write_bytes(path.read_bytes())
            release = ApprovedTemplate(APPROVED.code, APPROVED.version, APPROVED.sha256, directory)
            (directory / "hooks").mkdir()
            with self.assertRaisesRegex(ValueError, "execution hooks"):
                release.render({"module_name": "ok"})
            (directory / "hooks").rmdir()
            (directory / "readme.txt").write_text("Changed content", encoding="utf-8")
            with self.assertRaisesRegex(ValueError, "source differs"):
                release.render({"module_name": "ok"})

    def test_both_absolute_and_parent_paths_are_rejected_even_in_pinned_manifest(self):
        for invalid in ("/tmp/file.py", "../__init__.py", "src/../__init__.py", ".github/workflows/setup.yml"):
            with self.subTest(invalid=invalid), tempfile.TemporaryDirectory() as location:
                directory = Path(location)
                src = b"test"
                (directory / "readme.txt").write_bytes(src)
                manifest = json.dumps({"code": APPROVED.code, "version": 1, "files": [
                    {"source": "readme.txt", "output": invalid, "sha256": sha256(src)}
                ]}).encode()
                (directory / "template.json").write_bytes(manifest)
                pinned = ApprovedTemplate(APPROVED.code, 1, sha256(manifest), directory)
                with self.assertRaisesRegex(ValueError, "approved paths"):
                    pinned.render({"module_name": "ok"})


if __name__ == "__main__":
    unittest.main()
