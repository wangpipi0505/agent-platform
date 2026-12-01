package cn.agentplatform.monitor.infra;

import cn.agentplatform.common.Actor;
import cn.agentplatform.common.ServiceTokens;
import cn.agentplatform.common.authority.AuthorityContext;
import cn.agentplatform.common.authority.ConsoleReadRoutes;
import cn.agentplatform.common.authority.CurrentAuthorityClient;
import cn.agentplatform.common.authority.ServiceRoutePolicy;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/** Carries the monitor's verified read grant into the exact statistics and operations projections. */
@Component
public final class ConsoleReadSources {
    private final boolean iam;
    private final ObjectProvider<CurrentAuthorityClient> authority;
    private final ServiceRoutePolicy routes = new ServiceRoutePolicy();

    public ConsoleReadSources(@Value("${agent.security.mode:dev-hmac}") String mode,
                              ObjectProvider<CurrentAuthorityClient> authority) {
        iam = "iam".equals(mode);
        this.authority = authority;
    }

    public String token(String target, String method, String template) {
        if (!iam) return ServiceTokens.issue(Actor.current());
        var current = AuthorityContext.current();
        var call = ConsoleReadRoutes.upstreamCall(routes, current, target, method, template);
        return authority.getObject().forward(current, call).value();
    }
}
