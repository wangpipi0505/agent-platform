CREATE TABLE monitor.diagnostic_import (
    import_id varchar(35) PRIMARY KEY CHECK (import_id ~ '^di_[a-f0-9]{32}$'),
    tenant_id varchar(128) NOT NULL,
    source_id varchar(64) NOT NULL,
    report_id varchar(128) NOT NULL,
    profile varchar(8) NOT NULL CHECK (profile IN ('redacted', 'full', 'custom')),
    trust varchar(24) NOT NULL CHECK (trust IN ('SIGNED', 'UNSIGNED_CONFIRMED')),
    key_id varchar(128),
    archive_sha256 varchar(71) NOT NULL CHECK (archive_sha256 ~ '^sha256:[a-f0-9]{64}$'),
    manifest_sha256 varchar(71) NOT NULL CHECK (manifest_sha256 ~ '^sha256:[a-f0-9]{64}$'),
    archive_zip bytea NOT NULL CHECK (octet_length(archive_zip) BETWEEN 1 AND 33554432),
    manifest jsonb NOT NULL,
    report jsonb NOT NULL,
    imported_by text NOT NULL,
    imported_at timestamptz NOT NULL DEFAULT now(),
    CHECK ((trust = 'SIGNED') = (key_id IS NOT NULL)),
    UNIQUE (tenant_id, source_id, manifest_sha256)
);

CREATE TABLE monitor.diagnostic_import_audit (
    id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    import_id varchar(35) NOT NULL REFERENCES monitor.diagnostic_import(import_id),
    principal_id text NOT NULL,
    attempt_sha256 varchar(71) NOT NULL CHECK (attempt_sha256 ~ '^sha256:[a-f0-9]{64}$'),
    confirmed_unsigned boolean NOT NULL,
    duplicate boolean NOT NULL,
    recorded_at timestamptz NOT NULL DEFAULT now()
);
