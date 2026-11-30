-- Before first real use, with services stopped and an isolated backup verified.
-- Prefer restoring the pre-upgrade database if any authorization has been used.
BEGIN;
DO $rollback$
BEGIN
    IF EXISTS (SELECT 1 FROM app.release_authorization) THEN
        RAISE EXCEPTION 'V130 contains decision history. Use a verified backup restore.';
    END IF;
END
$rollback$;
DROP TABLE app.release_authorization_audit;
DROP TABLE app.release_authorization;
DELETE FROM app.role_capability
    WHERE role='ADMIN' AND capability='release.authorize' AND updated_by='bootstrap';
DELETE FROM app.flyway_schema_history
    WHERE version='130' AND script='V130__release_authorization.sql' AND success;
COMMIT;
