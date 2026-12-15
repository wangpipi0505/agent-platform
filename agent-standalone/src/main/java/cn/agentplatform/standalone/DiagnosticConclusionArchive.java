package cn.agentplatform.standalone;

import com.fasterxml.jackson.databind.JsonNode;
import com.networknt.schema.JsonSchema;
import com.networknt.schema.JsonSchemaFactory;
import com.networknt.schema.SchemaValidatorsConfig;
import com.networknt.schema.SpecVersion;
import org.apache.commons.compress.archivers.zip.UnixStat;
import org.apache.commons.compress.archivers.zip.ZipFile;
import org.apache.commons.compress.utils.SeekableInMemoryByteChannel;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.MessageDigest;
import java.security.Signature;
import java.security.spec.X509EncodedKeySpec;
import java.sql.SQLException;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;
import java.util.zip.CRC32;
import java.util.zip.ZipEntry;

import static java.nio.charset.StandardCharsets.UTF_8;
import static java.nio.file.LinkOption.NOFOLLOW_LINKS;
import static java.nio.file.StandardCopyOption.ATOMIC_MOVE;
import static java.nio.file.StandardOpenOption.CREATE;
import static java.nio.file.StandardOpenOption.READ;
import static java.nio.file.StandardOpenOption.WRITE;

/** Accepts and displays support conclusions using only explicit local trust and export evidence. */
final class DiagnosticConclusionArchive {
    private static final int MAX_CONCLUSION = 256 * 1024;
    private static final int MAX_DIAGNOSTIC = 32 * 1024 * 1024;
    private static final int MAX_DIAGNOSTIC_EXPANDED = 64 * 1024 * 1024;
    private static final String DIRECTORY = "diagnostic-conclusions";
    private static final String MANIFEST = "manifest.json";
    private static final Set<String> CONCLUSION_FILES = Set.of(MANIFEST, "manifest.sig", "conclusion.json", "conclusion.md");
    private static final Set<String> DOCUMENTS = Set.of(MANIFEST, "manifest.sig", "conclusion.json", "report.json");
    private static final Pattern PATH = Pattern.compile("[A-Za-z0-9_.-]+(?:/[A-Za-z0-9_.-]+)*");
    private static final JsonSchemaFactory SCHEMAS = JsonSchemaFactory.getInstance(SpecVersion.VersionFlag.V202012,
            builder -> builder.schemaLoaders(loaders -> loaders.add(location -> {
                throw new IllegalArgumentException("Diagnostic schemas are local");
            })));
    private static final SchemaValidatorsConfig VALIDATION = SchemaValidatorsConfig.builder()
            .failFast(true).formatAssertionsEnabled(true).build();
    private static final JsonSchema CONCLUSION = schema("conclusion.schema.json");
    private static final JsonSchema CONCLUSION_MANIFEST = schema("conclusion-manifest.schema.json");
    private static final JsonSchema DIAGNOSTIC_MANIFEST = schema("manifest.schema.json");
    private static final JsonSchema REPORT = schema("report.schema.json");

    record Receipt(String conclusionId, String reportId, String archiveSha256, boolean duplicate) {}
    private record Material(String sha256, long size, byte[] bytes) {}

    private DiagnosticConclusionArchive() {}

    static Receipt archive(Path root, RuntimeInstaller.Installation installation, DiagnosticStore diagnostics,
                           Path conclusionZip, Path diagnosticZip, Path platformPublicKey, String keyId)
            throws IOException, SQLException {
        byte[] archive = file(conclusionZip, MAX_CONCLUSION);
        var conclusion = verify(archive, platformPublicKey, keyId);
        verifyReference(conclusion.path("report"), installation, diagnostics, diagnosticZip);
        String id = conclusion.path("conclusionId").textValue();
        String reportId = conclusion.at("/report/reportId").textValue();
        boolean duplicate = preserve(root, id, archive);
        return new Receipt(id, reportId, DiagnosticPolicy.digest(archive), duplicate);
    }

    static JsonNode show(Path root, String conclusionId, Path platformPublicKey, String keyId) throws IOException {
        if (conclusionId == null || !conclusionId.matches("dc_[a-f0-9]{32}")) throw invalid();
        Path directory = root.resolve(DIRECTORY);
        if (!Files.isDirectory(directory, NOFOLLOW_LINKS)) throw invalid();
        var parsed = verify(file(directory.resolve(conclusionId + ".zip"), MAX_CONCLUSION), platformPublicKey, keyId);
        if (!conclusionId.equals(parsed.path("conclusionId").textValue())) throw invalid();
        return parsed;
    }

