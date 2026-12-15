package cn.agentplatform.standalone;

import cn.agentplatform.bundle.BundleRejectedException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

public final class RuntimeCli {
    private static final ObjectMapper JSON = new ObjectMapper().enable(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS);
    private static final Set<String> FULL_HANDOFF_OPTIONS =
            Set.of("config", "bundle", "delivery-root", "release-id", "archive-sha256");
    private static final Set<String> DIAGNOSTIC_HANDOFF_COMMANDS =
            Set.of("diagnose-export", "diagnose-list", "diagnose-show", "diagnose-import-conclusion", "logs-purge");
    private static final Map<String, Set<String>> OPTIONS = Map.ofEntries(
            Map.entry("install", Set.of("config", "bundle", "delivery-root", "profile", "release-id", "archive-sha256")),
            Map.entry("check", Set.of("config")),
            Map.entry("full-prepare", FULL_HANDOFF_OPTIONS),
            Map.entry("full-check", FULL_HANDOFF_OPTIONS),
            Map.entry("full-start", fullOptions("confirmation-spool")),
            Map.entry("full-backup", fullOptions("pg-bin", "out")),
            Map.entry("full-restore-candidate", fullOptions("pg-bin", "snapshot", "receipt-sha256", "target-config")),
            Map.entry("full-upgrade-candidate", fullOptions("pg-bin", "snapshot", "receipt-sha256", "target-config",
                    "candidate-bundle", "candidate-delivery-root", "candidate-release-id", "candidate-archive-sha256")),
            Map.entry("full-models", FULL_HANDOFF_OPTIONS),
            Map.entry("full-model-check", FULL_HANDOFF_OPTIONS),
            Map.entry("full-model-apply", fullOptions("settings")),
            Map.entry("full-write-status", fullOptions("confirmation-spool")),
            Map.entry("full-write-pending", fullOptions("confirmation-spool")),
            Map.entry("full-write-confirm", fullOptions("confirmation-spool", "id")),
            Map.entry("full-write-reconcile", fullOptions("confirmation-spool", "id", "evidence-sha256", "result-file")),
            Map.entry("full-write-submit", fullOptions("confirmation-spool", "receipt", "result-file")),
            Map.entry("backup", Set.of("config", "output")),
            Map.entry("restore", Set.of("config", "snapshot", "sha256")),
            Map.entry("write-status", Set.of("config")),
            Map.entry("write-pending", Set.of("config", "confirmation-spool")),
            Map.entry("write-confirm", Set.of("config", "id", "confirmation-spool")),
            Map.entry("write-reconcile", Set.of("config", "id", "evidence-sha256", "confirmation-spool")),
            Map.entry("write-document-receipt", Set.of("config", "id", "confirmation-spool")),
            Map.entry("write-submit", Set.of("config", "receipt", "confirmation-spool")),
            Map.entry("diagnose-export", fullOptions("run", "last", "profile", "policy", "fields", "out", "ack-sensitive-data")),
            Map.entry("diagnose-list", fullOptions("status", "since")),
            Map.entry("diagnose-show", fullOptions("report")),
            Map.entry("diagnose-import-conclusion", fullOptions("conclusion", "diagnostic", "trust-key", "key-id")),
            Map.entry("diagnose-show-conclusion", Set.of("config", "id", "trust-key", "key-id")),
            Map.entry("logs-purge", fullOptions("before")),
            Map.entry("start", Set.of("config", "bundle", "confirmation-spool")),
            Map.entry("upgrade", Set.of("config", "bundle", "delivery-root", "release-id", "archive-sha256", "drain-seconds")),
            Map.entry("rollback", Set.of("config", "drain-seconds")),
            Map.entry("maintenance-status", Set.of("config")),
            Map.entry("maintenance-resume", Set.of("config")),
            Map.entry("models", Set.of("config")),
            Map.entry("model-apply", Set.of("config", "settings")),
            Map.entry("model-check", Set.of("config")),
            Map.entry("trust-update", Set.of("config", "trust-list", "trust-signature")));

