"""Run one signed FLOW test delivery on lite/SQLite and full/PostgreSQL."""

import argparse
import base64
from collections import Counter
from datetime import datetime, timedelta, timezone
import hashlib
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
import os
from pathlib import Path
import secrets
import shutil
import socket
import subprocess
import threading
import time
from urllib.error import HTTPError, URLError
from urllib.parse import parse_qs, urlsplit
from urllib.request import ProxyHandler, Request, build_opener


def read_json(path):
    return json.loads(path.read_text(encoding="utf-8"))


def sha256(data):
    return hashlib.sha256(data).hexdigest()


class FlowFixture:
    def __init__(self):
        self.lock = threading.Lock()
        self.barrier = threading.Barrier(2, timeout=5)
        self.probes = 0
        self.calls = []
        self.errors = []

    def record(self, call):
        with self.lock:
            self.calls.append(call)

    def snapshot(self):
        with self.lock:
            assert not self.errors, self.errors
            return self.calls[:]

    def start(self):
        fixture = self

        class Endpoint(BaseHTTPRequestHandler):
            def log_message(self, *_):
                pass

            def reply(self, status, value):
                data = json.dumps(value).encode()
                self.send_response(status)
                self.send_header("Content-Type", "application/json")
                self.send_header("Content-Length", str(len(data)))
                self.end_headers()
                self.wfile.write(data)

            def dispatch(self, work):
                try:
                    self.reply(200, work())
                except (AssertionError, KeyError, ValueError, threading.BrokenBarrierError):
                    with fixture.lock:
                        fixture.errors.append((self.command, urlsplit(self.path).path))
                    self.reply(409, {"code": "UNEXPECTED_FIXTURE_REQUEST"})

            def do_GET(self):
                def lookup():
                    entry = urlsplit(self.path)
                    assert entry.path == "/lookup"
                    phase, = parse_qs(entry.query)["phase"]
                    fixture.record("tool:" + phase)
                    if phase in {"left", "right"}:
                        fixture.barrier.wait()
                    return {"value": {"left": 3, "right": 5, "agent": 8}[phase]}
                self.dispatch(lookup)

            def do_POST(self):
                def complete():
                    assert self.path == "/v1/chat/completions"
                    body = json.loads(self.rfile.read(int(self.headers["Content-Length"])))
                    message = body["messages"][-1]
                    reply = {"role": "assistant", "content": ""}
                    if body.get("tool_choice", {}).get("function", {}).get("name") == "verify_connection":
                        with fixture.lock:
                            fixture.probes += 1
                        function = {"name": "verify_connection", "arguments": '{"ok":true}'}
                    elif message["role"] == "tool":
                        assert json.loads(message["content"])["value"] == 8
                        fixture.record("model:child-answer")
                        reply["content"] = "bounded child used local value 8"
                        return {"choices": [{"message": reply, "finish_reason": "stop"}]}
                    else:
                        assert message["role"] == "user" and json.loads(message["content"]) == {"message": "frozen child"}
                        assert [item["function"]["name"] for item in body["tools"]] == ["flow-probe"]
                        fixture.record("model:child-request")
                        function = {"name": "flow-probe", "arguments": '{"phase":"agent"}'}
                    reply["tool_calls"] = [{"id": "fixture-call", "type": "function", "function": function}]
                    return {"choices": [{"message": reply, "finish_reason": "tool_calls"}]}
                self.dispatch(complete)

        server = ThreadingHTTPServer(("127.0.0.1", 0), Endpoint)
        threading.Thread(target=server.serve_forever, daemon=True).start()
        return server


