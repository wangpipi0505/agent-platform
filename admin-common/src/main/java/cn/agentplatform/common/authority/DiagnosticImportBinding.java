package cn.agentplatform.common.authority;

import cn.agentplatform.common.Digest;
import cn.agentplatform.common.PlatformException;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/** Portal delegation for one diagnostic source and a bound archive or imported report. */
public final class DiagnosticImportBinding {
    public static final String UPLOAD_TEMPLATE = "/admin/diagnostics/sources/{sourceId}/imports";
    public static final String DETAIL_TEMPLATE = UPLOAD_TEMPLATE + "/{importId}";
    public static final String UPLOAD_ACTION = "diagnostic.import.create";
    public static final String DETAIL_ACTION = "diagnostic.import.read";
    public static final int MAX_ARCHIVE_BYTES = 32 * 1024 * 1024;
    private static final String SOURCE_ID = "[A-Za-z0-9][A-Za-z0-9_-]{0,63}";
    private static final String IMPORT_ID = "di_[a-f0-9]{32}";
    private static final String SOURCE_PATH = "/admin/diagnostics/sources/" + SOURCE_ID + "/imports";
    private static final Pattern UPLOAD_PATH = Pattern.compile(SOURCE_PATH);
    private static final Pattern DETAIL_PATH = Pattern.compile(SOURCE_PATH + "/" + IMPORT_ID);

    private DiagnosticImportBinding() {}

    public static String template(String method, String path) {
        if ("POST".equals(method) && UPLOAD_PATH.matcher(path).matches()) return UPLOAD_TEMPLATE;
        if ("GET".equals(method) && DETAIL_PATH.matcher(path).matches()) return DETAIL_TEMPLATE;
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

    public static ServiceCall call(ServiceRoutePolicy routes, String method, String path, Map<String, String[]> query) {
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
            binding = detail(parts[4], parts[6]);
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
