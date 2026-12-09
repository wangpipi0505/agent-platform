"""Isolated E2 fixture. Its inputs and network are owned by the R57 acceptance stack."""
import argparse
import hashlib
import json
from pathlib import Path
import ssl
import subprocess
import threading
import time
from http.server import BaseHTTPRequestHandler, HTTPServer
from socketserver import ThreadingMixIn

ROOT = Path(__file__).resolve().parent
REGISTRY = ROOT / "registry"
DIRECTORY = ROOT / "directory" / "demo" / "catalog"
GIT = ROOT / "git" / "demo" / "catalog"
TLS = ROOT / "tls"


def call(*command, cwd=None):
    return subprocess.check_output(command, cwd=cwd, stderr=subprocess.STDOUT, universal_newlines=True).strip()


def write(path, value):
    path.parent.mkdir(parents=True, exist_ok=True)
    pending = path.with_name(path.name + ".next")
    pending.write_text(value if isinstance(value, str) else json.dumps(value, ensure_ascii=False), encoding="utf-8")
    pending.replace(path)


def tls(openssl, keytool):
    TLS.mkdir(exist_ok=True)
    cert, key, trust = (TLS / name for name in ("server.crt", "server.key", "trust.p12"))
    if cert.exists() and key.exists() and trust.exists():
        return
    settings = TLS / "fixture.cnf"
    write(settings, "[req]\ndistinguished_name=dn\nx509_extensions=ext\nprompt=no\n"
          "[dn]\nCN=localhost\n[ext]\nsubjectAltName=DNS:localhost,IP:127.0.0.1\nbasicConstraints=CA:FALSE\n")
    call(openssl, "req", "-x509", "-newkey", "rsa:2048", "-nodes", "-days", "7",
         "-config", str(settings), "-keyout", str(key), "-out", str(cert))
    key.chmod(0o600)
    call(keytool, "-importcert", "-noprompt", "-alias", "r57-acceptance-fixture",
         "-file", str(cert), "-keystore", str(trust), "-storetype", "PKCS12", "-storepass", "changeit")
    trust.chmod(0o644)


def plugin(code, version, capabilities, title=None):
    return {"code": code, "version": version, "name": title or code, "capabilities": capabilities}


def catalog(*plugins):
    return {"plugins": plugins}


def load(skill, version, skill_sha, guide=None, guide_version=None, guide_sha=None):
    caps = [{"type": "SKILL", "ref": f"{skill}@{version}", "digest": skill_sha}]
    optional = [] if not guide else [{"type": "GUIDE_BUNDLE", "ref": f"{guide}@{guide_version}", "digest": guide_sha}]
    directory = catalog(plugin("r57-directory", "1.0.0", caps + optional),
                        plugin("r57-removed", "1.0.0", caps))
    replacement = catalog(plugin("r57-directory", "2.0.0", caps + optional),
                          plugin("r57-added", "1.0.0", caps))
    conflict = catalog(plugin("r57-conflict-atomic", "1.0.0", caps),
                       plugin("r57-directory", "2.0.0", caps + optional, "Conflicting revision"))
    for name, value in (("baseline", directory), ("replacement", replacement), ("conflict", conflict),
                        ("invalid", '{"plugins":[')):
        write(DIRECTORY / (name + ".sample"), value)
    write(DIRECTORY / "plugins.json", directory)
    write(REGISTRY / "plugins.json", catalog(plugin("r57-registry", "3.1.0", caps)))
    write(REGISTRY / "control.json", {"delay": 0, "status": 200})
    GIT.mkdir(parents=True, exist_ok=True)
    if not (GIT / ".git").is_dir():
        call("git", "init", "--quiet", cwd=GIT)
    write(GIT / "plugins.json", catalog(plugin("r57-git", "4.2.0", caps)))
    call("git", "add", "plugins.json", cwd=GIT)
    call("git", "-c", "user.name=R57 acceptance", "-c", "user.email=r57@localhost",
         "-c", "commit.gpgsign=false", "commit", "--allow-empty", "-m", "Pinned R57 fixture", cwd=GIT)
    commit = call("git", "rev-parse", "HEAD", cwd=GIT)
    write(GIT / "plugins.json", catalog(plugin("r57-git-working-tree", "9.0.0", caps)))
    facts = {"commit": commit, "fileSha256": {
        "DIRECTORY": hashlib.sha256((DIRECTORY / "plugins.json").read_bytes()).hexdigest(),
        "GIT": hashlib.sha256(call("git", "show", f"{commit}:plugins.json", cwd=GIT).encode()).hexdigest(),
        "REGISTRY": hashlib.sha256((REGISTRY / "plugins.json").read_bytes()).hexdigest(),
    }, "skill": caps[0], "guide": optional}
    write(ROOT / "facts.json", facts)
    return facts


class ThreadingHTTPServer(ThreadingMixIn, HTTPServer):
    daemon_threads = True


class Handler(BaseHTTPRequestHandler):
    def log_message(self, *_):
        pass

    def reply(self, status, payload):
        self.send_response(status)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(payload)))
        self.end_headers()
        try:
            self.wfile.write(payload)
        except (BrokenPipeError, ConnectionResetError):
            pass

    def do_GET(self):
        path = self.path.split("?", 1)[0]
        if self.server.server_port == 18457 and path == "/plugins.json":
            control = json.loads((REGISTRY / "control.json").read_text())
            content = (REGISTRY / "plugins.json").read_bytes()
            self.server.record("registry", path, control["status"])
            time.sleep(control["delay"])
            self.reply(control["status"], content if control["status"] == 200 else b"{}")
        elif self.server.server_port == 18458 and path == "/skill":
            delay = ROOT / "skill-delay.json"
            self.server.record("skill", path, 200)
            if delay.is_file():
                time.sleep(float(json.loads(delay.read_text(encoding="utf-8"))["seconds"]))
            self.reply(200, b'{"ok":true,"fixture":"r57-controlled-http"}')
            self.server.record("skill_complete", path, 200)
        else:
            self.reply(404, b"{}")


def serve():
    lock = threading.Lock()
    def record(kind, path, status):
        with lock:
            print(json.dumps({"kind": kind, "path": path, "status": status, "ts": time.time()}), flush=True)
    secure = ThreadingHTTPServer(("127.0.0.1", 18457), Handler)
    context = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
    context.load_cert_chain(TLS / "server.crt", TLS / "server.key")
    secure.socket = context.wrap_socket(secure.socket, server_side=True)
    secure.record = record
    threading.Thread(target=secure.serve_forever, daemon=True).start()
    clear = ThreadingHTTPServer(("127.0.0.1", 18458), Handler)
    clear.record = record
    clear.serve_forever()


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("action", choices=["tls", "load", "serve"])
    parser.add_argument("--openssl", default="openssl")
    parser.add_argument("--keytool", default="keytool")
    parser.add_argument("--skill")
    parser.add_argument("--skill-version", type=int)
    parser.add_argument("--skill-sha")
    parser.add_argument("--guide")
    parser.add_argument("--guide-version", type=int)
    parser.add_argument("--guide-sha")
    args = parser.parse_args()
    if args.action == "tls":
        tls(args.openssl, args.keytool)
    elif args.action == "load":
        if not all((args.skill, args.skill_version, args.skill_sha)):
            parser.error("load requires fixed skill code, version and digest")
        if args.guide and not all((args.guide_version, args.guide_sha)):
            parser.error("GUIDE requires fixed version and digest")
        print(json.dumps(load(args.skill, args.skill_version, args.skill_sha,
                              args.guide, args.guide_version, args.guide_sha)))
    else:
        serve()

