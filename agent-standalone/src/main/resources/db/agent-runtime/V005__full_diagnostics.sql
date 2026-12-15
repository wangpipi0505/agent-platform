CREATE TABLE agent_runtime.diagnostic_scope (
    id integer PRIMARY KEY CHECK (id=1),
    tenant text NOT NULL,
    app text NOT NULL,
    managed boolean NOT NULL DEFAULT false,
    paused boolean NOT NULL DEFAULT false,
    purged_before bigint,
    configuration text,
    policy_digest text,
    CHECK ((configuration IS NULL) = (policy_digest IS NULL))
);

CREATE TABLE agent_runtime.diagnostic_run (
    run_id text PRIMARY KEY,
    release_id text NOT NULL,
    status text NOT NULL,
    recorded_at bigint NOT NULL,
    expires_at bigint NOT NULL,
    bytes integer NOT NULL CHECK (bytes>0),
    payload bytea NOT NULL,
    CHECK (octet_length(payload)=bytes)
);

CREATE INDEX diagnostic_run_recorded
    ON agent_runtime.diagnostic_run (recorded_at DESC,run_id);

CREATE TABLE agent_runtime.diagnostic_export_audit (
    report_id text PRIMARY KEY,
    run_id text NOT NULL,
    operator text NOT NULL,
    profile text NOT NULL,
    policy_id text,
    decision text NOT NULL,
    exported boolean NOT NULL DEFAULT false,
    recorded_at bigint NOT NULL
);
