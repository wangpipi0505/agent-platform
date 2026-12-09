package cn.agentplatform.skill.application;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import cn.agentplatform.common.Json;
import cn.agentplatform.common.PlatformException;
import cn.agentplatform.common.authority.CurrentAuthorityClient;
import cn.agentplatform.common.authority.PluginResourceRoutes;
import cn.agentplatform.common.authority.ServiceTicket;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsServer;
import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.ObjectProvider;

class PluginSourceRemoteWiringTest {
    private static final String TENANT = "fixture-tenant";

    @TempDir Path temp;

    @Test
    void registryReadsApprovedHttpsManifestAndRejectsRedirectAndOtherTenants() throws Exception {
        SSLContext trust = fixtureTls();
        var server = HttpsServer.create(loopback(), 0);
        server.setHttpsConfigurator(new HttpsConfigurator(trust));
        var hits = new AtomicInteger();
        server.createContext("/plugins.json", exchange -> {
            hits.incrementAndGet();
            reply(exchange, Map.of("plugins", List.of(Map.of("code", "https-source", "name", "HTTPS fixture",
                    "version", "3.2.1", "capabilities", List.of()))));
        });
        server.createContext("/redirect", exchange -> {
            exchange.getResponseHeaders().add("Location", "/plugins.json");
            exchange.sendResponseHeaders(302, -1);
            exchange.close();
        });
        server.start();
        String origin = "https://127.0.0.1:" + server.getAddress().getPort();
        String manifest = origin + "/plugins.json";
        String redirect = origin + "/redirect";
        try (var http = HttpClient.newBuilder().sslContext(trust).followRedirects(HttpClient.Redirect.NEVER).build()) {
            var scanner = new ConfiguredPluginSourceScanner("", "",
                    Json.write(Map.of(TENANT, List.of(manifest, redirect))), "", provider(null), mock(PluginCapabilityResolver.class), http);
            assertEquals("https-source", scanner.scan(TENANT, 1, "REGISTRY", manifest, 1).getFirst().code());
            assertEquals("PLUGIN_SOURCE_READ_FAILED", assertThrows(PlatformException.class,
                    () -> scanner.scan(TENANT, 1, "REGISTRY", redirect, 2)).code());
            assertEquals("PLUGIN_SOURCE_READ_FAILED", assertThrows(PlatformException.class,
                    () -> scanner.scan("other-tenant", 1, "REGISTRY", manifest, 1)).code());
            assertEquals(1, hits.get());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void capabilityPackageUsesFixedVersionAndWorkloadTicketAndValidatesPublishedSkill() throws Exception {
        var server = HttpServer.create(loopback(), 0);
        var hits = new AtomicInteger();
        String digest = "a".repeat(64);
        server.createContext("/internal/capability-packages/fixture-package/plugin-source", exchange -> {
            hits.incrementAndGet();
            assertEquals("Bearer package-fixture-ticket", exchange.getRequestHeaders().getFirst("Authorization"));
            assertEquals("version=1.0.0&tenant=" + TENANT, exchange.getRequestURI().getRawQuery());
            reply(exchange, Map.of("code", "OK", "data", Map.of("packageId", "fixture-package", "version", "1.0.0",
                    "sha256", "b".repeat(64), "bindings", List.of(Map.of("skillCode", "published-fixture", "version", 1, "sha256", digest)))));
        });
        server.start();
        var authority = mock(CurrentAuthorityClient.class);
        when(authority.client(PluginResourceRoutes.packageSource(TENANT, "fixture-package", "1.0.0")))
                .thenReturn(new ServiceTicket("package-fixture-ticket", Instant.now().plusSeconds(10), null));
        var capabilities = mock(PluginCapabilityResolver.class);
        try (var http = HttpClient.newHttpClient()) {
            var scanner = new ConfiguredPluginSourceScanner("", "", "",
                    "http://127.0.0.1:" + server.getAddress().getPort(), provider(authority), capabilities, http);
            var actual = scanner.scan(TENANT, 1, "CAPABILITY_PACKAGE", "fixture-package@1.0.0", 1).getFirst();
            assertEquals("fixture-package", actual.code());
            assertEquals("1.0.0", actual.version());
            assertEquals(List.of(Map.of("type", "SKILL", "ref", "published-fixture@1", "digest", digest)), actual.capabilities());
            verify(capabilities).resolve(TENANT, "SKILL", "published-fixture@1", digest, false);
            assertEquals(1, hits.get());
        } finally {
            server.stop(0);
        }
    }

    private SSLContext fixtureTls() throws Exception {
        Path store = temp.resolve("registry.p12");
        String keytool = System.getProperty("os.name").startsWith("Windows") ? "keytool.exe" : "keytool";
        String tool = Path.of(System.getProperty("java.home"), "bin", keytool).toString();
        var process = new ProcessBuilder(tool, "-genkeypair", "-alias", "fixture", "-keyalg", "RSA", "-keysize", "2048",
                "-validity", "30", "-dname", "CN=127.0.0.1", "-ext", "SAN=ip:127.0.0.1", "-storetype", "PKCS12",
                "-keystore", store.toString(), "-storepass", "fixture-pass").redirectErrorStream(true).start();
        String output;
        try (var stdout = process.getInputStream()) {
            output = new String(stdout.readAllBytes(), StandardCharsets.UTF_8);
        }
        assertEquals(0, process.waitFor(), output);
        var keys = KeyStore.getInstance("PKCS12");
        var password = "fixture-pass".toCharArray();
        try (var bytes = Files.newInputStream(store)) { keys.load(bytes, password); }
        var keyManagers = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        keyManagers.init(keys, password);
        var trustManagers = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        trustManagers.init(keys);
        var ssl = SSLContext.getInstance("TLS");
        ssl.init(keyManagers.getKeyManagers(), trustManagers.getTrustManagers(), null);
        return ssl;
    }

    private static InetSocketAddress loopback() {
        return new InetSocketAddress("127.0.0.1", 0);
    }

    private static void reply(HttpExchange exchange, Object response) throws java.io.IOException {
        byte[] json = Json.write(response).getBytes(StandardCharsets.UTF_8);
        exchange.sendResponseHeaders(200, json.length);
        try (var body = exchange.getResponseBody()) { body.write(json); }
    }

    @SuppressWarnings("unchecked")
    private static ObjectProvider<CurrentAuthorityClient> provider(CurrentAuthorityClient client) {
        var provider = (ObjectProvider<CurrentAuthorityClient>) mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(client);
        return provider;
    }
}
