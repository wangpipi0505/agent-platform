package cn.agentplatform.bundle;

import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/** 冻结的是模型用途和能力。实际模型连接在受权的部署配置中单独选择。 */
public final class BundleModels {
    public record Slot(Set<String> requiredCapabilities, long minContextTokens) {
        public Slot {
            requiredCapabilities = Set.copyOf(requiredCapabilities);
        }
    }

    private final Map<String, Slot> slots;

    private BundleModels(Map<String, Slot> slots) {
        this.slots = Map.copyOf(slots);
    }

    public static BundleModels read(byte[] json) {
        var document = BundleJson.parse(json);
        BundleSchemas.requireModelRequirements(document);
        Map<String, Slot> slots = new LinkedHashMap<>();
        for (var slot : document.path("slots")) {
            Set<String> required = new HashSet<>();
            slot.path("requiredCapabilities").forEach(capability -> required.add(capability.asText()));
            if (slots.putIfAbsent(slot.path("slotId").asText(),
                    new Slot(required, slot.path("minContextTokens").asLong(0))) != null) {
                throw new BundleRejectedException("MODEL_REQUIREMENTS_INVALID", "Duplicate model slotId");
            }
        }
        return new BundleModels(slots);
    }

    public Map<String, Slot> slots() {
        return slots;
    }

    /** lite 的同一默认连接要满足当前应用的所有冻结用途。 */
    public void checkConnection(Set<String> offered, long contextTokens) {
        for (var slot : slots.values()) {
            if (!offered.containsAll(slot.requiredCapabilities)) {
                var missing = new TreeSet<>(slot.requiredCapabilities);
                missing.removeAll(offered);
                throw new BundleRejectedException("MODEL_CAPABILITY_UNSUPPORTED", "Missing model capabilities: " + missing);
            }
            if (contextTokens < slot.minContextTokens) {
                throw new BundleRejectedException("MODEL_CONTEXT_UNSUPPORTED", "Model context window is too small");
            }
        }
    }
}