    private RuntimeCli() {}

    private static Set<String> fullOptions(String... commandOptions) {
        var options = new HashSet<>(FULL_HANDOFF_OPTIONS);
        options.addAll(Arrays.asList(commandOptions));
        return Set.copyOf(options);
    }

    public static void main(String[] args) throws IOException {
        try {
            System.out.println(JSON.writeValueAsString(execute(args)));
        } catch (InstallRejected failure) {
            report(failure.code(), failure.getMessage());
        } catch (RequestRejected failure) {
            report(failure.code(), failure.getMessage());
        } catch (BundleRejectedException failure) {
            report(failure.code(), failure.getMessage());
        } catch (SQLException failure) {
            report("SQLITE_STATE_INVALID", "Cannot initialize or verify the SQLite state database");
        } catch (IOException failure) {
            report("INSTALL_IO_FAILED", "Cannot read or persist the local installation materials");
        } catch (IllegalArgumentException failure) {
            report("RUNTIME_CLI_USAGE", "Invalid runtime command or option value");
        }
    }

    private static Map<String, Object> execute(String[] args) throws IOException, SQLException {
        args = normalize(args);
        if (args.length == 0 || !OPTIONS.containsKey(args[0])) throw usage();
        var options = new HashMap<String, String>();
        for (int index = 1; index < args.length;) {
            String arg = args[index];
            if (!arg.startsWith("--") || !OPTIONS.get(args[0]).contains(arg.substring(2))) throw usage();
            String value = "true";
            index++;
            if (!"--ack-sensitive-data".equals(arg)) {
                if (index >= args.length || args[index].isBlank() || args[index].startsWith("--")) throw usage();
                value = args[index++];
            }
            if (options.putIfAbsent(arg.substring(2), value) != null) throw usage();
        }
        Path configFile = path(options, "config").toAbsolutePath().normalize();
        var settings = InstallConfiguration.parse(InstallConfiguration.configurationBytes(configFile));
        var config = InstallConfiguration.from(configFile, settings);
        boolean fullProfile = "full".equals(config.profile());
        boolean diagnostic = DIAGNOSTIC_HANDOFF_COMMANDS.contains(args[0]);
        if (fullProfile && !args[0].startsWith("full-") && !diagnostic
                && !Set.of("trust-update", "diagnose-show-conclusion").contains(args[0])) {
            throw new InstallRejected("RUNTIME_PROFILE_UNSUPPORTED", "Use the full command group for a full deployment");
        }
        if (!fullProfile && diagnostic && options.keySet().stream().anyMatch(
                Set.of("bundle", "delivery-root", "release-id", "archive-sha256")::contains)) throw usage();
        Clock clock = Clock.systemUTC();
        var runtime = new RuntimeInstaller(config, clock);
        return switch (args[0]) {
            case "install" -> {
                var bundle = path(options, "bundle").toAbsolutePath().normalize();
                var delivery = options.containsKey("delivery-root") ? path(options, "delivery-root") : bundle.getParent();
                var installed = runtime.install(bundle, delivery, options.getOrDefault("profile", config.profile()),
                        options.get("release-id"), options.get("archive-sha256"),
                        candidate -> LiteRuntime.checkDocumentCandidate(configFile, candidate, clock));
                yield Map.of("status", "ACTIVE", "installation", installed);
            }
            case "check" -> Map.of("status", "ACTIVE", "installation", runtime.installed());
            case "full-prepare", "full-check" ->
                fullDatabase("full-prepare".equals(args[0]), configFile, settings, runtime, options);
            case "full-start" -> {
                var full = fullRuntimeBundle(runtime, options);
                var process = FullRuntime.start(configFile, settings, full, postgres(settings, configFile),
                        optionalPath(options, "confirmation-spool"), clock);
                Runtime.getRuntime().addShutdownHook(Thread.ofPlatform().unstarted(process::close));
                yield Map.of("status", "READY", "port", process.port(), "installation", full.installation());
            }
            case "full-backup", "full-restore-candidate", "full-upgrade-candidate" ->
                fullSnapshot(args[0], configFile, settings, config, runtime, options, clock);
            case "full-models", "full-model-check", "full-model-apply" -> {
                var full = fullRuntimeBundle(runtime, options);
                var models = new RuntimeModels(configFile, full.bundle().models(), clock);
                if ("full-model-check".equals(args[0])) {
                    models.routing().probe();
                    yield Map.of("status", "OK");
                }
                yield Map.of("connections", "full-model-apply".equals(args[0])
                        ? models.apply(path(options, "settings")) : models.list());
            }
            case "full-write-status", "full-write-pending", "full-write-confirm", "full-write-reconcile", "full-write-submit" ->
                fullWriteCommand(args[0], configFile, settings, runtime, options, clock);
            case "start" -> {
                var process = LiteRuntime.start(configFile, config, runtime, optionalPath(options, "bundle"),
                        optionalPath(options, "confirmation-spool"), clock);
                Runtime.getRuntime().addShutdownHook(Thread.ofPlatform().unstarted(process::close));
                yield Map.of("status", "READY", "port", process.port(), "installation", process.installation());
            }
            case "backup" -> {
                var state = runtime.maintenanceState();
                var snapshot = SqliteBackup.copy(state.database(), path(options, "output"));
                yield Map.of("status", "BACKED_UP", "releaseId", state.installation().releaseId(),
                        "snapshot", snapshot);
            }
            case "restore" -> {
                var restored = runtime.restore(path(options, "snapshot"), options.get("sha256"));
                yield Map.of("status", "RESTORED", "releaseId", restored.releaseId(), "sha256", options.get("sha256"));
            }
            case "upgrade" -> {
                var bundle = path(options, "bundle").toAbsolutePath().normalize();
                Path delivery = options.containsKey("delivery-root") ? path(options, "delivery-root") : bundle.getParent();
                yield Map.of("maintenance", runtime.upgrade(bundle, delivery, options.get("release-id"),
                        options.get("archive-sha256"), drainTimeout(options),
                        candidate -> LiteRuntime.checkCandidate(configFile, candidate, clock)));
            }
            case "rollback" -> Map.of("maintenance", runtime.rollback(drainTimeout(options),
                    candidate -> LiteRuntime.checkCandidate(configFile, candidate, clock)));
            case "maintenance-status" -> Map.of("maintenance", runtime.maintenance().status());
            case "maintenance-resume" -> Map.of("maintenance", runtime.resumeMaintenance());
            case "write-status" -> {
                var installed = runtime.maintenanceState().installation();
                var status = WriteLedger.readSummary(config.runtimeRoot(), installed.tenant(), installed.appCode(), Clock.systemUTC());
                yield Map.of("releaseId", installed.releaseId(), "dispatched", status.dispatched(),
                        "outcomeUnknown", status.unknown());
            }
            case "write-pending", "write-confirm", "write-reconcile", "write-submit", "write-document-receipt" ->
                writeApproval(args[0], configFile, config, runtime, options, clock);
            case "diagnose-export", "diagnose-list", "diagnose-show", "diagnose-import-conclusion", "logs-purge" ->
                fullProfile ? fullDiagnostic(args[0], configFile, settings, config, runtime, options, clock)
                        : DiagnosticCommands.execute(args[0], configFile, config, runtime, options, clock);
            case "diagnose-show-conclusion" ->
                Map.of("conclusion", DiagnosticConclusionArchive.show(config.runtimeRoot(), required(options, "id"),
                        path(options, "trust-key"), required(options, "key-id")));
            case "models" -> Map.of("connections", models(options, runtime).list());
            case "model-apply" -> Map.of("connections", models(options, runtime).apply(path(options, "settings")));
            case "model-check" -> {
                models(options, runtime).check();
                yield Map.of("status", "OK");
            }
            case "trust-update" -> Map.of("status", "ACCEPTED",
                    "trustVersion", runtime.updateTrust(path(options, "trust-list"), path(options, "trust-signature")));
            default -> throw usage();
        };
    }

