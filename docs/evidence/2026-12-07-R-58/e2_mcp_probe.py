#!/usr/bin/env python3
"""Read back gateway decisions and peer facts in the isolated E2 network."""
import argparse
from concurrent.futures import ThreadPoolExecutor
import hashlib
import json
import time
from urllib.error import HTTPError, URLError
from urllib.request import build_opener, ProxyHandler, Request
import uuid

AUTHORITY = "http://127.0.0.1:18086"
GATEWAY = "http://127.0.0.1:18090"
PEER = "http://127.0.0.1:19470"
MCP = "/admin/mcp-connections"
OPENER = build_opener(ProxyHandler({}))
PREFIX = "r58-" + uuid.uuid4().hex[:8]


def check(condition, label):
    if not condition:
        raise RuntimeError(label)


def emit(item, **fields):
    print(json.dumps({"check": item, **fields}, sort_keys=True), flush=True)


def fetch(origin, route, method="GET", payload=None, headers=None):
    data = json.dumps(payload).encode() if payload is not None else None
    req = Request(origin + route, data, {"Content-Type": "application/json", **(headers or {})}, method=method)
    try:
        response = OPENER.open(req, timeout=20)
    except HTTPError as error:
        response = error
    with response:
        try:
            body = json.loads(response.read(2_000_000))
        except (ValueError, UnicodeError):
            body = {}
        return response.status, body


def ticket(subject, role):
    status, body = fetch(AUTHORITY, "/test/tickets", "POST", {
        "tenantId": "demo", "subject": subject, "roles": [role], "ttlSeconds": 1200,
        "attributes": {"region": ["local"], "dataLabels": ["test"],
                       "bizSystemCode": ["agent-platform"], "userId": [subject]}})
    check(status == 200 and body.get("accessToken"), "test ticket HTTP %d" % status)
    emit("isolated-ticket", role=role, subject=subject, jti=body.get("jti"))
    return body["accessToken"]


def gateway(token, method, path, payload=None, statuses=(200,), code=None):
    status, body = fetch(GATEWAY, path, method, payload, {"Authorization": "Bearer " + token})
    got = body.get("code", body.get("error"))
    emit("gateway", method=method, route=path, http=status, code=got, traceId=body.get("traceId"))
    check(status in statuses and (code is None or got == code), f"{method} {path} HTTP {status} {got}")
    return body.get("data") if 200 <= status < 300 else body


def rid(suffix):
    return {"requestId": PREFIX + "-" + suffix}


def configure(path, **options):
    status, body = fetch(PEER, "/configure", "POST", {"path": path, **options})
    check(status == 200 and body.get("configured") == path, "fixture configuration")


def facts(path=None):
    status, result = fetch(PEER, "/facts")
    check(status == 200 and isinstance(result, list), "fixture facts")
    return [fact for fact in result if path is None or fact["path"] == path]


def register(token, suffix, transport, target, *, timeout=4000, profile=False):
    code = PREFIX + "-" + suffix
    endpoint = {"endpointProfileRef" if profile else "baseEndpoint": target}
    draft = gateway(token, "POST", MCP, {**rid(suffix + "-create"), **endpoint,
                    "code": code, "name": code, "transport": transport, "timeoutMs": timeout})
    check(draft["status"] == "DRAFT" and draft["revision"] == 1, "MCP DRAFT")
    route = MCP + "/" + code
    active = gateway(token, "PUT", route, {**rid(suffix + "-activate"), "expectedRevision": 1, "status": "ACTIVE"})
    check(active["revision"] == 2 and active["status"] == "ACTIVE", "MCP ACTIVE")
    return route


def connect_profile(token, suffix, endpoint):
    code = PREFIX + "-p-" + suffix
    profiles, bindings = "/admin/connection-profiles", "/admin/environment-bindings"
    gateway(token, "POST", profiles, {**rid(suffix + "-profile"), "profileId": code, "protocol": "MCP",
            "operationAllowlist": ["tools/list", "tools/call"], "endpointPolicy": {"hosts": [PEER]},
            "authScheme": {"kind": "NONE"}, "identityPolicy": {"mode": "PLATFORM_PRINCIPAL"},
            "inputContractRefs": [], "outputContractRefs": [], "allowedUses": ["read"]})
    gateway(token, "POST", f"{profiles}/{code}/approve", {**rid(suffix + "-profile-ok"), "expectedRev": 1})
    gateway(token, "POST", bindings, {**rid(suffix + "-binding"), "bindingId": code, "environment": "e2",
            "connectionProfileId": code, "connectionProfileRev": 1, "baseEndpoint": endpoint, "secretRef": ""})
    gateway(token, "POST", f"{bindings}/{code}/approve", {**rid(suffix + "-binding-ok"), "expectedRev": 1})
    return code + "@1"