    private static JsonNode verify(byte[] archive, Path trustKey, String keyId) throws IOException {
        var materials = materials(archive, MAX_CONCLUSION, CONCLUSION_FILES.size());
        if (!materials.keySet().equals(CONCLUSION_FILES)) throw invalid();
        var manifestBytes = materials.get(MANIFEST).bytes();
        var manifest = document(manifestBytes, CONCLUSION_MANIFEST);
        if (keyId == null || !keyId.equals(manifest.at("/signature/keyId").textValue())) throw signature();
        try {
            byte[] keyFile = file(trustKey, 4096);
            String pem = new String(keyFile, UTF_8).replace("-----BEGIN PUBLIC KEY-----", "")
                    .replace("-----END PUBLIC KEY-----", "").replaceAll("\\s", "");
            var key = KeyFactory.getInstance("Ed25519")
                    .generatePublic(new X509EncodedKeySpec(Base64.getDecoder().decode(pem)));
            var verifier = Signature.getInstance("Ed25519");
            verifier.initVerify(key);
            verifier.update(manifestBytes);
            byte[] signature = materials.get("manifest.sig").bytes();
            if (signature.length != 64 || !verifier.verify(signature)) throw signature();
        } catch (GeneralSecurityException | IllegalArgumentException failure) {
            throw signature();
        }
        requireMatches(manifest, materials);
        var conclusion = document(materials.get("conclusion.json").bytes(), CONCLUSION);
        if (!manifest.path("conclusionId").equals(conclusion.path("conclusionId"))) throw invalid();
        return conclusion;
    }

    private static void verifyReference(JsonNode reference, RuntimeInstaller.Installation installation,
                                        DiagnosticStore diagnostics, Path original) throws IOException, SQLException {
        String reportId = reference.path("reportId").textValue();
        String runId = reference.path("runId").textValue();
        DiagnosticStore.Audit audit;
        try {
            audit = (DiagnosticStore.Audit) diagnostics.show(reportId).get("audit");
        } catch (InstallRejected missing) {
            throw reference();
        }
        if (!audit.exported() || !runId.equals(audit.runId())
                || !installation.appCode().equals(reference.path("appCode").textValue())) throw reference();

        byte[] originalBytes = file(original, MAX_DIAGNOSTIC);
        if (!DiagnosticPolicy.digest(originalBytes).equals(reference.path("archiveSha256").textValue())) throw reference();
        var materials = materials(originalBytes, MAX_DIAGNOSTIC_EXPANDED, 64);
        var originalManifest = materials.get(MANIFEST);
        if (originalManifest == null || !originalManifest.sha256().equals(reference.path("manifestSha256").textValue())) {
            throw reference();
        }
        var manifest = document(originalManifest.bytes(), DIAGNOSTIC_MANIFEST);
        requireMatches(manifest, materials);
        var reportFile = materials.get("report.json");
        if (reportFile == null || !reportId.equals(manifest.path("reportId").textValue())) throw reference();
        var report = document(reportFile.bytes(), REPORT);
        if (!reportId.equals(report.path("reportId").textValue()) || !runId.equals(report.at("/run/runId").textValue())
                || !reference.path("appCode").equals(report.at("/app/appCode"))
                || !reference.path("releaseId").equals(report.at("/app/releaseId"))
                || !reference.path("contentDigest").equals(report.at("/app/contentDigest"))) throw reference();
    }

    private static void requireMatches(JsonNode manifest, Map<String, Material> contents) {
        var listed = new HashSet<String>();
        listed.add(MANIFEST);
        var signed = manifest.path("signature");
        if (signed.isObject() && !listed.add(signed.path("path").textValue())) throw invalid();
        for (var file : manifest.path("files")) {
            String path = file.path("path").textValue();
            var actual = contents.get(path);
            if (!listed.add(path) || actual == null || actual.size() != file.path("size").longValue()
                    || !actual.sha256().equals(file.path("sha256").textValue())) throw invalid();
        }
        if (!listed.equals(contents.keySet())) throw invalid();
    }

