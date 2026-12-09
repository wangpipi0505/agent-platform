\set ON_ERROR_STOP on
-- Run against the isolated candidate database with -v prefix=r58-<run suffix>.
-- Project only fixed test data, never connection endpoints, credential refs or request bodies.
select connection_code, connection_revision, batch_no, status, category, request_id, changes
  from skill.mcp_discovery_receipt
 where tenant_id = 'demo' and connection_code like :'prefix' || '-%'
 order by connection_code, connection_revision, batch_no;

select code, revision, status, batch_no,
       last_test_result->>'protocolVersion' as test_protocol,
       last_test_result->>'category' as test_category
  from skill.mcp_connection
 where tenant_id = 'demo' and code like :'prefix' || '-%'
 order by code;

select v.skill_code, v.version_no, v.status, v.contract->'mcpBinding' as binding,
       f.call_id, f.run_id, f.attempt_id, f.call_kind, f.status as result_status,
       f.result->'mcpBinding' as call_receipt, f.result->'error'->>'code' as error_code
  from skill.skill_version v
  left join skill.execution_fact f on f.tenant_id=v.tenant_id and f.skill_version_id=v.id
 where v.tenant_id='demo' and v.contract->'mcpBinding'->>'connectionCode' like :'prefix' || '-%'
 order by v.skill_code, v.version_no, f.call_id;

select p.profile_id, p.current_rev, p.status, v.protocol, v.operation_allowlist, v.allowed_uses
  from app.connection_profile p
  join app.connection_profile_version v on v.tenant_id=p.tenant_id and v.profile_id=p.profile_id
      and v.profile_rev=p.current_rev
 where p.tenant_id='demo' and p.profile_id like :'prefix' || '-%'
 order by p.profile_id;

select b.binding_id, b.current_rev, b.status, v.environment, v.connection_profile_id, v.connection_profile_rev
  from app.environment_binding b
  join app.environment_binding_revision v on v.tenant_id=b.tenant_id and v.binding_id=b.binding_id
      and v.binding_rev=b.current_rev
 where b.tenant_id='demo' and b.binding_id like :'prefix' || '-%'
 order by b.binding_id;

select profile_id, profile_rev, id, grantee, allowed_uses, revoked_at is not null as revoked
  from app.connection_profile_grant
 where tenant_id='demo' and profile_id like :'prefix' || '-%'
 order by profile_id, profile_rev, id;