def authorize_versioned_profile(admin, builder, profile, reviewed, label):
    profile_id, revision = profile.split("@", 1)
    route = f"/admin/connection-profiles/{profile_id}/versions/{revision}/grants"
    request = {"grantee": "skill." + reviewed["skillDraftRef"].split("@", 1)[0], "allowedUses": ["read"]}
    gateway(builder, "POST", route, request, (403,), "PLATFORM_CAPABILITY_DENIED")
    grant = gateway(admin, "POST", route, request)
    check(grant.get("grantee") == request["grantee"] and grant.get("allowedUses") == ["read"],
          "exact runtime grantee and use")
    grant_id = grant.get("grantId", grant.get("id"))
    check(grant_id, "approved profile grant identity")
    emit("MCP-03", label=label + "-precise-use-grant", profile=profile, grantee=grant["grantee"],
         grantId=grant_id, allowedUses=grant["allowedUses"], binding=reviewed)


def verify_handshake(token, route, path, wanted, label):
    start = len(facts())
    view = gateway(token, "POST", route + "/test", rid(label + "-test"))
    observed = facts()[start:]
    check(view.get("ok") and view.get("protocolVersion") == wanted, "handshake " + label + " " + str(view.get("category")))
    expected = "2024-11-05" if path == "/legacy" else "2025-06-18"
    check(any(f.get("path") == path and f.get("offeredVersion") == expected for f in observed), "offered version " + label)
    if path != "/legacy":
        check(any(f.get("method") == "tools/list" and f.get("versionHeader") == wanted for f in observed), "version header")
    emit("MCP-01", label=label, revision=view["revision"], version=view["protocolVersion"], wire=observed)


def discover(token, route, label, statuses=(200,)):
    return gateway(token, "POST", route + "/discover", rid(label), statuses)


def catalog(token, route):
    return gateway(token, "GET", route + "/tools?diff=true")


def echo_tool(view):
    return next(tool for tool in view["tools"] if tool["toolName"] == "echo")


def review_body(view, label):
    return {**rid(label), "revision": view["revision"], "batchNo": view["batchNo"],
            "toolName": "echo", "schemaDigest": echo_tool(view)["schemaDigest"]}


def discover_initial(token, route, path, label):
    gateway(token, "POST", route + "/tools/review", {**rid(label + "-premature"),
            "revision": 2, "batchNo": 1, "toolName": "echo", "schemaDigest": "1" * 64}, (409,), "MCP_DISCOVERY_BATCH_STALE")
    before = len(facts(path))
    batch = discover(token, route, label + "-first")
    check(batch["status"] == "SUCCEEDED" and batch["toolCount"] == 2, "real two-tool directory")
    listed = [fact.get("cursor") for fact in facts(path)[before:] if fact["method"] == "tools/list"]
    check(listed == [None, "page-2"], "two-page catalog")
    snap = catalog(token, route)
    echo = echo_tool(snap)
    check(echo["inputSchema"]["properties"]["value"]["type"] == "integer", "input schema")
    expected = None if path == "/legacy" else "integer"
    check((echo["outputSchema"] or {}).get("properties", {}).get("echo", {}).get("type") == expected, "output schema")
    reviewed = gateway(token, "POST", route + "/tools/review", review_body(snap, label + "-review"))
    check(reviewed["skillDraftRef"].endswith("@1") and reviewed["status"] == "AUTHORIZED", "review creates draft v1")
    emit("MCP-02", label=label, batch=batch, pages=listed, tool=echo, reviewed=reviewed)
    return snap, reviewed


