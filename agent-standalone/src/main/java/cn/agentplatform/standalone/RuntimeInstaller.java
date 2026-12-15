package cn.agentplatform.standalone;

import static java.nio.charset.StandardCharsets.US_ASCII;
import static java.nio.file.LinkOption.NOFOLLOW_LINKS;
import static java.nio.file.StandardCopyOption.ATOMIC_MOVE;
import static java.nio.file.StandardCopyOption.REPLACE_EXISTING;
import static java.nio.file.StandardOpenOption.CREATE;
import static java.nio.file.StandardOpenOption.WRITE;

import cn.agentplatform.bundle.BundleModels;
import cn.agentplatform.bundle.BundleVerifier;
import cn.agentplatform.bundle.OfflineTrustStore;
import cn.agentplatform.bundle.ReleaseTrust;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.Clock;
import java.util.Comparator;
import java.util.Objects;
import java.util.UUID;

final class RuntimeInstaller {
    private static final String ARCHIVE = "bundle.tar.zst";
    private static final String DIRECTORY = "bundle";
    private static final String SIDECARS = "delivery";
    private static final String RECEIPT = "installation.json";
    private static final String DB = "state.sqlite";
    private static final String DATA_POINTER = "state.current";
    static final String RUNTIME_VERSION = "1.0.0";
    private static final int MAX_RECEIPT_BYTES = 8192;
    private static final ObjectMapper JSON = new ObjectMapper();

    private final InstallConfiguration config;
    private final OfflineTrustStore trust;
    private final Clock clock;

    record Installation(String tenant, String appCode, String releaseId, String contentDigest, String archiveSha256,
                        String profile, long trustVersion, boolean archive) {}

    record VerifiedInstall(Installation installation, BundleVerifier.VerifiedDelivery bundle, Path database) {}

    RuntimeInstaller(InstallConfiguration config, Clock clock) throws IOException {
        this.config = config;
        this.clock = clock;
        byte[] root = readSmall(config.trustRoot(), 512);
        this.trust = new OfflineTrustStore(config.trustState(),
                ReleaseTrust.decode(new String(root, java.nio.charset.StandardCharsets.UTF_8).strip()));
    }

    long updateTrust(Path list, Path signature) throws IOException {
        return trust.accept(readSmall(list, 2 * 1024 * 1024), readSmall(signature, 64), clock.instant()).version();
    }

    Installation install(Path source, Path deliveryRoot, String targetProfile, String expectedRelease,
            String expectedArchive) throws IOException, SQLException {
        if (!"lite".equals(targetProfile)) {
            throw new InstallRejected("RUNTIME_PROFILE_UNSUPPORTED", "This installation supports the lite profile");
        }
        Path bundle = source.toAbsolutePath().normalize();
        Path sidecarRoot = deliveryRoot.toAbsolutePath().normalize();
        var verified = verify(bundle, sidecarRoot, targetProfile, expectedArchive);
        if (expectedRelease != null && !expectedRelease.equals(verified.result().releaseId())) {
            throw new InstallRejected("BUNDLE_RELEASE_ID_MISMATCH", "Bundle releaseId differs from the handoff receipt");
        }
        Path releases = config.runtimeRoot().resolve("releases");
        ensureDirectory(releases);
        Path pointer = config.runtimeRoot().resolve("active.json");
        try (var channel = FileChannel.open(config.runtimeRoot().resolve("install.lock"), CREATE, WRITE, NOFOLLOW_LINKS);
                var lock = channel.tryLock()) {
            if (lock == null) throw installInProgress();

            var wanted = from(verified, Files.isRegularFile(bundle, NOFOLLOW_LINKS));
            if (Files.exists(pointer, NOFOLLOW_LINKS)) {
                var active = readInstallation(pointer);
                enforceSingleApp(active, wanted);
                if (!active.releaseId().equals(wanted.releaseId())) {
                    throw new InstallRejected("UPGRADE_REQUIRED", "A different release requires the upgrade workflow");
                }
                requireSameContent(active, wanted);
                return inspect(releases.resolve(key(active.releaseId())), active).installation();
            }

            Path releaseDir = releases.resolve(key(wanted.releaseId()));
            if (Files.exists(releaseDir, NOFOLLOW_LINKS)) {
                // An earlier process may have published staging before writing its active pointer.
                var staged = readInstallation(releaseDir.resolve(RECEIPT));
                requireSameContent(staged, wanted);
                var resumed = inspect(releaseDir, staged).installation();
                activate(pointer, resumed);
                return resumed;
            }

            var staging = Files.createTempDirectory(releases, ".install-");
            try {
                copyBundle(bundle, staging.resolve(wanted.archive() ? ARCHIVE : DIRECTORY));
                var sidecars = Files.createDirectory(staging.resolve(SIDECARS));
                for (String path : verified.sidecarPaths()) {
                    copyFile(sidecarRoot.resolve(path), sidecars.resolve(path));
                }
                createDatabase(staging.resolve(DB), wanted);
                var reverified = inspect(staging, wanted).installation();
                writeReceipt(staging.resolve(RECEIPT), reverified);
                Files.move(staging, releaseDir, ATOMIC_MOVE);
                activate(pointer, reverified);
                return reverified;
            } catch (IOException | SQLException | RuntimeException failure) {
                try {
                    removeStaging(staging);
                } catch (IOException cleanupFailure) {
                    failure.addSuppressed(cleanupFailure);
                }
                throw failure;
            }
        } catch (OverlappingFileLockException busy) {
            throw installInProgress();
        }
    }

