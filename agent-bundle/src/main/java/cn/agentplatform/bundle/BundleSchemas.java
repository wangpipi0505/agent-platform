package cn.agentplatform.bundle;

import com.fasterxml.jackson.databind.JsonNode;
import com.networknt.schema.JsonSchema;
import com.networknt.schema.JsonSchemaFactory;
import com.networknt.schema.SpecVersion.VersionFlag;
import java.io.IOException;

final class BundleSchemas {
    private static final JsonSchemaFactory FACTORY = JsonSchemaFactory.getInstance(VersionFlag.V202012,
            builder -> builder.schemaLoaders(loaders -> loaders.add(iri -> {
                throw new IllegalArgumentException("Bundle schemas use only embedded references");
            })));
    private static final JsonSchema TRUST = load("release-trust.schema.json");
    private static final JsonSchema MANIFEST = load("bundle.schema.json");
    private static final JsonSchema MODELS = load("model-requirements.schema.json");

    private BundleSchemas() {}

    static void requireTrust(JsonNode trust) {
        validate(TRUST, trust, "TRUST_SCHEMA_INVALID");
    }

    static void requireManifest(JsonNode manifest) {
        validate(MANIFEST, manifest, "BUNDLE_SCHEMA_INVALID");
    }

    static void requireModelRequirements(JsonNode models) {
        validate(MODELS, models, "MODEL_REQUIREMENTS_INVALID");
    }

    private static void validate(JsonSchema schema, JsonNode document, String code) {
        if (!schema.validate(document).isEmpty()) {
            throw new BundleRejectedException(code, "Bundle document violates its v1 schema");
        }
    }

    private static JsonSchema load(String name) {
        try (var input = BundleSchemas.class.getResourceAsStream("schema/" + name)) {
            if (input == null) throw new IllegalStateException("Missing Bundle schema " + name);
            return FACTORY.getSchema(BundleJson.parse(input.readAllBytes()));
        } catch (IOException e) {
            throw new IllegalStateException("Cannot read Bundle schema " + name, e);
        }
    }
}
