"""Optional end-to-end egress check on the same isolated E2 PostgreSQL and gateway."""
import argparse
import json
import time
from e2_fixture import ROOT, write
from e2_gateway_checks import Acceptance, GATEWAY, canonical, command, digest, rid, sql
from e2_seed import WORKSPACE as ORIGINAL_WORKSPACE, SKILL as ORIGINAL_SKILL, jsonb

WORKSPACE = ORIGINAL_WORKSPACE
SKILL = ORIGINAL_SKILL
PLUGIN = "r57-directory"

ORIGIN = "https://r57-fixture.invalid"
SECRET_FIELDS = {"secretOnce", "apiKeyOnce", "ticket", "accessToken"}


def public(value):
    if isinstance(value, dict):
        return {key: public(item) for key, item in value.items() if key not in SECRET_FIELDS}
    if isinstance(value, list):
        return [public(item) for item in value]
    return value


def http(method, path, authorization, data=None):
    options = ["exec", "-T", "runtime-edge", "curl", "-sS", "--max-time", "12", "-X", method,
               "-w", "\n%{http_code}", "-H", "Authorization: " + authorization, "-H", "Origin: " + ORIGIN]
    if data is not None:
        options += ["-H", "Content-Type: application/json", "--data-binary", canonical(data)]
    raw = command(options + [GATEWAY + path])
    body, status = raw.rsplit("\n", 1)
    return int(status), json.loads(body) if body else {}


