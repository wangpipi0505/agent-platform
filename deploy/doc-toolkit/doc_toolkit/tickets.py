import base64
import hashlib
import re
from dataclasses import dataclass
from time import time

import jwt

from .protocol import (AUDIENCE, DOCUMENT_PREVIEW, DOCX_PREVIEW, DOWNLOAD, FILE_ID, OPERATIONS_BY_SKILL, PREVIEW_ID,
                       RECEIPT, REQUEST_ID, SHA256, PublicError, json_bytes, json_object)


COMPACT_JWS = re.compile(r"[A-Za-z0-9_-]+\.[A-Za-z0-9_-]+\.[A-Za-z0-9_-]+")
KEY_ID = re.compile(r"[A-Za-z0-9._:-]{1,128}")
FORBIDDEN_HEADERS = {"jku", "x5u", "jwk", "x5c", "crit"}


@dataclass(frozen=True)
class Grant:
    issuer: str
    caller: str
    tenant: str
    principal: str
    request_id: str
    resource_digest: str
    binding_digest: str
    created_at: int
    expires_at: int
    skill_code: str
    params_digest: str | None = None
    input_digest: str | None = None
    file_id: str | None = None

    def owner(self):
        return self.caller, self.tenant, self.principal, self.request_id

    def require_live(self):
        if self.expires_at <= int(time()):
            raise PublicError(401, "NO_PERMISSION")

    def require_payload(self, params_digest, input_digest):
        if self.params_digest is not None and (self.params_digest != params_digest or self.input_digest != input_digest):
            raise PublicError(403, "NO_PERMISSION")


@dataclass(frozen=True)
class PreviewGrant:
    issuer: str
    caller: str
    tenant: str
    principal: str
    request_id: str
    skill_code: str
    skill_version_id: int
    contract_sha256: str
    expires_at: int

    def require_live(self):
        if self.expires_at <= int(time()):
            raise PublicError(401, "NO_PERMISSION")


def _decode_object(segment):
    return json_object(base64.urlsafe_b64decode(segment + "=" * (-len(segment) % 4)))


def _identifier(value):
    return isinstance(value, str) and 1 <= len(value) <= 128 and value.strip() == value and value.isprintable()


def _second(value):
    return type(value) is int and 0 < value < 2**40


