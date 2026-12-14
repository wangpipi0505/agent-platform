package cn.agentplatform.gateway.api;

import cn.agentplatform.common.*;

import jakarta.servlet.http.HttpServletRequest;
import java.net.URI;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.web.bind.annotation.*;

import java.util.*;

/** 仅限开发环境。局域网入口须额外声明浏览器来源和由本机代理验证的客户端。 */
@RestController
@ConditionalOnProperty(name = "agent.dev-auth", havingValue = "true")
public class DevAuthentication {
    private static final Set<String> LOCAL_HOSTS = Set.of("127.0.0.1", "localhost", "::1", "0:0:0:0:0:0:0:1");
    private final String lanOrigin;
    private final String lanAuthority;
    private final String lanClient;

    public DevAuthentication(@Value("${agent.dev-lan-origin:}") String lanOrigin,
                             @Value("${agent.dev-lan-client:}") String lanClient) {
        this.lanOrigin = lanOrigin;
        this.lanClient = lanClient;
        var source = URI.create(lanOrigin);
        this.lanAuthority = source.getAuthority();
        if (!lanOrigin.isEmpty() || !lanClient.isEmpty()) {
            if (source.getHost() == null || source.getPort() < 1 || source.getPort() > 65535
                    || !Set.of("http", "https").contains(Objects.toString(source.getScheme(), ""))
                    || !lanOrigin.equals(source.getScheme() + "://" + source.getHost() + ":" + source.getPort())
                    || !lanClient.matches("(?:[0-9]{1,3}\\.){3}[0-9]{1,3}")) {
                throw new IllegalArgumentException("开发环境局域网配置须包含完整来源和单个客户端 IPv4 地址");
            }
        }
    }

    @PostMapping("/auth/dev-token")
    public Object token(HttpServletRequest request) {
        String host = request.getServerName();
        boolean localPeer = LOCAL_HOSTS.contains(request.getRemoteAddr());
        boolean localRequest = LOCAL_HOSTS.contains(host);
        // 只接受回环代理转发的客户端标识。E2 入口用 TCP 来源覆盖该字段，浏览器原始 Host 和 Origin 均须匹配。
        boolean allowedLan = lanAuthority != null && lanAuthority.equals(host + ":" + request.getServerPort())
                && lanOrigin.equals(request.getHeader("Origin"))
                && lanClient.equals(request.getHeader("X-Agent-E2-Client"));
        if (!localPeer || !(localRequest || allowedLan))
            throw new PlatformException(403, "DEV_AUTH_LOCAL_ONLY", "开发身份仅供本机使用");
        Actor actor =
                new Actor(
                        "local-v12",
                        "developer-v12",
                        Set.of("ADMIN", "EDITOR", "APPROVER"),
                        // 使用原开发身份及固定权限，局域网入口也不接受客户端声明的权限。
                        Map.of("region", Set.of("LOCAL")));
        return ApiResponse.ok(
                Map.of(
                        "accessToken",
                        ServiceTokens.devUserToken(actor, 3600),
                        "tokenType",
                        "Bearer",
                        "expiresIn",
                        3600,
                        "user",
                        Map.of(
                                "tenantId",
                                actor.tenantId(),
                                "principalId",
                                actor.principalId(),
                                "name",
                                "本地开发者",
                                "roles",
                                actor.roles())));
    }
}