    Installation installed() throws IOException, SQLException {
        return verifiedInstall(false).installation();
    }

    BundleModels modelRequirements() throws IOException, SQLException {
        return verifiedInstall(false).bundle().models();
    }

    VerifiedInstall runtimeAssets() throws IOException, SQLException {
        return verifiedInstall(true);
    }

    void requireActiveBundle(Path path, Installation active) throws IOException {
        var source = path.toAbsolutePath().normalize();
        var checked = verify(source, source.getParent(), active.profile(), active.archiveSha256());
        requireSameContent(active, from(checked, Files.isRegularFile(source, NOFOLLOW_LINKS)));
    }

    record MaintenanceState(Installation installation, Path database) {}

    Installation restore(Path snapshot, String expectedSha256) throws IOException, SQLException {
        if (expectedSha256 == null || !expectedSha256.matches("sha256:[a-f0-9]{64}")) {
            throw new InstallRejected("BACKUP_DIGEST_INVALID", "Provide the SHA-256 from the backup receipt");
        }
        if (!Files.isRegularFile(snapshot, NOFOLLOW_LINKS)) {
            throw new InstallRejected("BACKUP_NOT_FOUND", "The backup must be a regular SQLite file");
        }
        try (var channel = openRuntimeLock(); var lock = channel.tryLock()) {
            if (lock == null) throw restoreRuntimeActive();
            var active = activeReceipt();
            var folder = activeDirectory(active);
            verifyInstalledBundle(folder, active, false);
            var writes = WriteLedger.readSummary(config.runtimeRoot(), active.tenant(), active.appCode(), clock);
            if (writes.dispatched() != 0 || writes.unknown() != 0) {
                throw new InstallRejected("RESTORE_WRITES_UNRESOLVED", "Complete write reconciliation before restoring sessions");
            }

            String name = "state-" + UUID.randomUUID().toString().replace("-", "") + ".sqlite";
            Path staged = folder.resolve(name);
            try {
                copyFile(snapshot, staged);
                if (!expectedSha256.equals(SqliteBackup.digest(staged))) {
                    throw new InstallRejected("BACKUP_DIGEST_MISMATCH", "The backup differs from its receipt");
                }
                checkDatabase(staged, active);
                prepareRestoredDatabase(staged);
                try (var output = FileChannel.open(staged, WRITE, NOFOLLOW_LINKS)) {
                    output.force(true);
                }
                var current = from(verifyInstalledBundle(folder, active, false), active.archive());
                // An old WAL can only address the old database filename. Preserve both the old database and the write ledger.
                publishPointer(folder.resolve(DATA_POINTER), name.getBytes(US_ASCII));
                return current;
            } catch (IOException | SQLException | RuntimeException failure) {
                try {
                    Files.deleteIfExists(staged);
                    Files.deleteIfExists(folder.resolve(name + "-wal"));
                    Files.deleteIfExists(folder.resolve(name + "-shm"));
                } catch (IOException cleanup) {
                    failure.addSuppressed(cleanup);
                }
                throw failure;
            }
        } catch (OverlappingFileLockException failure) {
            throw restoreRuntimeActive();
        }
    }

