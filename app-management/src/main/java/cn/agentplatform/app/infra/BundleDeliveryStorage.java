package cn.agentplatform.app.infra;

import static java.nio.charset.StandardCharsets.UTF_8;
import static java.nio.file.LinkOption.NOFOLLOW_LINKS;
import static java.nio.file.StandardCopyOption.ATOMIC_MOVE;

import cn.agentplatform.bundle.BundleRejectedException;
import cn.agentplatform.bundle.BundleRuntime;
import cn.agentplatform.bundle.BundleVerifier;
import cn.agentplatform.bundle.BundleWriter;
import cn.agentplatform.bundle.OfflineTrustStore;
import cn.agentplatform.bundle.ReleaseTrust;
import cn.agentplatform.common.Actor;
import cn.agentplatform.common.Json;
import cn.agentplatform.common.PlatformException;
import cn.agentplatform.common.SecretVault;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.spec.PKCS8EncodedKeySpec;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

@Component
public class BundleDeliveryStorage {
    public static final List<String> FILES = List.of("bundle.tar.zst", "release-trust.json", "release-trust.sig", "SHA256SUMS");
    private static final String ARCHIVE = "bundle.tar.zst";
    private static final String RUNTIME_VERSION = "1.0.0";

    private final String storageRoot;
    private final String rootKeyFile;
    private final String trustListFile;
    private final String trustSignatureFile;
    private final String trustState;
    private final String publisherId;
    private final String signingKeyRef;
    private final Object trustUpdate = new Object();

    public BundleDeliveryStorage(@Value("${agent.bundle.storage-root:}") String storageRoot,
            @Value("${agent.bundle.root-public-key:}") String rootKeyFile,
            @Value("${agent.bundle.trust-list:}") String trustListFile,
            @Value("${agent.bundle.trust-signature:}") String trustSignatureFile,
            @Value("${agent.bundle.trust-state:}") String trustState,
            @Value("${agent.bundle.publisher-id:}") String publisherId,
            @Value("${agent.bundle.signing-key-ref:}") String signingKeyRef) {
        this.storageRoot = storageRoot;
        this.rootKeyFile = rootKeyFile;
        this.trustListFile = trustListFile;
        this.trustSignatureFile = trustSignatureFile;
        this.trustState = trustState;
        this.publisherId = publisherId;
        this.signingKeyRef = signingKeyRef;
    }

    public record Delivery(UUID storageId, BundleVerifier.Result result, String rootFingerprint) {}
    private record TrustMaterial(PublicKey root, ReleaseTrust trust, byte[] list, byte[] signature) {}

    public Delivery publish(Actor actor, ObjectNode manifest, Map<String, JsonNode> files) {
        var time = Instant.now();
        Path pending = null;
        try {
            BundleRuntime.requireCompatible(manifest.path("runtime"), null, RUNTIME_VERSION);
            var material = trust(time);
            var writer = signingKey(actor);
            var document = manifest.deepCopy().put("createdAt", time.toString()).put("createdBy", actor.principalId());
            document.putObject("signature").put("keyId", publisherId).put("algorithm", "Ed25519")
                    .put("fingerprint", material.trust().signingFingerprint(publisherId, time));
            Path root = root();
            pending = Files.createTempDirectory(root, ".bundle-export-");
            Path content = Files.createDirectory(pending.resolve("content"));
            for (var entry : files.entrySet()) writeJson(content, entry.getKey(), entry.getValue());
            byte[] template = Json.canonical(document).getBytes(UTF_8);
            var contentDigest = BundleWriter.contentDigest(content, template);
            var smoke = checkPreparedFiles(content, manifest, files, contentDigest);
            writeJson(content, "evals/reports/export.json", smoke);

            var result = BundleWriter.write(content, pending.resolve(ARCHIVE), template, material.trust(), writer,
                    time, RUNTIME_VERSION);
            clearOwnedDirectory(content);
            Files.write(pending.resolve("release-trust.json"), material.list());
            Files.write(pending.resolve("release-trust.sig"), material.signature());
            Files.writeString(pending.resolve("SHA256SUMS"), checksumLine(result.archiveSha256()));
            var id = UUID.randomUUID();
            // Downloads use a committed database receipt. No request can name a staging directory or an orphan.
            Files.move(pending, root.resolve(id.toString()), ATOMIC_MOVE);
            return new Delivery(id, result, ReleaseTrust.fingerprint(material.root()));
        } catch (BundleRejectedException rejected) {
            throw new PlatformException(409, rejected.code(), "交付包未能通过签发或校验");
        } catch (IOException | GeneralSecurityException problem) {
            throw unavailable();
        } finally {
            if (pending != null) {
                try {
                    clearOwnedDirectory(pending);
                } catch (IOException cleanup) {
                    org.slf4j.LoggerFactory.getLogger(BundleDeliveryStorage.class).warn("Bundle staging cleanup failed");
                }
            }
        }
    }