class Runtime:
    def __init__(self, jar, bundle, folder, profile, pg_port, database, endpoint):
        self.receipt = read_json(bundle / "fixture-receipt.json")
        self.root = folder
        self.root.mkdir()
        self.profile = profile
        self.jar = jar
        self.bundle = bundle
        self.owner = "local-flow-runner"
        self.host_key = secrets.token_hex(32)
        self.env = dict(os.environ, A3_FLOW_HOST_KEY=self.host_key)
        self.client = build_opener(ProxyHandler({}))
        with socket.socket() as listener:
            listener.bind(("127.0.0.1", 0))
            self.port = listener.getsockname()[1]
        self.config = folder / "runtime.yaml"
        settings = {
            "tenant": "local-flow-test", "profile": profile, "runtimeRoot": "state",
            "trust": {"rootPublicKey": "root.pub", "stateDir": "trust"},
            "access": {"sharedKeyRef": "env:A3_FLOW_HOST_KEY", "port": self.port},
            "tools": {"flow-probe": {"origin": endpoint}},
        }
        if profile == "full":
            settings["postgres"] = {"host": "127.0.0.1", "port": pg_port, "database": database,
                                    "user": "full_flow", "secretRef": "env:A3_FLOW_PG_PASSWORD",
                                    "sslMode": "disable"}
        self.config.write_text(json.dumps(settings), encoding="utf-8")
        shutil.copyfile(bundle / "root.pub", folder / "root.pub")
        self.model = folder / "model.json"
        self.model.write_text(json.dumps({"defaultConnectionId": "fixture", "connections": [{
            "id": "fixture", "displayName": "M2 FLOW loopback fixture", "endpoint": endpoint,
            "modelName": "loopback-only", "protocol": "OPENAI_COMPATIBLE", "enabled": True,
            "contextWindow": 8192, "capabilities": ["chat", "tools"]}]}), encoding="utf-8")

    def argv(self, action, *args):
        base = ["java", "-jar", str(self.jar)]
        if self.profile == "full" and action != "trust-update":
            base += ["full"]
        return base + [action, "--config", str(self.config), *map(str, args)]

    def cli(self, action, *args, rejection=None):
        outcome = subprocess.run(self.argv(action, *args), env=self.env, capture_output=True,
                                 text=True, timeout=35)
        if rejection:
            assert outcome.returncode == 1, (action, outcome.stdout, outcome.stderr)
            suffix = json.loads(outcome.stderr.splitlines()[-1])
            assert suffix["code"] == rejection, suffix
            return suffix["code"]
        assert outcome.returncode == 0, (action, outcome.stderr)
        return json.loads(outcome.stdout)

    def delivery(self):
        return ("--bundle", self.bundle / "bundle.tar.zst", "--release-id", self.receipt["releaseId"],
                "--archive-sha256", self.receipt["archiveSha256"])

    def trust(self):
        accepted = self.cli("trust-update", "--trust-list", self.bundle / "release-trust.json",
                            "--trust-signature", self.bundle / "release-trust.sig")
        assert accepted["trustVersion"] == self.receipt["trustVersion"]

    def prepare(self):
        self.trust()
        command = "install" if self.profile == "lite" else "prepare"
        reply = self.cli(command, *self.delivery())
        assert reply["status"] == ("ACTIVE" if self.profile == "lite" else "PREPARED")
        installation = reply["installation"] if self.profile == "lite" else reply["candidate"]
        for field in ("releaseId", "contentDigest", "archiveSha256", "trustVersion"):
            assert installation[field] == self.receipt[field], (field, installation)
        assert installation["profile"] == self.profile
        if self.profile == "full":
            checked = self.cli("check", *self.delivery())
            assert checked["status"] == "VERIFIED" and checked["candidate"] == installation
        return installation

    def request(self, path, data=None, request_id=None, user=None, status=200, cursor=None):
        user = user or self.owner
        headers = {"X-Agent-Access-Key": self.host_key, "X-User-Key": user, "Content-Type": "application/json"}
        if request_id:
            grant = {"releaseId": self.receipt["releaseId"], "userKey": user, "requestId": request_id, "path": path,
                     "expiresAt": (datetime.now(timezone.utc) + timedelta(minutes=3)).isoformat(),
                     "tools": ["flow-probe"]}
            headers["X-Agent-Tool-Grants"] = base64.urlsafe_b64encode(json.dumps(grant).encode()).decode().rstrip("=")
        if cursor is not None:
            headers["Last-Event-ID"] = str(cursor)
        req = Request(f"http://127.0.0.1:{self.port}" + path, None if data is None
                      else json.dumps(data).encode(), headers=headers)
        try:
            reply = self.client.open(req, timeout=7)
        except HTTPError as error:
            reply = error
        if cursor is not None:
            return reply
        with reply:
            assert reply.status == status, (path, reply.status, reply.read())
            if "attachment;" in (reply.headers.get("Content-Disposition") or ""):
                return reply.read(), reply.headers["ETag"]
            body = json.load(reply)
            return body["data"] if status == 200 else body["code"]

    def wait_for(self, path, state):
        for _ in range(150):
            view = self.request(path)
            if view["status"] == state:
                return
            assert view["status"] not in {"FAILED", "SUCCEEDED"}, (path, state, view)
            time.sleep(0.1)
        raise AssertionError((path, state, "did not settle"))

    def check_sse(self, path, events):
        previous = next(event["seq"] for event in events if event["type"] == "PLAN_VALIDATED")
        frames = []
        with self.request(path + "/events/stream", cursor=previous) as reply:
            assert reply.status == 200 and reply.headers["Content-Type"].startswith("text/event-stream")
            pending = {}
            while not frames or frames[-1]["type"] != "TASK_FINISHED":
                raw = reply.readline()
                assert raw, "SSE ended before the terminal event"
                line = raw.decode().strip()
                if not line and pending:
                    frames.append(pending)
                    pending = {}
                elif line.startswith("id: "):
                    pending["seq"] = int(line[4:])
                elif line.startswith("event: "):
                    pending["type"] = line[7:]
                elif line.startswith("data: "):
                    pending["data"] = json.loads(line[6:])
        expected = [{"seq": event["seq"], "type": event["type"], "data": event["data"]}
                    for event in events if previous < event["seq"]]
        assert frames == expected, (frames, expected)
        return len(frames)