def check_changed(token, route, path, original, reviewed, label):
    configure(path, directory="changed")
    receipt = discover(token, route, label + "-changed")
    snap = catalog(token, route)
    check(snap.get("diff") == {"added": ["new_status"], "changed": ["echo"], "removed": ["old_status"]},
          "complete catalog diff")
    gateway(token, "POST", route + "/tools/review", review_body(original, label + "-stale"),
            (409,), "MCP_DISCOVERY_BATCH_STALE")
    result = gateway(token, "POST", route + "/tools/review", review_body(snap, label + "-review-v2"))
    check(result["skillDraftRef"] == reviewed["skillDraftRef"][:-1] + "2", "same skill gets new version")
    check(result["schemaDigest"] != reviewed["schemaDigest"], "schema changed")
    emit("MCP-02/06", label=label, batch=receipt, diff=snap["diff"], original=reviewed, reReviewed=result)


def failure_matrix(token, route, path):
    latest = catalog(token, route)["catalogBatchNo"]
    for options, category in [({"rejectAuth": True}, "AUTH_FAILED"), ({"badProtocol": True}, "PROTOCOL_ERROR"),
                              ({"failPage": True}, "PROTOCOL_ERROR"),
                              ({"delayOnce": 2200, "delayMethod": "initialize"}, "TIMEOUT")]:
        configure(path, **options)
        start = len(facts())
        receipt = discover(token, route, "fail-" + next(iter(options)))
        check(receipt["status"] == "FAILED" and receipt["category"] == category and receipt["catalogPreserved"],
              "failure retained previous catalog " + category + " got " + str(receipt.get("category")))
        check(catalog(token, route)["catalogBatchNo"] == latest, "retained catalog pointer")
        wire = facts()[start:]
        check(not any(f.get("path") == "/legacy" for f in wire), "no transport fallback")
        emit("MCP-04", category=category, receipt=receipt, latestCatalog=latest, wire=wire)
    configure(path)
    route = register(token, "refused", "STREAMABLE_HTTP", "http://127.0.0.1:19479/unavailable", timeout=1000)
    view = discover(token, route, "fail-refused")
    check(view["status"] == "FAILED" and view["category"] == "UNREACHABLE", "unreachable TCP probe")
    emit("MCP-04", category="UNREACHABLE", receipt=view)


def await_held(path, prior):
    deadline = time.monotonic() + 4
    while time.monotonic() < deadline:
        if any(f.get("heldMs") for f in facts(path)[prior:]):
            return
        time.sleep(0.05)
    raise RuntimeError("fixture did not see the held request")


def race(token, route, path):
    with ThreadPoolExecutor(max_workers=2) as pool:
        configure(path, delayOnce=1800, delayMethod="initialize")
        before = len(facts(path))
        first = pool.submit(discover, token, route, "race-early", (200, 409))
        await_held(path, before)
        replay = discover(token, route, "race-early")
        check(replay["status"] == "RUNNING", "same request reads RUNNING")
        second = discover(token, route, "race-late")
        first.result()
        terminal = discover(token, route, "race-early")
        check(terminal["status"] == "FAILED" and terminal["category"] == "MCP_DISCOVERY_BATCH_STALE", "out-of-order batch")
        check(catalog(token, route)["catalogBatchNo"] == second["batchNo"], "younger catalog remains current")
        emit("MCP-05", label="out-of-order", running=replay, terminal=terminal, current=second)

        for revision, update in ((2, {"timeoutMs": 4500}), (3, {"status": "DISABLED"})):
            configure(path, delayOnce=1800, delayMethod="initialize")
            before = len(facts(path))
            label = "race-rev-" + str(revision)
            first = pool.submit(discover, token, route, label, (200, 409))
            await_held(path, before)
            now = gateway(token, "PUT", route, {**rid(label + "-update"), "expectedRevision": revision, **update})
            first.result()
            replay = discover(token, route, label)
            check(now["revision"] == revision + 1 and replay["revision"] == revision and replay["status"] == "FAILED",
                  "old revision terminal batch")
            check(replay["category"] in {"MCP_CONNECTION_DISABLED", "MCP_CONNECTION_REVISION_STALE"}, "revision category")
            head = gateway(token, "GET", route)
            check(head["lastTestResult"] is None and head["catalogBatchNo"] is None, "old facts do not mutate new head")
            emit("MCP-05", label=label, terminal=replay, head={k: head[k] for k in ("revision", "status", "catalogBatchNo")})
    configure(path)