    private static Map<String, Object> fullDatabase(boolean prepare, Path configFile, JsonNode settings,
            RuntimeInstaller runtime, Map<String, String> options) throws IOException {
        var bundle = path(options, "bundle").toAbsolutePath().normalize();
        Path deliveryRoot = deliveryRoot(options, bundle);
        var candidate = runtime.verifyFullHandoff(bundle, deliveryRoot, options.get("release-id"), options.get("archive-sha256"));
        // The signed target and both handoff digests must match before the command contacts the database.
        var postgres = postgres(settings, configFile);
        try {
            if (prepare) postgres.prepare(candidate);
            else postgres.check(candidate);
        } catch (SQLException failure) {
            throw new InstallRejected("FULL_STATE_UNAVAILABLE", "Cannot prepare or verify the PostgreSQL runtime state");
        }
        return Map.of("status", prepare ? "PREPARED" : "VERIFIED", "candidate", candidate);
    }

    private static Map<String, Object> fullWriteCommand(String command, Path configFile, JsonNode settings,
            RuntimeInstaller runtime, Map<String, String> options, Clock clock) throws IOException {
        var full = fullRuntimeBundle(runtime, options);
        var postgres = postgres(settings, configFile);
        try {
            postgres.check(full.installation());
            var writes = FullRuntime.writeOperations(configFile, settings, full.installation(), postgres,
                    optionalPath(options, "confirmation-spool"), clock);
            return switch (command) {
                case "full-write-status" -> Map.of("summary", writes.summary());
                case "full-write-pending" -> Map.of("pending", writes.pending());
                case "full-write-confirm" -> Map.of("decision", writes.interactiveConfirm(required(options, "id"), System.console()));
                case "full-write-reconcile" -> Map.of("decision", writes.interactiveReconcile(required(options, "id"),
                        required(options, "evidence-sha256"), observedResult(options), System.console()));
                case "full-write-submit" -> Map.of("decision", writes.applyReceipt(path(options, "receipt"), observedResult(options)));
                default -> throw usage();
            };
        } catch (SQLException failure) {
            throw new InstallRejected("FULL_STATE_UNAVAILABLE", "Cannot access the PostgreSQL runtime state");
        }
    }

