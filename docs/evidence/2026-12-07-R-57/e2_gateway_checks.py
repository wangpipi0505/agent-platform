"""Run R57 checks against the private E2 gateway. Store only sanitized business evidence."""
import argparse
from concurrent.futures import ThreadPoolExecutor
import hashlib
import json
from pathlib import Path
import subprocess
import time
from urllib.parse import urlencode
import uuid

from e2_fixture import DIRECTORY, REGISTRY, ROOT, write

COMPOSE = ["docker", "compose", "-p", "1109-r57-r60-20261207",
           "-f", "/home/agent-platform/r57-r60-acceptance-20261207/compose.json"]
GATEWAY = "http://127.0.0.1:18090"
ISSUER = "http://127.0.0.1:18086/test/tickets"
PACKAGE_ID = "r57-package"
PACKAGE_VERSION = "2.3.4"
TENANT = "demo"
RUN = uuid.uuid4().hex[:10]


def canonical(value):
    return json.dumps(value, ensure_ascii=False, sort_keys=True, separators=(",", ":"))


def digest(value):
    return hashlib.sha256(canonical(value).encode()).hexdigest()


def rid(suffix):
    return "r57-" + RUN + "-" + suffix


def command(options, data=None):
    proc = subprocess.run(COMPOSE + options, input=data.encode() if data is not None else None,
                          stdout=subprocess.PIPE, stderr=subprocess.PIPE)
    if proc.returncode:
        raise RuntimeError("isolated Docker command exit {} ({})".format(proc.returncode, options[3:5]))
    return proc.stdout.decode("utf-8").strip()


def sql(statement):
    return command(["exec", "-T", "pg", "psql", "-p", "15432", "-U", "r60", "-d", "r60",
                    "-XAtq", "-v", "ON_ERROR_STOP=1"], statement)


def raw_request(method, url, bearer=None, data=None):
    options = ["exec", "-T", "runtime-edge", "curl", "-sS", "--max-time", "15",
               "-X", method, "-w", "\n%{http_code}"]
    if bearer:
        options += ["-H", "Authorization: Bearer " + bearer]
    if data is not None:
        options += ["-H", "Content-Type: application/json", "--data-binary", canonical(data)]
    raw = command(options + [url])
    body, status = raw.rsplit("\n", 1)
    return int(status), json.loads(body) if body else {}


