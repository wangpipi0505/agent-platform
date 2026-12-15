package cn.agentplatform.standalone;

import com.fasterxml.jackson.databind.JsonNode;
import java.io.ByteArrayOutputStream;
import java.io.Console;
import java.io.IOException;
import java.nio.file.Path;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.format.DateTimeParseException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

final class DiagnosticCommands {
    private static final int MAX_BATCH_RUNS = 20;
    private static final int MAX_BATCH_BYTES = 32 * 1024 * 1024;
    private final Path base;
    private final InstallConfiguration config;
    private final RuntimeInstaller runtime;
    private final Clock clock;
    private final JsonNode settings;
    private final DiagnosticPolicy policy;
    private final RuntimeInstaller.MaintenanceState state;
    private final RuntimeInstaller.Installation installation;
    private final RuntimeInstaller.FullInstall full;
    private final FullPostgres postgres;
    private final DiagnosticStore store;
    private final boolean deployed;

    static Map<String, Object> execute(String command, Path configFile, InstallConfiguration config,
                                       RuntimeInstaller runtime, Map<String, String> options, Clock clock)
            throws IOException, SQLException {
        return new DiagnosticCommands(configFile, config, runtime, clock, null, null).execute(command, options);
    }

    static Map<String, Object> executeFull(String command, Path configFile, InstallConfiguration config,
            RuntimeInstaller.FullInstall full, FullPostgres postgres, Map<String, String> options, Clock clock)
            throws IOException, SQLException {
        postgres.check(full.installation());
        return new DiagnosticCommands(configFile, config, null, clock, full, postgres).execute(command, options);
    }

    private DiagnosticCommands(Path configFile, InstallConfiguration config, RuntimeInstaller runtime, Clock clock,
                               RuntimeInstaller.FullInstall full, FullPostgres postgres) throws IOException, SQLException {
        this.base = configFile.toAbsolutePath().normalize().getParent();
        this.config = config;
        this.runtime = runtime;
        this.clock = clock;
        this.settings = InstallConfiguration.parse(InstallConfiguration.configurationBytes(configFile));
        this.policy = DiagnosticPolicy.parse(settings, base);
        this.state = runtime == null ? null : runtime.maintenanceState();
        this.full = full;
        this.postgres = postgres;
        this.installation = full == null ? state.installation() : full.installation();
        var defaults = policy.limits(full == null ? DiagnosticPolicy.JSON.createObjectNode() : full.bundle().diagnosticSettings());
        this.store = full == null ? new DiagnosticStore(config.runtimeRoot(), installation, defaults, clock)
                : new DiagnosticStore(postgres, installation, defaults, clock);
        this.deployed = store.checkDeployment(full == null ? DiagnosticPolicy.deployment(configFile, settings)
                : DiagnosticPolicy.fullDeployment(settings));
    }

    private Map<String, Object> execute(String command, Map<String, String> options) throws IOException, SQLException {
        return switch (command) {
            case "diagnose-export" -> export(options);
            case "diagnose-list" -> Map.of("runs", store.list(status(options.get("status")), date(options.get("since")), 100),
                    "capturePaused", store.paused());
            case "diagnose-show" -> store.show(required(options, "report"));
            case "diagnose-import-conclusion" -> Map.of("status", "ARCHIVED", "conclusion",
                    DiagnosticConclusionArchive.archive(config.runtimeRoot(), installation, store,
                            Path.of(required(options, "conclusion")), Path.of(required(options, "diagnostic")),
                            Path.of(required(options, "trust-key")), required(options, "key-id")));
            case "logs-purge" -> Map.of("status", "PURGED", "evidence", store.purge(date(required(options, "before"))));
            default -> usage();
        };
    }