class TicketVerifier:
    def __init__(self, issuer, caller, key_file):
        if not _identifier(issuer) or not _identifier(caller):
            raise ValueError("issuer and caller must be configured")
        self._issuer = issuer
        self._caller = caller
        with key_file.open("rb") as stream:
            contents = stream.read(262145)
        if len(contents) > 262144:
            raise ValueError("JWKS file exceeds the bound")
        keys = json_object(contents).get("keys")
        if not isinstance(keys, list) or not 1 <= len(keys) <= 32:
            raise ValueError("JWKS must contain trusted RSA verification keys")
        self._keys = {}
        for key in keys:
            self._add_key(key)

    def _add_key(self, key):
        if not isinstance(key, dict):
            raise ValueError("invalid public JWK")
        key_id = key.get("kid")
        if (
            not isinstance(key_id, str)
            or not KEY_ID.fullmatch(key_id)
            or key_id in self._keys
            or key.get("kty") != "RSA"
            or key.get("alg", "RS256") != "RS256"
            or key.get("use", "sig") != "sig"
            or {"d", "p", "q", "dp", "dq", "qi", "oth"} & key.keys()
        ):
            raise ValueError("invalid or duplicate RSA signature key")
        public = jwt.algorithms.RSAAlgorithm.from_jwk(key)
        if public.key_size < 2048 or public.key_size > 8192:
            raise ValueError("RSA key size outside the supported range")
        self._keys[key_id] = public

    def authorize(self, header, action):
        claims = self._verify_jws(header)
        operation = claims.get("operation")
        resource = claims.get("resource")
        tenant, principal = claims.get("tenant_id"), claims.get("sub")
        if (
            claims.get("target") != "doc-toolkit"
            or claims.get("token_use") != "service"
            or claims.get("authority_mode") != "delegated"
            or claims.get("caller") != self._caller
            or claims.get("client_id") != self._caller
            or claims.get("action") != action
            or claims.get("scope") != action
            or not _identifier(tenant)
            or not _identifier(principal)
            or not _identifier(claims.get("grant_ref"))
            or not isinstance(operation, dict)
            or not _identifier(operation.get("operation_id"))
            or operation.get("tenant_id") != tenant
            or operation.get("sub") != principal
            or operation.get("grant_ref") != claims.get("grant_ref")
            or operation.get("origin_kind") != "PORTAL"
            or operation.get("resource") != resource
            or not isinstance(resource, dict)
            or resource.keys() != {"kind", "id", "version_digest"}
            or not _identifier(resource["id"])
            or not isinstance(resource["version_digest"], str)
            or not SHA256.fullmatch(resource["version_digest"].removeprefix("sha256:"))
        ):
            raise PublicError(403, "NO_PERMISSION")
        expires = claims["exp"]
        issued, operation_expiry = operation.get("issued_at"), operation.get("expires_at")
        grant_expiry = claims.get("grant_expires_at")
        if (
            not all(_second(value) for value in (issued, operation_expiry, grant_expiry))
            or issued > claims["iat"]
            or expires > min(operation_expiry, grant_expiry)
        ):
            raise PublicError(403, "NO_PERMISSION")
        if action in {DOCX_PREVIEW, DOCUMENT_PREVIEW}:
            return self._preview(claims, resource, tenant, principal, expires, action)
        if resource["kind"] != "app-version" or "document_preview" in claims:
            raise PublicError(403, "NO_PERMISSION")
        invocation = claims.get("document_invocation")
        request_id, created, skill = self._invocation(invocation, action, claims["iat"])
        resource_hash = hashlib.sha256(json_bytes(resource)).hexdigest()
        binding_hash = hashlib.sha256(json_bytes([resource, invocation])).hexdigest()
        return Grant(self._issuer, self._caller, tenant, principal, request_id, resource_hash, binding_hash, created, expires, skill)

    def _preview(self, claims, resource, tenant, principal, expires, action):
        identity = json_bytes([tenant, principal])
        if (resource != {"kind": "platform-build", "id": hashlib.sha256(identity).hexdigest(),
                         "version_digest": hashlib.sha256(b"platform-build.v1:" + identity).hexdigest()}
                or claims["operation"].get("source_kind") != "PORTAL" or "document_invocation" in claims):
            raise PublicError(403, "NO_PERMISSION")
        preview = claims.get("document_preview")
        if not isinstance(preview, dict) or preview.keys() != {"preview_id", "skill_code", "skill_version_id", "contract_sha256"}:
            raise PublicError(403, "NO_PERMISSION")
        request_id, skill = preview["preview_id"], preview["skill_code"]
        version, digest = preview["skill_version_id"], preview["contract_sha256"]
        operation = OPERATIONS_BY_SKILL.get(skill) if isinstance(skill, str) else None
        if (not isinstance(request_id, str) or not PREVIEW_ID.fullmatch(request_id)
                or operation is None or operation.preview_action != action
                or type(version) is not int or not 0 < version < 2**63
                or not isinstance(digest, str) or not digest.startswith("sha256:") or not SHA256.fullmatch(digest[7:])):
            raise PublicError(403, "NO_PERMISSION")
        return PreviewGrant(self._issuer, self._caller, tenant, principal, request_id, skill, version, digest, expires)

    @staticmethod
    def _invocation(invocation, action, issued):
        if not isinstance(invocation, dict) or invocation.keys() != {"request_id", "created_at", "skill_code", "skill_version_id", "contract_sha256"}:
            raise PublicError(403, "NO_PERMISSION")
        request_id, created = invocation["request_id"], invocation["created_at"]
        version, digest = invocation["skill_version_id"], invocation["contract_sha256"]
        skill = invocation["skill_code"]
        operation = OPERATIONS_BY_SKILL.get(skill) if isinstance(skill, str) else None
        if (
            not isinstance(request_id, str)
            or not REQUEST_ID.fullmatch(request_id)
            or operation is None
            or not request_id.startswith(operation.request_prefix)
            or not _second(created)
            or created > issued
            or (not operation.writes if action in {RECEIPT, DOWNLOAD} else operation.action != action)
            or type(version) is not int
            or not 0 < version < 2**63
            or not isinstance(digest, str)
            or not digest.startswith("sha256:")
            or not SHA256.fullmatch(digest[7:])
        ):
            raise PublicError(403, "NO_PERMISSION")
        return request_id, created, skill

    def _verify_jws(self, header):
        scheme, _, token = header.partition(" ")
        if scheme.lower() != "bearer" or len(token) > 16384 or not COMPACT_JWS.fullmatch(token):
            raise PublicError(401, "NO_PERMISSION")
        try:
            protected, payload, _ = token.split(".")
            header_object = _decode_object(protected)
            key_id = header_object.get("kid")
            if header_object.get("typ") != "at+jwt" or header_object.get("alg") != "RS256" or FORBIDDEN_HEADERS & header_object.keys():
                raise ValueError("wrong JWS profile")
            claims = _decode_object(payload)
            jwt.decode(
                token, self._keys[key_id], algorithms=["RS256"], issuer=self._issuer, audience=AUDIENCE,
                options={"require": ["iss", "aud", "sub", "jti", "iat", "nbf", "exp"]},
            )
            issued, nbf, expires = (claims[field] for field in ("iat", "nbf", "exp"))
            if (
                claims["aud"] not in (AUDIENCE, [AUDIENCE])
                or not all(_second(value) for value in (issued, nbf, expires))
                or not issued <= nbf < expires <= issued + 120
                or not _identifier(claims["jti"])
            ):
                raise ValueError("wrong ticket lifetime")
        except (jwt.PyJWTError, KeyError, ValueError, TypeError, RecursionError) as exc:
            raise PublicError(401, "NO_PERMISSION") from exc
        return claims


