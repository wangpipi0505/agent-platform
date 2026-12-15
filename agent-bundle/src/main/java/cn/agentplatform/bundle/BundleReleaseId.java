package cn.agentplatform.bundle;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.StreamReadFeature;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.HexFormat;
import org.erdtman.jcs.JsonCanonicalizer;

public final class BundleReleaseId {
    private static final String RELEASE_ID = "releaseId";
    private static final long MAX_SAFE_INTEGER = 9_007_199_254_740_991L;
    private static final ObjectMapper JSON =
            new ObjectMapper(JsonFactory.builder()
                    .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
                    .build())
                    .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);

    private BundleReleaseId() {}

    public static String calculate(byte[] manifestJson) {
        return calculate(parse(manifestJson));
    }

    /** 写回交付包标识后重新做 JCS，签名覆盖这份完整的清单字节。 */
    public static byte[] signingInput(byte[] manifestJson) {
        ObjectNode manifest = parse(manifestJson);
        manifest.put(RELEASE_ID, calculate(manifest));
        return canonicalize(manifest);
    }

    /** 核对清单原始字节及交付包标识。签名和文件完整性由验包入口核对。 */
    public static String verifyManifestId(byte[] canonicalManifest) {
        ObjectNode manifest = parse(canonicalManifest);
        if (!Arrays.equals(canonicalManifest, canonicalize(manifest))) {
            throw new IllegalArgumentException("Bundle manifest must be canonical UTF-8 JCS");
        }
        JsonNode claimed = manifest.get(RELEASE_ID);
        String expected = calculate(manifest);
        if (claimed == null || !claimed.isTextual() || !expected.equals(claimed.textValue())) {
            throw new IllegalArgumentException("Bundle releaseId does not match the manifest");
        }
        return expected;
    }

    private static String calculate(ObjectNode manifest) {
        // 仅去掉顶层标识，source 等下层对象中的同名字段仍属于哈希预映像。
        manifest.remove(RELEASE_ID);
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(canonicalize(manifest));
            return "sha256:" + HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is unavailable", e);
        }
    }

    private static ObjectNode parse(byte[] input) {
        try {
            String utf8 = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(input)).toString();
            if (JSON.readTree(utf8) instanceof ObjectNode manifest) {
                validateJsonValues(manifest);
                return manifest;
            }
        } catch (IOException e) {
            throw new IllegalArgumentException("Bundle manifest is not valid UTF-8 JSON", e);
        }
        throw new IllegalArgumentException("Bundle manifest must be a JSON object");
    }

    private static byte[] canonicalize(ObjectNode manifest) {
        try {
            return new JsonCanonicalizer(JSON.writeValueAsBytes(manifest)).getEncodedUTF8();
        } catch (IOException e) {
            throw new IllegalArgumentException("Bundle manifest cannot be canonicalized", e);
        }
    }

    private static void validateJsonValues(JsonNode node) {
        if (node.isContainerNode()) {
            node.fieldNames().forEachRemaining(BundleReleaseId::requireUnicode);
            node.forEach(BundleReleaseId::validateJsonValues);
        } else if (node.isTextual()) {
            requireUnicode(node.textValue());
        } else if (node.isNumber()) {
            double value = node.doubleValue();
            if (!Double.isFinite(value) || (node.isIntegralNumber() && Math.abs(value) > MAX_SAFE_INTEGER)) {
                throw new IllegalArgumentException("Bundle manifest number is outside the supported range");
            }
        }
    }

    private static void requireUnicode(String text) {
        for (int i = 0; i < text.length(); i++) {
            char unit = text.charAt(i);
            if (Character.isHighSurrogate(unit)
                    && i + 1 < text.length()
                    && Character.isLowSurrogate(text.charAt(i + 1))) {
                i++;
            } else if (Character.isSurrogate(unit)) {
                throw new IllegalArgumentException("Bundle manifest contains an unpaired Unicode surrogate");
            }
        }
    }
}