def freeze_release():
    row = sql(f"""
       select json_build_object('skillVersionId',id,'code',skill_code,'version',version_no,
           'sha256',sha256,'enabled',true,'kind','TOOL')::text from skill.skill_version
       where tenant_id='demo' and skill_code='{SKILL}' and version_no=1;
    """)
    pin = json.loads(row)
    config = {"flowRef": WORKSPACE, "guard": {}}
    graph = {"definitionVersion": "1.0", "trigger": "TASK", "entry": "s", "inputs": [],
             "outputs": [{"name": "ok", "type": "BOOLEAN", "from": "${lookup.output.ok}"}],
             "nodes": [{"id": "s", "type": "START"},
                       {"id": "lookup", "type": "SKILL", "args": {}, "skillRef": {"code": SKILL, "version": 1}},
                       {"id": "e", "type": "END", "args": "${lookup.output}"}],
             "edges": [{"from": "s", "to": "lookup"}, {"from": "lookup", "to": "e"}], "joins": [],
             "executionRules": {"parallel": False, "maxParallel": 1, "cyclesForbidden": True}}
    cand = {"appCode": WORKSPACE, "type": "FLOW", "name": "R57 exact plugin acceptance",
            "description": "Isolated acceptance fixture", "domain": "", "bizCategory": "", "tags": [],
            "config": config, "definition": graph}
    sha = digest(cand)
    snapshot = {**cand, "candidateSha256": sha, "versionNo": 1, "draftRev": 1,
                "appVersionId": WORKSPACE + "@1", "interpreterVersion": "1.0",
                "dependencyVersions": {"skillRefs": [pin], "modelRefs": []}}
    profile, release = "ip-" + WORKSPACE + "-pinned", "rel-" + WORKSPACE + "-pinned"
    manifest_record = sql(f"""
        select manifest::text from app.workspace_manifest
        where tenant_id='demo' and app_code='{ORIGINAL_WORKSPACE}' and revision=1;
    """)
    manifest = json.loads(manifest_record)
    manifest["flowRef"] = WORKSPACE
    manifest["plugins"] = [{"pluginCode": PLUGIN, "version": "1.0.0", "capabilities": ["SKILL:" + SKILL + "@1"]}]
    release_sha = digest(["config-release", WORKSPACE, 1, sha, 1, profile, 1, [], []])
    sql(f"""
    begin;
    insert into app.application(tenant_id,code,name,type,description,domain,biz_category,tags,status,created_by)
        select tenant_id,'{WORKSPACE}',name,type,description,domain,biz_category,tags,'DRAFT','r57-isolated'
        from app.application where tenant_id='demo' and code='{ORIGINAL_WORKSPACE}' on conflict do nothing;
    insert into app.app_draft(tenant_id,app_id,app_code,draft_rev,config,definition,layout)
        select a.tenant_id,a.id,a.code,1,{jsonb(config)},{jsonb(graph)},'{{}}'::jsonb from app.application a
        where a.tenant_id='demo' and a.code='{WORKSPACE}' on conflict do nothing;
    insert into app.workspace_manifest(tenant_id,app_code,revision,manifest,digest,created_by)
        values ('demo','{WORKSPACE}',1,{jsonb(manifest)},'{digest(manifest)}','r57-isolated') on conflict do nothing;
    insert into app.app_version(tenant_id,app_id,app_draft_id,app_code,version_no,draft_rev,candidate_sha256,snapshot,eval_report_id,published_by)
        select tenant_id,app_id,id,app_code,1,1,'{sha}',{jsonb(snapshot)},'r57-fixture-eval','r57-isolated'
        from app.app_draft where tenant_id='demo' and app_code='{WORKSPACE}' on conflict do nothing;
    update app.application set current_version_no=1,status='PUBLISHED'
        where tenant_id='demo' and code='{WORKSPACE}' and current_version_no is null;
    insert into app.skill_reference(tenant_id,app_code,app_version_no,skill_code,skill_version,app_version_id)
        select tenant_id,app_code,version_no,'{SKILL}',1,id from app.app_version
        where tenant_id='demo' and app_code in ('{ORIGINAL_WORKSPACE}','{WORKSPACE}') and version_no=1
           and snapshot #>> '{{dependencyVersions,skillRefs,0,code}}'='{SKILL}' on conflict do nothing;
    insert into app.assistant_experience(tenant_id,app_code,current_rev,status,created_by)
        values ('demo','{WORKSPACE}',1,'APPROVED','r57-isolated') on conflict do nothing;
    insert into app.assistant_experience_revision(tenant_id,app_code,experience_rev,title,declaration_sha256,created_by)
        values ('demo','{WORKSPACE}',1,'R57 exact plugin acceptance','{digest(WORKSPACE)}','r57-isolated') on conflict do nothing;
    insert into app.integration_profile(tenant_id,profile_id,app_code,current_rev,status,created_by)
        values ('demo','{profile}','{WORKSPACE}',1,'APPROVED','r57-isolated') on conflict do nothing;
    insert into app.integration_profile_revision(tenant_id,profile_id,profile_rev,biz_system_code,environment,mode,declaration_sha256,created_by)
        values ('demo','{profile}',1,'r57-fixture','demo','L2','{digest(profile)}','r57-isolated') on conflict do nothing;
    insert into app.integration_config_release(tenant_id,release_id,app_code,app_version,candidate_sha256,experience_rev,
        integration_profile_id,integration_profile_rev,activation_scope,status,digest,created_by,manifest_revision,manifest_digest)
        select 'demo','{release}','{WORKSPACE}',1,'{sha}',1,'{profile}',1,'demo','ACTIVE',
            '{release_sha}','r57-isolated',1,digest
        from app.workspace_manifest where tenant_id='demo' and app_code='{WORKSPACE}' and revision=1 on conflict do nothing;
    insert into app.integration_config_release_activation(tenant_id,app_code,scope,release_id,activated_by)
        values ('demo','{WORKSPACE}','demo','{release}','r57-isolated') on conflict do nothing;
    commit;
    """)
    return {"candidateSha256": sha, "releaseDigest": release_sha, "skill": pin}


