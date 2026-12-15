package cn.agentplatform.common.authority;

import cn.agentplatform.common.PlatformException;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class CapabilityPackageSourceCallsTest {
    @Test
    void onlyAnExactPackageSelectorIsAccepted() {
        var selector = CapabilityPackageSourceCalls.selector("platform-docs@1.0.0");
        assertThat(selector.id()).isEqualTo("platform-docs");
        assertThat(selector.version()).isEqualTo("1.0.0");
        for (var location : new String[]{"platform-docs", "platform-docs@latest", "https://local/platform-docs@1.0.0",
                "platform-docs@1.0.0?tenant=other", "platform-docs@1.0.0/next"}) {
            assertThatThrownBy(() -> CapabilityPackageSourceCalls.selector(location))
                    .isInstanceOf(PlatformException.class);
        }
    }

    @Test
    void verifiedWorkloadResourceBindsTenantPackageAndVersionIndependently() {
        var selected = new CapabilityPackageSourceCalls.Selector("platform-docs", "1.0.0");
        var call = CapabilityPackageSourceCalls.read("isolated-a", selected);
        assertThat(CapabilityPackageSourceCalls.tenant(call, selected)).isEqualTo("isolated-a");
        assertThat(call).isNotEqualTo(CapabilityPackageSourceCalls.read("isolated-b", selected));
        assertThatThrownBy(() -> CapabilityPackageSourceCalls.tenant(call,
                new CapabilityPackageSourceCalls.Selector("platform-docs", "1.0.1")))
                .isInstanceOf(PlatformException.class);
        assertThatThrownBy(() -> CapabilityPackageSourceCalls.tenant(call,
                new CapabilityPackageSourceCalls.Selector("other-docs", "1.0.0")))
                .isInstanceOf(PlatformException.class);
        var relabeled = new ServiceCall("app", CapabilityPackageSourceCalls.ACTION,
                new ResourceBinding(call.resource().kind(), "isolated-b", call.resource().versionDigest()));
        assertThatThrownBy(() -> CapabilityPackageSourceCalls.tenant(relabeled, selected))
                .isInstanceOf(PlatformException.class);
    }
}
