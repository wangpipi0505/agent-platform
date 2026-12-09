ALTER TABLE skill.plugin_source
    ADD COLUMN secret_ref text,
    ADD COLUMN revision bigint NOT NULL DEFAULT 1 CHECK (revision > 0);

ALTER TABLE skill.plugin_discovery
    ADD COLUMN source_revision bigint NOT NULL DEFAULT 1 CHECK (source_revision > 0);

CREATE TABLE skill.plugin_request_receipt (
    tenant_id varchar(128) NOT NULL,
    principal_id varchar(128) NOT NULL,
    operation varchar(32) NOT NULL,
    request_id varchar(128) NOT NULL,
    request_digest char(64) NOT NULL CHECK (request_digest ~ '^[a-f0-9]{64}$'),
    source_id bigint REFERENCES skill.plugin_source(id),
    discovery_id varchar(64) REFERENCES skill.plugin_discovery(discovery_id),
    batch_no bigint CHECK (batch_no > 0),
    response jsonb NOT NULL CHECK (jsonb_typeof(response) = 'object'),
    reason varchar(512),
    trace_id varchar(96),
    created_at timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (tenant_id, principal_id, operation, request_id),
    CHECK ((discovery_id IS NULL) = (batch_no IS NULL)),
    CHECK (discovery_id IS NULL OR source_id IS NOT NULL)
);

CREATE INDEX plugin_request_discovery_batch ON skill.plugin_request_receipt(tenant_id, source_id, batch_no)
    WHERE discovery_id IS NOT NULL;
