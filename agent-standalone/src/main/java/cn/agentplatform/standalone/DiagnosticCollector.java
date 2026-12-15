package cn.agentplatform.standalone;

import com.fasterxml.jackson.databind.JsonNode;
import java.io.IOException;
import java.nio.file.Path;
import java.sql.SQLException;
import java.time.Clock;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

final class DiagnosticCollector implements AutoCloseable {
    private static final int QUEUE_LIMIT = 64;
    private static final int PRIVATE_BUFFER_BYTES = 16 * 1024 * 1024;
    @FunctionalInterface
    private interface Reader {
        DiagnosticEvidence.Run read(String runId, int bytes, JsonNode frozen, List<DiagnosticEvidence.PrivateTool> tools)
                throws IOException, SQLException;
    }

    private final Reader reader;
    private final DiagnosticStore store;
    private final DiagnosticPolicy.Limits limits;
    private final JsonNode frozen;
    private final ThreadPoolExecutor executor;
    private final AtomicReference<String> warning = new AtomicReference<>();
    // All queued tool evidence is owned by the diagnostic worker and removed when its run is captured.
    private final HashMap<String, List<DiagnosticEvidence.PrivateTool>> privateByRun = new HashMap<>();
    private final HashMap<String, Integer> privateSizes = new HashMap<>();
    private int pendingBytes;

    static DiagnosticCollector open(Path configFile, InstallConfiguration config, RuntimeInstaller.MaintenanceState state,
                                    Clock clock, JsonNode frozen) throws IOException {
        Path directory = configFile.toAbsolutePath().normalize().getParent();
        var source = InstallConfiguration.parse(InstallConfiguration.configurationBytes(configFile));
        var limits = DiagnosticPolicy.parse(source, directory).limits(frozen);
        return new DiagnosticCollector(new DiagnosticStore(config.runtimeRoot(), state.installation(), limits, clock),
                (run, bytes, policy, tools) -> DiagnosticEvidence.read(state, config.runtimeRoot(), run, bytes, policy, tools),
                limits, frozen, limits.enabled() ? DiagnosticPolicy.deployment(configFile, source) : null);
    }

    static DiagnosticCollector openFull(Path config, JsonNode settings, RuntimeInstaller.FullInstall full,
                                        FullPostgres postgres, Clock clock) throws IOException {
        var frozen = full.bundle().diagnosticSettings();
        var limits = DiagnosticPolicy.parse(settings, config.getParent()).limits(frozen);
        var installation = full.installation();
        return new DiagnosticCollector(new DiagnosticStore(postgres, installation, limits, clock),
                (run, bytes, policy, tools) -> DiagnosticEvidence.read(postgres, installation, run, bytes, policy, tools),
                limits, frozen, limits.enabled() ? DiagnosticPolicy.fullDeployment(settings) : null);
    }

    private DiagnosticCollector(DiagnosticStore store, Reader reader, DiagnosticPolicy.Limits limits, JsonNode frozen,
                                DiagnosticPolicy.Deployment deployment) {
        this.reader = reader;
        this.limits = limits;
        this.frozen = frozen.deepCopy();
        this.store = store;
        this.executor = limits.enabled() ? startWorker(deployment) : null;
    }

    private ThreadPoolExecutor startWorker(DiagnosticPolicy.Deployment deployment) {
        try {
            store.initialize(true, deployment);
        } catch (InstallRejected invalid) {
            warn(invalid.code());
            return null;
        } catch (IOException | SQLException | RuntimeException unavailable) {
            warn("DIAGNOSTIC_STORAGE_UNAVAILABLE");
            return null;
        }
        return new ThreadPoolExecutor(1, 1, 0, TimeUnit.SECONDS, new ArrayBlockingQueue<>(QUEUE_LIMIT),
                Thread.ofPlatform().daemon().name("diagnostic-collector-").factory());
    }

    void toolEvidence(String runId, String toolCode, JsonNode arguments, JsonNode result) {
        if (executor == null || !DiagnosticPolicy.isIdentifier(toolCode) || arguments == null && result == null) return;
        var evidence = new DiagnosticEvidence.PrivateTool(toolCode, arguments, result);
        submit(() -> {
            try {
                if (store.paused()) return;
                DiagnosticEvidence.requireId(runId);
                int bytes = DiagnosticPolicy.JSON.writeValueAsBytes(evidence).length;
                int already = privateSizes.getOrDefault(runId, 0);
                if (bytes > PRIVATE_BUFFER_BYTES - pendingBytes || bytes > limits.evidenceBytes() - already) {
                    warn("DIAGNOSTIC_EVIDENCE_TOO_LARGE");
                    return;
                }
                privateSizes.put(runId, already + bytes);
                privateByRun.computeIfAbsent(runId, ignored -> new ArrayList<>()).add(evidence);
                pendingBytes += bytes;
            } catch (IOException | SQLException | RuntimeException unavailable) {
                warn("DIAGNOSTIC_CAPTURE_FAILED");
            }
        });
    }

    void completed(String runId) {
        submit(() -> {
            var toolEvidence = privateByRun.remove(runId);
            Integer runtimeBytes = privateSizes.remove(runId);
            if (runtimeBytes != null) pendingBytes -= runtimeBytes;
            try {
                if (store.paused()) return;
                var run = reader.read(runId, limits.evidenceBytes(), frozen,
                        toolEvidence == null ? List.of() : toolEvidence);
                if ("RUNNING".equals(run.status())) return;
                switch (store.retain(run)) {
                    case CAPACITY_REACHED -> warn("DIAGNOSTIC_CAPACITY_REACHED");
                    case SAVED -> warning.set(null);
                    default -> { }
                }
            } catch (InstallRejected rejected) {
                warn(rejected.code());
            } catch (IOException | SQLException | RuntimeException unavailable) {
                warn("DIAGNOSTIC_CAPTURE_FAILED");
            }
        });
    }

    private void submit(Runnable capture) {
        if (executor == null) return;
        try {
            executor.execute(capture);
        } catch (RejectedExecutionException overloaded) {
            if (!executor.isShutdown()) warn("DIAGNOSTIC_CAPTURE_BACKLOG");
        }
    }

    private void warn(String code) {
        String previous = warning.getAndSet(code);
        if (!code.equals(previous)) System.err.println("{\"event\":\"diagnostic_capture\",\"code\":\"" + code + "\"}");
    }

    @Override
    public void close() {
        if (executor == null) return;
        executor.shutdown();
        try {
            if (!executor.awaitTermination(2, TimeUnit.SECONDS)) executor.shutdownNow();
        } catch (InterruptedException interrupted) {
            executor.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }
}
