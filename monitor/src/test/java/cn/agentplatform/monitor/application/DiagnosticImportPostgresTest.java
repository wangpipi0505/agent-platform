package cn.agentplatform.monitor.application;

import cn.agentplatform.common.Actor;
import cn.agentplatform.common.Digest;
import cn.agentplatform.common.Json;
import cn.agentplatform.common.authority.DiagnosticImportBinding;
import cn.agentplatform.common.authority.LoopbackAuthority;
import cn.agentplatform.common.authority.ResourceBinding;
import cn.agentplatform.common.authority.ServiceCall;
import cn.agentplatform.common.authority.WorkloadCredentialResolver;
import cn.agentplatform.monitor.MonitorApplication;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.web.servlet.context.ServletWebServerApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.core.env.MapPropertySource;
import org.springframework.jdbc.core.JdbcTemplate;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Map;
import java.util.List;
import java.util.LinkedHashMap;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static cn.agentplatform.monitor.application.DiagnosticPackageImportTest.*;
import static org.assertj.core.api.Assertions.assertThat;

@EnabledIfEnvironmentVariable(named = "AGENT_DIAGNOSTIC_PG_URL",
        matches = "jdbc:postgresql://127\\.0\\.0\\.1:[0-9]+/agent_platform_diagnostic_test")
class DiagnosticImportPostgresTest {
    private static final String SOURCE = "customer-site";
    private static final String RESTRICTED = "signed-only";
    private static final String TENANT_A = "diagnostic-a-" + UUID.randomUUID();
    private static final String TENANT_B = "diagnostic-b-" + UUID.randomUUID();
    private static final String ADMIN = ADMINISTRATOR;
    private static final String UNREGISTERED = "not-in-the-source";
    private static final HttpClient HTTP = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();
    private static final AtomicInteger DOWNSTREAM_CONNECTIONS = new AtomicInteger();
    private static final CountDownLatch POSITIVE_CONTROL = new CountDownLatch(1);
    private static LoopbackAuthority iam;
    private static ServletWebServerApplicationContext monitor;
    private static ServerSocket downstream;
    private static String endpoint;
    private static JdbcTemplate db;
    private static KeyPair key;

    @TempDir static Path temporary;

