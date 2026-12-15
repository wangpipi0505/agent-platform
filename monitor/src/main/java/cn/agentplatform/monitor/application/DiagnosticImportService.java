package cn.agentplatform.monitor.application;

import cn.agentplatform.common.Actor;
import cn.agentplatform.common.Json;
import cn.agentplatform.common.PlatformException;
import cn.agentplatform.common.authority.AuthorityContext;
import cn.agentplatform.common.authority.DiagnosticImportBinding;
import cn.agentplatform.common.authority.EvaluationCandidateBinding;
import cn.agentplatform.common.authority.ResourceBinding;
import cn.agentplatform.monitor.domain.DiagnosticArchive;
import cn.agentplatform.common.diagnostics.DiagnosticAttribution;
import cn.agentplatform.monitor.infra.DiagnosticSources;
import com.fasterxml.jackson.annotation.JsonUnwrapped;
import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.InputStream;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.UUID;

@Service
public final class DiagnosticImportService {
    private static final String COLUMNS = """
            import_id, source_id, report_id, profile, trust, key_id, archive_sha256, manifest_sha256, imported_at
            """;

    public record Receipt(String importId, String sourceId, String reportId, String profile,
                          String trust, String keyId, String archiveSha256, String manifestSha256,
                          OffsetDateTime importedAt, boolean duplicate) {}
    public record Detail(@JsonUnwrapped Receipt receipt, JsonNode report, JsonNode files) {}
    public record Analysis(String importId, String reportId, @JsonUnwrapped DiagnosticAttribution.Analysis result) {}
    record Access(Actor actor, DiagnosticSources.Source source, Detail imported) {}

    private enum Trust { SIGNED, UNSIGNED_CONFIRMED }

    private final DiagnosticSources sources;
    private final JdbcTemplate db;
    private final TransactionTemplate transaction;

    public DiagnosticImportService(DiagnosticSources sources, JdbcTemplate db, PlatformTransactionManager manager) {
        this.sources = sources;
        this.db = db;
        this.transaction = new TransactionTemplate(manager);
        // With READ COMMITTED a duplicate SELECT sees the row the preceding INSERT waited for.
        this.transaction.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    }

    public Receipt create(String sourceId, String archiveSha256, boolean confirmUnsigned,
                          long size, InputStream input) {
        var binding = DiagnosticImportBinding.upload(sourceId, archiveSha256, confirmUnsigned);
        var actor = permit(DiagnosticImportBinding.UPLOAD_ACTION, binding);
        var source = sources.require(actor, sourceId);
        var archive = DiagnosticArchive.read(input, size, archiveSha256);
        if (!source.appCodes().contains(archive.report().path("app").path("appCode").textValue())) {
            throw new PlatformException(403, "DIAGNOSTIC_SOURCE_MISMATCH", "诊断应用未登记在此租户的来源下");
        }
        if (archive.keyId() != null) {
            var key = source.keys().get(archive.keyId());
            if (key == null) {
                throw new PlatformException(403, "DIAGNOSTIC_SIGNATURE_UNTRUSTED", "诊断签名密钥未登记在此来源下");
            }
            archive.verifySignature(key);
        }
        // Archive parsing can take time. Recheck live authority before opening the database transaction.
        var current = permit(DiagnosticImportBinding.UPLOAD_ACTION, binding);
        var currentSource = sources.require(current, sourceId);
        var trust = archive.keyId() == null ? requireUnsigned(currentSource, current, confirmUnsigned) : Trust.SIGNED;
        return transaction.execute(status -> persist(current, sourceId, trust, archive));
    }

    public Detail detail(String sourceId, String importId) {
        return read(sourceId, importId, DiagnosticImportBinding.DETAIL_ACTION);
    }

    public Analysis analysis(String sourceId, String importId) {
        var imported = read(sourceId, importId, DiagnosticImportBinding.ANALYSIS_ACTION);
        return new Analysis(imported.receipt().importId(), imported.receipt().reportId(),
                DiagnosticAttribution.analyze(imported.report()));
    }

    private Detail read(String sourceId, String importId, String action) {
        return requireAccess(sourceId, importId, action, DiagnosticImportBinding.detail(sourceId, importId)).imported();
    }

