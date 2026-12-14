#!/bin/bash
set -euo pipefail
umask 077
base=/home/agent-platform/releases/ap-20261211-r1
previous_release=/home/agent-platform/releases/ap-e2-20261214-lan
bundle=/home/agent-platform/releases/ap-e2-20261214-lan-subnet
address=192.168.1.2:15173
subnet=192.168.1.0/24
gateway=ap26-live-platform-gateway
edge=ap26-live-lan-console
stage=ap26-lan-subnet-gateway-preflight
cd "$bundle"
exec 9>activation.lock
flock -n 9
sha256sum -c SHA256SUMS
grep -Fx 'tag=platform-e2-20261214-r2' "$previous_release/VERSION" >/dev/null
ip -4 route show dev eno2 | grep -F "$subnet proto kernel scope link src 192.168.1.2" >/dev/null
test -s "$previous_release/site/console/index.html"
for container in "$gateway" "$edge"; do
    test "$(docker inspect -f '{{.State.Running}}' "$container")" = true
    ! docker inspect "$container-before-subnet" >/dev/null 2>&1 || exit 65
done
! docker inspect "$stage" >/dev/null 2>&1 || exit 65

# 复用现有入口的路由、静态资源和浏览器登录方式，只替换来源范围。
test "$(grep -c '^[[:space:]]*192\.168\.1\.118 1;$' nginx-single-client.conf)" = 1
sed 's/192\.168\.1\.118 1;/192.168.1.0\/24 1;/' nginx-single-client.conf > nginx.conf
grep -F "        $subnet 1;" nginx.conf >/dev/null
docker run --rm --network host -v "$bundle/nginx.conf:/etc/nginx/nginx.conf:ro" nginx:1.27-alpine nginx -t

start_gateway() {
    docker run -d --name "$1" --network host --restart "$3" \
        --env-file /home/agent-platform/ubatch/ubatch.env \
        -e AGENT_SECURITY_SERVICEID=gateway -e AGENT_BIND_ADDRESS=127.0.0.1 -e SERVER_PORT="$2" \
        -e AGENT_DB_URL=jdbc:postgresql://127.0.0.1:25432/ap_platform_20261211 \
        -e AGENT_SECRET_DIR=/secrets -e AGENT_DEV_LAN_ORIGIN="http://$address" -e AGENT_DEV_LAN_CLIENT="$subnet" \
        -v "$base/live-vault:/secrets" -v "$bundle/platform-gateway.jar:/gateway.jar:ro" \
        eclipse-temurin:21-jre-jammy java -Xmx1280m -XX:ActiveProcessorCount=4 -jar /gateway.jar >/dev/null
}

wait_status() {
    local expected=$1 url=$2
    for attempt in {1..45}; do
        if [[ $(curl --max-time 2 -s -o /dev/null -w '%{http_code}' "$url" || true) == "$expected" ]]; then return; fi
        sleep 1
    done
    return 1
}

dev_status() {
    curl --max-time 6 -sS -o /dev/null -w '%{http_code}' -X POST \
        -H "Host: $address" -H "Origin: http://$address" -H "X-Agent-E2-Client: $2" \
        "http://127.0.0.1:$1/auth/dev-token"
}

ready=false
stage_created=false
gateway_touched=false
edge_touched=false
restore_container() {
    local container=$1
    if docker inspect "$container-before-subnet" >/dev/null 2>&1; then
        if docker inspect "$container" >/dev/null 2>&1; then
            docker update --restart=no "$container" >/dev/null
            docker stop -t 15 "$container" >/dev/null
            docker rename "$container" "$container-subnet-failed"
        fi
        docker rename "$container-before-subnet" "$container"
    fi
    docker update --restart=unless-stopped "$container" >/dev/null
    docker start "$container" >/dev/null
}

restore() {
    local code=$?
    [[ $ready != true ]] || return 0
    set +e
    if [[ $stage_created == true ]]; then docker stop -t 12 "$stage" >/dev/null; fi
    if [[ $gateway_touched == true ]]; then restore_container "$gateway"; fi
    if [[ $edge_touched == true ]]; then restore_container "$edge"; fi
    exit "$code"
}
trap restore EXIT
trap 'exit 130' TERM INT

stage_created=true
start_gateway "$stage" 28080 no
wait_status 200 http://127.0.0.1:28080/actuator/health
test "$(dev_status 28080 192.168.1.2)" = 200
test "$(dev_status 28080 192.168.1.118)" = 200
test "$(dev_status 28080 192.168.2.118)" = 403
docker stop -t 15 "$stage" >/dev/null
stage_created=false

for container in "$gateway" "$edge"; do
    if [[ $container == "$gateway" ]]; then gateway_touched=true; else edge_touched=true; fi
    docker update --restart=no "$container" >/dev/null
    docker stop -t 20 "$container" >/dev/null
    docker rename "$container" "$container-before-subnet"
done
start_gateway "$gateway" 18080 unless-stopped
wait_status 200 http://127.0.0.1:18080/actuator/health
docker run -d --name "$edge" --network host --restart unless-stopped \
    -v "$previous_release/site:/usr/share/nginx/html:ro" \
    -v "$bundle/nginx.conf:/etc/nginx/nginx.conf:ro" nginx:1.27-alpine >/dev/null
wait_status 200 "http://$address/console/"
wait_status 200 http://127.0.0.1:15173/console/
ready=true
echo 'E2 同网段入口和回环入口均已就绪。'