def guarded_source(check):
    contract = json.loads(sql(f"""
        select contract::text from skill.skill_version
        where tenant_id='demo' and skill_code='{ORIGINAL_SKILL}' and version_no=1
    """))
    contract["guard"] = {"roles": ["AGENT_OPERATOR"]}
    contract_sha = digest(contract)
    semantic = digest({name: value for name, value in contract.items() if name != "description"})
    sql(f"""
        begin;
        insert into skill.skill(tenant_id,code,name,kind,category,tags,status)
            values ('demo','{SKILL}','R57 Guarded Read','TOOL','R57 Acceptance','["r57-controlled"]','PUBLISHED')
            on conflict do nothing;
        insert into skill.skill_version(tenant_id,skill_code,version_no,status,contract,sha256,semantic_digest,published_by,published_at)
            values ('demo','{SKILL}',1,'PUBLISHED',{jsonb(contract)},'{contract_sha}','{semantic}','r57-isolated',now())
            on conflict do nothing;
        update skill.skill s set current_version_id=v.id from skill.skill_version v
            where s.tenant_id=v.tenant_id and s.code=v.skill_code and s.tenant_id='demo'
                and s.code='{SKILL}' and s.current_version_id is null and v.version_no=1;
        commit;
    """)
    actual = sql(f"select sha256 from skill.skill_version where tenant_id='demo' and skill_code='{SKILL}' and version_no=1")
    assert actual == contract_sha, actual
    capability = {"type": "SKILL", "ref": SKILL + "@1", "digest": contract_sha}
    asset = {"code": PLUGIN, "name": PLUGIN, "version": "1.0.0", "capabilities": [capability]}
    rows = [row for row in check.listing("guarded-registry") if row["pluginCode"] == PLUGIN]
    if rows:
        assert len(rows) == 1 and rows[0]["manifestDigest"] == digest(asset), rows
        return rows[0]["versionId"]
    write(ROOT / "directory" / "demo" / PLUGIN / "plugins.json", {"plugins": [asset]})
    source = check.source("DIRECTORY", PLUGIN)
    check.exact_initial("DIRECTORY", source, PLUGIN, "1.0.0", asset)
    version, discovery, sha = check.versions["DIRECTORY"]
    enabled = check.request("guarded-enable", "POST", "/admin/plugins/{}/enable".format(version),
                            data={"requestId": rid("guarded-enable"), "discoveryId": discovery, "manifestDigest": sha})["data"]
    assert enabled["status"] == "ENABLED", enabled
    return version

def skill_wire(checks):
    return [entry for entry in checks.wire_requests() if entry["kind"] == "skill"]


def trial(checks, credential, tag, facts):
    status, minted = http("POST", "/embed/ticket", "ApiKey " + credential, {
        "appCode": WORKSPACE, "userId": "r57-runtime", "roles": ["OPERATOR"],
        "attributes": {"region": ["local"], "dataLabels": ["test"]}, "environment": "demo",
    })
    facts[tag + " mint"] = {"status": status, "body": public(minted)}
    if status != 200:
        raise AssertionError("gateway integration ticket rejected {} {}".format(status, minted.get("code")))
    ticket = "Bearer " + minted["data"]["ticket"]
    req_id = rid("egress-" + tag)
    status, task = http("POST", "/v1/apps/" + WORKSPACE + "/tasks", ticket, {
        "mode": "AGENT", "requestId": req_id, "goal": "R57 controlled read", "inputs": {},
    })
    facts[tag + " admission"] = {"status": status, "body": public(task)}
    return req_id, status, task


def terminal(req_id, facts, tag):
    db_req = "integration-" + digest(["r57-fixture", WORKSPACE, req_id])
    for _ in range(50):
        item = sql(f"""
          select json_build_object('taskId',t.public_id,'taskState',t.state,'runId',r.public_id,
            'runStatus',r.status,'output',r.output,'error',r.error,
            'calls',coalesce((select json_agg(json_build_object('versionId',c.skill_version_id,
              'status',c.status,'contractSha256',c.skill_contract_sha256,'id',c.id)) from engine.tool_call c where c.run_id=r.id),'[]'))
          from engine.task t join engine.task_step s on s.task_id=t.id
            join engine.run r on r.id=s.run_id where t.tenant_id='demo' and t.request_id='{db_req}';
        """)
        if item:
            facts[tag + " fact"] = json.loads(item)
            if facts[tag + " fact"]["runStatus"] in ("SUCCEEDED", "FAILED", "CANCELLED"):
                return facts[tag + " fact"]
        time.sleep(0.4)
    raise AssertionError("E2 task did not reach a terminal run: " + tag)


