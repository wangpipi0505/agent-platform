package cn.agentplatform.standalone;

import static java.nio.charset.StandardCharsets.UTF_8;
import static java.nio.file.LinkOption.NOFOLLOW_LINKS;

import com.fasterxml.jackson.core.StreamReadFeature;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

/** Consistent full backup and verification of a separate restore candidate. */
final class FullPostgresSnapshot {
    private static final String MANIFEST = "snapshot.json";
    private static final String DUMP = "database.dump";
    private static final String DIGEST = "sha256:[0-9a-f]{64}";
    private static final int MAX_MANIFEST_BYTES = 8192;
    private static final ObjectMapper JSON = new ObjectMapper(com.fasterxml.jackson.core.JsonFactory.builder()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION).build())
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .enable(DeserializationFeature.FAIL_ON_MISSING_CREATOR_PROPERTIES);

    record Handoff(Path bundle, Path deliveryRoot, String releaseId, String archiveSha256) {}
    record Receipt(int schemaVersion, String tenant, String appCode, String releaseId, String contentDigest,
                   String archiveSha256, String sourceDatabase, long sourceDatabaseOid, String capturedAt,
                   long dumpBytes, String dumpSha256) {}
    record Backup(Path directory, String receiptSha256, Receipt receipt) {}
    record Candidate(String database, String receiptSha256, RuntimeInstaller.Installation installation) {}
    private record Exported(String id, String timestamp) {}

    private FullPostgresSnapshot() {}

    static Backup backup(RuntimeInstaller installer, Handoff handoff, FullPostgres source, Path pgBin, Path output)
            throws IOException, SQLException {
        var selected = verify(installer, handoff);
        Path directory = output.toAbsolutePath().normalize();
        Path parent = directory.getParent();
        if (parent == null || !Files.isDirectory(parent) || Files.exists(directory, NOFOLLOW_LINKS)) {
            throw rejected("FULL_SNAPSHOT_OUTPUT_OCCUPIED", "Choose a new snapshot directory under an existing parent");
        }
        Path pgDump = requirePg16(pgBin, "pg_dump");
        Path staging = Files.createTempDirectory(parent, ".full-pg-snapshot-");
        try {
            Path archive = staging.resolve(DUMP);
            FullPostgres.DatabaseIdentity db;
            Exported exported;
            try (var connection = source.openSnapshotSource(selected)) {
                db = FullPostgres.databaseIdentity(connection);
                exported = export(connection);
                // The exporting transaction owns the snapshot until pg_dump finishes its independent read.
                nativeProcess(source, db, pgDump, "FULL_SNAPSHOT_DUMP_FAILED",
                        "--no-password", "--format=custom", "--schema=agent_runtime", "--strict-names",
                        "--exclude-table-data=agent_runtime.diagnostic_run",
                        "--no-owner", "--no-privileges", "--no-tablespaces", "--no-comments",
                        "--snapshot=" + exported.id(), "--file=" + archive);
                connection.rollback();
            }
            long size = archiveSize(archive);
            var receipt = new Receipt(1, selected.tenant(), selected.appCode(), selected.releaseId(), selected.contentDigest(),
                    selected.archiveSha256(), db.name(), db.oid(), exported.timestamp(), size, digestArchive(archive, null, size));
            byte[] bytes = JSON.writeValueAsBytes(receipt);
            Path manifest = staging.resolve(MANIFEST);
            Files.write(manifest, bytes, StandardOpenOption.CREATE_NEW);
            try (var receiptFile = FileChannel.open(manifest, StandardOpenOption.WRITE)) {
                receiptFile.force(true);
            }
            Files.move(staging, directory);
            return new Backup(directory, ConfirmedWrites.digest(bytes), receipt);
        } finally {
            removeStaging(staging);
        }
    }

    static Candidate restoreCandidate(RuntimeInstaller installer, Handoff handoff, FullPostgres target, Path pgBin,
                                      Path snapshot, String trustedReceiptSha256) throws IOException, SQLException {
        return restore(installer, handoff, target, pgBin, snapshot, trustedReceiptSha256, null);
    }

    static Candidate upgradeCandidate(RuntimeInstaller installer, Handoff previous, Handoff next, FullPostgres target,
                                      Path pgBin, Path snapshot, String trustedReceiptSha256) throws IOException, SQLException {
        return restore(installer, previous, target, pgBin, snapshot, trustedReceiptSha256, next);
    }

    private static Candidate restore(RuntimeInstaller installer, Handoff handoff, FullPostgres target, Path pgBin,
                                     Path snapshot, String trustedReceiptSha256, Handoff next) throws IOException, SQLException {
        var selected = verify(installer, handoff);
        if (next != null) verifyUpgrade(selected, verify(installer, next));
        Path directory = snapshot.toAbsolutePath().normalize();
        var receipt = readReceipt(directory, trustedReceiptSha256);
        verifyScope(receipt, selected);
        Path pgRestore = requirePg16(pgBin, "pg_restore");
        Path staging = Files.createTempDirectory("full-pg-verified-restore-");
        try {
            Path verified = staging.resolve(DUMP);
            if (!receipt.dumpSha256().equals(digestArchive(directory.resolve(DUMP), verified, receipt.dumpBytes()))) {
                throw badArchive();
            }
            verifyScope(receipt, verify(installer, handoff));
            try (var guard = target.openEmptySnapshotTarget(receipt.sourceDatabase())) {
                var db = FullPostgres.databaseIdentity(guard);
                if (next != null) target.markUpgradeTarget(guard);
                // The authenticated dump contains only agent_runtime. A restore-side filter would skip CREATE SCHEMA.
                nativeProcess(target, db, pgRestore, "FULL_SNAPSHOT_RESTORE_FAILED",
                        "--no-password", "--single-transaction", "--exit-on-error",
                        "--no-owner", "--no-privileges", "--no-tablespaces", "--no-comments", "--dbname=" + db.name(),
                        verified.toString());
                // Recheck against the current trust state before attesting the restored candidate. Never change active state.
                var current = verify(installer, handoff);
                if (next != null) {
                    var replacement = verify(installer, next);
                    verifyUpgrade(current, replacement);
                    target.rebindUpgradeTarget(guard, current, replacement);
                    return new Candidate(db.name(), trustedReceiptSha256, replacement);
                }
                target.verifyRestoredSnapshot(guard, current);
                return new Candidate(db.name(), trustedReceiptSha256, current);
            }
        } finally {
            removeStaging(staging);
        }
    }

    static void verifyUpgrade(RuntimeInstaller.Installation previous, RuntimeInstaller.Installation next) {
        if (!previous.tenant().equals(next.tenant()) || !previous.appCode().equals(next.appCode())) {
            throw rejected("FULL_SNAPSHOT_SCOPE_MISMATCH", "The candidate must belong to the same deployment");
        }
        if (previous.releaseId().equals(next.releaseId())) {
            throw rejected("FULL_UPGRADE_SAME_RELEASE", "Use restore-candidate when retaining the exact signed release");
        }
    }

    private static RuntimeInstaller.Installation verify(RuntimeInstaller installer, Handoff handoff) throws IOException {
        if (handoff.releaseId() == null || handoff.archiveSha256() == null
                || !handoff.releaseId().matches(DIGEST) || !handoff.archiveSha256().matches(DIGEST)) {
            throw rejected("FULL_SNAPSHOT_HANDOFF_REQUIRED", "An exact signed release and archive digest are required");
        }
        var verified = installer.verifyFullHandoff(handoff.bundle(), handoff.deliveryRoot(),
                handoff.releaseId(), handoff.archiveSha256());
        if (!verified.archive()) {
            throw rejected("FULL_SNAPSHOT_HANDOFF_REQUIRED", "A signed archive with a verified digest is required");
        }
        return verified;
    }

    private static Exported export(Connection connection) throws SQLException {
        try (var statement = connection.createStatement(); var row = statement.executeQuery("""
                SELECT pg_catalog.pg_export_snapshot(), pg_catalog.clock_timestamp()
                """)) {
            if (!row.next()) throw new SQLException("Cannot export a full database snapshot");
            return new Exported(row.getString(1), row.getObject(2, OffsetDateTime.class).toInstant().toString());
        }
    }

    private static Receipt readReceipt(Path directory, String trustedDigest) throws IOException {
        if (trustedDigest == null || !trustedDigest.matches(DIGEST)) {
            throw rejected("FULL_SNAPSHOT_RECEIPT_REQUIRED", "Supply the independently recorded snapshot receipt digest");
        }
        if (!Files.isDirectory(directory, NOFOLLOW_LINKS) || !Files.isRegularFile(directory.resolve(MANIFEST), NOFOLLOW_LINKS)) {
            throw badReceipt();
        }
        try (var stream = Files.newInputStream(directory.resolve(MANIFEST), NOFOLLOW_LINKS)) {
            byte[] data = stream.readNBytes(MAX_MANIFEST_BYTES + 1);
            if (data.length == 0 || data.length > MAX_MANIFEST_BYTES || !trustedDigest.equals(ConfirmedWrites.digest(data))) {
                throw badReceipt();
            }
            var receipt = JSON.readValue(data, Receipt.class);
            if (receipt == null || receipt.schemaVersion() != 1 || receipt.sourceDatabase() == null
                    || !receipt.sourceDatabase().matches("[A-Za-z0-9_][A-Za-z0-9_-]{0,62}") || receipt.sourceDatabaseOid() < 1
                    || receipt.capturedAt() == null || receipt.dumpBytes() < 1 || receipt.dumpSha256() == null
                    || !receipt.dumpSha256().matches(DIGEST)) throw badReceipt();
            Instant.parse(receipt.capturedAt());
            return receipt;
        } catch (com.fasterxml.jackson.core.JsonProcessingException | DateTimeParseException malformed) {
            throw badReceipt();
        }
    }

    private static void verifyScope(Receipt receipt, RuntimeInstaller.Installation selected) {
        if (!selected.tenant().equals(receipt.tenant()) || !selected.appCode().equals(receipt.appCode())) {
            throw rejected("FULL_SNAPSHOT_SCOPE_MISMATCH", "The snapshot belongs to another deployment");
        }
        if (!selected.releaseId().equals(receipt.releaseId()) || !selected.contentDigest().equals(receipt.contentDigest())
                || !selected.archiveSha256().equals(receipt.archiveSha256())) {
            throw rejected("FULL_SNAPSHOT_RELEASE_MISMATCH", "The snapshot belongs to another signed release");
        }
    }

    private static long archiveSize(Path file) throws IOException {
        if (!Files.isRegularFile(file, NOFOLLOW_LINKS)) throw badArchive();
        return Files.size(file);
    }

    private static String digestArchive(Path source, Path copy, long expectedSize) throws IOException {
        if (expectedSize < 1 || archiveSize(source) != expectedSize) throw badArchive();
        MessageDigest digest;
        try {
            digest = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException unavailable) {
            throw new IllegalStateException("SHA-256 unavailable", unavailable);
        }
        try (var input = Files.newInputStream(source, NOFOLLOW_LINKS);
                var output = copy == null ? OutputStream.nullOutputStream()
                        : Files.newOutputStream(copy, StandardOpenOption.CREATE_NEW)) {
            byte[] buffer = new byte[64 * 1024];
            long remaining = expectedSize;
            int read;
            while ((read = input.read(buffer)) >= 0) {
                if (read > remaining) throw badArchive();
                digest.update(buffer, 0, read);
                output.write(buffer, 0, read);
                remaining -= read;
            }
            if (remaining != 0) throw badArchive();
        }
        return "sha256:" + HexFormat.of().formatHex(digest.digest());
    }

    private static Path requirePg16(Path pgBin, String tool) throws IOException {
        boolean windows = System.getProperty("os.name").toLowerCase(Locale.ROOT).startsWith("windows");
        Path executable = pgBin.toAbsolutePath().normalize().resolve(tool + (windows ? ".exe" : ""));
        if (!Files.isRegularFile(executable) || !Files.isExecutable(executable)) throw incompatibleTool();
        var process = new ProcessBuilder(executable.toString(), "--version")
                .redirectError(ProcessBuilder.Redirect.DISCARD).start();
        if (await(process, 5, TimeUnit.SECONDS) != 0) throw incompatibleTool();
        try (var input = process.getInputStream()) {
            String version = new String(input.readNBytes(512), UTF_8).strip();
            if (!Pattern.matches(tool + " \\(PostgreSQL\\) 16(?:\\.[0-9]+)?(?: [^\\r\\n]+)?", version)) throw incompatibleTool();
        }
        return executable;
    }

    private static void nativeProcess(FullPostgres database, FullPostgres.DatabaseIdentity identity, Path executable,
                                      String failureCode, String... args)
            throws IOException {
        var command = new ArrayList<String>();
        command.add(executable.toString());
        command.addAll(List.of(args));
        var builder = new ProcessBuilder(command).redirectError(ProcessBuilder.Redirect.DISCARD)
                .redirectOutput(ProcessBuilder.Redirect.DISCARD);
        Process child = database.startSnapshotProcess(builder, identity);
        if (await(child, 30, TimeUnit.MINUTES) != 0) {
            throw rejected(failureCode, "The PostgreSQL 16 snapshot operation did not complete");
        }
    }

    private static int await(Process process, long duration, TimeUnit unit) throws IOException {
        try {
            if (!process.waitFor(duration, unit)) {
                process.destroyForcibly();
                process.waitFor(5, TimeUnit.SECONDS);
                throw rejected("FULL_SNAPSHOT_PROCESS_TIMEOUT", "The PostgreSQL snapshot process timed out");
            }
            return process.exitValue();
        } catch (InterruptedException stopping) {
            process.destroyForcibly();
            Thread.currentThread().interrupt();
            throw rejected("FULL_SNAPSHOT_INTERRUPTED", "The PostgreSQL snapshot operation was interrupted");
        } finally {
            process.getOutputStream().close();
        }
    }

    private static void removeStaging(Path staging) throws IOException {
        Files.deleteIfExists(staging.resolve(DUMP));
        Files.deleteIfExists(staging.resolve(MANIFEST));
        Files.deleteIfExists(staging);
    }

    private static InstallRejected badReceipt() {
        return rejected("FULL_SNAPSHOT_RECEIPT_INVALID", "The snapshot receipt does not match the approved digest");
    }

    private static InstallRejected badArchive() {
        return rejected("FULL_SNAPSHOT_ARCHIVE_INVALID", "The database archive does not match the snapshot receipt");
    }

    private static InstallRejected incompatibleTool() {
        return rejected("FULL_SNAPSHOT_TOOL_VERSION", "Use pg_dump and pg_restore from PostgreSQL 16");
    }

    private static InstallRejected rejected(String code, String message) {
        return new InstallRejected(code, message);
    }
}