    FileChannel openRuntimeLock() throws IOException {
        if (!Files.isDirectory(config.runtimeRoot(), NOFOLLOW_LINKS)) {
            throw new InstallRejected("RUNTIME_NOT_INSTALLED", "No active application is installed");
        }
        return FileChannel.open(config.runtimeRoot().resolve("runtime.lock"), CREATE, WRITE, NOFOLLOW_LINKS);
    }

    MaintenanceState maintenanceState() throws IOException, SQLException {
        var active = activeReceipt();
        Path folder = activeDirectory(active);
        if (!Files.isDirectory(folder, NOFOLLOW_LINKS)) {
            throw new InstallRejected("INSTALL_STATE_INVALID", "The installation directory has changed");
        }
        Path database = currentDatabase(folder);
        checkDatabase(database, active);
        return new MaintenanceState(active, database);
    }

    private Path activeDirectory(Installation active) {
        return config.runtimeRoot().resolve("releases").resolve(key(active.releaseId()));
    }

    private static Path currentDatabase(Path folder) throws IOException {
        Path pointer = folder.resolve(DATA_POINTER);
        if (Files.notExists(pointer, NOFOLLOW_LINKS)) return folder.resolve(DB);
        String name = new String(readSmall(pointer, 96), US_ASCII);
        if (!name.matches("state-[a-f0-9]{32}\\.sqlite")) {
            throw new InstallRejected("SQLITE_STATE_INVALID", "Invalid active state database identifier");
        }
        return folder.resolve(name);
    }

    private VerifiedInstall verifiedInstall(boolean execution) throws IOException, SQLException {
        var active = activeReceipt();
        return inspect(activeDirectory(active), active, execution);
    }

    private Installation activeReceipt() throws IOException {
        var pointer = config.runtimeRoot().resolve("active.json");
        if (Files.notExists(pointer, NOFOLLOW_LINKS)) {
            throw new InstallRejected("RUNTIME_NOT_INSTALLED", "No active application is installed");
        }
        var active = readInstallation(pointer);
        if (!config.tenant().equals(active.tenant())) {
            throw new InstallRejected("RUNTIME_TENANT_MISMATCH", "The installed tenant differs from the configuration");
        }
        return active;
    }

    private BundleVerifier.VerifiedDelivery verify(Path bundle, Path sidecars, String profile, String expectedArchive)
            throws IOException {
        var now = clock.instant();
        return BundleVerifier.verifyDelivery(bundle, sidecars, trust.current(now), now, profile, RUNTIME_VERSION,
                expectedArchive);
    }

    private VerifiedInstall inspect(Path directory, Installation installation) throws IOException, SQLException {
        return inspect(directory, installation, false);
    }

    private VerifiedInstall inspect(Path directory, Installation installation, boolean execution)
            throws IOException, SQLException {
        var verified = verifyInstalledBundle(directory, installation, execution);
        var database = currentDatabase(directory);
        checkDatabase(database, installation);
        return new VerifiedInstall(from(verified, installation.archive()), verified, database);
    }

    private BundleVerifier.VerifiedDelivery verifyInstalledBundle(Path directory, Installation installation, boolean execution)
            throws IOException {
        if (!Files.isDirectory(directory, NOFOLLOW_LINKS)) {
            throw new InstallRejected("INSTALL_STATE_INVALID", "The installation directory has changed");
        }
        var bundle = directory.resolve(installation.archive() ? ARCHIVE : DIRECTORY);
        var sidecars = directory.resolve(SIDECARS);
        var now = clock.instant();
        var verified = execution
                ? BundleVerifier.verifyForRuntime(bundle, sidecars, trust.current(now), now, installation.profile(),
                        RUNTIME_VERSION, installation.archiveSha256())
                : verify(bundle, sidecars, installation.profile(), installation.archiveSha256());
        requireSameContent(from(verified, installation.archive()), installation);
        return verified;
    }

