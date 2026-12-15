package cn.agentplatform.standalone;

import cn.agentplatform.bundle.BundleRejectedException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import java.io.IOException;
import java.nio.file.Path;
import java.sql.SQLException;
import java.time.Clock;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;

public final class RuntimeCli {
    private static final ObjectMapper JSON = new ObjectMapper().enable(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS);
    private static final Map<String, Set<String>> OPTIONS = Map.ofEntries(
            Map.entry("install", Set.of("config", "bundle", "delivery-root", "profile", "release-id", "archive-sha256")),
            Map.entry("check", Set.of("config")),
            Map.entry("backup", Set.of("config", "output")),
            Map.entry("restore", Set.of("config", "snapshot", "sha256")),
            Map.entry("write-status", Set.of("config")),
            Map.entry("diagnose-export", Set.of("config", "run", "profile", "out")),
            Map.entry("start", Set.of("config", "bundle")),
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
        if (args.length >= 2 && "diagnose".equals(args[0]) && "export".equals(args[1])) {
            args = Arrays.copyOfRange(args, 1, args.length);
            args[0] = "diagnose-export";
        }
        if (args.length == 0 || args.length % 2 != 1 || !OPTIONS.containsKey(args[0])) throw usage();
        var options = new HashMap<String, String>();
        for (int index = 1; index < args.length; index += 2) {
            String arg = args[index];
            if (!arg.startsWith("--") || !OPTIONS.get(args[0]).contains(arg.substring(2))
                    || args[index + 1].isBlank() || args[index + 1].startsWith("--")
                    || options.putIfAbsent(arg.substring(2), args[index + 1]) != null) {
                throw usage();
            }
        }
        var config = InstallConfiguration.read(path(options, "config"));
        var runtime = new RuntimeInstaller(config, Clock.systemUTC());
        return switch (args[0]) {
            case "install" -> {
                var bundle = path(options, "bundle").toAbsolutePath().normalize();
                var delivery = options.containsKey("delivery-root") ? path(options, "delivery-root") : bundle.getParent();
                var installed = runtime.install(bundle, delivery, options.getOrDefault("profile", config.profile()),
                        options.get("release-id"), options.get("archive-sha256"));
                yield Map.of("status", "ACTIVE", "installation", installed);
            }
            case "check" -> Map.of("status", "ACTIVE", "installation", runtime.installed());
            case "start" -> {
                var process = LiteRuntime.start(path(options, "config"), config, runtime,
                        options.containsKey("bundle") ? path(options, "bundle") : null, Clock.systemUTC());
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
            case "write-status" -> {
                var installed = runtime.maintenanceState().installation();
                var status = WriteLedger.readSummary(config.runtimeRoot(), installed.tenant(), installed.appCode(), Clock.systemUTC());
                yield Map.of("releaseId", installed.releaseId(), "dispatched", status.dispatched(),
                        "outcomeUnknown", status.unknown());
            }
            case "diagnose-export" -> {
                if (!"redacted".equals(options.getOrDefault("profile", "redacted"))) {
                    throw new InstallRejected("DIAGNOSTIC_PROFILE_UNAVAILABLE", "This exporter supports the redacted profile");
                }
                if (!options.containsKey("run")) throw usage();
                var exported = new RedactedDiagnostics(Clock.systemUTC()).export(runtime.maintenanceState(),
                        options.get("run"), path(options, "out"));
                yield Map.of("status", "EXPORTED", "diagnostic", exported);
            }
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

    private static RuntimeModels models(Map<String, String> options, RuntimeInstaller runtime)
            throws IOException, SQLException {
        return new RuntimeModels(path(options, "config"), runtime.modelRequirements(), Clock.systemUTC());
    }

    private static Path path(Map<String, String> options, String name) {
        if (!options.containsKey(name)) throw usage();
        return Path.of(options.get(name));
    }

    private static InstallRejected usage() {
        return new InstallRejected("RUNTIME_CLI_USAGE", "Use install --config PATH --bundle PATH, check --config PATH, "
                + "trust-update --config PATH --trust-list PATH --trust-signature PATH, "
                + "diagnose export --config PATH --run ID --profile redacted --out PATH, "
                + "or start/backup/restore/write-status/models/model-apply/model-check");
    }

    private static void report(String code, String message) throws IOException {
        System.err.println(JSON.writeValueAsString(Map.of("code", code, "message", message)));
        System.exit(1);
    }
}
