#!/usr/bin/env python3
"""MCP test peer for loopback in the isolated E2 network namespace."""

import argparse
from collections import deque
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
import queue
from threading import Lock
import time
from urllib.parse import parse_qs, urlsplit
import uuid


PATHS = {"/legacy": "2024-11-05", "/stream": "2025-06-18", "/compat": "2025-03-26"}
INPUT = {"type": "object", "properties": {"value": {"type": "integer"}},
         "required": ["value"], "additionalProperties": False}
OUTPUT = {"type": "object", "properties": {"echo": {"type": "integer"}},
          "required": ["echo"], "additionalProperties": False}
CHANGED_OUTPUT = {**OUTPUT, "properties": {"echo": {"type": "integer", "minimum": 0}}}


class State:
    def __init__(self):
        self.lock = Lock()
        self.events = deque(maxlen=5000)
        self.legacy = {}
        self.stream = {}
        self.config = {path: {} for path in PATHS}

    def method(self, path, request, headers):
        method = request.get("method")
        config = self.config[path]
        fact = {"path": path, "method": method, "versionHeader": headers.get("Mcp-Protocol-Version"),
                "requestId": request.get("id")}
        params = request.get("params") or {}
        if method == "initialize":
            fact["offeredVersion"] = params.get("protocolVersion")
        elif method == "tools/list":
            fact["cursor"] = params.get("cursor")
        elif method == "tools/call":
            fact.update(tool=params.get("name"), arguments=params.get("arguments"))
        with self.lock:
            self.events.append(fact)
            delay = config.pop("delayOnce", 0) if config.get("delayMethod") == method else 0
            options = dict(config)
            if delay:
                fact["heldMs"] = delay
        return delay, options, params


