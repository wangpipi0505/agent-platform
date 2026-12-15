package cn.agentplatform.common.authority;

import cn.agentplatform.common.Digest;
import cn.agentplatform.common.Json;
import cn.agentplatform.common.PlatformException;
import com.fasterxml.jackson.databind.JsonNode;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/** Portal delegation for one diagnostic source and a bound archive or imported report. */
public final class DiagnosticImportBinding {
    public static final String UPLOAD_TEMPLATE = "/admin/diagnostics/sources/{sourceId}/imports";
    public static final String DETAIL_TEMPLATE = UPLOAD_TEMPLATE + "/{importId}";
    public static final String ANALYSIS_TEMPLATE = DETAIL_TEMPLATE + "/analysis";
    public static final String CONCLUSION_TEMPLATE = DETAIL_TEMPLATE + "/conclusion";
    public static final String CONCLUSION_EXPORT_TEMPLATE = CONCLUSION_TEMPLATE + "/exports/{revision}";
    public static final String UPLOAD_ACTION = "diagnostic.import.create";
    public static final String DETAIL_ACTION = "diagnostic.import.read";
    public static final String ANALYSIS_ACTION = "diagnostic.import.analyze";
    public static final String CONCLUSION_READ_ACTION = "diagnostic.conclusion.read";
    public static final String CONCLUSION_WRITE_ACTION = "diagnostic.conclusion.write";
    public static final String CONCLUSION_EXPORT_ACTION = "diagnostic.conclusion.export";
    public static final int MAX_ARCHIVE_BYTES = 32 * 1024 * 1024;
    public static final int MAX_CONCLUSION_BYTES = 16 * 1024;
    private static final String SOURCE_ID = "[A-Za-z0-9][A-Za-z0-9_-]{0,63}";
    private static final String IMPORT_ID = "di_[a-f0-9]{32}";
    private static final String SOURCE_PATH = "/admin/diagnostics/sources/" + SOURCE_ID + "/imports";
    private static final Pattern UPLOAD_PATH = Pattern.compile(SOURCE_PATH);
    private static final Pattern DETAIL_PATH = Pattern.compile(SOURCE_PATH + "/" + IMPORT_ID);
    private static final Pattern ANALYSIS_PATH = Pattern.compile(SOURCE_PATH + "/" + IMPORT_ID + "/analysis");
    private static final Pattern CONCLUSION_PATH = Pattern.compile(SOURCE_PATH + "/" + IMPORT_ID + "/conclusion");
    private static final Pattern CONCLUSION_EXPORT_PATH = Pattern.compile(SOURCE_PATH + "/" + IMPORT_ID
            + "/conclusion/exports/[1-9][0-9]{0,9}");

    private DiagnosticImportBinding() {}

    public static String template(String method, String path) {
        if ("POST".equals(method) && UPLOAD_PATH.matcher(path).matches()) return UPLOAD_TEMPLATE;
        if ("GET".equals(method)) {
            if (DETAIL_PATH.matcher(path).matches()) return DETAIL_TEMPLATE;
            if (ANALYSIS_PATH.matcher(path).matches()) return ANALYSIS_TEMPLATE;
            if (CONCLUSION_PATH.matcher(path).matches()) return CONCLUSION_TEMPLATE;
            if (CONCLUSION_EXPORT_PATH.matcher(path).matches()) return CONCLUSION_EXPORT_TEMPLATE;
        }
        if ("PUT".equals(method) && CONCLUSION_PATH.matcher(path).matches()) return CONCLUSION_TEMPLATE;
        return null;
    }

    public static ResourceBinding upload(String sourceId, String archiveSha256, boolean confirmUnsigned) {
        if (sourceId == null || !sourceId.matches(SOURCE_ID)
                || archiveSha256 == null || !archiveSha256.matches("[a-f0-9]{64}")) throw invalid();
        return new ResourceBinding("diagnostic-source", sourceId,
                Digest.sha256("diagnostic-upload.v1:" + archiveSha256 + ":" + confirmUnsigned));
    }

    public static ResourceBinding detail(String sourceId, String importId) {
        if (sourceId == null || !sourceId.matches(SOURCE_ID) || importId == null || !importId.matches(IMPORT_ID)) {
            throw invalid();
        }
        return new ResourceBinding("diagnostic-import", sourceId + ":" + importId,
                Digest.sha256("diagnostic-read.v1:" + sourceId + ":" + importId));
    }

    public static ResourceBinding conclusionWrite(String sourceId, String importId, String requestId,
            int expectedRevision, String bodySha256) {
        var detail = detail(sourceId, importId);
        if (requestId == null || !requestId.matches("[A-Za-z0-9_.:-]{1,128}") || expectedRevision < 0
                || bodySha256 == null || !bodySha256.matches("[a-f0-9]{64}")) throw invalid();
        return new ResourceBinding("diagnostic-conclusion", detail.id(),
                Digest.sha256("diagnostic-conclusion-write.v1:" + expectedRevision + ":" + requestId + ":" + bodySha256));
    }

    public static ResourceBinding conclusionExport(String sourceId, String importId, int revision) {
        var detail = detail(sourceId, importId);
        if (revision < 1) throw invalid();
        return new ResourceBinding("diagnostic-conclusion", detail.id(),
                Digest.sha256("diagnostic-conclusion-export.v1:" + detail.id() + ":" + revision));
    }

    public static ServiceCall call(ServiceRoutePolicy routes, String method, String path, Map<String, String[]> query) {
        return call(routes, method, path, query, null);
    }

    public static ServiceCall call(ServiceRoutePolicy routes, String method, String path, Map<String, String[]> query,
            JsonNode body) {
        String template = template(method, path);
        if (template == null) throw invalid();
        String[] parts = path.split("/");
        ResourceBinding binding;
        if (UPLOAD_TEMPLATE.equals(template)) {
            if (!Set.of("archiveSha256", "confirmUnsigned").containsAll(query.keySet())) throw invalid();
            String confirm = query.containsKey("confirmUnsigned") ? single(query.get("confirmUnsigned")) : "false";
            if (!Set.of("true", "false").contains(confirm)) throw invalid();
            binding = upload(parts[4], single(query.get("archiveSha256")), Boolean.parseBoolean(confirm));
        } else {
            if (!query.isEmpty()) throw invalid();
            if (CONCLUSION_EXPORT_TEMPLATE.equals(template)) {
                try {
                    binding = conclusionExport(parts[4], parts[6], Integer.parseInt(parts[9]));
                } catch (NumberFormatException overflow) {
                    throw invalid();
                }
            } else if ("PUT".equals(method)) {
                if (body == null || !body.isObject() || !body.path("expectedRevision").isIntegralNumber()
                        || !body.path("expectedRevision").canConvertToInt()) throw invalid();
                binding = conclusionWrite(parts[4], parts[6], body.path("requestId").textValue(),
                        body.path("expectedRevision").intValue(), Digest.sha256(Json.canonical(body)));
            } else {
                binding = detail(parts[4], parts[6]);
            }
        }
        var permission = routes.require("gateway", "monitor", method, template);
        return new ServiceCall(permission.target(), permission.action(), binding);
    }

    private static String single(String[] values) {
        if (values == null || values.length != 1 || values[0] == null) throw invalid();
        return values[0];
    }

    private static PlatformException invalid() {
        return new PlatformException(400, "DIAGNOSTIC_REQUEST_INVALID", "诊断来源、归档摘要或导入参数无效");
    }
}