def normalize(result):
    # Timestamps belong to each isolated run. Retrieval content, role and source sequence must still match.
    return dict(result, localMemory=[{name: item[name] for name in ("seq", "role", "text")}
                                     for item in result["localMemory"]])


def compare_flow(runtime, fixture, score):
    before = len(fixture.snapshot())
    identifier = "chosen-child" if score == 7 else "chosen-fallback"
    accepted = runtime.request("/v1/apps/flow-fixture/tasks", {
        "mode": "AGENT", "requestId": identifier, "goal": "Test graph",
        "inputs": {"score": score, "question": "frozen child"}}, request_id=identifier)
    run = "/v1/runs/" + accepted["runId"]
    task = "/v1/tasks/" + accepted["taskId"]
    runtime.wait_for(run, "PLAN_READY")
    preview = runtime.request(run + "/plan")
    assert preview["state"] == "PENDING" and preview["proposal"]["flow"]
    runtime.request(run + "/plan", user="outside-owner", status=404)
    wrong = runtime.request(run + "/plan/confirm", {"planDigest": "sha256:" + "0" * 64, "approve": True},
                            request_id=identifier, status=409)
    assert wrong == "PLAN_DIGEST_MISMATCH"
    assert fixture.snapshot()[before:] == []
    assert not any(event["type"].startswith(("tool/", "flow/"))
                   for event in runtime.request(task + "/events")["events"])
    approved = runtime.request(run + "/plan/confirm", {"planDigest": preview["planDigest"], "approve": True},
                               request_id=identifier)
    assert approved["state"] == "APPROVED"
    runtime.wait_for(run, "SUCCEEDED")
    assert runtime.request(task)["state"] == "SUCCEEDED"
    task_result = runtime.request(task + "/result")
    result = task_result["result"]
    assert result["left"] == 3 and result["right"] == 5
    assert len(result["localMemory"]) == 1 and "frozen child" in result["localMemory"][0]["text"]
    branch = ("bounded child used local value 8", None) if score == 7 else (None, "skip local child")
    assert (result["answer"], result["fallback"]) == branch
    artifact, = task_result["artifacts"]
    data, tag = runtime.request(artifact["downloadPath"])
    assert (sha256(data), tag) == (artifact["digest"], '"' + artifact["digest"] + '"')
    assert json.loads(json.loads(data)["text"]) == result
    runtime.request(artifact["downloadPath"], user="outside-owner", status=404)
    calls = fixture.snapshot()[before:]
    assert sorted(calls[:2]) == ["tool:left", "tool:right"]
    followup = ["model:child-request", "tool:agent", "model:child-answer"] if score == 7 else []
    assert calls[2:] == followup, calls

    events = runtime.request(task + "/events")["events"]
    types = [entry["type"] for entry in events]
    event_nodes = [(entry["type"], entry["data"]) for entry in events if entry["type"].startswith("flow/node-")]
    started = [data["nodeId"] for kind, data in event_nodes if kind == "flow/node-start"]
    assert {"start", "left", "right", "memory", "select", "end"}.issubset(started)
    assert ("child" in started, "empty" in started) == (score == 7, score != 7)
    node_seq = {(event["type"], event["data"]["nodeId"]): event["seq"] for event in events
                if event["type"].startswith("flow/node-")}
    chosen_node = "child" if score == 7 else "empty"
    for parent, child in (("start", "left"), ("start", "right"), ("start", "memory"),
                          ("left", "select"), ("right", "select"), ("select", chosen_node),
                          ("memory", "end"), (chosen_node, "end")):
        assert node_seq["flow/node-end", parent] < node_seq["flow/node-start", child], (parent, child)
    assert types.index("PLAN_VALIDATED") < types.index("plan/approved") < types.index("flow/node-start")
    assert types[-1] == "TASK_FINISHED" and events[-1]["data"]["state"] == "SUCCEEDED"
    assert types.count("tool/start") == types.count("tool/end") == sum(call.startswith("tool:") for call in calls)
    # Parallel siblings can interleave. Compare node outcome and event multiplicity along with causal wire order.
    node_states = sorted((data["nodeId"], data["nodeType"], data["state"])
                         for kind, data in event_nodes if kind == "flow/node-end")
    resumed = runtime.check_sse(task, events)
    counts = Counter(types)
    routed_model_events = counts.pop("model/connection", 0)
    assert routed_model_events == (2 if runtime.profile == "full" and score == 7 else 0)
    return {"result": normalize(result), "state": task_result["state"], "plan": preview["proposal"],
            "planDigest": preview["planDigest"], "wire": sorted(calls[:2]) + calls[2:],
            "nodeStates": node_states, "commonEvents": dict(counts), "sseReplayFrames": resumed,
            "fullModelObservations": routed_model_events}


