ALTER TABLE app.app_draft ADD COLUMN plan_import_source jsonb
    CHECK (plan_import_source IS NULL OR jsonb_typeof(plan_import_source) = 'object');

CREATE TABLE app.plan_import_receipt (
    tenant_id varchar(128) NOT NULL,
    principal_id varchar(128) NOT NULL,
    operation varchar(32) NOT NULL CHECK (operation = 'plan-import'),
    request_id varchar(128) NOT NULL,
    request_digest char(64) NOT NULL CHECK (request_digest ~ '^[0-9a-f]{64}$'),
    app_code varchar(64) NOT NULL,
    source_plan_id varchar(128) NOT NULL,
    source_revision integer NOT NULL CHECK (source_revision > 0),
    source_digest char(64) NOT NULL CHECK (source_digest ~ '^[0-9a-f]{64}$'),
    base_draft_rev bigint NOT NULL CHECK (base_draft_rev > 0),
    result_draft_rev bigint NOT NULL CHECK (result_draft_rev = base_draft_rev + 1),
    receipt jsonb NOT NULL CHECK (jsonb_typeof(receipt) = 'object'),
    created_at timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (tenant_id, principal_id, operation, request_id),
    FOREIGN KEY (tenant_id, app_code) REFERENCES app.app_draft(tenant_id, app_code) ON DELETE CASCADE
);

CREATE INDEX plan_import_receipt_draft_revision_idx
    ON app.plan_import_receipt(tenant_id, app_code, result_draft_rev);
