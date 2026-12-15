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

final class BundleJson {
    private static final long MAX_SAFE_INTEGER = 9_007_199_254_740_991L;
    private static final ObjectMapper JSON =
            new ObjectMapper(JsonFactory.builder()
                    .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
                    .build())
                    .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);

    private BundleJson() {}

    static ObjectNode object() {
        return JSON.createObjectNode();
    }

    static ObjectNode parse(byte[] input) {
        try {
            String utf8 = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(input)).toString();
            if (JSON.readTree(utf8) instanceof ObjectNode document) {
                validateValues(document);
                return document;
            }
        } catch (IOException e) {
            // Jackson 的解析错误可能包含原始清单正文，不进入外部错误信封。
            throw new BundleRejectedException("BUNDLE_JSON_INVALID", "Expected a valid UTF-8 JSON object");
        }
        throw new BundleRejectedException("BUNDLE_JSON_INVALID", "Expected a JSON object");
    }

    static ObjectNode parseCanonical(byte[] bytes) {
        ObjectNode document = parse(bytes);
        if (!Arrays.equals(bytes, canonicalize(document))) {
            throw new BundleRejectedException("BUNDLE_JSON_NOT_CANONICAL", "Expected canonical UTF-8 JCS bytes");
        }
        return document;
    }

    static byte[] canonicalize(ObjectNode document) {
        try {
            validateValues(document);
            return new JsonCanonicalizer(JSON.writeValueAsBytes(document)).getEncodedUTF8();
        } catch (IOException e) {
            throw new BundleRejectedException("BUNDLE_JSON_INVALID", "Bundle JSON cannot be canonicalized");
        }
    }

    static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is unavailable", e);
        }
    }

    static String digest(byte[] material) {
        return "sha256:" + HexFormat.of().formatHex(sha256().digest(material));
    }

    static int compareUtf8(String left, String right) {
        return Arrays.compareUnsigned(left.getBytes(StandardCharsets.UTF_8), right.getBytes(StandardCharsets.UTF_8));
    }

    private static void validateValues(JsonNode node) {
        if (node.isContainerNode()) {
            node.fieldNames().forEachRemaining(BundleJson::requireUnicode);
            node.forEach(BundleJson::validateValues);
        } else if (node.isTextual()) {
            requireUnicode(node.textValue());
        } else if (node.isNumber()) {
            double value = node.doubleValue();
            if (!Double.isFinite(value) || (node.isIntegralNumber() && Math.abs(value) > MAX_SAFE_INTEGER)) {
                throw new BundleRejectedException("BUNDLE_JSON_INVALID", "Bundle number is outside the supported range");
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
                throw new BundleRejectedException("BUNDLE_JSON_INVALID", "Bundle JSON contains an unpaired surrogate");
            }
        }
    }
}
