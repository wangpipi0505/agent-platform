-- A local condition reads only committed facts of its confirmed plan. External run workers
-- claim their established trigger types, so this run can only be advanced by the plan dispatcher.
ALTER TABLE engine.run DROP CONSTRAINT run_trigger_type_check, DROP CONSTRAINT run_check;
ALTER TABLE engine.run ADD CONSTRAINT run_trigger_type_check
    CHECK (trigger_type IN ('CHAT','TASK','DEBUG','EVALUATION','PLAN_LOCAL')),
    ADD CONSTRAINT run_check CHECK (
        (trigger_type IN ('CHAT','TASK','PLAN_LOCAL') AND app_version_id IS NOT NULL
            AND debug_snapshot IS NULL AND eval_candidate IS NULL)
        OR (trigger_type='DEBUG' AND app_version_id IS NULL AND debug_snapshot IS NOT NULL AND eval_candidate IS NULL)
        OR (trigger_type='EVALUATION' AND ((app_version_id IS NOT NULL)::int+(eval_candidate IS NOT NULL)::int)=1
            AND debug_snapshot IS NULL));
