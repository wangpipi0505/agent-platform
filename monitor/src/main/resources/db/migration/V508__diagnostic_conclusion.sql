CREATE TABLE monitor.diagnostic_conclusion (
    import_id varchar(35) NOT NULL REFERENCES monitor.diagnostic_import(import_id),
    revision integer NOT NULL CHECK (revision > 0),
    conclusion_id varchar(35) NOT NULL UNIQUE CHECK (conclusion_id ~ '^dc_[a-f0-9]{32}$'),
    request_id varchar(128) NOT NULL,
    request_sha256 varchar(64) NOT NULL CHECK (request_sha256 ~ '^[a-f0-9]{64}$'),
    authored_by text NOT NULL,
    created_at timestamptz NOT NULL DEFAULT now(),
    conclusion jsonb NOT NULL,
    PRIMARY KEY (import_id, revision),
    UNIQUE (import_id, request_id)
);
