"""Generate code text and an artifact from a deployment-reviewed template release."""

from dataclasses import dataclass
import hashlib
import io
import json
import keyword
from pathlib import Path
import re
from string import Template
from zipfile import ZIP_STORED, ZipFile, ZipInfo


ARTIFACT_MIME = "application/zip"
MODULE = re.compile(r"[a-z][a-z0-9_]{0,31}")
TITLE = re.compile(r"[\w .,_-]{1,80}")
SOURCE = re.compile(r"[a-z][a-z0-9_-]{0,31}\.txt")
OUTPUT = re.compile(r"(?:README\.md|src/[a-z][a-z0-9_]{0,31}/__init__\.py)")
MAX_MANIFEST = 4096
MAX_TEXT = 32768
MAX_FILES = 8


@dataclass(frozen=True)
class TemplateArtifact:
    filename: str
    media_type: str
    sha256: str
    archive: bytes
    files: tuple[tuple[str, str], ...]


@dataclass(frozen=True)
class ApprovedTemplate:
    code: str
    version: int
    sha256: str
    directory: Path

    def render(self, variables):
        parameters = validate_variables(variables)
        manifest = self.directory / "template.json"
        raw = bounded_text(manifest, MAX_MANIFEST)
        if sha256(raw.encode("utf-8")) != self.sha256:
            raise ValueError("Template manifest differs from the approved release")
        definition = json.loads(raw)
        entries = definition.get("files") if isinstance(definition, dict) else None
        if (not isinstance(entries, list) or not 1 <= len(entries) <= MAX_FILES
                or set(definition) != {"code", "version", "files"} or type(definition["version"]) is not int
                or (definition["code"], definition["version"]) != (self.code, self.version)):
            raise ValueError("Invalid fixed template manifest")
        sources = {"template.json"}
        outputs = {}
        for entry in entries:
            if not isinstance(entry, dict) or set(entry) != {"source", "output", "sha256"}:
                raise ValueError("Template file entry contains unsupported fields")
            filename = entry["source"]
            if not isinstance(filename, str) or not SOURCE.fullmatch(filename) or filename in sources:
                raise ValueError("Template source is outside the approved file list")
            sources.add(filename)
            contents = bounded_text(self.directory / filename, MAX_TEXT)
            if sha256(contents.encode("utf-8")) != entry["sha256"]:
                raise ValueError("Template source differs from the approved release")
            if not isinstance(entry["output"], str):
                raise ValueError("Invalid template output declaration")
            try:
                output = Template(entry["output"]).substitute(parameters)
                rendered = Template(contents).substitute(parameters)
            except (KeyError, ValueError) as invalid:
                raise ValueError("Template contains an undeclared or invalid placeholder") from invalid
            if not OUTPUT.fullmatch(output) or output in outputs:
                raise ValueError("Template output is outside the approved paths")
            if len(rendered.encode("utf-8")) > MAX_TEXT:
                raise ValueError("Rendered template exceeds its size limit")
            outputs[output] = rendered
        if {path.name for path in self.directory.iterdir()} != sources:
            raise ValueError("Template contains unapproved files or execution hooks")
        archive = io.BytesIO()
        with ZipFile(archive, "w", compression=ZIP_STORED) as packed:
            for output, contents in sorted(outputs.items()):
                entry = ZipInfo(output)
                # Freeze ZIP metadata and store the small files unchanged for identical digests across hosts.
                entry.create_system = 3
                entry.external_attr = 0o100644 << 16
                packed.writestr(entry, contents.encode("utf-8"))
        payload = archive.getvalue()
        return TemplateArtifact(parameters["module_name"] + ".zip", ARTIFACT_MIME, sha256(payload), payload,
                                tuple(sorted(outputs.items())))


def bounded_text(path, maximum):
    if path.is_symlink() or not path.is_file():
        raise ValueError("Template inputs must be regular files")
    with path.open("rb") as handle:
        payload = handle.read(maximum + 1)
    if len(payload) > maximum:
        raise ValueError("Template input exceeds its size limit")
    return payload.decode("utf-8").replace("\r\n", "\n")


def validate_variables(variables):
    if not isinstance(variables, dict) or set(variables) - {"module_name", "project_title"}:
        raise ValueError("Unexpected template variables")
    name = variables.get("module_name")
    title = variables.get("project_title", "Generated Python Module")
    if not isinstance(name, str) or not MODULE.fullmatch(name) or keyword.iskeyword(name):
        raise ValueError("A safe Python module_name is required")
    if not isinstance(title, str) or not TITLE.fullmatch(title) or title.strip() != title:
        raise ValueError("Invalid project title")
    return {"module_name": name, "project_title": title}


def sha256(content):
    return "sha256:" + hashlib.sha256(content).hexdigest()


APPROVED = ApprovedTemplate(
    "python-module", 1, "sha256:908362eaaa0b1df12636829bac7340d3bbf543f6f7edcd8307b47d611a4d4c23",
    Path(__file__).with_name("fixed_template_assets") / "python-module-1",
)


def render(code, version, digest, variables):
    if type(version) is not int or (code, version, digest) != (APPROVED.code, APPROVED.version, APPROVED.sha256):
        raise ValueError("An exact approved template release is required")
    return APPROVED.render(variables)
