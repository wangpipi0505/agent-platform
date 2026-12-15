package cn.agentplatform.bundle;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

public final class BundleContentDigest {
    private static final List<String> CONTENT_PREFIXES = List.of(
            "app/", "prompts/", "skills/", "models/", "policies/", "ui/",
            "diagnostics/", "smoke/", "evals/baseline/");

    private BundleContentDigest() {}

    public static String calculate(byte[] manifestJson) {
        return calculate(BundleJson.parse(manifestJson));
    }

    static String calculate(ObjectNode manifest) {
        JsonNode schemaVersion = manifest.path("schemaVersion");
        if (!schemaVersion.isIntegralNumber() || schemaVersion.longValue() != 1) {
            throw new BundleRejectedException("BUNDLE_SCHEMA_INVALID", "Unsupported Bundle schemaVersion");
        }
        var material = BundleJson.object().put("schemaVersion", 1).put("appCode", text(manifest, "appCode"));
        var files = material.putArray("files");
        index(manifest.path("files"), "path").forEach((path, file) -> {
            if (isContentPath(path)) {
                JsonNode size = file.path("size");
                if (!size.isIntegralNumber() || size.longValue() < 0) {
                    throw new BundleRejectedException("BUNDLE_SCHEMA_INVALID", "Invalid Bundle content file size");
                }
                files.addObject().put("path", path).put("size", size.longValue()).put("sha256", digest(file, "sha256"));
            }
        });
        var artifacts = material.putArray("artifacts");
        index(manifest.path("artifacts"), "artifactId").forEach((id, artifact) ->
                artifacts.addObject().put("artifactId", id)
                        .put("type", text(artifact, "type"))
                        .put("contentDigest", digest(artifact, "contentDigest")));
        return BundleJson.digest(BundleJson.canonicalize(material));
    }

    static boolean isContentPath(String path) {
        return CONTENT_PREFIXES.stream().anyMatch(path::startsWith);
    }

    static Map<String, JsonNode> index(JsonNode items, String field) {
        if (!items.isArray()) {
            throw new BundleRejectedException("BUNDLE_SCHEMA_INVALID", "Invalid Bundle manifest list");
        }
        Map<String, JsonNode> sorted = new TreeMap<>(BundleJson::compareUtf8);
        for (JsonNode item : items) {
            if (sorted.putIfAbsent(text(item, field), item) != null) {
                throw new BundleRejectedException("BUNDLE_DUPLICATE_ENTRY", "Duplicate Bundle " + field);
            }
        }
        return sorted;
    }

    private static String text(JsonNode object, String field) {
        var value = object.path(field);
        if (!value.isTextual() || value.textValue().isBlank()) {
            throw new BundleRejectedException("BUNDLE_SCHEMA_INVALID", "Invalid Bundle " + field);
        }
        return value.textValue();
    }

    private static String digest(JsonNode object, String field) {
        String value = text(object, field);
        if (!value.matches("sha256:[0-9a-f]{64}")) {
            throw new BundleRejectedException("BUNDLE_SCHEMA_INVALID", "Invalid Bundle " + field);
        }
        return value;
    }
}
