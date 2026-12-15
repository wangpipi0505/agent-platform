package cn.agentplatform.standalone;

import static java.nio.charset.StandardCharsets.UTF_8;
import static java.nio.file.LinkOption.NOFOLLOW_LINKS;
import static java.nio.file.StandardCopyOption.ATOMIC_MOVE;
import static java.nio.file.StandardOpenOption.CREATE;
import static java.nio.file.StandardOpenOption.WRITE;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.channels.FileChannel;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.DigestOutputStream;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.PrivateKey;
import java.security.Signature;
import java.security.spec.PKCS8EncodedKeySpec;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.util.Base64;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

final class RedactedDiagnostics {
    private static final Set<String> EVENTS = Set.of("turn/start", "user/message", "assistant/message", "turn/end",
            "plan/ready", "plan/approved", "plan/denied", "tool/start", "tool/end", "tool/failed");
    private static final Set<String> FULL_TRACE_EVENTS = Set.of("flow/node-start", "flow/node-end", "model/connection");
    private static final Set<String> REQUIRED = Set.of("reportId", "createdAt", "app.appCode", "app.releaseId",
            "app.contentDigest", "runtime.profile", "runtime.version", "environment.fingerprint.mode",
            "run.runId", "run.status");
    private static final Map<String, String> CATEGORIES = Map.ofEntries(
            Map.entry("MODEL_AUTH_FAILED", "AUTH"), Map.entry("MODEL_SECRET_UNAVAILABLE", "AUTH"),
            Map.entry("MODEL_CONNECTION_UNAVAILABLE", "ENV"), Map.entry("MODEL_HTTP_FAILED", "ENV"),
            Map.entry("MODEL_RESPONSE_INVALID", "MODEL"), Map.entry("MODEL_CAPABILITY_UNSUPPORTED", "MODEL"),
            Map.entry("RUNTIME_INTERRUPTED", "EXECUTION"), Map.entry("RUNTIME_STOPPING", "EXECUTION"),
            Map.entry("TURN_FAILED", "EXECUTION"), Map.entry("TOOL_HTTP_FAILED", "ENV"),
            Map.entry("TOOL_UNAVAILABLE", "ENV"), Map.entry("TOOL_NOT_DECLARED", "AUTH"),
            Map.entry("TOOL_ACCESS_DENIED", "AUTH"), Map.entry("TOOL_INPUT_SCHEMA_INVALID", "CONTRACT"),
            Map.entry("TOOL_INPUT_MAPPING_INVALID", "CONTRACT"), Map.entry("TOOL_OUTPUT_SCHEMA_INVALID", "CONTRACT"),
            Map.entry("CONFIRMATION_REQUIRED", "CONFIRM"), Map.entry("CONFIRMATION_EXPIRED", "CONFIRM"),
            Map.entry("CONFIRMATION_DENIED", "CONFIRM"), Map.entry("WRITE_OUTCOME_UNKNOWN", "CONFIRM"));
    private final Clock clock;

    record Receipt(String reportId, String fileSha256, String profile) {}
    record Signer(String keyId, PrivateKey key) {
        static Signer load(DiagnosticPolicy.Signing settings, Path directory) {
            if (settings == null) return null;
            String source = LocalSecret.read(settings.secretRef(), directory, "DIAGNOSTIC_SIGNING_UNAVAILABLE");
            try {
                byte[] bytes = Base64.getDecoder().decode(source);
                var key = KeyFactory.getInstance("Ed25519").generatePrivate(new PKCS8EncodedKeySpec(bytes));
                return new Signer(settings.keyId(), key);
            } catch (IllegalArgumentException | GeneralSecurityException failure) {
                throw new InstallRejected("DIAGNOSTIC_SIGNING_UNAVAILABLE", "Cannot load the local diagnostic signing key");
            }
        }

        byte[] sign(byte[] manifest) {
            try {
                var signer = Signature.getInstance("Ed25519");
                signer.initSign(key);
                signer.update(manifest);
                return signer.sign();
            } catch (GeneralSecurityException failure) {
                throw new InstallRejected("DIAGNOSTIC_SIGNING_UNAVAILABLE", "Cannot sign the diagnostic manifest");
            }
        }
    }

