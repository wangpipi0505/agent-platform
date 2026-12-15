import hashlib
import secrets
import sqlite3
from contextlib import closing, contextmanager
from time import time

from .protocol import OPERATIONS_BY_SKILL, PublicError, utc_text


ROW_CHARGE = 4096
RECEIPT_KEY = "caller=? AND tenant=? AND principal=? AND request_id=?"
SCHEMA = """
CREATE TABLE IF NOT EXISTS spool_identity (
    id INTEGER PRIMARY KEY CHECK (id = 1),
    issuer TEXT NOT NULL,
    caller TEXT NOT NULL,
    cursor_key BLOB NOT NULL
);
CREATE TABLE IF NOT EXISTS document_receipt (
    caller TEXT NOT NULL,
    tenant TEXT NOT NULL,
    principal TEXT NOT NULL,
    request_id TEXT NOT NULL,
    binding_digest TEXT NOT NULL,
    fingerprint TEXT NOT NULL,
    expires_at INTEGER NOT NULL,
    state TEXT NOT NULL CHECK (state IN ('PROCESSING', 'SUCCEEDED', 'NOT_APPLIED')),
    file_id TEXT UNIQUE,
    content BLOB,
    sha256 TEXT,
    size INTEGER,
    charge INTEGER NOT NULL,
    PRIMARY KEY (caller, tenant, principal, request_id),
    CHECK (
        (state = 'SUCCEEDED' AND file_id IS NOT NULL AND size IS NOT NULL AND sha256 IS NOT NULL)
        OR (state <> 'SUCCEEDED' AND file_id IS NULL AND content IS NULL AND size IS NULL AND sha256 IS NULL)
    )
);
"""


