package cn.agentplatform.standalone;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class DiagnosticPolicyTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    @TempDir Path work;

    @Test
    void onlyDeploymentRegisteredFieldsCanBeSelectedAndBundleCanNarrowThem() throws Exception {
        var allowed = Files.writeString(work.resolve("approved.json"),
                "{\"schemaVersion\":1,\"policyId\":\"support-basic\",\"fields\":[\"run.input\",\"run.output\"]}");
        var settings = JSON.createObjectNode();
        var diagnostics = settings.putObject("diagnostics");
        diagnostics.putArray("fullFields").add("run.input");
        diagnostics.putArray("customPolicies").addObject().put("file", allowed.getFileName().toString())
                .put("sha256", "sha256:" + HexFormat.of().formatHex(
                        MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(allowed))));
        var policy = DiagnosticPolicy.parse(settings, work);
        var frozen = JSON.createObjectNode();
        frozen.putObject("fieldClassification").put("run.input", "credential").put("tool.arguments", "metadata");

        var full = policy.select("full", null, null, frozen);
        assertTrue(full.requiresAcknowledgement());
        assertTrue(full.fields().isEmpty());
        var custom = policy.select("custom", allowed, null, frozen);
        assertEquals(Set.of("run.output"), custom.fields());
        assertTrue(custom.requiresAcknowledgement());
        assertEquals("support-basic", custom.policyId());
        var deploymentOnly = policy.select("custom", allowed, "run.output", JSON.createObjectNode());
        assertEquals(Set.of("run.output"), deploymentOnly.fields());
        assertEquals("DIAGNOSTIC_FIELD_DENIED", assertThrows(InstallRejected.class,
                () -> policy.select("custom", allowed, "tool.arguments", frozen)).code());
        assertEquals("DIAGNOSTIC_POLICY_DENIED", assertThrows(InstallRejected.class,
                () -> policy.select("custom", work.resolve("unregistered.json"), null, frozen)).code());
        Files.writeString(allowed, "{\"schemaVersion\":1,\"policyId\":\"changed\",\"fields\":[\"tool.arguments\"]}");
        assertEquals("DIAGNOSTIC_POLICY_INVALID", assertThrows(InstallRejected.class,
                () -> policy.select("custom", allowed, null, frozen)).code());
    }

    @Test
    void scrubsNestedCredentialsAndOmitsAmbiguousFreeTextWhileAllowingReviewedContent() throws Exception {
        var scrubber = new DiagnosticScrubber(List.of("runtime-credential-test"));
        var nested = JSON.readTree("""
                {"email":"alice@example.invalid","details":{
                  "X-Api-Key":"nested-key","Cookie":"private-cookie","bearerValue":"runtime-credential-test",
                  "path":"https://example.invalid/path?token=query-secret&kind=report",
                  "note":"auth header: Authorization: Bearer unrecognised-value",
                  "connection":"postgres://db-user:db-password@example.invalid/test"
                }}
                """);
        ((ObjectNode) nested.path("details")).put("json",
                "{\"authorization\":\"nested-text-token\",\"text\":\"safe\\u0020value\"}");
        var cleaned = scrubber.clean(nested, "run.input", JSON.createObjectNode());
        var text = JSON.writeValueAsString(cleaned);
        assertTrue(text.contains("alice@example.invalid"));
        assertTrue(text.contains("safe value"));
        for (String secret : List.of("nested-key", "private-cookie", "runtime-credential-test", "unrecognised-value",
                "query-secret", "db-user", "db-password", "nested-text-token")) {
            assertFalse(text.contains(secret));
        }
        scrubber.verify(cleaned);
    }
}
