package cn.agentplatform.app.application;

import cn.agentplatform.app.domain.CapabilityPackage;
import cn.agentplatform.app.domain.PlatformDocsDeclaration;
import cn.agentplatform.app.infra.CapabilityPackageRepository;
import cn.agentplatform.app.infra.CapabilitySkillClient;
import cn.agentplatform.common.Actor;
import cn.agentplatform.common.Json;
import cn.agentplatform.common.PlatformException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.security.core.context.SecurityContextHolder;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static cn.agentplatform.app.domain.PlatformDocsFixtures.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class PlatformDocsBindingServiceTest {
    private static final String TENANT = "document-intake";
    private static final Map<String, Object> PLAN = Map.of(
            "environment", ENVIRONMENT, "routeProfileId", "doc-toolkit", "bindings", List.of());
    private final CapabilityPackageRepository packages = mock(CapabilityPackageRepository.class);
    private final CapabilitySkillClient skills = mock(CapabilitySkillClient.class);
    private final ApprovedConnections connections = mock(ApprovedConnections.class);
    private final CapabilityPackageBindingService service = new CapabilityPackageBindingService(packages, skills);
    private final List<String> resolvedGrantees = new ArrayList<>();
    private boolean revokeWrite;

    @BeforeEach
    void fixture() {
        CapabilityPackageImportTest.actor(TENANT, "EDITOR");
        service.approvedConnections(connections);
        var input = receipts();
        var declaration = PlatformDocsDeclaration.generate(input, ENVIRONMENT, ORIGIN, "1.0.0", "declared-test");
        var parsed = CapabilityPackage.parse(declaration);
        var replies = new LinkedHashMap<String, Map<String, Object>>();
        input.forEach(receipt -> replies.put(receipt.path("code").asText(),
                Json.read(receipt.toString(), Map.class)));
        when(packages.bindingSource(71L, TENANT)).thenReturn(Map.of("sha256", parsed.sha256(),
                "bindingStatus", "PENDING", "declaration", Json.read(parsed.declarationJson(), Map.class)));
        when(skills.version(anyString(), eq(2), any(Actor.class), anyLong()))
                .thenAnswer(invocation -> replies.get(invocation.getArgument(0, String.class)));
        when(connections.resolve(eq("doc-toolkit"), eq(2), eq(ENVIRONMENT), eq("doc-toolkit"), eq(3), anyString()))
                .thenAnswer(invocation -> facts(invocation.getArgument(5, String.class)));
        when(packages.resolveBinding(eq(71L), any(Actor.class), eq(parsed.sha256()), anyString(), anyMap()))
                .thenAnswer(invocation -> invocation.getArgument(4));
    }

    @AfterEach
    void clear() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void completesSixExactLookupsAndLocalApprovalChecksBeforeOneFreeze() {
        var stored = service.resolve(71L, PLAN);
        var bindings = AppService.objects(stored.get("bindings"));
        assertThat(bindings).hasSize(6);
        assertThat(resolvedGrantees).containsExactly("skill.doc_docx_read", "skill.doc_docx_write", "skill.doc_xlsx_read",
                "skill.doc_xlsx_write", "skill.doc_pdf_extract", "skill.doc_pptx_read");
        assertThat(bindings.get(1)).containsEntry("documentOperation", "docx.write").containsEntry("documentUse", "write");
        verify(skills, times(6)).version(anyString(), eq(2), any(Actor.class), anyLong());
        verify(packages).resolveBinding(eq(71L), any(Actor.class), anyString(), anyString(), anyMap());
    }

    @Test
    void revokedWriteStopsResolutionWithoutPersistingAPartialMapping() {
        revokeWrite = true;
        assertThatThrownBy(() -> service.resolve(71L, PLAN)).isInstanceOfSatisfying(PlatformException.class,
                error -> assertThat(error.code()).isEqualTo("CAPABILITY_BINDING_CONFLICT"));
        assertThat(resolvedGrantees).containsExactly("skill.doc_docx_read", "skill.doc_docx_write");
        verify(packages, never()).resolveBinding(anyLong(), any(Actor.class), anyString(), anyString(), anyMap());
    }

    private Map<String, Object> facts(String grantee) {
        resolvedGrantees.add(grantee);
        return Map.of("protocol", "HTTP_SYNC", "authKind", "NONE",
                "bindings", List.of(Map.of("baseEndpoint", ORIGIN)),
                "operationAllowlist", List.of("docx.read", "docx.write", "xlsx.read", "xlsx.write", "pdf.extract", "pptx.read"),
                "allowedUses", List.of("read", "write"),
                "grantedUses", revokeWrite && "skill.doc_docx_write".equals(grantee)
                        ? List.of("read") : List.of("read", "write"));
    }
}