    @BeforeAll
    static void boot() throws Exception {
        key = keyPair();
        iam = new LoopbackAuthority();
        iam.advanceClock(Duration.between(iam.clock().instant(), Instant.now()));
        downstream = new ServerSocket();
        downstream.bind(new InetSocketAddress("127.0.0.1", 0));
        Thread.ofVirtual().start(() -> {
            try {
                while (!downstream.isClosed()) {
                    try (var ignored = downstream.accept()) {
                        DOWNSTREAM_CONNECTIONS.incrementAndGet();
                        POSITIVE_CONTROL.countDown();
                    }
                }
            } catch (IOException closed) {
                if (!downstream.isClosed()) throw new IllegalStateException(closed);
            }
        });
        try (var ignored = new Socket("127.0.0.1", downstream.getLocalPort())) {
            assertThat(POSITIVE_CONTROL.await(3, TimeUnit.SECONDS)).isTrue();
        }

        var keys = new ArrayList<Map<String, String>>();
        keys.add(registryKey(SIGNER, key));
        String actualRoot = System.getenv("AGENT_DIAGNOSTIC_M2_SIGNED_DIR");
        if (actualRoot != null) {
            String pem = Files.readString(Path.of(actualRoot, "public.pem"));
            keys.add(Map.of("keyId", "a7-local-signing", "publicKey", pem.replace("-----BEGIN PUBLIC KEY-----", "")
                    .replace("-----END PUBLIC KEY-----", "").replaceAll("\\s", "")));
        }
        Path registry = temporary.resolve("sources.json");
        Files.writeString(registry, Json.write(Map.of("schemaVersion", 1, "sources", List.of(
                registrySource(TENANT_A, SOURCE, true, keys),
                registrySource(TENANT_A, RESTRICTED, false, List.of()),
                registrySource(TENANT_B, SOURCE, true, List.of())))));

        var properties = new LinkedHashMap<String, Object>();
        properties.put("server.address", "127.0.0.1");
        properties.put("server.port", "0");
        properties.put("spring.datasource.url", System.getenv("AGENT_DIAGNOSTIC_PG_URL"));
        properties.put("spring.datasource.username", System.getenv("AGENT_DB_USER"));
        properties.put("spring.datasource.password", System.getenv("AGENT_DB_PASSWORD"));
        properties.put("agent.diagnostics.sources-file", registry.toString());
        properties.put("agent.security.mode", "iam");
        properties.put("agent.dev-auth", "false");
        properties.put("agent.security.service-id", "monitor");
        properties.put("agent.security.authority.issuer", iam.issuer());
        properties.put("agent.security.authority.jwks-uri", iam.issuer() + "/jwks");
        properties.put("agent.security.authority.token-uri", iam.issuer() + "/token");
        properties.put("agent.security.authority.decision-uri", iam.issuer() + "/decision");
        properties.put("agent.security.authority.client-id", "monitor");
        properties.put("agent.security.authority.client-secret-ref", "env:AGENT_SECRET_IAM_MONITOR_CLIENT");
        properties.put("agent.security.authority.allowed-algorithm", "RS256");
        properties.put("agent.security.authority.audience", "urn:agent-platform:service:monitor");
        properties.put("AGENT_SECRET_IAM_MONITOR_CLIENT", "test-profile-uses-bound-fixture-credential");
        properties.put("AGENT_JWT_SECRET", "only-for-this-test-no-hmac-fallback");
        for (String role : List.of("app", "engine", "model", "skill")) {
            properties.put("agent.services." + role, "http://127.0.0.1:" + downstream.getLocalPort());
        }
        monitor = (ServletWebServerApplicationContext) new SpringApplicationBuilder(MonitorApplication.class, IamFixture.class)
                .profiles("test")
                .initializers(context -> context.getEnvironment().getPropertySources()
                        .addFirst(new MapPropertySource("diagnostic-import-iam-fixture", properties)))
                .run();
        endpoint = "http://127.0.0.1:" + monitor.getWebServer().getPort();
        db = monitor.getBean(JdbcTemplate.class);
    }

