package cn.agentplatform.standalone;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.StreamReadFeature;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;

final class DiagnosticPolicy {
    static final ObjectMapper JSON = new ObjectMapper(JsonFactory.builder()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION).build())
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    static final Set<String> BODY_FIELDS = Set.of("run.input", "run.output", "tool.arguments", "tool.result");
    private static final Set<String> CONFIG_FIELDS = Set.of(
            "enabled", "retentionDays", "maxEvidenceBytes", "maxTotalBytes", "fullFields", "customPolicies", "signing");
    private static final int MAX_POLICY_BYTES = 16 * 1024;
    private static final int DEFAULT_EVIDENCE_BYTES = 8 * 1024 * 1024;
    private static final long DEFAULT_TOTAL_BYTES = 5L * 1024 * 1024 * 1024;

    record Limits(boolean enabled, int retentionDays, int evidenceBytes, long totalBytes) {}
    record Deployment(String configuration, String policyDigest) {}
    record Signing(String keyId, String secretRef) {}
    record Selection(String profile, String policyId, Set<String> fields, boolean requiresAcknowledgement) {}

    private final Path directory;
    private final Limits limits;
    private final Set<String> fullFields;
    private final Map<Path, String> registered;
    private final Signing signing;

    private DiagnosticPolicy(Path directory, Limits limits, Set<String> fullFields, Map<Path, String> registered,
                             Signing signing) {
        this.directory = directory;
        this.limits = limits;
        this.fullFields = fullFields;
        this.registered = registered;
        this.signing = signing;
    }

    static DiagnosticPolicy parse(JsonNode root, Path directory) {
        var base = directory.toAbsolutePath().normalize();
        JsonNode config = root.path("diagnostics");
        if (config.isMissingNode()) config = JSON.createObjectNode();
        requireKeys(config, CONFIG_FIELDS);
        var enabled = config.path("enabled");
        if (!enabled.isMissingNode() && !enabled.isBoolean()) throw invalid();
        int days = (int) bounded(config.path("retentionDays"), 30, 1, 3650);
        int perRun = (int) bounded(config.path("maxEvidenceBytes"), DEFAULT_EVIDENCE_BYTES, 256, 32L * 1024 * 1024);
        long total = bounded(config.path("maxTotalBytes"), DEFAULT_TOTAL_BYTES, perRun, Long.MAX_VALUE);
        var paths = new HashMap<Path, String>();
        var policies = config.path("customPolicies");
        if (!policies.isMissingNode()) {
            if (!policies.isArray() || policies.size() > 100) throw invalid();
            for (var entry : policies) {
                requireKeys(entry, Set.of("file", "sha256"));
                String file = entry.path("file").textValue();
                String digest = entry.path("sha256").textValue();
                if (file == null || file.isBlank() || !isHash(digest)
                        || paths.putIfAbsent(base.resolve(file).normalize(), digest) != null) throw invalid();
            }
        }
        var signingConfig = config.path("signing");
        Signing signing = null;
        if (!signingConfig.isMissingNode()) {
            requireKeys(signingConfig, Set.of("keyId", "secretRef"));
            var keyId = signingConfig.path("keyId").textValue();
            var reference = signingConfig.path("secretRef").textValue();
            if (!isIdentifier(keyId) || reference == null || !LocalSecret.reference(reference)) throw invalid();
            signing = new Signing(keyId, reference);
        }
        return new DiagnosticPolicy(base, new Limits(enabled.asBoolean(true), days, perRun, total),
                fields(config.path("fullFields")), Map.copyOf(paths), signing);
    }

    static Deployment deployment(Path configuration, JsonNode root) throws IOException {
        var section = root.path("diagnostics");
        var authorization = JSON.createObjectNode();
        for (String field : Set.of("fullFields", "customPolicies", "signing")) {
            if (section.has(field)) authorization.set(field, section.get(field));
        }
        return new Deployment(configuration.toRealPath().toString(), digest(canonical(authorization)));
    }

    static Deployment fullDeployment(JsonNode root) throws IOException {
        var settings = root.path("diagnostics");
        var policy = settings.isMissingNode() ? JSON.createObjectNode() : settings;
        return new Deployment("full-postgres", digest(canonical(policy)));
    }

    private static byte[] canonical(JsonNode settings) throws IOException {
        return JSON.writer().with(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS)
                .writeValueAsBytes(JSON.convertValue(settings, Object.class));
    }

    Limits limits(JsonNode frozen) {
        var source = frozen.path("retentionDays");
        int days = source.canConvertToInt() && source.intValue() > 0
                ? Math.min(limits.retentionDays(), source.intValue()) : limits.retentionDays();
        return new Limits(limits.enabled(), days, limits.evidenceBytes(), limits.totalBytes());
    }

    Signing signing() {
        return signing;
    }

    Selection select(String profile, Path policy, String requested, JsonNode frozen) throws IOException {
        if ("redacted".equals(profile) && policy == null && requested == null) {
            return new Selection(profile, null, Set.of(), false);
        }
        if (!Set.of("full", "custom").contains(profile) || "full".equals(profile) && policy != null) {
            throw new InstallRejected("DIAGNOSTIC_PROFILE_INVALID", "Select an export profile with its supported policy options");
        }
        String policyId = "deployment-full";
        Set<String> approved = fullFields;
        if ("custom".equals(profile)) {
            var parsed = readApproved(policy);
            policyId = parsed.path("policyId").textValue();
            approved = fields(parsed.path("fields"));
        }
        var effective = new LinkedHashSet<>(approved);
        effective.removeIf(field -> markedCredential(frozen, field));
        if (requested != null) {
            var selected = new LinkedHashSet<String>();
            for (String field : requested.split(",", -1)) {
                if (!effective.contains(field) || !selected.add(field)) {
                    throw new InstallRejected("DIAGNOSTIC_FIELD_DENIED", "Requested fields exceed the effective deployment allowlist");
                }
            }
            effective = selected;
        }
        return new Selection(profile, policyId, Set.copyOf(effective), "full".equals(profile) || !effective.isEmpty());
    }

    private JsonNode readApproved(Path requested) throws IOException {
        Path file = requested == null ? null : directory.resolve(requested).normalize();
        String expected = file == null ? null : registered.get(file);
        if (expected == null) {
            throw new InstallRejected("DIAGNOSTIC_POLICY_DENIED", "Select a policy file registered in the local runtime configuration");
        }
        try (var input = Files.newInputStream(file, NOFOLLOW_LINKS)) {
            byte[] bytes = input.readNBytes(MAX_POLICY_BYTES + 1);
            if (bytes.length > MAX_POLICY_BYTES || !expected.equals(digest(bytes))) throw invalid();
            var policy = JSON.readTree(bytes);
            requireKeys(policy, Set.of("schemaVersion", "policyId", "fields"));
            if (!policy.path("schemaVersion").isIntegralNumber() || policy.path("schemaVersion").asInt() != 1
                    || !isIdentifier(policy.path("policyId").textValue()) || !policy.path("fields").isArray()) throw invalid();
            return policy;
        } catch (IOException inaccessible) {
            throw invalid();
        }
    }

    static boolean markedCredential(JsonNode frozen, String field) {
        return classification(frozen, field, Set.of("credential"));
    }

    static boolean restrictedMetadata(JsonNode frozen, String field) {
        return classification(frozen, field, Set.of("pii", "body", "credential"));
    }

    private static boolean classification(JsonNode frozen, String field, Set<String> restrictive) {
        JsonNode settings = frozen.path("fieldClassification");
        String part = field;
        while (!part.isEmpty()) {
            if (restrictive.contains(settings.path(part).asText(""))) return true;
            int split = part.lastIndexOf('.');
            part = split < 0 ? "" : part.substring(0, split);
        }
        return false;
    }

    static boolean isIdentifier(String value) {
        return value != null && value.matches("[A-Za-z][A-Za-z0-9_.-]{0,127}");
    }

    static boolean isHash(String value) {
        return value != null && value.matches("sha256:[a-f0-9]{64}");
    }

    static String digest(byte[] bytes) {
        return "sha256:" + HexFormat.of().formatHex(sha256().digest(bytes));
    }

    static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException unavailable) {
            throw new IllegalStateException("Java runtime lacks SHA-256", unavailable);
        }
    }

    private static Set<String> fields(JsonNode value) {
        if (value.isMissingNode()) return Set.of();
        if (!value.isArray() || value.size() > BODY_FIELDS.size()) throw invalid();
        var result = new LinkedHashSet<String>();
        for (var item : value) {
            String field = item.asText("");
            if (!BODY_FIELDS.contains(field) || !result.add(field)) throw invalid();
        }
        return Set.copyOf(result);
    }

    private static void requireKeys(JsonNode node, Set<String> allowed) {
        if (node == null || !node.isObject()) throw invalid();
        for (var field : node.properties()) {
            if (!allowed.contains(field.getKey())) throw invalid();
        }
    }

    private static long bounded(JsonNode node, long fallback, long min, long max) {
        if (node.isMissingNode()) return fallback;
        if (!node.isIntegralNumber() || !node.canConvertToLong() || node.longValue() < min || node.longValue() > max) {
            throw invalid();
        }
        return node.longValue();
    }

    private static InstallRejected invalid() {
        return new InstallRejected("DIAGNOSTIC_POLICY_INVALID", "The local diagnostic policy is invalid or its registered digest differs");
    }
}
