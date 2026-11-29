prefix=agent-platform-s4-489b5a17
docker exec -i "$prefix-pg" psql -XAt -v ON_ERROR_STOP=1 -U agentplat -d s4_e2e <<'SQL'
select now(),r.public_id,r.status,r.stop_reason,r.started_at,r.ended_at,extract(epoch from now()-r.started_at)::int as age_seconds,r.event_seq from engine.run r where r.public_id='r_3645b36da8b34f2ab709755957a8e123';
select c.run_id,c.status,c.error_code,c.created_at,c.ended_at,c.duration_ms,c.invocation_ref from model.call_log c where c.run_id='r_3645b36da8b34f2ab709755957a8e123' or c.run_id=(select id::text from engine.run where public_id='r_3645b36da8b34f2ab709755957a8e123');
select e.seq,e.type,e.created_at from engine.run_event e join engine.run r on r.id=e.run_id where r.public_id='r_3645b36da8b34f2ab709755957a8e123' order by e.seq;
select n.status,n.lease_until,a.status from engine.node_instance n join engine.run r on r.id=n.run_id left join engine.attempt a on a.node_instance_id=n.id where r.public_id='r_3645b36da8b34f2ab709755957a8e123';
select seq,type from engine.session_event where session_id='s_de4fbc17357444b19f82193f7eb0e5da' order by seq;
SQL
