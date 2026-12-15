package cn.agentplatform.common.authority;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import cn.agentplatform.common.PlatformException;
import org.junit.jupiter.api.Test;

class BundleExportBindingTest {
    private static final String DIGEST = "a".repeat(64);

    @Test
    void portalAndOutboundUseTheSameBoundPublication() {
        String export = "/admin/apps/proof-app/versions/3/bundles";
        var version = BundleExportBinding.version("proof-app", 3, DIGEST);
        assertThat(PlatformBuildRoutes.template("POST", export)).isEqualTo(BundleExportBinding.EXPORT_TEMPLATE);
        assertThat(PlatformBuildRoutes.template("GET", export + "/" + DIGEST + "/bundle.tar.zst"))
                .isEqualTo(BundleExportBinding.DOWNLOAD_TEMPLATE);
        assertThat(BundleExportBinding.portalResource(export, new String[]{DIGEST})).isEqualTo(version);
        assertThat(BundleExportBinding.portalResource(export + "/" + DIGEST + "/bundle.tar.zst", new String[]{DIGEST}))
                .isEqualTo(version);
        assertThat(BundleExportBinding.version("proof-app", 2, DIGEST)).isNotEqualTo(version);
        assertThat(BundleExportBinding.version("another-app", 3, DIGEST)).isNotEqualTo(version);
        assertThat(new ServiceRoutePolicy().require("app", "monitor", "GET",
                "/internal/agent-bundles/{appCode}/versions/{versionNo}/evaluation").action())
                .isEqualTo(BundleExportBinding.EVALUATION_ACTION);
        assertThat(new ServiceRoutePolicy().require("app", "skill", "GET",
                "/internal/agent-bundles/{appCode}/versions/{versionNo}/skills/{code}/{skillVersion}").action())
                .isEqualTo(BundleExportBinding.SKILL_ACTION);
    }

    @Test
    void rejectsMissingAndAmbiguousCandidateSelectors() {
        String export = "/admin/apps/proof-app/versions/3/bundles";
        assertThatThrownBy(() -> BundleExportBinding.portalResource(export, null)).isInstanceOf(PlatformException.class);
        assertThatThrownBy(() -> BundleExportBinding.portalResource(export, new String[]{DIGEST, DIGEST}))
                .isInstanceOf(PlatformException.class);
        assertThatThrownBy(() -> BundleExportBinding.portalResource(export, new String[]{"f".repeat(63)}))
                .isInstanceOf(PlatformException.class);
        assertThatThrownBy(() -> BundleExportBinding.portalResource(export.replace("/3/", "/99999999999999/"), new String[]{DIGEST}))
                .isInstanceOf(PlatformException.class);
        assertThat(PlatformBuildRoutes.template("GET", export + "/" + DIGEST + "/root.pub")).isNull();
    }
}
