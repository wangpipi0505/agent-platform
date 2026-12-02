package cn.agentplatform.authority.identity;

import cn.agentplatform.authority.AuthorityException;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;

class BrowserLoginTest {
    private final SessionService sessions = mock(SessionService.class);
    private final AtomicReference<String> login = new AtomicReference<>("{\"code\":200,\"token\":\"directory-ticket\"}");
    private final AtomicReference<String> info = new AtomicReference<>("{\"code\":200,\"user\":{\"userName\":\"alice\",\"status\":\"0\"},\"roles\":[\"admin\"]}");
    private HttpServer directory;
    private BrowserLogin browser;

    @BeforeEach
    void start() throws Exception {
        directory = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        directory.createContext("/login", call -> {
            call.getRequestBody().readAllBytes();
            respond(call, login.get());
        });
        directory.createContext("/getInfo", call -> {
            assertThat(call.getRequestHeaders().getFirst("Authorization")).isEqualTo("Bearer directory-ticket");
            respond(call, info.get());
        });
        directory.createContext("/logout", call -> respond(call, "{\"code\":200}"));
        directory.createContext("/captchaImage", call -> respond(call,
                "{\"code\":200,\"captchaEnabled\":true,\"uuid\":\"challenge-1\",\"img\":\"abcd\"}"));
        directory.start();
        String base = "http://127.0.0.1:" + directory.getAddress().getPort();
        var properties = new IdentityProperties(true, base, null, "/system/apikeys/identity/self", "demo",
                "issuer", "aud", "gateway", "platform.access", "agent-platform", 2000, 3000, 600,
                Set.of(), "USER_MGMT", Map.of(), "0", "e2");
        browser = new BrowserLogin(properties, sessions);
    }

    @AfterEach
    void stop() { directory.stop(0); }

    @Test
    void signsOnlyTheSubjectReturnedByAuthenticatedDirectory() {
        when(sessions.sessionForBrowserSubject("alice")).thenReturn(Map.of("access_token", "platform-ticket"));
        assertThat(browser.login(new BrowserLogin.Credentials("input-alias", "password", "17", "challenge-1")))
                .containsEntry("access_token", "platform-ticket");
        verify(sessions).sessionForBrowserSubject("alice");
        verifyNoMoreInteractions(sessions);
    }

    @Test
    void invalidCredentialsNeverSign() {
        login.set("{\"code\":500,\"msg\":\"login rejected\"}");
        assertThatThrownBy(() -> browser.login(new BrowserLogin.Credentials("alice", "wrong", "", "")))
                .isInstanceOfSatisfying(AuthorityException.class, error -> assertThat(error.status()).isEqualTo(401));
        verifyNoInteractions(sessions);
    }

    @Test
    void invalidDirectorySessionNeverSigns() {
        info.set("{\"code\":401,\"user\":{\"userName\":\"alice\"}}");
        assertThatThrownBy(() -> browser.login(new BrowserLogin.Credentials("alice", "password", "", "")))
                .isInstanceOf(AuthorityException.class);
        verifyNoInteractions(sessions);
    }

    @Test
    void captchaReturnsOnlyTheBrowserFields() {
        assertThat(browser.captcha()).containsExactlyInAnyOrderEntriesOf(Map.of(
                "enabled", true, "challengeId", "challenge-1", "image", "abcd"));
    }

    private static void respond(com.sun.net.httpserver.HttpExchange call, String body) throws java.io.IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        call.sendResponseHeaders(200, bytes.length);
        try (var response = call.getResponseBody()) { response.write(bytes); }
    }
}