    RedactedDiagnostics(Clock clock) {
        this.clock = clock;
    }

    static String reportId() {
        return "report_" + UUID.randomUUID().toString().replace("-", "");
    }

    Receipt export(RuntimeInstaller.MaintenanceState state, String runId, Path output) throws IOException, SQLException {
        var run = DiagnosticEvidence.read(state, null, runId, 8 * 1024 * 1024,
                DiagnosticPolicy.JSON.createObjectNode(), List.of());
        return export(run, reportId(), new DiagnosticPolicy.Selection("redacted", null, Set.of(), false),
                new DiagnosticScrubber(List.of()), null, output);
    }

    Receipt export(DiagnosticEvidence.Run run, String reportId, DiagnosticPolicy.Selection profile,
                   DiagnosticScrubber scrubber, Signer signer, Path output) throws IOException {
        var materials = materials(run, reportId, profile, scrubber, signer);
        return new Receipt(reportId, write(output, materials), profile.profile());
    }

    Map<String, byte[]> materials(DiagnosticEvidence.Run run, String reportId, DiagnosticPolicy.Selection profile,
                                  DiagnosticScrubber scrubber, Signer signer) throws IOException {
        if (!DiagnosticPolicy.isIdentifier(run.appCode()) || !DiagnosticPolicy.isHash(run.releaseId())
                || !DiagnosticPolicy.isHash(run.contentDigest()) || !Set.of("lite", "full").contains(run.profile())
                || !DiagnosticPolicy.isIdentifier(reportId)) {
            throw new InstallRejected("DIAGNOSTIC_INSTALLATION_INVALID", "Cannot export the installation identity safely");
        }
        for (String field : REQUIRED) {
            if (DiagnosticPolicy.restrictedMetadata(run.frozen(), field)) {
                throw new InstallRejected("DIAGNOSTIC_REQUIRED_FIELD_RESTRICTED", "A required report field is classified as sensitive");
            }
        }
        var json = DiagnosticPolicy.JSON;
        var report = json.createObjectNode().put("schemaVersion", 1).put("source", "standalone")
                .put("reportId", reportId).put("createdAt", clock.instant().toString());
        report.putObject("app").put("appCode", run.appCode()).put("releaseId", run.releaseId())
                .put("contentDigest", run.contentDigest());
        report.putObject("runtime").put("profile", run.profile()).put("version", RuntimeInstaller.RUNTIME_VERSION);
        report.putObject("environment").putObject("fingerprint").put("mode", "standalone");
        var summary = report.putObject("run").put("runId", run.id()).put("status", run.status());
        addTiming(summary, run);
        String failure = failureCode(run.failure());
        if (failure != null && metadata(run, "error.code") && metadata(run, "error.category")) {
            report.putObject("error").put("code", failure).put("category", CATEGORIES.get(failure));
        }
        if (DiagnosticPolicy.isHash(run.modelDigest()) && metadata(run, "models.configDigest")) {
            report.putArray("models").addObject().put("configDigest", run.modelDigest());
        }
        var tools = json.createArrayNode();
        var timeline = json.createArrayNode();
        var logs = new StringBuilder();
        for (var event : run.events()) {
            boolean fullTrace = "full".equals(run.profile()) && FULL_TRACE_EVENTS.contains(event.type());
            if ((!fullTrace && !EVENTS.contains(event.type())) || !metadata(run, "logs." + event.type())) continue;
            var envelope = json.createObjectNode().put("seq", event.seq()).put("event", event.type())
                    .put("ts", Instant.ofEpochMilli(event.occurredAt()).toString()).put("turn", run.turn());
            addToolMetadata(run, event, envelope, tools);
            if (fullTrace) addFullTraceMetadata(run, event, envelope);
            scrubber.verify(envelope);
            logs.append(json.writeValueAsString(envelope)).append('\n');
            if (fullTrace || event.type().startsWith("plan/") || event.type().startsWith("tool/") || event.type().startsWith("turn/")) {
                timeline.add(envelope);
            }
        }
        if (!tools.isEmpty()) report.set("tools", tools);
        addConfirmations(report, run);
        var result = new LinkedHashMap<String, byte[]>();
        if ("full".equals(profile.profile()) && metadata(run, "timeline")) {
            result.put("trace/steps.json", verifiedJson(timeline, scrubber));
            report.set("timeline", timeline);
        }
        var bodies = bodies(run, profile, scrubber);
        if (!bodies.isEmpty()) result.put("logs/bodies.json", verifiedJson(bodies, scrubber));
        result.put("report.json", verifiedJson(report, scrubber));
        var markdown = "# 本机诊断报告\n\n运行 " + run.id() + "\n\n状态 " + run.status()
                + (report.has("error") ? "\n\n错误 " + failure : "") + "\n";
        scrubber.verifyText(markdown);
        result.put("report.md", markdown.getBytes(UTF_8));
        scrubber.verifyText(logs.toString());
        result.put("logs/run.jsonl", logs.toString().getBytes(UTF_8));
        result.put("config/runtime.json", verifiedJson(report.get("runtime"), scrubber));

        var manifest = json.createObjectNode().put("schemaVersion", 1).put("kind", "diagnostic")
                .put("reportId", reportId).put("profile", profile.profile());
        if (profile.policyId() != null) manifest.put("policyId", profile.policyId());
        var entries = manifest.putArray("files");
        for (var entry : result.entrySet()) {
            entries.addObject().put("path", entry.getKey()).put("size", entry.getValue().length)
                    .put("sha256", DiagnosticPolicy.digest(entry.getValue()));
        }
        if (signer != null) {
            manifest.putObject("signature").put("algorithm", "Ed25519").put("keyId", signer.keyId()).put("path", "manifest.sig");
        }
        byte[] manifestBytes = verifiedJson(manifest, scrubber);
        result.put("manifest.json", manifestBytes);
        if (signer != null) result.put("manifest.sig", signer.sign(manifestBytes));
        return result;
    }

