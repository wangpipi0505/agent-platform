package cn.agentplatform.bundle;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.Set;
import org.junit.jupiter.api.Test;

class BundleRuntimeTest {
    @Test
    void permitsProfileOverrideOnlyWhenTheTargetCoversAllRequirements() {
        assertEquals("full", BundleRuntime.requireCompatible(
                runtime("lite", "1.x", "chat", "tool.http"), "full", "1.2.0"));
        assertEquals("BUNDLE_CAPABILITY_UNSUPPORTED", assertThrows(BundleRejectedException.class,
                () -> BundleRuntime.requireCompatible(runtime("full", "1.x", "scale.ha"), "lite", "1.2.0")).code());
        assertEquals("BUNDLE_CAPABILITY_UNSUPPORTED", assertThrows(BundleRejectedException.class,
                () -> BundleRuntime.requireCompatible(runtime("lite", "1.x", "scale.ha"), "full", "1.2.0")).code());
        assertEquals("BUNDLE_VERSION_UNSUPPORTED", assertThrows(BundleRejectedException.class,
                () -> BundleRuntime.requireCompatible(runtime("lite", "1.x", "chat"), null, "2.0.0")).code());
        assertEquals("BUNDLE_CAPABILITY_UNSUPPORTED", assertThrows(BundleRejectedException.class,
                () -> BundleRuntime.requireCompatible(runtime("full", "1.x", "unknown"), null, "1.2.0")).code());
    }

    @Test
    void aLiteDefaultConnectionMustCoverEveryFrozenModelSlot() {
        var model = BundleModels.read("""
                {"slots":[{"slotId":"primary","requiredCapabilities":["chat","tools"]},
                          {"slotId":"child","requiredCapabilities":["chat"],"minContextTokens":4096}]}
                """.getBytes(UTF_8));
        model.checkConnection(Set.of("chat", "tools"), 4096);
        assertThrows(BundleRejectedException.class, () -> model.checkConnection(Set.of("chat"), 4096));
        assertThrows(BundleRejectedException.class, () -> model.checkConnection(Set.of("chat", "tools"), 2000));
        assertThrows(BundleRejectedException.class, () -> BundleModels.read("""
                {"slots":[{"slotId":"primary","requiredCapabilities":["chat"],"endpoint":"http://127.0.0.1"}]}
                """.getBytes(UTF_8)));
        assertThrows(BundleRejectedException.class, () -> BundleModels.read("""
                {"slots":[{"slotId":"primary","requiredCapabilities":["chat"]},
                          {"slotId":"primary","requiredCapabilities":["tools"]}]}
                """.getBytes(UTF_8)));
    }

    private static com.fasterxml.jackson.databind.JsonNode runtime(String profile, String maximum, String... capabilities) {
        var runtime = BundleJson.object().put("profile", profile).put("minVersion", "1.0.0").put("maxVersion", maximum);
        var required = runtime.putArray("requiredCapabilities");
        for (String capability : capabilities) required.add(capability);
        return runtime;
    }
}
