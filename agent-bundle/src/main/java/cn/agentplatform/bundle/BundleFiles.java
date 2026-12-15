package cn.agentplatform.bundle;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;

import com.github.luben.zstd.ZstdInputStream;
import java.io.ByteArrayOutputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.DigestInputStream;
import java.text.Normalizer;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream;

final class BundleFiles {
    static final String MANIFEST = "bundle.json";
    static final String SIGNATURE = "signatures/bundle.sig";
    static final String DEFINITION = "app/definition.json";
    static final String MODELS = "models/requirements.json";
    static final String SYSTEM_PROMPT = "prompts/system.json";
    static final String POLICY = "policies/runtime-policy.json";
    static final String DIAGNOSTICS = "diagnostics/config.json";
    static final String SMOKE = "smoke/manifest.json";
    static final String BASELINE = "evals/baseline/dataset.json";
    static final String PLATFORM_REPORT = "evals/reports/platform.json";
    static final String EXPORT_REPORT = "evals/reports/export.json";
    static final String SBOM = "sbom/dependencies.json";

    private static final int MAX_ENTRIES = 16_384;
    private static final long MAX_CAPTURED_BYTES = 32L * 1024 * 1024;
    private static final int MAX_DOCUMENT_BYTES = 4 * 1024 * 1024;
    private static final long MAX_SCAN_BYTES = 8L * 1024 * 1024 * 1024;
    private static final Set<String> DOCUMENTS = Set.of(MANIFEST, SIGNATURE, DEFINITION, MODELS, POLICY,
            DIAGNOSTICS, SMOKE, BASELINE, PLATFORM_REPORT, EXPORT_REPORT, SBOM);

    record FileData(long size, String digest, byte[] document) {}
    record Inventory(Map<String, FileData> files, String archiveDigest) {
        FileData file(String name) {
            FileData found = files.get(name);
            if (found == null) {
                throw new BundleRejectedException("BUNDLE_FILE_MISSING", "Bundle file is missing: " + name);
            }
            return found;
        }
    }

    private BundleFiles() {}

    static Inventory read(Path path, boolean runtimeMaterials) throws IOException {
        return Files.isDirectory(path, NOFOLLOW_LINKS)
                ? readDirectory(path, runtimeMaterials) : readArchive(path, runtimeMaterials);
    }

    static Inventory readDirectory(Path root) throws IOException {
        return readDirectory(root, false);
    }

    private static Inventory readDirectory(Path root, boolean runtimeMaterials) throws IOException {
        Map<String, FileData> files = new HashMap<>();
        var names = new Names();
        long total = 0;
        long captured = 0;
        try (var paths = Files.walk(root)) {
            var entries = paths.iterator();
            while (entries.hasNext()) {
                Path path = entries.next();
                if (path.equals(root)) continue;
                var attributes = Files.readAttributes(path, BasicFileAttributes.class, NOFOLLOW_LINKS);
                String name = root.relativize(path).toString().replace(java.io.File.separatorChar, '/');
                names.add(name, attributes.isDirectory());
                if (attributes.isDirectory()) continue;
                if (!attributes.isRegularFile()) invalidPath();
                try (var input = Files.newInputStream(path, NOFOLLOW_LINKS)) {
                    FileData data = digest(name, input, MAX_SCAN_BYTES - total, capture(name, runtimeMaterials));
                    if (runtimeMaterials && data.document != null && (captured += data.size) > MAX_CAPTURED_BYTES) tooLarge();
                    files.put(name, data);
                    total += data.size;
                }
            }
        }
        return new Inventory(Map.copyOf(files), null);
    }

    private static Inventory readArchive(Path archive, boolean runtimeMaterials) throws IOException {
        if (!Files.isRegularFile(archive, NOFOLLOW_LINKS)) invalidPath();
        Map<String, FileData> files = new HashMap<>();
        var names = new Names();
        var checksum = BundleJson.sha256();
        long captured = 0;
        try (var compressed = new DigestInputStream(Files.newInputStream(archive, NOFOLLOW_LINKS), checksum);
                var zstd = new ZstdInputStream(compressed).setLongMax(27);
                var expanded = new LimitedExpansion(zstd);
                var tar = new TarArchiveInputStream(expanded, "UTF-8")) {
            for (var entry = tar.getNextEntry(); entry != null; entry = tar.getNextEntry()) {
                if (!entry.isCheckSumOK() || entry.isSparse() || !(entry.isDirectory() || entry.isFile())
                        || entry.isLink() || entry.isSymbolicLink()) {
                    throw new BundleRejectedException("BUNDLE_ARCHIVE_INVALID", "Unsupported or invalid tar entry");
                }
                String name = entry.getName();
                if (entry.isDirectory() && name.endsWith("/")) name = name.substring(0, name.length() - 1);
                names.add(name, entry.isDirectory());
                if (entry.isDirectory()) {
                    if (entry.getSize() != 0) {
                        throw new BundleRejectedException("BUNDLE_ARCHIVE_INVALID", "Tar directory contains data");
                    }
                    continue;
                }
                if (entry.getSize() > MAX_SCAN_BYTES) tooLarge();
                FileData data = digest(name, tar, entry.getSize(), capture(name, runtimeMaterials));
                if (data.size != entry.getSize()) {
                    throw new BundleRejectedException("BUNDLE_ARCHIVE_INVALID", "Tar entry is truncated");
                }
                if (runtimeMaterials && data.document != null && (captured += data.size) > MAX_CAPTURED_BYTES) tooLarge();
                files.put(name, data);
            }
            // 消耗压缩流尾部，归档摘要绑定实际读取的压缩字节。允许 tar 零填充。
            byte[] tail = new byte[8192];
            for (int size = expanded.read(tail); size != -1; size = expanded.read(tail)) {
                for (int i = 0; i < size; i++) {
                    if (tail[i] != 0) {
                        throw new BundleRejectedException("BUNDLE_ARCHIVE_INVALID", "Unexpected trailing tar data");
                    }
                }
            }
        } catch (IOException e) {
            throw new BundleRejectedException("BUNDLE_ARCHIVE_INVALID", "Cannot read the Bundle tar.zst archive");
        }
        return new Inventory(Map.copyOf(files), "sha256:" + HexFormat.of().formatHex(checksum.digest()));
    }

