"""Validate a published Bundle through the loopback IAM candidate; never print credentials or asset bodies."""
import argparse
import hashlib
import json
from pathlib import Path
import re
import subprocess
import tarfile
from urllib.error import HTTPError
from urllib.parse import urlencode
from urllib.request import HTTPRedirectHandler, ProxyHandler, Request, build_opener


FILES = ("bundle.tar.zst", "release-trust.json", "release-trust.sig", "SHA256SUMS")


class RejectRedirects(HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        return None


OPENER = build_opener(ProxyHandler({}), RejectRedirects())


def check(condition, case):
    if not condition:
        raise RuntimeError(f"FAIL {case}")
    print(f"PASS {case}", flush=True)


def call(origin, route, bearer=None, body=None, method=None):
    headers = {"Accept": "*/*"}
    if bearer:
        headers["Authorization"] = "Bearer " + bearer
    if body is not None:
        headers["Content-Type"] = "application/json"
    request = Request(origin + route, headers=headers, method=method,
                      data=json.dumps(body).encode("utf-8") if body is not None else None)
    try:
        return OPENER.open(request, timeout=30)
    except HTTPError as error:
        return error


def status(case, response, expected_status, expected_code):
    with response:
        code = json.load(response).get("code")
        check((response.status, code) == (expected_status, expected_code),
              f"{case}: HTTP {response.status} {code}, expected {expected_status} {expected_code}")


def http(args):
    fixture = json.loads(args.source.read_text(encoding="utf-8"))
    version, = fixture["app.app_version"]
    publisher, reader, outsider = (json.loads(args.sessions.read_text(encoding="utf-8"))[k]
                                   for k in ("publisher", "reader", "outsider"))
    origin = f"http://127.0.0.1:{args.gateway_port}"
    app = f"http://127.0.0.1:{args.app_port}"
    route = f"/admin/apps/{version['app_code']}/versions/{version['version_no']}/bundles"
    suffix = "?" + urlencode({"candidateSha256": version["candidate_sha256"]})
    body = {"profile": "lite"}
    args.output.mkdir(mode=0o700)
    with call(origin, route + suffix, publisher, body) as response:
        envelope = json.load(response)
        check(response.status == 200, f"publisher export: HTTP {response.status} {envelope.get('code')}")
    receipt = envelope["data"]
    (args.output / "receipt.json").write_text(json.dumps(receipt, indent=2), encoding="utf-8")
    for key in ("contentDigest", "releaseId", "archiveSha256", "rootFingerprint"):
        check(re.fullmatch(r"sha256:[0-9a-f]{64}", receipt[key]), f"receipt {key} format")
    check(set(receipt["files"]) == set(FILES), "exact delivery attachments")
    check((receipt["appCode"], receipt["versionNo"], receipt["candidateSha256"], receipt["profile"])
          == (version["app_code"], version["version_no"], version["candidate_sha256"], "lite"), "frozen version and profile in receipt")

    release_route = route + "/" + receipt["releaseId"].removeprefix("sha256:")
    for filename in FILES:
        with call(origin, f"{release_route}/{filename}{suffix}", publisher) as response:
            check(response.status == 200 and "no-store" in response.headers.get("Cache-Control", "")
                  and response.headers.get_content_type() == "application/octet-stream"
                  and filename in response.headers.get("Content-Disposition", ""),
                  f"authenticated download {filename}: HTTP {response.status}, no-store and attachment")
            with (args.output / filename).open("xb") as output:
                while chunk := response.read(64 * 1024):
                    output.write(chunk)
    archive = args.output / FILES[0]
    with archive.open("rb") as input_file:
        digest = hashlib.file_digest(input_file, "sha256").hexdigest()
    check("sha256:" + digest == receipt["archiveSha256"], "downloaded archive matches signed release receipt")
    check((args.output / "SHA256SUMS").read_bytes() == f"{digest}  bundle.tar.zst\n".encode(),
          "downloaded checksum file matches archive")
    download = release_route + "/bundle.tar.zst"
    for label, bearer, code, expected in (
        ("anonymous", None, 401, "SYS-AUTH-401"),
        ("invalid bearer", "invalid", 401, "SYS-AUTH-401"),
        ("same-app reader without publish permission", reader, 403, "PLATFORM_CAPABILITY_DENIED"),
        ("builder scoped to another app", outsider, 403, "PLATFORM_CAPABILITY_DENIED"),
    ):
        status(f"{label} export", call(origin, route + suffix, bearer, body), code, expected)
        status(f"{label} download", call(origin, download + suffix, bearer), code, expected)
    for path, payload in ((route, body), (download, None)):
        status("missing candidate binding", call(origin, path, publisher, payload), 400, "BUNDLE_SELECTION_INVALID")
        status("duplicate candidate binding", call(origin, path + suffix + "&" + suffix[1:], publisher, payload),
               400, "BUNDLE_SELECTION_INVALID")
    mismatch = "?candidateSha256=" + "0" * 64
    status("wrong frozen candidate export", call(origin, route + mismatch, publisher, body), 409, "BUNDLE_SOURCE_VERSION")
    status("wrong candidate download", call(origin, download + mismatch, publisher), 404, "BUNDLE_FILE_NOT_FOUND")
    status("unsupported profile", call(origin, route + suffix, publisher, {"profile": "invalid"}), 400, "BUNDLE_SELECTION_INVALID")
    status("unknown release download", call(origin, route + "/" + "0" * 64 + "/bundle.tar.zst" + suffix, publisher),
           404, "BUNDLE_FILE_NOT_FOUND")
    status("unlisted delivery filename", call(origin, release_route + "/bundle.json" + suffix, publisher),
           403, "SYS-AUTH-403")
    status("draft has no published version", call(origin, f"/admin/apps/{args.draft}/versions/1/bundles" + suffix,
                                                    publisher, body), 404, "VERSION_NOT_FOUND")
    status("app port rejects portal token without service delegation", call(app, route + suffix, publisher, body),
           401, "SYS-AUTH-401")


def source(args):
    raw = json.loads(args.source.read_text(encoding="utf-8"))
    version, = raw["app.app_version"]
    dataset, = raw["monitor.dataset"]
    report, = raw["monitor.evaluation_report"]
    submission, = raw["app.publish_commit"]
    release = version["snapshot"]
    proof = release["publicationEvidence"]
    frozen = release["dependencyVersions"]
    receipt = json.loads((args.output / "receipt.json").read_text(encoding="utf-8"))
    archive = subprocess.Popen(["zstd", "-dc", str(args.output / FILES[0])], stdout=subprocess.PIPE)
    try:
        with tarfile.open(fileobj=archive.stdout, mode="r|") as tar:
            documents = {item.name: json.load(tar.extractfile(item)) for item in tar
                         if item.isfile() and item.name.endswith(".json")}
    finally:
        archive.stdout.close()
        archive.wait(timeout=15)
    check(archive.returncode == 0, "archive read after independent signature verification")
    manifest = documents["bundle.json"]
    check(manifest["source"] == {
        "versionNo": version["version_no"], "candidateSha256": submission["candidate_sha256"],
        "semanticDigest": proof["candidateSemanticDigest"], "publishRequestNo": submission["request_no"],
    }, "manifest source equals published version, commit receipt and semantic digest")
    check((manifest["releaseId"], manifest["contentDigest"], receipt["reportId"], receipt["publishRequestNo"])
          == (receipt["releaseId"], receipt["contentDigest"], report["id"], submission["request_no"]),
          "download receipt pins the exact source and manifest identifiers")
    check(documents["app/definition.json"]["definition"] == release["definition"], "frozen app definition")
    check(documents["prompts/system.json"]["body"] == release["config"]["systemPrompt"], "frozen prompt content")
    model = documents["models/requirements.json"]["slots"]
    check(len(model) == 1 and set(model[0]["requiredCapabilities"]) == {"chat", "tools"}
          and model[0]["slotId"] == "primary" and set(model[0]) <= {"slotId", "requiredCapabilities", "minContextTokens"},
          "local primary model has only the frozen chat and tools requirements")
    skills = {item["code"]: item for item in documents["sbom/dependencies.json"]["skills"]}
    expected_skills = {item["code"]: item for item in frozen["skillRefs"]}
    check(skills == expected_skills and len(skills) == len(raw["app.skill_reference"]),
          f"{len(skills)} skill IDs, exact versions and SHA-256 values")
    for code in skills:
        check(f"skills/{code}.json" in documents, f"frozen skill contract {code}")
    check(documents["sbom/dependencies.json"]["modelSource"] == frozen["modelRefs"][0]["modelBindingRef"],
          "original frozen model binding receipt")
    check(documents["evals/baseline/dataset.json"] == {"datasetVersion": dataset["dataset_version"],
          "datasetSha256": dataset["sha256"], "cases": dataset["cases"]},
          f"original dataset version, SHA-256 and {len(dataset['cases'])} cases")
    archived_report = documents["evals/reports/platform.json"]
    check(archived_report["reportId"] == report["id"] and archived_report["status"] == report["status"] == "ACCEPTED"
          and archived_report["environment"] == proof["environment"] == receipt["environment"]
          and archived_report["candidateSha256"] == submission["candidate_sha256"]
          and archived_report["semanticDigest"] == proof["candidateSemanticDigest"]
          and archived_report["datasetSha256"] == dataset["sha256"]
          and archived_report["evidenceSha256"] == proof["evidenceSha256"],
          "ACCEPTED evaluation is pinned to the original candidate and dataset")
    serialized = json.dumps(documents, ensure_ascii=False)
    check(all(marker not in serialized for marker in ("vault:", "env:AGENT_SECRET_", "-----BEGIN PRIVATE KEY-----")),
          "no platform credential references or key material")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    modes = parser.add_subparsers(dest="mode", required=True)
    for operation in (http, source):
        mode = modes.add_parser(operation.__name__)
        mode.add_argument("--source", type=Path, required=True)
        mode.add_argument("--output", type=Path, required=True)
        mode.set_defaults(run=operation)
    mode = modes.choices["http"]
    mode.add_argument("--sessions", type=Path, required=True)
    mode.add_argument("--gateway-port", type=int, default=18080)
    mode.add_argument("--app-port", type=int, default=18081)
    mode.add_argument("--draft", required=True)
    args = parser.parse_args()
    args.run(args)


if __name__ == "__main__":
    main()
