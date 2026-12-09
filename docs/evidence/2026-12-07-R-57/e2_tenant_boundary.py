"""Create a foreign-tenant synthetic fixture and verify the demo gateway cannot read it."""
import json
from e2_fixture import ROOT, write
from e2_gateway_checks import Acceptance, digest, sql
from e2_seed import jsonb

TENANT = "t-r57-other"
SOURCE = "r57-foreign-isolation"
DISCOVERY = "disc_9fdfbd1e91e54ca6b16dab6afd605bcc"
PLUGIN = "r57-foreign-asset"


def main():
    asset = {"code": PLUGIN, "name": PLUGIN, "version": "1.0.0", "capabilities": []}
    sha = digest(asset)
    sql(f"""
      begin;
      insert into skill.plugin_source(tenant_id,code,name,source_type,location,created_by)
         values('{TENANT}','{SOURCE}','R57 foreign synthetic row','DIRECTORY','r57-foreign','r57-isolated')
         on conflict do nothing;
      insert into skill.plugin(tenant_id,code,name,source_id,created_by)
         select tenant_id,'{PLUGIN}','{PLUGIN}',id,'r57-isolated' from skill.plugin_source
          where tenant_id='{TENANT}' and code='{SOURCE}' on conflict do nothing;
      insert into skill.plugin_version(tenant_id,plugin_id,source_id,version,manifest,manifest_digest,capabilities)
         select tenant_id,id,source_id,'1.0.0',{jsonb(asset)},'{sha}','[]'::jsonb
          from skill.plugin where tenant_id='{TENANT}' and code='{PLUGIN}' on conflict do nothing;
      insert into skill.plugin_discovery(discovery_id,tenant_id,source_id,batch_no,status,started_at,finished_at,changes)
         select '{DISCOVERY}',tenant_id,id,1,'SUCCEEDED',now(),now(),'{{"added":[],"changed":[],"removed":[]}}'::jsonb
          from skill.plugin_source where tenant_id='{TENANT}' and code='{SOURCE}' on conflict do nothing;
      commit;
    """)
    source, version = map(int, sql(f"""
      select p.source_id,v.id from skill.plugin p join skill.plugin_version v on v.plugin_id=p.id
        where p.tenant_id='{TENANT}' and p.code='{PLUGIN}' and v.version='1.0.0';
    """).split("|"))
    check = Acceptance("r57-precheck-flow")
    def isolation():
        catalog = check.request("demo-list", "GET", "/admin/plugins?source=" + str(source))["data"]
        assert catalog == [], catalog
        for label, path in (
             ("foreign-discovery", "/admin/plugin-sources/{}/discoveries/{}".format(source, DISCOVERY)),
             ("foreign-grants", "/admin/plugins/{}/grants".format(version))):
            check.request(label, "GET", path, expected=(404,))
        return {"foreignTenant": TENANT, "source": source, "version": version, "receipt": DISCOVERY}
    check.result("PLG-05 foreign fixture rejected", isolation)
    write(ROOT / "tenant-isolation.json", {"checks": check.results, "gateway": check.requests})
    print(json.dumps(check.results, ensure_ascii=False))
    return all(result["state"] == "PASS" for result in check.results.values())


if __name__ == "__main__":
    raise SystemExit(not main())

