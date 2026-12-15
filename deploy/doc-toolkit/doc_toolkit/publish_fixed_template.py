"""Upload and verify the reviewed template ZIP using an operator's existing portal identity."""

import argparse
from http.client import HTTPException
import ipaddress
import json
from pathlib import Path
import re
from secrets import token_hex
import sys
from urllib.error import HTTPError
from urllib.parse import urlsplit
from urllib.request import HTTPRedirectHandler, ProxyHandler, Request, build_opener

from .fixed_templates import APPROVED, render, sha256


ARTIFACT_ID = re.compile(r"art_[a-f0-9]{32}")
ERROR_CODE = re.compile(r"[A-Z0-9][A-Z0-9_-]{0,79}")
MAX_RECEIPT = 65536
TIMEOUT = 15


class TransferError(ValueError):
    def __init__(self, message, artifact_id=None):
        super().__init__(message)
        self.artifact_id = artifact_id


class NoRedirect(HTTPRedirectHandler):
    def redirect_request(self, request, response, code, message, headers, redirect_url):
        return None


def portal_origin(value):
    try:
        address = urlsplit(value)
        try:
            loopback = ipaddress.ip_address(address.hostname or "").is_loopback
        except ValueError:
            loopback = False
        ssl_allowed = address.scheme == "https" or address.scheme == "http" and loopback
        if (ssl_allowed and address.hostname and address.username is None and address.password is None
                and address.path in ("", "/") and not address.query and not address.fragment
                and address.port != 0 and not any(char.isspace() for char in value)):
            return f"{address.scheme}://{address.netloc}"
    except ValueError:
        pass
    raise ValueError("门户地址须为 HTTPS 来源或本机回环 HTTP 来源")


def small_file(path, limit, label):
    try:
        with path.open("rb") as source:
            data = source.read(limit + 1)
    except OSError:
        raise ValueError(f"无法读取{label}") from None
    if len(data) > limit:
        raise ValueError(f"{label}超过读取上限")
    return data


def no_duplicate_fields(pairs):
    result = {}
    for key, value in pairs:
        if key in result:
            raise ValueError("模板变量包含重复字段")
        result[key] = value
    return result


def read_variables(path):
    try:
        return json.loads(small_file(path, 4096, "模板变量").decode("utf-8"), object_pairs_hook=no_duplicate_fields)
    except (UnicodeError, json.JSONDecodeError):
        raise ValueError("模板变量须为 UTF-8 JSON 对象") from None


def read_token(path):
    token = small_file(path, 32768, "门户凭据文件").strip()
    if not token or any(byte < 33 or byte > 126 for byte in token):
        raise ValueError("门户凭据文件需包含一个有效的短期访问令牌")
    return token.decode("ascii")


def error_code(response):
    try:
        payload = json.loads(response.read(MAX_RECEIPT + 1))
        code = payload.get("code") if isinstance(payload, dict) else None
        return code if isinstance(code, str) and ERROR_CODE.fullmatch(code) else ""
    except (OSError, HTTPException, ValueError):
        return ""


