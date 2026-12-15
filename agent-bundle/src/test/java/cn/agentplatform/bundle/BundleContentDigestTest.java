package cn.agentplatform.bundle;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import org.junit.jupiter.api.Test;

class BundleContentDigestTest {
    private final ObjectMapper json = new ObjectMapper();

    @Test
    void digestIncludesBaselineAndArtifactIdentityButExcludesDeliveryDetails() throws Exception {
        JsonNode vector = vector();
        var manifest = (ObjectNode) vector.get("manifest");
        String expected = vector.get("contentDigest").asText();
        assertEquals(expected, contentDigest(manifest));

        var delivery = manifest.deepCopy();
        delivery.put("createdAt", "2026-12-17T00:00:00Z");
        ((ObjectNode) delivery.path("files").get(0)).put("size", 6);
        var artifact = (ObjectNode) delivery.path("artifacts").get(0);
        ((ObjectNode) artifact.get("location")).put("path", "other/card");
        artifact.put("sha256", "sha256:" + "a".repeat(64));
        assertEquals(expected, contentDigest(delivery));

        ((ObjectNode) delivery.path("files").get(1)).put("size", 6);
        String changedBaseline = contentDigest(delivery);
        assertNotEquals(expected, changedBaseline);
        artifact.put("contentDigest", "sha256:" + "b".repeat(64));
        assertNotEquals(changedBaseline, contentDigest(delivery));
    }

    @Test
    void duplicateFilePathsAndDuplicateArtifactIdsAreRejected() throws Exception {
        var manifest = (ObjectNode) vector().get("manifest");
        var duplicate = manifest.deepCopy();
        var files = (ArrayNode) duplicate.get("files");
        files.add(files.get(1).deepCopy());
        assertThrows(BundleRejectedException.class, () -> contentDigest(duplicate));
        var artifacts = (ArrayNode) manifest.get("artifacts");
        artifacts.add(artifacts.get(0).deepCopy());
        assertThrows(BundleRejectedException.class, () -> contentDigest(manifest));
    }

    private JsonNode vector() throws IOException {
        try (var input = getClass().getResourceAsStream("/content-digest-vector.json")) {
            return json.readTree(input);
        }
    }

    private String contentDigest(ObjectNode source) throws IOException {
        return BundleContentDigest.calculate(json.writeValueAsBytes(source));
    }
}