def verify_profile(runtime, fixture):
    installed = runtime.prepare()
    delivery = runtime.delivery() if runtime.profile == "full" else ()
    runtime.cli("model-apply", *delivery, "--settings", runtime.model)
    with (runtime.root / "runtime.log").open("w", encoding="utf-8") as log:
        process = subprocess.Popen(runtime.argv("start", *delivery), env=runtime.env,
                                   stdout=log, stderr=subprocess.STDOUT)
        try:
            for _ in range(100):
                if process.poll() is not None:
                    raise AssertionError((runtime.profile, (runtime.root / "runtime.log").read_text(encoding="utf-8")))
                try:
                    runtime.request("/v1/tasks")
                    break
                except URLError:
                    time.sleep(0.1)
            else:
                raise AssertionError("Local runtime did not become ready")
            return installed, {str(score): compare_flow(runtime, fixture, score) for score in (7, 1)}
        finally:
            process.terminate()
            try:
                process.wait(timeout=12)
            except subprocess.TimeoutExpired:
                process.kill()
                process.wait(timeout=4)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--fixture", type=Path, required=True)
    parser.add_argument("--full-only", type=Path, required=True)
    parser.add_argument("--jar", type=Path, required=True)
    parser.add_argument("--work", type=Path, required=True)
    parser.add_argument("--pg-port", type=int, required=True)
    args = parser.parse_args()
    for address_family in ("-4", "-6"):
        assert not subprocess.check_output(["ip", address_family, "route", "show"]).strip()
    assert os.environ.get("A3_FLOW_PG_PASSWORD")
    fixture = FlowFixture()
    server = fixture.start()
    endpoint = f"http://127.0.0.1:{server.server_address[1]}"
    try:
        results = {}
        for profile in ("lite", "full"):
            runtime = Runtime(args.jar, args.fixture, args.work / profile, profile, args.pg_port, "full_flow", endpoint)
            results[profile] = verify_profile(runtime, fixture)
            (args.work / (profile + ".json")).write_text(json.dumps(results[profile], indent=2), encoding="utf-8")
        for score in ("7", "1"):
            lite = results["lite"][1][score]
            full = results["full"][1][score]
            assert lite["sseReplayFrames"] == full["sseReplayFrames"] - full["fullModelObservations"]
            for criterion in ("result", "state", "plan", "planDigest", "wire", "nodeStates", "commonEvents"):
                assert lite[criterion] == full[criterion], (score, criterion, lite[criterion], full[criterion])

        lite = Runtime(args.jar, args.full_only, args.work / "full-only-lite", "lite", args.pg_port, "full_only", endpoint)
        lite.trust()
        rejection = lite.cli("install", *lite.delivery(), rejection="BUNDLE_CAPABILITY_UNSUPPORTED")
        assert not (lite.root / "state/active.json").exists()
        full = Runtime(args.jar, args.full_only, args.work / "full-only-full", "full", args.pg_port, "full_only", endpoint)
        prepared = full.prepare()
        outcome = {"jarSha256": "sha256:" + sha256(args.jar.read_bytes()), "profiles": results,
                   "connectionProbes": fixture.probes, "fullOnly": {"lite": rejection, "full": prepared}}
        print(json.dumps(outcome, ensure_ascii=False))
    finally:
        server.shutdown()
        server.server_close()


if __name__ == "__main__":
    main()