    private Map<String, Object> export(Map<String, String> options) throws IOException, SQLException {
        Path output = Path.of(required(options, "out"));
        String runId = options.get("run");
        String last = options.get("last");
        if ((runId == null) == (last == null)) throw usageFailure();
        String profile = options.getOrDefault("profile", "redacted");
        if (!"redacted".equals(profile) && !deployed) {
            throw new InstallRejected("DIAGNOSTIC_DEPLOYMENT_POLICY_UNBOUND",
                    "Start the local runtime with its deployment configuration before sensitive export");
        }
        if (last != null) {
            if (!"redacted".equals(profile) || options.containsKey("policy") || options.containsKey("fields")) {
                throw new InstallRejected("DIAGNOSTIC_PROFILE_INVALID", "A multi-run archive uses the redacted profile");
            }
            return batch(output, batchLimit(last));
        }

        var run = evidence(runId);
        String reportId = RedactedDiagnostics.reportId();
        Path selectedPolicy = options.containsKey("policy") ? Path.of(options.get("policy")) : null;
        var selection = policy.select(profile, selectedPolicy, options.get("fields"), run.frozen());
        boolean confirmed = acknowledge(selection, Boolean.parseBoolean(options.get("ack-sensitive-data")));
        String decision = confirmed ? selection.requiresAcknowledgement() ? "CONFIRMED" : "STANDARD" : "DECLINED";
        store.audit(reportId, run.id(), profile, selection.policyId(), decision);
        if (!confirmed) {
            throw new InstallRejected("DIAGNOSTIC_ACK_REQUIRED", "Explicit acknowledgement is required for sensitive export");
        }
        var scrubber = DiagnosticScrubber.forConfig(settings, base, !selection.fields().isEmpty());
        var signer = RedactedDiagnostics.Signer.load(policy.signing(), base);
        var exported = new RedactedDiagnostics(clock).export(run, reportId, selection, scrubber, signer, output);
        store.exported(reportId);
        return Map.of("status", "EXPORTED", "diagnostic", exported);
    }

    private DiagnosticEvidence.Run evidence(String runId) throws IOException, SQLException {
        DiagnosticEvidence.requireId(runId);
        if (full != null) return fullEvidence(runId);
        if (store.managed()) return store.load(runId);
        // Support databases created before the asynchronous collector was available.
        var defaults = policy.limits(DiagnosticPolicy.JSON.createObjectNode());
        if (!defaults.enabled()) throw DiagnosticEvidence.missing();
        var installed = runtime.runtimeAssets();
        if (!installed.installation().releaseId().equals(state.installation().releaseId())
                || !installed.database().equals(state.database())) {
            throw new InstallRejected("DIAGNOSTIC_SCOPE_INVALID", "The active release changed during diagnosis");
        }
        var frozen = installed.bundle().diagnosticSettings();
        var limits = policy.limits(frozen);
        var run = DiagnosticEvidence.read(state, config.runtimeRoot(), runId, limits.evidenceBytes(), frozen, List.of());
        var evidenceStore = new DiagnosticStore(config.runtimeRoot(), state.installation(), limits, clock);
        if (evidenceStore.isExpiredOrPurged(run.recordedAt())) throw DiagnosticEvidence.missing();
        return run;
    }

    private DiagnosticEvidence.Run fullEvidence(String runId) throws IOException, SQLException {
        try {
            return store.load(runId);
        } catch (InstallRejected failure) {
            if (!"DIAGNOSTIC_RUN_NOT_FOUND".equals(failure.code()) || !deployed) throw failure;
        }
        var frozen = full.bundle().diagnosticSettings();
        var limits = policy.limits(frozen);
        if (!limits.enabled() || store.paused()) throw DiagnosticEvidence.missing();
        // A worker can stop after committing the terminal state but before its asynchronous collector runs.
        var run = DiagnosticEvidence.read(postgres, installation, runId, limits.evidenceBytes(), frozen, List.of());
        if ("RUNNING".equals(run.status()) || run.recordedAt() > clock.millis() - 10_000
                || store.isExpiredOrPurged(run.recordedAt())) throw DiagnosticEvidence.missing();
        return switch (store.retain(run)) {
            case SAVED -> run;
            case ALREADY_RETAINED -> store.load(runId);
            default -> throw DiagnosticEvidence.missing();
        };
    }