    @AfterAll
    static void close() throws Exception {
        try {
            if (monitor != null) monitor.close();
        } finally {
            try {
                if (downstream != null) downstream.close();
            } finally {
                if (iam != null) iam.close();
            }
        }
        assertThat(DOWNSTREAM_CONNECTIONS.get()).as("TCP accepts including the one positive control").isEqualTo(1);
        System.out.printf("DIAGNOSTIC_DOWNSTREAM positiveControl=1 businessConnections=%d%n",
                DOWNSTREAM_CONNECTIONS.get() - 1);
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class IamFixture {
        @Bean WorkloadCredentialResolver monitorCredentials() { return iam.clientCredentials("monitor"); }
        @Bean Clock monitorClock() { return iam.clock(); }
    }

    @Test
    void importsSignedBytesAndReadsOnlyInTheVerifiedTenantAndSource() throws Exception {
        byte[] archive = zip(materials(uniqueReport(), key.getPrivate()));
        var receipt = ok(post(TENANT_A, OPERATOR, SOURCE, archive, false));
        String id = receipt.path("importId").asText();
        assertThat(receipt.path("trust").textValue()).isEqualTo("SIGNED");
        assertThat(receipt.path("keyId").textValue()).isEqualTo(SIGNER);
        assertThat(receipt.path("archiveSha256").textValue()).isEqualTo("sha256:" + Digest.sha256(archive));
        assertThat(db.queryForObject("SELECT archive_zip FROM monitor.diagnostic_import WHERE import_id=?",
                byte[].class, id)).containsExactly(archive);
        var detail = ok(get(TENANT_A, OPERATOR, SOURCE, id));
        assertThat(detail.path("importId").asText()).isEqualTo(id);
        assertThat(detail.path("files").size()).isEqualTo(4);
        assertThat(detail.at("/report/error/location/httpStatus").asInt()).isEqualTo(401);
        assertThat(detail.has("archive")).isFalse();
        rejected(get(TENANT_B, ADMIN, SOURCE, id), 404, "DIAGNOSTIC_IMPORT_NOT_FOUND");
        rejected(get(TENANT_A, ADMIN, RESTRICTED, id), 404, "DIAGNOSTIC_IMPORT_NOT_FOUND");
        rejected(get(TENANT_A, UNREGISTERED, SOURCE, id), 403, "DIAGNOSTIC_ROLE_REQUIRED");
    }

    @Test
    void concurrentRetriesAndARepackedArchiveCreateOnlyOneImportWithAudit() throws Exception {
        var material = materials(uniqueReport(), key.getPrivate());
        byte[] archive = zip(material);
        String sha256 = Digest.sha256(archive);
        String path = uploadPath(SOURCE, sha256, false);
        var binding = DiagnosticImportBinding.upload(SOURCE, sha256, false);
        var first = HTTP.sendAsync(request(path, uploadTicket(TENANT_A, OPERATOR, binding), archive),
                HttpResponse.BodyHandlers.ofString());
        var second = HTTP.sendAsync(request(path, uploadTicket(TENANT_A, OPERATOR, binding), archive),
                HttpResponse.BodyHandlers.ofString());
        var one = ok(first.get(12, TimeUnit.SECONDS));
        var two = ok(second.get(12, TimeUnit.SECONDS));
        String id = one.path("importId").textValue();
        assertThat(two.path("importId").textValue()).isEqualTo(id);
        assertThat(List.of(one.path("duplicate").asBoolean(), two.path("duplicate").asBoolean()))
                .containsExactlyInAnyOrder(false, true);
        byte[] repacked = repack(material);
        assertThat(Digest.sha256(repacked)).isNotEqualTo(sha256);
        var three = ok(post(TENANT_A, ADMIN, SOURCE, repacked, false));
        assertThat(three.path("importId").textValue()).isEqualTo(id);
        assertThat(three.path("archiveSha256").textValue()).isEqualTo("sha256:" + sha256);
        assertThat(three.path("duplicate").asBoolean()).isTrue();
        assertThat(db.queryForObject("""
                        SELECT count(*) FROM monitor.diagnostic_import
                        WHERE source_id=? AND manifest_sha256=? AND tenant_id=?
                        """, Long.class, SOURCE, one.path("manifestSha256").textValue(), TENANT_A)).isEqualTo(1);
        assertThat(db.queryForObject("""
                        SELECT count(*) FROM monitor.diagnostic_import_audit
                        WHERE import_id=? AND duplicate
                        """, Long.class, id)).isEqualTo(2);
    }

    @Test
    void unsignedRequiresAnAuthorizedSourceAndAnExplicitCurrentDiagnosticAdministrator() throws Exception {
        byte[] archive = zip(materials(uniqueReport(), null));
        rejected(post(TENANT_A, ADMIN, SOURCE, archive, false), 409, "DIAGNOSTIC_UNSIGNED_CONFIRMATION_REQUIRED");
        rejected(post(TENANT_A, OPERATOR, SOURCE, archive, true), 403, "DIAGNOSTIC_UNSIGNED_FORBIDDEN");
        rejected(post(TENANT_A, ADMIN, RESTRICTED, archive, true), 403, "DIAGNOSTIC_UNSIGNED_FORBIDDEN");
        assertThat(rowsFor(archive)).isZero();
        var accepted = ok(post(TENANT_A, ADMIN, SOURCE, archive, true));
        assertThat(accepted.path("trust").textValue()).isEqualTo("UNSIGNED_CONFIRMED");
        assertThat(accepted.path("keyId").isNull()).isTrue();
        assertThat(db.queryForObject("SELECT confirmed_unsigned FROM monitor.diagnostic_import_audit WHERE import_id=?",
                Boolean.class, accepted.path("importId").textValue())).isTrue();
        rejected(post(TENANT_A, OPERATOR, SOURCE, archive, true), 403, "DIAGNOSTIC_UNSIGNED_FORBIDDEN");
    }

    @Test
    void rejectsTamperedSignaturesAndWrongSourcesEvenWhenUnsignedIsConfirmed() throws Exception {
        var material = materials(uniqueReport(), key.getPrivate());
        byte[] signature = material.get("manifest.sig");
        signature[0] ^= 1;
        byte[] damaged = zip(material);
        rejected(post(TENANT_A, ADMIN, SOURCE, damaged, true), 400, "DIAGNOSTIC_SIGNATURE_INVALID");
        assertThat(rowsFor(damaged)).isZero();
        byte[] signed = zip(materials(uniqueReport(), key.getPrivate()));
        rejected(post(TENANT_B, ADMIN, SOURCE, signed, true), 403, "DIAGNOSTIC_SIGNATURE_UNTRUSTED");
        rejected(post(TENANT_A, ADMIN, "unknown", signed, false), 404, "DIAGNOSTIC_IMPORT_NOT_FOUND");
        var wrongApp = uniqueReport();
        wrongApp.withObject("/app").put("appCode", "not-in-the-source");
        byte[] outOfScope = zip(materials(wrongApp, key.getPrivate()));
        rejected(post(TENANT_A, ADMIN, SOURCE, outOfScope, false), 403, "DIAGNOSTIC_SOURCE_MISMATCH");
        assertThat(rowsFor(outOfScope)).isZero();
    }

    @Test
    void refusesAConfirmationOrSourceChangedAfterTicketIssueAndRequiresAServiceTicket() throws Exception {
        byte[] archive = zip(materials(uniqueReport(), null));
        String digest = Digest.sha256(archive);
        String ticket = uploadTicket(TENANT_A, ADMIN, DiagnosticImportBinding.upload(SOURCE, digest, false));
        assertThat(send(uploadPath(SOURCE, digest, true), ticket, archive).statusCode()).isEqualTo(403);
        assertThat(send(uploadPath(RESTRICTED, digest, false), ticket, archive).statusCode()).isEqualTo(403);
        assertThat(send(uploadPath(SOURCE, digest, false), iam.portal(), archive).statusCode()).isEqualTo(401);
        assertThat(send(uploadPath(SOURCE, digest, false), null, archive).statusCode()).isEqualTo(401);
        assertThat(rowsFor(archive)).isZero();
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "AGENT_DIAGNOSTIC_M2_SIGNED_DIR", matches = ".+")
    @EnabledIfEnvironmentVariable(named = "AGENT_DIAGNOSTIC_M2_UNSIGNED_ZIP", matches = ".+")
    void importsTheThreeActualM2ProfilesAndTheOfficialBundleSample() throws Exception {
        Path source = Path.of(System.getenv("AGENT_DIAGNOSTIC_M2_SIGNED_DIR"));
        for (String profile : List.of("redacted", "full", "custom")) {
            byte[] raw = Files.readAllBytes(source.resolve(profile + ".zip"));
            var accepted = ok(post(TENANT_A, OPERATOR, SOURCE, raw, false));
            assertThat(accepted.path("trust").textValue()).isEqualTo("SIGNED");
            assertThat(accepted.path("profile").textValue()).isEqualTo(profile);
            assertThat(accepted.path("archiveSha256").textValue()).isEqualTo("sha256:" + Digest.sha256(raw));
            System.out.printf("DIAGNOSTIC_M2 profile=%s trust=SIGNED sha256=%s%n", profile, Digest.sha256(raw));
        }
        byte[] raw = Files.readAllBytes(Path.of(System.getenv("AGENT_DIAGNOSTIC_M2_UNSIGNED_ZIP")));
        var accepted = ok(post(TENANT_A, ADMIN, SOURCE, raw, true));
        var detail = ok(get(TENANT_A, ADMIN, SOURCE, accepted.path("importId").textValue()));
        assertThat(detail.path("trust").textValue()).isEqualTo("UNSIGNED_CONFIRMED");
        assertThat(detail.at("/report/app/appCode").asText()).isEqualTo("um-assistant");
        assertThat(detail.at("/report/app/releaseId").asText())
                .isEqualTo("sha256:8c8f0e13c0c54529991260b6a4deeb29ff248fbcbd55b387ebef707de5e79e14");
        System.out.printf("DIAGNOSTIC_M2 profile=redacted trust=UNSIGNED_CONFIRMED app=um-assistant sha256=%s%n",
                Digest.sha256(raw));
    }

    private static ObjectNode uniqueReport() {
        var report = report();
        report.withObject("/environment/fingerprint").put("nonce", UUID.randomUUID().toString())
                .put("modelEndpoint", "http://127.0.0.1:" + downstream.getLocalPort());
        return report;
    }

    private static long rowsFor(byte[] zip) {
        return db.queryForObject("SELECT count(*) FROM monitor.diagnostic_import WHERE archive_sha256=?",
                Long.class, "sha256:" + Digest.sha256(zip));
    }

    private static HttpResponse<String> post(String tenant, String principal, String source, byte[] archive, boolean confirm)
            throws Exception {
        String digest = Digest.sha256(archive);
        var expected = DiagnosticImportBinding.upload(source, digest, confirm);
        return send(uploadPath(source, digest, confirm), uploadTicket(tenant, principal, expected), archive);
    }

    private static HttpResponse<String> get(String tenant, String principal, String source, String id) throws Exception {
        String ticket = ticket(tenant, principal, DiagnosticImportBinding.DETAIL_ACTION, DiagnosticImportBinding.detail(source, id));
        return send("/admin/diagnostics/sources/" + source + "/imports/" + id, ticket, null);
    }

    private static String uploadPath(String source, String digest, boolean confirm) {
        return "/admin/diagnostics/sources/" + source + "/imports?archiveSha256=" + digest
                + "&confirmUnsigned=" + confirm;
    }

    private static String uploadTicket(String tenant, String principal, ResourceBinding resource) throws Exception {
        return ticket(tenant, principal, DiagnosticImportBinding.UPLOAD_ACTION, resource);
    }

    private static String ticket(String tenant, String principal, String action, ResourceBinding resource) throws Exception {
        iam.portalActor(new Actor(tenant, principal, Set.of("ADMIN", "DIAGNOSTIC_ADMIN"),
                Map.of("region", Set.of("A"), "dataLabels", Set.of("diagnostics"))));
        try (var issuer = iam.client("gateway")) {
            return issuer.exchange(iam.portal(), new ServiceCall("monitor", action, resource)).value();
        }
    }

    private static HttpRequest request(String path, String token, byte[] archive) {
        var request = HttpRequest.newBuilder(URI.create(endpoint + path)).timeout(Duration.ofSeconds(10));
        if (token != null) request.header("Authorization", "Bearer " + token);
        return archive == null ? request.GET().build()
                : request.header("Content-Type", "application/zip").POST(HttpRequest.BodyPublishers.ofByteArray(archive)).build();
    }

    private static HttpResponse<String> send(String path, String token, byte[] archive) throws Exception {
        return HTTP.send(request(path, token, archive), HttpResponse.BodyHandlers.ofString());
    }

    private static JsonNode ok(HttpResponse<String> response) {
        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        assertThat(response.headers().firstValue("Cache-Control")).contains("no-store");
        return Json.read(response.body()).path("data");
    }

    private static void rejected(HttpResponse<String> response, int status, String code) {
        assertThat(response.statusCode()).as(response.body()).isEqualTo(status);
        assertThat(Json.read(response.body()).path("code").textValue()).isEqualTo(code);
    }
}