class PortalArtifacts:
    def __init__(self, portal, token):
        self.origin = portal_origin(portal)
        self.token = token
        self.http = build_opener(ProxyHandler({}), NoRedirect())

    def request(self, path, *, archive=None, boundary=None, artifact_id=None):
        headers = {"Authorization": "Bearer " + self.token}
        if archive is not None:
            headers["Content-Type"] = "multipart/form-data; boundary=" + boundary
        try:
            request = Request(self.origin + path, data=archive, headers=headers)
            return self.http.open(request, timeout=TIMEOUT)
        except HTTPError as failure:
            with failure:
                message = f"门户请求返回 HTTP {failure.code}"
                code = error_code(failure)
            raise TransferError(message + (f" {code}" if code else ""), artifact_id) from None
        except (OSError, HTTPException):
            raise TransferError("门户请求中断或超时", artifact_id) from None

    def upload(self, bundle):
        boundary = "approved-template-" + token_hex(16)
        head = (f'--{boundary}\r\nContent-Disposition: form-data; name="file"; filename="{bundle.filename}"\r\n'
                f"Content-Type: {bundle.media_type}\r\n\r\n").encode("ascii")
        transfer = head + bundle.archive + f"\r\n--{boundary}--\r\n".encode("ascii")
        try:
            with self.request("/admin/artifacts", archive=transfer, boundary=boundary) as response:
                raw = response.read(MAX_RECEIPT + 1)
                if response.status != 200 or len(raw) > MAX_RECEIPT:
                    raise TransferError("产物上传回执格式无效")
                receipt = json.loads(raw)
        except (UnicodeError, json.JSONDecodeError, OSError, HTTPException):
            raise TransferError("无法读取产物上传回执") from None
        if isinstance(receipt, dict) and receipt.get("code") == "OK":
            receipt = receipt.get("data")
        artifact_id = receipt.get("artifactId") if isinstance(receipt, dict) else None
        if not isinstance(artifact_id, str) or not ARTIFACT_ID.fullmatch(artifact_id):
            raise TransferError("产物上传回执缺少有效产物编号")
        path = f"/admin/artifacts/{artifact_id}/download"
        if (receipt.get("downloadUrl") != path or receipt.get("contentType") != bundle.media_type
                or type(receipt.get("bytes")) is not int or receipt["bytes"] != len(bundle.archive)
                or receipt.get("sha256") != bundle.sha256.removeprefix("sha256:")):
            raise TransferError("产物上传回执与模板内容不一致", artifact_id)
        return artifact_id

    def verify(self, artifact_id, bundle):
        if not ARTIFACT_ID.fullmatch(artifact_id):
            raise ValueError("产物编号格式无效")
        path = f"/admin/artifacts/{artifact_id}/download"
        filename = artifact_id + ".zip"
        try:
            with self.request(path, artifact_id=artifact_id) as response:
                if (response.status != 200 or response.headers.get_content_type() != bundle.media_type
                        or response.headers.get_content_disposition() != "attachment"
                        or response.headers.get_filename() != filename):
                    raise TransferError("产物下载的 MIME 或文件名不正确", artifact_id)
                payload = response.read(len(bundle.archive) + 1)
        except (OSError, HTTPException):
            raise TransferError("无法完整读取产物下载内容", artifact_id) from None
        if len(payload) != len(bundle.archive) or sha256(payload) != bundle.sha256:
            raise TransferError("下载产物与生成的 ZIP 摘要不一致", artifact_id)
        return {"artifactId": artifact_id, "downloadUrl": path, "downloadFilename": filename,
                "contentType": bundle.media_type, "sha256": bundle.sha256, "bytes": len(payload),
                "templateCode": APPROVED.code, "templateVersion": APPROVED.version, "templateSha256": APPROVED.sha256}


def main(argv=None):
    parser = argparse.ArgumentParser(description="将已审核的固定模板 ZIP 上传到门户并下载复核")
    parser.add_argument("--portal", required=True, help="平台门户 HTTPS 地址或本机回环 HTTP 地址")
    parser.add_argument("--token-file", required=True, type=Path, help="包含当前门户用户访问令牌的文件")
    parser.add_argument("--variables", required=True, type=Path, help="固定模板变量 JSON 文件")
    parser.add_argument("--artifact-id", help="复核已有产物编号，保留原上传结果")
    args = parser.parse_args(argv)
    try:
        bundle = render(APPROVED.code, APPROVED.version, APPROVED.sha256, read_variables(args.variables))
        client = PortalArtifacts(args.portal, read_token(args.token_file))
        artifact_id = args.artifact_id or client.upload(bundle)
        receipt = client.verify(artifact_id, bundle)
    except ValueError as failure:
        artifact_id = getattr(failure, "artifact_id", None)
        print(f"{failure}" + (f"（产物 {artifact_id}）" if artifact_id else ""), file=sys.stderr)
        return 1
    print(json.dumps(receipt, ensure_ascii=False))
    return 0


if __name__ == "__main__":
    sys.exit(main())
