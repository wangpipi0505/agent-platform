#!/bin/sh
set -eu

usage() {
    printf '%s\n' 'Usage: check-full-cutover.sh --host HOST --port PORT --database DATABASE --user ROLE' \
        '  --tenant TENANT --app-code APP --release-id DIGEST --archive-sha256 DIGEST' \
        '  --sslmode disable|verify-full [--wait-seconds SECONDS]' >&2
    exit 64
}

host= port= database= username= tenant= app= release= archive= sslmode=
wait_seconds=0
while [ "$#" -gt 0 ]; do
    [ "$#" -ge 2 ] && [ -n "$2" ] || usage
    case "$1" in
        --host) host=$2 ;;
        --port) port=$2 ;;
        --database) database=$2 ;;
        --user) username=$2 ;;
        --tenant) tenant=$2 ;;
        --app-code) app=$2 ;;
        --release-id) release=$2 ;;
        --archive-sha256) archive=$2 ;;
        --sslmode) sslmode=$2 ;;
        --wait-seconds) wait_seconds=$2 ;;
        *) usage ;;
    esac
    shift 2
done

[ -n "$host" ] && [ -n "$database" ] && [ -n "$username" ] && [ -n "$tenant" ] && [ -n "$app" ] || usage
case "$host" in *[!a-zA-Z0-9.:-]*) usage ;; esac
case "$database" in *[!a-zA-Z0-9_]*) usage ;; esac
case "$port" in ''|0|0*|*[!0-9]*) usage ;; esac
case "$wait_seconds" in 0) ;; ''|0*|*[!0-9]*) usage ;; esac
[ "${#port}" -le 5 ] && [ "$port" -le 65535 ] || usage
[ "${#wait_seconds}" -le 3 ] && [ "$wait_seconds" -le 900 ] || usage
for digest in "$release" "$archive"; do
    case "$digest" in sha256:*) hex=${digest#sha256:} ;; *) usage ;; esac
    [ "${#hex}" -eq 64 ] || usage
    case "$hex" in *[!0-9a-f]*) usage ;; esac
done

case "$sslmode" in
    verify-full) ;;
    disable) case "$host" in 127.0.0.1|::1) ;; *) usage ;; esac ;;
    *) usage ;;
esac

# Use the deployment's explicit target even when the administrator has other libpq defaults.
unset PGHOSTADDR PGSERVICE PGSERVICEFILE PGOPTIONS
PGSSLMODE=$sslmode
PGCONNECT_TIMEOUT=5
PGGSSENCMODE=disable
export PGSSLMODE PGCONNECT_TIMEOUT PGGSSENCMODE

read_status() {
    psql -X -q -A -t -w -v ON_ERROR_STOP=on \
        -h "$host" -p "$port" -d "$database" -U "$username" \
        -v deployment_tenant="$tenant" -v app_code="$app" -v release_id="$release" -v archive_sha256="$archive" <<'SQL'
BEGIN ISOLATION LEVEL REPEATABLE READ READ ONLY;
SET LOCAL statement_timeout = '5s';
WITH deployment_match AS (
    SELECT EXISTS (
        SELECT 1 FROM agent_runtime.full_deployment
        WHERE singleton
          AND tenant = :'deployment_tenant'
          AND app_code = :'app_code'
          AND release_id = :'release_id'
          AND archive_sha256 = :'archive_sha256'
    ) AS matched
), attempts AS (
    SELECT count(*) FILTER (WHERE state = 'DISPATCHED') AS dispatched,
           count(*) FILTER (WHERE state = 'UNKNOWN') AS unknown
    FROM agent_runtime.full_write_attempt
), active AS (
    SELECT (SELECT count(*) FROM agent_runtime.full_task WHERE state NOT IN ('SUCCEEDED', 'FAILED')) AS tasks,
           (SELECT count(*) FROM agent_runtime.runtime_turn WHERE status = 'RUNNING') AS turns
)
SELECT CASE
           WHEN NOT matched OR pg_is_in_recovery() OR current_setting('server_version_num')::int / 10000 <> 16
               THEN 'DEPLOYMENT_MISMATCH'
           WHEN unknown > 0 THEN 'RECONCILIATION_REQUIRED'
           WHEN dispatched > 0 OR tasks > 0 OR turns > 0 THEN 'DRAIN_PENDING'
           ELSE 'READY'
       END
       || '|dispatched=' || dispatched
       || '|unknown=' || unknown
       || '|activeTasks=' || tasks
       || '|activeTurns=' || turns
FROM deployment_match CROSS JOIN attempts CROSS JOIN active;
COMMIT;
SQL
}

deadline=$(($(date +%s) + wait_seconds))
while :; do
    status=$(read_status)
    case "$status" in
        'READY|'*) printf '%s\n' "$status"; exit 0 ;;
        'DEPLOYMENT_MISMATCH|'*) printf '%s\n' "$status"; exit 77 ;;
        'RECONCILIATION_REQUIRED|'*) printf '%s\n' "$status"; exit 75 ;;
        'DRAIN_PENDING|'*) ;;
        *) printf '%s\n' 'Could not verify the full PostgreSQL cutover state.' >&2; exit 1 ;;
    esac
    if [ "$(date +%s)" -ge "$deadline" ]; then
        printf '%s\n' "$status"
        exit 75
    fi
    sleep 1
done
