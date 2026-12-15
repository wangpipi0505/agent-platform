ALTER TABLE app.platform_user_role DROP CONSTRAINT platform_user_role_platform_role_check;
ALTER TABLE app.platform_user_role ADD CONSTRAINT platform_user_role_platform_role_check
    CHECK (platform_role IN ('ADMIN','BUILDER','OPERATOR','USER','APPROVER'));
ALTER TABLE app.platform_user_role ADD CONSTRAINT platform_document_approver_scope_check
    CHECK (platform_role <> 'APPROVER' OR jsonb_array_length(app_scope)>0);

ALTER TABLE app.platform_role_audit DROP CONSTRAINT platform_role_audit_platform_role_check;
ALTER TABLE app.platform_role_audit ADD CONSTRAINT platform_role_audit_platform_role_check
    CHECK (platform_role IN ('ADMIN','BUILDER','OPERATOR','USER','APPROVER'));

ALTER TABLE app.role_capability DROP CONSTRAINT role_capability_role_check;
ALTER TABLE app.role_capability ADD CONSTRAINT role_capability_role_check
    CHECK (role IN ('ADMIN','BUILDER','OPERATOR','USER','APPROVER'));

ALTER TABLE app.capability_page DROP CONSTRAINT capability_page_page_roles_check;
ALTER TABLE app.capability_page ADD CONSTRAINT capability_page_page_roles_check
    CHECK (page_roles IS NULL OR (
        cardinality(page_roles)>0 AND array_position(page_roles, NULL) IS NULL
        AND page_roles <@ ARRAY['ADMIN','BUILDER','OPERATOR','USER','APPROVER']));

INSERT INTO app.role_capability(role,capability,updated_by) VALUES
    ('APPROVER','agent.view','document-write-approval'),
    ('APPROVER','agent.document.approve','document-write-approval');

UPDATE app.capability_page SET page_roles=array_append(page_roles,'APPROVER')
 WHERE capability='agent.view' AND page_route IN ('/apps','/apps/:code/:tabMatch(.*)*')
   AND page_roles IS NOT NULL AND NOT ('APPROVER'=ANY(page_roles));
INSERT INTO app.capability_page(capability,page_route,page_roles,updated_by)
 VALUES ('agent.document.approve','/approvals',ARRAY['APPROVER'],'document-write-approval');