    Access requireAccess(String sourceId, String importId, String action, ResourceBinding binding) {
        var actor = permit(action, binding);
        var source = sources.require(actor, sourceId);
        var imported = db.query("""
                        SELECT %s, report, manifest -> 'files' AS files
                        FROM monitor.diagnostic_import WHERE tenant_id=? AND source_id=? AND import_id=?
                        """.formatted(COLUMNS),
                (row, index) -> new Detail(receipt(row, false), Json.read(row.getString("report")),
                        Json.read(row.getString("files"))),
                actor.tenantId(), sourceId, importId).stream().findFirst()
                .orElseThrow(() -> new PlatformException(404, "DIAGNOSTIC_IMPORT_NOT_FOUND", "诊断来源或导入记录不存在"));
        return new Access(actor, source, imported);
    }

    private Receipt persist(Actor actor, String sourceId, Trust trust, DiagnosticArchive.Parsed archive) {
        // Expired authorization also rolls back the audit insert. This check uses the retained local proof.
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override public void beforeCommit(boolean readOnly) { AuthorityContext.current(); }
        });
        String id = "di_" + UUID.randomUUID().toString().replace("-", "");
        var inserted = db.query("""
                        INSERT INTO monitor.diagnostic_import
                            (import_id,tenant_id,source_id,report_id,profile,trust,key_id,archive_sha256,
                             manifest_sha256,archive_zip,manifest,report,imported_by)
                        VALUES (?,?,?,?,?,?,?,?,?,?,?::jsonb,?::jsonb,?)
                        ON CONFLICT (tenant_id, source_id, manifest_sha256) DO NOTHING
                        RETURNING %s
                        """.formatted(COLUMNS), (row, index) -> receipt(row, false),
                id, actor.tenantId(), sourceId, archive.manifest().path("reportId").textValue(),
                archive.manifest().path("profile").textValue(), trust.name(), archive.keyId(),
                archive.archiveDigest(), archive.manifestDigest(), archive.archive(),
                Json.write(archive.manifest()), Json.write(archive.report()), actor.principalId());
        var result = inserted.isEmpty() ? db.queryForObject("""
                        SELECT %s FROM monitor.diagnostic_import WHERE tenant_id=? AND source_id=? AND manifest_sha256=?
                        """.formatted(COLUMNS), (row, index) -> receipt(row, true),
                actor.tenantId(), sourceId, archive.manifestDigest()) : inserted.getFirst();
        db.update("""
                        INSERT INTO monitor.diagnostic_import_audit
                            (import_id, principal_id, attempt_sha256, confirmed_unsigned, duplicate)
                        VALUES (?,?,?,?,?)
                        """, result.importId(), actor.principalId(), archive.archiveDigest(),
                trust == Trust.UNSIGNED_CONFIRMED, result.duplicate());
        return result;
    }

    private static Actor permit(String action, ResourceBinding resource) {
        return EvaluationCandidateBinding.requirePortal("gateway", "monitor", action, resource).actor();
    }

    private static Trust requireUnsigned(DiagnosticSources.Source source, Actor actor, boolean confirmed) {
        if (!source.allowUnsigned() || !source.administrators().contains(actor.principalId())) {
            throw new PlatformException(403, "DIAGNOSTIC_UNSIGNED_FORBIDDEN", "此来源的未签名诊断包需要诊断管理员许可");
        }
        if (!confirmed) {
            throw new PlatformException(409, "DIAGNOSTIC_UNSIGNED_CONFIRMATION_REQUIRED", "请确认导入无法验明来源的诊断包");
        }
        return Trust.UNSIGNED_CONFIRMED;
    }

    private static Receipt receipt(ResultSet row, boolean duplicate) throws SQLException {
        return new Receipt(row.getString("import_id"), row.getString("source_id"), row.getString("report_id"),
                row.getString("profile"), row.getString("trust"), row.getString("key_id"),
                row.getString("archive_sha256"), row.getString("manifest_sha256"),
                row.getObject("imported_at", OffsetDateTime.class), duplicate);
    }
}
