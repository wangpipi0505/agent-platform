CREATE TABLE app.release_authorization (
    id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    tenant_id varchar(128) NOT NULL,
    scope_type varchar(8) NOT NULL CHECK (scope_type IN ('PLATFORM', 'APP')),
    scope_id varchar(64) NOT NULL,
    decision varchar(8) NOT NULL CHECK (decision IN ('ACCEPTED', 'REVOKED')),
    evidence_manifest_sha256 char(64) NOT NULL CHECK (evidence_manifest_sha256 ~ '^[a-f0-9]{64}$'),
    decided_by varchar(128) NOT NULL,
    decided_at timestamptz NOT NULL,
    valid_until timestamptz,
    policy_revision varchar(64) NOT NULL,
    status varchar(10) NOT NULL CHECK (status IN ('ACTIVE', 'SUPERSEDED')),
    created_at timestamptz NOT NULL DEFAULT now(),
    CHECK ((scope_type = 'PLATFORM' AND scope_id = 'platform') OR
           (scope_type = 'APP' AND scope_id ~ '^[A-Za-z][A-Za-z0-9_-]{0,63}$')),
    CHECK ((decision = 'ACCEPTED' AND valid_until IS NOT NULL AND valid_until > decided_at) OR
           (decision = 'REVOKED' AND valid_until IS NULL))
);

CREATE UNIQUE INDEX release_authorization_active
    ON app.release_authorization(tenant_id, scope_type, scope_id, policy_revision) WHERE status='ACTIVE';

CREATE TABLE app.release_authorization_audit (
    id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    authorization_id bigint NOT NULL REFERENCES app.release_authorization(id),
    tenant_id varchar(128) NOT NULL,
    actor varchar(128) NOT NULL,
    evidence_manifest_sha256 char(64) NOT NULL,
    reason varchar(32) NOT NULL,
    trace_id varchar(128),
    created_at timestamptz NOT NULL DEFAULT now()
);

-- A recurring mismatch must be observable without writing an unbounded audit row per read.
CREATE UNIQUE INDEX release_mismatch_observed
    ON app.release_authorization_audit(authorization_id) WHERE reason='DIGEST_MISMATCH';

INSERT INTO app.role_capability(role, capability, updated_by)
    VALUES ('ADMIN','release.authorize','bootstrap') ON CONFLICT DO NOTHING;
