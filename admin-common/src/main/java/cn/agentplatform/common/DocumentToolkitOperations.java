package cn.agentplatform.common;

import java.util.List;

/** Fixed document-toolkit HTTP operations shared by the package, issuer and invocation adapter. */
public final class DocumentToolkitOperations {
    private static final String DOCX = "application/vnd.openxmlformats-officedocument.wordprocessingml.document";
    private static final String XLSX = "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet";
    private static final String PPTX = "application/vnd.openxmlformats-officedocument.presentationml.presentation";
    public static final List<Operation> ALL = List.of(
            new Operation("doc_docx_read", "/v1/docx/read", "docx.read", false, 30_000, DOCX, ".docx"),
            new Operation("doc_docx_write", "/v1/docx/write", "docx.write", true, 60_000, DOCX, ".docx"),
            new Operation("doc_xlsx_read", "/v1/xlsx/read", "xlsx.read", false, 30_000, XLSX, ".xlsx"),
            new Operation("doc_xlsx_write", "/v1/xlsx/write", "xlsx.write", true, 60_000, XLSX, ".xlsx"),
            new Operation("doc_pdf_extract", "/v1/pdf/extract", "pdf.extract", false, 60_000, "application/pdf", ".pdf"),
            new Operation("doc_pptx_read", "/v1/pptx/read", "pptx.read", false, 30_000, PPTX, ".pptx"));

    private DocumentToolkitOperations() {}

    public record Operation(String skillCode, String path, String connectionOperation, boolean writes, int timeoutMs,
                            String contentType, String extension) {
        public String id() {
            return skillCode.replace('_', '-');
        }

        public String action() {
            return "doc-toolkit." + connectionOperation;
        }

        public boolean docx() {
            return connectionOperation.startsWith("docx.");
        }
    }

    public static Operation forSkill(Object code) {
        return ALL.stream().filter(operation -> operation.skillCode().equals(code)).findFirst().orElse(null);
    }

    public static Operation forAction(String action) {
        return ALL.stream().filter(operation -> operation.action().equals(action)).findFirst().orElse(null);
    }

    public static boolean writes(Object code) {
        var operation = forSkill(code);
        return operation != null && operation.writes();
    }
}
