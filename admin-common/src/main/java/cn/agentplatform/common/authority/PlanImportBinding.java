package cn.agentplatform.common.authority;

import cn.agentplatform.common.Digest;
import java.util.regex.Pattern;

/** Exact application draft root retained from the portal operation to the app writer. */
public final class PlanImportBinding {
    public static final String TEMPLATE = "/admin/apps/{code}/draft/plan-import";
    public static final String INTERNAL_TEMPLATE = "/internal/apps/{code}/draft/plan-import";
    public static final String ENTER = "proxy.engine.post.TaskController.planImport";
    public static final String WRITE = "app.draft.plan-import";
    private static final Pattern ENTRY_PATH = path(TEMPLATE);
    private static final Pattern WRITE_PATH = path(INTERNAL_TEMPLATE);

    private PlanImportBinding() {}

    public static ResourceBinding draft(String code) {
        MetadataSelectors.code(code);
        return new ResourceBinding("app-flow-draft", code, Digest.sha256("app-flow-draft.v1:" + code));
    }

    public static String appCode(String target, String method, String requestPath) {
        if (!"POST".equals(method) || requestPath == null) return null;
        var pattern = switch (target) {
            case "engine" -> ENTRY_PATH;
            case "app" -> WRITE_PATH;
            default -> null;
        };
        if (pattern == null) return null;
        var match = pattern.matcher(requestPath);
        return match.matches() ? match.group(1) : null;
    }

    private static Pattern path(String template) {
        return Pattern.compile(template.replace("{code}", "([A-Za-z][A-Za-z0-9_-]{0,63})"));
    }
}
