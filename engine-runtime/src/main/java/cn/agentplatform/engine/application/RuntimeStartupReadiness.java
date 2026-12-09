package cn.agentplatform.engine.application;

import cn.agentplatform.common.authority.AuthorityProperties;
import cn.agentplatform.engine.application.ResourceManifestService.ResourceEntry;
import cn.agentplatform.engine.application.ResourceManifestService.ResourceRejected;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.actuate.health.Health;
import org.springframework.boot.actuate.health.HealthIndicator;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;

@Component
public class RuntimeStartupReadiness implements HealthIndicator {
    private final boolean enabled;
    private final JdbcTemplate db;
    private final AuthorityProperties authority;
    private final List<Endpoint> endpoints;
    private final HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(1))
            .followRedirects(HttpClient.Redirect.NEVER).build();
    private volatile List<ResourceEntry> current;

    private record Endpoint(String name, String url) {}

    public RuntimeStartupReadiness(JdbcTemplate db, AuthorityProperties authority,
            @Value("${agent.runtime.lightweight:false}") boolean enabled,
            @Value("${agent.services.app}") String app, @Value("${agent.services.skill}") String skill,
            @Value("${agent.services.model}") String model,
            @Value("${agent.runtime.minio-endpoint:}") String minio,
            @Value("${agent.runtime.app-health-url:}") String appHealth,
            @Value("${agent.runtime.skill-health-url:}") String skillHealth,
            @Value("${agent.runtime.model-health-url:}") String modelHealth) {
        this.enabled = enabled;
        this.db = db;
        this.authority = authority;
        this.endpoints = List.of(new Endpoint("app-management", healthUrl(appHealth, app)),
                new Endpoint("skill-registry/catalog-and-artifacts", healthUrl(skillHealth, skill)),
                new Endpoint("model-gateway/quota", healthUrl(modelHealth, model)),
                new Endpoint("authority-service", authority.authority() == null ? "" : authority.authority().jwksUri()),
                new Endpoint("MinIO", minio.isBlank() ? "" : minio + "/minio/health/live"));
        this.current = enabled ? List.of(result("startup", false)) : List.of();
    }

    @EventListener(ApplicationReadyEvent.class)
    @Scheduled(fixedDelayString = "${agent.runtime.readiness-interval-ms:5000}")
    void refresh() {
        if (!enabled) return;
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var checks = new java.util.ArrayList<Callable<ResourceEntry>>();
            for (var endpoint : endpoints) checks.add(() -> result(endpoint.name(), reachable(endpoint.url())));
            checks.add(() -> result("PostgreSQL", database()));
            checks.add(() -> result("authority-client-credential", credential()));
            current = executor.invokeAll(checks).stream().map(future -> {
                try {
                    return future.get();
                } catch (Exception failure) {
                    return result("startup", false);
                }
            }).toList();
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            current = List.of(result("startup", false));
        }
    }

    public List<ResourceEntry> current() {
        return current;
    }

    public void requireReady() {
        var failed = current.stream().filter(item -> !"OK".equals(item.status())).toList();
        if (!failed.isEmpty())
            throw new ResourceRejected(503, "RUN_CONFIG_UNAVAILABLE", "轻量运行时启动依赖未就绪", failed);
    }

    @Override
    public Health health() {
        return current.stream().allMatch(item -> "OK".equals(item.status())) ? Health.up().build()
                : Health.down().withDetail("resources", current).build();
    }

    @jakarta.annotation.PreDestroy
    void close() {
        client.shutdownNow();
    }

    private boolean reachable(String target) {
        if (target.isBlank()) return false;
        try {
            var response = client.send(HttpRequest.newBuilder(URI.create(target)).timeout(Duration.ofSeconds(2))
                    .GET().build(), HttpResponse.BodyHandlers.discarding());
            return response.statusCode() == 200;
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return false;
        } catch (Exception failure) {
            return false;
        }
    }

    private boolean database() {
        try {
            return Integer.valueOf(1).equals(db.queryForObject("select 1", Integer.class));
        } catch (RuntimeException failure) {
            return false;
        }
    }

    private boolean credential() {
        var settings = authority.authority();
        if (settings == null || !settings.clientSecretRef().startsWith("env:")) return false;
        var value = System.getenv(settings.clientSecretRef().substring(4));
        return value != null && !value.isBlank();
    }

    private static ResourceEntry result(String ref, boolean ok) {
        return new ResourceEntry("DEPENDENCY", ref, ok ? "OK" : "CONNECTION_FAILED",
                "STARTUP", ok ? "DEPENDENCY_READY" : "DEPENDENCY_UNAVAILABLE");
    }

    private static String healthUrl(String override, String origin) {
        return override.isBlank() ? origin + "/actuator/health" : override;
    }
}