    private static Map<String, Material> materials(byte[] archive, long limit, int maxEntries) throws IOException {
        var found = new HashMap<String, Material>();
        var names = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
        long total = 0;
        byte[] buffer = new byte[8192];
        try (var zip = ZipFile.builder().setSeekableByteChannel(new SeekableInMemoryByteChannel(archive))
                .setUseUnicodeExtraFields(false).get()) {
            var entries = zip.getEntries();
            while (entries.hasMoreElements()) {
                var entry = entries.nextElement();
                String path = entry.getName();
                int type = entry.getUnixMode() & UnixStat.FILE_TYPE_FLAG;
                if (found.size() == maxEntries || !safe(path) || !names.add(path) || entry.isDirectory()
                        || type != 0 && type != UnixStat.FILE_FLAG || !zip.canReadEntryData(entry)
                        || entry.getMethod() != ZipEntry.STORED && entry.getMethod() != ZipEntry.DEFLATED
                        || entry.getSize() < 0 || entry.getSize() > limit - total
                        || !sameLocalPath(archive, entry.getLocalHeaderOffset(), path)) throw invalid();
                total += entry.getSize();
                int captureLimit = "report.json".equals(path) ? 8 * 1024 * 1024 : MAX_CONCLUSION;
                var capture = DOCUMENTS.contains(path) ? new ByteArrayOutputStream() : null;
                if (capture != null && entry.getSize() > captureLimit) throw invalid();
                var digest = MessageDigest.getInstance("SHA-256");
                var crc = new CRC32();
                long read = 0;
                try (var input = zip.getInputStream(entry)) {
                    for (int count; (count = input.read(buffer)) != -1; ) {
                        read += count;
                        if (read > entry.getSize()) throw invalid();
                        crc.update(buffer, 0, count);
                        digest.update(buffer, 0, count);
                        if (capture != null) capture.write(buffer, 0, count);
                    }
                }
                if (read != entry.getSize() || crc.getValue() != entry.getCrc()) throw invalid();
                found.put(path, new Material("sha256:" + HexFormat.of().formatHex(digest.digest()), read,
                        capture == null ? null : capture.toByteArray()));
            }
        } catch (GeneralSecurityException | IOException error) {
            throw invalid();
        }
        return found;
    }

    private static boolean sameLocalPath(byte[] zip, long offset, String path) {
        if (offset < 0 || offset > zip.length - 30) return false;
        int p = (int) offset;
        int length = Byte.toUnsignedInt(zip[p + 26]) | Byte.toUnsignedInt(zip[p + 27]) << 8;
        return zip[p] == 'P' && zip[p + 1] == 'K' && zip[p + 2] == 3 && zip[p + 3] == 4
                && length <= zip.length - p - 30 && path.equals(new String(zip, p + 30, length, UTF_8));
    }

    private static boolean safe(String path) {
        return path.length() <= 512 && PATH.matcher(path).matches()
                && Arrays.stream(path.split("/")).noneMatch(part -> part.equals(".") || part.equals(".."));
    }

    private static synchronized boolean preserve(Path root, String id, byte[] bytes) throws IOException {
        Path directory = root.resolve(DIRECTORY);
        Files.createDirectories(directory);
        if (!Files.isDirectory(directory, NOFOLLOW_LINKS)) throw invalid();
        try (var lockFile = FileChannel.open(directory.resolve(".archive.lock"), CREATE, WRITE, NOFOLLOW_LINKS);
             var lock = lockFile.lock()) {
            var target = directory.resolve(id + ".zip");
            if (Files.exists(target, NOFOLLOW_LINKS)) {
                if (!Arrays.equals(bytes, file(target, MAX_CONCLUSION))) {
                    throw new InstallRejected("DIAGNOSTIC_CONCLUSION_CONFLICT", "Conclusion identifier already archives different bytes");
                }
                return true;
            }
            var pending = Files.createTempFile(directory, ".conclusion-", ".zip");
            try {
                Files.write(pending, bytes, WRITE, NOFOLLOW_LINKS);
                Files.move(pending, target, ATOMIC_MOVE);
            } finally {
                Files.deleteIfExists(pending);
            }
            return false;
        }
    }

    private static byte[] file(Path path, int maximum) throws IOException {
        if (!Files.isRegularFile(path, NOFOLLOW_LINKS)) throw invalid();
        try (var input = Files.newInputStream(path, READ, NOFOLLOW_LINKS)) {
            byte[] bytes = input.readNBytes(maximum + 1);
            if (bytes.length == 0 || bytes.length > maximum) throw invalid();
            return bytes;
        }
    }

    private static JsonNode document(byte[] bytes, JsonSchema schema) {
        try {
            var data = DiagnosticPolicy.JSON.readTree(bytes);
            if (data != null && schema.validate(data).isEmpty()) return data;
        } catch (IOException | RuntimeException ignored) {
            // Archive text is customer material.
        }
        throw invalid();
    }

    private static JsonSchema schema(String name) {
        try (var input = DiagnosticConclusionArchive.class.getResourceAsStream("/agent-diagnostics/" + name)) {
            if (input == null) throw new IllegalStateException("Missing diagnostic schema " + name);
            return SCHEMAS.getSchema(DiagnosticPolicy.JSON.readTree(input), VALIDATION);
        } catch (IOException error) {
            throw new IllegalStateException("Unable to load diagnostic schema " + name, error);
        }
    }

    private static InstallRejected invalid() {
        return new InstallRejected("DIAGNOSTIC_CONCLUSION_INVALID", "Diagnostic conclusion or its materials are invalid");
    }

    private static InstallRejected signature() {
        return new InstallRejected("DIAGNOSTIC_CONCLUSION_SIGNATURE_INVALID", "Conclusion signature does not match the trusted platform key");
    }

    private static InstallRejected reference() {
        return new InstallRejected("DIAGNOSTIC_CONCLUSION_REFERENCE_MISMATCH", "Conclusion does not reference the exported local report");
    }
}