    private static Map<String, Object> fullDiagnostic(String command, Path configFile, JsonNode settings,
            InstallConfiguration config, RuntimeInstaller runtime, Map<String, String> options, Clock clock) throws IOException {
        var full = fullRuntimeBundle(runtime, options);
        try {
            return DiagnosticCommands.executeFull(command, configFile, config, full, postgres(settings, configFile), options, clock);
        } catch (SQLException failure) {
            throw new InstallRejected("FULL_STATE_UNAVAILABLE", "Cannot access PostgreSQL diagnostic evidence");
        }
    }

    private static Map<String, Object> fullSnapshot(String command, Path configFile, JsonNode settings,
            InstallConfiguration config, RuntimeInstaller runtime, Map<String, String> options, Clock clock) throws IOException {
        Path archive = path(options, "bundle").toAbsolutePath().normalize();
        var handoff = new FullPostgresSnapshot.Handoff(archive, deliveryRoot(options, archive), options.get("release-id"),
                options.get("archive-sha256"));
        var pgBin = path(options, "pg-bin");
        try {
            if ("full-backup".equals(command)) {
                var snapshot = FullPostgresSnapshot.backup(runtime, handoff, postgres(settings, configFile), pgBin,
                        path(options, "out"));
                return Map.of("status", "BACKED_UP", "snapshot", snapshot);
            }
            Path target = path(options, "target-config").toAbsolutePath().normalize();
            var targetSettings = InstallConfiguration.parse(InstallConfiguration.configurationBytes(target));
            var targetConfig = InstallConfiguration.from(target, targetSettings);
            if (!"full".equals(targetConfig.profile()) || !config.tenant().equals(targetConfig.tenant())) {
                throw new InstallRejected("FULL_POSTGRES_SCOPE_MISMATCH", "The restore candidate must match the current deployment tenant");
            }
            var targetDatabase = postgres(targetSettings, target);
            var snapshot = path(options, "snapshot");
            String receipt = required(options, "receipt-sha256");
            if ("full-upgrade-candidate".equals(command)) {
                if (!config.trustRoot().equals(targetConfig.trustRoot()) || !config.trustState().equals(targetConfig.trustState())) {
                    throw new InstallRejected("FULL_UPGRADE_TRUST_MISMATCH", "Use the current deployment trust files for both releases");
                }
                var previous = runtime.verifyFullHandoff(handoff.bundle(), handoff.deliveryRoot(), handoff.releaseId(), handoff.archiveSha256());
                var archivePath = path(options, "candidate-bundle").toAbsolutePath().normalize();
                Path root = options.containsKey("candidate-delivery-root") ? path(options, "candidate-delivery-root") : archivePath.getParent();
                var next = new FullPostgresSnapshot.Handoff(archivePath, root, required(options, "candidate-release-id"),
                        required(options, "candidate-archive-sha256"));
                var verified = runtime.verifyFullRuntime(next.bundle(), next.deliveryRoot(), next.releaseId(), next.archiveSha256());
                FullPostgresSnapshot.verifyUpgrade(previous, verified.installation());
                FullRuntime.checkCandidate(target, verified, clock);
                var candidate = FullPostgresSnapshot.upgradeCandidate(runtime, handoff, next, targetDatabase, pgBin, snapshot, receipt);
                return Map.of("status", "UPGRADE_CANDIDATE_VERIFIED", "candidate", candidate);
            }
            var candidate = FullPostgresSnapshot.restoreCandidate(runtime, handoff, targetDatabase, pgBin, snapshot, receipt);
            return Map.of("status", "RESTORE_CANDIDATE_VERIFIED", "candidate", candidate);
        } catch (SQLException failure) {
            throw new InstallRejected("FULL_STATE_UNAVAILABLE", "Cannot validate the PostgreSQL backup or restore candidate");
        }
    }

