ALTER TABLE engine.run DROP CONSTRAINT run_check;
ALTER TABLE engine.run ADD CONSTRAINT run_check CHECK (
    (trigger_type IN ('CHAT','TASK','PLAN_LOCAL') AND app_version_id IS NOT NULL
        AND debug_snapshot IS NULL AND debug_candidate IS NULL AND eval_candidate IS NULL)
    OR (trigger_type='DEBUG' AND app_version_id IS NULL AND eval_candidate IS NULL
        AND ((debug_snapshot IS NOT NULL)::int + (debug_candidate IS NOT NULL)::int) = 1)
    OR (trigger_type='EVALUATION' AND debug_snapshot IS NULL AND debug_candidate IS NULL
        AND ((app_version_id IS NOT NULL)::int + (eval_candidate IS NOT NULL)::int) = 1)
);