class Spool:
    def __init__(self, state_dir, issuer, caller, limits):
        state_dir.mkdir(mode=0o700, parents=True, exist_ok=True)
        self._db = state_dir / "document-receipts.sqlite"
        self._retention = limits["storage"]["fileAndReceiptRetentionSeconds"]
        self._max_bytes = limits["storage"]["maxTemporaryBytes"]
        self._max_output = limits["responses"]["maxOutputFileBytes"]
        with closing(self._connect()) as connection:
            connection.executescript(SCHEMA)
        with self._transaction() as connection:
            connection.execute(
                "INSERT OR IGNORE INTO spool_identity (id, issuer, caller, cursor_key) VALUES (1, ?, ?, ?)",
                (issuer, caller, secrets.token_bytes(32)),
            )
            row = connection.execute("SELECT issuer, caller, cursor_key FROM spool_identity WHERE id=1").fetchone()
            if (row["issuer"], row["caller"]) != (issuer, caller):
                raise ValueError("receipt storage belongs to a different ticket issuer or caller")
            self.cursor_key = row["cursor_key"]

    def _connect(self):
        connection = sqlite3.connect(self._db, timeout=2, isolation_level=None)
        connection.row_factory = sqlite3.Row
        try:
            connection.execute("PRAGMA synchronous=FULL")
            page_size = connection.execute("PRAGMA page_size").fetchone()[0]
            connection.execute(f"PRAGMA max_page_count={self._max_bytes // page_size}")
        except sqlite3.Error:
            connection.close()
            raise
        return connection

    @contextmanager
    def _transaction(self):
        with closing(self._connect()) as connection:
            connection.execute("BEGIN IMMEDIATE")
            try:
                yield connection
                connection.commit()
            except BaseException:
                connection.rollback()
                raise

    def claim(self, grant, fingerprint):
        expires = grant.created_at + self._retention
        if expires <= int(time()):
            raise PublicError(403, "NO_PERMISSION")
        charge = self._max_output + ROW_CHARGE
        with self._transaction() as connection:
            grant.require_live()
            row = connection.execute(
                f"""SELECT request_id, expires_at, state, file_id, sha256, size, binding_digest, fingerprint
                    FROM document_receipt WHERE {RECEIPT_KEY}""", grant.owner()
            ).fetchone()
            if row:
                if row["binding_digest"] != grant.binding_digest or row["fingerprint"] != fingerprint:
                    raise PublicError(409, "WRITE_REQUEST_CONFLICT")
                if row["state"] == "PROCESSING":
                    raise PublicError(409, "WRITE_IN_PROGRESS")
                if row["state"] == "SUCCEEDED":
                    return _file_result(row, grant)
                raise PublicError(409, "WRITE_REQUEST_CONFLICT")
            used = connection.execute("SELECT COALESCE(SUM(charge), 0) FROM document_receipt").fetchone()[0]
            if used + charge > self._max_bytes:
                raise PublicError(429, "QUOTA")
            # The committed row is the only permission to start a worker. A restart never
            # turns a previously claimed request back into an eligible attempt.
            connection.execute(
                "INSERT INTO document_receipt "
                "(caller, tenant, principal, request_id, binding_digest, fingerprint, expires_at, state, charge) "
                "VALUES (?, ?, ?, ?, ?, ?, ?, 'PROCESSING', ?)",
                (*grant.owner(), grant.binding_digest, fingerprint, expires, charge),
            )
        return None

    def complete(self, grant, content):
        file_id = "f_" + secrets.token_hex(16)
        digest = hashlib.sha256(content).hexdigest()
        size = len(content)
        with self._transaction() as connection:
            # File bytes and the only publicly retrievable success state share this commit.
            changed = connection.execute(
                f"""UPDATE document_receipt
                    SET state='SUCCEEDED', file_id=?, sha256=?, size=?, content=?, charge=?
                    WHERE {RECEIPT_KEY} AND binding_digest=? AND state='PROCESSING'""",
                (file_id, digest, size, content, size + ROW_CHARGE, *grant.owner(), grant.binding_digest),
            ).rowcount
            if changed != 1:
                raise RuntimeError("write receipt changed during completion")
            row = connection.execute(
                f"SELECT request_id, expires_at, file_id, sha256, size FROM document_receipt WHERE {RECEIPT_KEY}", grant.owner()
            ).fetchone()
        return _file_result(row, grant)

    def not_applied(self, grant):
        with self._transaction() as connection:
            changed = connection.execute(
                f"""UPDATE document_receipt SET state='NOT_APPLIED', charge=?
                    WHERE {RECEIPT_KEY} AND binding_digest=? AND state='PROCESSING'""",
                (ROW_CHARGE, *grant.owner(), grant.binding_digest),
            ).rowcount
            if changed != 1:
                raise RuntimeError("write receipt changed during failure")

    def receipt(self, grant):
        with closing(self._connect()) as connection:
            row = connection.execute(
                f"""SELECT request_id, expires_at, state, file_id, sha256, size
                    FROM document_receipt WHERE {RECEIPT_KEY} AND binding_digest=? AND expires_at>?""",
                (*grant.owner(), grant.binding_digest, int(time())),
            ).fetchone()
        if not row:
            raise PublicError(404, "WRITE_RECEIPT_NOT_FOUND")
        result = {"requestId": row["request_id"], "state": row["state"], "expiresAt": utc_text(row["expires_at"])}
        if row["state"] == "SUCCEEDED":
            result["result"] = _file_result(row, grant)
        elif row["state"] == "NOT_APPLIED":
            result["reasonCode"] = "DOCUMENT_NOT_APPLIED"
        return result

    def download(self, grant, file_id):
        with closing(self._connect()) as connection:
            row = connection.execute(
                f"""SELECT content FROM document_receipt
                    WHERE {RECEIPT_KEY} AND binding_digest=? AND file_id=? AND state='SUCCEEDED'
                    AND content IS NOT NULL AND expires_at>?""",
                (*grant.owner(), grant.binding_digest, file_id, int(time())),
            ).fetchone()
        if not row:
            raise PublicError(404, "DOCUMENT_NOT_FOUND")
        return row["content"]

    def prune_expired_files(self):
        with self._transaction() as connection:
            # Retain the original claim even when its file expires. A later reissued request
            # cannot free or reuse the old key by changing its signed creation time.
            return connection.execute(
                "UPDATE document_receipt SET content=NULL, charge=? WHERE content IS NOT NULL AND expires_at<=?",
                (ROW_CHARGE, int(time())),
            ).rowcount


def _file_result(row, grant):
    operation = OPERATIONS_BY_SKILL[grant.skill_code]
    return {
        "requestId": row["request_id"],
        "outputFileId": row["file_id"],
        "filename": operation.filename,
        "mime": operation.mime,
        "size": row["size"],
        "sha256": row["sha256"],
        "expiresAt": utc_text(row["expires_at"]),
    }
