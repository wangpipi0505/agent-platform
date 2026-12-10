"""Export only the five UM assistant operations for the AP 3.0 wizard."""
from pathlib import Path
import json
import sys

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE.parents[3] / "scripts"))
from v07_um import UM, call, contract


def export():
    source = call(UM, "/v3/api-docs")
    doc = dict(openapi="3.0.3", info=dict(title="UM assistant", version="1"),
               servers=[dict(url=UM)], paths={}, security=[dict(umKey=[])],
               components=dict(securitySchemes=dict(umKey={"type": "apiKey", "in": "header", "name": "X-API-Key"})))
    for name in ("users", "approvals", "keys", "approve", "reject"):
        write = name in ("approve", "reject")
        path = "/system/approval/" + name + "/{approvalId}" if write else "/system/assistant/" + name
        method = "put" if write else "get"
        op = source["paths"][path][method]
        response = op["responses"]["200"]
        if write:
            if not any(p["name"] == "approvalId" and p["in"] == "path" for p in op["parameters"]):
                raise ValueError("UM approval path changed")
            op["parameters"].append(dict(name="intent", **{"in": "query"}, required=True,
                                         schema=dict(type="string")))
            body = dict(type="object", additionalProperties=False, required=["approveOpinion"],
                        properties=dict(approveOpinion=dict(type="string", minLength=1, maxLength=200)))
            op["requestBody"] = dict(required=True, content={"application/json": dict(schema=body)})
            schema = dict(type="object", required=["code"], properties=dict(code=dict(type="integer", enum=[200])))
        else:
            schema = contract(name, "")["outputSchema"]
        response["content"] = {"application/json": dict(schema=schema)}
        doc["paths"][path] = {method: op}
    return doc


if __name__ == "__main__":
    (HERE / "um-openapi.json").write_text(json.dumps(export(), indent=2) + "\n", encoding="utf8")
