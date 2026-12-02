package cn.agentplatform.authority.api;

import cn.agentplatform.authority.AuthorityException;
import cn.agentplatform.authority.decision.DelegatedAuthority;
import cn.agentplatform.authority.identity.BrowserLogin;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseCookie;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.net.URI;
import java.time.Duration;
import java.util.Map;

@RestController
@RequestMapping("/auth/browser")
public final class BrowserSessionController {
    private static final String COOKIE = "__Secure-agent-portal";
    private static final String COOKIE_PATH = "/auth/browser";
    private static final String CLIENT_HEADER = "X-Agent-Portal";

    private final BrowserLogin browser;
    private final DelegatedAuthority authority;
    private final String origin;

    public BrowserSessionController(BrowserLogin browser, DelegatedAuthority authority,
                                    @Value("${agent.authority.browser-origin:}") String origin) {
        this.browser = browser;
        this.authority = authority;
        this.origin = origin;
        if (!origin.isBlank()) {
            URI uri = URI.create(origin);
            if (!"https".equals(uri.getScheme()) || uri.getHost() == null
                    || !origin.equals("https://" + uri.getRawAuthority()) || uri.getUserInfo() != null) {
                throw new IllegalArgumentException("agent.authority.browser-origin 必须为 HTTPS origin");
            }
        }
    }

    @GetMapping("/captcha")
    public ResponseEntity<Map<String, Object>> captcha(HttpServletRequest request) {
        requireBrowser(request, false);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(browser.captcha());
    }

    @PostMapping("/login")
    public ResponseEntity<Void> login(HttpServletRequest request, @RequestBody BrowserLogin.Credentials credentials,
                                      @CookieValue(name = COOKIE, required = false) String previous) {
        requireBrowser(request, true);
        var signed = browser.login(credentials);
        if (usable(previous)) revokeIfValid(previous);
        String token = (String) signed.get("access_token");
        long maxAge = ((Number) signed.get("expires_in")).longValue();
        return withCookie(token, maxAge);
    }

    @GetMapping("/session")
    public ResponseEntity<Map<String, String>> session(HttpServletRequest request,
                                                       @CookieValue(name = COOKIE, required = false) String token) {
        requireBrowser(request, false);
        if (!usable(token)) throw AuthorityException.invalidClient("browser_session_required");
        try {
            authority.validatePortalLogin(token);
        } catch (AuthorityException error) {
            if (error.status() == 503) throw error;
            throw AuthorityException.invalidClient("browser_session_invalid");
        }
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(Map.of("accessToken", token));
    }

    @PostMapping("/logout")
    public ResponseEntity<Void> logout(HttpServletRequest request,
                                       @CookieValue(name = COOKIE, required = false) String token) {
        requireBrowser(request, true);
        if (usable(token)) revokeIfValid(token);
        return withCookie("", 0);
    }

    private void requireBrowser(HttpServletRequest request, boolean mutates) {
        String suppliedOrigin = request.getHeader("Origin");
        // The browser-facing TLS proxy overwrites this header. Authority is bound to loopback.
        if (origin.isBlank() || !"https".equals(request.getHeader("X-Forwarded-Proto"))
                || !"1".equals(request.getHeader(CLIENT_HEADER))
                || ((mutates || suppliedOrigin != null) && !origin.equals(suppliedOrigin))) {
            throw AuthorityException.denied("browser_origin_denied");
        }
    }

    private void revokeIfValid(String token) {
        try {
            authority.revokePortalLogin(token);
        } catch (AuthorityException error) {
            if (error.status() >= 500) throw error;
        }
    }

    private static boolean usable(String token) {
        return token != null && token.matches("[A-Za-z0-9_.-]{1,16384}");
    }

    private static ResponseEntity<Void> withCookie(String token, long seconds) {
        String cookie = ResponseCookie.from(COOKIE, token).path(COOKIE_PATH)
                .secure(true).httpOnly(true).sameSite("Strict").maxAge(Duration.ofSeconds(seconds))
                .build().toString();
        return ResponseEntity.noContent().cacheControl(CacheControl.noStore())
                .header(HttpHeaders.SET_COOKIE, cookie).build();
    }
}
