package cn.agentplatform.common.authority;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import cn.agentplatform.common.PlatformException;
import java.util.Map;
import org.junit.jupiter.api.Test;

class DiagnosticImportBindingTest {
    private static final String SOURCE = "/admin/diagnostics/sources/test-source/imports";
    private static final String DIGEST = "a".repeat(64);
    private static final String IMPORT = "di_" + "b".repeat(32);

    @Test
    void onlyTheTwoExactDelegatesBindOnPortalRoutes() {
        var routes = new ServiceRoutePolicy();
        var upload = DiagnosticImportBinding.call(routes, "POST", SOURCE,
                Map.of("archiveSha256", new String[] {DIGEST}));
        assertEquals(new ServiceCall("monitor", "diagnostic.import.create",
                DiagnosticImportBinding.upload("test-source", DIGEST, false)), upload);
        var confirmed = DiagnosticImportBinding.call(routes, "POST", SOURCE,
                Map.of("archiveSha256", new String[] {DIGEST}, "confirmUnsigned", new String[] {"true"}));
        assertNotEquals(upload.resource(), confirmed.resource());
        assertEquals(new ServiceCall("monitor", "diagnostic.import.read",
                DiagnosticImportBinding.detail("test-source", IMPORT)),
                DiagnosticImportBinding.call(routes, "GET", SOURCE + "/" + IMPORT, Map.of()));
        assertEquals(new ServiceCall("monitor", "diagnostic.import.analyze",
                DiagnosticImportBinding.detail("test-source", IMPORT)),
                DiagnosticImportBinding.call(routes, "GET", SOURCE + "/" + IMPORT + "/analysis", Map.of()));
        assertNull(DiagnosticImportBinding.template("POST", SOURCE + "/" + IMPORT));
        assertNull(DiagnosticImportBinding.template("GET", SOURCE + "/encoded%2Fpath"));
        assertNull(DiagnosticImportBinding.template("GET", SOURCE + "/" + IMPORT + "/export"));
    }

    @Test
    void rejectsAmbiguousParametersBeforeDelegating() {
        var routes = new ServiceRoutePolicy();
        assertThrows(PlatformException.class, () -> DiagnosticImportBinding.call(routes, "POST", SOURCE,
                Map.of("archiveSha256", new String[] {DIGEST, DIGEST})));
        assertThrows(PlatformException.class, () -> DiagnosticImportBinding.call(routes, "POST", SOURCE,
                Map.of("archiveSha256", new String[] {DIGEST}, "confirmUnsigned", new String[] {"TRUE"})));
        assertThrows(PlatformException.class, () -> DiagnosticImportBinding.call(routes, "GET", SOURCE + "/" + IMPORT,
                Map.of("tenantId", new String[] {"other"})));
        assertThrows(PlatformException.class, () -> DiagnosticImportBinding.upload("test-source", "0", false));
    }
}
