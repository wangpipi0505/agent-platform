"""Seed only synthetic fixed R57 assets in the isolated acceptance PostgreSQL."""
import json
from e2_fixture import ROOT, load, write
from e2_gateway_checks import PACKAGE_ID, PACKAGE_VERSION, canonical, digest, sql

WORKSPACE = "r57-precheck-flow"
SKILL = "r57-controlled-read"
GUIDE = "r57-contained-guide"


def jsonb(value):
    return "$r57$" + canonical(value) + "$r57$::jsonb"


def seed():
    tool = {"type": "HTTP", "description": "Isolated fixture GET", "endpoint": "http://127.0.0.1:18458/skill",
            "httpMethod": "GET", "authRef": "", "authScheme": "NONE", "invocationKind": "SYNC",
            "timeoutMs": 4500, "inputSchema": {"type": "object", "properties": {}},
            "outputSchema": {"type": "object"}, "riskLevel": "READ_ONLY", "guard": {},
            "execution": {"readonly": True, "sideEffect": False, "idempotent": True, "cancellable": False},
            "errorSemantics": [], "returnSpec": {}, "reconciliation": {}, "outputMaxBytes": 1048576}
    guide = {"name": "R57 Isolated Guide", "description": "Isolated fixture guide",
             "whenToUse": "验收精确版本", "modelInvocable": False, "content": "# R57\n\nIsolated fixture."}
    tool_sha, guide_sha = digest(tool), digest(guide)
    tool_sem = digest({key: val for key, val in tool.items() if key != "description"})
    guide_sem = digest({key: val for key, val in guide.items() if key != "description"})
    package = {"packageId": PACKAGE_ID, "packageVersion": PACKAGE_VERSION, "source": "isolated E2 fixture"}
    package_sha = digest(package)
    binding = {"bindings": [{"skillCode": SKILL, "version": 1, "sha256": tool_sha}]}
    graph = {"definitionVersion": "1.0", "trigger": "TASK", "entry": "s",
             "inputs": [{"name": "value", "type": "NUMBER", "required": True}],
             "outputs": [{"name": "value", "from": "${s.output.value}"}],
             "nodes": [{"id": "s", "type": "START"}, {"id": "e", "type": "END", "args": {"value": "${s.output.value}"}}],
             "edges": [{"from": "s", "to": "e"}], "joins": [],
             "executionRules": {"parallel": False, "maxParallel": 1, "cyclesForbidden": True}}
    manifest = {"metadata": {"name": "R57 exact plugin acceptance"},
                "model": {"defaultBinding": {"providerCode": "demo-provider", "modelName": "demo-model"}},
                "skills": {"guideRefs": [], "toolGrants": []}, "contextPolicy": {"maxTurns": 40, "contextBudget": 4000},
                "permission": {"roles": ["ADMIN"]}, "flowRef": WORKSPACE,
                "plugins": [{"pluginCode": "r57-directory", "version": "1.0.0",
                             "capabilities": ["SKILL:" + SKILL + "@1"]}]}
    sql(f"""
    begin;
    insert into skill.skill(tenant_id,code,name,kind,category,tags,status)
        values ('demo','{SKILL}','R57 Controlled Read','TOOL','R57 Acceptance','["r57-controlled"]','PUBLISHED'),
               ('demo','{GUIDE}','R57 Isolated Guide','GUIDE','R57 Acceptance','["r57-controlled"]','PUBLISHED')
        on conflict do nothing;
    insert into skill.skill_version(tenant_id,skill_code,version_no,status,contract,sha256,semantic_digest,published_by,published_at)
        values ('demo','{SKILL}',1,'PUBLISHED',{jsonb(tool)},'{tool_sha}','{tool_sem}','r57-isolated',now()),
               ('demo','{GUIDE}',1,'PUBLISHED',{jsonb(guide)},'{guide_sha}','{guide_sem}','r57-isolated',now())
        on conflict do nothing;
    update skill.skill s set current_version_id=v.id
        from skill.skill_version v where s.tenant_id=v.tenant_id and s.code=v.skill_code and s.tenant_id='demo'
        and s.code in ('{SKILL}','{GUIDE}') and s.current_version_id is null and v.version_no=1;
    insert into app.capability_package_version
        (tenant_id,package_id,package_version,package_sha256,declaration,software_id,software_version,binding_status,
         created_by,request_plan_sha256,resolved_mapping,resolved_by,resolved_at)
        values ('demo','{PACKAGE_ID}','{PACKAGE_VERSION}','{package_sha}',{jsonb(package)},'r57-e2-fixture',
                '1.0.0','RESOLVED','r57-isolated','{digest(binding)}',{jsonb(binding)},'r57-isolated',now())
        on conflict do nothing;
    insert into app.application(tenant_id,code,name,type,description,domain,biz_category,tags,status,created_by)
        values ('demo','{WORKSPACE}','R57 exact plugin acceptance','FLOW','Isolated acceptance fixture','','',
                '[]','DRAFT','r57-isolated') on conflict do nothing;
    insert into app.app_draft(tenant_id,app_id,app_code,draft_rev,config,definition,layout)
        select tenant_id,id,code,1,'{{}}'::jsonb,{jsonb(graph)},'{{}}'::jsonb from app.application
        where tenant_id='demo' and code='{WORKSPACE}' on conflict do nothing;
    insert into app.workspace_manifest(tenant_id,app_code,revision,manifest,digest,created_by)
        values ('demo','{WORKSPACE}',1,{jsonb(manifest)},'{digest(manifest)}','r57-isolated') on conflict do nothing;
    insert into app.platform_user_role(tenant_id,subject,platform_role,app_scope,granted_by)
        values ('demo','r60-scoped-builder','BUILDER','["{WORKSPACE}"]','r57-isolated'),
               ('demo','r60-operator','OPERATOR','["{WORKSPACE}"]','r57-isolated')
        on conflict(tenant_id,subject,platform_role) do update set
        app_scope=case when app.platform_user_role.app_scope @> EXCLUDED.app_scope
                       then app.platform_user_role.app_scope
                       else app.platform_user_role.app_scope || EXCLUDED.app_scope end;
    commit;
    """)
    actual = sql(f"select sha256 from skill.skill_version where tenant_id='demo' and skill_code='{SKILL}' and version_no=1;")
    assert actual == tool_sha, "fixed E2 tool fixture differs from desired digest"
    load(SKILL, 1, tool_sha, GUIDE, 1, guide_sha)
    write(ROOT / "package-facts.json", {"packageId": PACKAGE_ID, "version": PACKAGE_VERSION, "digest": package_sha})
    print(json.dumps({"skill": tool_sha, "guide": guide_sha, "package": package_sha, "workspace": WORKSPACE}))


if __name__ == "__main__":
    seed()

