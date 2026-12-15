"""Assemble a verified offline delivery for the build host's Java platform."""

import argparse
import hashlib
import json
import os
from pathlib import Path, PurePosixPath
import platform
import re
import shutil
import subprocess
import tarfile
import tempfile


MEDIA_FILES = ("bundle.tar.zst", "release-trust.json", "release-trust.sig", "SHA256SUMS", "receipt.json")
MODULES = (
    "java.management", "java.naming", "java.net.http", "java.security.jgss", "java.sql",
    "jdk.crypto.ec", "jdk.httpserver", "jdk.unsupported"
)
DIGEST = re.compile(r"sha256:[a-f0-9]{64}")
SIDECAR = re.compile(r"[a-zA-Z0-9._/-]{1,240}")


def sha256(path):
    with path.open("rb") as source:
        return hashlib.file_digest(source, "sha256").hexdigest()


def safe_copy(source, target):
    if source.is_symlink() or not source.is_file():
        raise ValueError(f"Expected a regular delivery file: {source.name}")
    if target.exists() or target.is_symlink():
        raise ValueError(f"Delivery path is already occupied: {target.name}")
    target.parent.mkdir(parents=True, exist_ok=True)
    shutil.copy2(source, target)


def copy_sidecar(delivery, staging, path):
    name = PurePosixPath(path)
    if (not SIDECAR.fullmatch(path) or name.is_absolute() or str(name) != path
            or any(part in {".", ".."} for part in name.parts) or path.casefold() in {file.casefold() for file in MEDIA_FILES}):
        raise ValueError("Supply a distinct delivery-relative sidecar path")
    source = delivery.joinpath(*name.parts)
    if not source.resolve().is_relative_to(delivery) or any(
            delivery.joinpath(*name.parts[:i]).is_symlink() for i in range(1, len(name.parts) + 1)):
        raise ValueError("Delivery sidecars require regular files inside the delivery directory")
    safe_copy(source, staging.joinpath(*name.parts))


def run(args):
    return subprocess.run(args, check=True, capture_output=True, encoding="utf-8", timeout=180)


def read_receipt(delivery):
    raw = delivery / "receipt.json"
    if raw.is_symlink() or not raw.is_file() or not 0 < raw.stat().st_size <= 256 * 1024:
        raise ValueError("Expected the original bounded delivery receipt")
    receipt = json.loads(raw.read_bytes())
    for name in ("releaseId", "contentDigest", "archiveSha256"):
        if not DIGEST.fullmatch(receipt.get(name, "")):
            raise ValueError(f"Invalid delivery receipt field: {name}")
    if sorted(receipt.get("files", [])) != sorted(MEDIA_FILES[:-1]):
        raise ValueError("Delivery receipt does not match the expected platform files")
    return receipt


def verify_bundle(java, staging, profile, receipt, work):
    delivery = staging / "delivery"
    verified = run([java, "-jar", staging / "agent-bundle.jar", "bundle", "verify", "--bundle", delivery / MEDIA_FILES[0],
                    "--profile", profile, "--trust-root", staging / "materials" / "release-root.pub",
                    "--trust-state", work / "verification-trust", "--trust-list", delivery / MEDIA_FILES[1],
                    "--trust-signature", delivery / MEDIA_FILES[2], "--archive-sha256", receipt["archiveSha256"]])
    result = json.loads(verified.stdout)
    if not result.get("accepted") or any(result.get(key) != receipt[key]
                                         for key in ("releaseId", "contentDigest", "archiveSha256")):
        raise ValueError("Verified release differs from the source receipt")
    return result["trustVersion"]


def make_launcher(staging):
    if os.name == "nt":
        (staging / "agent-runtime.cmd").write_text(
            '@echo off\n"%~dp0jre\\bin\\java.exe" -jar "%~dp0agent-standalone.jar" %*\n', encoding="ascii")
    else:
        launch = staging / "agent-runtime"
        launch.write_text(
            '#!/bin/sh\nset -eu\nroot=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)\n'
            'exec "$root/jre/bin/java" -jar "$root/agent-standalone.jar" "$@"\n', encoding="ascii")
        launch.chmod(0o755)