    public Path downloadable(UUID storageId, String filename, String releaseId, String archiveSha256, long trustVersion) {
        if (!FILES.contains(filename)) throw new PlatformException(404, "BUNDLE_FILE_NOT_FOUND", "交付文件不存在");
        try {
            Path dir = root().resolve(storageId.toString());
            Path requested = dir.resolve(filename);
            if (!Files.isDirectory(dir, NOFOLLOW_LINKS) || !Files.isRegularFile(requested, NOFOLLOW_LINKS))
                throw new PlatformException(404, "BUNDLE_FILE_NOT_FOUND", "交付文件不存在");
            var time = Instant.now();
            var trust = trust(time);
            var result = BundleVerifier.verify(dir.resolve(ARCHIVE), dir, trust.trust(), time, null,
                    RUNTIME_VERSION, archiveSha256);
            if (!releaseId.equals(result.releaseId())) throw new PlatformException(
                    409, "BUNDLE_RELEASE_ID_MISMATCH", "交付文件与签发回执不符");
            if (filename.startsWith("release-trust")) {
                var saved = ReleaseTrust.read(readBounded(dir.resolve("release-trust.json"), 2 * 1024 * 1024),
                        readBounded(dir.resolve("release-trust.sig"), 64), trust.root());
                if (saved.version() != trustVersion) throw new PlatformException(
                        409, "BUNDLE_TRUST_MISMATCH", "随包信任清单与签发回执不符");
            }
            if ("SHA256SUMS".equals(filename)
                    && !checksumLine(archiveSha256).equals(new String(readBounded(requested, 128), UTF_8))) {
                throw new PlatformException(409, "BUNDLE_ARCHIVE_DIGEST_MISMATCH", "归档校验和文件与签发回执不符");
            }
            return requested;
        } catch (BundleRejectedException rejected) {
            throw new PlatformException(409, rejected.code(), "交付物或签发信任已无法通过校验");
        } catch (IOException problem) {
            throw unavailable();
        }
    }

    private static ObjectNode checkPreparedFiles(Path content, JsonNode manifest, Map<String, JsonNode> files,
                                                  String contentDigest) throws IOException {
        var validation = Json.object().put("mode", "OFFLINE_DRY_RUN").put("contentDigest", contentDigest)
                .put("profile", manifest.path("runtime").path("profile").asText());
        var reread = new ArrayList<String>();
        for (var entry : files.entrySet()) {
            var actual = Json.read(Files.readString(content.resolve(entry.getKey()), UTF_8));
            if (!entry.getValue().equals(actual))
                throw new PlatformException(409, "BUNDLE_SMOKE_FAILED", "暂存文件回读与冻结来源不一致");
            reread.add(entry.getKey());
        }
        reread.sort(Comparator.naturalOrder());
        validation.set("verifiedFiles", Json.tree(reread));
        return validation.put("status", "PASSED").put("platformRequests", 0);
    }

    private Path root() throws IOException {
        Path root = configuredPath(storageRoot);
        Path state = configuredPath(trustState);
        if (root.startsWith(state) || state.startsWith(root)) throw unavailable();
        Files.createDirectories(root);
        if (!Files.isDirectory(root, NOFOLLOW_LINKS)) throw unavailable();
        return root;
    }

    private TrustMaterial trust(Instant now) throws IOException {
        var root = ReleaseTrust.decode(new String(readBounded(rootKeyFile, 1024), UTF_8).strip());
        byte[] list = readBounded(trustListFile, 2 * 1024 * 1024);
        byte[] signature = readBounded(trustSignatureFile, 64);
        var state = new OfflineTrustStore(configuredPath(trustState), root);
        synchronized (trustUpdate) {
            return new TrustMaterial(root, state.accept(list, signature, now), list, signature);
        }
    }

    private PrivateKey signingKey(Actor actor) throws GeneralSecurityException {
        if (publisherId.isBlank() || signingKeyRef.isBlank()) throw unavailable();
        byte[] encoded = null;
        try {
            encoded = Base64.getDecoder().decode(SecretVault.resolve(signingKeyRef, actor));
            return KeyFactory.getInstance("Ed25519").generatePrivate(new PKCS8EncodedKeySpec(encoded));
        } catch (IllegalArgumentException | IllegalStateException badConfiguration) {
            throw unavailable();
        } finally {
            if (encoded != null) Arrays.fill(encoded, (byte) 0);
        }
    }

    private static byte[] readBounded(String file, int maxBytes) throws IOException {
        return readBounded(configuredPath(file), maxBytes);
    }

    private static byte[] readBounded(Path file, int maxBytes) throws IOException {
        try (var input = Files.newInputStream(file, NOFOLLOW_LINKS)) {
            byte[] bytes = input.readNBytes(maxBytes + 1);
            if (bytes.length == 0 || bytes.length > maxBytes) throw unavailable();
            return bytes;
        }
    }

    private static String checksumLine(String sha256) {
        return sha256.substring(7) + "  " + ARCHIVE + "\n";
    }

    private static Path configuredPath(String file) {
        if (file == null || file.isBlank()) throw unavailable();
        return Path.of(file).toAbsolutePath().normalize();
    }

    private static void writeJson(Path content, String name, JsonNode data) throws IOException {
        Path file = content.resolve(name).normalize();
        if (!file.startsWith(content)) throw unavailable();
        Files.createDirectories(file.getParent());
        Files.writeString(file, Json.canonical(data), UTF_8);
    }

    private static void clearOwnedDirectory(Path staging) throws IOException {
        if (Files.notExists(staging, NOFOLLOW_LINKS)) return;
        try (var tree = Files.walk(staging)) {
            for (Path owned : tree.sorted(Comparator.reverseOrder()).toList()) Files.delete(owned);
        }
    }

    private static PlatformException unavailable() {
        return new PlatformException(503, "BUNDLE_DELIVERY_UNAVAILABLE", "离线签发或交付配置暂不可用");
    }
}
