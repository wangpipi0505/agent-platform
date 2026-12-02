package cn.agentplatform.authority.identity;

import cn.agentplatform.authority.AuthorityException;
import cn.agentplatform.common.Json;
import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Map;

@Component
public final class BrowserLogin {
    private static final int MAX_DIRECTORY_RESPONSE = 512 * 1024;

    private final IdentityProperties properties;
    private final SessionService sessions;
    private final HttpClient http;

    public BrowserLogin(IdentityProperties properties, SessionService sessions) {
        this.properties = properties;
        this.sessions = sessions;
        this.http = HttpClient.newBuilder()
                .connectTimeout(Duration.ofMillis(properties.connectTimeoutMs()))
                .followRedirects(HttpClient.Redirect.NEVER).build();
    }

    public Map<String, Object> captcha() {
        JsonNode challenge = requireSuccess(send("/captchaImage", null, null), false);
        JsonNode enable = challenge.get("captchaEnabled");
        if (enable == null || !enable.isBoolean()) throw unavailable();
        if (!enable.booleanValue()) return Map.of("enabled", false);
        String id = challenge.path("uuid").asText("");
        String image = challenge.path("img").asText("");
        if (!id.matches("[A-Za-z0-9_-]{1,128}") || image.isBlank()
                || !image.matches("[A-Za-z0-9+/=]+")) throw unavailable();
        return Map.of("enabled", true, "challengeId", id, "image", image);
    }

    public Map<String, Object> login(Credentials input) {
        if (input == null || !nonblank(input.username(), 128) || !nonblank(input.password(), 256)
                || !bounded(input.code(), 32) || !bounded(input.challengeId(), 128)) {
            throw AuthorityException.invalidRequest("请检查账号、密码和验证码", "browser_login_fields");
        }
        var request = Map.of("username", input.username(), "password", input.password(),
                "code", textOrEmpty(input.code()), "uuid", textOrEmpty(input.challengeId()));
        JsonNode result = requireSuccess(send("/login", request, null), true);
        String directoryToken = result.path("token").asText("");
        if (!directoryToken.matches("[A-Za-z0-9._~-]{1,8192}")) throw unavailable();
        try {
            JsonNode info = requireSuccess(send("/getInfo", null, directoryToken), true);
            if (info.path("isPasswordExpired").asBoolean(false)) {
                throw new AuthorityException(403, "PORTAL_PASSWORD_EXPIRED",
                        "账号密码已过期，请在用户管理系统更新后登录", "browser_password_expired");
            }
            JsonNode user = info.path("user");
            String subject = user.path("userName").asText("");
            if (!nonblank(subject, 128) || !properties.activeStatus().equals(user.path("status").textValue())) {
                throw rejected();
            }
            // The authenticated directory session supplies the name. Lookup supplies the live, scoped identity.
            return sessions.sessionForBrowserSubject(subject);
        } finally {
            try {
                send("/logout", Map.of(), directoryToken);
            } catch (AuthorityException unavailable) {
                // Only the directory knows this transient token. The platform session is revoked independently.
            }
        }
    }

    private JsonNode send(String path, Map<String, String> body, String token) {
        if (!properties.enabled()) throw unavailable();
        try {
            var request = HttpRequest.newBuilder(URI.create(properties.url() + path))
                    .timeout(Duration.ofMillis(properties.readTimeoutMs()))
                    .header("Accept", "application/json");
            if (token != null) request.header("Authorization", "Bearer " + token);
            if (body != null) request.header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(Json.write(body)));
            var result = http.send(request.build(), HttpResponse.BodyHandlers.ofInputStream());
            try (var stream = result.body()) {
                if (result.statusCode() == 401 || result.statusCode() == 403) throw rejected();
                if (result.statusCode() != 200) throw unavailable();
                byte[] bytes = stream.readNBytes(MAX_DIRECTORY_RESPONSE + 1);
                if (bytes.length == 0 || bytes.length > MAX_DIRECTORY_RESPONSE) throw unavailable();
                return Json.read(new String(bytes, java.nio.charset.StandardCharsets.UTF_8));
            }
        } catch (AuthorityException error) {
            throw error;
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw unavailable();
        } catch (IOException | RuntimeException error) {
            throw unavailable();
        }
    }

    private static JsonNode requireSuccess(JsonNode response, boolean authentication) {
        if (!response.isObject() || !response.path("code").isIntegralNumber()) throw unavailable();
        if (response.path("code").intValue() != 200) throw authentication ? rejected() : unavailable();
        return response;
    }

    private static String textOrEmpty(String value) { return value == null ? "" : value; }
    private static boolean bounded(String value, int size) { return value == null || value.length() <= size; }
    private static boolean nonblank(String value, int size) {
        return value != null && !value.isBlank() && value.length() <= size;
    }

    private static AuthorityException rejected() {
        return new AuthorityException(401, "PORTAL_LOGIN_DENIED", "账号、密码或验证码有误，或账号当前不可用", "browser_login_denied");
    }

    private static AuthorityException unavailable() {
        return new AuthorityException(503, "IAM_IDENTITY_UNAVAILABLE", "身份服务暂不可用，请稍后重试", "browser_directory_unavailable");
    }

    public record Credentials(String username, String password, String code, String challengeId) {
        @Override
        public String toString() { return "BrowserLogin.Credentials[redacted]"; }
    }
}
