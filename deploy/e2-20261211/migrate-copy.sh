#!/bin/bash
set -euo pipefail
base=/home/agent-platform/releases/ap-20261211-r1
database=${1:?需要副本库名}
case "$database" in ap_upgrade_trial_20261211|ap_platform_20261211) ;; *) exit 64;; esac
cd "$base"
sha256sum -c SHA256SUMS
docker exec -i ubatch-pg sh -c 'exec psql -X -v ON_ERROR_STOP=1 -U "$POSTGRES_USER" -d "$1"' sh "$database" < ops/archive-history.sql
for pair in skill-registry:skill model-gateway:model app-management:app engine-runtime:engine monitor:monitor platform-gateway:gateway; do
  module=${pair%:*}
  schema=${pair#*:}
  docker run --rm --network host --env-file /home/agent-platform/ubatch/ubatch.env \
    -v "$base/jars:/release:ro" -v "$base/ops:/ops:ro" eclipse-temurin:21-jdk-jammy \
    sh -ec 'cd /tmp && jar xf "/release/$1-0.1.0-SNAPSHOT.jar" BOOT-INF/lib BOOT-INF/classes/db/migration &&
      java -Xmx256m -cp "BOOT-INF/lib/*" /ops/Migrate.java "$2" "$3"' sh "$module" "$database" "$schema"
done