    private static void addConfirmations(ObjectNode report, DiagnosticEvidence.Run run) {
        if (run.writes().isEmpty() || !metadata(run, "confirmations.toolCode") || !metadata(run, "confirmations.state")) return;
        var confirms = report.putArray("confirmations");
        for (var write : run.writes()) {
            var facts = confirms.addObject().put("toolCode", write.tool()).put("state", write.state());
            if (write.argumentsDigest() != null && metadata(run, "confirmations.argumentsDigest")) {
                facts.put("argumentsDigest", write.argumentsDigest());
            }
            if (write.decidedAt() != null && metadata(run, "confirmations.decidedAt")) {
                facts.put("decidedAt", Instant.ofEpochMilli(write.decidedAt()).toString());
            }
            if (write.reconciledAt() != null && metadata(run, "confirmations.reconciledAt")) {
                facts.put("reconciledAt", Instant.ofEpochMilli(write.reconciledAt()).toString());
            }
        }
    }

    private static void addTiming(ObjectNode summary, DiagnosticEvidence.Run run) {
        if (run.events().isEmpty() || !"turn/start".equals(run.events().getFirst().type())) return;
        long started = run.events().getFirst().occurredAt();
        if (metadata(run, "run.startedAt")) summary.put("startedAt", Instant.ofEpochMilli(started).toString());
        if ("turn/end".equals(run.events().getLast().type())) {
            long ended = run.events().getLast().occurredAt();
            if (metadata(run, "run.endedAt")) summary.put("endedAt", Instant.ofEpochMilli(ended).toString());
            if (metadata(run, "run.durationMs")) summary.put("durationMs", Math.max(0, ended - started));
        }
    }

    private static void addFullTraceMetadata(DiagnosticEvidence.Run run, DiagnosticEvidence.Event event, ObjectNode envelope) {
        String field = switch (event.type()) {
            case "flow/node-start", "flow/node-end" -> "nodeId";
            case "model/connection" -> "connectionId";
            default -> null;
        };
        if (field == null || !metadata(run, "timeline." + field)) return;
        String id = event.data().path(field).textValue();
        if (DiagnosticPolicy.isIdentifier(id)) envelope.put(field, id);
    }

