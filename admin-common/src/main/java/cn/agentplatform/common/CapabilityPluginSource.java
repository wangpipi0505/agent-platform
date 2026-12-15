package cn.agentplatform.common;

import cn.agentplatform.common.authority.CapabilityPackageSourceCalls.Selector;

import java.util.List;
import java.util.TreeMap;

/** Minimal App-domain projection of an EX-10 binding receipt. No endpoint or credential is exported. */
public record CapabilityPluginSource(long packageVersionId, String packageId, String version, String sha256,
                                     List<SkillPin> skills) {
    public CapabilityPluginSource {
        new Selector(packageId, version);
        if (packageVersionId <= 0 || !sha(sha256) || skills == null || skills.isEmpty() || skills.size() > 256) {
            throw invalid();
        }
        var distinct = new TreeMap<String, SkillPin>();
        for (var skill : skills) {
            if (skill == null) throw invalid();
            var previous = distinct.putIfAbsent(skill.code(), skill);
            if (previous != null && !previous.equals(skill)) throw invalid();
        }
        skills = List.copyOf(distinct.values());
    }

    public record SkillPin(String code, int version, long versionId, String sha256) {
        public SkillPin {
            if (code == null || !code.matches("[A-Za-z][A-Za-z0-9_-]{0,63}") || version <= 0 || versionId <= 0
                    || !sha(sha256)) throw invalid();
        }
    }

    private static boolean sha(String value) {
        return value != null && value.matches("[a-f0-9]{64}");
    }

    private static PlatformException invalid() {
        return new PlatformException(409, "INVALID_CAPABILITY_PLUGIN_BINDING", "能力包来源缺少一致的精确技能绑定");
    }
}
