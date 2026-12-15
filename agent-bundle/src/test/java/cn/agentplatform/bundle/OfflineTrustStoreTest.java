package cn.agentplatform.bundle;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.KeyPairGenerator;
import java.security.Signature;
import java.time.Instant;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class OfflineTrustStoreTest {
    private static final Instant NOW = Instant.parse("2026-12-15T00:00:00Z");
    @TempDir Path directory;

    @Test
    void verifiedVersionSurvivesRestartAndARejectedUpdateCannotReplaceIt() throws Exception {
        var root = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        var store = new OfflineTrustStore(directory, root.getPublic());
        byte[] current = trustBytes(4);
        byte[] older = trustBytes(3);
        store.accept(current, sign(current, root.getPrivate()), NOW);

        var restarted = new OfflineTrustStore(directory, root.getPublic());
        assertEquals(4, restarted.current(NOW).version());
        assertEquals("TRUST_ROLLBACK",
                assertThrows(BundleRejectedException.class,
                        () -> restarted.accept(older, sign(older, root.getPrivate()), NOW)).code());
        assertEquals("TRUST_SIGNATURE_INVALID",
                assertThrows(BundleRejectedException.class, () -> restarted.accept(trustBytes(5), new byte[64], NOW)).code());
        assertEquals(4, restarted.current(NOW).version());
    }

    private static byte[] trustBytes(int version) {
        return ("{\"expiresAt\":\"2027-01-01T00:00:00Z\",\"keys\":[],"
                + "\"notBefore\":\"2026-12-15T00:00:00Z\",\"version\":" + version + "}")
                .getBytes(StandardCharsets.UTF_8);
    }

    private static byte[] sign(byte[] payload, java.security.PrivateKey key) throws Exception {
        var signature = Signature.getInstance("Ed25519");
        signature.initSign(key);
        signature.update(payload);
        return signature.sign();
    }
}
