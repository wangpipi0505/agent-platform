from itertools import islice

from .protocol import PublicError, json_bytes


def bounded_projection(items, *, offset, total, maximum, unit, wrap, text_size, response_limits):
    if type(offset) is not int or offset < 0 or offset > total or (offset and offset == total):
        raise PublicError(400, "CURSOR_INVALID")
    end = min(total, offset + maximum)
    metadata = {"total": total, "summary": f"{end} of {total} {unit}", "complete": False, "nextCursor": "x" * 48}
    used_bytes = len(json_bytes({**wrap([]), "meta": metadata}))
    used_text = 0
    selected = []
    for item in islice(items, offset, end):
        next_bytes = used_bytes + len(json_bytes(item)) + 1
        next_text = used_text + text_size(item)
        if next_bytes > response_limits["maxJsonBytes"] or next_text > response_limits["maxVisibleTextCodePoints"]:
            if not selected:
                raise PublicError(413, "LIMIT_EXCEEDED")
            break
        used_bytes, used_text = next_bytes, next_text
        selected.append(item)
    if total > offset and not selected:
        raise PublicError(400, "DOCUMENT_INVALID")
    metadata["summary"] = f"{len(selected)} of {total} {unit}"
    if offset + len(selected) >= total:
        metadata["complete"] = True
        del metadata["nextCursor"]
    return {**wrap(selected), "meta": metadata}
