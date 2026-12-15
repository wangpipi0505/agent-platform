-- Persist the same public session, run and event identifiers returned by the lite runtime.
CREATE TABLE agent_runtime.runtime_session (
    session_id TEXT PRIMARY KEY,
    tenant TEXT NOT NULL,
    app_code TEXT NOT NULL,
    user_key TEXT NOT NULL,
    created_at BIGINT NOT NULL,
    expires_at BIGINT NOT NULL,
    UNIQUE (tenant, app_code, user_key, session_id)
);

CREATE INDEX runtime_session_owner
    ON agent_runtime.runtime_session (tenant, app_code, user_key, created_at DESC, session_id DESC);

CREATE TABLE agent_runtime.runtime_turn (
    run_id TEXT PRIMARY KEY,
    session_id TEXT NOT NULL REFERENCES agent_runtime.runtime_session(session_id) ON DELETE CASCADE,
    turn_no INTEGER NOT NULL,
    request_id TEXT NOT NULL,
    input TEXT NOT NULL,
    status TEXT NOT NULL CHECK (status IN ('RUNNING','SUCCEEDED','FAILED')),
    code TEXT,
    model_id TEXT NOT NULL,
    model_config_digest TEXT NOT NULL,
    release_id TEXT NOT NULL,
    release_content_digest TEXT NOT NULL,
    UNIQUE (session_id, request_id),
    UNIQUE (session_id, turn_no)
);

CREATE TABLE agent_runtime.runtime_event (
    session_id TEXT NOT NULL REFERENCES agent_runtime.runtime_session(session_id) ON DELETE CASCADE,
    seq BIGINT NOT NULL,
    type TEXT NOT NULL,
    occurred_at BIGINT NOT NULL,
    data TEXT NOT NULL,
    PRIMARY KEY (session_id, seq)
);

CREATE TABLE agent_runtime.runtime_task (
    task_id TEXT PRIMARY KEY,
    session_id TEXT NOT NULL UNIQUE REFERENCES agent_runtime.runtime_session(session_id) ON DELETE CASCADE,
    run_id TEXT NOT NULL REFERENCES agent_runtime.runtime_turn(run_id) ON DELETE CASCADE,
    tenant TEXT NOT NULL,
    app_code TEXT NOT NULL,
    user_key TEXT NOT NULL,
    request_id TEXT NOT NULL,
    goal TEXT NOT NULL,
    mode TEXT NOT NULL DEFAULT 'AGENT',
    UNIQUE (tenant, app_code, user_key, request_id)
);

CREATE TABLE agent_runtime.runtime_plan (
    run_id TEXT PRIMARY KEY REFERENCES agent_runtime.runtime_turn(run_id) ON DELETE CASCADE,
    digest TEXT NOT NULL,
    proposal TEXT NOT NULL,
    expires_at BIGINT NOT NULL,
    state TEXT NOT NULL CHECK (state IN ('PENDING','APPROVED','DENIED','EXPIRED','INTERRUPTED'))
);