def check_disabled(check, cred, version, results):
    plugin = next(row for row in check.listing("disable-target") if row["versionId"] == version)
    plugin_path = "/admin/plugins/{}".format(version)
    source_path = "/admin/plugin-sources/{}".format(plugin["sourceId"])
    gids = check.request("active-workspace-grant-before-disable", "GET", plugin_path + "/grants")["data"]["items"]
    assert any(row["granteeCode"] == WORKSPACE and row["status"] == "GRANTED" for row in gids), gids
    baseline = skill_wire(check)

    def denied(tag):
        _, status, reply = trial(check, cred, tag, results)
        assert status == 422 and reply["code"] == "RESOURCE_NOT_LOADABLE", reply
        facts = reply["data"]["resources"]
        assert any(row["kind"] == "PLUGIN" and row["ref"] == PLUGIN + "@1.0.0"
                   and row["status"] == "DISABLED" and row["reasonCode"] == "PLUGIN_VERSION_DISABLED"
                   for row in facts), reply
        assert skill_wire(check) == baseline, "unexpected wire during " + tag

    try:
        status = check.request("disable-version", "POST", plugin_path + "/disable",
                               data={"requestId": rid("disable-version"), "reason": "isolated acceptance"})["data"]
        assert status["status"] == "DISABLED", status
        denied("version disabled")
    finally:
        check.request("restore-version", "POST", plugin_path + "/enable", data={
            "requestId": rid("restore-version"), "discoveryId": plugin["confirmationDiscoveryId"],
            "manifestDigest": plugin["manifestDigest"]})
    try:
        status = check.request("disable-source", "POST", source_path + "/disable",
                               data={"requestId": rid("disable-source"), "reason": "isolated acceptance"})["data"]
        assert status["status"] == "DISABLED", status
        denied("source disabled")
    finally:
        check.request("restore-source", "POST", source_path + "/enable", data={"requestId": rid("restore-source")})
    results["disabled wire"] = skill_wire(check)[len(baseline):]
    assert not results["disabled wire"], results["disabled wire"]

