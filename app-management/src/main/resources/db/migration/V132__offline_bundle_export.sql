CREATE TABLE app.offline_bundle_export (
    tenant_id varchar(128) NOT NULL,
    app_code varchar(64) NOT NULL,
    version_no integer NOT NULL CHECK (version_no > 0),
    candidate_sha256 char(64) NOT NULL CHECK (candidate_sha256 ~ '^[a-f0-9]{64}$'),
    release_id varchar(71) NOT NULL CHECK (release_id ~ '^sha256:[a-f0-9]{64}$'),
    content_digest varchar(71) NOT NULL CHECK (content_digest ~ '^sha256:[a-f0-9]{64}$'),
    archive_sha256 varchar(71) NOT NULL CHECK (archive_sha256 ~ '^sha256:[a-f0-9]{64}$'),
    storage_id uuid NOT NULL UNIQUE,
    profile varchar(4) NOT NULL CHECK (profile IN ('lite','full')),
    trust_version bigint NOT NULL CHECK (trust_version > 0),
    created_by varchar(128) NOT NULL,
    created_at timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (tenant_id, app_code, version_no, release_id),
    FOREIGN KEY (tenant_id, app_code, version_no) REFERENCES app.app_version(tenant_id, app_code, version_no)
);