    private Installation from(BundleVerifier.VerifiedDelivery verified, boolean archive) {
        var metadata = verified.result();
        return new Installation(config.tenant(), verified.appCode(), metadata.releaseId(), metadata.contentDigest(),
                metadata.archiveSha256(), metadata.profile(), metadata.trustVersion(), archive);
    }

    private static void enforceSingleApp(Installation installed, Installation selected) {
        if (!installed.tenant().equals(selected.tenant()) || !installed.appCode().equals(selected.appCode())) {
            throw new InstallRejected("SECOND_APPLICATION_DENIED", "This runtime already belongs to an application");
        }
    }

    private static void requireSameContent(Installation original, Installation staged) {
        enforceSingleApp(original, staged);
        if (!original.releaseId().equals(staged.releaseId()) || !original.contentDigest().equals(staged.contentDigest())
                || !Objects.equals(original.archiveSha256(), staged.archiveSha256())
                || !original.profile().equals(staged.profile()) || original.archive() != staged.archive()) {
            throw new InstallRejected("INSTALL_RECEIPT_MISMATCH", "Installation files differ from the verified release");
        }
    }

    private static String key(String releaseId) {
        if (releaseId == null || !releaseId.matches("sha256:[a-f0-9]{64}")) {
            throw new InstallRejected("INSTALL_STATE_INVALID", "Invalid installed release identifier");
        }
        return releaseId.substring(7);
    }

    private static Installation readInstallation(Path path) throws IOException {
        var value = JSON.readValue(readSmall(path, MAX_RECEIPT_BYTES), Installation.class);
        key(value.releaseId());
        if (value.appCode() == null || value.tenant() == null || value.contentDigest() == null
                || value.profile() == null || value.archive() != (value.archiveSha256() != null)) {
            throw new InstallRejected("INSTALL_STATE_INVALID", "Installation receipt is incomplete");
        }
        return value;
    }

    private static void createDatabase(Path path, Installation install) throws SQLException {
        try (var database = DriverManager.getConnection("jdbc:sqlite:" + path);
                var schema = database.createStatement()) {
            try (var result = schema.executeQuery("PRAGMA journal_mode=WAL")) {
                if (!result.next() || !"wal".equalsIgnoreCase(result.getString(1))) {
                    throw new InstallRejected("SQLITE_WAL_UNAVAILABLE", "SQLite WAL mode is required");
                }
            }
            database.setAutoCommit(false);
            schema.executeUpdate("""
                    CREATE TABLE installation (
                        id INTEGER PRIMARY KEY CHECK (id = 1),
                        tenant TEXT NOT NULL,
                        app_code TEXT NOT NULL,
                        release_id TEXT NOT NULL
                    )
                    """);
            try (var insert = database.prepareStatement(
                    "INSERT INTO installation (id, tenant, app_code, release_id) VALUES (1, ?, ?, ?)")) {
                insert.setString(1, install.tenant());
                insert.setString(2, install.appCode());
                insert.setString(3, install.releaseId());
                insert.executeUpdate();
            }
            schema.executeUpdate("PRAGMA user_version=1");
            database.commit();
        }
    }

    private static void checkDatabase(Path path, Installation installed) throws SQLException {
        if (!Files.isRegularFile(path, NOFOLLOW_LINKS)) {
            throw new InstallRejected("SQLITE_STATE_INVALID", "The installed state database is missing");
        }
        try (var database = DriverManager.getConnection("jdbc:sqlite:" + path.toUri().toASCIIString() + "?mode=ro");
                var statement = database.createStatement()) {
            try (var health = statement.executeQuery("PRAGMA quick_check")) {
                if (!health.next() || !"ok".equals(health.getString(1))) {
                    throw new InstallRejected("SQLITE_STATE_INVALID", "SQLite state integrity check failed");
                }
            }
            try (var stored = statement.executeQuery("SELECT tenant, app_code, release_id FROM installation WHERE id=1")) {
                if (!stored.next() || !installed.tenant().equals(stored.getString(1))
                        || !installed.appCode().equals(stored.getString(2))
                        || !installed.releaseId().equals(stored.getString(3))) {
                    throw new InstallRejected("SQLITE_STATE_INVALID", "State database belongs to a different installation");
                }
            }
        }
    }

