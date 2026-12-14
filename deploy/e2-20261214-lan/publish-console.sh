#!/bin/bash
set -euo pipefail
umask 077
base=/home/agent-platform/releases/ap-20261211-r1
bundle=/home/agent-platform/releases/ap-e2-20261214-lan
edge=ap26-live-lan-console
previous=ap26-live-lan-console-before-auto
cd "$bundle"
exec 9>activation.lock
flock -n 9
sha256sum -c CONSOLE-SHA256SUMS
test "$(docker inspect -f '{{.State.Running}}' "$edge")" = true
! docker inspect "$previous" >/dev/null 2>&1 || exit 65

# 独立使用端和 SDK 沿用正式版产物。只有局域网管理台使用限定来源的自动登录构建。
mkdir -p "$bundle/site/console"
cp -a "$base/site-e2/w" "$base/site-e2/embed" "$base/site-e2/assistant.js" "$bundle/site/"
tar xzf "$bundle/console.tgz" -C "$bundle/site/console"
test -s "$bundle/site/console/index.html"
chmod -R a+rX "$bundle/site"

complete=false
restore() {
    code=$?
    if [[ $complete == true ]]; then return; fi
    set +e
    if docker inspect "$previous" >/dev/null 2>&1; then
        if docker inspect "$edge" >/dev/null 2>&1; then
            docker update --restart=no "$edge" >/dev/null
            docker stop -t 10 "$edge" >/dev/null
            docker rename "$edge" "$edge-auto-failed"
        fi
        docker rename "$previous" "$edge"
    fi
    docker update --restart=unless-stopped "$edge" >/dev/null
    docker start "$edge" >/dev/null
    exit "$code"
}
trap restore EXIT
trap 'exit 130' TERM INT
docker update --restart=no "$edge" >/dev/null
docker stop -t 10 "$edge" >/dev/null
docker rename "$edge" "$previous"
docker run -d --name "$edge" --network host --restart unless-stopped \
    -v "$bundle/site:/usr/share/nginx/html:ro" \
    -v "$bundle/nginx.conf:/etc/nginx/nginx.conf:ro" nginx:1.27-alpine >/dev/null
for attempt in {1..10}; do
    denied=$(curl --max-time 3 -s -o /dev/null -w '%{http_code}' "http://192.168.1.2:15173/console/" || true)
    [[ $denied != 403 ]] || break
    sleep 1
done
test "$denied" = 403
complete=true
