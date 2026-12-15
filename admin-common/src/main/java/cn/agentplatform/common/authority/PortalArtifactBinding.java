package cn.agentplatform.common.authority;

import cn.agentplatform.common.Digest;
import cn.agentplatform.common.Json;
import java.util.List;
import java.util.regex.Pattern;

/** Only the concrete subject's upload namespace and exact artifact downloads. */
public final class PortalArtifactBinding {
    public static final String UPLOAD = "/admin/artifacts";
    private static final String DOWNLOAD = "/admin/artifacts/{id}/download";
    private static final String RUN_DOWNLOAD = "/v1/runs/{runId}/artifacts/{id}/download";
    private static final Pattern FILE = Pattern.compile("/admin/artifacts/(art_[a-f0-9]{32})/download");
    private static final Pattern RUN_FILE =
            Pattern.compile("/v1/runs/(r_[a-f0-9]{32})/artifacts/(art_[a-f0-9]{32})/download");

    private PortalArtifactBinding() {}

    public static String template(String method, String path) {
        if ("POST".equals(method) && UPLOAD.equals(path)) return UPLOAD;
        if (!"GET".equals(method)) return null;
        if (FILE.matcher(path).matches()) return DOWNLOAD;
        if (RUN_FILE.matcher(path).matches()) return RUN_DOWNLOAD;
        return null;
    }

    public static ServiceCall call(ServiceRoutePolicy routes, SubjectKey owner, String method, String path,
                                   String query) {
        String template = template(method, path);
        if (template == null || query != null) throw AuthorityProtocol.denied();
        String id = "own";
        String kind = "artifact-upload";
        if (DOWNLOAD.equals(template)) {
            kind = "artifact";
            id = path.split("/")[3];
        } else if (RUN_DOWNLOAD.equals(template)) {
            kind = "run-artifact";
            var segments = path.split("/");
            id = segments[3] + "/" + segments[5];
        }
        var route = routes.require("gateway", "skill", method, template);
        String sha = Digest.sha256(Json.canonical(List.of("portal-artifact.v1", owner.tenantId(),
                owner.principalId(), kind, id)));
        return new ServiceCall(route.target(), route.action(), new ResourceBinding(kind, id, sha));
    }
}
