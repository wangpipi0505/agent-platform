package cn.agentplatform.common;

import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Merges already verified, frozen references. The caller supplies authoritative source and App-disable
 * evidence, and still applies its existing visibility, guard and authorization gates after merging.
 */
public final class BuiltinSkillSources {
    private static final Pattern CODE = Pattern.compile("[A-Za-z][A-Za-z0-9_-]{0,63}");
    private static final Pattern DIGEST = Pattern.compile("[a-f0-9]{64}");

    private BuiltinSkillSources() {}

    public enum Kind { BUILTIN, APP_SELECTED, CAPABILITY_PACKAGE, FLOW_NODE }
    public enum Visibility { APPLICATION, NODE_ONLY }

    public record Pin(String skillCode, int skillVersion, long skillVersionId, String skillSha256) {
        public Pin {
            if (skillCode == null || !CODE.matcher(skillCode).matches() || skillVersion < 1 || skillVersionId < 1
                    || skillSha256 == null || !DIGEST.matcher(skillSha256).matches())
                throw invalid();
        }
    }

    public record AppDisable(String reason, String updatedBy, long draftRevision) {
        public AppDisable {
            if (reason == null || reason.isBlank() || reason.length() > 512 || updatedBy == null
                    || updatedBy.isBlank() || updatedBy.length() > 128 || draftRevision < 1) throw invalid();
        }
    }

    public record Origin(Kind kind, Visibility visibility, ObjectNode provenance, AppDisable appDisable) {
        public Origin {
            if (kind == null || visibility == null || provenance == null || provenance.isEmpty()
                    || (provenance.has("enabled") && !provenance.path("enabled").isBoolean())
                    || (appDisable != null && kind != Kind.BUILTIN)) throw invalid();
            provenance = provenance.deepCopy();
        }

        @Override public ObjectNode provenance() {
            return provenance.deepCopy();
        }

        public boolean enabled() {
            return appDisable == null && provenance.path("enabled").asBoolean(true);
        }
    }

    public record Contribution(Pin pin, Origin origin) {
        public Contribution {
            if (pin == null || origin == null) throw invalid();
        }
    }

    public record Effective(Pin pin, List<Origin> origins, boolean active, boolean applicationVisible) {
        public Effective {
            Objects.requireNonNull(pin);
            origins = List.copyOf(origins);
        }
    }

    public static List<Effective> merge(List<Contribution> contributions) {
        var byCode = new LinkedHashMap<String, Group>();
        for (var contribution : contributions) {
            var pin = contribution.pin();
            var group = byCode.computeIfAbsent(pin.skillCode(), ignored -> new Group(pin));
            if (!group.pin.equals(pin))
                throw new PlatformException(409, "SKILL_VERSION_CONFLICT",
                        "同一技能的来源绑定了不同版本或摘要：" + pin.skillCode());
            group.add(contribution.origin());
        }
        return byCode.values().stream().map(Group::freeze).toList();
    }

    /**
     * Adds a current emergency decision only for new admissions. Histories should read their frozen
     * origins and use this result solely as a current status annotation when needed.
     */
    public static List<String> emergencyBlocked(List<Effective> frozen, Set<String> emergencyDisabledCodes) {
        return frozen.stream().filter(Effective::active)
                .filter(tool -> emergencyDisabledCodes.contains(tool.pin().skillCode()))
                .filter(tool -> tool.origins().stream().anyMatch(origin -> origin.kind() == Kind.BUILTIN))
                .map(tool -> tool.pin().skillCode()).toList();
    }

    private static final class Group {
        private final Pin pin;
        private final Set<Origin> origins = new LinkedHashSet<>();

        private Group(Pin pin) {
            this.pin = pin;
        }

        private void add(Origin origin) {
            if (origin.kind() == Kind.BUILTIN && origins.stream().anyMatch(
                    existing -> existing.kind() == Kind.BUILTIN && !existing.equals(origin)))
                throw new PlatformException(409, "BUILTIN_SOURCE_CONFLICT", "同一技能存在互相冲突的内置来源明细");
            origins.add(origin);
        }

        private Effective freeze() {
            var enabled = origins.stream().filter(Origin::enabled).toList();
            boolean hasNode = origins.stream().anyMatch(origin -> origin.kind() == Kind.FLOW_NODE);
            // A default origin cannot widen a node's declaration. Independently selected
            // application-level origins still keep their own declared access.
            boolean applicationVisible = enabled.stream().anyMatch(
                    origin -> origin.visibility() == Visibility.APPLICATION && (origin.kind() != Kind.BUILTIN || !hasNode));
            return new Effective(pin, List.copyOf(origins), !enabled.isEmpty(), applicationVisible);
        }
    }

    private static PlatformException invalid() {
        return new PlatformException(400, "INVALID_BUILTIN_SKILL_SOURCE", "内置技能来源或冻结版本无效");
    }
}
