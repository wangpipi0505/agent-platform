-- A stopped execution grant cannot authorize a new protected run-material revision.
-- Persist the conversation disposition separately and project it on every CHAT surface.
ALTER TABLE engine.chat_turn ADD COLUMN interruption_reason text
    CHECK (interruption_reason IN ('AUTHORITY_DENIED','AUTHORITY_EXPIRED'));

CREATE VIEW engine.chat_turn_state AS
SELECT t.session_id, t.turn_no, t.run_public_id,
       CASE WHEN t.interruption_reason IS NOT NULL THEN 'FAILED' ELSE r.status END AS status
FROM engine.chat_turn t LEFT JOIN engine.run r ON r.public_id = t.run_public_id;

CREATE INDEX chat_turn_uninterrupted_run_idx ON engine.chat_turn(run_public_id)
    WHERE interruption_reason IS NULL AND run_public_id IS NOT NULL;
