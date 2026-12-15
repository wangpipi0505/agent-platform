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
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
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
    private static final String ACTIVE_POINTER = "active.json";
    private static final String CHECKPOINT_FIELD = "checkpoint";
    static final String RUNTIME_VERSION = "1.0.0";
    private static final int MAX_RECEIPT_BYTES = 8192;
    private static final ObjectMapper JSON = new ObjectMapper();

    private final InstallConfiguration config;
    private final OfflineTrustStore trust;
    private final RuntimeMaintenance maintenance;
    private final Clock clock;

    record Installation(String tenant, String appCode, String releaseId, String contentDigest, String archiveSha256,
                        String profile, long trustVersion, boolean archive) {}

    record VerifiedInstall(Installation installation, BundleVerifier.VerifiedDelivery bundle, Path database) {}

    record FullInstall(Installation installation, BundleVerifier.VerifiedDelivery bundle) {}

    record Change(String status, Installation installation, String previousReleaseId,
                  int activeRuns, Integer dispatched, Integer outcomeUnknown) {}

    @FunctionalInterface
    interface Smoke {
        void verify(VerifiedInstall candidate) throws IOException, SQLException;
    }

    private record Active(Installation installation, Checkpoint checkpoint) {}

    private record Checkpoint(String id, Installation installation, String sha256) {}

    private record Source(Path bundle, Path deliveryRoot, BundleVerifier.VerifiedDelivery verified) {}

    private record ExclusiveOperation(FileChannel channel, FileLock lock) implements AutoCloseable {
        @Override
        public void close() throws IOException {
            try (channel) {
                lock.release();
            }
        }
    }

    RuntimeInstaller(InstallConfiguration config, Clock clock) throws IOException {
        this.config = config;
        this.clock = clock;
        byte[] root = readSmall(config.trustRoot(), 512);
        this.trust = new OfflineTrustStore(config.trustState(),
                ReleaseTrust.decode(new String(root, java.nio.charset.StandardCharsets.UTF_8).strip()));
        this.maintenance = new RuntimeMaintenance(config.runtimeRoot());
    }

    RuntimeMaintenance maintenance() {
        return maintenance;
    }

    long updateTrust(Path list, Path signature) throws IOException {
        try (var channel = openActivationLock(); var operation = channel.lock()) {
            return trust.accept(readSmall(list, 2 * 1024 * 1024), readSmall(signature, 64), clock.instant()).version();
        }
    }

    Installation install(Path source, Path deliveryRoot, String targetProfile, String expectedRelease,
            String expectedArchive) throws IOException, SQLException {
        return install(source, deliveryRoot, targetProfile, expectedRelease, expectedArchive, candidate -> {
            throw new InstallRejected("DOCUMENT_BINDING_INVALID", "Installation of DOCX requires a verified local service configuration");
        });
    }

    Installation install(Path source, Path deliveryRoot, String targetProfile, String expectedRelease,
            String expectedArchive, Smoke documentCheck) throws IOException, SQLException {
        if (!"lite".equals(targetProfile)) {
            throw new InstallRejected("RUNTIME_PROFILE_UNSUPPORTED", "This installation supports the lite profile");
        }
        Path bundle = source.toAbsolutePath().normalize();
        Path sidecarRoot = deliveryRoot.toAbsolutePath().normalize();
        var verified = verify(bundle, sidecarRoot, targetProfile, expectedArchive);
        boolean needsDocumentCheck = false;
        for (var ref : verified.frozenDefinition().path("config").path("skillRefs")) {
            needsDocumentCheck |= ref.path("enabled").asBoolean(true)
                    && cn.agentplatform.bundle.PortableDocumentTool.supports(ref.path("code").asText());
        }
        if (expectedRelease != null && !expectedRelease.equals(verified.result().releaseId())) {
            throw new InstallRejected("BUNDLE_RELEASE_ID_MISMATCH", "Bundle releaseId differs from the handoff receipt");
        }
        Path releases = config.runtimeRoot().resolve("releases");
        ensureDirectory(releases);
        Path pointer = config.runtimeRoot().resolve(ACTIVE_POINTER);
        try (var channel = FileChannel.open(config.runtimeRoot().resolve("install.lock"), CREATE, WRITE, NOFOLLOW_LINKS);
                var lock = channel.tryLock()) {
            if (lock == null) throw installInProgress();

            var wanted = from(verified, Files.isRegularFile(bundle, NOFOLLOW_LINKS));
            if (Files.exists(pointer, NOFOLLOW_LINKS)) {
                var active = activeReceipt();
                enforceSingleApp(active, wanted);
                if (!active.releaseId().equals(wanted.releaseId())) {
                    throw new InstallRejected("UPGRADE_REQUIRED", "A different release requires the upgrade workflow");
                }
                requireSameContent(active, wanted);
                var saved = inspect(releases.resolve(key(active.releaseId())), active);
                if (needsDocumentCheck) documentCheck.verify(saved);
                return saved.installation();
            }

            Path releaseDir = releases.resolve(key(wanted.releaseId()));
            if (Files.exists(releaseDir, NOFOLLOW_LINKS)) {
                // An earlier process may have published staging before writing its active pointer.
                var staged = readInstallation(releaseDir.resolve(RECEIPT));
                requireSameContent(staged, wanted);
                var saved = inspect(releaseDir, staged);
                if (needsDocumentCheck) documentCheck.verify(saved);
                var resumed = saved.installation();
                activate(pointer, resumed);
                return resumed;
            }

            var staging = Files.createTempDirectory(releases, ".install-");
            try {
                stageMaterials(staging, bundle, sidecarRoot, verified, wanted.archive());
                createDatabase(staging.resolve(DB), wanted);
                var saved = inspect(staging, wanted);
                if (needsDocumentCheck) documentCheck.verify(saved);
                var reverified = saved.installation();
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

    Installation verifyFullHandoff(Path source, Path deliveryRoot, String expectedRelease, String expectedArchive)
            throws IOException {
        return fullHandoff(source, deliveryRoot, expectedRelease, expectedArchive, false).installation();
    }

    FullInstall verifyFullRuntime(Path source, Path deliveryRoot, String expectedRelease, String expectedArchive)
            throws IOException {
        return fullHandoff(source, deliveryRoot, expectedRelease, expectedArchive, true);
    }

    private FullInstall fullHandoff(Path source, Path deliveryRoot, String expectedRelease, String expectedArchive,
            boolean execution) throws IOException {
        Path bundle = source.toAbsolutePath().normalize();
        if (!"full".equals(config.profile())) {
            throw new InstallRejected("RUNTIME_PROFILE_UNSUPPORTED", "The full state preparation requires profile full");
        }
        if (!isDigest(expectedRelease) || !isDigest(expectedArchive) || !Files.isRegularFile(bundle, NOFOLLOW_LINKS)) {
            throw new InstallRejected("BUNDLE_HANDOFF_REQUIRED",
                    "Full state preparation requires the signed archive and both handoff digests");
        }
        var sidecars = deliveryRoot.toAbsolutePath().normalize();
        var now = clock.instant();
        var verified = execution
                ? BundleVerifier.verifyForRuntime(bundle, sidecars, trust.current(now), now, "full", RUNTIME_VERSION, expectedArchive)
                : BundleVerifier.verifyDelivery(bundle, sidecars, trust.current(now), now, "full", RUNTIME_VERSION, expectedArchive);
        if (!expectedRelease.equals(verified.result().releaseId())) {
            throw new InstallRejected("BUNDLE_RELEASE_ID_MISMATCH", "Bundle releaseId differs from the handoff receipt");
        }
        return new FullInstall(from(verified, true), verified);
    }

    private static boolean isDigest(String value) {
        return value != null && value.matches("sha256:[0-9a-f]{64}");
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

    Change upgrade(Path source, Path deliveryRoot, String expectedRelease, String expectedArchive,
                   Duration drainTimeout, Smoke smoke) throws IOException, SQLException {
        long timeoutMillis = drainMillis(drainTimeout);
        try (var operation = openMaintenanceOperation()) {
            var active = active();
            var bundle = source.toAbsolutePath().normalize();
            var delivery = deliveryRoot.toAbsolutePath().normalize();
            var candidate = verify(bundle, delivery, active.installation().profile(), expectedArchive);
            var target = from(candidate, Files.isRegularFile(bundle, NOFOLLOW_LINKS));
            if (expectedRelease != null && !expectedRelease.equals(target.releaseId())) {
                throw new InstallRejected("BUNDLE_RELEASE_ID_MISMATCH", "Bundle releaseId differs from the handoff receipt");
            }
            enforceSingleApp(active.installation(), target);
            if (target.releaseId().equals(active.installation().releaseId())) {
                requireSameContent(active.installation(), target);
                return alreadyActive(RuntimeMaintenance.Operation.UPGRADE, active.installation());
            }
            var previous = verifyInstalledBundle(activeDirectory(active.installation()), active.installation(), false);
            if (candidate.app().versionNo() < previous.app().versionNo()) {
                throw new InstallRejected("UPGRADE_VERSION_DOWNGRADE", "Use a verified rollback checkpoint to restore an older version");
            }
            return switchWhenDrained(active, target, RuntimeMaintenance.Operation.UPGRADE,
                    new Source(bundle, delivery, candidate), timeoutMillis, smoke);
        }
    }

    Change rollback(Duration drainTimeout, Smoke smoke) throws IOException, SQLException {
        long timeoutMillis = drainMillis(drainTimeout);
        try (var operation = openMaintenanceOperation()) {
            var active = active();
            var current = active.installation();
            if (active.checkpoint() == null) {
                var pending = maintenance.status();
                if (pending.operation() == RuntimeMaintenance.Operation.ROLLBACK
                        && current.releaseId().equals(pending.targetReleaseId())) {
                    return alreadyActive(RuntimeMaintenance.Operation.ROLLBACK, current);
                }
                throw new InstallRejected("ROLLBACK_NOT_AVAILABLE", "The active release has no paired rollback checkpoint");
            }
            var target = active.checkpoint().installation();
            enforceSingleApp(current, target);
            verifyInstalledBundle(activeDirectory(target), target, false);
            if (!Files.isRegularFile(checkpointFile(active.checkpoint().id()), NOFOLLOW_LINKS)) {
                throw new InstallRejected("ROLLBACK_SNAPSHOT_MISSING", "The paired rollback snapshot is missing");
            }
            return switchWhenDrained(active, target, RuntimeMaintenance.Operation.ROLLBACK, null, timeoutMillis, smoke);
        }
    }

    RuntimeMaintenance.State resumeMaintenance() throws IOException, SQLException {
        try (var operation = openMaintenanceOperation()) {
            return resumeVerifiedActive();
        }
    }

    private RuntimeMaintenance.State resumeVerifiedActive() throws IOException, SQLException {
        var pending = maintenance.status();
        if (pending.mode() == RuntimeMaintenance.Mode.ACCEPTING) return pending;
        var current = activeReceipt();
        try (var channel = openRuntimeLock(); var lock = tryRuntimeLock(channel)) {
            var writes = lock == null ? liveWrites(current) : interruptedWrites(current);
            if (writes == null || writes.dispatched() != 0 || writes.unknown() != 0) {
                maintenance.holdReadOnly();
                throw new InstallRejected("MAINTENANCE_WRITES_UNRESOLVED", "Complete write reconciliation before resuming");
            }
            try (var trustChannel = openActivationLock(); var guard = trustChannel.lock()) {
                inspect(activeDirectory(current), current);
                maintenance.resume();
            }
        }
        return maintenance.status();
    }

    private Change alreadyActive(RuntimeMaintenance.Operation operation, Installation active) throws IOException, SQLException {
        var pending = maintenance.status();
        if (pending.mode() != RuntimeMaintenance.Mode.ACCEPTING) {
            if (pending.operation() != operation || !active.releaseId().equals(pending.targetReleaseId())) {
                throw new InstallRejected("MAINTENANCE_CHANGE_PENDING", "Resolve the current maintenance operation first");
            }
            resumeVerifiedActive();
        }
        return new Change("ALREADY_ACTIVE", installed(), pending.sourceReleaseId(), 0, 0, 0);
    }

    private Change switchWhenDrained(Active active, Installation target, RuntimeMaintenance.Operation operation,
                                     Source input, long timeoutMillis, Smoke smoke) throws IOException, SQLException {
        Objects.requireNonNull(smoke);
        var current = active.installation();
        maintenance.begin(operation, current.releaseId(), target.releaseId());
        long started = System.nanoTime();
        try (var channel = openRuntimeLock()) {
            while (true) {
                try (var lock = tryRuntimeLock(channel)) {
                    if (lock != null) {
                        var writes = interruptedWrites(current);
                        if (writes.dispatched() != 0 || writes.unknown() != 0) {
                            return defer("READ_ONLY_RECONCILIATION", current, 0, writes);
                        }
                        return applyChange(active, target, operation, input, smoke);
                    }
                }
                var writes = liveWrites(current);
                int runs = activeRuns(current);
                if (writes != null && writes.unknown() != 0) {
                    return defer("READ_ONLY_RECONCILIATION", current, runs, writes);
                }
                if (writes != null && runs == 0 && writes.dispatched() == 0) {
                    return defer("READY_TO_STOP", current, runs, writes);
                }
                long remaining = timeoutMillis - Duration.ofNanos(System.nanoTime() - started).toMillis();
                if (remaining <= 0) return defer("READ_ONLY_TIMEOUT", current, runs, writes);
                pauseDrain(Math.min(remaining, 200));
            }
        }
    }

    private Change defer(String status, Installation current, int runs, WriteLedger.Summary writes) throws IOException {
        maintenance.holdReadOnly();
        return new Change(status, current, current.releaseId(), runs, writes == null ? null : writes.dispatched(),
                writes == null ? null : writes.unknown());
    }

    private void pauseDrain(long milliseconds) throws IOException {
        try {
            Thread.sleep(milliseconds);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            // A durable DRAINING marker already prevents admission if this process is stopped during the wait.
            throw new IOException("Maintenance wait interrupted; the runtime stays read-only", interrupted);
        }
    }

    private WriteLedger.Summary interruptedWrites(Installation active) throws IOException, SQLException {
        var ledger = WriteLedger.initialize(config.runtimeRoot(), active.tenant(), active.appCode(), clock);
        ledger.recoverInterrupted();
        return ledger.summary();
    }

    private WriteLedger.Summary liveWrites(Installation active) throws SQLException {
        try {
            return WriteLedger.readSummary(config.runtimeRoot(), active.tenant(), active.appCode(), clock);
        } catch (InstallRejected unavailable) {
            if ("WRITE_LEDGER_UNAVAILABLE".equals(unavailable.code())) return null;
            throw unavailable;
        }
    }

    private int activeRuns(Installation active) throws IOException, SQLException {
        var state = currentDatabase(activeDirectory(active));
        try (var db = DriverManager.getConnection("jdbc:sqlite:" + state.toUri().toASCIIString() + "?mode=ro");
             var statement = db.createStatement()) {
            if (!hasTable(statement, "runtime_turn")) return 0;
            String activeRuns = """
                    SELECT count(*) FROM runtime_turn t JOIN runtime_session s ON s.session_id=t.session_id
                    WHERE t.status='RUNNING' AND s.tenant=? AND s.app_code=?
                    """;
            if (hasTable(statement, "runtime_plan")) {
                activeRuns += " AND NOT EXISTS "
                        + "(SELECT 1 FROM runtime_plan p WHERE p.run_id=t.run_id AND p.state='PENDING')";
            }
            try (var query = db.prepareStatement(activeRuns)) {
                query.setString(1, active.tenant());
                query.setString(2, active.appCode());
                try (var rows = query.executeQuery()) {
                    if (!rows.next()) throw new SQLException("Cannot read the local run count");
                    return rows.getInt(1);
                }
            }
        }
    }

    private static boolean hasTable(java.sql.Statement statement, String table) throws SQLException {
        try (var query = statement.getConnection().prepareStatement("SELECT 1 FROM sqlite_master WHERE type='table' AND name=?")) {
            query.setString(1, table);
            try (var rows = query.executeQuery()) {
                return rows.next();
            }
        }
    }

    private static long drainMillis(Duration timeout) {
        try {
            long millis = timeout.toMillis();
            if (timeout.isNegative()) throw new ArithmeticException();
            return millis;
        } catch (ArithmeticException invalid) {
            throw new InstallRejected("MAINTENANCE_TIMEOUT_INVALID", "Drain timeout must be a nonnegative duration");
        }
    }

    private static FileLock tryRuntimeLock(FileChannel channel) throws IOException {
        try {
            return channel.tryLock();
        } catch (OverlappingFileLockException busy) {
            return null;
        }
    }

    private ExclusiveOperation openMaintenanceOperation() throws IOException {
        if (!Files.isDirectory(config.runtimeRoot(), NOFOLLOW_LINKS)) {
            throw new InstallRejected("RUNTIME_NOT_INSTALLED", "No active application is installed");
        }
        var channel = FileChannel.open(config.runtimeRoot().resolve("maintenance-operation.lock"), CREATE, WRITE, NOFOLLOW_LINKS);
        try {
            var lock = channel.tryLock();
            if (lock == null) throw maintenanceInProgress();
            return new ExclusiveOperation(channel, lock);
        } catch (IOException | RuntimeException failure) {
            try {
                channel.close();
            } catch (IOException cleanup) {
                failure.addSuppressed(cleanup);
            }
            if (failure instanceof OverlappingFileLockException) throw maintenanceInProgress();
            throw failure;
        }
    }

    private FileChannel openActivationLock() throws IOException {
        ensureDirectory(config.trustState());
        return FileChannel.open(config.trustState().resolve("runtime-activation.lock"), CREATE, WRITE, NOFOLLOW_LINKS);
    }

    private static InstallRejected maintenanceInProgress() {
        return new InstallRejected("MAINTENANCE_IN_PROGRESS", "Another local maintenance operator holds the lock");
    }

    private Change applyChange(Active active, Installation target, RuntimeMaintenance.Operation operation,
                               Source input, Smoke smoke) throws IOException, SQLException {
        var from = active.installation();
        boolean upgrading = operation == RuntimeMaintenance.Operation.UPGRADE;
        Checkpoint created = null;
        boolean activated = false;
        try {
            if (upgrading) {
                var folder = activeDirectory(from);
                verifyInstalledBundle(folder, from, false);
                var database = currentDatabase(folder);
                checkDatabase(database, from);
                String id = UUID.randomUUID().toString().replace("-", "");
                var path = checkpointFile(id);
                var backup = SqliteBackup.copy(database, path);
                created = new Checkpoint(id, from, backup.sha256());
            }
            var snapshot = upgrading ? created : active.checkpoint();
            try (var staged = stageForChange(target, input, snapshot, upgrading)) {
                smoke.verify(staged.verify(target));
                Installation ready;
                // Trust updates share this lease with the final verification and the visible pointer switch.
                try (var lease = openActivationLock(); var hold = lease.lock()) {
                    if (upgrading) verifyInstalledBundle(activeDirectory(from), from, false);
                    ready = staged.verify(target).installation();
                    staged.publish();
                    activate(config.runtimeRoot().resolve(ACTIVE_POINTER), ready, created);
                    activated = true;
                    maintenance.resume();
                }
                return new Change(upgrading ? "UPGRADED" : "ROLLED_BACK", ready, from.releaseId(), 0, 0, 0);
            }
        } catch (IOException | SQLException | RuntimeException failure) {
            if (!activated) {
                if (created != null) {
                    try {
                        Files.deleteIfExists(checkpointFile(created.id()));
                    } catch (IOException cleanup) {
                        failure.addSuppressed(cleanup);
                    }
                }
                try (var lease = openActivationLock(); var hold = lease.lock()) {
                    // The active bundle and database were never changed. Reopen admission only if both still verify.
                    inspect(activeDirectory(from), from);
                    maintenance.resume();
                } catch (IOException | SQLException | RuntimeException heldReadOnly) {
                    failure.addSuppressed(heldReadOnly);
                }
            }
            throw failure;
        }
    }

    private Path checkpointFile(String id) {
        return config.runtimeRoot().resolve("checkpoints").resolve(id + ".sqlite");
    }

    private StagedRelease stageForChange(Installation target, Source input, Checkpoint snapshot, boolean upgrading)
            throws IOException, SQLException {
        var destination = activeDirectory(target);
        boolean fresh = Files.notExists(destination, NOFOLLOW_LINKS);
        if (fresh && input == null) {
            throw new InstallRejected("ROLLBACK_RELEASE_MISSING", "The previous verified release directory is missing");
        }
        var directory = fresh ? Files.createTempDirectory(destination.getParent(), ".upgrade-") : destination;
        var staged = new StagedRelease(directory, destination, fresh);
        try {
            if (fresh) {
                stageMaterials(directory, input.bundle(), input.deliveryRoot(), input.verified(), target.archive());
                writeReceipt(directory.resolve(RECEIPT), target);
            } else {
                var stored = readInstallation(directory.resolve(RECEIPT));
                requireSameContent(stored, target);
            }
            verifyInstalledBundle(directory, target, true);
            copyFile(checkpointFile(snapshot.id()), staged.database);
            if (!snapshot.sha256().equals(SqliteBackup.digest(staged.database))) {
                throw new InstallRejected("BACKUP_DIGEST_MISMATCH", "The paired snapshot differs from its receipt");
            }
            checkDatabase(staged.database, snapshot.installation());
            prepareRestoredDatabase(staged.database, upgrading ? "UPGRADE_SCHEMA_UNSUPPORTED" : "RESTORE_SCHEMA_UNSUPPORTED");
            if (upgrading) migrateState(staged.database, snapshot.installation(), target);
            checkDatabase(staged.database, target);
            try (var output = FileChannel.open(staged.database, WRITE, NOFOLLOW_LINKS)) {
                output.force(true);
            }
            return staged;
        } catch (IOException | SQLException | RuntimeException failure) {
            try {
                staged.close();
            } catch (IOException cleanup) {
                failure.addSuppressed(cleanup);
            }
            throw failure;
        }
    }

    private static void migrateState(Path database, Installation source, Installation target) throws SQLException {
        try (var next = DriverManager.getConnection("jdbc:sqlite:" + database.toUri().toASCIIString() + "?mode=rw");
             var sql = next.createStatement()) {
            next.setAutoCommit(false);
            if (hasTable(sql, "runtime_turn")) {
                var columns = new java.util.HashSet<String>();
                try (var rows = sql.executeQuery("PRAGMA table_info(runtime_turn)")) {
                    while (rows.next()) columns.add(rows.getString("name"));
                }
                if (!columns.contains("release_id")) sql.executeUpdate("ALTER TABLE runtime_turn ADD COLUMN release_id TEXT");
                if (!columns.contains("release_content_digest")) {
                    sql.executeUpdate("ALTER TABLE runtime_turn ADD COLUMN release_content_digest TEXT");
                }
                try (var backfill = next.prepareStatement("""
                        UPDATE runtime_turn SET release_id=coalesce(release_id,?),
                            release_content_digest=coalesce(release_content_digest,?)
                        WHERE release_id IS NULL OR release_id=?
                        """)) {
                    backfill.setString(1, source.releaseId());
                    backfill.setString(2, source.contentDigest());
                    backfill.setString(3, source.releaseId());
                    backfill.executeUpdate();
                }
            }
            try (var owner = next.prepareStatement("""
                    UPDATE installation SET release_id=? WHERE id=1 AND tenant=? AND app_code=? AND release_id=?
                    """)) {
                owner.setString(1, target.releaseId());
                owner.setString(2, source.tenant());
                owner.setString(3, source.appCode());
                owner.setString(4, source.releaseId());
                if (owner.executeUpdate() != 1) throw new SQLException("Cannot move the copied state to the next release");
            }
            next.commit();
        }
    }

    private final class StagedRelease implements AutoCloseable {
        private final Path directory;
        private final Path destination;
        private final Path database;
        private final String filename;
        private final boolean fresh;
        private boolean published;

        private StagedRelease(Path directory, Path destination, boolean fresh) {
            this.directory = directory;
            this.destination = destination;
            this.fresh = fresh;
            this.filename = "state-" + UUID.randomUUID().toString().replace("-", "") + ".sqlite";
            this.database = directory.resolve(filename);
        }

        private VerifiedInstall verify(Installation installation) throws IOException, SQLException {
            var bundle = verifyInstalledBundle(directory, installation, true);
            checkDatabase(database, installation);
            return new VerifiedInstall(from(bundle, installation.archive()), bundle, database);
        }

        private void publish() throws IOException {
            // The database pointer is updated inside the inactive release before the active pointer can reference it.
            publishPointer(directory.resolve(DATA_POINTER), filename.getBytes(US_ASCII));
            if (fresh) Files.move(directory, destination, ATOMIC_MOVE);
            published = true;
        }

        @Override
        public void close() throws IOException {
            if (published) return;
            if (fresh) {
                removeStaging(directory);
            } else {
                Files.deleteIfExists(database);
                Files.deleteIfExists(directory.resolve(filename + "-wal"));
                Files.deleteIfExists(directory.resolve(filename + "-shm"));
                Files.deleteIfExists(directory.resolve(filename + "-journal"));
            }
        }
    }

    Installation restore(Path snapshot, String expectedSha256) throws IOException, SQLException {
        if (expectedSha256 == null || !expectedSha256.matches("sha256:[a-f0-9]{64}")) {
            throw new InstallRejected("BACKUP_DIGEST_INVALID", "Provide the SHA-256 from the backup receipt");
        }
        if (!Files.isRegularFile(snapshot, NOFOLLOW_LINKS)) {
            throw new InstallRejected("BACKUP_NOT_FOUND", "The backup must be a regular SQLite file");
        }
        try (var operation = openMaintenanceOperation(); var channel = openRuntimeLock(); var lock = channel.tryLock()) {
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
            boolean published = false;
            try {
                copyFile(snapshot, staged);
                if (!expectedSha256.equals(SqliteBackup.digest(staged))) {
                    throw new InstallRejected("BACKUP_DIGEST_MISMATCH", "The backup differs from its receipt");
                }
                checkDatabase(staged, active);
                prepareRestoredDatabase(staged, "RESTORE_SCHEMA_UNSUPPORTED");
                try (var output = FileChannel.open(staged, WRITE, NOFOLLOW_LINKS)) {
                    output.force(true);
                }
                try (var lease = openActivationLock(); var hold = lease.lock()) {
                    var current = from(verifyInstalledBundle(folder, active, false), active.archive());
                    // An old WAL can only address the old database filename. Preserve both the old database and the write ledger.
                    publishPointer(folder.resolve(DATA_POINTER), name.getBytes(US_ASCII));
                    published = true;
                    return current;
                }
            } catch (IOException | SQLException | RuntimeException failure) {
                if (!published) {
                    try {
                        Files.deleteIfExists(staged);
                        Files.deleteIfExists(folder.resolve(name + "-wal"));
                        Files.deleteIfExists(folder.resolve(name + "-shm"));
                    } catch (IOException cleanup) {
                        failure.addSuppressed(cleanup);
                    }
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
        return active().installation();
    }

    private Active active() throws IOException {
        var pointer = config.runtimeRoot().resolve(ACTIVE_POINTER);
        if (Files.notExists(pointer, NOFOLLOW_LINKS)) {
            throw new InstallRejected("RUNTIME_NOT_INSTALLED", "No active application is installed");
        }
        var document = JSON.readTree(readSmall(pointer, MAX_RECEIPT_BYTES));
        if (!(document instanceof ObjectNode object)) throw invalidCheckpoint();
        var entry = object.remove(CHECKPOINT_FIELD);
        var installed = requireInstallation(JSON.treeToValue(object, Installation.class));
        if (!config.tenant().equals(installed.tenant())) {
            throw new InstallRejected("RUNTIME_TENANT_MISMATCH", "The installed tenant differs from the configuration");
        }
        Checkpoint checkpoint = entry == null ? null : JSON.treeToValue(entry, Checkpoint.class);
        if (entry != null) {
            if (checkpoint == null || checkpoint.id() == null || !checkpoint.id().matches("[a-f0-9]{32}")
                    || checkpoint.sha256() == null || !checkpoint.sha256().matches("sha256:[a-f0-9]{64}")) {
                throw invalidCheckpoint();
            }
            var prior = requireInstallation(checkpoint.installation());
            if (prior.releaseId().equals(installed.releaseId())) throw invalidCheckpoint();
            enforceSingleApp(installed, prior);
        }
        return new Active(installed, checkpoint);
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
        return requireInstallation(JSON.readValue(readSmall(path, MAX_RECEIPT_BYTES), Installation.class));
    }

    private static Installation requireInstallation(Installation value) {
        if (value == null) throw invalidCheckpoint();
        key(value.releaseId());
        if (value.appCode() == null || value.tenant() == null || value.contentDigest() == null
                || value.profile() == null || value.archive() != (value.archiveSha256() != null)) {
            throw new InstallRejected("INSTALL_STATE_INVALID", "Installation receipt is incomplete");
        }
        return value;
    }

    private static InstallRejected invalidCheckpoint() {
        return new InstallRejected("INSTALL_STATE_INVALID", "The active local installation or rollback checkpoint is invalid");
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

    private static void prepareRestoredDatabase(Path snapshot, String unsupportedVersionCode) throws SQLException {
        try (var database = DriverManager.getConnection("jdbc:sqlite:" + snapshot.toUri().toASCIIString() + "?mode=rw");
             var check = database.createStatement()) {
            try (var version = check.executeQuery("PRAGMA user_version")) {
                if (!version.next() || version.getInt(1) != 1) {
                    throw new InstallRejected(unsupportedVersionCode, "The snapshot state schema is not supported");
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

    private static void stageMaterials(Path destination, Path source, Path deliveryRoot,
                                       BundleVerifier.VerifiedDelivery verified, boolean archive) throws IOException {
        copyBundle(source, destination.resolve(archive ? ARCHIVE : DIRECTORY));
        var sidecars = Files.createDirectory(destination.resolve(SIDECARS));
        for (String path : verified.sidecarPaths()) {
            copyFile(deliveryRoot.resolve(path), sidecars.resolve(path));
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
        activate(pointer, installation, null);
    }

    private static void activate(Path pointer, Installation installation, Checkpoint checkpoint) throws IOException {
        var document = (ObjectNode) JSON.valueToTree(installation);
        if (checkpoint != null) document.set(CHECKPOINT_FIELD, JSON.valueToTree(checkpoint));
        publishPointer(pointer, JSON.writeValueAsBytes(document));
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
