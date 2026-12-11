package cn.agentplatform.engine.api;

import cn.agentplatform.common.Actor;
import cn.agentplatform.common.ApiResponse;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class VersionImpactController {
    private final JdbcTemplate db;
    private final String query;

    public VersionImpactController(JdbcTemplate db) throws IOException {
        this.db = db;
        this.query = new ClassPathResource("sql/app-version-impact.sql").getContentAsString(StandardCharsets.UTF_8);
    }

    record VersionCount(int versionNo, Long activeSessions, Long pendingWrites) {}
    record Impact(String appCode, String observedAt, List<VersionCount> versions) {}

    @GetMapping("/admin/apps/{code}/version-impact")
    public Object impact(@PathVariable String code) {
        var actor = Actor.current();
        // IAM supplies the scoped console-read actor after the gateway checks the grant. Dev uses the editor role.
        actor.requireRole("EDITOR");
        var observedAt = Instant.now();
        var versions = db.query(query, (row, index) -> new VersionCount(row.getInt("version_no"),
                row.getObject("active_sessions", Long.class), row.getObject("pending_writes", Long.class)),
                actor.tenantId(), code);
        return ApiResponse.ok(new Impact(code, observedAt.toString(), versions));
    }
}
