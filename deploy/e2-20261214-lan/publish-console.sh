#!/bin/bash
set -euo pipefail
umask 077
base=/home/agent-platform/releases/ap-20261211-r1
bundle=/home/agent-platform/releases/ap-e2-20261214-lan
edge=ap26-live-lan-console
previous=ap26-live-lan-console-before-auto
mode=${1:-console}
case "$mode" in
    console) sums=CONSOLE-SHA256SUMS ;;
    subnet-frontend)
        bundle=/home/agent-platform/releases/ap-e2-20261214-lan-subnet
        previous=ap26-live-lan-console-before-firefox
        sums=FRONTEND-SHA256SUMS
        ;;
    *) exit 64 ;;
esac
cd "$bundle"
exec 9>activation.lock
flock -n 9
sha256sum -c "$sums"
test "$(docker inspect -f '{{.State.Running}}' "$edge")" = true
! docker inspect "$previous" >/dev/null 2>&1 || exit 65

# 两个模式均沿用已发布 SDK。兼容版本同时替换管理台和独立使用端的共享组件。
mkdir "$bundle/site"
cp -a "$base/site-e2/embed" "$base/site-e2/assistant.js" "$bundle/site/"
if [[ $mode == console ]]; then
    mkdir "$bundle/site/console"
    cp -a "$base/site-e2/w" "$bundle/site/"
    tar xzf "$bundle/console.tgz" -C "$bundle/site/console"
else
    tar xzf "$bundle/frontend.tgz" -C "$bundle/site"
fi
test -s "$bundle/site/console/index.html"
test -s "$bundle/site/w/index.html"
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
    status=$(curl --max-time 3 -s -o /dev/null -w '%{http_code}' "http://192.168.1.2:15173/console/" || true)
    expected=403
    if [[ $mode == subnet-frontend ]]; then expected=200; fi
    [[ $status != "$expected" ]] || break
    sleep 1
done
test "$status" = "$expected"
complete=true
