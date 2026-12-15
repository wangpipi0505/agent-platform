package cn.agentplatform.bundle;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.Signature;
import java.time.Instant;
import java.util.Base64;
import org.erdtman.jcs.JsonCanonicalizer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class ReleaseTrustTest {
    private static final Instant NOW = Instant.parse("2026-12-15T00:00:00Z");
    private static final Instant LATER = NOW.plusSeconds(600);
    private static final ObjectMapper JSON = new ObjectMapper();
    private KeyPair root;
    private KeyPair previousKey;
    private KeyPair nextKey;

    @BeforeEach
    void allocateKeys() throws Exception {
        var generator = KeyPairGenerator.getInstance("Ed25519");
        root = generator.generateKeyPair();
        previousKey = generator.generateKeyPair();
        nextKey = generator.generateKeyPair();
    }

    @Test
    void rotationAllowsOldVerificationUntilRevokedAndRejectsRollbackAfterRestart() throws Exception {
        var initial = list(1, key("old", previousKey, "ACTIVE"));
        var signingInput = bundle("old", previousKey);
        byte[] signed = initial.signBundle(signingInput, previousKey.getPrivate(), NOW);
        var rotated = list(2, key("old", previousKey, "VERIFY_ONLY"), key("new", nextKey, "ACTIVE"));
        rotated.checkUpdateFrom(initial, NOW);
        assertEquals(BundleReleaseId.calculate(signingInput), rotated.verifyBundle(signingInput, signed, NOW));
        rejects("RELEASE_KEY_NOT_SIGNING", () -> rotated.signBundle(signingInput, previousKey.getPrivate(), NOW));

        var revoked = list(3, key("old", previousKey, "REVOKED"), key("new", nextKey, "ACTIVE"));
        revoked.checkUpdateFrom(rotated, NOW);
        rejects("RELEASE_KEY_REVOKED", () -> revoked.verifyBundle(signingInput, signed, NOW));
        rejects("TRUST_ROLLBACK", () -> rotated.checkUpdateFrom(revoked, NOW));
        var revived = list(4, key("old", previousKey, "ACTIVE"), key("new", nextKey, "ACTIVE"));
        rejects("TRUST_REVOCATION_LOST", () -> revived.checkUpdateFrom(revoked, NOW));
        var removed = list(4, key("new", nextKey, "ACTIVE"));
        rejects("TRUST_REVOCATION_LOST", () -> removed.checkUpdateFrom(revoked, NOW));
    }

    @Test
    void checksTrustedRootBundleBytesAndExactPublicKeyIdentity() throws Exception {
        var trust = list(1, key("new", nextKey, "ACTIVE"));
        byte[] bundle = bundle("new", nextKey);
        byte[] detached = trust.signBundle(bundle, nextKey.getPrivate(), NOW);
        byte[] changed = bundle("new", nextKey, "other");
        rejects("BUNDLE_SIGNATURE_INVALID", () -> trust.verifyBundle(changed, detached, NOW));
        rejects("RELEASE_KEY_MISMATCH", () -> trust.verifyBundle(bundle("new", previousKey), detached, NOW));
        rejects("RELEASE_KEY_UNKNOWN", () -> trust.verifyBundle(bundle("other", nextKey), detached, NOW));
        byte[] trustBytes = trustBytes(1, key("new", nextKey, "ACTIVE"));
        rejects("TRUST_SIGNATURE_INVALID", () -> ReleaseTrust.read(trustBytes, sign(trustBytes, nextKey), root.getPublic()));
    }

    @Test
    void timeBoundsAndSameVersionContentAreEnforced() throws Exception {
        var active = key("new", nextKey, "ACTIVE");
        var current = list(1, active);
        var conflicting = list(1, key("old", previousKey, "ACTIVE"));
        rejects("TRUST_VERSION_CONFLICT", () -> conflicting.checkUpdateFrom(current, NOW));
        rejects("TRUST_NOT_CURRENT", () -> current.checkUpdateFrom(null, LATER));
        rejects("TRUST_CLOCK_UNAVAILABLE", () -> current.checkUpdateFrom(null, null));
        var futureKey = active.deepCopy().put("notBefore", NOW.plusSeconds(1).toString());
        rejects("RELEASE_KEY_NOT_CURRENT", () -> list(2, futureKey).signBundle(bundle("new", nextKey), nextKey.getPrivate(), NOW));
        var expiringKey = active.deepCopy().put("notAfter", NOW.plusSeconds(1).toString());
        var soonExpired = list(2, expiringKey);
        byte[] bundle = bundle("new", nextKey);
        var signature = soonExpired.signBundle(bundle, nextKey.getPrivate(), NOW);
        rejects("RELEASE_KEY_NOT_CURRENT", () -> soonExpired.verifyBundle(bundle, signature, NOW.plusSeconds(1)));
    }

    @Test
    void trustListRejectsDuplicateIdsAndTrustRootUsedAsReleaseKey() throws Exception {
        rejects("TRUST_KEY_DUPLICATE", () -> list(1, key("same", previousKey, "ACTIVE"), key("same", nextKey, "ACTIVE")));
        rejects("TRUST_KEY_MISMATCH", () -> list(1, key("root", root, "ACTIVE")));
    }

    private ReleaseTrust list(int version, ObjectNode... keys) throws Exception {
        var input = trustBytes(version, keys);
        return ReleaseTrust.read(input, sign(input, root), root.getPublic());
    }

    private byte[] trustBytes(int version, ObjectNode... keys) throws Exception {
        var trust = JSON.createObjectNode()
                .put("version", version)
                .put("notBefore", NOW.toString())
                .put("expiresAt", LATER.toString());
        var items = trust.putArray("keys");
        for (var key : keys) items.add(key);
        return new JsonCanonicalizer(JSON.writeValueAsBytes(trust)).getEncodedUTF8();
    }

    private ObjectNode key(String id, KeyPair pair, String status) {
        return metadata(id, pair)
                .put("publicKey", Base64.getEncoder().encodeToString(pair.getPublic().getEncoded()))
                .put("notBefore", NOW.toString())
                .put("notAfter", LATER.toString())
                .put("status", status);
    }

    private ObjectNode metadata(String id, KeyPair pair) {
        return JSON.createObjectNode().put("keyId", id)
                .put("algorithm", "Ed25519")
                .put("fingerprint", ReleaseTrust.fingerprint(pair.getPublic()));
    }

    private byte[] bundle(String id, KeyPair pair) throws Exception {
        return bundle(id, pair, "proof");
    }

    private byte[] bundle(String id, KeyPair pair, String appCode) throws Exception {
        var manifest = JSON.createObjectNode().put("appCode", appCode);
        manifest.set("signature", metadata(id, pair));
        return BundleReleaseId.signingInput(JSON.writeValueAsBytes(manifest));
    }

    private static byte[] sign(byte[] input, KeyPair keys) throws Exception {
        var signer = Signature.getInstance("Ed25519");
        signer.initSign(keys.getPrivate());
        signer.update(input);
        return signer.sign();
    }

    private static void rejects(String reason, org.junit.jupiter.api.function.Executable operation) {
        assertEquals(reason, assertThrows(BundleRejectedException.class, operation).code());
    }
}
