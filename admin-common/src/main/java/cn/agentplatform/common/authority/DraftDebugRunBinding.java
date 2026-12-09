package cn.agentplatform.common.authority;

import cn.agentplatform.common.Digest;
import cn.agentplatform.common.PlatformException;
import java.util.regex.Pattern;

/** Portal controls for one owned draft run. Published observations use a different scope. */
public final class DraftDebugRunBinding {
    public static final String KIND = "draft-debug-run";
    public static final String STATE = "/admin/debug-runs/{id}/draft-state";
    public static final String RESUME = "/admin/debug-runs/{id}/resume";
    public static final String CANCEL = "/admin/debug-runs/{id}/cancel";
    public static final String ACCESS = "/internal/platform-authorization/draft-debug-run";
    public static final String ACCESS_ACTION = "app.draft-debug.run.access";
    private static final Pattern PATH = Pattern.compile("/admin/debug-runs/(r_[0-9a-f]{32})/(draft-state|resume|cancel)");
    private static final Pattern RUN_ID = Pattern.compile("r_[0-9a-f]{32}");

    public record Control(String template, ServiceCall call) {}

    private DraftDebugRunBinding() {}

    public static ResourceBinding of(String runId) {
        if (runId == null || !RUN_ID.matcher(runId).matches()) throw denied();
        return new ResourceBinding(KIND, runId, Digest.sha256("draft-debug-run.v1:" + runId));
    }

    public static Control match(String method, String path) {
        var match = PATH.matcher(path);
        if (!match.matches()) return null;
        var root = of(match.group(1));
        return switch (match.group(2)) {
            case "draft-state" -> "GET".equals(method)
                    ? new Control(STATE, new ServiceCall("engine", "proxy.engine.get.RunController.draftDebugState", root)) : null;
            case "resume" -> "POST".equals(method)
                    ? new Control(RESUME, new ServiceCall("engine", "proxy.engine.post.RunController.resume", root)) : null;
            case "cancel" -> "POST".equals(method)
                    ? new Control(CANCEL, new ServiceCall("engine", "proxy.engine.post.RunController.cancel", root)) : null;
            default -> null;
        };
    }

    public static boolean portal(VerifiedAuthority proof, String caller, ServiceCall call) {
        return proof != null && caller.equals(proof.caller()) && call.equals(proof.call())
                && proof.operation() != null && call.resource().equals(proof.operation().resource())
                && "PORTAL".equals(proof.operation().sourceKind()) && "PORTAL".equals(proof.operation().originKind());
    }

    public static PlatformException denied() {
        return new PlatformException(403, "DRAFT_DEBUG_ACCESS_DENIED", "当前授权不允许操作此草稿调试");
    }
}
