import os
import sys
from pathlib import Path

from .docx_document import read_document, write_document
from .protocol import PublicError, json_bytes, json_object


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
        source = work / "upload.docx"
        if request["operation"] == "write":
            template = source if request["hasTemplate"] else None
            write_document(template, request["params"], work / "output.docx", limits)
            result = {}
        else:
            result = read_document(source, request["start"], request["limit"], limits)
    except PublicError as observed:
        result = {"error": observed.code, "status": observed.status}
    except MemoryError:
        result = {"error": "LIMIT_EXCEEDED", "status": 413}
    (work / "result.json").write_bytes(json_bytes(result))


if __name__ == "__main__":
    main(sys.argv[1])
