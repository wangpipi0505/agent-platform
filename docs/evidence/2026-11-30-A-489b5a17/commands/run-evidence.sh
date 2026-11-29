docker exec -i agent-platform-s4-489b5a17-pg psql -XAt -v ON_ERROR_STOP=1 -U agentplat -d s4_e2e <<'SQL'
select now(),r.public_id,r.status,r.stop_reason,r.dispatch_generation,r.dispatch_until,r.dispatch_next_at,a.blocked_reason,a.retry_not_before,a.grant_expires_at,a.check_version from engine.run r join engine.run_authority a on a.run_id=r.id where r.public_id='r_3645b36da8b34f2ab709755957a8e123';
select m.status,m.sdk_attempts,m.created_at,m.updated_at from engine.model_invocation m join engine.run r on r.id=m.run_id where r.public_id='r_3645b36da8b34f2ab709755957a8e123';
select t.session_id,t.turn_no,r.status,c.status,c.error_code,count(*) over(partition by r.id) as calls from engine.chat_turn t join engine.run r on t.run_public_id=r.public_id left join model.call_log c on c.run_id=r.public_id where t.session_id='s_de4fbc17357444b19f82193f7eb0e5da';
select c.run_id,p.code,e.model_name,c.status,c.prompt_tokens,c.completion_tokens,c.total_tokens from model.call_log c join model.provider p on p.id=c.provider_id join model.entry e on e.id=c.model_entry_id order by c.id;
SQL
docker exec -i agent-platform-pg psql -XAt -v ON_ERROR_STOP=1 -U agentplat -d agent_platform <<'SQL'
select c.run_id,e.model_name,c.status,c.prompt_tokens,c.completion_tokens,c.total_tokens,r.output->'usage' from model.call_log c join model.entry e on e.id=c.model_entry_id join engine.run r on r.public_id=c.run_id where c.run_id='r_51c5f4a8c49a4e95a61a507fa2fe980b';
SQL
