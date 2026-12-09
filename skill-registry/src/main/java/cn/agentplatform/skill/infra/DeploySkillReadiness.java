package cn.agentplatform.skill.infra;

import org.springframework.boot.actuate.health.Health;
import org.springframework.boot.actuate.health.HealthIndicator;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnProperty(name = "agent.runtime.lightweight", havingValue = "true")
public class DeploySkillReadiness implements HealthIndicator {
    private final JdbcTemplate db;
    private final ArtifactStore artifacts;

    public DeploySkillReadiness(JdbcTemplate db, ArtifactStore artifacts) {
        this.db = db;
        this.artifacts = artifacts;
    }

    @Override
    public Health health() {
        try {
            int plugins = db.queryForObject("""
                    select count(*) from skill.plugin_version v
                      join skill.plugin p on p.tenant_id=v.tenant_id and p.id=v.plugin_id
                      join skill.plugin_source s on s.tenant_id=v.tenant_id and s.id=v.source_id
                     where v.status='ENABLED' and p.status='ACTIVE' and s.status='ACTIVE'
                    """, Integer.class);
            int connections = db.queryForObject("select count(*) from skill.mcp_connection where status='ACTIVE'", Integer.class);
            boolean bucket = artifacts.bucketReady();
            return (bucket ? Health.up() : Health.down())
                    .withDetail("enabledPluginVersions", plugins)
                    .withDetail("activeMcpConnections", connections)
                    .withDetail("artifactBucket", bucket ? "READY" : "UNAVAILABLE").build();
        } catch (RuntimeException failure) {
            return Health.down().withDetail("catalog", "UNAVAILABLE").build();
        }
    }
}
