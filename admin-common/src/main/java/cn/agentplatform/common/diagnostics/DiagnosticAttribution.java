package cn.agentplatform.common.diagnostics;

import com.fasterxml.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

/** Offline rules for validated diagnostic-report v1. Report text never becomes a rule or an action. */
public final class DiagnosticAttribution {
    public static final String RULES_VERSION = "1.0.0";
    private static final Set<String> SCHEMA_CODES = Set.of(
            "CONTRACT_SCHEMA_VIOLATION", "TOOL_INPUT_SCHEMA_INVALID", "TOOL_OUTPUT_SCHEMA_INVALID",
            "TOOL_INPUT_MAPPING_INVALID", "INPUT_SCHEMA_INVALID", "OUTPUT_SCHEMA_INVALID");
    private static final Pattern IDENTIFIER = Pattern.compile("[A-Za-z][A-Za-z0-9_.-]{0,127}");
    private static final Pattern DIGEST = Pattern.compile("sha256:[a-f0-9]{64}");
    private static final Pattern FIELD_POINTER = Pattern.compile("(?:/[A-Za-z0-9_~.-]{1,64}){1,12}");
    private static final int MAX_FACTS = 128;

    public record Evidence(String path, Object value) {}
    public record Candidate(String code, String category, String title, double confidence,
                            List<Evidence> evidence, List<String> suggestions) {}
    public record Analysis(String rulesVersion, Candidate top1, List<Candidate> candidates) {}

    private enum Rule {
        MODEL_AUTH("AUTH_CREDENTIAL_INVALID", "AUTH", "模型端点拒绝认证",
                "在部署方核对模型连接的凭据、密钥引用和授权范围。", "更新凭据后用模型管理入口重新连测。"),
        TOOL_MISSING("ENV_TOOL_NOT_FOUND", "ENV", "工具端点或接口路径不存在",
                "核对冻结工具版本的 HTTP 路径、方法、基础地址和宿主路由。"),
        SCHEMA("CONTRACT_SCHEMA_VIOLATION", "CONTRACT", "工具数据不符合冻结 Schema",
                "按证据字段检查输入映射、返回类型及必填字段。", "在冻结技能版本的契约测试中复核变更。"),
        CONFIG("CONFIG_BUNDLE_MISMATCH", "CONFIG", "本地配置与发布预期不一致",
                "对照证据中的预期和实际摘要，核对发布包与部署侧配置后再应用变更。"),
        TOOL_TIMEOUT("ENV_TOOL_TIMEOUT", "ENV", "工具调用超时",
                "核对工具健康状态、代理时限、冻结超时设置及证据中的实际耗时。", "有写入副作用时先按原意图核对结果。");

        final String code;
        final String category;
        final String title;
        final List<String> suggestions;

        Rule(String code, String category, String title, String... suggestions) {
            this.code = code;
            this.category = category;
            this.title = title;
            this.suggestions = List.of(suggestions);
        }
    }

    private DiagnosticAttribution() {}

    public static Analysis analyze(JsonNode report) {
        var matches = new EnumMap<Rule, Candidate>(Rule.class);
        var error = report.path("error");
        scores(matches, error, "/error", "", true);
        var chain = error.path("chain");
        for (int i = 0; i < Math.min(chain.size(), MAX_FACTS); i++) {
            scores(matches, chain.path(i), "/error/chain/" + i, "", false);
        }
        var tools = report.path("tools");
        for (int i = 0; i < Math.min(tools.size(), MAX_FACTS); i++) {
            scores(matches, tools.path(i), "/tools/" + i, "tool", false);
        }
        var config = report.path("configDiff");
        for (int i = 0; i < Math.min(config.size(), MAX_FACTS); i++) {
            var entry = config.path(i);
            if (drift(entry)) {
                add(matches, Rule.CONFIG, 0.94, "/configDiff/" + i, entry, "expectedDigest", "actualDigest");
            }
        }
        var ordered = matches.values().stream()
                .sorted(Comparator.comparingDouble(Candidate::confidence).reversed()).toList();
        return new Analysis(RULES_VERSION, ordered.isEmpty() ? null : ordered.getFirst(), ordered);
    }