class Acceptance:
    def __init__(self, workspace):
        self.workspace = workspace
        self.facts = json.loads((ROOT / "facts.json").read_text(encoding="utf-8"))
        self.tokens = {}
        self.requests = {}
        self.results = {}
        self.sources = {}
        self.versions = {}
        self.grant_id = None

    def token(self, role, tenant):
        if (role, tenant) not in self.tokens:
            who = "r60-scoped-builder" if role == "BUILDER" else "r60-" + role.split("_")[0].lower()
            status, body = raw_request("POST", ISSUER, data={
                "tenantId": tenant, "subject": who, "roles": [role.split("_")[0]], "ttlSeconds": 900,
                "attributes": {"region": ["local"], "dataLabels": ["test"],
                               "bizSystemCode": ["agent-platform"], "userId": [who]},
            })
            if status != 200:
                raise RuntimeError("isolated issuer rejected {} for {} ({})".format(role, tenant, status))
            self.tokens[role, tenant] = body["accessToken"]
        return self.tokens[role, tenant]

    def request(self, label, method, path, *, role="ADMIN", tenant=TENANT, data=None, expected=(200,), record=True):
        status, body = raw_request(method, GATEWAY + path, self.token(role, tenant), data)
        if record:
            self.requests[label] = {"method": method, "path": path, "role": role, "tenant": tenant,
                                    "status": status, "body": body}
        if status not in expected:
            raise AssertionError("{} expected {}, got {} {} ({})".format(
                label, expected, status, body.get("code"), body.get("message")))
        return body

    def result(self, name, check):
        try:
            self.results[name] = {"state": "PASS", "details": check()}
        except (AssertionError, RuntimeError, TypeError, KeyError, ValueError, StopIteration, OSError) as error:
            self.results[name] = {"state": "FAIL", "reason": str(error)}

    def source(self, typ, location):
        data = {"requestId": rid("create-" + typ), "code": rid(typ), "name": rid(typ),
                "sourceType": typ, "location": location}
        response = self.request("create-" + typ, "POST", "/admin/plugin-sources", data=data)["data"]
        assert response["sourceType"] == typ and response["location"] == location, response
        self.sources[typ] = response["id"]
        return response["id"]

    def trigger(self, source, tag, data=None):
        data = {"requestId": rid(tag), "reason": "isolated acceptance"} if data is None else data
        response = self.request(tag, "POST", "/admin/plugin-sources/{}/discover".format(source),
                                data=data, expected=(202,))["data"]
        assert response["status"] == "QUEUED", response
        return response

    def discovery(self, source, receipt, terminal=("FAILED", "SUCCEEDED"), seconds=35):
        states = []
        path = "/admin/plugin-sources/{}/discoveries/{}".format(source, receipt["discoveryId"])
        started = time.monotonic()
        while time.monotonic() - started < seconds:
            label = "{}-status-{}".format(receipt["discoveryId"], len(states))
            response = self.request(label, "GET", path, record=False)["data"]
            if not states or response["status"] != states[-1]:
                self.requests[label] = {"method": "GET", "path": path, "role": "ADMIN",
                                        "tenant": TENANT, "status": 200, "body": response}
                states.append(response["status"])
            if response["status"] in terminal:
                assert response["batchNo"] == receipt["batchNo"], response
                return response, states
            time.sleep(0.35)
        raise AssertionError("{} timed out after {}".format(receipt["discoveryId"], states))

    def listing(self, label, source=None, *, role="ADMIN", app=None):
        data = {}
        if source is not None:
            data["source"] = source
        if app:
            data["appCode"] = app
        return self.request(label, "GET", "/admin/plugins" + ("?" + urlencode(data) if data else ""),
                            role=role)["data"]

    def exact_initial(self, typ, source, code, version, entry):
        done, states = self.discovery(source, self.trigger(source, "scan-" + typ))
        assert done["status"] == "SUCCEEDED", done
        change = next((item for item in done["changes"]["added"] if item["plugin"] == code), None)
        assert change and change["version"] == version and change["capabilities"] == entry["capabilities"], done
        rows = self.listing("list-" + typ, source)
        row = next(item for item in rows if item["versionId"] == change["versionId"])
        assert row["status"] == "DISCOVERED" and row["manifestDigest"] == digest(entry), row
        if typ == "GIT":
            assert all(item["pluginCode"] != "r57-git-working-tree" for item in rows), rows
        self.versions[typ] = row["versionId"], done["discoveryId"], row["manifestDigest"]
        return {"sourceId": source, "discoveryId": done["discoveryId"], "versionId": row["versionId"],
                "batch": done["batchNo"], "states": states, "sha256": row["manifestDigest"]}

    def verify_sources(self):
        installed = {
            "DIRECTORY": ("catalog", "r57-directory", "1.0.0", DIRECTORY / "plugins.json"),
            "GIT": ("catalog#" + self.facts["commit"], "r57-git", "4.2.0", None),
            "REGISTRY": ("https://localhost:18457/plugins.json", "r57-registry", "3.1.0", REGISTRY / "plugins.json"),
            "CAPABILITY_PACKAGE": (PACKAGE_ID + "@" + PACKAGE_VERSION, PACKAGE_ID, PACKAGE_VERSION, None),
        }
        for typ, (location, code, version, sample) in installed.items():
            entry = {"code": code, "version": version, "name": code, "capabilities": [self.facts["skill"]]}
            def submit(typ=typ, location=location, code=code, version=version, entry=entry, sample=sample):
                if typ == "CAPABILITY_PACKAGE":
                    package = json.loads((ROOT / "package-facts.json").read_text(encoding="utf-8"))
                    entry["packageDigest"] = package["digest"]
                elif sample:
                    entry = json.loads(sample.read_text(encoding="utf-8"))["plugins"][0]
                return self.exact_initial(typ, self.source(typ, location), code, version, entry)
            self.result("PLG-01 " + typ, submit)

    def switch_directory(self, label):
        write(DIRECTORY / "plugins.json", (DIRECTORY / (label + ".sample")).read_text(encoding="utf-8"))

    def scan(self, typ, label, want="SUCCEEDED"):
        source = self.sources[typ]
        terminal, states = self.discovery(source, self.trigger(source, label))
        assert terminal["status"] == want, terminal
        return terminal, states

    def rescan(self):
        source = self.sources["DIRECTORY"]
        repeated, _ = self.scan("DIRECTORY", "same")
        assert repeated["changes"] == {"added": [], "changed": [], "removed": []}, repeated
        self.switch_directory("replacement")
        updated, _ = self.scan("DIRECTORY", "replacement")
        diff = {name: [value["plugin"] for value in updated["changes"][name]] for name in ("added", "changed", "removed")}
        assert diff == {"added": ["r57-added"], "changed": ["r57-directory"], "removed": ["r57-removed"]}, updated
        old = self.listing("before-conflict", source)
        self.switch_directory("conflict")
        failed, _ = self.scan("DIRECTORY", "conflict", "FAILED")
        assert failed["error"]["code"] == "PLUGIN_VERSION_CONFLICT", failed
        later = self.listing("after-conflict", source)
        assert old == later and all(row["pluginCode"] != "r57-conflict-atomic" for row in later), later
        return {"unchanged": repeated["discoveryId"], "replacement": updated["discoveryId"],
                "conflict": failed["discoveryId"], "changes": diff}

    def invalid_sources(self):
        source = self.sources["DIRECTORY"]
        previous = self.listing("before-malformed", source)
        self.switch_directory("invalid")
        try:
            invalid, _ = self.scan("DIRECTORY", "invalid", "FAILED")
            assert invalid["error"]["code"] == "PLUGIN_SOURCE_READ_FAILED", invalid
            assert self.listing("after-malformed", source) == previous
        finally:
            self.switch_directory("replacement")
        source = self.sources["REGISTRY"]
        previous = self.listing("before-unreachable", source)
        write(REGISTRY / "control.json", {"delay": 0, "status": 503})
        try:
            unreachable, _ = self.scan("REGISTRY", "unreachable", "FAILED")
            assert unreachable["error"]["code"] == "PLUGIN_SOURCE_READ_FAILED", unreachable
            assert self.listing("after-unreachable", source) == previous
        finally:
            write(REGISTRY / "control.json", {"delay": 0, "status": 200})
        return {"invalid": invalid["discoveryId"], "http503": unreachable["discoveryId"]}

    def concurrency(self):
        source = self.sources["DIRECTORY"]
        with ThreadPoolExecutor(max_workers=2) as pool:
            futures = [pool.submit(self.trigger, source, label) for label in ("parallel-one", "parallel-two")]
            first, second = [item.result() for item in futures]
        assert first["batchNo"] != second["batchNo"] and first["discoveryId"] != second["discoveryId"]
        same = self.trigger(source, "parallel-one")
        assert first == same, (first, same)
        conflict = self.request("parallel-one-altered", "POST", "/admin/plugin-sources/{}/discover".format(source),
                                data={"requestId": rid("parallel-one"), "reason": "changed"}, expected=(409,))
        assert conflict["code"] == "REQUEST_REPLAY", conflict
        result = [self.discovery(source, entry)[0] for entry in (first, second)]
        return {"receipts": [first, second], "terminal": result}

    def wire_requests(self):
        raw = subprocess.check_output(["docker", "logs", "1109-r57-fixture-20261207"],
                                      stderr=subprocess.STDOUT).decode("utf-8")
        return [json.loads(line) for line in raw.splitlines() if line.startswith('{"kind":')]

    def await_registry_wire(self, before):
        deadline = time.monotonic() + 6
        while time.monotonic() < deadline:
            current = [entry for entry in self.wire_requests() if entry["kind"] == "registry"]
            if len(current) > before:
                return current[before]
            time.sleep(0.15)
        raise AssertionError("controlled registry did not receive the pending HTTPS scan")

    def late_batch(self):
        source = self.sources["REGISTRY"]
        before = len([entry for entry in self.wire_requests() if entry["kind"] == "registry"])
        write(REGISTRY / "control.json", {"delay": 8, "status": 200})
        try:
            slow = self.trigger(source, "late-first")
            wire = self.await_registry_wire(before)
            write(REGISTRY / "control.json", {"delay": 0, "status": 200})
            newer = self.trigger(source, "late-second")
            newest, _ = self.discovery(source, newer)
            stale, _ = self.discovery(source, slow)
            assert newest["status"] == "SUCCEEDED" and stale["status"] == "FAILED", (stale, newest)
            assert stale["error"]["code"] == "DISCOVERY_BATCH_STALE", stale
            return {"firstWireReceipt": wire, "older": stale, "newer": newest}
        finally:
            write(REGISTRY / "control.json", {"delay": 0, "status": 200})

    def takeover(self):
        source = self.sources["REGISTRY"]
        before = len([entry for entry in self.wire_requests() if entry["kind"] == "registry"])
        write(REGISTRY / "control.json", {"delay": 8, "status": 200})
        try:
            receipt = self.trigger(source, "lease-takeover")
            wire = self.await_registry_wire(before)
            running, _ = self.discovery(source, receipt, terminal=("RUNNING",), seconds=5)
            disc = str(running["discoveryId"])
            assert disc.startswith("disc_") and len(disc) == 37 and disc[5:].isalnum(), disc
            generation = int(sql(f"select claim_generation from skill.plugin_discovery where tenant_id='demo' and source_id={int(source)} and discovery_id='{disc}';"))
            write(REGISTRY / "control.json", {"delay": 0, "status": 200})
            transferred = sql(f"""
                update skill.plugin_discovery set claim_owner='r57-lost-lease-fixture',
                    lease_until=clock_timestamp()-interval '1 second'
                where tenant_id='demo' and source_id={int(source)} and discovery_id='{disc}'
                    and status='RUNNING' and claim_generation={generation} returning discovery_id;
                """)
            assert transferred == disc, transferred
            final, _ = self.discovery(source, receipt)
            assert final["status"] == "SUCCEEDED" and int(sql(f"select claim_generation from skill.plugin_discovery where tenant_id='demo' and source_id={int(source)} and discovery_id='{disc}';")) == generation + 1, final
            time.sleep(max(0, wire["ts"] + 8.5 - time.time()))
            reproduced, _ = self.discovery(source, receipt)
            assert final == reproduced, (final, reproduced)
            log = command(["logs", "--no-color", "--tail", "120", "skill-registry"])
            denial = [line for line in log.splitlines() if disc in line and
                      ("DISCOVERY_CLAIM_STALE" in line or "DISCOVERY_STATE" in line)]
            assert denial, "old claimant did not show a denied terminal write in the fixture log"
            return {"firstWireReceipt": wire, "before": running, "after": final, "claimGenerations": [generation, generation + 1], "oldClaimAudit": denial}
        finally:
            write(REGISTRY / "control.json", {"delay": 0, "status": 200})

    def disable_in_flight(self):
        source = self.sources["REGISTRY"]
        path = "/admin/plugin-sources/{}".format(source)
        present = self.listing("before-in-flight", source)
        write(REGISTRY / "control.json", {"delay": 7, "status": 200})
        try:
            receipt = self.trigger(source, "in-flight")
            running, _ = self.discovery(source, receipt, terminal=("RUNNING",), seconds=10)
            self.request("disable-in-flight", "POST", path + "/disable",
                         data={"requestId": rid("disable-in-flight"), "reason": "contained acceptance"})
            wait = self.request("discover-disabled", "POST", path + "/discover",
                                data={"requestId": rid("discover-disabled"), "reason": "expected denial"}, expected=(409,))
            assert wait["code"] == "PLUGIN_SOURCE_DISABLED", wait
            self.request("reenable-race", "POST", path + "/enable", data={"requestId": rid("reenable-race")})
            failed, _ = self.discovery(source, receipt)
            assert failed["status"] == "FAILED" and self.listing("after-in-flight", source) == present, failed
            return {"running": running, "final": failed}
        finally:
            write(REGISTRY / "control.json", {"delay": 0, "status": 200})

    def governance(self):
        version_id, discovery, sha = self.versions["DIRECTORY"]
        path = "/admin/plugins/{}".format(version_id)
        rejected = self.request("unconfirmed", "POST", path + "/enable",
                                data={"requestId": rid("unconfirmed")}, expected=(409,))
        assert rejected["code"] == "PLUGIN_DIFF_NOT_SHOWN", rejected
        enabled = self.request("confirmed", "POST", path + "/enable", data={
            "requestId": rid("confirmed"), "discoveryId": discovery, "manifestDigest": sha})["data"]
        assert enabled["status"] == "ENABLED", enabled
        selected = self.facts["skill"]["type"] + ":" + self.facts["skill"]["ref"]
        grant_body = {"granteeType": "WORKSPACE", "granteeCode": self.workspace, "capabilities": [selected]}
        data = self.request("grant", "POST", path + "/grants",
                            data={**grant_body, "requestId": rid("grant")})["data"]
        self.grant_id = data["grantId"]
        repeated = self.request("duplicate-grant", "POST", path + "/grants",
                                data={**grant_body, "requestId": rid("duplicate")}, expected=(409,))
        assert repeated["code"] == "PLUGIN_GRANT_EXISTS", repeated
        return {"enabled": enabled, "grantId": self.grant_id}

    def roles(self, role):
        version_id = self.versions["DIRECTORY"][0]
        source_id = self.sources["DIRECTORY"]
        self.request(role + "-cannot-sources", "GET", "/admin/plugin-sources", role=role, expected=(403,))
        forbidden = self.request(role + "-no-workspace", "GET", "/admin/plugins", role=role, expected=(403,))
        if role in ("BUILDER", "OPERATOR"):
            granted = self.listing(role + "-authorized-workspace", source_id, role=role, app=self.workspace)
            target = next(item for item in granted if item["versionId"] == version_id)
            assert target["capabilities"] == [self.facts["skill"]], granted
            verified = self.request(role + "-grant-list", "GET",
                                    "/admin/plugins/{}/grants?{}".format(version_id, urlencode({"appCode": self.workspace})),
                                    role=role)["data"]
            assert [grant["grantId"] for grant in verified["items"]] == [self.grant_id], verified
            self.request(role + "-other-workspace", "GET",
                         "/admin/plugins?" + urlencode({"appCode": "r57-outside-role-scope"}), role=role, expected=(403,))
        return {"role": role, "explicitScopeRequired": forbidden.get("code")}

    def precheck(self, authorization):
        taken = self.request("precheck-" + authorization, "POST",
                             "/admin/apps/{}/publish/precheck".format(self.workspace),
                             expected=(200, 409))
        report = taken["data"]
        plugin = next((entry for entry in report["checks"] if entry.get("group") == "manifest 插件引用"), None)
        assert plugin is not None, report
        if authorization == "granted":
            assert plugin["result"] == "PASS", plugin
        else:
            assert taken["code"] in ("MANIFEST_REF_BLOCKED", "EVALUATION_ENVIRONMENT_BLOCKED") and plugin["result"] == "BLOCKED", taken
            assert "NO_AUTH" in plugin["detail"] and "r57-directory@1.0.0" in plugin["detail"], plugin
        return {"overall": taken["code"], "plugin": plugin}

    def skill_catalog(self, kind, ref):
        base = "/admin/skills"
        code = ref.split("@")[0]
        rows = self.request("catalog-" + kind, "GET", base + "?kind=" + kind)["data"]
        assert rows and all(row.get("kind") == kind for row in rows), rows
        exact = next(row for row in rows if row["code"] == code)
        assert exact["status"] == "PUBLISHED", exact
        self.result("PLG-05 " + kind + " referenced-by", lambda: self.request("skill-ref-" + kind, "GET", base + "/" + code + "/referenced-by"))
        self.result("PLG-05 " + kind + " stats", lambda: self.request("skill-stats-" + kind, "GET", base + "/" + code + "/stats?version=1"))
        return {"code": exact["code"], "kind": exact["kind"], "status": exact["status"]}

    def revoke(self):
        revoked = self.request("revoke", "DELETE", "/admin/plugins/grants/" + str(self.grant_id),
                               data={"requestId": rid("revoke"), "reason": "isolated acceptance"})["data"]
        assert revoked["status"] == "REVOKED", revoked
        return revoked

    def run(self):
        self.verify_sources()
        self.result("PLG-02 identical/difference/atomic conflict", self.rescan)
        self.result("PLG-03 malformed/HTTP failure", self.invalid_sources)
        self.result("PLG-03 parallel/replayed request", self.concurrency)
        self.result("PLG-03 late batch", self.late_batch)
        self.result("PLG-03 old claimant after takeover", self.takeover)
        self.result("PLG-03 disable while running/re-enable", self.disable_in_flight)
        self.result("PLG-04 explicit enable/authorized subset", self.governance)
        self.result("PLG-04 precheck with live grant", lambda: self.precheck("granted"))
        for role in ("BUILDER", "OPERATOR", "USER"):
            self.result("PLG-05 " + role, lambda role=role: self.roles(role))
        self.result("PLG-05 TOOL catalog/ref/stats", lambda: self.skill_catalog("TOOL", self.facts["skill"]["ref"]))
        if self.facts["guide"]:
            self.result("PLG-05 GUIDE catalog/ref/stats", lambda: self.skill_catalog("GUIDE", self.facts["guide"][0]["ref"]))
        self.result("PLG-04 revoke readback", self.revoke)
        self.result("PLG-04 precheck after revoke", lambda: self.precheck("revoked"))
        return {"run": RUN, "workspace": self.workspace, "checks": self.results, "gateway": self.requests}


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("workspace")
    parser.add_argument("--output", type=Path, default=ROOT / "result.json")
    args = parser.parse_args()
    evidence = Acceptance(args.workspace).run()
    write(args.output, evidence)
    for name, result in evidence["checks"].items():
        print(result["state"], name, result.get("reason", ""))
    raise SystemExit(any(result["state"] != "PASS" for result in evidence["checks"].values()))