def build(args):
    receipt = read_receipt(args.delivery)
    delivery = args.delivery.resolve()
    executable = ".exe" if os.name == "nt" else ""
    java = args.jdk / "bin" / ("java" + executable)
    jlink = args.jdk / "bin" / ("jlink" + executable)
    release = run([java, "-version"]).stderr.splitlines()[0]
    if not re.search(r'version "21([."]|$)', release):
        raise ValueError("Build the offline delivery using a host JDK 21")
    source = Path(__file__).resolve().parent
    with tempfile.TemporaryDirectory(prefix="agent-offline-") as dirname:
        work = Path(dirname)
        staging = work / "agent-offline"
        (staging / "delivery").mkdir(parents=True)
        for name in MEDIA_FILES:
            safe_copy(delivery / name, staging / "delivery" / name)
        checksum = (staging / "delivery" / "SHA256SUMS").read_text(encoding="ascii").strip()
        if checksum != f"{receipt['archiveSha256'].removeprefix('sha256:')}  bundle.tar.zst":
            raise ValueError("Delivery checksum file does not match the source receipt")
        for sidecar in dict.fromkeys(args.sidecar):
            copy_sidecar(delivery, staging / "delivery", sidecar)
        safe_copy(args.root, staging / "materials" / "release-root.pub")
        safe_copy(args.runtime, staging / "agent-standalone.jar")
        safe_copy(args.verifier, staging / "agent-bundle.jar")
        for name in ("runtime-lite.example.yaml", "runtime-full.example.yaml", "models.example.yaml", "init-full-postgres.sh", "OFFLINE-DELIVERY.md",
                     "full-cutover.md", "check-full-cutover.sh"):
            safe_copy(source / name, staging / name)
        safe_copy(source.parents[1] / "contracts" / "agent-runtime" / "offline-docx.md", staging / "offline-docx.md")

        jre = staging / "jre"
        run([jlink, "--add-modules", ",".join(MODULES), "--no-header-files", "--no-man-pages",
             "--output", jre])
        certs = jre / "lib" / "security" / "cacerts"
        if certs.is_symlink():
            target = certs.resolve(strict=True)
            certs.unlink()
            shutil.copy2(target, certs)
        embedded_java = jre / "bin" / ("java" + executable)
        trust = verify_bundle(embedded_java, staging, args.profile, receipt, work)
        make_launcher(staging)
        media = dict(schemaVersion=1, releaseId=receipt["releaseId"], contentDigest=receipt["contentDigest"],
                     archiveSha256=receipt["archiveSha256"], profile=args.profile, trustVersion=trust,
                     os=platform.system(), architecture=platform.machine(), java=release)
        (staging / "media.json").write_text(json.dumps(media, indent=2) + "\n", encoding="utf-8")
        hashed = sorted(path for path in staging.rglob("*") if path.is_file() and not path.is_symlink())
        (staging / "MEDIA-SHA256SUMS").write_text(
            "".join(f"{sha256(path)}  {path.relative_to(staging).as_posix()}\n" for path in hashed), encoding="utf-8")

        created = False
        try:
            with args.out.open("xb") as output:
                created = True
                with tarfile.open(fileobj=output, mode="w:gz") as archive:
                    archive.add(staging, arcname="agent-offline")
        except BaseException:
            if created:
                args.out.unlink(missing_ok=True)
            raise
    return dict(media, mediaSha256="sha256:" + sha256(args.out))


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    for name in ("delivery", "root", "jdk", "runtime", "verifier", "out"):
        parser.add_argument("--" + name, required=True, type=Path)
    parser.add_argument("--profile", choices=("lite", "full"), required=True)
    parser.add_argument("--sidecar", action="append", default=[], metavar="RELATIVE_PATH")
    args = parser.parse_args()
    try:
        print(json.dumps(build(args)))
    except subprocess.CalledProcessError as failure:
        parser.exit(1, f"{Path(failure.cmd[0]).name}: {failure.stderr or failure.stdout or 'offline build command failed'}\n")
    except (ValueError, OSError, subprocess.TimeoutExpired) as failure:
        parser.exit(1, f"{failure}\n")


if __name__ == "__main__":
    main()
