#!/bin/sh

set +x
set -eu
umask 077
export LC_ALL=C

fail() {
    printf '%s\n' "$1" >&2
    exit 1
}

usage() {
    printf '%s\n' 'Usage: sh init-full-postgres.sh --state-dir PATH [--port PORT] [--database NAME]' \
        '       [--role NAME] [--password-file PATH] [--pg-bin-dir PATH]'
}

valid_identifier() {
    case "$1" in
        ''|[-]*|*[!A-Za-z0-9_-]*) return 1 ;;
    esac
    [ "${#1}" -le 63 ]
}

state_argument=
port=5432
database=agent_full
role=agent_full
password_file=
pg_bin=${AGENT_FULL_PG_BIN_DIR:-}
while [ "$#" -gt 0 ]; do
    case "$1" in
        --help) usage; exit 0 ;;
        --state-dir|--port|--database|--role|--password-file|--pg-bin-dir)
            [ "$#" -ge 2 ] && [ -n "$2" ] || fail 'The option requires a value.'
            case "$1" in
                --state-dir) state_argument=$2 ;;
                --port) port=$2 ;;
                --database) database=$2 ;;
                --role) role=$2 ;;
                --password-file) password_file=$2 ;;
                --pg-bin-dir) pg_bin=$2 ;;
            esac
            shift 2
            ;;
        *) fail 'Unknown option. Use --help for the initialization parameters.' ;;
    esac
done

uid=$(id -u)
[ "$uid" -ne 0 ] || fail 'Run initialization as the non-root operating system account that will own PostgreSQL.'
admin=$(id -un)
valid_identifier "$admin" && valid_identifier "$database" && valid_identifier "$role" \
    || fail 'Use a valid dedicated database and role name.'
[ "$role" != "$admin" ] || fail 'The runtime role must differ from the local administrator.'
case "$database:$role" in
    postgres:*|template0:*|template1:*|*:pg_*) fail 'Use a dedicated non-system database and runtime role.' ;;
esac
case "$port" in
    ''|0*|*[!0-9]*) fail 'Choose a port from 1 through 65535.' ;;
esac
[ "${#port}" -le 5 ] && [ "$port" -le 65535 ] || fail 'Choose a port from 1 through 65535.'

[ -n "$state_argument" ] || fail 'Supply a new state directory with --state-dir.'
case "$state_argument" in /*) ;; *) state_argument=$PWD/$state_argument ;; esac
name=${state_argument##*/}
[ -n "$name" ] && [ "$name" != . ] && [ "$name" != .. ] || fail 'Supply a new state directory with --state-dir.'
parent=$(cd -P "${state_argument%/*}/" && pwd) || fail 'The state directory parent must exist.'
state=${parent%/}/$name
case "$state" in
    *\'*|*\"*|*\$*|*\`*|*\\*) fail 'The state path contains unsupported quoting characters.' ;;
esac
[ "$(printf '%s' "$state" | tr -d '[:cntrl:]')" = "$state" ] || fail 'The state path contains a control character.'
socket_dir=$state/s
socket_name=$socket_dir/.s.PGSQL.$port
[ "${#socket_name}" -lt 108 ] || fail 'Choose a shorter state path for the private PostgreSQL socket.'
[ ! -e "$state" ] && [ ! -L "$state" ] || fail 'Supply a new state directory. Existing paths are retained.'

if [ -z "$pg_bin" ]; then
    pg_bin=$(pg_config --bindir) || fail 'Install the native PostgreSQL 16 tools or specify --pg-bin-dir.'
fi
for utility in postgres initdb pg_ctl psql; do
    [ -x "$pg_bin/$utility" ] || fail 'The native PostgreSQL 16 tool set is incomplete.'
done
for utility in postgres initdb pg_ctl psql; do
    version=$("$pg_bin/$utility" --version) || fail 'Cannot read the PostgreSQL tool version.'
    case "$version" in
        *'(PostgreSQL) 16.'*) ;;
        *) fail 'Full runtime requires PostgreSQL 16 tools.' ;;
    esac
done
command -v setsid >/dev/null 2>&1 || fail 'Linux setsid is required for noninteractive password initialization.'

