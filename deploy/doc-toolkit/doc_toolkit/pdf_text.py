from pypdf import PdfReader, apply_configuration
from pypdf.errors import DependencyError, LimitReachedError, PyPdfError
from pypdf.generic import ArrayObject, DictionaryObject, IndirectObject, NameObject, StreamObject

from .format_projection import bounded_projection
from .protocol import PublicError


ACTIVE_KEYS = {
    "/AA", "/AcroForm", "/AF", "/EmbeddedFiles", "/EF", "/JS", "/JavaScript",
    "/OpenAction", "/RichMediaContent", "/RichMediaSettings", "/URI", "/XFA",
}
ACTIVE_NAMES = {
    "/Action", "/EmbeddedFile", "/FileAttachment", "/GoToE", "/GoToR", "/ImportData",
    "/JavaScript", "/Launch", "/Movie", "/Rendition", "/RichMedia", "/Sound", "/SubmitForm", "/URI",
}


def _bad():
    return PublicError(400, "DOCUMENT_INVALID")


def _limit():
    return PublicError(413, "LIMIT_EXCEEDED")


def _active():
    return PublicError(415, "FORMAT_UNSUPPORTED")


def _pages(params, limits):
    if not params.keys() <= {"pages", "cursor"}:
        raise _bad()
    if "cursor" in params and not isinstance(params["cursor"], str):
        raise PublicError(400, "CURSOR_INVALID")
    pages = params.get("pages")
    if not isinstance(pages, list) or not pages:
        raise _bad()
    if len(pages) > limits["maxPagesPerRequest"]:
        raise _limit()
    if any(type(number) is not int or not 1 <= number <= limits["maxDocumentPages"] for number in pages):
        raise _bad()
    if len(set(pages)) != len(pages):
        raise _bad()
    return pages


def _passive_objects(root, maximum):
    queue = [root]
    references = set()
    objects = set()
    while queue:
        current = queue.pop()
        if isinstance(current, IndirectObject):
            identity = current.idnum, current.generation
            if identity in references:
                continue
            references.add(identity)
            current = current.get_object()
        if not isinstance(current, (DictionaryObject, ArrayObject)) or id(current) in objects:
            continue
        objects.add(id(current))
        if len(objects) > maximum:
            raise _limit()
        if isinstance(current, ArrayObject):
            queue.extend(current)
            continue
        if ACTIVE_KEYS.intersection(current):
            raise _active()
        for key in ("/Type", "/Subtype", "/S"):
            value = current.get(key)
            if isinstance(value, NameObject) and value in ACTIVE_NAMES:
                raise _active()
        queue.extend(current.values())


def _page_content_budget(page, maximum):
    contents = page.get_contents()
    decoded = len(contents.get_data()) if contents is not None else 0
    pending = [page.get("/Resources")]
    seen = set()
    while pending:
        resources = pending.pop()
        if resources is None:
            continue
        resources = resources.get_object()
        if not isinstance(resources, DictionaryObject):
            raise _bad()
        objects = resources.get("/XObject")
        if objects is None:
            continue
        objects = objects.get_object()
        if not isinstance(objects, DictionaryObject):
            raise _bad()
        for reference in objects.values():
            form = reference.get_object()
            if not isinstance(form, StreamObject) or form.get("/Subtype") != "/Form" or id(form) in seen:
                continue
            seen.add(id(form))
            decoded += len(form.get_data())
            if decoded > maximum:
                raise _limit()
            pending.append(form.get("/Resources"))
    if decoded > maximum:
        raise _limit()


def _extract(reader, selected, maximum):
    for number in selected:
        page = reader.pages[number - 1]
        _page_content_budget(page, maximum)
        yield {"no": number, "text": page.extract_text()}


def extract_pdf(path, params, offset, limits):
    bounds = limits["pdf"]
    selected = _pages(params, bounds)
    decode_budget = bounds["maxDecodedPageBytes"]
    if path.stat().st_size > limits["multipart"]["maxInputFileBytes"]:
        raise _limit()
    try:
        with apply_configuration(
            disable_legacy_handling=True,
            maximum_declared_stream_length=limits["multipart"]["maxInputFileBytes"],
            array_based_stream_maximum_output_length=decode_budget,
            stream_decoding_work_maximum_length=decode_budget,
            brotli_maximum_output_length=decode_budget,
            lzw_maximum_output_length=decode_budget,
            run_length_maximum_output_length=decode_budget,
            zlib_maximum_output_length=decode_budget,
            zlib_maximum_recovery_input_length=decode_budget,
            page_tree_maximum_entries=bounds["maxDocumentPages"] * 4,
            xform_maximum_invocations_per_extraction=256,
            jbig2dec_binary=None,
        ), path.open("rb") as source:
            reader = PdfReader(source, strict=True)
            if reader.is_encrypted:
                raise _active()
            if len(reader.pages) > bounds["maxDocumentPages"]:
                raise _limit()
            if any(number > len(reader.pages) for number in selected):
                raise _bad()
            _passive_objects(reader.root_object, bounds["maxDocumentPages"] * 64)
            return bounded_projection(
                _extract(reader, selected, decode_budget), offset=offset, total=len(selected), maximum=len(selected),
                unit="pages", wrap=lambda pages: {"pages": pages}, text_size=lambda page: len(page["text"]),
                response_limits=limits["responses"],
            )
    except LimitReachedError as exc:
        raise _limit() from exc
    except (DependencyError, NotImplementedError) as exc:
        raise _active() from exc
    except (PyPdfError, KeyError, TypeError, ValueError, IndexError, RecursionError) as exc:
        raise _bad() from exc
