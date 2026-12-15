package cn.agentplatform.bundle;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;
import static java.nio.file.StandardCopyOption.ATOMIC_MOVE;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.github.luben.zstd.ZstdOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.PrivateKey;
import java.time.Instant;
import java.util.Map;
import java.util.TreeMap;
import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream;

public final class BundleWriter {
    private BundleWriter() {}

    public static String contentDigest(Path content, byte[] manifestTemplate) throws IOException {
        return BundleContentDigest.calculate(assembleManifest(manifestTemplate, BundleFiles.readDirectory(content)));
    }

    public static BundleVerifier.Result write(Path content, Path output, byte[] manifestTemplate,
                                              ReleaseTrust trust, PrivateKey key, Instant trustedTime,
                                              String runtimeVersion) throws IOException {
        var inventory = BundleFiles.readDirectory(content);
        var manifest = assembleManifest(manifestTemplate, inventory);
        manifest.put("contentDigest", BundleContentDigest.calculate(manifest));
        byte[] signed = BundleReleaseId.signingInput(BundleJson.canonicalize(manifest));
        var document = BundleJson.parse(signed);
        BundleSchemas.requireManifest(document);
        BundleRuntime.requireCompatible(document.path("runtime"), null, runtimeVersion);
        byte[] signature = trust.signBundle(signed, key, trustedTime);

        Path deliveryRoot = output.toAbsolutePath().normalize().getParent();
        if (Files.exists(output, NOFOLLOW_LINKS)) {
            throw new BundleRejectedException("BUNDLE_DESTINATION_EXISTS", "Bundle destination already exists");
        }
        Path pending = Files.createTempFile(deliveryRoot, ".bundle-", ".tar.zst");
        try {
            writeArchive(content, pending, sorted(inventory), signed, signature);
            // 成品回验同时覆盖打包期间源文件变动与丢失的随附制品。
            var result = BundleVerifier.verify(pending, deliveryRoot, trust, trustedTime, null, runtimeVersion, null);
            Files.move(pending, output, ATOMIC_MOVE);
            return result;
        } finally {
            Files.deleteIfExists(pending);
        }
    }

    private static ObjectNode assembleManifest(byte[] template, BundleFiles.Inventory inventory) {
        var manifest = BundleJson.parse(template);
        if (inventory.files().containsKey(BundleFiles.MANIFEST) || inventory.files().containsKey(BundleFiles.SIGNATURE)) {
            throw new BundleRejectedException("BUNDLE_DUPLICATE_ENTRY", "Prepared content already contains Bundle metadata");
        }
        var files = manifest.putArray("files");
        sorted(inventory).forEach((name, data) ->
                files.addObject().put("path", name).put("size", data.size()).put("sha256", data.digest()));
        return manifest;
    }

    private static Map<String, BundleFiles.FileData> sorted(BundleFiles.Inventory inventory) {
        Map<String, BundleFiles.FileData> sorted = new TreeMap<>(BundleJson::compareUtf8);
        sorted.putAll(inventory.files());
        return sorted;
    }

    private static void writeArchive(Path content, Path pending, Map<String, BundleFiles.FileData> source,
                                     byte[] manifest, byte[] signature) throws IOException {
        try (var zstd = new ZstdOutputStream(Files.newOutputStream(pending));
                var tar = new TarArchiveOutputStream(zstd, "UTF-8")) {
            tar.setLongFileMode(TarArchiveOutputStream.LONGFILE_POSIX);
            tar.setBigNumberMode(TarArchiveOutputStream.BIGNUMBER_POSIX);
            add(tar, BundleFiles.MANIFEST, manifest);
            for (var file : source.entrySet()) {
                tar.putArchiveEntry(entry(file.getKey(), file.getValue().size()));
                try (var input = Files.newInputStream(content.resolve(file.getKey()), NOFOLLOW_LINKS)) {
                    input.transferTo(tar);
                }
                tar.closeArchiveEntry();
            }
            add(tar, BundleFiles.SIGNATURE, signature);
        }
    }

    private static void add(TarArchiveOutputStream tar, String name, byte[] data) throws IOException {
        tar.putArchiveEntry(entry(name, data.length));
        tar.write(data);
        tar.closeArchiveEntry();
    }

    private static TarArchiveEntry entry(String path, long size) {
        var entry = new TarArchiveEntry(path);
        entry.setSize(size);
        entry.setMode(0644);
        entry.setModTime(0);
        return entry;
    }
}