def late_probe(token):
    path = "/compat"
    route = register(token, "late-test", "STREAMABLE_HTTP", PEER + path)
    try:
        configure(path, delayOnce=1800, delayMethod="initialize")
        before = len(facts(path))
        with ThreadPoolExecutor(max_workers=1) as pool:
            future = pool.submit(gateway, token, "POST", route + "/test", rid("late-test"))
            await_held(path, before)
            gateway(token, "PUT", route, {**rid("late-edit"), "expectedRevision": 2, "timeoutMs": 4800})
            response = future.result()
        check(response["ok"] and response["discarded"] and response.get("discardReason") == "REVISION_CHANGED",
              "expired in-flight handshake reply discarded")
        head = gateway(token, "GET", route)
        check(head["revision"] == 3 and head["lastTestResult"] is None and head["lastTestAt"] is None,
              "late test cannot update current revision")
        emit("MCP-05", label="in-flight connection test", test=response, headRevision=head["revision"])
    finally:
        configure(path)


def authorized_debug(token, profile, peer_path, label, reviewed, model_entry):
    code = reviewed["skillDraftRef"].split("@")[0]
    skill = "/admin/skills/" + code
    draft = gateway(token, "GET", skill)
    definition = draft.get("definition")
    if definition is None:
        versions = gateway(token, "GET", skill + "/versions")
        definition = next((version.get("definition") for version in versions if version.get("definition")), None)
    check(isinstance(definition, dict), "editable draft contract")
    definition["guard"] = {"roles": ["ADMIN"], "attributes": {"region": ["local"]}}
    saved = gateway(token, "PUT", skill + "/draft", definition)
    debug_url = skill + "/drafts/1/connection-test"
    if profile:
        before = len(facts(peer_path))
        denied = gateway(token, "POST", debug_url, {**rid(label + "-ungranted"), "inputs": {"value": 7}}, (200, 400, 403, 409))
        time.sleep(1.5)
        check(not any(f["method"] == "tools/call" for f in facts(peer_path)[before:]), "ungranted tools/call")
        emit("MCP-03", label=label + "-ungranted", status=denied.get("status"), calls=0)
        gateway(token, "POST", "/admin/connection-profiles/" + profile.replace("@", "/versions/") + "/grants",
                {"grantee": "skill." + code, "allowedUses": ["read"]})
    start = len(facts(peer_path))
    debug = gateway(token, "POST", debug_url, {**rid(label + "-debug"), "inputs": {"value": 7}})
    call_id = debug.get("controlledCallId")
    check(call_id, "controlled debug call identity")
    for _ in range(20):
        connection = gateway(token, "POST", debug_url, {"controlledCallId": call_id})
        if connection.get("ok"):
            break
        time.sleep(0.5)
    check(connection.get("ok"), "controlled debug connection evidence")
    wire = [f for f in facts(peer_path)[start:] if f["method"] == "tools/call"]
    check(len(wire) == 1 and wire[0]["tool"] == "echo" and wire[0]["arguments"] == {"value": 7}, "exact debug request")
    emit("MCP-03", label=label + "-authorized-debug", callId=call_id, runId=debug.get("runId"),
         contractDigest=saved.get("sha256"), binding=reviewed, wire=wire)
    if model_entry:
        acceptance = gateway(token, "POST", skill + "/drafts/1/acceptance", {"modelEntryId": model_entry,
                             "cases": [{"question": "Call the sole echo tool with integer value 7.",
                                        "expectSelected": code, "expectArgs": {"value": 7}}]})
        check(acceptance.get("pass"), "model selection acceptance")
        published = gateway(token, "POST", skill + "/versions/1/publish")
        emit("MCP-03", label=label + "-published", skillRef=reviewed["skillDraftRef"], sha=published.get("sha256"))