class OfflineTicketVerifier(TicketVerifier):
    _invocation_fields = {"request_id", "created_at", "skill_code", "skill_version_id", "contract_sha256",
                          "session_id", "run_id", "params_sha256", "input_file_sha256"}

    def __init__(self, issuer, caller, key_file, tenant, app):
        if not _identifier(tenant) or not isinstance(app, str) or not re.fullmatch(r"[A-Za-z][A-Za-z0-9_-]{0,63}", app):
            raise ValueError("offline authority requires a deployment tenant and app code")
        super().__init__(issuer, caller, key_file)
        self._tenant = tenant
        self._app = app

    def authorize(self, header, action):
        claims = self._verify_jws(header)
        resource = claims.get("resource")
        principal = claims.get("sub")
        file_id = claims.get("file_id")
        issued, expires = claims["iat"], claims["exp"]
        file_matches_action = self._matches(file_id, FILE_ID) if action == DOWNLOAD else "file_id" not in claims
        if (claims.get("aud") != AUDIENCE or claims.get("target") != "doc-toolkit"
                or claims.get("token_use") != "service" or claims.get("authority_mode") != "offline"
                or claims.get("caller") != self._caller or claims.get("client_id") != self._caller
                or claims.get("action") != action or claims.get("scope") != action
                or claims.get("tenant_id") != self._tenant or claims["nbf"] != issued or expires > issued + 60
                or not self._matches(principal, r"[!-~]{1,128}") or "," in principal
                or {"document_preview", "operation", "grant_ref", "grant_expires_at"} & claims.keys()
                or not isinstance(resource, dict) or resource.keys() != {"kind", "id", "version_digest"}
                or resource["kind"] != "standalone-app-release" or resource["id"] != self._app
                or not self._matches(resource["version_digest"], r"sha256:[a-f0-9]{64}") or not file_matches_action):
            raise PublicError(403, "NO_PERMISSION")
        invocation = claims.get("document_invocation")
        if not isinstance(invocation, dict) or invocation.keys() != self._invocation_fields:
            raise PublicError(403, "NO_PERMISSION")
        request_id, created, skill = invocation["request_id"], invocation["created_at"], invocation["skill_code"]
        params, source = invocation["params_sha256"], invocation["input_file_sha256"]
        version, digest = invocation["skill_version_id"], invocation["contract_sha256"]
        operation = OPERATIONS_BY_SKILL.get(skill) if isinstance(skill, str) else None
        if (operation is None or operation.format != "docx"
                or (not operation.writes if action in {RECEIPT, DOWNLOAD} else operation.action != action)
                or not self._matches(request_id, r"docx_[a-f0-9]{64}")
                or not _second(created) or not issued - 86400 < created <= issued
                or not self._matches(invocation["session_id"], r"s_[a-f0-9]{32}")
                or not self._matches(invocation["run_id"], r"r_[a-f0-9]{32}")
                or type(version) is not int or not 0 < version < 2**63
                or not self._matches(digest, r"sha256:[a-f0-9]{64}") or not self._matches(params, SHA256)
                or ((source is not None or not operation.writes) and not self._matches(source, SHA256))):
            raise PublicError(403, "NO_PERMISSION")
        return Grant(self._issuer, self._caller, self._tenant, principal, request_id,
                     hashlib.sha256(json_bytes(resource)).hexdigest(), hashlib.sha256(json_bytes([resource, invocation])).hexdigest(),
                     created, expires, skill, params, source, file_id)

    @staticmethod
    def _matches(value, pattern):
        return isinstance(value, str) and re.fullmatch(pattern, value) is not None