password=${AGENT_FULL_POSTGRES_PASSWORD:-}
if [ -n "$password_file" ]; then
    case "$password_file" in /*) ;; *) password_file=$PWD/$password_file ;; esac
    [ -f "$password_file" ] && [ ! -L "$password_file" ] || fail 'Use an owner-only regular password file.'
    owner_and_mode=$(stat -c '%u:%a' "$password_file") || fail 'Cannot read the password file permissions.'
    case "$owner_and_mode" in "$uid:400"|"$uid:600") ;; *) fail 'Use an owner-only password file with mode 0400 or 0600.' ;; esac
    bytes=$(wc -c < "$password_file")
    [ "$bytes" -le 8193 ] || fail 'Use a single-line password of at most 8192 bytes.'
    password=
    ended=0
    trailing=
    {
        if IFS= read -r password; then ended=1; fi
        if IFS= read -r trailing || [ -n "$trailing" ]; then fail 'Use a single-line password.'; fi
    } < "$password_file"
    [ "$bytes" -eq "$((${#password} + ended))" ] || fail 'The password file contains unsupported bytes.'
fi
unset AGENT_FULL_POSTGRES_PASSWORD
case "$password" in
    ''|[[:space:]]*|*[[:space:]]|*[[:cntrl:]]*) fail 'Use a nonempty single-line password without boundary whitespace.' ;;
esac
[ "${#password}" -le 8192 ] || fail 'Use a single-line password of at most 8192 bytes.'

# Explicit local parameters and a new private socket prevent ambient libpq settings from retargeting initialization.
unset PGHOSTADDR PGSERVICE PGSERVICEFILE PGOPTIONS PGPASSFILE PGPASSWORD
mkdir -m 700 "$state" || fail 'Supply a new state directory. Existing paths are retained.'
mkdir -m 700 "$socket_dir"
data=$state/data
ready=false
started=false
cleanup() {
    if [ "$started" = true ] && [ "$ready" = false ]; then
        "$pg_bin/pg_ctl" -D "$data" -m fast -w -t 20 stop >/dev/null 2>&1 || true
    fi
}
trap cleanup EXIT
trap 'exit 130' INT
trap 'exit 143' TERM

"$pg_bin/initdb" -D "$data" --username="$admin" --encoding=UTF8 --locale=C \
    --auth-local=peer --auth-host=reject --no-instructions > "$state/initdb.log" 2>&1 \
    || fail 'PostgreSQL initialization failed. Inspect the private initdb.log in the state directory.'

cat >> "$data/postgresql.conf" <<EOF

# Standalone full initialization
listen_addresses = '127.0.0.1'
port = $port
unix_socket_directories = '$socket_dir'
unix_socket_permissions = 0700
password_encryption = 'scram-sha-256'
ssl = off
EOF
cat > "$data/pg_hba.conf" <<EOF
# The OS account administers this private socket using peer authentication.
local all "$admin" peer
local all all reject
host "$database" "$role" 127.0.0.1/32 scram-sha-256
host all all 127.0.0.1/32 reject
EOF

started=true
"$pg_bin/pg_ctl" -D "$data" -l "$state/postgres.log" -w -t 30 start >/dev/null 2>&1 \
    || fail 'PostgreSQL startup failed. Inspect the private postgres.log in the state directory.'

admin_psql() {
    "$pg_bin/psql" -Xqw -h "$socket_dir" -p "$port" -U "$admin" -d postgres -v ON_ERROR_STOP=1 "$@"
}

# The runtime role owns this database only. The local database administrator is absent from TCP authentication.
if ! admin_psql -v database="$database" -v role="$role" > "$state/bootstrap.log" 2>&1 <<'SQL'
CREATE ROLE :"role" LOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE NOREPLICATION NOBYPASSRLS;
CREATE DATABASE :"database" WITH OWNER :"role" TEMPLATE template0 ENCODING 'UTF8';
REVOKE ALL ON DATABASE :"database" FROM PUBLIC;
SQL
then
    fail 'Cannot create the dedicated PostgreSQL database and runtime role. Inspect the private bootstrap.log.'
fi

# Without a controlling terminal, psql reads both prompts from the pipe and creates the SCRAM verifier locally.
if ! printf '%s\n%s\n' "$password" "$password" | setsid "$pg_bin/psql" -Xqw -h "$socket_dir" -p "$port" \
    -U "$admin" -d postgres -v ON_ERROR_STOP=1 -c "\\password \"$role\"" >/dev/null 2>&1; then
    fail 'Cannot initialize the runtime role password.'
fi
if ! PGPASSWORD="$password" PGSSLMODE=disable "$pg_bin/psql" -Xqw -h 127.0.0.1 -p "$port" -U "$role" \
    -d "$database" -c 'SELECT 1' >/dev/null 2>&1; then
    fail 'The runtime role could not connect to its PostgreSQL database.'
fi
unset password

ready=true
printf 'PostgreSQL 16 ready at 127.0.0.1:%s with database %s and runtime role %s.\n' "$port" "$database" "$role"
printf 'Data directory: %s\n' "$data"
