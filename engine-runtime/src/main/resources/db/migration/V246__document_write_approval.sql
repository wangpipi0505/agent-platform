-- The reviewer records a decision here. Only the retained run worker applies it to the run and call.
CREATE TABLE engine.document_write_approval (
    call_id bigint PRIMARY KEY REFERENCES engine.tool_call(id) ON DELETE CASCADE,
    run_id bigint NOT NULL REFERENCES engine.run(id) ON DELETE CASCADE,
    node_id bigint NOT NULL UNIQUE REFERENCES engine.node_instance(id) ON DELETE CASCADE,
    waiting_attempt_id bigint NOT NULL REFERENCES engine.attempt(id) ON DELETE CASCADE,
    snapshot_sha256 text NOT NULL CHECK (snapshot_sha256 ~ '^[0-9a-f]{64}$'),
    expires_at timestamptz NOT NULL,
    decision text CHECK (decision IN ('APPROVED', 'REJECTED')),
    reviewed_by text,
    reviewed_at timestamptz,
    request_id varchar(128),
    reviewer_decision_id text,
    consumed_at timestamptz,
    CHECK ((decision IS NULL AND reviewed_by IS NULL AND reviewed_at IS NULL
            AND request_id IS NULL AND reviewer_decision_id IS NULL)
        OR (decision IS NOT NULL AND reviewed_by IS NOT NULL AND reviewed_at IS NOT NULL
            AND request_id IS NOT NULL AND reviewer_decision_id IS NOT NULL
            AND reviewed_at < expires_at))
);

CREATE INDEX document_write_approval_pending_run_idx
    ON engine.document_write_approval (run_id, expires_at) WHERE consumed_at IS NULL;