    private Map<String, Object> batch(Path output, int count) throws IOException, SQLException {
        var selected = store.list(null, null, count);
        if (selected.isEmpty()) throw DiagnosticEvidence.missing();
        var files = new LinkedHashMap<String, byte[]>();
        var index = DiagnosticPolicy.JSON.createObjectNode().put("schemaVersion", 1).put("kind", "diagnostic-batch");
        var reports = index.putArray("packages");
        var scrubber = DiagnosticScrubber.forConfig(settings, base, false);
        var signer = RedactedDiagnostics.Signer.load(policy.signing(), base);
        var exporter = new RedactedDiagnostics(clock);
        var ids = new java.util.ArrayList<String>();
        int bytes = 0;
        for (var preview : selected) {
            var run = store.load(preview.runId());
            String id = RedactedDiagnostics.reportId();
            ids.add(id);
            var selection = policy.select("redacted", null, null, run.frozen());
            store.audit(id, run.id(), selection.profile(), selection.policyId(), "STANDARD");
            var packageBytes = new ByteArrayOutputStream();
            RedactedDiagnostics.zip(packageBytes, exporter.materials(run, id, selection, scrubber, signer));
            byte[] packed = packageBytes.toByteArray();
            if (packed.length > MAX_BATCH_BYTES - bytes) {
                throw new InstallRejected("DIAGNOSTIC_EVIDENCE_TOO_LARGE", "Reduce the number of runs in this diagnostic batch");
            }
            bytes += packed.length;
            String entry = "packages/" + run.id() + ".zip";
            reports.addObject().put("runId", run.id()).put("reportId", id).put("path", entry)
                    .put("size", packed.length).put("sha256", DiagnosticPolicy.digest(packed));
            files.put(entry, packed);
        }
        scrubber.verify(index);
        files.put("batch.json", DiagnosticPolicy.JSON.writeValueAsBytes(index));
        String digest = RedactedDiagnostics.write(output, files);
        for (String id : ids) store.exported(id);
        return Map.of("status", "EXPORTED", "runs", selected.size(), "fileSha256", digest, "profile", "redacted");
    }

    private static boolean acknowledge(DiagnosticPolicy.Selection selection, boolean acknowledged) {
        if (!selection.requiresAcknowledgement()) return true;
        System.err.printf("Sensitive diagnostic export (%s) may include personal information or business content. "
                + "Authorized fields: %s%n", selection.profile(), selection.fields());
        if (acknowledged) return true;
        Console console = System.console();
        return console != null && "yes".equals(console.readLine("Type yes to confirm export: "));
    }

    private static int batchLimit(String value) {
        try {
            int count = Integer.parseInt(value);
            if (count > 0 && count <= MAX_BATCH_RUNS) return count;
        } catch (NumberFormatException invalid) {
            throw usageFailure();
        }
        throw usageFailure();
    }

    private static String status(String option) {
        if (option == null) return null;
        String status = option.toUpperCase(Locale.ROOT);
        if (!Set.of("FAILED", "SUCCEEDED", "RUNNING", "UNKNOWN").contains(status)) throw usageFailure();
        return status;
    }

    private static Instant date(String option) {
        if (option == null) return null;
        try {
            Instant instant = option.length() == 10 ? LocalDate.parse(option).atStartOfDay().toInstant(ZoneOffset.UTC)
                    : Instant.parse(option);
            instant.toEpochMilli();
            return instant;
        } catch (DateTimeParseException | ArithmeticException invalid) {
            throw usageFailure();
        }
    }

    private static String required(Map<String, String> options, String key) {
        String value = options.get(key);
        if (value == null || value.isBlank()) throw usageFailure();
        return value;
    }

    private static Map<String, Object> usage() {
        throw usageFailure();
    }

    private static InstallRejected usageFailure() {
        return new InstallRejected("RUNTIME_CLI_USAGE", "Specify a diagnostic run or batch, output, profile, and applicable local options");
    }
}
