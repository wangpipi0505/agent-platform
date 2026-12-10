"""Local D-09. Creates a temporary USER and an audit session. Never confirms an approval."""
import json
from pathlib import Path
import re
import sys
from urllib.error import HTTPError
from urllib.request import ProxyHandler, Request, build_opener
import uuid

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE.parents[3] / "scripts"))
from v07_orders import AP, sql, temporary_actor
from v07_um import NoRedirect


def post(path, body, headers):
    request = Request(AP + path, json.dumps(body).encode(),
                      {**headers, "Content-Type": "application/json"})
    try:
        response = build_opener(ProxyHandler({}), NoRedirect).open(request, timeout=15)
    except HTTPError as exc:
        response = exc
    with response:
        result = json.load(response)
    return dict(path=path, http=response.status, code=result["code"],
                trace=result.get("traceId")), result.get("data")


def readback(session):
    if not re.fullmatch("s_[0-9a-f]{32}", session):
        raise ValueError("invalid session")
    return json.loads(sql(f"""
        select json_build_object(
          'session', s.public_id, 'roles', m.roles, 'mapping', m.status,
          'guard', s.snapshot->'config'->'guard', 'nextTurn', s.next_turn,
          'turns', (select count(*) from engine.chat_turn where session_id=s.public_id),
          'events', (select count(*) from engine.session_event where session_id=s.public_id),
          'runs', (select count(*) from engine.run r
                   where r.principal_id=s.principal_id and r.tenant_id=s.tenant_id))
        from engine.chat_session s join gateway.account_mapping m using (tenant_id,principal_id)
        where s.public_id='{session}' and s.tenant_id='local-v12' and s.app_code='um-assistant'
    """))


def main():
    base = "/v1/apps/um-assistant/sessions"
    with temporary_actor("USER") as headers:
        created, data = post(base, {}, headers)
        session = data["sessionId"]
        initial = readback(session)
        if initial["roles"] != "USER" or initial["guard"]["roles"] != ["UM_ADMIN"]:
            raise RuntimeError("unexpected actor or application guard")
        denied, _ = post(base + "/" + session + "/turns", {
            "requestId": str(uuid.uuid4()),
            "inputs": {"message": "批准审批单 #2147483647", "intent": "deny-" + uuid.uuid4().hex}
        }, headers)
    state = readback(session)
    evidence = dict(created=created, denied=denied, state=state)
    print(json.dumps(evidence, indent=2))
    if not (created["http"] == 200 and denied["http"] == 403 and denied["code"] == "SYS-APP-4031"
            and state["mapping"] == "DISABLED" and state["nextTurn"] == 1
            and state["turns"] == state["events"] == state["runs"] == 0):
        raise RuntimeError("D-09 failed")
    (HERE / "denied.json").write_text(json.dumps(evidence, indent=2) + "\n", encoding="utf8")


if __name__ == "__main__":
    main()
