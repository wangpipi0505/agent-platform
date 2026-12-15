package cn.agentplatform.bundle;

import com.fasterxml.jackson.databind.JsonNode;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.Signature;
import java.security.interfaces.EdECPublicKey;
import java.security.spec.X509EncodedKeySpec;
import java.time.DateTimeException;
import java.time.Instant;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashMap;
import java.util.Map;

/** 只接受部署侧预置信任根验证通过的发布密钥清单。 */
public final class ReleaseTrust {
    private static final String ED25519 = "Ed25519";
    private static final int SIGNATURE_BYTES = 64;
    private enum Status { ACTIVE, VERIFY_ONLY, REVOKED }
    private record Key(PublicKey publicKey, String fingerprint, Instant from, Instant until, Status status) {}

    private final long version;
    private final String digest;
    private final String rootFingerprint;
    private final Instant from;
    private final Instant until;
    private final Map<String, Key> keys;

    private ReleaseTrust(long version, String digest, String rootFingerprint,
                         Instant from, Instant until, Map<String, Key> keys) {
        this.version = version;
        this.digest = digest;
        this.rootFingerprint = rootFingerprint;
        this.from = from;
        this.until = until;
        this.keys = Map.copyOf(keys);
    }

    public static ReleaseTrust read(byte[] canonicalList, byte[] detachedSignature, PublicKey trustedRoot) {
        String rootFingerprint = fingerprint(trustedRoot);
        requireSignature(canonicalList, detachedSignature, trustedRoot, "TRUST_SIGNATURE_INVALID");
        var list = BundleJson.parseCanonical(canonicalList);
        BundleSchemas.requireTrust(list);
        Instant from = instant(list, "notBefore");
        Instant until = instant(list, "expiresAt");
        requireInterval(from, until);
        Map<String, Key> keys = new HashMap<>();
        for (JsonNode entry : list.path("keys")) {
            String keyId = entry.path("keyId").textValue();
            String fingerprint = entry.path("fingerprint").textValue();
            PublicKey key = decode(entry.path("publicKey").textValue());
            if (!fingerprint.equals(fingerprint(key)) || fingerprint.equals(rootFingerprint)) {
                throw new BundleRejectedException("TRUST_KEY_MISMATCH", "Release key fingerprint or key domain is invalid");
            }
            Instant keyFrom = instant(entry, "notBefore");
            Instant keyUntil = instant(entry, "notAfter");
            requireInterval(keyFrom, keyUntil);
            var status = Status.valueOf(entry.path("status").textValue());
            if (keys.putIfAbsent(keyId, new Key(key, fingerprint, keyFrom, keyUntil, status)) != null) {
                throw new BundleRejectedException("TRUST_KEY_DUPLICATE", "Duplicate release keyId");
            }
        }
        return new ReleaseTrust(list.path("version").longValue(), BundleJson.digest(canonicalList),
                rootFingerprint, from, until, keys);
    }

    public static PublicKey decode(String base64) {
        try {
            byte[] bytes = Base64.getDecoder().decode(base64);
            var key = KeyFactory.getInstance(ED25519).generatePublic(new X509EncodedKeySpec(bytes));
            if (!Arrays.equals(key.getEncoded(), bytes) || !Base64.getEncoder().encodeToString(bytes).equals(base64)) {
                throw new BundleRejectedException("TRUST_KEY_INVALID", "Expected canonical Ed25519 SPKI");
            }
            fingerprint(key);
            return key;
        } catch (GeneralSecurityException | IllegalArgumentException e) {
            throw new BundleRejectedException("TRUST_KEY_INVALID", "Expected canonical Ed25519 SPKI");
        }
    }

    public static String fingerprint(PublicKey key) {
        if (!(key instanceof EdECPublicKey ed) || !ED25519.equals(ed.getParams().getName())) {
            throw new BundleRejectedException("TRUST_KEY_INVALID", "Expected an Ed25519 public key");
        }
        return BundleJson.digest(key.getEncoded());
    }

    public long version() {
        return version;
    }

    public String signingFingerprint(String keyId, Instant trustedTime) {
        requireCurrent(trustedTime);
        var key = requireKey(keyId, trustedTime);
        if (key.status != Status.ACTIVE) {
            throw new BundleRejectedException("RELEASE_KEY_NOT_SIGNING", "This release key can only verify");
        }
        return key.fingerprint;
    }

