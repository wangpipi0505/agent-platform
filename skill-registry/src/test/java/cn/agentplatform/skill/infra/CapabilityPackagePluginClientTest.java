package cn.agentplatform.skill.infra;

import cn.agentplatform.common.ApiResponse;
import cn.agentplatform.common.CapabilityPluginSource;
import cn.agentplatform.common.Json;
import cn.agentplatform.common.PlatformException;
import cn.agentplatform.common.authority.CapabilityPackageSourceCalls;
import cn.agentplatform.common.authority.CurrentAuthorityClient;
import cn.agentplatform.common.authority.ServiceTicket;
import cn.agentplatform.skill.application.CapabilityPackagePluginScanner;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.StaticListableBeanFactory;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class CapabilityPackagePluginClientTest {
    @Test
    void scannerUsesTheFixedWorkloadCallAndChecksTheReplyBeforePublishing() throws Exception {
        var selector = CapabilityPackageSourceCalls.selector("platform-docs@1.0.0");
        var authority = mock(CurrentAuthorityClient.class);
        when(authority.client(CapabilityPackageSourceCalls.read("test-tenant", selector)))
                .thenReturn(new ServiceTicket("local-fixture-proof", Instant.now().plusSeconds(20), null));
        var beans = new StaticListableBeanFactory(Map.of("authority", authority));
        var pin = new CapabilityPluginSource.SkillPin("doc_docx_read", 2, 17, "a".repeat(64));
        var source = new CapabilityPluginSource(8, selector.id(), selector.version(), "b".repeat(64), List.of(pin, pin));
        var received = new AtomicReference<String>();
        var status = new AtomicInteger(200);
        var targetHits = new AtomicInteger();
        var body = new AtomicReference<>(Json.write(ApiResponse.ok(source)));
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/internal/capability-packages/platform-docs/plugin-source", exchange -> {
            try (exchange) {
                received.set(exchange.getRequestURI() + " " + exchange.getRequestHeaders().getFirst("Authorization"));
                exchange.getResponseHeaders().add("Location", "/other-endpoint");
                byte[] payload = body.get().getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(status.get(), payload.length);
                exchange.getResponseBody().write(payload);
            }
        });
        server.createContext("/other-endpoint", exchange -> {
            try (exchange) {
                targetHits.incrementAndGet();
                exchange.sendResponseHeaders(200, -1);
            }
        });
        server.start();
        try {
            var client = new CapabilityPackagePluginClient(beans.getBeanProvider(CurrentAuthorityClient.class),
                    "http://127.0.0.1:" + server.getAddress().getPort());
            var scanner = new CapabilityPackagePluginScanner(client, false, "iam");
            var plugins = scanner.scan("test-tenant", 1, "CAPABILITY_PACKAGE", "platform-docs@1.0.0", 1);
            assertThat(received.get()).isEqualTo(selector.path() + " Bearer local-fixture-proof");
            assertThat(plugins).singleElement().satisfies(plugin -> {
                assertThat(plugin.capabilities()).containsExactly(Map.of("type", "SKILL", "ref", "doc_docx_read@2",
                        "digest", "a".repeat(64)));
                assertThat(plugin.manifest()).containsEntry("packageSha256", "b".repeat(64)).doesNotContainKey("demo");
            });
            body.set(Json.write(ApiResponse.ok(new CapabilityPluginSource(8, selector.id(), "1.0.1",
                    "b".repeat(64), List.of(pin)))));
            assertThatThrownBy(() -> client.read("test-tenant", selector)).isInstanceOf(PlatformException.class);
            status.set(302);
            assertThatThrownBy(() -> client.read("test-tenant", selector)).isInstanceOf(PlatformException.class);
            assertThat(targetHits.get()).isZero();
            status.set(200);
            body.set("s".repeat(256 * 1024 + 1));
            assertThatThrownBy(() -> client.read("test-tenant", selector)).isInstanceOf(PlatformException.class);
        } finally {
            server.stop(0);
        }
    }

    @Test
    void officialDiscoveryRejectsMissingAdaptersAndDoesNotFallBackToDemo() {
        var beans = new StaticListableBeanFactory();
        var client = new CapabilityPackagePluginClient(beans.getBeanProvider(CurrentAuthorityClient.class),
                "http://127.0.0.1:18081");
        var scanner = new CapabilityPackagePluginScanner(client, false, "iam");
        assertThatThrownBy(() -> scanner.scan("test-tenant", 1, "REGISTRY", "fixture://demo", 1))
                .isInstanceOf(PlatformException.class);
        assertThatThrownBy(() -> scanner.scan("test-tenant", 1, "CAPABILITY_PACKAGE", "platform-docs@1.0.0", 1))
                .isInstanceOf(PlatformException.class);
        var dev = new CapabilityPackagePluginScanner(client, true, "iam");
        assertThat(dev.scan("test-tenant", 1, "CAPABILITY_PACKAGE", "demo://old", 1))
                .singleElement().satisfies(plugin -> assertThat(plugin.manifest()).containsEntry("demo", true));
    }
}
