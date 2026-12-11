#!/bin/bash
# 隔离副本只在独立容器网络内启动，历史调度器不能联系 E2 的外部工具或模型。
set -euo pipefail
umask 077
base=/home/agent-platform/releases/ap-20261211-r1
cd "$base"
sha256sum -c DEPLOY-SHA256SUMS
if [[ ! -d stage ]]; then
  mkdir -m 700 stage
  cp -a /home/agent-platform/ubatch/secrets stage/vault
  chmod 700 stage/vault
  dbpass=$(openssl rand -hex 32)
  cachepass=$(openssl rand -hex 32)
  printf 'POSTGRES_PASSWORD=%s\n' "$dbpass" > stage/pg.env
  printf 'AGENT_DB_PASSWORD=%s\nAGENT_REDIS_PASSWORD=%s\n' "$dbpass" "$cachepass" > stage/client.env
  printf 'bind 127.0.0.1\nport 26379\nrequirepass %s\n' "$cachepass" > stage/redis.conf
fi
docker network inspect ap26-stage >/dev/null 2>&1 || docker network create --internal ap26-stage > /dev/null
test "$(docker network inspect -f '{{.Internal}}' ap26-stage)" = true
docker run -d --name ap26-stage-pg --network ap26-stage --env-file stage/pg.env \
  -v "$base/stage/pgdata:/var/lib/postgresql/data" \
  -e POSTGRES_DB=ap26_stage -e POSTGRES_USER=agent_v12 postgres:16 > /dev/null
for n in {1..40}; do docker exec ap26-stage-pg pg_isready -U agent_v12 -d ap26_stage > /dev/null && break; sleep 1; done
docker exec ubatch-pg sh -c 'exec pg_dump -Fc -U "$POSTGRES_USER" -d ap_upgrade_trial_20261211' | \
  docker exec -i ap26-stage-pg pg_restore --exit-on-error --no-owner --no-privileges -U agent_v12 -d ap26_stage
net=container:ap26-stage-pg
docker run -d --name ap26-stage-redis --network "$net" -v "$base/stage/redis.conf:/tmp/input.conf:ro" redis:7-alpine \
  sh -ec 'cp /tmp/input.conf /data/stage.conf; chown redis:redis /data/stage.conf; exec docker-entrypoint.sh redis-server /data/stage.conf' > /dev/null
for pair in authority-service:authority skill-registry:skill model-gateway:model app-management:app engine-runtime:engine monitor:monitor platform-gateway:gateway; do
  module=${pair%:*}
  sid=${pair#*:}
  profile=()
  # 本隔离网络使用既有 E2 开发身份，不连接外部身份目录。
  if [[ $sid == authority ]]; then profile=(-e SPRING_PROFILES_ACTIVE=dev); fi
  docker run -d --name "ap26-stage-$module" --network "$net" \
    "${profile[@]}" \
    --env-file /home/agent-platform/ubatch/ubatch.env --env-file stage/client.env -e AGENT_SECURITY_SERVICEID="$sid" \
    -e AGENT_DB_URL=jdbc:postgresql://127.0.0.1:5432/ap26_stage -e AGENT_SECRET_DIR=/secrets \
    -e AGENT_BIND_ADDRESS=127.0.0.1 -v "$base/stage/vault:/secrets" -v "$base/jars:/jars:ro" \
    eclipse-temurin:21-jre-jammy java -Xmx640m -XX:ActiveProcessorCount=3 -jar "/jars/$module-0.1.0-SNAPSHOT.jar" > /dev/null
done
docker run -d --name ap26-stage-web --network "$net" -v "$base/site-e2:/usr/share/nginx/html:ro" \
  -v "$base/ops/nginx-loopback.conf:/etc/nginx/nginx.conf:ro" nginx:1.27-alpine > /dev/null
