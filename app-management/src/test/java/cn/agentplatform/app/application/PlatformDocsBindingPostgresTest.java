package cn.agentplatform.app.application;

import cn.agentplatform.app.domain.PlatformDocsDeclaration;
import cn.agentplatform.app.infra.CapabilityPackageRepository;
import cn.agentplatform.app.infra.CapabilitySkillClient;
import cn.agentplatform.app.infra.ConnectionGrantRepository;
import cn.agentplatform.app.infra.ConnectionProfileRepository;
import cn.agentplatform.common.Actor;
import cn.agentplatform.common.Json;
import cn.agentplatform.common.PlatformException;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.security.core.context.SecurityContextHolder;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

import static cn.agentplatform.app.domain.PlatformDocsFixtures.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@EnabledIfEnvironmentVariable(named = "AGENT_DB_PASSWORD", matches = ".+")
class PlatformDocsBindingPostgresTest {
    @AfterEach void clear() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void commitsAllSixBindingsAgainstApprovedConnectionsAndRollsBackAfterGrantRevocation() {
        var dataSource = new DriverManagerDataSource(TestDatabase.url(), TestDatabase.user(), TestDatabase.password());
        Flyway.configure().dataSource(dataSource).schemas("app").defaultSchema("app")
                .locations("classpath:db/migration").load().migrate();
        var db = new JdbcTemplate(dataSource);
        var tx = new DataSourceTransactionManager(dataSource);
        var tenant = "doc-intake-" + UUID.randomUUID();
        CapabilityPackageImportTest.actor(tenant, "ADMIN");
        var profiles = new ConnectionProfileRepository(db, tx);
        var grants = new ConnectionGrantRepository(db);
        var connectionGrants = new ConnectionGrants(profiles, grants);
        var connectionProfiles = new ConnectionProfiles(profiles);
        var environments = new EnvironmentBindings(profiles);
        connectionProfiles.create(Map.of("profileId", "doc-toolkit", "requestId", "docs-create-profile",
                "protocol", "HTTP_SYNC", "allowedUses", List.of("read", "write"), "authScheme", Map.of("kind", "NONE"),
                "operationAllowlist", List.of("docx.read", "docx.write", "xlsx.read", "xlsx.write", "pdf.extract", "pptx.read"),
                "endpointPolicy", Map.of("hosts", List.of(ORIGIN), "httpMethods", List.of("POST", "GET"),
                        "pathPrefixes", List.of("/v1/docx", "/v1/xlsx", "/v1/pdf", "/v1/pptx", "/v1/receipts", "/v1/files")),
                "identityPolicy", Map.of("mode", "PLATFORM_PRINCIPAL")));
        connectionProfiles.approve("doc-toolkit", Map.of("expectedRev", 1, "requestId", "docs-approve-profile"));
        environments.create(Map.of("bindingId", "doc-toolkit", "requestId", "docs-create-environment",
                "environment", ENVIRONMENT, "connectionProfileId", "doc-toolkit", "connectionProfileRev", 1,
                "baseEndpoint", ORIGIN, "secretRef", ""));
        environments.approve("doc-toolkit", Map.of("expectedRev", 1, "requestId", "docs-approve-environment"));

        var replies = receipts(1, 1);
        var versions = new LinkedHashMap<String, Map<String, Object>>();
        long writeGrant = 0;
        for (var reply : replies) {
            String code = reply.path("code").asText();
            var grant = connectionGrants.grant("doc-toolkit", 1, Map.of("grantee", "skill." + code,
                    "allowedUses", List.of(reply.at("/definition/execution/readonly").booleanValue() ? "read" : "write")));
            if ("doc_docx_write".equals(code)) writeGrant = AppService.number(grant, "grantId");
            versions.put(code, Json.read(reply.toString(), Map.class));
        }
        assertThat(writeGrant).isPositive();
        var packageRepository = new CapabilityPackageRepository(db, tx);
        var scope = new CapabilityPackageService(packageRepository);
        var metadata = mock(CapabilitySkillClient.class);
        when(metadata.version(anyString(), eq(2), any(Actor.class), anyLong()))
                .thenAnswer(call -> versions.get(call.getArgument(0, String.class)));
        var resolver = new CapabilityPackageBindingService(packageRepository, metadata);
        resolver.approvedConnections(new ApprovedConnections(profiles, grants));
        var plan = Map.<String, Object>of("environment", ENVIRONMENT, "routeProfileId", "doc-toolkit", "bindings", List.of());

        long publishedPackage = AppService.number(scope.importPackage(Map.of("package",
                PlatformDocsDeclaration.generate(replies, ENVIRONMENT, ORIGIN, "1.0.0", "isolated-test"))), "packageVersionId");
        var resolved = resolver.resolve(publishedPackage, plan);
        assertThat(resolved).containsEntry("bindingStatus", "RESOLVED").containsEntry("verificationStatus", "NOT_EVALUATED");
        assertThat(AppService.objects(resolved.get("bindings"))).hasSize(6);
        var stored = packageRepository.bindingSource(publishedPackage, tenant).get("resolvedMapping");
        assertThat(Json.tree(stored).path("bindings")).isEqualTo(Json.tree(resolved.get("bindings")));

        var registryDigestDrift = new AtomicBoolean();
        var apps = new AppService(db, tx, ORIGIN, ORIGIN, ORIGIN, ORIGIN) {
            @Override public Map<String, Object> remote(String base, String path) {
                if (!path.startsWith("/internal/skills/")
                        || !path.endsWith("?version=2&requireRegistered=true&view=publication"))
                    throw new AssertionError("Unexpected evaluation dependency " + path);
                String code = path.substring("/internal/skills/".length(), path.indexOf('?'));
                var version = versions.get(code);
                var reply = new LinkedHashMap<>(version);
                reply.putAll(AppService.object(version.get("definition")));
                if (registryDigestDrift.get() && "doc_docx_read".equals(code)) reply.put("sha256", "9".repeat(64));
                return reply;
            }
        };
        var assembler = new CapabilityPackageApplicationsService(packageRepository, apps, metadata, tx);
        var documentGuard = Map.of("roles", List.of("EDITOR"), "attributes", Map.of());
        var request = new LinkedHashMap<String, Object>(Map.of("appCode", "platform_docs_plan", "name", "文档计划",
                "type", "FLOW", "routeProfileId", "doc-toolkit",
                "config", Map.of("guard", documentGuard), "definition", Map.of(
                        "nodes", List.of(Map.of("id", "start", "type", "START"), Map.of("id", "end", "type", "END")),
                        "edges", List.of(Map.of("from", "start", "to", "end")), "entry", "start")));
        var supplied = new LinkedHashMap<>(request);
        supplied.put("config", Map.of("guard", documentGuard, "skillRefs", List.of(Map.of(
                "code", "doc_docx_read", "version", 2, "usage", "PLAN"))));
        assertThatThrownBy(() -> assembler.create(publishedPackage, Map.of("applications", List.of(supplied))))
                .isInstanceOfSatisfying(PlatformException.class, error -> assertThat(error.code()).isEqualTo("INVALID_INPUT"));
        assembler.create(publishedPackage, Map.of("applications", List.of(request)));
        var draft = apps.get("platform_docs_plan");
        var config = AppService.object(draft.get("config"));
        assertThat(AppService.objects(config.get("skillRefs"))).hasSize(6)
                .allSatisfy(ref -> assertThat(ref).containsEntry("usage", "PLAN")
                        .containsOnlyKeys("code", "version", "usage"));
        long currentRev = AppService.number(draft, "draftRev");
        var candidate = apps.frozenCandidate("platform_docs_plan", currentRev, AppService.text(draft, "candidateSha256"));
        var pins = AppService.objects(AppService.object(candidate.get("dependencyVersions")).get("skillRefs"));
        assertThat(pins).hasSize(6).allSatisfy(pin -> {
            var exact = versions.get(pin.get("code"));
            assertThat(pin).containsEntry("usage", "PLAN").containsEntry("sha256", exact.get("sha256"));
            assertThat(AppService.number(pin, "skillVersionId")).isEqualTo(AppService.number(exact, "skillVersionId"));
        });
        registryDigestDrift.set(true);
        assertThatThrownBy(() -> apps.frozenCandidate("platform_docs_plan", currentRev, AppService.text(draft, "candidateSha256")))
                .isInstanceOfSatisfying(PlatformException.class,
                        error -> assertThat(error.code()).isEqualTo("CAPABILITY_BINDING_CONFLICT"));
        var clientEdit = new LinkedHashMap<>(config);
        clientEdit.put("skillRefs", AppService.objects(config.get("skillRefs")).stream()
                .map(ref -> Map.of("code", ref.get("code"), "version", ref.get("version"))).toList());
        assertThatThrownBy(() -> apps.save("platform_docs_plan", Map.of(
                "draftRev", draft.get("draftRev"), "config", clientEdit), false))
                .isInstanceOfSatisfying(PlatformException.class,
                        error -> assertThat(error.code()).isEqualTo("CAPABILITY_SOURCE_CONFLICT"));

        connectionGrants.revoke("doc-toolkit", 1, writeGrant, Map.of("reason", "确认撤权回执"));
        long nextPackage = AppService.number(scope.importPackage(Map.of("package",
                PlatformDocsDeclaration.generate(replies, ENVIRONMENT, ORIGIN, "1.0.1", "isolated-test"))), "packageVersionId");
        assertThatThrownBy(() -> resolver.resolve(nextPackage, plan)).isInstanceOfSatisfying(PlatformException.class,
                error -> assertThat(error.code()).isEqualTo("CAPABILITY_BINDING_CONFLICT"));
        assertThat(AppService.object(packageRepository.bindingSource(nextPackage, tenant).get("resolvedMapping"))).isEmpty();
        assertThat(packageRepository.bindingSource(publishedPackage, tenant).get("resolvedMapping")).isEqualTo(stored);
    }
}
