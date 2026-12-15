package cn.agentplatform.standalone;

import static java.nio.charset.StandardCharsets.UTF_8;
import static java.nio.file.LinkOption.NOFOLLOW_LINKS;
import static java.nio.file.StandardCopyOption.ATOMIC_MOVE;
import static java.nio.file.StandardOpenOption.CREATE;
import static java.nio.file.StandardOpenOption.WRITE;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.DigestOutputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

final class RedactedDiagnostics {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Map<String, String> CATEGORIES = Map.of(
            "MODEL_AUTH_FAILED", "AUTH",
            "MODEL_SECRET_UNAVAILABLE", "AUTH",
            "MODEL_CONNECTION_UNAVAILABLE", "ENV",
            "MODEL_HTTP_FAILED", "ENV",
            "MODEL_RESPONSE_INVALID", "MODEL",
            "MODEL_CAPABILITY_UNSUPPORTED", "MODEL",
            "RUNTIME_INTERRUPTED", "EXECUTION",
            "RUNTIME_STOPPING", "EXECUTION",
            "TURN_FAILED", "EXECUTION");
    private final Clock clock;

    record Receipt(String reportId, String fileSha256, String profile) {}
    private record Event(long seq, String type, Instant occurredAt, int turn) {}
    private record Run(String id, String status, String failure, String modelDigest, List<Event> events) {}

    RedactedDiagnostics(Clock clock) {
        this.clock = clock;
    }

    Receipt export(RuntimeInstaller.MaintenanceState state, String runId, Path output) throws IOException, SQLException {
        if (!runId.matches("r_[a-f0-9]{32}")) {
            throw new InstallRejected("DIAGNOSTIC_RUN_INVALID", "Specify an existing standalone run identifier");
        }
        Run run = read(state, runId);
        String reportId = "report_" + UUID.randomUUID().toString().replace("-", "");
        var materials = materials(state.installation(), run, reportId);
        var manifest = JSON.createObjectNode().put("schemaVersion", 1).put("kind", "diagnostic")
                .put("reportId", reportId).put("profile", "redacted");
        var entries = manifest.putArray("files");
        for (var entry : materials.entrySet()) {
            entries.addObject().put("path", entry.getKey()).put("size", entry.getValue().length)
                    .put("sha256", digest(entry.getValue()));
        }
        materials.put("manifest.json", JSON.writeValueAsBytes(manifest));
        return new Receipt(reportId, write(output, materials), "redacted");
    }

    private Run read(RuntimeInstaller.MaintenanceState state, String run) throws SQLException {
        var installation = state.installation();
        try (var db = DriverManager.getConnection("jdbc:sqlite:" + state.database().toUri().toASCIIString() + "?mode=ro");
                var selected = db.prepareStatement("""
                        SELECT t.session_id,t.status,t.code,t.turn_no,t.model_config_digest
                        FROM runtime_turn t JOIN runtime_session s ON s.session_id=t.session_id
                        WHERE t.run_id=? AND s.tenant=? AND s.app_code=?
                        """)) {
            db.setAutoCommit(false);
            selected.setString(1, run);
            selected.setString(2, installation.tenant());
            selected.setString(3, installation.appCode());
            try (var rows = selected.executeQuery()) {
                if (!rows.next()) throw new InstallRejected("DIAGNOSTIC_RUN_NOT_FOUND", "Run is outside this installation");
                return new Run(run, safeStatus(rows.getString(2)), rows.getString(3), safeHash(rows.getString(5)),
                        events(db, rows.getString(1), rows.getInt(4)));
            }
        }
    }

    private static List<Event> events(Connection db, String session, int turn)
            throws SQLException {
        // Read the event envelope from SQLite. Message content and session owners never enter the exporter.
        try (var query = db.prepareStatement("""
                SELECT seq,type,occurred_at FROM runtime_event WHERE session_id=?
                AND json_extract(data,'$.turn')=? AND type IN ('turn/start','user/message','assistant/message','turn/end')
                ORDER BY seq LIMIT 200
                """)) {
            query.setString(1, session);
            query.setInt(2, turn);
            var result = new ArrayList<Event>();
            try (var rows = query.executeQuery()) {
                while (rows.next()) {
                    result.add(new Event(rows.getLong(1), rows.getString(2), Instant.ofEpochMilli(rows.getLong(3)), turn));
                }
            }
            return List.copyOf(result);
        }
    }