    private static void prepareRestoredDatabase(Path snapshot) throws SQLException {
        try (var database = DriverManager.getConnection("jdbc:sqlite:" + snapshot.toUri().toASCIIString() + "?mode=rw");
             var check = database.createStatement()) {
            try (var version = check.executeQuery("PRAGMA user_version")) {
                if (!version.next() || version.getInt(1) != 1) {
                    throw new InstallRejected("RESTORE_SCHEMA_UNSUPPORTED", "The snapshot state schema is not supported");
                }
            }
            try (var journal = check.executeQuery("PRAGMA journal_mode")) {
                if (!journal.next() || !"delete".equalsIgnoreCase(journal.getString(1))) {
                    throw new InstallRejected("RESTORE_SNAPSHOT_NOT_STANDALONE", "Restore requires the complete file produced by backup");
                }
            }
            try (var journal = check.executeQuery("PRAGMA journal_mode=WAL")) {
                if (!journal.next() || !"wal".equalsIgnoreCase(journal.getString(1))) {
                    throw new InstallRejected("SQLITE_WAL_UNAVAILABLE", "SQLite WAL mode is required");
                }
            }
        }
    }

    private static void copyBundle(Path source, Path target) throws IOException {
        if (Files.isRegularFile(source, NOFOLLOW_LINKS)) {
            copyFile(source, target);
            return;
        }
        try (var paths = Files.walk(source)) {
            var entries = paths.iterator();
            while (entries.hasNext()) {
                var content = entries.next();
                Path destination = target.resolve(source.relativize(content));
                if (Files.isDirectory(content, NOFOLLOW_LINKS)) ensureDirectory(destination);
                else copyFile(content, destination);
            }
        }
    }

    private static void copyFile(Path source, Path target) throws IOException {
        ensureDirectory(target.getParent());
        try (var bytes = Files.newInputStream(source, NOFOLLOW_LINKS)) {
            Files.copy(bytes, target);
        }
    }

    private static void ensureDirectory(Path path) throws IOException {
        Files.createDirectories(path);
        if (!Files.isDirectory(path, NOFOLLOW_LINKS)) {
            throw new InstallRejected("INSTALL_PATH_INVALID", "Installation path must be a real directory");
        }
    }

    private static void writeReceipt(Path file, Installation value) throws IOException {
        writeDurably(file, JSON.writeValueAsBytes(value));
    }

    private static void writeDurably(Path file, byte[] payload) throws IOException {
        var bytes = ByteBuffer.wrap(payload);
        try (var writer = FileChannel.open(file, WRITE, CREATE, NOFOLLOW_LINKS)) {
            writer.truncate(0);
            while (bytes.hasRemaining()) writer.write(bytes);
            writer.force(true);
        }
    }

    private static void activate(Path pointer, Installation installation) throws IOException {
        publishPointer(pointer, JSON.writeValueAsBytes(installation));
    }

    private static void publishPointer(Path pointer, byte[] payload) throws IOException {
        var temp = Files.createTempFile(pointer.getParent(), ".active-", ".tmp");
        boolean published = false;
        try {
            writeDurably(temp, payload);
            Files.move(temp, pointer, ATOMIC_MOVE, REPLACE_EXISTING);
            published = true;
        } finally {
            if (!published) Files.deleteIfExists(temp);
        }
    }

    private static byte[] readSmall(Path path, int limit) throws IOException {
        try (var input = Files.newInputStream(path, NOFOLLOW_LINKS)) {
            var bytes = input.readNBytes(limit + 1);
            if (bytes.length > limit) throw new InstallRejected("INSTALL_INPUT_INVALID", "Installation material is oversized");
            return bytes;
        }
    }

    private static void removeStaging(Path directory) throws IOException {
        if (!Files.exists(directory, NOFOLLOW_LINKS)) return;
        try (var paths = Files.walk(directory)) {
            for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(path);
        }
    }

    private static InstallRejected installInProgress() {
        return new InstallRejected("INSTALL_IN_PROGRESS", "Another installation holds the local lock");
    }

    private static InstallRejected restoreRuntimeActive() {
        return new InstallRejected("RESTORE_RUNTIME_ACTIVE", "Stop the runtime before restoring local sessions");
    }
}
