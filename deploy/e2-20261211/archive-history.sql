\set ON_ERROR_STOP on
BEGIN;
-- 两个分支占用了相同版本号。在停写快照的副本上原封保留两套旧流水，
-- 只把已确认共用的流水带到新基线。缺少的新版 SQL 随后由 Flyway 自身执行。
DO $$
BEGIN
  IF current_database() NOT IN ('ap_upgrade_trial_20261211', 'ap_platform_20261211') THEN
    RAISE EXCEPTION '仅可在本次升级副本执行';
  END IF;
  IF NOT EXISTS (SELECT 1 FROM app.flyway_schema_history WHERE version='111'
      AND checksum=-1351300337 AND script='V111__freeze_candidate_tools.sql' AND success)
    OR NOT EXISTS (SELECT 1 FROM engine.flyway_schema_history WHERE version='226'
      AND checksum=-1210809421 AND script='V226__run_authority_tool_chat.sql' AND success)
    OR EXISTS (SELECT 1 FROM app.flyway_schema_history WHERE NOT success)
    OR EXISTS (SELECT 1 FROM engine.flyway_schema_history WHERE NOT success) THEN
    RAISE EXCEPTION '源库迁移历史不同，本次基线转换不适用';
  END IF;
END $$;
CREATE SCHEMA e2_legacy_app_20261211;
CREATE SCHEMA e2_legacy_engine_20261211;
ALTER TABLE app.flyway_schema_history SET SCHEMA e2_legacy_app_20261211;
ALTER TABLE engine.flyway_schema_history SET SCHEMA e2_legacy_engine_20261211;
CREATE TABLE app.flyway_schema_history (LIKE e2_legacy_app_20261211.flyway_schema_history INCLUDING ALL);
CREATE TABLE engine.flyway_schema_history (LIKE e2_legacy_engine_20261211.flyway_schema_history INCLUDING ALL);
INSERT INTO app.flyway_schema_history SELECT * FROM e2_legacy_app_20261211.flyway_schema_history WHERE version IS DISTINCT FROM '111';
INSERT INTO engine.flyway_schema_history SELECT * FROM e2_legacy_engine_20261211.flyway_schema_history WHERE version IS DISTINCT FROM '226';
COMMIT;
