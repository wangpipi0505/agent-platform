package cn.agentplatform.monitor.domain;

import cn.agentplatform.common.Digest;
import cn.agentplatform.common.PlatformException;
import cn.agentplatform.common.authority.DiagnosticImportBinding;
import com.fasterxml.jackson.databind.JsonNode;
import org.apache.commons.compress.archivers.zip.UnixStat;
import org.apache.commons.compress.archivers.zip.ZipFile;
import org.apache.commons.compress.utils.SeekableInMemoryByteChannel;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.PublicKey;
import java.security.Signature;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.Map;
import java.util.TreeSet;
import java.util.regex.Pattern;
import java.util.zip.CRC32;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/** Validates uploaded ZIPs in memory. Entry names never become filesystem paths. */
public final class DiagnosticArchive {
    private static final int MAX_EXPANDED_BYTES = 64 * 1024 * 1024;
    private static final int MAX_ENTRIES = 64;
    private static final int MAX_MANIFEST_BYTES = 256 * 1024;
    private static final int MAX_REPORT_BYTES = 8 * 1024 * 1024;
    private static final int SIGNATURE_BYTES = 64;
    private static final Pattern ENTRY_PATH = Pattern.compile("[A-Za-z0-9_.-]+(?:/[A-Za-z0-9_.-]+)*");
    private static final String MANIFEST = "manifest.json";
    private static final String DETACHED_SIGNATURE = "manifest.sig";
    private static final String REPORT = "report.json";

    private DiagnosticArchive() {}

    private record Entry(long size, long crc, int method) {}
    private record Material(String digest, long size, byte[] captured) {}

    public record Parsed(JsonNode manifest, JsonNode report, byte[] archive, String archiveDigest,
                         byte[] manifestBytes, String manifestDigest, byte[] signature) {
        public String keyId() {
            return manifest.path("signature").path("keyId").textValue();
        }

        public void verifySignature(PublicKey key) {
            try {
                var verifier = Signature.getInstance("Ed25519");
                verifier.initVerify(key);
                verifier.update(manifestBytes);
                if (verifier.verify(signature)) return;
            } catch (GeneralSecurityException ignored) {
                // Malformed signatures and mismatched keys are rejected before persistence.
            }
            throw invalidSignature();
        }
    }

    public static Parsed read(InputStream input, long declaredSize, String expectedDigest) {
        if (declaredSize > DiagnosticImportBinding.MAX_ARCHIVE_BYTES) throw limit();
        try {
            byte[] archive = input.readNBytes(DiagnosticImportBinding.MAX_ARCHIVE_BYTES + 1);
            if (archive.length > DiagnosticImportBinding.MAX_ARCHIVE_BYTES) throw limit();
            String archiveDigest = Digest.sha256(archive);
            if (!archiveDigest.equals(expectedDigest)) {
                throw new PlatformException(400, "DIAGNOSTIC_ARCHIVE_DIGEST_MISMATCH", "诊断归档的 SHA-256 与请求不符");
            }
            return parse(archive, archiveDigest);
        } catch (IOException | IllegalArgumentException error) {
            throw invalidZip();
        }
    }

    private static Parsed parse(byte[] archive, String archiveDigest) throws IOException {
        Map<String, Material> materials = readEntries(archive, directory(archive));
        var manifestFile = materials.get(MANIFEST);
        if (manifestFile == null) throw invalidManifest();
        JsonNode manifest = DiagnosticSchemas.manifest(manifestFile.captured());
        var expected = new HashSet<String>();
        expected.add(MANIFEST);
        var descriptor = manifest.path("signature");
        byte[] signatureBytes = null;
        if (!descriptor.isMissingNode()) {
            String path = descriptor.path("path").textValue();
            var signature = materials.get(path);
            if (!expected.add(path) || signature == null || signature.size() != SIGNATURE_BYTES) {
                throw invalidSignature();
            }
            signatureBytes = signature.captured();
        } else if (materials.containsKey(DETACHED_SIGNATURE)) {
            throw invalidSignature();
        }
        for (JsonNode file : manifest.path("files")) {
            String path = file.path("path").textValue();
            if (!expected.add(path) || DETACHED_SIGNATURE.equals(path)) throw invalidManifest();
            var actual = materials.get(path);
            if (actual == null) throw invalidManifest();
            if (actual.size() != file.path("size").longValue()
                    || !actual.digest().equals(file.path("sha256").textValue())) {
                throw new PlatformException(400, "DIAGNOSTIC_FILE_DIGEST_MISMATCH", "诊断包材料的长度或校验和不符");
            }
        }
        if (!expected.equals(materials.keySet()) || !materials.containsKey(REPORT)) throw invalidManifest();
        var report = DiagnosticSchemas.report(materials.get(REPORT).captured());
        if (!manifest.path("reportId").equals(report.path("reportId"))) throw invalidManifest();
        if ("platform".equals(report.path("source").textValue())) {
            throw new PlatformException(400, "DIAGNOSTIC_REPORT_INVALID", "离线导入要求独立运行时报告");
        }
        return new Parsed(manifest, report, archive, "sha256:" + archiveDigest, manifestFile.captured(),
                manifestFile.digest(), signatureBytes);
    }

