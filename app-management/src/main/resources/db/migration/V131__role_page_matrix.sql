ALTER TABLE app.capability_page ADD COLUMN IF NOT EXISTS page_roles text[]
    CHECK (page_roles IS NULL OR (
        cardinality(page_roles)>0
        AND array_position(page_roles, NULL) IS NULL
        AND page_roles <@ ARRAY['ADMIN','BUILDER','OPERATOR','USER']
    ));

-- Snapshot the live policy, including custom/disabled rows. A replay must keep the original snapshot.
CREATE TABLE IF NOT EXISTS app.role_page_matrix_backup (
    revision integer PRIMARY KEY CHECK (revision=131),
    capability_pages jsonb NOT NULL,
    new_role_capabilities jsonb NOT NULL
);
INSERT INTO app.role_page_matrix_backup(revision,capability_pages,new_role_capabilities)
SELECT 131,
       (SELECT coalesce(jsonb_agg(to_jsonb(p)), '[]'::jsonb) FROM app.capability_page p),
       (SELECT coalesce(jsonb_agg(to_jsonb(r)), '[]'::jsonb) FROM app.role_capability r
        WHERE capability IN ('runtime.operate','integration.manage','platform.admin'))
ON CONFLICT (revision) DO NOTHING;

INSERT INTO app.role_capability(role,capability,updated_by) VALUES
    ('ADMIN','runtime.operate','R-56'), ('BUILDER','runtime.operate','R-56'), ('OPERATOR','runtime.operate','R-56'),
    ('ADMIN','integration.manage','R-56'), ('BUILDER','integration.manage','R-56'),
    ('ADMIN','platform.admin','R-56'), ('OPERATOR','platform.admin','R-56')
ON CONFLICT (role,capability) DO NOTHING;

WITH matrix(capability,page_route,page_roles) AS (
    VALUES
        ('agent.view','/apps',ARRAY['ADMIN','BUILDER']),
        ('agent.view','/apps/:code/:tabMatch(.*)*',ARRAY['ADMIN','BUILDER']),
        ('agent.view','/apps/:code/records/:runId',ARRAY['ADMIN','BUILDER']),
        ('runtime.operate','/operations',ARRAY['ADMIN','OPERATOR']),
        ('runtime.operate','/services',ARRAY['ADMIN','OPERATOR']),
        ('runtime.operate','/tasks',ARRAY['ADMIN','OPERATOR']),
        ('runtime.operate','/runs',ARRAY['ADMIN','BUILDER','OPERATOR']),
        ('runtime.operate','/runs/:runId',ARRAY['ADMIN','BUILDER','OPERATOR']),
        ('runtime.operate','/plans/:planId',ARRAY['ADMIN','BUILDER','OPERATOR']),
        ('runtime.operate','/sessions/:sessionId',ARRAY['ADMIN','BUILDER','OPERATOR']),
        ('runtime.operate','/approvals',ARRAY['ADMIN','BUILDER','OPERATOR']),
        ('skill.manage','/skills',ARRAY['ADMIN','BUILDER']),
        ('skill.manage','/skills/:code',ARRAY['ADMIN','BUILDER']),
        ('agent.build','/model/prompt-templates',ARRAY['ADMIN','BUILDER']),
        ('agent.build','/assets/rules',ARRAY['ADMIN','BUILDER']),
        ('agent.build','/integration/semantic-bindings',ARRAY['ADMIN','BUILDER']),
        ('agent.build','/evaluations',ARRAY['ADMIN','BUILDER']),
        ('integration.manage','/integration/console',ARRAY['ADMIN','BUILDER']),
        ('integration.manage','/assets/memories',ARRAY['ADMIN']),
        ('plugin.manage','/assets/plugins',ARRAY['ADMIN']),
        ('plugin.manage','/assets/mcp',ARRAY['ADMIN']),
        ('platform.admin','/capability-packages',ARRAY['ADMIN']),
        ('platform.admin','/onboarding/templates',ARRAY['ADMIN']),
        ('platform.admin','/system',ARRAY['ADMIN']),
        ('platform.admin','/statistics',ARRAY['ADMIN','OPERATOR']),
        ('model.manage','/model/management',ARRAY['ADMIN']),
        ('auth.grant','/platform/authorizations',ARRAY['ADMIN']),
        ('audit.read','/audit',ARRAY['ADMIN','OPERATOR'])
), removed AS (
    DELETE FROM app.capability_page p
    WHERE NOT EXISTS (SELECT 1 FROM matrix m WHERE (m.capability,m.page_route)=(p.capability,p.page_route))
)
INSERT INTO app.capability_page(capability,page_route,page_roles,updated_by)
SELECT capability,page_route,page_roles,'R-56' FROM matrix
ON CONFLICT (capability,page_route) DO UPDATE
   SET page_roles=excluded.page_roles, updated_by=excluded.updated_by, updated_at=now()
 WHERE capability_page.page_roles IS DISTINCT FROM excluded.page_roles;

CREATE TABLE IF NOT EXISTS app.platform_access_denial (
    id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    tenant_id varchar(128) NOT NULL,
    principal_id varchar(128) NOT NULL,
    capability varchar(64) NOT NULL,
    method varchar(8) NOT NULL,
    route_template varchar(256) NOT NULL,
    trace_id varchar(128),
    outcome varchar(16) NOT NULL DEFAULT 'DENIED' CHECK (outcome='DENIED'),
    occurred_at timestamptz NOT NULL DEFAULT now()
);
CREATE OR REPLACE TRIGGER platform_access_denial_append_only
 BEFORE UPDATE OR DELETE ON app.platform_access_denial
 FOR EACH ROW EXECUTE FUNCTION app.reject_platform_role_audit_mutation();