    /** 上一份清单可以过期，仍保留版本下限与吊销记录。 */
    public void checkUpdateFrom(ReleaseTrust previous, Instant trustedTime) {
        requireCurrent(trustedTime);
        if (previous == null) return;
        if (!rootFingerprint.equals(previous.rootFingerprint)) {
            throw new BundleRejectedException("TRUST_ROOT_MISMATCH", "The trust root changed");
        }
        if (version < previous.version) {
            throw new BundleRejectedException("TRUST_ROLLBACK", "The trust list version was rolled back");
        }
        if (version == previous.version && !digest.equals(previous.digest)) {
            throw new BundleRejectedException("TRUST_VERSION_CONFLICT", "The trust list version has different contents");
        }
        previous.keys.forEach((id, old) -> {
            Key next = keys.get(id);
            if (old.status == Status.REVOKED && (next == null || next.status != Status.REVOKED)) {
                throw new BundleRejectedException("TRUST_REVOCATION_LOST", "A revoked release key was removed or restored");
            }
            if (next != null && !next.fingerprint.equals(old.fingerprint)) {
                throw new BundleRejectedException("TRUST_KEY_MISMATCH", "An existing keyId changed public key");
            }
        });
    }

    public String verifyBundle(byte[] canonicalManifest, byte[] signature, Instant trustedTime) {
        var manifest = BundleJson.parseCanonical(canonicalManifest);
        Key key = keyFor(manifest, trustedTime);
        requireSignature(canonicalManifest, signature, key.publicKey, "BUNDLE_SIGNATURE_INVALID");
        return BundleReleaseId.verifyManifestId(manifest);
    }

    public byte[] signBundle(byte[] canonicalManifest, PrivateKey publishingKey, Instant trustedTime) {
        var manifest = BundleJson.parseCanonical(canonicalManifest);
        BundleReleaseId.verifyManifestId(manifest);
        Key key = keyFor(manifest, trustedTime);
        if (key.status != Status.ACTIVE) {
            throw new BundleRejectedException("RELEASE_KEY_NOT_SIGNING", "This release key can only verify");
        }
        byte[] detached;
        try {
            var signer = Signature.getInstance(ED25519);
            signer.initSign(publishingKey);
            signer.update(canonicalManifest);
            detached = signer.sign();
        } catch (GeneralSecurityException e) {
            throw new BundleRejectedException("RELEASE_SIGNING_FAILED", "Cannot sign with the configured key");
        }
        requireSignature(canonicalManifest, detached, key.publicKey, "RELEASE_KEY_MISMATCH");
        return detached;
    }

    private Key keyFor(JsonNode manifest, Instant time) {
        requireCurrent(time);
        var info = manifest.path("signature");
        if (!ED25519.equals(info.path("algorithm").textValue())) {
            throw new BundleRejectedException("RELEASE_KEY_MISMATCH", "Unsupported release signature algorithm");
        }
        var key = requireKey(info.path("keyId").textValue(), time);
        if (!key.fingerprint.equals(info.path("fingerprint").textValue())) {
            throw new BundleRejectedException("RELEASE_KEY_MISMATCH", "Release key fingerprint does not match");
        }
        return key;
    }

    private Key requireKey(String id, Instant time) {
        Key key = id == null ? null : keys.get(id);
        if (key == null) {
            throw new BundleRejectedException("RELEASE_KEY_UNKNOWN", "Release keyId is absent from the trust list");
        }
        if (key.status == Status.REVOKED) {
            throw new BundleRejectedException("RELEASE_KEY_REVOKED", "The release key was revoked");
        }
        if (time.isBefore(key.from) || !time.isBefore(key.until)) {
            throw new BundleRejectedException("RELEASE_KEY_NOT_CURRENT", "The release key is outside its validity interval");
        }
        return key;
    }

    private void requireCurrent(Instant time) {
        if (time == null) {
            throw new BundleRejectedException("TRUST_CLOCK_UNAVAILABLE", "A trusted time is required");
        }
        if (time.isBefore(from) || !time.isBefore(until)) {
            throw new BundleRejectedException("TRUST_NOT_CURRENT", "The trust list is outside its validity interval");
        }
    }

    private static void requireSignature(byte[] data, byte[] signature, PublicKey key, String reason) {
        if (signature != null && signature.length == SIGNATURE_BYTES) {
            try {
                var checker = Signature.getInstance(ED25519);
                checker.initVerify(key);
                checker.update(data);
                if (checker.verify(signature)) return;
            } catch (GeneralSecurityException e) {
                throw new BundleRejectedException(reason, "Ed25519 verification failed");
            }
        }
        throw new BundleRejectedException(reason, "Ed25519 verification failed");
    }

    private static Instant instant(JsonNode node, String field) {
        try {
            return Instant.parse(node.path(field).textValue());
        } catch (DateTimeException e) {
            throw new BundleRejectedException("TRUST_SCHEMA_INVALID", "Invalid trust timestamp");
        }
    }

    private static void requireInterval(Instant from, Instant until) {
        if (!from.isBefore(until)) {
            throw new BundleRejectedException("TRUST_SCHEMA_INVALID", "Trust validity interval is empty or reversed");
        }
    }
}
