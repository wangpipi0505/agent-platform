-- R-58. Keep existing v1 input-only digests unchanged and freeze new input/output states.
ALTER TABLE skill.mcp_connection ADD COLUMN issued_test_no bigint NOT NULL DEFAULT 0 CHECK (issued_test_no >= 0);

ALTER TABLE skill.mcp_tool_snapshot
    ADD COLUMN output_schema jsonb
        CHECK (output_schema IS NULL OR (jsonb_typeof(output_schema) = 'object'
            AND octet_length(output_schema::text) <= 262144)),
    ADD COLUMN schema_digest_version smallint NOT NULL DEFAULT 1
        CHECK (schema_digest_version IN (1, 2)),
    ADD CHECK (schema_digest_version = 2 OR output_schema IS NULL);

CREATE OR REPLACE FUNCTION skill.protect_mcp_tool_snapshot() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF TG_OP = 'DELETE' THEN RAISE EXCEPTION 'mcp tool snapshot cannot be deleted; mark REMOVED instead'; END IF;
    IF (NEW.tenant_id, NEW.connection_code, NEW.connection_revision, NEW.batch_no, NEW.tool_name,
        NEW.schema, NEW.output_schema, NEW.schema_digest_version, NEW.schema_digest, NEW.discovered_at)
       IS DISTINCT FROM
       (OLD.tenant_id, OLD.connection_code, OLD.connection_revision, OLD.batch_no, OLD.tool_name,
        OLD.schema, OLD.output_schema, OLD.schema_digest_version, OLD.schema_digest, OLD.discovered_at)
    THEN RAISE EXCEPTION 'mcp tool snapshot is immutable'; END IF;
    RETURN NEW;
END $$;

CREATE TABLE skill.mcp_connection_revision (
    tenant_id varchar(128) NOT NULL,
    connection_code varchar(64) NOT NULL,
    revision int NOT NULL CHECK (revision >= 1),
    transport varchar(24) NOT NULL CHECK (transport IN ('STREAMABLE_HTTP','SSE_LEGACY')),
    endpoint_profile_ref varchar(160),
    base_endpoint text CHECK (base_endpoint ~ '^https?://'),
    secret_ref text,
    timeout_ms int NOT NULL CHECK (timeout_ms > 0),
    created_at timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (tenant_id, connection_code, revision),
    FOREIGN KEY (tenant_id, connection_code) REFERENCES skill.mcp_connection(tenant_id, code),
    CHECK ((endpoint_profile_ref IS NOT NULL) <> (base_endpoint IS NOT NULL))
);
INSERT INTO skill.mcp_connection_revision (tenant_id,connection_code,revision,transport,
    endpoint_profile_ref,base_endpoint,secret_ref,timeout_ms,created_at)
SELECT tenant_id,code,revision,transport,endpoint_profile_ref,base_endpoint,secret_ref,timeout_ms,updated_at
FROM skill.mcp_connection;

CREATE FUNCTION skill.protect_mcp_connection_revision() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    RAISE EXCEPTION 'mcp connection revision is immutable';
END $$;
CREATE TRIGGER immutable_mcp_connection_revision BEFORE UPDATE OR DELETE ON skill.mcp_connection_revision
    FOR EACH ROW EXECUTE FUNCTION skill.protect_mcp_connection_revision();

CREATE TABLE skill.mcp_discovery_receipt (
    tenant_id varchar(128) NOT NULL,
    connection_code varchar(64) NOT NULL,
    connection_revision int NOT NULL,
    batch_no bigint NOT NULL CHECK (batch_no > 0),
    principal_id varchar(128) NOT NULL,
    request_id varchar(128) NOT NULL,
    request_digest char(64) NOT NULL CHECK (request_digest ~ '^[a-f0-9]{64}$'),
    status varchar(16) NOT NULL CHECK (status IN ('RUNNING', 'SUCCEEDED', 'FAILED')),
    started_at timestamptz NOT NULL DEFAULT now(),
    completed_at timestamptz,
    category varchar(40),
    changes jsonb CHECK (changes IS NULL OR jsonb_typeof(changes) = 'object'),
    PRIMARY KEY (tenant_id, connection_code, connection_revision, batch_no),
    UNIQUE (tenant_id, principal_id, request_id),
    FOREIGN KEY (tenant_id, connection_code, connection_revision)
        REFERENCES skill.mcp_connection_revision(tenant_id,connection_code,revision),
    CHECK ((status = 'RUNNING' AND completed_at IS NULL AND category IS NULL AND changes IS NULL)
        OR (status = 'SUCCEEDED' AND completed_at IS NOT NULL AND category IS NULL AND changes IS NOT NULL)
        OR (status = 'FAILED' AND completed_at IS NOT NULL AND category IS NOT NULL AND changes IS NULL))
);
CREATE INDEX mcp_discovery_receipt_batches ON skill.mcp_discovery_receipt (tenant_id, connection_code, batch_no DESC);
CREATE INDEX mcp_execution_fact_binding ON skill.execution_fact (tenant_id,
    (result->'mcpBinding'->>'connectionCode'), (result->'mcpBinding'->>'revision')) WHERE result ? 'mcpBinding';

-- An older application can read the original fields with this additive migration in place.
