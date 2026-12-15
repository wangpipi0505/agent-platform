import os
import sys
from pathlib import Path

from .docx_document import read_document, write_document
from .protocol import OPERATIONS_BY_KEY, PublicError, json_bytes, json_object


def _bound_memory(limits):
    if os.name == "posix":
        import resource

        worker = limits["worker"]
        available = worker["maxMemoryMebibytes"] * 1024 * 1024 // (worker["maxConcurrentOperations"] + 1)
        resource.setrlimit(resource.RLIMIT_AS, (available, available))


def main(directory):
    work = Path(directory)
    request = json_object((work / "request.json").read_bytes())
    limits = request["limits"]
    _bound_memory(limits)
    try:
        result = execute(work, request, limits)
    except PublicError as observed:
        result = {"error": observed.code, "status": observed.status}
    except MemoryError:
        result = {"error": "LIMIT_EXCEEDED", "status": 413}
    (work / "result.json").write_bytes(json_bytes(result))


def execute(work, request, limits):
    operation = OPERATIONS_BY_KEY[request["operation"]]
    source = work / ("upload." + operation.format)
    if operation.key == "docx.read":
        return read_document(source, request["start"], request["limit"], limits)
    if operation.writes:
        template = source if request["hasTemplate"] else None
        output = work / operation.filename
        if operation.key == "docx.write":
            write_document(template, request["params"], output, limits)
        else:
            from .office_formats import write_xlsx

            write_xlsx(template, request["params"], output, limits)
        return {}
    if operation.key == "pdf.extract":
        from .pdf_text import extract_pdf

        return extract_pdf(source, request["params"], request["start"], limits)
    from .office_formats import read_pptx, read_xlsx

    parser = read_xlsx if operation.key == "xlsx.read" else read_pptx
    return parser(source, request["params"], request["start"], limits)


if __name__ == "__main__":
    main(sys.argv[1])