    private static boolean capture(String name, boolean runtimeMaterials) {
        return DOCUMENTS.contains(name) || Set.of("skills/doc_docx_read.json", "skills/doc_docx_write.json").contains(name)
                || runtimeMaterials && (name.equals(SYSTEM_PROMPT)
                || name.matches("skills/[A-Za-z0-9][A-Za-z0-9_-]{0,63}\\.json"));
    }

    static FileData sidecar(Path root, String name) throws IOException {
        requirePath(name);
        Path path = root;
        if (!Files.isDirectory(path, NOFOLLOW_LINKS)) invalidPath();
        for (String segment : name.split("/")) {
            path = path.resolve(segment);
            if (Files.isSymbolicLink(path)) invalidPath();
        }
        if (Files.notExists(path, NOFOLLOW_LINKS)) {
            throw new BundleRejectedException("BUNDLE_ARTIFACT_MISSING", "Bundle sidecar is missing: " + name);
        }
        if (!Files.isRegularFile(path, NOFOLLOW_LINKS)) invalidPath();
        try (var input = Files.newInputStream(path, NOFOLLOW_LINKS)) {
            return digest(name, input, MAX_SCAN_BYTES, false);
        }
    }

    static void requirePath(String path) {
        if (path.isEmpty() || path.indexOf('\\') >= 0 || path.indexOf(':') >= 0
                || path.codePoints().anyMatch(Character::isISOControl)) invalidPath();
        for (String segment : path.split("/", -1)) {
            if (segment.isEmpty() || segment.endsWith(".") || segment.endsWith(" ")
                    || segment.matches("(?i)(CON|PRN|AUX|NUL|COM[1-9¹²³]|LPT[1-9¹²³])(?:\\..*)?")
                    || segment.matches(".*[<>\"|?*].*")) invalidPath();
        }
    }

    private static FileData digest(String path, InputStream input, long limit, boolean capture) throws IOException {
        var digest = BundleJson.sha256();
        var bytes = capture ? new ByteArrayOutputStream() : null;
        var buffer = new byte[8192];
        long size = 0;
        for (int count = input.read(buffer); count != -1; count = input.read(buffer)) {
            size += count;
            if (size > limit || (capture && size > MAX_DOCUMENT_BYTES)) tooLarge();
            digest.update(buffer, 0, count);
            if (capture) bytes.write(buffer, 0, count);
        }
        if (SIGNATURE.equals(path) && size != 64) {
            throw new BundleRejectedException("BUNDLE_SIGNATURE_INVALID", "Bundle signature must be 64 bytes");
        }
        return new FileData(size, "sha256:" + HexFormat.of().formatHex(digest.digest()),
                bytes == null ? null : bytes.toByteArray());
    }

    private static void tooLarge() {
        throw new BundleRejectedException("BUNDLE_LIMIT_EXCEEDED", "Bundle size or entry count exceeds the v1 limit");
    }

    private static void invalidPath() {
        throw new BundleRejectedException("BUNDLE_PATH_INVALID", "Bundle path is not a portable relative path");
    }

    private static final class Names {
        private final Set<String> entries = new HashSet<>();
        private final Set<String> files = new HashSet<>();
        private final Set<String> directories = new HashSet<>();
        private final Map<String, String> spellings = new HashMap<>();

        void add(String name, boolean directory) {
            requirePath(name);
            if (!entries.add(name)) {
                throw new BundleRejectedException("BUNDLE_DUPLICATE_ENTRY", "Duplicate Bundle entry");
            }
            if (entries.size() > MAX_ENTRIES) tooLarge();
            for (int end = name.indexOf('/'); end != -1; end = name.indexOf('/', end + 1)) {
                String parent = name.substring(0, end);
                checkSpelling(parent);
                if (files.contains(parent)) invalidPath();
                directories.add(parent);
            }
            checkSpelling(name);
            if (directory) directories.add(name);
            else {
                if (directories.contains(name)) invalidPath();
                files.add(name);
            }
        }

        private void checkSpelling(String name) {
            String key = Normalizer.normalize(name, Normalizer.Form.NFC).toLowerCase(Locale.ROOT);
            String existing = spellings.putIfAbsent(key, name);
            if (existing != null && !existing.equals(name)) invalidPath();
        }
    }

    private static final class LimitedExpansion extends FilterInputStream {
        private long bytes;

        LimitedExpansion(InputStream input) {
            super(input);
        }

        @Override
        public int read() throws IOException {
            int value = in.read();
            if (value != -1) account(1);
            return value;
        }

        @Override
        public int read(byte[] buffer, int start, int length) throws IOException {
            int read = in.read(buffer, start, length);
            if (read > 0) account(read);
            return read;
        }

        @Override
        public long skip(long length) throws IOException {
            long skipped = in.skip(length);
            account(skipped);
            return skipped;
        }

        private void account(long count) {
            bytes += count;
            if (bytes > MAX_SCAN_BYTES) tooLarge();
        }
    }
}