def main(args):
    admin = ticket(args.admin, "ADMIN")
    builder = ticket(args.builder, "BUILDER")
    user = ticket(args.user, "USER")
    start = len(facts())
    failures = []

    def attempt(label, action, *params):
        try:
            return action(*params)
        except (RuntimeError, URLError, KeyError, StopIteration, TypeError) as error:
            detail = str(error)
            failures.append(label)
            emit("probe-failed", label=label, detail=detail)
            return None

    for path in ("/legacy", "/stream", "/compat"):
        configure(path)

    def user_denied():
        before = len(facts())
        gateway(user, "POST", MCP, {**rid("forbidden"), "code": PREFIX + "-forbidden", "name": "Forbidden",
                "transport": "STREAMABLE_HTTP", "baseEndpoint": PEER + "/stream", "timeoutMs": 1400}, (403,))
        check(len(facts()) == before, "unauthorized actor produces zero MCP requests")
        emit("MCP-03", label="register denied for USER", calls=0)

    if not args.profiles_only:
        attempt("MCP-03-user-guard", user_denied)
        stream = register(admin, "stream", "STREAMABLE_HTTP", PEER + "/stream", timeout=1500)
        legacy = register(admin, "sse", "SSE_LEGACY", PEER + "/legacy")
        compatible = register(admin, "compat", "STREAMABLE_HTTP", PEER + "/compat")
        for route, path, version, label in ((legacy, "/legacy", "2024-11-05", "legacy-direct"),
                                           (stream, "/stream", "2025-06-18", "stream-direct"),
                                           (compatible, "/compat", "2025-03-26", "compatible-direct")):
            attempt("MCP-01-" + label, verify_handshake, admin, route, path, version, label)
        attempt("MCP-06-builder-tenant-read-denied", gateway, builder, "GET", stream + "/tools", None, (403,))
        current = attempt("MCP-02-stream-direct", discover_initial, admin, stream, "/stream", "stream-direct")
        legacy_current = attempt("MCP-02-legacy-direct", discover_initial, admin, legacy, "/legacy", "legacy-direct")
        if args.debug:
            for item, path, label in ((current, "/stream", "stream-direct"), (legacy_current, "/legacy", "legacy-direct")):
                if item is not None:
                    attempt("MCP-03-" + label, authorized_debug, admin, None, path, label, item[1], None)
        if current is not None:
            attempt("MCP-04-failure-matrix", failure_matrix, admin, stream, "/stream")
            attempt("MCP-02/06-changed-stream", check_changed, admin, stream, "/stream", *current, "stream-direct")
        attempt("MCP-05-late-results", race, admin, compatible, "/compat")
        attempt("MCP-05-late-test", late_probe, admin)
    for path, transport, version, label in (("/legacy", "SSE_LEGACY", "2024-11-05", "sse-profile"),
                                           ("/stream", "STREAMABLE_HTTP", "2025-06-18", "stream-profile")):
        configure(path)
        profile = attempt("MCP-01-approve-" + label, connect_profile, admin, label, PEER + path)
        if profile is None:
            continue
        route = register(admin, label, transport, profile, profile=True)
        attempt("MCP-01-" + label, verify_handshake, admin, route, path, version, label)
        reviewed = attempt("MCP-02-" + label, discover_initial, admin, route, path, label)
        if reviewed is not None:
            if args.debug:
                attempt("MCP-03-" + label, authorized_debug, admin, profile, path, label, reviewed[1], args.model_entry)
            else:
                attempt("MCP-03-" + label + "-grant", authorize_versioned_profile, admin, builder, profile, reviewed[1], label)
    emit("fixture-facts", prefix=PREFIX, events=facts()[start:])
    emit("probe-summary", prefix=PREFIX, failed=failures)
    return 1 if failures else 0


