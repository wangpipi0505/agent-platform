package cn.agentplatform.monitor.application;

import cn.agentplatform.common.Digest;
import cn.agentplatform.common.Json;
import cn.agentplatform.common.PlatformException;
import cn.agentplatform.common.authority.AuthorityContext;
import cn.agentplatform.common.authority.DiagnosticImportBinding;
import cn.agentplatform.common.diagnostics.DiagnosticAttribution;
import cn.agentplatform.monitor.infra.DiagnosticConclusionSigner;
import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.util.HashSet;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

@Service
public final class DiagnosticConclusionService {
    private static final Pattern REFERENCE = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._:-]{0,127}");
    private static final Pattern REQUEST = Pattern.compile("[A-Za-z0-9._:-]{1,128}");
    private static final Pattern CODE = Pattern.compile("[A-Z][A-Z0-9_]{1,95}");
    private static final Set<String> FIELDS = Set.of(
            "requestId", "expectedRevision", "assessment", "candidateCode", "note", "workOrderRef");
    private static final Set<String> ASSESSMENTS = Set.of("CONFIRMED", "NEEDS_REVIEW");

    private record Command(String requestId, int expectedRevision, String assessment,
                           String candidateCode, String note, String workOrderRef, String digest) {}
    private record Saved(int revision, String requestDigest, JsonNode data) {}
    public record View(String importId, int revision, JsonNode conclusion, boolean duplicate) {}

    private final DiagnosticImportService imports;
    private final DiagnosticConclusionSigner signer;
    private final JdbcTemplate db;
    private final TransactionTemplate transaction;

    public DiagnosticConclusionService(DiagnosticImportService imports, DiagnosticConclusionSigner signer,
                                       JdbcTemplate db, PlatformTransactionManager manager) {
        this.imports = imports;
        this.signer = signer;
        this.db = db;
        this.transaction = new TransactionTemplate(manager);
        this.transaction.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    }

    public View latest(String sourceId, String importId) {
        imports.requireAccess(sourceId, importId, DiagnosticImportBinding.CONCLUSION_READ_ACTION,
                DiagnosticImportBinding.detail(sourceId, importId));
        var saved = latest(importId);
        return saved == null ? new View(importId, 0, null, false)
                : new View(importId, saved.revision(), saved.data(), false);
    }

    public View write(String sourceId, String importId, JsonNode body) {
        Command command = command(body);
        var access = imports.requireAccess(sourceId, importId, DiagnosticImportBinding.CONCLUSION_WRITE_ACTION,
                DiagnosticImportBinding.conclusionWrite(sourceId, importId, command.requestId(),
                        command.expectedRevision(), command.digest()));
        if (command.workOrderRef() != null && !access.source().workOrderRefs().contains(command.workOrderRef())) {
            throw new PlatformException(403, "DIAGNOSTIC_WORK_ORDER_FORBIDDEN", "工单引用未授权给此诊断来源");
        }
        return transaction.execute(status -> save(access, sourceId, importId, command));
    }

    public DiagnosticConclusionSigner.Export export(String sourceId, String importId, int revision) {
        imports.requireAccess(sourceId, importId, DiagnosticImportBinding.CONCLUSION_EXPORT_ACTION,
                DiagnosticImportBinding.conclusionExport(sourceId, importId, revision));
        var conclusion = db.query("""
                        SELECT conclusion FROM monitor.diagnostic_conclusion WHERE import_id=? AND revision=?
                        """, (row, index) -> Json.read(row.getString("conclusion")), importId, revision)
                .stream().findFirst().orElseThrow(() ->
                        new PlatformException(404, "DIAGNOSTIC_CONCLUSION_NOT_FOUND", "诊断结论版本不存在"));
        return signer.export(conclusion);
    }

    private View save(DiagnosticImportService.Access access, String sourceId, String importId, Command command) {
        // Serialize amendments to the same import. A retry looks up its original command before comparing revisions.
        db.queryForObject("""
                        SELECT import_id FROM monitor.diagnostic_import
                        WHERE tenant_id=? AND source_id=? AND import_id=? FOR UPDATE
                        """, String.class, access.actor().tenantId(), sourceId, importId);
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override public void beforeCommit(boolean readOnly) { AuthorityContext.current(); }
        });
        var replay = db.query("""
                        SELECT revision, request_sha256, conclusion
                        FROM monitor.diagnostic_conclusion WHERE import_id=? AND request_id=?
                        """, (row, index) -> new Saved(row.getInt("revision"), row.getString("request_sha256"),
                        Json.read(row.getString("conclusion"))), importId, command.requestId()).stream().findFirst();
        if (replay.isPresent()) {
            var prior = replay.orElseThrow();
            if (!prior.requestDigest().equals(command.digest())) {
                throw new PlatformException(409, "DIAGNOSTIC_CONCLUSION_REQUEST_CONFLICT", "同一请求编号已用于另一份结论");
            }
            return new View(importId, prior.revision(), prior.data(), true);
        }
        var previous = latest(importId);
        int revision = previous == null ? 0 : previous.revision();
        if (revision != command.expectedRevision() || revision == Integer.MAX_VALUE) {
            throw new PlatformException(409, "DIAGNOSTIC_CONCLUSION_REVISION_CONFLICT", "结论已有更新，请刷新后再提交");
        }
        var assessment = DiagnosticAttribution.analyze(access.imported().report());
        if (command.candidateCode() != null
                && assessment.candidates().stream().noneMatch(candidate -> candidate.code().equals(command.candidateCode()))) {
            throw new PlatformException(400, "DIAGNOSTIC_CONCLUSION_INVALID", "选择的根因未出现在当前归因结果中");
        }
        var saved = material(access.imported(), command, revision + 1, assessment);
        db.update("""
                        INSERT INTO monitor.diagnostic_conclusion
                            (import_id,revision,conclusion_id,request_id,request_sha256,authored_by,conclusion)
                        VALUES (?,?,?,?,?,?,?::jsonb)
                        """, importId, revision + 1, saved.path("conclusionId").textValue(), command.requestId(),
                command.digest(), access.actor().principalId(), Json.write(saved));
        return new View(importId, revision + 1, saved, false);
    }

    private Saved latest(String importId) {
        return db.query("""
                        SELECT revision, request_sha256, conclusion
                        FROM monitor.diagnostic_conclusion WHERE import_id=? ORDER BY revision DESC LIMIT 1
                        """, (row, index) -> new Saved(row.getInt("revision"), row.getString("request_sha256"),
                        Json.read(row.getString("conclusion"))), importId).stream().findFirst().orElse(null);
    }

    private static JsonNode material(DiagnosticImportService.Detail imported, Command command, int revision,
                                     DiagnosticAttribution.Analysis analysis) {
        var report = imported.report();
        var app = report.path("app");
        var receipt = imported.receipt();
        var result = Json.object().put("schemaVersion", 1).put("kind", "diagnostic-conclusion")
                .put("conclusionId", "dc_" + UUID.randomUUID().toString().replace("-", ""))
                .put("importId", receipt.importId()).put("revision", revision).put("createdAt", Instant.now().toString())
                .put("rulesVersion", analysis.rulesVersion()).put("assessment", command.assessment())
                .put("candidateCode", command.candidateCode()).put("note", command.note()).put("workOrderRef", command.workOrderRef());
        result.putObject("report").put("reportId", receipt.reportId()).put("runId", report.at("/run/runId").textValue())
                .put("appCode", app.path("appCode").textValue()).put("releaseId", app.path("releaseId").textValue())
                .put("contentDigest", app.path("contentDigest").textValue()).put("manifestSha256", receipt.manifestSha256())
                .put("archiveSha256", receipt.archiveSha256());
        result.set("candidates", Json.tree(analysis.candidates()));
        return result;
    }

    private static Command command(JsonNode body) {
        if (body == null || !body.isObject()) throw invalid();
        var fields = new HashSet<String>();
        body.fieldNames().forEachRemaining(fields::add);
        var revision = body.path("expectedRevision");
        String request = text(body, "requestId");
        String assessment = text(body, "assessment");
        String candidate = text(body, "candidateCode");
        String note = text(body, "note");
        String workOrder = text(body, "workOrderRef");
        if (!FIELDS.containsAll(fields) || !revision.canConvertToInt() || !revision.isIntegralNumber()
                || revision.intValue() < 0 || request == null || !REQUEST.matcher(request).matches()
                || assessment == null || !ASSESSMENTS.contains(assessment)
                || candidate != null && !CODE.matcher(candidate).matches()
                || note != null && (note.length() > 2000 || note.isBlank()
                    || note.codePoints().anyMatch(cp -> cp == 0 || cp >= 0xD800 && cp <= 0xDFFF))
                || workOrder != null && !REFERENCE.matcher(workOrder).matches()
                || "CONFIRMED".equals(assessment) && candidate == null && note == null) throw invalid();
        return new Command(request, revision.intValue(), assessment, candidate, note, workOrder,
                Digest.sha256(Json.canonical(body)));
    }

    private static String text(JsonNode body, String field) {
        var node = body.path(field);
        if (node.isMissingNode() || node.isNull()) return null;
        if (!node.isTextual()) throw invalid();
        return node.textValue();
    }

    private static PlatformException invalid() {
        return new PlatformException(400, "DIAGNOSTIC_CONCLUSION_INVALID", "诊断结论内容或修订参数无效");
    }
}
