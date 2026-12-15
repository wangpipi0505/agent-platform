CREATE TABLE agent_runtime.full_write_approval (
    sequence bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    approval_id text COLLATE "C" NOT NULL UNIQUE CHECK (approval_id ~ '^approval_[0-9a-f]{32}$'),
    task_id text COLLATE "C" NOT NULL REFERENCES agent_runtime.full_task (task_id),
    step_id text COLLATE "C" NOT NULL,
    generation bigint NOT NULL CHECK (generation > 0),
    binding_digest text NOT NULL CHECK (binding_digest ~ '^sha256:[0-9a-f]{64}$'),
    action_digest text NOT NULL CHECK (action_digest ~ '^sha256:[0-9a-f]{64}$'),
    review_view jsonb NOT NULL CHECK (jsonb_typeof(review_view) = 'object'),
    state text NOT NULL CHECK (state IN ('PENDING','APPROVED','DENIED','CONSUMED')),
    reviewer text COLLATE "C",
    reviewer_fingerprint text CHECK (reviewer_fingerprint ~ '^sha256:[0-9a-f]{64}$'),
    reviewed_at timestamptz,
    created_at timestamptz NOT NULL,
    expires_at timestamptz NOT NULL CHECK (expires_at > created_at),
    consumed_at timestamptz,
    UNIQUE (approval_id,task_id,step_id,generation,state),
    CHECK ((state='PENDING') = (reviewer IS NULL)),
    CHECK ((reviewer IS NULL) = (reviewed_at IS NULL)),
    CHECK ((reviewer IS NULL) = (reviewer_fingerprint IS NULL)),
    CHECK (reviewed_at IS NULL OR (reviewed_at >= created_at AND reviewed_at < expires_at)),
    CHECK ((state='CONSUMED') = (consumed_at IS NOT NULL)),
    CHECK (consumed_at IS NULL OR (consumed_at >= reviewed_at AND consumed_at < expires_at))
);

CREATE INDEX full_write_approval_history ON agent_runtime.full_write_approval
    (task_id,step_id,generation,sequence DESC);

CREATE UNIQUE INDEX full_write_approval_open ON agent_runtime.full_write_approval
    (task_id,step_id,generation) WHERE state IN ('PENDING','APPROVED');

ALTER TABLE agent_runtime.full_write_attempt
    ADD COLUMN approval_id text COLLATE "C" NOT NULL UNIQUE,
    ADD COLUMN required_approval_state text GENERATED ALWAYS AS ('CONSUMED'::text) STORED,
    ADD CONSTRAINT full_write_attempt_confirmed FOREIGN KEY
        (approval_id,task_id,step_id,generation,required_approval_state)
        REFERENCES agent_runtime.full_write_approval (approval_id,task_id,step_id,generation,state);