def workspace_connection(args):
    code = args.workspace_connection
    admin, builder = ticket(args.admin, "ADMIN"), ticket(args.builder, "BUILDER")
    scope, other = args.builder_app, args.other_app
    check(scope and other and scope != other, "two distinct, scoped builder workspaces required")
    route = MCP + "/" + code
    query = "?appCode=" + scope
    before = len(facts())
    gateway(builder, "GET", route + "/tools" + query, statuses=(403,))
    head = gateway(admin, "GET", route)
    pin = {"connectionCode": code, "revision": head["revision"], "transport": head["transport"]}
    digest = hashlib.sha256(json.dumps(pin, sort_keys=True, separators=(",", ":")).encode()).hexdigest()
    capability = {"type": "MCP_CONNECTION", "ref": f'{code}@{head["revision"]}', "digest": digest}
    payload = {"code": PREFIX + "-scope", "name": "MCP workspace connection test",
               "sourceType": "DIRECTORY", "location": "r58-connection", **rid("source")}
    source = gateway(admin, "POST", "/admin/plugin-sources", payload)["id"]
    source_route = f"/admin/plugin-sources/{source}"
    started = gateway(admin, "POST", source_route + "/discover", {**rid("catalog"), "reason": "isolated MCP scope"}, (202,))
    discovery = started["discoveryId"]
    for _ in range(40):
        result = gateway(admin, "GET", source_route + "/discoveries/" + discovery)
        if result["status"] in ("SUCCEEDED", "FAILED"):
            break
        time.sleep(0.25)
    check(result["status"] == "SUCCEEDED", "workspace fixture directory discovery")
    candidate = next(row for row in result["changes"]["added"] if row["plugin"] == "r58-connection-test")
    check(candidate["capabilities"] == [capability], "workspace catalog capability pin")
    version = candidate["versionId"]
    registered = gateway(admin, "GET", f"/admin/plugins?source={source}")
    manifest = next(row for row in registered if row["versionId"] == version)
    plugin = f"/admin/plugins/{version}"
    gateway(admin, "POST", plugin + "/enable", {**rid("confirmed"), "manifestDigest": manifest["manifestDigest"],
                                               "discoveryId": discovery})
    grant = gateway(admin, "POST", plugin + "/grants", {**rid("scope-grant"), "granteeType": "WORKSPACE",
                    "granteeCode": scope, "capabilities": [capability]})
    try:
        connection = gateway(builder, "GET", route + query)
        tools = gateway(builder, "GET", route + "/tools" + query)
        check(connection.get("code") == code and connection.get("revision") == pin["revision"], "exact workspace pin")
        check(not {"baseEndpoint", "endpointProfileRef", "secretConfigured"} & connection.keys(), "workspace secrecy")
        check(tools.get("tools") == [], "connection-only grant exposes zero tools")
        gateway(builder, "GET", route + "/tools?appCode=" + other, statuses=(403,))
        gateway(builder, "GET", route + "/tools?appCode=" + PREFIX + "-forged", statuses=(403,))
        emit("MCP-06", label="workspace exact connection-only read", app=scope, otherApp=other, grant=grant["grantId"],
             connection=connection, tools=tools, capability=capability)
    finally:
        gateway(admin, "DELETE", "/admin/plugins/grants/" + str(grant["grantId"]),
                {**rid("scope-revoke"), "reason": "isolated acceptance complete"})
    gateway(builder, "GET", route + "/tools" + query, statuses=(403,))
    check(len(facts()) == before, "workspace reads produce no remote I/O")
    emit("MCP-06", label="workspace revoke denies further reads", app=scope, calls=0)
    return 0


def legacy_catalog(admin):
    path = "/legacy"
    configure(path)
    code = PREFIX + "-legacy-skill"
    before = len(facts())
    draft = gateway(admin, "POST", "/admin/skills", {
        "code": code, "name": "Legacy MCP SSE fixture", "description": "Standalone MCP SSE skill",
        "type": "MCP", "endpoint": PEER + path, "toolName": "echo", "timeoutMs": 4000,
        "inputSchema": {"type": "object"}, "outputSchema": {"type": "object"},
        "execution": {"readonly": True, "sideEffect": False, "idempotent": True, "cancellable": False},
        "guard": {"roles": ["ADMIN"], "attributes": {"region": ["local"]}}})
    check(draft.get("mcpBinding") is None and draft.get("definition", {}).get("mcpBinding") is None,
          "legacy skill is standalone")
    result = gateway(admin, "POST", "/admin/skills/" + code + "/drafts/1/mcp-tools", {})
    check(result["protocolVersion"] == "2024-11-05" and "echo" in [tool["name"] for tool in result["tools"]],
          "legacy standalone tool discovery")
    wire = facts()[before:]
    check([event.get("cursor") for event in wire if event["method"] == "tools/list"] == [None, "page-2"]
          and not any(event["method"] == "tools/call" for event in wire), "legacy SSE two pages without calling tools")
    emit("MCP-06", label="standalone legacy draft uses original SSE path", skillRef=code + "@1",
         version=result["protocolVersion"], wire=wire)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--admin", default="r60-admin")
    parser.add_argument("--builder", default="r58-builder")
    parser.add_argument("--user", default="r58-user")
    parser.add_argument("--builder-app")
    parser.add_argument("--workspace-connection")
    parser.add_argument("--other-app")
    parser.add_argument("--profiles-only", action="store_true")
    parser.add_argument("--late-probe", action="store_true")
    parser.add_argument("--legacy-catalog", action="store_true")
    parser.add_argument("--debug", action="store_true")
    parser.add_argument("--model-entry", type=int)
    options = parser.parse_args()
    if options.late_probe:
        late_probe(ticket(options.admin, "ADMIN"))
    elif options.legacy_catalog:
        legacy_catalog(ticket(options.admin, "ADMIN"))
    else:
        raise SystemExit(workspace_connection(options) if options.workspace_connection else main(options))
