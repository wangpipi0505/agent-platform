package cn.agentplatform.gateway.api;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mockStatic;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import cn.agentplatform.common.PlatformErrors;
import cn.agentplatform.common.ServiceTokens;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.junit.jupiter.SpringJUnitConfig;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

@SpringJUnitConfig(DevAuthentication.class)
@TestPropertySource(properties = {
    "agent.dev-auth=true",
    "agent.dev-lan-origin=http://192.0.2.10:15173",
    "agent.dev-lan-client=192.0.2.20"
})
class DevAuthenticationLanTest {
    @Autowired
    DevAuthentication controller;

    @Test
    void signsTheOriginalIdentityForTheConfiguredBrowserAndTrustedProxy() throws Exception {
        try (var tokens = mockStatic(ServiceTokens.class)) {
            tokens.when(() -> ServiceTokens.devUserToken(any(), eq(3600))).thenReturn("fixture-token");
            MockMvcBuilders.standaloneSetup(controller).setControllerAdvice(new PlatformErrors()).build()
                    .perform(lan("127.0.0.1", "192.0.2.20", "http://192.0.2.10:15173"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.user.principalId").value("developer-v12"))
                    .andExpect(jsonPath("$.data.user.roles[?(@ == 'ADMIN')]").exists());
        }
    }

    @Test
    void deniesOtherClientsCrossOriginUntrustedPeersAndDirectLocalHostClaims() throws Exception {
        var mvc = MockMvcBuilders.standaloneSetup(controller).setControllerAdvice(new PlatformErrors()).build();
        try (var tokens = mockStatic(ServiceTokens.class)) {
            tokens.when(() -> ServiceTokens.devUserToken(any(), eq(3600))).thenReturn("fixture-token");
            for (var request : new MockHttpServletRequestBuilder[]{
                    lan("127.0.0.1", "192.0.2.21", "http://192.0.2.10:15173"),
                    lan("127.0.0.1", "192.0.2.20", "http://192.0.2.99:15173"),
                    lan("192.0.2.20", "192.0.2.20", "http://192.0.2.10:15173"),
                    post("/auth/dev-token").with(r -> {
                        r.setRemoteAddr("192.0.2.20");
                        r.setServerName("localhost");
                        return r;
                    })
            }) {
                mvc.perform(request).andExpect(status().isForbidden())
                        .andExpect(jsonPath("$.data.accessToken").doesNotExist());
            }
        }
    }

    @Test
    void aSubnetAcceptsDifferentWorkstationsButRejectsExternalAndMalformedAddresses() throws Exception {
        var subnet = new DevAuthentication("http://192.0.2.10:15173", "192.0.2.0/24");
        var mvc = MockMvcBuilders.standaloneSetup(subnet).setControllerAdvice(new PlatformErrors()).build();
        try (var tokens = mockStatic(ServiceTokens.class)) {
            tokens.when(() -> ServiceTokens.devUserToken(any(), eq(3600))).thenReturn("fixture-token");
            for (String workstation : new String[]{"192.0.2.10", "192.0.2.20", "192.0.2.119"}) {
                mvc.perform(lan("127.0.0.1", workstation, "http://192.0.2.10:15173"))
                        .andExpect(status().isOk())
                        .andExpect(jsonPath("$.data.user.principalId").value("developer-v12"));
            }
            for (String source : new String[]{"192.0.3.20", "192.0.2.300", "192.0.2.20, 192.0.2.119"}) {
                mvc.perform(lan("127.0.0.1", source, "http://192.0.2.10:15173"))
                        .andExpect(status().isForbidden())
                        .andExpect(jsonPath("$.data.accessToken").doesNotExist());
            }
        }
    }

    private MockHttpServletRequestBuilder lan(String peer, String client, String origin) {
        // The remote peer is the immediate TCP connection, while the configured proxy overwrites its client header.
        return post("/auth/dev-token")
                .header("X-Agent-E2-Client", client)
                .header("Origin", origin)
                .with(r -> {
                    r.setRemoteAddr(peer);
                    r.setServerName("192.0.2.10");
                    r.setServerPort(15173);
                    return r;
                });
    }
}