    private static void addToolMetadata(DiagnosticEvidence.Run run, DiagnosticEvidence.Event event,
                                        ObjectNode envelope, ArrayNode tools) {
        var data = event.data();
        String tool = data.path("toolCode").textValue();
        if (!event.type().startsWith("tool/") || !DiagnosticPolicy.isIdentifier(tool)
                || !metadata(run, "tools.toolCode")) return;
        envelope.put("toolCode", tool);
        var item = tools.addObject().put("toolCode", tool);
        if (metadata(run, "tools.state")) item.put("state", event.type().substring(5));
        if (metadata(run, "tools.durationMs") && data.path("durationMs").isIntegralNumber()
                && data.path("durationMs").canConvertToLong() && data.path("durationMs").longValue() >= 0) {
            item.put("durationMs", data.path("durationMs").longValue());
        }
        String error = data.path("code").textValue();
        if (error != null && metadata(run, "tools.code")) item.put("code", failureCode(error));
    }

    private static ObjectNode bodies(DiagnosticEvidence.Run run, DiagnosticPolicy.Selection profile, DiagnosticScrubber scrubber) {
        var bodies = DiagnosticPolicy.JSON.createObjectNode();
        for (var event : run.events()) {
            if ("user/message".equals(event.type())) {
                putBody(bodies, "run.input", event.data().get("text"), run, profile, scrubber);
            }
            if ("assistant/message".equals(event.type())) {
                putBody(bodies, "run.output", event.data().get("text"), run, profile, scrubber);
            }
        }
        if (profile.fields().contains("tool.arguments") || profile.fields().contains("tool.result")) {
            var tools = DiagnosticPolicy.JSON.createArrayNode();
            for (var evidence : run.privateTools()) {
                if (!DiagnosticPolicy.isIdentifier(evidence.code()) || !metadata(run, "tools.toolCode")) continue;
                var call = DiagnosticPolicy.JSON.createObjectNode().put("toolCode", evidence.code());
                putBody(call, "tool.arguments", evidence.arguments(), run, profile, scrubber);
                putBody(call, "tool.result", evidence.result(), run, profile, scrubber);
                if (call.size() > 1) tools.add(call);
            }
            if (!tools.isEmpty()) bodies.set("tools", tools);
        }
        return bodies;
    }

    private static void putBody(ObjectNode target, String field, JsonNode value, DiagnosticEvidence.Run run,
                                DiagnosticPolicy.Selection profile, DiagnosticScrubber scrubber) {
        if (value == null || value.isNull() || !profile.fields().contains(field)) return;
        var copied = scrubber.clean(value, field, run.frozen());
        if (copied != null) target.set(field, copied);
    }

    private static boolean metadata(DiagnosticEvidence.Run run, String path) {
        return !DiagnosticPolicy.restrictedMetadata(run.frozen(), path);
    }

    private static String failureCode(String failure) {
        return failure == null ? null : CATEGORIES.containsKey(failure) ? failure : "TURN_FAILED";
    }

    private static byte[] verifiedJson(JsonNode material, DiagnosticScrubber scrubber) throws IOException {
        scrubber.verify(material);
        return DiagnosticPolicy.JSON.writeValueAsBytes(material);
    }

    static void zip(OutputStream output, Map<String, byte[]> files) throws IOException {
        try (var zip = new ZipOutputStream(output, UTF_8)) {
            for (var file : files.entrySet()) {
                zip.putNextEntry(new ZipEntry(file.getKey()));
                zip.write(file.getValue());
                zip.closeEntry();
            }
        }
    }

    static String write(Path output, Map<String, byte[]> files) throws IOException {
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
                var digest = DiagnosticPolicy.sha256();
                zip(new DigestOutputStream(Files.newOutputStream(pending, WRITE, NOFOLLOW_LINKS), digest), files);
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

    private static InstallRejected busy() {
        return new InstallRejected("DIAGNOSTIC_EXPORT_IN_PROGRESS", "Another local diagnostic export is in progress");
    }
}
