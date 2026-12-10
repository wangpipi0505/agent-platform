-- Shared across gateway instances and restarts. Never persist bearer credentials.
CREATE TABLE gateway.used_integration_ticket (
    fingerprint char(64) PRIMARY KEY,
    expires_at timestamptz NOT NULL
);
CREATE INDEX used_integration_ticket_expiry ON gateway.used_integration_ticket (expires_at);
