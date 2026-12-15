package cn.agentplatform.bundle;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.security.MessageDigest;
import java.util.HexFormat;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class BundleReleaseIdTest {
    @Test
    void appendixDUsesTheSamePreimageAndSigningInputForBothSerializations() throws Exception {
        JsonNode vector = appendixD();
        String expectedId = vector.get("releaseId").asText();
        byte[] expectedInput = bytes(vector.get("signingInput").asText());
        assertEquals(expectedId, "sha256:" + sha256(bytes(vector.get("preimage").asText())));
        for (JsonNode input : vector.get("inputs")) {
            byte[] manifest = bytes(input.asText());
            assertEquals(expectedId, BundleReleaseId.calculate(manifest));
            byte[] signingInput = BundleReleaseId.signingInput(manifest);
            assertArrayEquals(expectedInput, signingInput);
            assertEquals(vector.get("signingInputSha256").asText(), sha256(signingInput));
            assertEquals(expectedId, BundleReleaseId.verifyManifestId(signingInput));
        }
    }

    @Test
    void rejectsChangesToContentOrClaimedId() throws IOException {
        JsonNode vector = appendixD();
        String id = vector.get("releaseId").asText();
        String canonical = vector.get("signingInput").asText();
        byte[] wrongId = bytes(canonical.replace(id, "sha256:" + "0".repeat(64)));
        byte[] changedName = bytes(canonical.replace("Aé", "Bé"));
        assertEquals(id, BundleReleaseId.calculate(wrongId));
        assertNotEquals(id, BundleReleaseId.calculate(changedName));
        assertThrows(IllegalArgumentException.class, () -> BundleReleaseId.verifyManifestId(wrongId));
        assertThrows(IllegalArgumentException.class, () -> BundleReleaseId.verifyManifestId(changedName));
        assertThrows(IllegalArgumentException.class, () -> BundleReleaseId.verifyManifestId(bytes("{}")));
    }

    @Test
    void requiresTheWireManifestToBeCanonicalAndKeepsNestedReleaseIds() throws IOException {
        String canonical = appendixD().get("signingInput").asText();
        byte[] withTrailingNewline = bytes(canonical + "\n");
        assertThrows(IllegalArgumentException.class, () -> BundleReleaseId.verifyManifestId(withTrailingNewline));
        assertNotEquals(
                BundleReleaseId.calculate(bytes("{\"source\":{\"releaseId\":\"first\"}}")),
                BundleReleaseId.calculate(bytes("{\"source\":{\"releaseId\":\"second\"}}")));
    }

    @Test
    void canonicalizesUtf16KeyOrderAndEcmascriptNumberSpelling() {
        byte[] signingInput = BundleReleaseId.signingInput(bytes("{\"2\":-0.0,\"10\":1E30,\"é\":\"\\ud83d\\ude00\"}"));
        String id = BundleReleaseId.verifyManifestId(signingInput);
        assertArrayEquals(
                bytes("{\"10\":1e+30,\"2\":0,\"releaseId\":\"" + id + "\",\"é\":\"😀\"}"),
                signingInput);
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "[]",
        "{\"name\":1,\"\\u006eame\":2}",
        "{} {}",
        "{\"name\":\"\\ud800\"}",
        "{\"size\":9007199254740992}",
        "{\"value\":1e309}"
    })
    void rejectsAmbiguousOrOutOfRangeJson(String input) {
        assertThrows(IllegalArgumentException.class, () -> BundleReleaseId.calculate(bytes(input)));
    }

    @Test
    void rejectsMalformedUtf8() {
        byte[] invalid = {'{', '"', 'x', '"', ':', '"', (byte) 0xc3, '"', '}'};
        assertThrows(IllegalArgumentException.class, () -> BundleReleaseId.calculate(invalid));
    }

    private static JsonNode appendixD() throws IOException {
        try (var stream = BundleReleaseIdTest.class.getResourceAsStream("/release-id-vectors.json")) {
            return new ObjectMapper().readTree(stream);
        }
    }

    private static byte[] bytes(String text) {
        return text.getBytes(UTF_8);
    }

    private static String sha256(byte[] input) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(input));
    }
}