def main():
    results = {}
    check = Acceptance(WORKSPACE)
    grant = None
    cred = None
    try:
        if SKILL == ORIGINAL_SKILL:
            first_pass = json.loads((ROOT / "result.json").read_text(encoding="utf-8"))
            version = first_pass["checks"]["PLG-01 DIRECTORY"]["details"]["versionId"]
        else:
            version = guarded_source(check)
        path = "/admin/plugins/{}/grants".format(version)
        results["frozen"] = freeze_release()
        refs = "/admin/skills/" + SKILL + "/referenced-by"
        def scoped_references():
            all_refs = check.request("admin-references", "GET", refs)["data"]
            builder_refs = check.request("builder-references", "GET", refs, role="BUILDER_GLOBAL")["data"]
            rejected = check.request("scoped-builder-references", "GET", refs, role="BUILDER", expected=(403,))
            assert any(r["app_code"] == WORKSPACE and r["skill_version"] == 1 for r in all_refs), all_refs
            assert builder_refs == all_refs and rejected["code"] == "PLATFORM_CAPABILITY_DENIED", rejected
            return {"admin": all_refs, "globalBuilder": builder_refs, "scopedBuilder": rejected["code"]}
        check.result("PLG-05 exact nonempty application references and scoped visibility", scoped_references)
        payload = {"requestId": rid("egress-grant"), "granteeType": "WORKSPACE", "granteeCode": WORKSPACE,
                   "capabilities": ["SKILL:" + SKILL + "@1"]}
        grant = check.request("egress-grant", "POST", path, data=payload)["data"]["grantId"]
        check.grant_id = grant
        issued = check.request("integration-credential", "POST", "/admin/apps/" + WORKSPACE + "/integration/credentials",
                               data={"bizSystemCode": "r57-fixture", "allowedOrigins": [ORIGIN],
                                     "claimLimits": {"principalIds": ["r57-runtime"], "roles": ["OPERATOR"],
                                                     "attributes": {"region": ["local"], "dataLabels": ["test"]}},
                                     "roleMapping": {"OPERATOR": "AGENT_OPERATOR"}}, record=False)
        cred = issued["data"]["apiKeyOnce"]
        results["credential"] = public(issued)
        if WORKSPACE == "r57-verify-b3-flow":
            check_disabled(check, cred, version, results)
            results["state"] = "PASS"
            return True
        before = skill_wire(check)
        req_id, status, _ = trial(check, cred, "authorized", results)
        assert status == 200, results["authorized admission"]
        legal = terminal(req_id, results, "authorized")
        after = skill_wire(check)
        results["authorized wire"] = after[len(before):]
        assert legal["runStatus"] == "SUCCEEDED" and legal["output"]["ok"] is True, legal
        assert len(results["authorized wire"]) == 1 and len(legal["calls"]) == 1, results
        assert legal["calls"][0]["contractSha256"] == results["frozen"]["skill"]["sha256"], legal
        delay = ROOT / "skill-delay.json"
        write(delay, {"seconds": 2.5})
        try:
            inflight, status, reply = trial(check, cred, "already admitted", results)
            assert status == 200, reply
            deadline = time.monotonic() + 10
            while time.monotonic() < deadline and len(skill_wire(check)) == len(after):
                time.sleep(0.15)
            started = skill_wire(check)
            assert len(started) == len(after) + 1, started
            results["in-flight wire start"] = started[-1]
            results["revocation"] = check.revoke()
            results["revokedAtFixtureClock"] = time.time()
            grant = None
            history = terminal(inflight, results, "already admitted")
            completions = [item for item in check.wire_requests()
                           if item["kind"] == "skill_complete" and item["ts"] >= started[-1]["ts"]]
            assert history["runStatus"] == "SUCCEEDED" and len(completions) == 1, (history, completions)
            assert completions[0]["ts"] > results["revokedAtFixtureClock"], completions[0]
            assert history["calls"][0]["contractSha256"] == results["frozen"]["skill"]["sha256"], history
            results["in-flight wire completion"] = completions[0]
        finally:
            write(delay, {"seconds": 0})
        before_denied = skill_wire(check)
        request, status, response = trial(check, cred, "after revoke", results)
        if status == 200:
            denied = terminal(request, results, "after revoke")
            assert denied["runStatus"] != "SUCCEEDED", denied
        else:
            assert status in (409, 422, 403), response
            assert response.get("code") == "RESOURCE_NOT_LOADABLE", response
        results["after revoke wire"] = skill_wire(check)[len(before_denied):]
        assert not results["after revoke wire"], results["after revoke wire"]
        persisted = terminal(req_id, results, "authorized")
        results["initial receipt retained"] = all(persisted[field] == legal[field]
                                                 for field in ("runId", "runStatus", "output", "calls"))
        assert results["initial receipt retained"]
        results["state"] = "PASS"
    except (AssertionError, KeyError, RuntimeError, ValueError) as error:
        results["state"] = "FAIL"
        results["reason"] = str(error)
    finally:
        if grant is not None:
            check.result("cleanup test grant", check.revoke)
        if cred is not None:
            check.result("cleanup integration credential", lambda: check.request(
                "credential-revoke", "POST", "/admin/apps/" + WORKSPACE + "/integration/credentials/r57-fixture/revoke"))
        results["gateway"] = check.requests
        results["cleanup"] = check.results
        write(ROOT / ("egress-" + WORKSPACE + ".json"), results)
        print(json.dumps({"state": results["state"], "reason": results.get("reason", "")}, ensure_ascii=False))
    return results["state"] == "PASS"


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("--workspace", choices=[ORIGINAL_WORKSPACE, "r57-verify-b-flow", "r57-verify-b2-flow", "r57-verify-b3-flow"], default=ORIGINAL_WORKSPACE)
    WORKSPACE = parser.parse_args().workspace
    if WORKSPACE in ("r57-verify-b2-flow", "r57-verify-b3-flow"):
        SKILL, PLUGIN = "r57-controlled-read-bound", "r57-bound-verified"
    if WORKSPACE == "r57-verify-b3-flow":
        PLUGIN = "r57-bound-disable-verified"
    raise SystemExit(not main())