    private static Map<String, Entry> directory(byte[] archive) throws IOException {
        int count = entryCount(archive);
        var result = new HashMap<String, Entry>();
        var foldedNames = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
        long expanded = 0;
        try (var zip = ZipFile.builder().setSeekableByteChannel(new SeekableInMemoryByteChannel(archive))
                .setUseUnicodeExtraFields(false).get()) {
            var entries = zip.getEntries();
            while (entries.hasMoreElements()) {
                var entry = entries.nextElement();
                String name = entry.getName();
                int type = entry.getUnixMode() & UnixStat.FILE_TYPE_FLAG;
                if (!safePath(name) || !foldedNames.add(name) || entry.isDirectory()
                        || type != 0 && type != UnixStat.FILE_FLAG || !zip.canReadEntryData(entry)
                        || entry.getMethod() != ZipEntry.STORED && entry.getMethod() != ZipEntry.DEFLATED
                        || entry.getSize() < 0 || entry.getCrc() < 0 || entry.getCompressedSize() < 0) {
                    throw invalidZip();
                }
                if (result.size() == count) throw invalidZip();
                long size = entry.getSize();
                if (size > entryLimit(name) || expanded + size > MAX_EXPANDED_BYTES) throw limit();
                expanded += size;
                result.put(name, new Entry(size, entry.getCrc(), entry.getMethod()));
            }
        }
        if (result.size() != count) throw invalidZip();
        for (String name : result.keySet()) {
            for (int slash = name.indexOf('/'); slash >= 0; slash = name.indexOf('/', slash + 1)) {
                if (foldedNames.contains(name.substring(0, slash))) throw invalidZip();
            }
        }
        return result;
    }

    private static Map<String, Material> readEntries(byte[] archive, Map<String, Entry> directory) throws IOException {
        var materials = new HashMap<String, Material>();
        var buffer = new byte[8192];
        try (var zip = new ZipInputStream(new ByteArrayInputStream(archive))) {
            for (ZipEntry next = zip.getNextEntry(); next != null; next = zip.getNextEntry()) {
                String name = next.getName();
                // Check both the central directory and the local name actually used by a streaming reader.
                Entry entry = directory.get(name);
                if (entry == null || entry.method() != next.getMethod() || materials.containsKey(name)) {
                    throw invalidZip();
                }
                var capture = MANIFEST.equals(name) || REPORT.equals(name) || entry.size() == SIGNATURE_BYTES
                        ? new ByteArrayOutputStream((int) entry.size()) : null;
                var digest = sha256();
                var crc = new CRC32();
                long size = 0;
                for (int read; (read = zip.read(buffer)) != -1; ) {
                    size += read;
                    if (size > entry.size()) throw invalidZip();
                    crc.update(buffer, 0, read);
                    digest.update(buffer, 0, read);
                    if (capture != null) capture.write(buffer, 0, read);
                }
                if (size != entry.size() || crc.getValue() != entry.crc()) throw invalidZip();
                materials.put(name, new Material("sha256:" + HexFormat.of().formatHex(digest.digest()), size,
                        capture == null ? null : capture.toByteArray()));
            }
        }
        if (materials.size() != directory.size()) throw invalidZip();
        return materials;
    }

    private static int entryCount(byte[] archive) {
        if (archive.length < 22 || archive[0] != 'P' || archive[1] != 'K' || archive[2] != 3 || archive[3] != 4) {
            throw invalidZip();
        }
        // Reject split and ZIP64 archives; the supported size and entry bounds need neither.
        int floor = Math.max(0, archive.length - 22 - 65535);
        for (int pos = archive.length - 22; pos >= floor; pos--) {
            if (archive[pos] != 'P' || archive[pos + 1] != 'K' || archive[pos + 2] != 5 || archive[pos + 3] != 6
                    || word(archive, pos + 20) != archive.length - pos - 22) continue;
            int count = word(archive, pos + 10);
            if (word(archive, pos + 4) != 0 || word(archive, pos + 6) != 0
                    || count != word(archive, pos + 8) || count == 0) throw invalidZip();
            if (count > MAX_ENTRIES) throw limit();
            return count;
        }
        throw invalidZip();
    }

    private static int word(byte[] data, int offset) {
        return Byte.toUnsignedInt(data[offset]) | Byte.toUnsignedInt(data[offset + 1]) << 8;
    }

    private static boolean safePath(String name) {
        return name.length() <= 512 && ENTRY_PATH.matcher(name).matches()
                && Arrays.stream(name.split("/")).noneMatch(part -> part.equals(".") || part.equals(".."));
    }

    private static int entryLimit(String name) {
        if (MANIFEST.equals(name)) return MAX_MANIFEST_BYTES;
        if (REPORT.equals(name)) return MAX_REPORT_BYTES;
        return DiagnosticImportBinding.MAX_ARCHIVE_BYTES;
    }

    private static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException error) {
            throw new IllegalStateException(error);
        }
    }

    private static PlatformException invalidZip() {
        return new PlatformException(400, "DIAGNOSTIC_ARCHIVE_INVALID", "诊断归档损坏或包含不允许的归档项");
    }

    private static PlatformException invalidManifest() {
        return new PlatformException(400, "DIAGNOSTIC_MANIFEST_INVALID", "诊断归档的材料与清单不一致");
    }

    private static PlatformException invalidSignature() {
        return new PlatformException(400, "DIAGNOSTIC_SIGNATURE_INVALID", "诊断清单签名无效");
    }

    private static PlatformException limit() {
        return new PlatformException(413, "DIAGNOSTIC_ARCHIVE_LIMIT", "诊断归档超过大小或文件数限制");
    }
}
