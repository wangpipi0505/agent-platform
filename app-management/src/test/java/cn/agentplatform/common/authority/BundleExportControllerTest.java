package cn.agentplatform.common.authority;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

import cn.agentplatform.app.api.BundleExportController;
import cn.agentplatform.app.application.BundleExportService;
import cn.agentplatform.app.application.PlatformAccessService;
import cn.agentplatform.common.Actor;
import cn.agentplatform.common.PlatformException;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

class BundleExportControllerTest {
    private static final String SHA = "a".repeat(64);
    private final Actor actor = new Actor("sandbox", "publisher", Set.of("BUILDER"), Map.of());
    private final BundleExportService exports = mock(BundleExportService.class);
    private final PlatformAccessService access = mock(PlatformAccessService.class);
    private final AuthorityProperties mode = new AuthorityProperties("iam", "app", null, null, null,
            null, null, false, List.of());
    private final BundleExportController controller = new BundleExportController(exports, access, mode, true);

    @Test
    void readsCurrentPublishGrantBeforeCreatingAnExport() {
        var authority = authority(BundleExportBinding.EXPORT_ACTION);
        try (var frame = AuthorityContext.bind(authority, () -> authority)) {
            controller.export("proof-app", 3, SHA, null);
            verify(access).require(actor, PlatformAccessService.PUBLISH, "proof-app");
            verify(exports).create(actor, "proof-app", 3, SHA, "lite");
        }
    }

    @Test
    void deniesOtherVersionsAndMissingExportGrantsBeforeUsingTheSignerOrStorage() {
        var authority = authority(BundleExportBinding.EXPORT_ACTION);
        try (var frame = AuthorityContext.bind(authority, () -> authority)) {
            assertThatThrownBy(() -> controller.export("proof-app", 4, SHA, null)).isInstanceOf(PlatformException.class);
            assertThatThrownBy(() -> controller.download("proof-app", 3, SHA, SHA, "bundle.tar.zst"))
                    .isInstanceOf(PlatformException.class);
        }
        var download = authority(BundleExportBinding.DOWNLOAD_ACTION);
        doThrow(new PlatformException(403, "PLATFORM_CAPABILITY_DENIED", "fixture"))
                .when(access).require(actor, PlatformAccessService.PUBLISH, "proof-app");
        try (var frame = AuthorityContext.bind(download, () -> download)) {
            assertThatThrownBy(() -> controller.download("proof-app", 3, SHA, SHA, "bundle.tar.zst"))
                    .isInstanceOf(PlatformException.class);
        }
        verifyNoInteractions(exports);
    }

    private VerifiedAuthority authority(String action) {
        var key = BundleExportBinding.version("proof-app", 3, SHA);
        var now = Instant.now();
        var subject = new SubjectKey(actor.tenantId(), actor.principalId());
        var grant = new DelegationRef("fixture-bundle-grant", subject, now.plusSeconds(45));
        var operation = new OperationBinding("fixture-bundle-op", "PORTAL", "PORTAL", now, now.plusSeconds(30),
                grant.value(), subject, key, SHA);
        return new VerifiedAuthority(actor, "gateway", new ServiceCall("app", action, key), grant, "v1",
                now, now.plusSeconds(10), "fixture-decision", operation);
    }
}
