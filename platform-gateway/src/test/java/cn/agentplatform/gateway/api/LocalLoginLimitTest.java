package cn.agentplatform.gateway.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import cn.agentplatform.common.PlatformErrors;
import cn.agentplatform.common.ServiceTokens;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

class LocalLoginLimitTest {
    private long now;
    private final JdbcTemplate db = mock(JdbcTemplate.class);
    private final MockMvc mvc = MockMvcBuilders.standaloneSetup(new LocalAuthentication(db, () -> now))
            .setControllerAdvice(new PlatformErrors()).build();

    @Test
    void fifthFailureLocksEvenUnknownAccountsAndAuditsWithoutPassword() throws Exception {
        Logger logger = (Logger) LoggerFactory.getLogger(LocalLoginLimiter.class);
        var events = new ListAppender<ILoggingEvent>();
        events.start();
        logger.addAppender(events);
        try {
            for (int i = 1; i <= 6; i++) {
                mvc.perform(post("/auth/login").contentType("application/json")
                                .header("X-Forwarded-For", "192.0.2." + i)
                                .content("{\"username\":\" missing \",\"password\":\"private-test-input\"}"))
                        .andExpect(status().is(i < 5 ? 401 : 429))
                        .andExpect(jsonPath("$.code").value(i < 5 ? "ACCOUNT_INVALID" : "LOGIN_RATE_LIMITED"));
            }
            verify(db, times(5)).queryForList(anyString(), eq("missing"));
        } finally {
            logger.detachAppender(events);
            events.stop();
        }
        assertThat(events.list.stream().map(ILoggingEvent::getFormattedMessage).toList().toString()).contains("LOCAL_LOGIN_LOCKED", "LOCAL_LOGIN_BLOCKED")
                .doesNotContain("private-test-input");
    }

    private int login(String user, String ip, String password) throws Exception {
        return mvc.perform(post("/auth/login").contentType("application/json")
                        .with(request -> { request.setRemoteAddr(ip); return request; })
                        .content("{\"username\":\"" + user + "\",\"password\":\"" + password + "\"}"))
                .andReturn().getResponse().getStatus();
    }

    @Test
    void lockLastsFromFifthFailureAndDoesNotExtendOnBlockedAttempts() throws Exception {
        account();
        for (int i = 0; i < 4; i++) assertThat(login("alice", "127.0.0.1", "bad")).isEqualTo(401);
        now += 899_000;
        assertThat(login("alice", "127.0.0.1", "bad")).isEqualTo(429);
        now += 899_999;
        assertThat(login(" alice ", "127.0.0.1", "u18-vector")).isEqualTo(429);
        assertThat(login("bob", "127.0.0.1", "bad")).isEqualTo(401);
        assertThat(login("alice", "127.0.0.2", "bad")).isEqualTo(401);
        now++;
        try (var tokens = mockStatic(ServiceTokens.class)) {
            tokens.when(() -> ServiceTokens.localUserToken(any(), eq(1L), eq(3600))).thenReturn("test");
            assertThat(login("alice", "127.0.0.1", "u18-vector")).isEqualTo(200);
        }
    }

    @Test
    void slidingWindowDropsOnlyExpiredFailures() throws Exception {
        assertThat(login("alice", "127.0.0.1", "bad")).isEqualTo(401);
        now += 1000;
        for (int i = 0; i < 3; i++) assertThat(login("alice", "127.0.0.1", "bad")).isEqualTo(401);
        now += 899_000;
        assertThat(login("alice", "127.0.0.1", "bad")).isEqualTo(401);
        assertThat(login("alice", "127.0.0.1", "bad")).isEqualTo(429);
    }

    @Test
    void successfulLoginClearsEarlierFailures() throws Exception {
        account();
        for (int i = 0; i < 4; i++) assertThat(login("alice", "127.0.0.1", "bad")).isEqualTo(401);
        try (var tokens = mockStatic(ServiceTokens.class)) {
            tokens.when(() -> ServiceTokens.localUserToken(any(), eq(1L), eq(3600))).thenReturn("test");
            assertThat(login("alice", "127.0.0.1", "u18-vector")).isEqualTo(200);
        }
        for (int i = 0; i < 4; i++) assertThat(login("alice", "127.0.0.1", "bad")).isEqualTo(401);
        assertThat(login("alice", "127.0.0.1", "bad")).isEqualTo(429);
    }

    @Test
    void concurrentAttemptsCheckCredentialsAtMostFiveTimes() throws Exception {
        try (var pool = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
            var attempts = new java.util.ArrayList<java.util.concurrent.Future<Integer>>();
            for (int i = 0; i < 12; i++) attempts.add(pool.submit(() -> login("missing", "127.0.0.1", "bad")));
            var statuses = new java.util.ArrayList<Integer>();
            for (var attempt : attempts) statuses.add(attempt.get());
            assertThat(statuses).containsOnly(401, 429);
            assertThat(java.util.Collections.frequency(statuses, 401)).isEqualTo(4);
            verify(db, times(5)).queryForList(anyString(), eq("missing"));
        }
    }

    @Test
    void successAuditFollowsIssuanceAndNeverContainsCredentials() throws Exception {
        account();
        Logger logger = (Logger) LoggerFactory.getLogger(LocalAuthentication.class);
        var events = new ListAppender<ILoggingEvent>();
        events.start();
        logger.addAppender(events);
        try (var tokens = mockStatic(ServiceTokens.class);
                var trace = org.slf4j.MDC.putCloseable("traceId", "login-audit-test")) {
            tokens.when(() -> ServiceTokens.localUserToken(any(), eq(1L), eq(3600)))
                    .thenThrow(new cn.agentplatform.common.PlatformException(503, "UNAVAILABLE", "签发失败"))
                    .thenReturn("private-issued-token");
            assertThat(login("alice", "127.0.0.1", "u18-vector")).isEqualTo(503);
            assertThat(events.list).isEmpty();
            assertThat(login("alice", "127.0.0.1", "u18-vector")).isEqualTo(200);
            assertThat(events.list).hasSize(1);
            assertThat(events.list.getFirst().getFormattedMessage())
                    .contains("本地登录成功", "principal=alice", "tenant=test", "traceId=login-audit-test")
                    .doesNotContain("u18-vector", "private-issued-token");
        } finally {
            logger.detachAppender(events);
            events.stop();
        }
    }

    private void account() {
        when(db.queryForList(anyString(), eq("alice"))).thenReturn(List.of(Map.of(
                "id", 1L, "tenant_id", "test", "principal_id", "alice", "roles", "BUILDER",
                "credential_salt", "0123456789abcdef0123456789abcdef",
                "credential_hash", "9a19fad3b53bac1dd0cbe7d48140f9cc3ef7bdbf1c62df7e574bf545d273be17")));
    }
}
