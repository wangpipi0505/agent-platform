package cn.agentplatform.authority.api;

import cn.agentplatform.authority.decision.DelegatedAuthority;
import cn.agentplatform.authority.identity.BrowserLogin;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.Map;

import static org.hamcrest.Matchers.containsString;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class BrowserSessionControllerTest {
    private static final String ORIGIN = "https://test.example:18443";
    private static final String JSON = "{\"username\":\"alice\",\"password\":\"password\"}";

    private final BrowserLogin login = mock(BrowserLogin.class);
    private final DelegatedAuthority authority = mock(DelegatedAuthority.class);
    private MockMvc mvc;

    @BeforeEach
    void start() {
        mvc = MockMvcBuilders.standaloneSetup(new BrowserSessionController(login, authority, ORIGIN))
                .setControllerAdvice(new AuthorityErrorHandler()).build();
    }

    @Test
    void requiresTlsAndExactMutatingOrigin() throws Exception {
        for (var headers : new String[][]{{"http", ORIGIN}, {"https", "https://other.example"}, {"https", "null"}}) {
            mvc.perform(post("/auth/browser/login").header("X-Agent-Portal", "1")
                    .header("X-Forwarded-Proto", headers[0]).header("Origin", headers[1])
                    .contentType("application/json").content(JSON))
                    .andExpect(status().isForbidden());
        }
        verifyNoInteractions(login);
    }

    @Test
    void setsRestrictedCookieAndRevokesOnLogout() throws Exception {
        when(login.login(any())).thenReturn(Map.of("access_token", "signed.ticket", "expires_in", 300));
        mvc.perform(post("/auth/browser/login").header("X-Agent-Portal", "1")
                        .header("X-Forwarded-Proto", "https").header("Origin", ORIGIN)
                        .contentType("application/json").content(JSON))
                .andExpect(status().isNoContent())
                .andExpect(header().string("Set-Cookie", containsString("Path=/auth/browser")))
                .andExpect(header().string("Set-Cookie", containsString("Secure; HttpOnly; SameSite=Strict")))
                .andExpect(header().string("Cache-Control", "no-store"));
        var cookie = new jakarta.servlet.http.Cookie("__Secure-agent-portal", "signed.ticket");
        mvc.perform(get("/auth/browser/session").header("X-Agent-Portal", "1")
                        .header("X-Forwarded-Proto", "https").cookie(cookie))
                .andExpect(status().isOk()).andExpect(jsonPath("$.accessToken").value("signed.ticket"));
        verify(authority).validatePortalLogin("signed.ticket");
        mvc.perform(post("/auth/browser/logout").header("X-Agent-Portal", "1")
                        .header("X-Forwarded-Proto", "https").header("Origin", ORIGIN).cookie(cookie))
                .andExpect(status().isNoContent())
                .andExpect(header().string("Set-Cookie", containsString("Max-Age=0")));
        verify(authority).revokePortalLogin("signed.ticket");
    }
}
