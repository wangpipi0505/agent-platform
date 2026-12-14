#!/bin/bash
# 从停写后的 E2 快照生成正式副本。发布失败且入口尚未交付时，恢复原服务及其原库。
set -euo pipefail
umask 077
base=/home/agent-platform/releases/ap-20261211-r1
cd "$base"
[[ ${1:-} == --loopback-approved ]] || { echo '需要已确认的回环访问方式'; exit 64; }
mode=${2:-fresh}
case "$mode" in fresh|resume) ;; *) exit 64;; esac
source_db=agent_platform_dev_v12
new_db=ap_platform_20261211
modules=(authority-service skill-registry model-gateway app-management engine-runtime monitor platform-gateway)
ids=(authority skill model app engine monitor gateway)
sql() {
  docker exec ubatch-pg sh -c 'exec psql -X -v ON_ERROR_STOP=1 -U "$POSTGRES_USER" -d "$1" -Atc "$2"' sh "$1" "$2"
}
sha256sum -c DEPLOY-SHA256SUMS
if [[ $mode == fresh ]]; then
  [[ $(sql postgres "select count(*) from pg_database where datname='$new_db'") == 0 ]]
  for module in "${modules[@]}" admin-console; do
    [[ $(docker inspect -f '{{.State.Running}}' "ubatch-$module") == true ]]
    ! docker inspect "ap26-live-$module" >/dev/null 2>&1 || exit 65
  done
  [[ $(sql "$source_db" "select count(*) from engine.run where status in ('RUNNING','PENDING','QUEUED','STARTED')") == 0 ]]
  test ! -e backup/quiesced.dump
else
  # 服务启动失败后只复用已经完成迁移的副本。只有旧平台仍停写时才能续接。
  for module in "${modules[@]}" admin-console; do
    [[ $(docker inspect -f '{{.State.Running}}' "ubatch-$module") == false ]]
  done
  test -d live-vault
  sha256sum -c backup/quiesced.sha256
  for schema in app engine skill model monitor gateway; do
    grep -q "^$schema validated, applied=" backup/live-migration.log
  done
fi
rollback() {
  trap - ERR
  set +e
  for module in admin-console platform-gateway engine-runtime monitor app-management model-gateway skill-registry authority-service; do
    if docker inspect "ap26-live-$module" >/dev/null 2>&1; then
      docker update --restart=no "ap26-live-$module" >/dev/null
      docker stop -t 30 "ap26-live-$module" >/dev/null
    fi
  done
  for module in "${modules[@]}" admin-console; do docker start "ubatch-$module" > /dev/null; done
  echo '已恢复旧容器，继续使用原数据库。' >&2
  exit 1
}
trap rollback ERR
if [[ $mode == fresh ]]; then
  for module in admin-console platform-gateway engine-runtime monitor app-management model-gateway skill-registry authority-service; do
    docker stop -t 45 "ubatch-$module" > /dev/null
  done
  docker exec ubatch-pg sh -c 'exec pg_dump -Fc -U "$POSTGRES_USER" -d "$1"' sh "$source_db" > backup/quiesced.dump
  docker exec -i ubatch-pg pg_restore -l < backup/quiesced.dump > backup/quiesced.list
  sha256sum backup/quiesced.dump > backup/quiesced.sha256
  cp -a /home/agent-platform/ubatch/secrets live-vault
  chmod 700 live-vault
  docker exec ubatch-pg sh -c 'exec createdb -U "$POSTGRES_USER" "$1"' sh "$new_db"
  docker exec -i ubatch-pg sh -c 'exec pg_restore --exit-on-error -U "$POSTGRES_USER" -d "$1"' sh "$new_db" < backup/quiesced.dump
  bash ops/migrate-copy.sh "$new_db" > backup/live-migration.log 2>&1
fi
python3 ops/check-records.py "$new_db"
for index in "${!modules[@]}"; do
  module=${modules[$index]}
  db_url="jdbc:postgresql://127.0.0.1:25432/$new_db"
  if [[ $mode == resume ]] && docker inspect "ap26-live-$module" >/dev/null 2>&1; then
    docker inspect --format '{{range .Config.Env}}{{println .}}{{end}}' "ap26-live-$module" |
      grep -Fx "AGENT_DB_URL=$db_url" >/dev/null
    [[ $(docker inspect -f '{{.State.Running}}' "ap26-live-$module") == true ]] ||
      docker start "ap26-live-$module" >/dev/null
    continue
  fi
  profile=
  if [[ $module == authority-service ]]; then profile=dev; fi
  docker run -d --name "ap26-live-$module" --network host --restart unless-stopped \
    --env-file /home/agent-platform/ubatch/ubatch.env -e SPRING_PROFILES_ACTIVE="$profile" -e AGENT_SECURITY_SERVICEID="${ids[$index]}" \
    -e AGENT_BIND_ADDRESS=127.0.0.1 -e AGENT_DB_URL="$db_url" \
    -e AGENT_SECRET_DIR=/secrets -v "$base/live-vault:/secrets" -v "$base/jars:/jars:ro" \
    eclipse-temurin:21-jre-jammy java -Xmx1280m -XX:ActiveProcessorCount=4 -jar "/jars/$module-0.1.0-SNAPSHOT.jar" >/dev/null
done
for port in {18080..18086}; do
  path=actuator/health
  if [[ $port == 18086 ]]; then path=.well-known/jwks.json; fi
  for n in {1..90}; do
    if curl -fsS --max-time 3 "http://127.0.0.1:$port/$path" >/dev/null 2>&1; then break; fi
    sleep 1
  done
  curl -fsS --max-time 5 "http://127.0.0.1:$port/$path" >/dev/null
done
if [[ $mode == resume ]] && docker inspect ap26-live-admin-console >/dev/null 2>&1; then
  [[ $(docker inspect -f '{{.State.Running}}' ap26-live-admin-console) == true ]] ||
    docker start ap26-live-admin-console >/dev/null
else
  docker run -d --name ap26-live-admin-console --network host --restart unless-stopped \
    -v "$base/site-e2:/usr/share/nginx/html:ro" -v "$base/ops/nginx-loopback.conf:/etc/nginx/nginx.conf:ro" \
    nginx:1.27-alpine >/dev/null
fi
sleep 2
docker run --rm --network host -v "$base/ops:/ops:ro" node:22-bookworm-slim node /ops/smoke.mjs --check-remote
trap - ERR
echo '正式平台已在回环 15173 就绪。'
