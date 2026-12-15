package cn.agentplatform.monitor.domain;

import cn.agentplatform.common.PlatformException;
import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.StreamReadConstraints;
import com.fasterxml.jackson.core.StreamReadFeature;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.networknt.schema.JsonSchema;
import com.networknt.schema.JsonSchemaFactory;
import com.networknt.schema.SchemaValidatorsConfig;
import com.networknt.schema.SpecVersion;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;

/** Compiles only the repository schemas. Uploaded material is validated as data. */
public final class DiagnosticSchemas {
    private static final ObjectMapper JSON = new ObjectMapper(JsonFactory.builder()
            .streamReadConstraints(StreamReadConstraints.builder().maxNestingDepth(40)
                    .maxStringLength(2 * 1024 * 1024).maxNumberLength(64).build())
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .disable(StreamReadFeature.INCLUDE_SOURCE_IN_LOCATION).build())
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS, DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS);
    private static final JsonSchemaFactory FACTORY = JsonSchemaFactory.getInstance(
            SpecVersion.VersionFlag.V202012, builder -> builder.schemaLoaders(loaders -> loaders.add(location -> {
                throw new IllegalArgumentException("Diagnostic schemas are local");
            })));
    private static final SchemaValidatorsConfig VALIDATION = SchemaValidatorsConfig.builder()
            .failFast(true).formatAssertionsEnabled(true).build();
    private static final JsonSchema MANIFEST = schema("manifest.schema.json");
    private static final JsonSchema REPORT = schema("report.schema.json");
    private static final JsonSchema SOURCES = schema("import-sources.schema.json");

    private DiagnosticSchemas() {}

    public static JsonNode sources(byte[] bytes) {
        return document(bytes, SOURCES, "DIAGNOSTIC_SOURCE_CONFIG_INVALID", "诊断来源配置无效");
    }

    public static JsonNode conclusionRequest(byte[] bytes) {
        try {
            var text = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString();
            var body = JSON.readTree(text);
            if (body != null && body.isObject() && storable(body)) return body;
        } catch (IOException | RuntimeException ignored) {
            // Request text may contain support notes.
        }
        throw new PlatformException(400, "DIAGNOSTIC_CONCLUSION_INVALID", "诊断结论请求无法解析");
    }

    static JsonNode manifest(byte[] bytes) {
        return document(bytes, MANIFEST, "DIAGNOSTIC_MANIFEST_INVALID", "诊断包清单不符合 v1 契约");
    }

    static JsonNode report(byte[] bytes) {
        return document(bytes, REPORT, "DIAGNOSTIC_REPORT_INVALID", "诊断报告不符合 v1 契约");
    }

    private static JsonNode document(byte[] bytes, JsonSchema schema, String code, String message) {
        try {
            var text = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString();
            JsonNode root = JSON.readTree(text);
            if (root != null && schema.validate(root).isEmpty() && storable(root)) return root;
        } catch (IOException | RuntimeException ignored) {
            // The rejected document and validator details can contain customer data.
        }
        throw new PlatformException(400, code, message);
    }

    // Reject strings and numbers that are valid JSON but cannot be stored as PostgreSQL jsonb.
    private static boolean storable(JsonNode node) {
        if (node.isTextual() && !validText(node.textValue())) return false;
        if (node.isFloatingPointNumber()
                && (node.decimalValue().scale() < -1000 || node.decimalValue().scale() > 1000)) return false;
        var fields = node.fieldNames();
        while (fields.hasNext()) if (!validText(fields.next())) return false;
        for (JsonNode child : node) if (!storable(child)) return false;
        return true;
    }

    private static boolean validText(String value) {
        return value.codePoints().noneMatch(cp -> cp == 0 || cp >= 0xD800 && cp <= 0xDFFF);
    }

    private static JsonSchema schema(String name) {
        try (var input = DiagnosticSchemas.class.getResourceAsStream("/agent-diagnostics/" + name)) {
            if (input == null) throw new IllegalStateException("Missing diagnostic schema " + name);
            return FACTORY.getSchema(JSON.readTree(input), VALIDATION);
        } catch (IOException error) {
            throw new IllegalStateException("Unable to load diagnostic schema " + name, error);
        }
    }
}
