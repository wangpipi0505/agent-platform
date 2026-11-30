#!/bin/sh
set -eu
test "${AGENT_DEV_AUTH:-false}" = false || { echo 'dev-auth is forbidden in this deployment.' >&2; exit 78; }
case "${AGENT_RELEASE_GATE_MODE:-LEGACY}" in
  LEGACY)
    test "${AGENT_RELEASE_GATE:-BLOCKED}" = IAM_SCOPE_ACCEPTED || { echo 'Deployment blocked: IAM and service-scope acceptance required.' >&2; exit 78; }
    ;;
  DATA)
    echo 'Release gate governed by data. Query /admin/release-gate for current state.'
    ;;
  STRICT)
    java -Dloader.main=cn.agentplatform.common.ReleaseGateProbe -cp /opt/agent/service.jar \
      org.springframework.boot.loader.launch.PropertiesLauncher || exit 78
    ;;
  *)
    echo 'Invalid AGENT_RELEASE_GATE_MODE.' >&2
    exit 78
    ;;
esac
umask 077
exec java -javaagent:/opt/agent/otel-agent.jar -jar /opt/agent/service.jar
