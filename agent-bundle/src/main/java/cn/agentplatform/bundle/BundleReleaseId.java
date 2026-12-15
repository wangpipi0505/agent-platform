package cn.agentplatform.bundle;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

public final class BundleReleaseId {
    private static final String RELEASE_ID = "releaseId";

    private BundleReleaseId() {}

    public static String calculate(byte[] manifestJson) {
        return calculate(BundleJson.parse(manifestJson));
    }

    /** 写回交付包标识后重新做 JCS，签名覆盖这份完整的清单字节。 */
    public static byte[] signingInput(byte[] manifestJson) {
        ObjectNode manifest = BundleJson.parse(manifestJson);
        manifest.put(RELEASE_ID, calculate(manifest));
        return BundleJson.canonicalize(manifest);
    }

    /** 核对清单原始字节及交付包标识。签名和文件完整性由验包入口核对。 */
    public static String verifyManifestId(byte[] canonicalManifest) {
        return verifyManifestId(BundleJson.parseCanonical(canonicalManifest));
    }

    static String verifyManifestId(ObjectNode manifest) {
        JsonNode claimed = manifest.get(RELEASE_ID);
        String expected = calculate(manifest.deepCopy());
        if (claimed == null || !claimed.isTextual() || !expected.equals(claimed.textValue())) {
            throw new BundleRejectedException("BUNDLE_RELEASE_ID_MISMATCH", "Bundle releaseId does not match the manifest");
        }
        return expected;
    }

    private static String calculate(ObjectNode manifest) {
        // 仅去掉顶层标识，source 等下层对象中的同名字段仍属于哈希预映像。
        manifest.remove(RELEASE_ID);
        return BundleJson.digest(BundleJson.canonicalize(manifest));
    }
}