    private static JsonNode observedResult(Map<String, String> options) throws IOException {
        if (!options.containsKey("result-file")) return null;
        try (var input = Files.newInputStream(path(options, "result-file"), LinkOption.NOFOLLOW_LINKS)) {
            byte[] bytes = input.readNBytes(1024 * 1024 + 1);
            if (bytes.length == 0 || bytes.length > 1024 * 1024) throw usage();
            return JSON.reader().with(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                    .with(com.fasterxml.jackson.core.JsonParser.Feature.STRICT_DUPLICATE_DETECTION).readTree(bytes);
        }
    }

    private static RuntimeInstaller.FullInstall fullRuntimeBundle(RuntimeInstaller runtime, Map<String, String> options)
            throws IOException {
        var bundle = path(options, "bundle").toAbsolutePath().normalize();
        return runtime.verifyFullRuntime(bundle, deliveryRoot(options, bundle), options.get("release-id"),
                options.get("archive-sha256"));
    }

    private static Path deliveryRoot(Map<String, String> options, Path archive) {
        return options.containsKey("delivery-root") ? path(options, "delivery-root") : archive.getParent();
    }

    private static FullPostgres postgres(JsonNode settings, Path configFile) {
        return FullPostgres.read(settings.path("postgres"), configFile.getParent());
    }

    private static Map<String, Object> writeApproval(String command, Path configFile, InstallConfiguration config,
            RuntimeInstaller runtime, Map<String, String> options, Clock clock) throws IOException, SQLException {
        var settings = InstallConfiguration.parse(InstallConfiguration.configurationBytes(configFile));
        var approval = WriteApproval.read(settings.path("writeConfirmation"), configFile.toAbsolutePath().getParent(),
                optionalPath(options, "confirmation-spool"), clock);
        var current = runtime.maintenanceState();
        var installed = current.installation();
        var ledger = WriteLedger.initialize(config.runtimeRoot(), installed.tenant(), installed.appCode(), clock);
        return switch (command) {
            case "write-pending" -> Map.of("pending", approval.list(ledger));
            case "write-confirm" -> Map.of("decision", approval.interactiveConfirm(ledger, required(options, "id"), System.console()));
            case "write-reconcile" -> Map.of("decision", approval.interactiveReconcile(ledger, required(options, "id"),
                    required(options, "evidence-sha256"), System.console()));
            case "write-document-receipt" -> {
                approval.authenticate(System.console());
                var binding = ledger.documentBinding(required(options, "id"));
                if (binding == null) yield Map.of("observation", Map.of("state", "UNKNOWN"));
                var service = LocalDocumentService.read(settings.path("documentToolkit"), configFile.getParent(),
                        installed.tenant(), installed.appCode(), clock);
                var assets = new LocalDocumentAssets(current.database(), installed.tenant(), installed.appCode(), clock, false);
                try {
                    var observation = service.recover(binding, assets);
                    yield Map.of("observation", observation, "evidenceSha256", ConfirmedWrites.argumentsDigest(observation));
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new InstallRejected("TOOL_INTERRUPTED", "The runtime stopped waiting for the document receipt");
                }
            }
            case "write-submit" -> Map.of("decision", approval.applyReceipt(ledger, path(options, "receipt")));
            default -> throw usage();
        };
    }

    private static String[] normalize(String[] args) {
        if (args.length < 2 || !(("diagnose".equals(args[0])
                && Set.of("export", "show", "list", "import-conclusion", "show-conclusion").contains(args[1]))
                || ("logs".equals(args[0]) && "purge".equals(args[1]))
                || ("full".equals(args[0]) && OPTIONS.containsKey("full-" + args[1])))) {
            return args;
        }
        var normalized = new ArrayList<String>();
        normalized.add(args[0] + "-" + args[1]);
        int start = 2;
        if (Set.of("diagnose-show", "diagnose-show-conclusion").contains(normalized.getFirst())
                && args.length > 2 && !args[2].startsWith("--")) {
            normalized.add("diagnose-show".equals(normalized.getFirst()) ? "--report" : "--id");
            normalized.add(args[2]);
            start++;
        }
        normalized.addAll(Arrays.asList(args).subList(start, args.length));
        return normalized.toArray(String[]::new);
    }

    private static Duration drainTimeout(Map<String, String> options) {
        return Duration.ofSeconds(Integer.parseInt(options.getOrDefault("drain-seconds", "120")));
    }

    private static RuntimeModels models(Map<String, String> options, RuntimeInstaller runtime)
            throws IOException, SQLException {
        return new RuntimeModels(path(options, "config"), runtime.modelRequirements(), Clock.systemUTC());
    }

    private static Path path(Map<String, String> options, String name) {
        return Path.of(required(options, name));
    }

    private static String required(Map<String, String> options, String name) {
        if (!options.containsKey(name)) throw usage();
        return options.get(name);
    }

    private static Path optionalPath(Map<String, String> options, String name) {
        return options.containsKey(name) ? path(options, name) : null;
    }

    private static InstallRejected usage() {
        return new InstallRejected("RUNTIME_CLI_USAGE", "Use install --config PATH --bundle PATH, check --config PATH, "
                + "trust-update --config PATH --trust-list PATH --trust-signature PATH, "
                + "full prepare/check/start --config PATH --bundle PATH --release-id DIGEST --archive-sha256 DIGEST, "
                + "diagnose export --config PATH --run ID --profile redacted --out PATH, "
                + "or start/backup/restore/upgrade/rollback/maintenance-status/write-pending/write-confirm/models");
    }

    private static void report(String code, String message) throws IOException {
        System.err.println(JSON.writeValueAsString(Map.of("code", code, "message", message)));
        System.exit(1);
    }
}