    private static void scores(EnumMap<Rule, Candidate> matches, JsonNode fact, String path,
                               String component, boolean primary) {
        if (!fact.isObject()) return;
        var containedLocation = fact.path("location");
        boolean isNested = containedLocation.isObject();
        var location = isNested ? containedLocation : fact;
        String locationPath = isNested ? path + "/location" : path;
        String code = fact.path("code").asText("");
        int status = location.path("httpStatus").isIntegralNumber() && location.path("httpStatus").canConvertToInt()
                ? location.path("httpStatus").intValue() : -1;
        boolean tool = component.equals("tool") || present(location.path("toolCode"), IDENTIFIER);
        boolean model = present(location.path("modelId"), IDENTIFIER);
        double exact = primary ? 0.99 : 0.95;
        double located = primary ? 0.97 : 0.93;

        if (code.equals("MODEL_AUTH_FAILED") || code.equals("MODEL_UPSTREAM_401")
                || (code.equals(Rule.MODEL_AUTH.code) && model)) {
            addKnown(matches, Rule.MODEL_AUTH, exact, path, fact, locationPath, location, "modelId", "httpStatus");
        } else if (status == 401 && model) {
            add(matches, Rule.MODEL_AUTH, located, locationPath, location, "modelId", "httpStatus");
        }
        if (code.equals(Rule.TOOL_MISSING.code)) {
            addKnown(matches, Rule.TOOL_MISSING, exact, path, fact, locationPath, location, "toolCode", "httpStatus");
        } else if (status == 404 && tool) {
            add(matches, Rule.TOOL_MISSING, located, locationPath, location, "toolCode", "httpStatus");
        }
        if (SCHEMA_CODES.contains(code)) {
            addKnown(matches, Rule.SCHEMA, exact, path, fact, locationPath, location, "toolCode", "fieldPath");
        }
        if (code.equals(Rule.CONFIG.code)) {
            addKnown(matches, Rule.CONFIG, exact, path, fact, locationPath, location, "expectedDigest", "actualDigest");
        } else if (drift(location) && "CONFIG".equals(fact.path("category").textValue())) {
            add(matches, Rule.CONFIG, located, locationPath, location, "expectedDigest", "actualDigest");
        }
        if (code.equals(Rule.TOOL_TIMEOUT.code) || code.equals("TOOL_TIMEOUT")) {
            addKnown(matches, Rule.TOOL_TIMEOUT, exact, path, fact, locationPath, location,
                    "toolCode", "stepId", "durationMs", "httpStatus");
        } else if ((status == 408 || status == 504) && tool) {
            add(matches, Rule.TOOL_TIMEOUT, located, locationPath, location, "toolCode", "stepId", "httpStatus", "durationMs");
        }
    }

    private static void addKnown(EnumMap<Rule, Candidate> matches, Rule rule, double score,
                                 String path, JsonNode fact, String locationPath, JsonNode location, String... keys) {
        var proof = new ArrayList<>(evidence(path, fact, "code"));
        proof.addAll(evidence(locationPath, location, keys));
        add(matches, rule, score, proof);
    }

    private static void add(EnumMap<Rule, Candidate> matches, Rule rule, double score,
                            String pointer, JsonNode source, String... keys) {
        add(matches, rule, score, evidence(pointer, source, keys));
    }

    private static void add(EnumMap<Rule, Candidate> matches, Rule rule, double score, List<Evidence> proof) {
        var prior = matches.get(rule);
        if (!proof.isEmpty() && (prior == null || prior.confidence() < score)) {
            matches.put(rule, new Candidate(rule.code, rule.category, rule.title, score, List.copyOf(proof), rule.suggestions));
        }
    }

    private static List<Evidence> evidence(String pointer, JsonNode source, String... keys) {
        var facts = new ArrayList<Evidence>();
        for (String key : keys) {
            var value = source.path(key);
            if ("durationMs".equals(key) || "httpStatus".equals(key)) {
                if (value.isIntegralNumber() && value.canConvertToLong() && value.longValue() >= 0) {
                    facts.add(new Evidence(pointer + "/" + key, value.longValue()));
                }
            } else {
                var pattern = switch (key) {
                    case "expectedDigest", "actualDigest" -> DIGEST;
                    case "fieldPath" -> FIELD_POINTER;
                    default -> IDENTIFIER;
                };
                if (present(value, pattern)) facts.add(new Evidence(pointer + "/" + key, value.textValue()));
            }
        }
        return List.copyOf(facts);
    }

    private static boolean drift(JsonNode location) {
        var expected = location.path("expectedDigest");
        var actual = location.path("actualDigest");
        return present(expected, DIGEST) && present(actual, DIGEST) && !expected.equals(actual);
    }

    private static boolean present(JsonNode value, Pattern pattern) {
        return value.isTextual() && value.textValue().length() <= 300 && pattern.matcher(value.textValue()).matches();
    }
}
