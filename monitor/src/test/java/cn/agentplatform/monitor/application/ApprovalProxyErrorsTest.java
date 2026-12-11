package cn.agentplatform.monitor.application;

import static org.junit.jupiter.api.Assertions.*;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;
import org.springframework.web.client.RestClientResponseException;

class ApprovalProxyErrorsTest {
    private RestClientResponseException error(int status, String body) {
        return new RestClientResponseException("upstream", status, "", null,
                body.getBytes(StandardCharsets.UTF_8), StandardCharsets.UTF_8);
    }

    @Test void reportsKnownApprovalConflictsWithoutEchoingDependencyDetails() {
        var expired = EvaluationService.approvalConflict(error(409,
                "{\"code\":\"APPROVAL_EXPIRED\",\"message\":\"upstream-private\"}"));
        assertNotNull(expired);
        assertEquals(409, expired.status());
        assertEquals("APPROVAL_EXPIRED", expired.code());
        assertEquals("确认已过期，请重新发起申请", expired.getMessage());
        assertNull(EvaluationService.approvalConflict(error(409, "{\"code\":\"OTHER\"}")));
        assertNull(EvaluationService.approvalConflict(error(409, "unavailable")));
        assertNull(EvaluationService.approvalConflict(error(502, "{\"code\":\"APPROVAL_EXPIRED\"}")));
    }
}