class Handler(BaseHTTPRequestHandler):
    def log_message(self, *_args):
        pass

    def send(self, status, payload=None, *, content_type="application/json", headers=None):
        body = b"" if payload is None else payload if isinstance(payload, bytes) else json.dumps(payload).encode()
        self.send_response(status)
        self.send_header("Content-Type", content_type)
        self.send_header("Content-Length", str(len(body)))
        for key, value in (headers or {}).items():
            self.send_header(key, value)
        self.end_headers()
        if body:
            try:
                self.wfile.write(body)
            except ConnectionError:
                pass

    def event(self, kind, payload):
        self.wfile.write(f"event: {kind}\r\ndata: {payload}\r\n\r\n".encode())
        self.wfile.flush()

    def do_GET(self):
        state = self.server.state
        if self.path == "/facts":
            with state.lock:
                facts = list(state.events)
            self.send(200, facts)
            return
        if self.path != "/legacy":
            self.send(405 if self.path in PATHS else 404)
            return
        sid, events = uuid.uuid4().hex, queue.Queue(maxsize=64)
        with state.lock:
            state.events.append({"path": "/legacy", "method": "GET"})
            if state.config[self.path].get("rejectAuth"):
                self.send(401)
                return
            state.legacy[sid] = events
        self.send_response(200)
        self.send_header("Content-Type", "text/event-stream")
        self.end_headers()
        try:
            self.event("endpoint", "/legacy/rpc?sid=" + sid)
            expires = time.monotonic() + 12
            while time.monotonic() < expires:
                try:
                    self.event("message", json.dumps(events.get(timeout=0.25)))
                except queue.Empty:
                    self.wfile.write(b": keepalive\r\n\r\n")
                    self.wfile.flush()
        except ConnectionError:
            pass
        finally:
            with state.lock:
                state.legacy.pop(sid, None)

    def do_DELETE(self):
        state = self.server.state
        with state.lock:
            record = state.stream.get(self.headers.get("Mcp-Session-Id"))
            valid = record == (self.path, self.headers.get("Mcp-Protocol-Version"))
            if valid:
                del state.stream[self.headers["Mcp-Session-Id"]]
            state.events.append({"path": self.path, "method": "DELETE", "sessionMatched": valid})
        self.send(204 if valid else 404)

    def do_POST(self):
        try:
            size = int(self.headers.get("Content-Length", "0"))
            if size < 2 or size > 65536:
                raise ValueError()
            body = json.loads(self.rfile.read(size))
            if not isinstance(body, dict):
                raise ValueError()
        except (ValueError, TypeError):
            self.send(400)
            return
        state = self.server.state
        if self.path == "/configure":
            path = body.get("path")
            if path not in PATHS or body.keys() - {"path", "directory", "rejectAuth", "badProtocol", "dropCall",
                                                     "failPage", "delayOnce", "delayMethod"}:
                self.send(400)
                return
            with state.lock:
                state.config[path] = {key: value for key, value in body.items() if key != "path"}
            self.send(200, {"configured": path})
            return
        url = urlsplit(self.path)
        legacy = url.path == "/legacy/rpc"
        path = "/legacy" if legacy else url.path
        if path not in PATHS or path == "/legacy" and not legacy:
            self.send(404)
            return
        method = body.get("method")
        delay, options, params = state.method(path, body, self.headers)
        if options.get("rejectAuth"):
            self.send(401)
            return
        protocol = "2099-01-01" if options.get("badProtocol") else PATHS[path]
        sid = self.headers.get("Mcp-Session-Id")
        if legacy:
            with state.lock:
                events = state.legacy.get(parse_qs(url.query).get("sid", [""])[0])
            if events is None:
                self.send(404)
                return
            self.send(202)
        elif method == "initialize":
            if sid or "application/json" not in self.headers.get("Accept", "") or "text/event-stream" not in self.headers.get("Accept", ""):
                self.send(400)
                return
            sid = uuid.uuid4().hex
            with state.lock:
                if len(state.stream) >= 256:
                    state.stream.pop(next(iter(state.stream)))
                state.stream[sid] = (path, protocol)
        else:
            with state.lock:
                record = state.stream.get(sid)
            if record != (path, self.headers.get("Mcp-Protocol-Version")):
                self.send(400)
                return

        if delay:
            time.sleep(delay / 1000)
        if "id" not in body:
            if not legacy:
                self.send(202)
            return
        if method == "initialize":
            result = {"protocolVersion": protocol, "serverInfo": {"name": "r58-e2-peer", "version": "1"},
                      "capabilities": {"tools": {}}}
        elif method == "tools/list":
            cursor = params.get("cursor")
            changed = options.get("directory") == "changed"
            if cursor is None:
                result = {"tools": [{"name": "new_status" if changed else "old_status",
                                      "inputSchema": {"type": "object"}}], "nextCursor": "page-2"}
            elif cursor == "page-2" and not options.get("failPage"):
                echo = {"name": "echo", "description": "Echo an acceptance test integer", "inputSchema": INPUT}
                if legacy:
                    if changed:
                        echo["inputSchema"] = {**INPUT, "properties": {"value": {"type": "integer", "minimum": 0}}}
                else:
                    echo["outputSchema"] = CHANGED_OUTPUT if changed else OUTPUT
                result = {"tools": [echo]}
            else:
                self.complete(legacy, {"jsonrpc": "2.0", "id": body["id"],
                                       "error": {"code": -32602, "message": "fixture page rejected"}})
                return
        elif method == "tools/call" and params.get("name") == "echo":
            if options.get("dropCall") and not legacy:
                self.send(200, b": no matching reply\r\n\r\n", content_type="text/event-stream")
                return
            output = {"echo": params.get("arguments", {}).get("value")}
            result = {"content": [{"type": "text", "text": json.dumps(output)}], "isError": False}
            if not legacy:
                result["structuredContent"] = output
        else:
            result = {}
        message = {"jsonrpc": "2.0", "id": body["id"], "result": result}
        if legacy:
            events.put_nowait(message)
        elif method == "initialize":
            self.send(200, message, headers={"Mcp-Session-Id": sid})
        else:
            self.send(200, f"event: message\r\ndata: {json.dumps(message)}\r\n\r\n".encode(),
                      content_type="text/event-stream")

    def complete(self, legacy, message):
        if legacy:
            sid = parse_qs(urlsplit(self.path).query).get("sid", [""])[0]
            with self.server.state.lock:
                events = self.server.state.legacy.get(sid)
            if events is not None:
                events.put_nowait(message)
        else:
            self.send(200, message)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--port", type=int, default=19470)
    args = parser.parse_args()
    with ThreadingHTTPServer(("127.0.0.1", args.port), Handler) as server:
        server.state = State()
        server.serve_forever()
