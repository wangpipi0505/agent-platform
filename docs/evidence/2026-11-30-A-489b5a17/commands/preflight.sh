cd /home/agent-platform
date -Is
df -h .
for s in gateway app engine skill model monitor authority frontend; do
  docker inspect -f '{{.Name}} {{.Config.Image}} {{.State.Health.Status}}' "agent-platform-$s"
done
for p in 18180 18181 18182 18183 18184 18185; do
 curl -fsS --max-time 6 "http://127.0.0.1:$p/actuator/health" | python3 -c 'import json,sys;print(sys.argv[1],json.load(sys.stdin)["status"])' "$p"
done
for route in 18091/healthz 19070/actuator/health 19070/ 18990/v1/models; do
 curl -sS -m 5 -o /dev/null -w "$route HTTP %{http_code}\n" "http://127.0.0.1:$route" || true
done
curl -fsS -m 6 'http://127.0.0.1:18092/api/v1/targets?state=active' | python3 -c 'import json,sys; a=json.load(sys.stdin)["data"]["activeTargets"]; print([(x["labels"]["job"],x["health"]) for x in a]); print("up",sum(x["health"]=="up" for x in a),"total",len(a))'
for s in app engine skill model monitor; do
 docker exec agent-platform-pg psql -XAt -U agentplat -d agent_platform -v ON_ERROR_STOP=1 -c "select '$s',max(version::int) filter(where version::int<900),max(version::int),bool_and(success) from $s.flyway_schema_history where version ~ '^[0-9]+$'"
done
docker exec -i agent-platform-pg psql -XAt -U agentplat -d agent_platform -v ON_ERROR_STOP=1 <<'SQL'
select p.app_code,p.status,c.id,c.status,c.role_mapping from app.integration_profile p left join app.integration_credential c on c.tenant_id=p.tenant_id and c.app_code=p.app_code where p.app_code in ('satellite-planning-assistant','r22e2-real-v2','user-governance-assistant') order by 1,3;
select p.code,e.model_name,c.status,c.prompt_tokens,c.completion_tokens,c.total_tokens from model.call_log c join model.provider p on p.id=c.provider_id join model.entry e on e.id=c.model_entry_id where c.total_tokens is not null order by c.id desc limit 1;
SQL
for f in r23-sgv/space-target-visible.jar r23-sgv/orekit-data; do stat -c '%n %F' "$f"; done
python3 -c 'import socket; s=socket.socket(); print("sgv port 8080 connect_ex",s.connect_ex(("127.0.0.1",8080))); s.close()'
docker ps --filter name=^/e1- --format '{{.Names}} {{.Status}}'
docker ps -a --filter name=^/agent-platform-s4-489b5a17 --format '{{.Names}}'
sha256sum r22-candidates/cand-20261127-489b5a17/r51-suite/{run-iam.mjs,provision-iam.py}
