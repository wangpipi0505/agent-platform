package cn.agentplatform.standalone;

import cn.agentplatform.bundle.BundleRejectedException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import java.io.IOException;
import java.nio.file.Path;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;

public final class RuntimeCli {
    private static final ObjectMapper JSON = new ObjectMapper().enable(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS);
    private static final Set<String> FULL_HANDOFF_OPTIONS =
            Set.of("config", "bundle", "delivery-root", "release-id", "archive-sha256");
    private static final Map<String, Set<String>> OPTIONS = Map.ofEntries(
            Map.entry("install", Set.of("config", "bundle", "delivery-root", "profile", "release-id", "archive-sha256")),
            Map.entry("check", Set.of("config")),
            Map.entry("full-prepare", FULL_HANDOFF_OPTIONS),
            Map.entry("full-check", FULL_HANDOFF_OPTIONS),
            Map.entry("backup", Set.of("config", "output")),
            Map.entry("restore", Set.of("config", "snapshot", "sha256")),
            Map.entry("write-status", Set.of("config")),
            Map.entry("write-pending", Set.of("config", "confirmation-spool")),
            Map.entry("write-confirm", Set.of("config", "id", "confirmation-spool")),
            Map.entry("write-reconcile", Set.of("config", "id", "evidence-sha256", "confirmation-spool")),
            Map.entry("write-submit", Set.of("config", "receipt", "confirmation-spool")),
            Map.entry("diagnose-export", Set.of("config", "run", "last", "profile", "policy", "fields", "out", "ack-sensitive-data")),
            Map.entry("diagnose-list", Set.of("config", "status", "since")),
            Map.entry("diagnose-show", Set.of("config", "report")),
            Map.entry("logs-purge", Set.of("config", "before")),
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
        if ("full".equals(config.profile()) && !Set.of("full-prepare", "full-check", "trust-update").contains(args[0])) {
            throw new InstallRejected("RUNTIME_PROFILE_UNSUPPORTED", "Use full prepare or full check for a full deployment");
        }
        Clock clock = Clock.systemUTC();
        var runtime = new RuntimeInstaller(config, clock);
        return switch (args[0]) {
            case "install" -> {
                var bundle = path(options, "bundle").toAbsolutePath().normalize();
                var delivery = options.containsKey("delivery-root") ? path(options, "delivery-root") : bundle.getParent();
                var installed = runtime.install(bundle, delivery, options.getOrDefault("profile", config.profile()),
                        options.get("release-id"), options.get("archive-sha256"));
                yield Map.of("status", "ACTIVE", "installation", installed);
            }
            case "check" -> Map.of("status", "ACTIVE", "installation", runtime.installed());
            case "full-prepare", "full-check" ->
                fullDatabase("full-prepare".equals(args[0]), configFile, settings, runtime, options);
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
            case "write-pending", "write-confirm", "write-reconcile", "write-submit" ->
                writeApproval(args[0], configFile, config, runtime, options, clock);
            case "diagnose-export", "diagnose-list", "diagnose-show", "logs-purge" ->
                DiagnosticCommands.execute(args[0], configFile, config, runtime, options, clock);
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
        Path deliveryRoot = options.containsKey("delivery-root") ? path(options, "delivery-root") : bundle.getParent();
        var candidate = runtime.verifyFullHandoff(bundle, deliveryRoot, options.get("release-id"), options.get("archive-sha256"));
        // The signed target and both handoff digests must match before the command contacts the database.
        var postgres = FullPostgres.read(settings.path("postgres"), configFile.getParent());
        try {
            if (prepare) postgres.prepare(candidate);
            else postgres.check(candidate);
        } catch (SQLException failure) {
            throw new InstallRejected("FULL_STATE_UNAVAILABLE", "Cannot prepare or verify the PostgreSQL runtime state");
        }
        return Map.of("status", prepare ? "PREPARED" : "VERIFIED", "candidate", candidate);
    }

    private static Map<String, Object> writeApproval(String command, Path configFile, InstallConfiguration config,
            RuntimeInstaller runtime, Map<String, String> options, Clock clock) throws IOException, SQLException {
        var settings = InstallConfiguration.parse(InstallConfiguration.configurationBytes(configFile));
        var approval = WriteApproval.read(settings.path("writeConfirmation"), configFile.toAbsolutePath().getParent(),
                optionalPath(options, "confirmation-spool"), clock);
        var installed = runtime.maintenanceState().installation();
        var ledger = WriteLedger.initialize(config.runtimeRoot(), installed.tenant(), installed.appCode(), clock);
        return switch (command) {
            case "write-pending" -> Map.of("pending", approval.list(ledger));
            case "write-confirm" -> Map.of("decision", approval.interactiveConfirm(ledger, required(options, "id"), System.console()));
            case "write-reconcile" -> Map.of("decision", approval.interactiveReconcile(ledger, required(options, "id"),
                    required(options, "evidence-sha256"), System.console()));
            case "write-submit" -> Map.of("decision", approval.applyReceipt(ledger, path(options, "receipt")));
            default -> throw usage();
        };
    }

    private static String[] normalize(String[] args) {
        if (args.length < 2 || !(("diagnose".equals(args[0]) && Set.of("export", "show", "list").contains(args[1]))
                || ("logs".equals(args[0]) && "purge".equals(args[1]))
                || ("full".equals(args[0]) && Set.of("prepare", "check").contains(args[1])))) {
            return args;
        }
        var normalized = new ArrayList<String>();
        normalized.add(args[0] + "-" + args[1]);
        int start = 2;
        if ("diagnose-show".equals(normalized.getFirst()) && args.length > 2 && !args[2].startsWith("--")) {
            normalized.add("--report");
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
                + "full prepare/check --config PATH --bundle PATH --release-id DIGEST --archive-sha256 DIGEST, "
                + "diagnose export --config PATH --run ID --profile redacted --out PATH, "
                + "or start/backup/restore/upgrade/rollback/maintenance-status/write-pending/write-confirm/models");
    }

    private static void report(String code, String message) throws IOException {
        System.err.println(JSON.writeValueAsString(Map.of("code", code, "message", message)));
        System.exit(1);
    }
}
