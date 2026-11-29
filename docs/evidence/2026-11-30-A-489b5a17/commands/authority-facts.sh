docker exec -i agent-platform-s4-489b5a17-pg psql -XAt -v ON_ERROR_STOP=1 -U agentplat -d s4_e2e <<'SQL'
select clock_timestamp(),r.status,r.event_seq,a.last_checked_at,a.blocked_reason,a.check_version,a.grant_expires_at,c.ended_at as model_failed_at,a.last_checked_at < a.grant_expires_at as checked_before_expiry from engine.run r join engine.run_authority a on a.run_id=r.id join model.call_log c on c.run_id=r.public_id where r.public_id='r_3645b36da8b34f2ab709755957a8e123';
select principal_id,app_code from engine.chat_session where public_id='s_de4fbc17357444b19f82193f7eb0e5da';
select table_name,column_name from information_schema.columns where table_schema='app' and table_name='platform_user_role' and column_name in ('subject','platform_role','revoked_at','enabled','status','app_scope') order by ordinal_position;
select subject,platform_role from app.platform_user_role where subject='operatorA' order by platform_role;
SQL
