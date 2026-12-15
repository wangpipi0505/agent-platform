CREATE TABLE agent_runtime.full_task (
    task_id text COLLATE "C" PRIMARY KEY CHECK (task_id ~ '^task-[0-9a-f]{20}$'),
    release_id text COLLATE "C" NOT NULL CHECK (release_id ~ '^sha256:[0-9a-f]{64}$'),
    user_key text COLLATE "C" NOT NULL,
    request_id text COLLATE "C" NOT NULL,
    input_digest text NOT NULL CHECK (input_digest ~ '^sha256:[0-9a-f]{64}$'),
    task_input jsonb NOT NULL CHECK (jsonb_typeof(task_input) = 'object'),
    state text NOT NULL DEFAULT 'QUEUED'
        CHECK (state IN ('QUEUED', 'RUNNING', 'AWAITING_AUTHORIZATION', 'AWAITING_RECONCILIATION', 'SUCCEEDED', 'FAILED')),
    owner text COLLATE "C",
    generation bigint NOT NULL DEFAULT 0 CHECK (generation >= 0),
    lease_until timestamptz,
    result jsonb,
    failure_code text,
    created_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    updated_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    UNIQUE (release_id, user_key, request_id),
    CHECK ((owner IS NULL) = (lease_until IS NULL)),
    CHECK ((state = 'RUNNING') = (owner IS NOT NULL)),
    CHECK ((state = 'SUCCEEDED') = (result IS NOT NULL)),
    CHECK ((state = 'FAILED') = (failure_code IS NOT NULL))
);

CREATE INDEX full_task_claim
ON agent_runtime.full_task (release_id, created_at, task_id)
WHERE state IN ('QUEUED', 'RUNNING');

CREATE TABLE agent_runtime.full_task_step (
    task_id text COLLATE "C" NOT NULL REFERENCES agent_runtime.full_task (task_id),
    step_id text COLLATE "C" NOT NULL,
    input_digest text NOT NULL CHECK (input_digest ~ '^sha256:[0-9a-f]{64}$'),
    kind text NOT NULL CHECK (kind IN ('READ', 'WRITE')),
    action_digest text CHECK (action_digest ~ '^sha256:[0-9a-f]{64}$'),
    result jsonb,
    completed_at timestamptz,
    PRIMARY KEY (task_id, step_id),
    CHECK ((kind = 'WRITE') = (action_digest IS NOT NULL)),
    CHECK ((result IS NULL) = (completed_at IS NULL)),
    CHECK (kind = 'WRITE' OR result IS NOT NULL)
);

CREATE TABLE agent_runtime.full_write_attempt (
    sequence bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    dispatch_key text COLLATE "C" NOT NULL UNIQUE CHECK (dispatch_key ~ '^full-write-[0-9a-f]{32}$'),
    task_id text COLLATE "C" NOT NULL,
    step_id text COLLATE "C" NOT NULL,
    generation bigint NOT NULL CHECK (generation > 0),
    tool text COLLATE "C" NOT NULL,
    tool_version text COLLATE "C" NOT NULL,
    intent_id text COLLATE "C",
    intent_expires_at timestamptz,
    state text NOT NULL CHECK (state IN ('DISPATCHED', 'UNKNOWN', 'APPLIED', 'NOT_APPLIED')),
    created_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    dispatch_authorized_at timestamptz,
    settled_at timestamptz,
    operator_id text COLLATE "C",
    evidence_digest text CHECK (evidence_digest ~ '^sha256:[0-9a-f]{64}$'),
    FOREIGN KEY (task_id, step_id) REFERENCES agent_runtime.full_task_step (task_id, step_id),
    CHECK ((intent_id IS NULL) = (intent_expires_at IS NULL)),
    CHECK ((state IN ('APPLIED', 'NOT_APPLIED')) = (settled_at IS NOT NULL)),
    CHECK ((operator_id IS NULL) = (evidence_digest IS NULL)),
    CHECK (state <> 'NOT_APPLIED' OR operator_id IS NOT NULL)
);

CREATE UNIQUE INDEX full_write_step_in_flight
ON agent_runtime.full_write_attempt (task_id, step_id) WHERE state IN ('DISPATCHED', 'UNKNOWN');

CREATE UNIQUE INDEX full_write_intent_in_flight
ON agent_runtime.full_write_attempt (tool, intent_id) WHERE intent_id IS NOT NULL AND state IN ('DISPATCHED', 'UNKNOWN');

CREATE INDEX full_write_intent_history ON agent_runtime.full_write_attempt (tool, intent_id, sequence DESC);
