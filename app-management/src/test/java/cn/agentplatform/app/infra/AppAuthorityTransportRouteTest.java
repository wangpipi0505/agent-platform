package cn.agentplatform.app.infra;

import cn.agentplatform.common.authority.ServiceRoutePolicy;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.test.util.ReflectionTestUtils;

import java.net.URI;

import static org.assertj.core.api.Assertions.assertThat;

class AppAuthorityTransportRouteTest {
    @Test
    void literalBuiltinCatalogUsesItsOwnActionAndOtherCodesKeepMetadataRead() {
        String skill = "http://127.0.0.1:18083";
        var authority = new StaticListableBeanFactory()
                .getBeanProvider(cn.agentplatform.common.authority.CurrentAuthorityClient.class);
        var transport = new AppAuthorityTransport(skill, "http://127.0.0.1:18084", "http://127.0.0.1:18082",
                "http://127.0.0.1:18085", authority);
        var builtin = endpoint(transport, skill, "/internal/skills/builtin?appCode=pilot");
        var ordinary = endpoint(transport, skill, "/internal/skills/document");
        var sameCode = endpoint(transport, skill, "/internal/skills/builtin?version=1");
        assertThat(builtin.action()).isEqualTo("skill.builtin.read");
        assertThat(ordinary.action()).isEqualTo("skill.metadata.read");
        assertThat(sameCode.action()).isEqualTo("skill.metadata.read");
    }

    private static ServiceRoutePolicy.Route endpoint(AppAuthorityTransport transport, String origin, String path) {
        Object match = ReflectionTestUtils.invokeMethod(transport, "endpoint", origin, URI.create(path), "GET");
        return ReflectionTestUtils.invokeMethod(match, "route");
    }
}
