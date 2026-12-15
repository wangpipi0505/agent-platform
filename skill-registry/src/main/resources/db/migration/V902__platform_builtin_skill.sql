-- Existing deployments may already have applied the V901 demo migration.
CREATE TABLE skill.platform_builtin_skill_pilot (
    singleton smallint PRIMARY KEY CHECK (singleton = 1),
    tenant_id varchar(128) NOT NULL,
    app_code varchar(64) NOT NULL,
    reason varchar(512) NOT NULL,
    created_by varchar(128) NOT NULL,
    created_at timestamptz NOT NULL DEFAULT statement_timestamp(),
    UNIQUE (tenant_id, app_code)
);

CREATE TABLE skill.platform_builtin_skill (
    tenant_id varchar(128) NOT NULL,
    app_code varchar(64) NOT NULL,
    skill_code varchar(64) NOT NULL,
    skill_version integer NOT NULL CHECK (skill_version > 0),
    enabled boolean NOT NULL DEFAULT true,
    display_order integer NOT NULL CHECK (display_order BETWEEN 0 AND 10000),
    revision bigint NOT NULL CHECK (revision > 0),
    reason varchar(512) NOT NULL,
    updated_by varchar(128) NOT NULL,
    updated_at timestamptz NOT NULL DEFAULT statement_timestamp(),
    emergency_reason varchar(512),
    emergency_by varchar(128),
    emergency_at timestamptz,
    PRIMARY KEY (tenant_id, app_code, skill_code),
    FOREIGN KEY (tenant_id, app_code) REFERENCES skill.platform_builtin_skill_pilot(tenant_id, app_code),
    FOREIGN KEY (tenant_id, skill_code, skill_version) REFERENCES skill.skill_version(tenant_id, skill_code, version_no),
    CHECK ((emergency_reason IS NULL) = (emergency_by IS NULL)
       AND (emergency_reason IS NULL) = (emergency_at IS NULL)
       AND (enabled OR emergency_reason IS NOT NULL))
);

CREATE TABLE skill.platform_builtin_skill_audit (
    tenant_id varchar(128) NOT NULL,
    app_code varchar(64) NOT NULL,
    request_id varchar(128) NOT NULL,
    skill_code varchar(64),
    action varchar(16) NOT NULL CHECK (action IN ('ENROLL', 'REPLACE', 'ENABLE', 'DISABLE')),
    request_sha256 char(64) NOT NULL,
    actor_id varchar(128) NOT NULL,
    reason varchar(512) NOT NULL,
    before_state jsonb,
    after_state jsonb NOT NULL,
    recorded_at timestamptz NOT NULL DEFAULT statement_timestamp(),
    PRIMARY KEY (tenant_id, app_code, request_id),
    FOREIGN KEY (tenant_id, app_code) REFERENCES skill.platform_builtin_skill_pilot(tenant_id, app_code),
    CHECK ((action = 'ENROLL') = (skill_code IS NULL))
);
