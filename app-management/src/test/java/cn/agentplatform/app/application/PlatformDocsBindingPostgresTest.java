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

        connectionGrants.revoke("doc-toolkit", 1, writeGrant, Map.of("reason", "确认撤权回执"));
        long nextPackage = AppService.number(scope.importPackage(Map.of("package",
                PlatformDocsDeclaration.generate(replies, ENVIRONMENT, ORIGIN, "1.0.1", "isolated-test"))), "packageVersionId");
        assertThatThrownBy(() -> resolver.resolve(nextPackage, plan)).isInstanceOfSatisfying(PlatformException.class,
                error -> assertThat(error.code()).isEqualTo("CAPABILITY_BINDING_CONFLICT"));
        assertThat(AppService.object(packageRepository.bindingSource(nextPackage, tenant).get("resolvedMapping"))).isEmpty();
        assertThat(packageRepository.bindingSource(publishedPackage, tenant).get("resolvedMapping")).isEqualTo(stored);
    }
}
