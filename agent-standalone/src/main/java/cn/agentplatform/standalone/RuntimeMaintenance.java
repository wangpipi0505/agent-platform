package cn.agentplatform.standalone;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;
import static java.nio.file.StandardCopyOption.ATOMIC_MOVE;
import static java.nio.file.StandardCopyOption.REPLACE_EXISTING;
import static java.nio.file.StandardOpenOption.CREATE;
import static java.nio.file.StandardOpenOption.WRITE;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.concurrent.locks.ReentrantLock;

final class RuntimeMaintenance {
    private static final ObjectMapper JSON = new ObjectMapper(com.fasterxml.jackson.core.JsonFactory.builder()
            .enable(com.fasterxml.jackson.core.StreamReadFeature.STRICT_DUPLICATE_DETECTION).build())
            .enable(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    private static final ReentrantLock LOCAL_ADMISSION = new ReentrantLock(true);
    private static final int MAX_STATE_BYTES = 2048;
    private static final State ACCEPTING = new State(Mode.ACCEPTING, null, null, null);
    private final Path root;
    private final Path state;

    enum Mode { ACCEPTING, DRAINING, READ_ONLY }

    enum Operation { UPGRADE, ROLLBACK }

    record State(Mode mode, Operation operation, String sourceReleaseId, String targetReleaseId) {
        boolean matches(Operation change, String source, String target) {
            return operation == change && source.equals(sourceReleaseId) && target.equals(targetReleaseId);
        }
    }

    RuntimeMaintenance(Path root) {
        this.root = root;
        this.state = root.resolve("maintenance.json");
    }

    State status() throws IOException {
        try (var input = Files.newInputStream(state, NOFOLLOW_LINKS)) {
            byte[] bytes = input.readNBytes(MAX_STATE_BYTES + 1);
            if (bytes.length > MAX_STATE_BYTES) throw invalidState();
            var saved = JSON.readValue(bytes, State.class);
            if (saved == null || saved.mode() == null || saved.mode() == Mode.ACCEPTING
                    || saved.operation() == null || !isRelease(saved.sourceReleaseId())
                    || !isRelease(saved.targetReleaseId()) || saved.targetReleaseId().equals(saved.sourceReleaseId())) {
                throw invalidState();
            }
            return saved;
        } catch (NoSuchFileException absent) {
            return ACCEPTING;
        } catch (com.fasterxml.jackson.core.JsonProcessingException invalid) {
            throw invalidState();
        }
    }

    Admission admit() {
        try {
            var admission = lockAdmission();
            boolean accepted = false;
            try {
                if (status().mode() != Mode.ACCEPTING) throw readOnly();
                accepted = true;
                return admission;
            } finally {
                if (!accepted) admission.close();
            }
        } catch (IOException | InstallRejected unavailable) {
            throw readOnly();
        }
    }

    void begin(Operation change, String source, String target) throws IOException {
        if (change == null || !isRelease(source) || !isRelease(target) || source.equals(target)) {
            throw invalidState();
        }
        // Freeze new SQLite admissions and write permits at the same boundary that the runtime uses to commit them.
        try (var admission = lockAdmission()) {
            var previous = status();
            if (previous.mode() == Mode.ACCEPTING) {
                persist(new State(Mode.DRAINING, change, source, target));
            } else if (!previous.matches(change, source, target)) {
                throw new InstallRejected("MAINTENANCE_CHANGE_PENDING", "Resolve the current maintenance operation first");
            }
        }
    }

    void holdReadOnly() throws IOException {
        try (var admission = lockAdmission()) {
            var previous = status();
            if (previous.mode() == Mode.DRAINING) {
                persist(new State(Mode.READ_ONLY, previous.operation(), previous.sourceReleaseId(),
                        previous.targetReleaseId()));
            }
        }
    }

    void resume() throws IOException {
        try (var admission = lockAdmission()) {
            Files.deleteIfExists(state);
        }
    }

    private Admission lockAdmission() throws IOException {
        // FileChannel locks cover the CLI and server processes. The JVM lock serializes local channels as well.
        LOCAL_ADMISSION.lock();
        FileChannel channel = null;
        try {
            channel = FileChannel.open(root.resolve("admission.lock"), CREATE, WRITE, NOFOLLOW_LINKS);
            channel.lock();
            return new Admission(channel);
        } catch (IOException | RuntimeException failure) {
            try {
                if (channel != null) channel.close();
            } catch (IOException cleanup) {
                failure.addSuppressed(cleanup);
            } finally {
                LOCAL_ADMISSION.unlock();
            }
            throw failure;
        }
    }

    private void persist(State next) throws IOException {
        var staged = Files.createTempFile(root, ".maintenance-", ".tmp");
        try {
            var bytes = ByteBuffer.wrap(JSON.writeValueAsBytes(next));
            try (var output = FileChannel.open(staged, WRITE, NOFOLLOW_LINKS)) {
                while (bytes.hasRemaining()) output.write(bytes);
                output.force(true);
            }
            Files.move(staged, state, ATOMIC_MOVE, REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(staged);
        }
    }

    private static boolean isRelease(String value) {
        return value != null && value.matches("sha256:[a-f0-9]{64}");
    }

    private static InstallRejected invalidState() {
        return new InstallRejected("MAINTENANCE_STATE_INVALID", "The local maintenance record is invalid");
    }

    private static RequestRejected readOnly() {
        return new RequestRejected(503, "RUNTIME_MAINTENANCE_READ_ONLY", "The runtime is read-only during maintenance");
    }

    static final class Admission implements AutoCloseable {
        private final FileChannel channel;

        private Admission(FileChannel channel) {
            this.channel = channel;
        }

        @Override
        public void close() {
            try {
                channel.close();
            } catch (IOException cleanup) {
                System.err.println("{\"event\":\"maintenance_admission_lock_close_failed\"}");
            } finally {
                LOCAL_ADMISSION.unlock();
            }
        }
    }
}
