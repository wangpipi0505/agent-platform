-- Restore the policy snapshot paired with the pre-V131 application binary.
-- Run within a backup-verified maintenance window.
BEGIN;
LOCK TABLE app.capability_page, app.role_capability IN ACCESS EXCLUSIVE MODE;
DO $rollback$
BEGIN
    IF NOT EXISTS (SELECT 1 FROM app.role_page_matrix_backup WHERE revision=131) THEN
        RAISE EXCEPTION 'V131 original policy snapshot is missing.';
    END IF;
END
$rollback$;
DELETE FROM app.capability_page;
INSERT INTO app.capability_page
SELECT restored.*
FROM app.role_page_matrix_backup saved
CROSS JOIN LATERAL jsonb_populate_recordset(NULL::app.capability_page,saved.capability_pages) restored
WHERE saved.revision=131;

DELETE FROM app.role_capability WHERE capability IN ('runtime.operate','integration.manage','platform.admin');
INSERT INTO app.role_capability
SELECT restored.*
FROM app.role_page_matrix_backup saved
CROSS JOIN LATERAL jsonb_populate_recordset(NULL::app.role_capability,saved.new_role_capabilities) restored
WHERE saved.revision=131;

ALTER TABLE app.capability_page DROP COLUMN page_roles;
DROP TABLE app.role_page_matrix_backup;
-- Security denial history is retained across a rollback.
DELETE FROM app.flyway_schema_history WHERE version='131' AND script='V131__role_page_matrix.sql' AND success;
COMMIT;
