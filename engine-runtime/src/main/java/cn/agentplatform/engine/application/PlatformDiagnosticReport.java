package cn.agentplatform.engine.application;

import cn.agentplatform.common.Json;
import cn.agentplatform.common.diagnostics.DiagnosticAttribution;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/** Projects a v1 report from facts already present in an authorized status response. */
public final class PlatformDiagnosticReport {
    private static final Pattern ID = Pattern.compile("[A-Za-z][A-Za-z0-9_.-]{0,127}");
    private static final Pattern VERSION = Pattern.compile("[A-Za-z0-9][A-Za-z0-9_.-]{0,63}");
    private static final Pattern CODE = Pattern.compile("[A-Z][A-Z0-9_]{1,95}");
    private static final Pattern DIGEST = Pattern.compile("sha256:[a-f0-9]{64}");
    private static final Pattern POINTER = Pattern.compile("(?:/[A-Za-z0-9_~.-]{1,64}){1,12}");
    private static final Set<String> CATEGORIES = Set.of(
            "ENV", "CONFIG", "CONTRACT", "MODEL", "EXECUTION", "DATA", "AUTH", "RESOURCE", "CONFIRM");

    private PlatformDiagnosticReport() {}

    public static Map<String, Object> fields(Map<String, Object> authorized, Instant observedAt) {
        if (!"FAILED".equals(authorized.get("status"))
                || !(authorized.get("runId") instanceof String runId) || !runId.matches("r_[a-f0-9]{32}")
                || !(authorized.get("appCode") instanceof String appCode) || !ID.matcher(appCode).matches()
                || !(authorized.get("versionRefs") instanceof JsonNode refs)
                || !(authorized.get("error") instanceof JsonNode error)) return Map.of();
        var version = refs.path("appVer");
        var interpreter = refs.path("interpreterVer");
        String code = error.path("semantic").asText(error.path("code").asText(""));
        if (!version.isIntegralNumber() || !version.canConvertToLong() || version.longValue() < 1
                || !matches(interpreter, VERSION)
                || !CODE.matcher(code).matches() || "RUN_FAILED_WITHOUT_ERROR".equals(code)) return Map.of();

        var report = Json.object().put("schemaVersion", 1).put("source", "platform")
                .put("reportId", "diag_" + runId).put("createdAt", observedAt.toString());
        report.putObject("app").put("appCode", appCode).put("releaseId", "platform-v" + version.longValue());
        report.putObject("runtime").put("profile", "full").put("version", interpreter.textValue());
        report.putObject("environment").putObject("fingerprint").put("mode", "platform");
        report.putObject("run").put("runId", runId).put("status", "FAILED");
        var fault = report.putObject("error").put("code", code).put("category", category(code, error));
        var selected = Json.object();
        copyLocation(error, selected);
        copyLocation(error.path("detail"), selected);
        copyLocation(error.path("location"), selected);
        if (!selected.isEmpty()) fault.set("location", selected);
        return Map.of("diagnosticReport", report, "diagnosticAnalysis", DiagnosticAttribution.analyze(report));
    }

    private static void copyLocation(JsonNode location, ObjectNode target) {
        for (String key : List.of("stepId", "toolCode", "modelId")) {
            if (matches(location.path(key), ID)) target.set(key, location.path(key));
        }
        for (String key : List.of("expectedDigest", "actualDigest")) {
            if (matches(location.path(key), DIGEST)) target.set(key, location.path(key));
        }
        if (matches(location.path("fieldPath"), POINTER)) target.set("fieldPath", location.path("fieldPath"));
        var status = location.path("httpStatus");
        if (status.isIntegralNumber() && status.canConvertToInt() && status.intValue() >= 100 && status.intValue() <= 599) {
            target.set("httpStatus", status);
        }
        var duration = location.path("durationMs");
        if (duration.isIntegralNumber() && duration.canConvertToLong() && duration.longValue() >= 0) {
            target.set("durationMs", duration);
        }
    }

    private static boolean matches(JsonNode value, Pattern pattern) {
        return value.isTextual() && value.textValue().length() <= 300 && pattern.matcher(value.textValue()).matches();
    }

    private static String category(String code, JsonNode error) {
        String category = error.path("category").asText("");
        if (CATEGORIES.contains(category)) return category;
        if (code.equals("MODEL_UPSTREAM_401") || code.equals("MODEL_AUTH_FAILED") || code.startsWith("AUTH_")) return "AUTH";
        if (code.startsWith("CONFIG_")) return "CONFIG";
        if (code.startsWith("CONTRACT_") || code.contains("_SCHEMA_")) return "CONTRACT";
        if (code.startsWith("ENV_") || code.startsWith("TOOL_")) return "ENV";
        if (code.startsWith("MODEL_")) return "MODEL";
        return "EXECUTION";
    }
}
