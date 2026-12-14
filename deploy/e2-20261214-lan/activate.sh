#!/bin/bash
set -euo pipefail
umask 077
base=/home/agent-platform/releases/ap-20261211-r1
bundle=/home/agent-platform/releases/ap-e2-20261214-lan
site=192.168.1.2:15173
workstation=192.168.1.118
gateway=ap26-live-platform-gateway
previous=ap26-live-platform-gateway-before-lan
candidate=ap26-lan-gateway-preflight
edge=ap26-live-lan-console
cd "$bundle"
exec 9>activation.lock
flock -n 9
sha256sum -c SHA256SUMS
test "$(docker inspect -f '{{.State.Running}}' "$gateway")" = true
for container in "$previous" "$candidate" "$edge"; do
    ! docker inspect "$container" >/dev/null 2>&1 || exit 65
done

health() {
    for attempt in {1..40}; do
        if curl --max-time 2 -fsS "http://127.0.0.1:$1/actuator/health" | grep -F '"status":"UP"' >/dev/null; then
            return
        fi
        sleep 1
    done
    return 1
}

start_gateway() {
    docker run -d --name "$1" --network host --restart "$3" \
        --env-file /home/agent-platform/ubatch/ubatch.env \
        -e AGENT_SECURITY_SERVICEID=gateway -e AGENT_BIND_ADDRESS=127.0.0.1 -e SERVER_PORT="$2" \
        -e AGENT_DB_URL=jdbc:postgresql://127.0.0.1:25432/ap_platform_20261211 \
        -e AGENT_SECRET_DIR=/secrets -e AGENT_DEV_LAN_ORIGIN="http://$site" -e AGENT_DEV_LAN_CLIENT="$workstation" \
        -v "$base/live-vault:/secrets" -v "$bundle/platform-gateway.jar:/gateway.jar:ro" \
        eclipse-temurin:21-jre-jammy java -Xmx1280m -XX:ActiveProcessorCount=4 -jar /gateway.jar >/dev/null
}

ready=false
switching=false
cleanup() {
    code=$?
    if [[ $ready == true ]]; then return; fi
    set +e
    if docker inspect "$candidate" >/dev/null 2>&1; then docker stop -t 10 "$candidate" >/dev/null; fi
    if [[ $switching == true ]]; then
        if docker inspect "$edge" >/dev/null 2>&1; then
            docker update --restart=no "$edge" >/dev/null
            docker stop -t 10 "$edge" >/dev/null
        fi
        if docker inspect "$previous" >/dev/null 2>&1; then
            if docker inspect "$gateway" >/dev/null 2>&1; then
                docker update --restart=no "$gateway" >/dev/null
                docker stop -t 15 "$gateway" >/dev/null
                docker rename "$gateway" "$gateway-lan-failed"
            fi
            docker rename "$previous" "$gateway"
        fi
        docker update --restart=unless-stopped "$gateway" >/dev/null
        docker start "$gateway" >/dev/null
        echo '已恢复原网关和原回环入口。' >&2
    fi
    exit "$code"
}
trap cleanup EXIT
trap 'exit 130' INT TERM

docker run --rm --network host -v "$bundle/nginx.conf:/etc/nginx/nginx.conf:ro" nginx:1.27-alpine nginx -t
start_gateway "$candidate" 28080 no
health 28080
# 在本机验证回环仍可签发。测试用的票据直接丢弃，其他来源由前端与网关共同拒绝。
test "$(curl --max-time 8 -sS -o /dev/null -w '%{http_code}' -X POST http://127.0.0.1:28080/auth/dev-token)" = 200
test "$(curl --max-time 8 -sS -o /dev/null -w '%{http_code}' -X POST \
    -H "Host: $site" http://127.0.0.1:28080/auth/dev-token)" = 403
docker stop -t 20 "$candidate" >/dev/null

switching=true
docker update --restart=no "$gateway" >/dev/null
docker stop -t 30 "$gateway" >/dev/null
docker rename "$gateway" "$previous"
start_gateway "$gateway" 18080 unless-stopped
health 18080
curl --max-time 8 -fsS -o /dev/null http://127.0.0.1:15173/console/
docker run -d --name "$edge" --network host --restart unless-stopped \
    -v "$base/site-e2:/usr/share/nginx/html:ro" \
    -v "$bundle/nginx.conf:/etc/nginx/nginx.conf:ro" nginx:1.27-alpine >/dev/null
# 服务器的局域网地址也不在工作站放行名单，所以此探针必须被拒绝。
for attempt in {1..10}; do
    denied=$(curl --max-time 3 -s -o /dev/null -w '%{http_code}' "http://$site/console/" || true)
    [[ $denied != 403 ]] || break
    sleep 1
done
test "$denied" = 403
ready=true
echo '局域网入口已启动，待授权工作站浏览器对账。'
