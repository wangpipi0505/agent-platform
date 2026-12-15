package cn.agentplatform.standalone;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

record InstallConfiguration(String tenant, Path runtimeRoot, Path trustRoot, Path trustState, String profile) {
    private static final int MAX_CONFIG_BYTES = 128 * 1024;
    private static final ObjectMapper YAML = new ObjectMapper(YAMLFactory.builder()
            .enable(com.fasterxml.jackson.core.StreamReadFeature.STRICT_DUPLICATE_DETECTION).build());

    static InstallConfiguration read(Path filename) throws IOException {
        var path = filename.toAbsolutePath().normalize();
        return from(path, parse(configurationBytes(path)));
    }

    static InstallConfiguration from(Path path, JsonNode config) {
        var trust = config.path("trust");
        var root = path.getParent().resolve(required(config, "runtimeRoot")).normalize();
        var trustRoot = path.getParent().resolve(required(trust, "rootPublicKey")).normalize();
        var trustState = path.getParent().resolve(required(trust, "stateDir")).normalize();
        if (trustState.startsWith(root.resolve("releases")) || trustRoot.startsWith(root.resolve("releases"))) {
            throw new InstallRejected("RUNTIME_CONFIG_INVALID", "Release files and trust state must use separate paths");
        }
        String profile = config.has("profile") ? required(config, "profile") : "lite";
        if (!"lite".equals(profile) && !"full".equals(profile)) {
            throw new InstallRejected("RUNTIME_CONFIG_INVALID", "Profile must be lite or full");
        }
        return new InstallConfiguration(required(config, "tenant"), root, trustRoot, trustState, profile);
    }

    static byte[] configurationBytes(Path path) throws IOException {
        byte[] bytes;
        try (var input = Files.newInputStream(path, NOFOLLOW_LINKS)) {
            bytes = input.readNBytes(MAX_CONFIG_BYTES + 1);
        }
        if (bytes.length == 0 || bytes.length > MAX_CONFIG_BYTES) {
            throw new InstallRejected("RUNTIME_CONFIG_INVALID", "Configuration is empty or exceeds the size limit");
        }
        return bytes;
    }

    static ObjectNode parse(byte[] bytes) throws IOException {
        JsonNode config;
        try (JsonParser parser = YAML.createParser(bytes)) {
            config = YAML.readTree(parser);
            if (config == null || !config.isObject() || parser.nextToken() != null) {
                throw new InstallRejected("RUNTIME_CONFIG_INVALID", "Configuration must be a single YAML object");
            }
        } catch (com.fasterxml.jackson.core.JsonProcessingException invalid) {
            throw new InstallRejected("RUNTIME_CONFIG_INVALID", "Configuration does not contain valid YAML");
        }
        return (ObjectNode) config;
    }

    static byte[] write(JsonNode config) throws IOException {
        return YAML.writeValueAsBytes(config);
    }

    private static String required(JsonNode config, String key) {
        var value = config.path(key);
        if (!value.isTextual() || value.textValue().isBlank()) {
            throw new InstallRejected("RUNTIME_CONFIG_INVALID", "Missing configuration field " + key);
        }
        return value.textValue();
    }
}
