package cn.agentplatform.bundle;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;

class PortableDocumentToolTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String CODE = "doc_docx_write";
    private static final String ORIGIN = "https://customer-tool.example.invalid";
    private static final JsonNode REFERENCE = JSON.createObjectNode().put("skillVersionId", 7).put("sha256", "e".repeat(64));

    @Test
    void freezesOnlyTheUploadMappingSameOriginReceiptAndExactRegistryPin() throws Exception {
        var source = platformDefinition();
        var portable = PortableDocumentTool.freeze(CODE, source, REFERENCE);
        PortableDocumentTool.validate(CODE, portable, REFERENCE);
        assertEquals("tools.doc_docx_write", portable.path("endpointRef").textValue());
        assertEquals("DOC_TOOLKIT_OFFLINE", portable.path("authScheme").textValue());
        assertEquals(REFERENCE, portable.path("documentSource"));
        assertEquals(source.path("httpMapping"), portable.path("httpMapping"));
        assertEquals("/v1/receipts/{idempotencyKey}", portable.path("reconciliation").path("endpoint").textValue());
        assertEquals("/v1/files/{value}/download", portable.at("/returnSpec/artifactSources/$.outputFileId/retrieve/url").textValue());
        assertFalse(portable.toString().contains(ORIGIN));
        assertFalse(portable.has("bindingRefs"));
        assertFalse(portable.has("authRef"));

        var anotherPin = JSON.createObjectNode().put("skillVersionId", 8).put("sha256", "e".repeat(64));
        assertThrows(BundleRejectedException.class, () -> PortableDocumentTool.validate(CODE, portable, anotherPin));
        portable.put("authRef", "inadmissible-deployment-secret");
        assertThrows(BundleRejectedException.class, () -> PortableDocumentTool.validate(CODE, portable, REFERENCE));
    }

    @Test
    void rejectsExternalFetchesUnapprovedUploadsAndWritesWithoutHostIntent() throws Exception {
        var external = platformDefinition();
        ((ObjectNode) external.at("/returnSpec/artifactSources/$.outputFileId/retrieve"))
                .put("url", "https://other.example.invalid/v1/files/{value}/download");
        assertThrows(BundleRejectedException.class, () -> PortableDocumentTool.freeze(CODE, external, REFERENCE));

        var widened = platformDefinition();
        ((ObjectNode) widened.at("/httpMapping/multipart/files/0")).put("from", "localPath");
        assertThrows(BundleRejectedException.class, () -> PortableDocumentTool.freeze(CODE, widened, REFERENCE));

        var missingIntent = platformDefinition();
        ((ObjectNode) missingIntent.path("execution")).remove("approval");
        assertThrows(BundleRejectedException.class, () -> PortableDocumentTool.freeze(CODE, missingIntent, REFERENCE));
    }

    private static ObjectNode platformDefinition() throws Exception {
        return (ObjectNode) JSON.readTree("""
                {"type":"HTTP","invocationKind":"SYNC","httpMethod":"POST","endpoint":"%s/v1/docx/write",
                 "authScheme":"NONE","riskLevel":"CONFIRM_REQUIRED","timeoutMs":60000,"guard":{},
                 "inputSchema":{"type":"object","properties":{"params":{"type":"string"},"templateArtifactId":{"type":"string"},
                   "intentId":{"type":"string"}},"required":["params","intentId"]},"outputSchema":{"type":"object"},
                 "execution":{"readonly":false,"sideEffect":true,"idempotent":false,"confirmRoles":["APPROVER"],
                   "approval":{"mode":"SINGLE_STEP","businessIntentInput":"intentId"}},
                 "bindingRefs":[{"profileId":"doc-toolkit","bindingId":"doc-toolkit","profileRev":1,"bindingRev":1,
                   "environment":"local","operation":"docx.write"}],
                 "httpMapping":{"multipart":{"fields":[{"name":"params","from":"params"}],"files":[{"name":"file",
                   "from":"templateArtifactId","filename":"document.docx","required":false,"maxBytes":16777216,
                   "allowedContentTypes":["%s"]}]}},
                 "returnSpec":{"fileRefPaths":["$.outputFileId"],"artifactSources":{"$.outputFileId":{"contentType":"%s",
                   "retrieve":{"url":"%s/v1/files/{value}/download","method":"GET","authScheme":"NONE"}}}},
                 "reconciliation":{"endpoint":"%s/v1/receipts/{idempotencyKey}","idempotencyKeyPath":"$.requestId",
                   "donePath":"$.state","doneValue":"SUCCEEDED","notAppliedValue":"NOT_APPLIED","resultPath":"$.result"}}
                """.formatted(ORIGIN, PortableDocumentTool.MIME, PortableDocumentTool.MIME, ORIGIN, ORIGIN));
    }
}
