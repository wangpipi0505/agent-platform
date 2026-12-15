package cn.agentplatform.common.authority;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class DocumentToolkitInvocationTest {
    private static final String SHA = "1".repeat(64);
    private static final ResourceBinding APP = new ResourceBinding("app-version", "documents@1", SHA);
    private static final SubjectKey OWNER = new SubjectKey("tenant", "owner");
    private static final DocumentToolkitInvocation WRITE = new DocumentToolkitInvocation(
            "r_" + "a".repeat(32), 1, 2, DocumentToolkitInvocation.DOCX_WRITE, "sha256:" + SHA, SHA, 100);

    @Test
    void keepsOneOriginalReceiptForTheSameFrozenCallAndChangesAcrossOwners() {
        assertThat(WRITE.requestId(OWNER, APP)).matches("docx_[0-9a-f]{64}");
        assertThat(WRITE.requestId(OWNER, APP)).isEqualTo(WRITE.requestId(OWNER, APP))
                .isNotEqualTo(WRITE.requestId(new SubjectKey("tenant", "other"), APP))
                .isNotEqualTo(WRITE.requestId(OWNER, new ResourceBinding("app-version", "documents@2", SHA)));
        assertThat(DocumentToolkitInvocation.from(WRITE.request()).claims(OWNER, APP))
                .isEqualTo(WRITE.claims(OWNER, APP));
    }

    @Test
    void preventsReceiptParentsAndOtherToolsFromObtainingBusinessPost() {
        assertThat(WRITE.permits("skill.execute", DocumentToolkitInvocation.WRITE, 101)).isTrue();
        assertThat(WRITE.permits("skill.execute", DocumentToolkitInvocation.FETCH, 101)).isTrue();
        assertThat(WRITE.permits("skill.fact.read", DocumentToolkitInvocation.WRITE, 101)).isFalse();
        assertThat(WRITE.permits("skill.fact.read", DocumentToolkitInvocation.RECEIPT, 101)).isTrue();
        assertThat(WRITE.permits("skill.fact.read", DocumentToolkitInvocation.FETCH, 100 + 86400)).isFalse();
        assertThat(WRITE.permits("skill.execute", DocumentToolkitInvocation.READ, 101)).isFalse();
        assertThatThrownBy(() -> new DocumentToolkitInvocation("r_" + "b".repeat(32),
                1, 2, "unrelated", "sha256:" + SHA, SHA, 100)).isInstanceOf(IllegalArgumentException.class);
    }
}