    private Map<String, byte[]> materials(RuntimeInstaller.Installation installed, Run run, String reportId)
            throws IOException {
        if (!installed.appCode().matches("[A-Za-z][A-Za-z0-9_.-]{0,127}")
                || safeHash(installed.releaseId()) == null || safeHash(installed.contentDigest()) == null
                || !List.of("lite", "full").contains(installed.profile())) {
            throw new InstallRejected("DIAGNOSTIC_INSTALLATION_INVALID", "Cannot export the installation identity safely");
        }
        var report = JSON.createObjectNode().put("schemaVersion", 1).put("source", "standalone")
                .put("reportId", reportId).put("createdAt", clock.instant().toString());
        report.putObject("app").put("appCode", installed.appCode()).put("releaseId", installed.releaseId())
                .put("contentDigest", installed.contentDigest());
        report.putObject("runtime").put("profile", installed.profile()).put("version", RuntimeInstaller.RUNTIME_VERSION);
        report.putObject("environment").putObject("fingerprint").put("mode", "standalone");
        var runSummary = report.putObject("run").put("runId", run.id()).put("status", run.status());
        if (!run.events().isEmpty() && "turn/start".equals(run.events().getFirst().type())) {
            Instant started = run.events().getFirst().occurredAt();
            runSummary.put("startedAt", started.toString());
            if ("turn/end".equals(run.events().getLast().type())) {
                Instant ended = run.events().getLast().occurredAt();
                runSummary.put("endedAt", ended.toString());
                runSummary.put("durationMs", Math.max(0, ended.toEpochMilli() - started.toEpochMilli()));
            }
        }
        String failure = run.failure();
        if (failure != null && !CATEGORIES.containsKey(failure)) failure = "TURN_FAILED";
        if (failure != null) report.putObject("error").put("code", failure).put("category", CATEGORIES.get(failure));
        if (run.modelDigest() != null) report.putArray("models").addObject().put("configDigest", run.modelDigest());
        var markdown = "# 本机诊断报告\n\n运行 " + run.id() + "\n\n状态 " + run.status()
                + (failure == null ? "" : "\n\n错误 " + failure) + "\n";
        var logs = new StringBuilder();
        for (var event : run.events()) {
            var envelope = JSON.createObjectNode().put("seq", event.seq()).put("event", event.type())
                    .put("ts", event.occurredAt().toString()).put("turn", event.turn());
            logs.append(JSON.writeValueAsString(envelope)).append('\n');
        }
        var result = new LinkedHashMap<String, byte[]>();
        result.put("report.json", JSON.writeValueAsBytes(report));
        result.put("report.md", markdown.getBytes(UTF_8));
        result.put("logs/run.jsonl", logs.toString().getBytes(UTF_8));
        result.put("config/runtime.json", JSON.writeValueAsBytes(report.get("runtime")));
        return result;
    }

    private static String write(Path output, Map<String, byte[]> files) throws IOException {
        var target = output.toAbsolutePath().normalize();
        Files.createDirectories(target.getParent());
        try (var channel = FileChannel.open(target.getParent().resolve(".diagnostic-export.lock"), CREATE, WRITE, NOFOLLOW_LINKS);
                var lock = channel.tryLock()) {
            if (lock == null) throw busy();
            if (Files.exists(target, NOFOLLOW_LINKS)) {
                throw new InstallRejected("DIAGNOSTIC_DESTINATION_EXISTS", "Diagnostic archive already exists");
            }
            var pending = Files.createTempFile(target.getParent(), ".diagnostic-", ".zip");
            try {
                var digest = sha256();
                try (var zip = new ZipOutputStream(new DigestOutputStream(
                        Files.newOutputStream(pending, WRITE, NOFOLLOW_LINKS), digest), UTF_8)) {
                    for (var file : files.entrySet()) {
                        zip.putNextEntry(new ZipEntry(file.getKey()));
                        zip.write(file.getValue());
                        zip.closeEntry();
                    }
                }
                try (var written = FileChannel.open(pending, WRITE, NOFOLLOW_LINKS)) {
                    written.force(true);
                }
                Files.move(pending, target, ATOMIC_MOVE);
                return "sha256:" + HexFormat.of().formatHex(digest.digest());
            } finally {
                Files.deleteIfExists(pending);
            }
        } catch (OverlappingFileLockException busy) {
            throw busy();
        }
    }

    private static String safeStatus(String value) {
        return switch (value) {
            case "RUNNING", "SUCCEEDED", "FAILED" -> value;
            default -> "UNKNOWN";
        };
    }

    private static String safeHash(String value) {
        return value != null && value.matches("sha256:[a-f0-9]{64}") ? value : null;
    }

    private static String digest(byte[] bytes) {
        return "sha256:" + HexFormat.of().formatHex(sha256().digest(bytes));
    }

    private static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("Java runtime lacks SHA-256", impossible);
        }
    }

    private static InstallRejected busy() {
        return new InstallRejected("DIAGNOSTIC_EXPORT_IN_PROGRESS", "Another local diagnostic export is in progress");
    }
}
