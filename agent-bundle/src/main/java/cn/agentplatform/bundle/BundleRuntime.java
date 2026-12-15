package cn.agentplatform.bundle;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.Set;
import java.util.TreeSet;

public final class BundleRuntime {
    private static final Set<String> COMMON = Set.of(
            "chat", "task", "plan.modes", "flow.execute", "flow.subagents", "stream.sse",
            "tool.http", "tool.mcp", "tool.algorithm", "model.byo", "confirm.local", "memory.local-read");
    private static final Set<String> FULL = Set.of(
            "durability.crash-recovery", "scale.ha", "model.routing", "model.failover", "memory.retrieval");

    private BundleRuntime() {}

    public static String requireCompatible(JsonNode runtime, String override, String runtimeVersion) {
        String declaredProfile = runtime.path("profile").asText();
        requireProfile(declaredProfile);
        String profile = override == null ? declaredProfile : override;
        requireProfile(profile);
        Version version = Version.parse(runtimeVersion);
        Version min = Version.parse(runtime.path("minVersion").asText());
        String max = runtime.path("maxVersion").asText();
        boolean permitted = max.endsWith(".x")
                ? max.equals(version.major + ".x")
                : version.compareTo(Version.parse(max)) <= 0;
        if (version.compareTo(min) < 0 || !permitted) {
            throw new BundleRejectedException("BUNDLE_VERSION_UNSUPPORTED", "Runtime version is outside the Bundle range");
        }
        requireCapabilities(runtime.path("requiredCapabilities"), declaredProfile);
        if (!declaredProfile.equals(profile)) requireCapabilities(runtime.path("requiredCapabilities"), profile);
        return profile;
    }

    private static void requireCapabilities(JsonNode requiredCapabilities, String profile) {
        Set<String> missing = new TreeSet<>();
        for (var required : requiredCapabilities) {
            String name = required.asText();
            if (!COMMON.contains(name) && !("full".equals(profile) && FULL.contains(name))
                    && !("lite".equals(profile) && PortableDocumentTool.CAPABILITY.equals(name))) missing.add(name);
        }
        if (!missing.isEmpty()) {
            throw new BundleRejectedException("BUNDLE_CAPABILITY_UNSUPPORTED", "Missing runtime capabilities: " + missing);
        }
    }

    private static void requireProfile(String profile) {
        if (!"lite".equals(profile) && !"full".equals(profile)) {
            throw new BundleRejectedException("BUNDLE_PROFILE_UNSUPPORTED", "Unknown runtime profile");
        }
    }

    private record Version(int major, int minor, int patch) implements Comparable<Version> {
        static Version parse(String text) {
            if (text != null && text.matches("(0|[1-9][0-9]{0,8})(\\.(0|[1-9][0-9]{0,8})){2}")) {
                var pieces = text.split("\\.");
                return new Version(Integer.parseInt(pieces[0]), Integer.parseInt(pieces[1]), Integer.parseInt(pieces[2]));
            }
            throw new BundleRejectedException("BUNDLE_VERSION_UNSUPPORTED", "Expected a major.minor.patch runtime version");
        }

        @Override
        public int compareTo(Version other) {
            int comparison = Integer.compare(major, other.major);
            if (comparison != 0) return comparison;
            comparison = Integer.compare(minor, other.minor);
            return comparison != 0 ? comparison : Integer.compare(patch, other.patch);
        }
    }
}
