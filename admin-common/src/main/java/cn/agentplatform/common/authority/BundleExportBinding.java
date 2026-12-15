package cn.agentplatform.common.authority;

import cn.agentplatform.common.PlatformException;

/** One current portal authorization bound to a single frozen app version and candidate digest. */
public final class BundleExportBinding {
    public static final String KIND = "bundle-export-version";
    public static final String EXPORT_TEMPLATE = "/admin/apps/{code}/versions/{versionNo}/bundles";
    public static final String DOWNLOAD_TEMPLATE = EXPORT_TEMPLATE + "/{releaseDigest}/{filename}";
    public static final String EXPORT_ACTION = "bundle.export.create";
    public static final String DOWNLOAD_ACTION = "bundle.export.download";
    public static final String EVALUATION_ACTION = "bundle.dependency.evaluation.read";
    public static final String SKILL_ACTION = "bundle.dependency.skill.read";

    private BundleExportBinding() {}

    public static ResourceBinding version(String code, int versionNo, String candidateSha256) {
        MetadataSelectors.code(code);
        if (versionNo < 1 || candidateSha256 == null || !candidateSha256.matches("[0-9a-f]{64}")) throw invalid();
        return new ResourceBinding(KIND, code + "@" + versionNo, candidateSha256);
    }

    public static boolean portalTemplate(String template) {
        return EXPORT_TEMPLATE.equals(template) || DOWNLOAD_TEMPLATE.equals(template);
    }

    public static ResourceBinding portalResource(String path, String[] candidates) {
        if (candidates == null || candidates.length != 1) throw invalid();
        var fields = path.split("/");
        try {
            return version(fields[3], Integer.parseInt(fields[5]), candidates[0]);
        } catch (NumberFormatException | IndexOutOfBoundsException failure) {
            throw invalid();
        }
    }

    public static boolean dependencyAction(String action) {
        return EVALUATION_ACTION.equals(action) || SKILL_ACTION.equals(action);
    }

    public static VerifiedAuthority require(String caller, String target, String action,
                                            String code, int versionNo, String candidateSha256) {
        return EvaluationCandidateBinding.requirePortal(caller, target, action, version(code, versionNo, candidateSha256));
    }

    private static PlatformException invalid() {
        return new PlatformException(400, "BUNDLE_SELECTION_INVALID", "离线导出需要精确发布版本和候选摘要");
    }
}
