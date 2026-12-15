CREATE SCHEMA agent_runtime;
REVOKE ALL ON SCHEMA agent_runtime FROM PUBLIC;

CREATE TABLE agent_runtime.full_schema_migration (
    version integer PRIMARY KEY CHECK (version > 0),
    checksum text NOT NULL CHECK (checksum ~ '^[0-9a-f]{64}$')
);

CREATE TABLE agent_runtime.full_deployment (
    singleton boolean PRIMARY KEY DEFAULT true CHECK (singleton),
    tenant text NOT NULL CHECK (length(tenant) > 0),
    app_code text NOT NULL CHECK (length(app_code) > 0),
    release_id text NOT NULL CHECK (release_id ~ '^sha256:[0-9a-f]{64}$'),
    content_digest text NOT NULL CHECK (content_digest ~ '^sha256:[0-9a-f]{64}$'),
    archive_sha256 text CHECK (archive_sha256 ~ '^sha256:[0-9a-f]{64}$')
);
