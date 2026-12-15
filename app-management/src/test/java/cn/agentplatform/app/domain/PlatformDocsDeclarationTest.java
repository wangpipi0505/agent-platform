package cn.agentplatform.app.domain;

import cn.agentplatform.common.Json;
import cn.agentplatform.common.PlatformException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static cn.agentplatform.app.domain.PlatformDocsFixtures.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class PlatformDocsDeclarationTest {
    private static final Map<String, Object> PLAN = Map.of(
            "routeProfileId", "doc-toolkit", "environment", ENVIRONMENT, "bindings", List.of());

    @Test
    void emitsStableV1DeclarationAndResolvesSixExactRoutesOnOneConnection() {
        var receipts = receipts();
        var declaration = generate(receipts);
        var reverse = Json.mapper().createArrayNode();
        for (int i = receipts.size() - 1; i >= 0; i--) reverse.add(receipts.get(i));
        assertThat(Json.canonical(generate(reverse))).isEqualTo(Json.canonical(declaration));
        assertThat(CapabilityPackage.parse(declaration).packageId()).isEqualTo("platform-docs");
        var selected = select(Json.tree(declaration));
        var bindings = resolve(selected, receipts);
        selected.requireCompleteMapping(bindings);
        assertThat(bindings).hasSize(6);
        for (int i = 0; i < receipts.size(); i++) {
            var operation = PlatformDocumentRoute.OPERATIONS.get(i);
            var reply = receipts.get(i);
            assertThat(bindings.get(i)).containsEntry("toolId", operation.id()).containsEntry("interfaceId", operation.id())
                    .containsEntry("skillCode", operation.skillCode()).containsEntry("version", reply.path("version").intValue())
                    .containsEntry("skillVersionId", reply.path("skillVersionId").intValue())
                    .containsEntry("sha256", reply.path("sha256").asText())
                    .containsEntry("documentConnection", Map.of("bindingId", "doc-toolkit", "bindingRev", 3,
                            "profileId", "doc-toolkit", "profileRev", 2, "environment", ENVIRONMENT));
        }
    }

    @Test
    void mixedPackagesOriginsAndOperationsCannotUseTheDocumentRoute() {
        var otherPackage = declarationTree();
        ((ObjectNode) otherPackage.get("metadata")).put("name", "ordinary-package");
        assertCode("CAPABILITY_ROUTE_BINDING_CONFLICT", () -> select(otherPackage));
        var otherOrigin = declarationTree();
        ((ObjectNode) otherOrigin.path("interfaces").get(4)).put("endpoint", "http://127.0.0.1:18088/v1/pdf/extract");
        assertCode("CAPABILITY_ROUTE_BINDING_CONFLICT", () -> select(otherOrigin));
        var otherMethod = declarationTree();
        ((ObjectNode) otherMethod.path("interfaces").get(4)).put("httpMethod", "GET");
        assertCode("CAPABILITY_ROUTE_BINDING_CONFLICT", () -> select(otherMethod));
        var omitted = declarationTree();
        ((ArrayNode) omitted.path("routeProfiles").get(0).path("tools")).remove(0);
        assertCode("CAPABILITY_ROUTE_BINDING_CONFLICT", () -> select(omitted));
    }

    @Test
    void draftOrDamagedReceiptsCannotProduceADeclaration() {
        var draft = receipts();
        ((ObjectNode) draft.get(0)).put("status", "DRAFT");
        assertCode("CAPABILITY_BINDING_CONFLICT", () -> generate(draft));
        var tampered = receipts();
        ((ObjectNode) tampered.get(0).path("definition")).put("endpoint", ORIGIN + "/some-other-operation");
        assertCode("CAPABILITY_BINDING_DIGEST_MISMATCH", () -> generate(tampered));
        var missing = receipts();
        missing.remove(5);
        assertCode("PLATFORM_DOCS_INPUT_INVALID", () -> generate(missing));
        var wrongConnection = receipts();
        ((ObjectNode) wrongConnection.get(0).at("/definition/bindingRefs/0")).put("bindingId", "another-service");
        rehash((ObjectNode) wrongConnection.get(0));
        assertCode("CAPABILITY_BINDING_CONFLICT", () -> generate(wrongConnection));
    }

    @Test
    void normalPublishResponseSupportsDeclarationWhileBindingStillRequiresRegistration() {
        var published = receipts();
        for (var value : published) {
            var reply = (ObjectNode) value;
            reply.remove("registered");
            var definition = (ObjectNode) reply.path("definition");
            definition.put("authRef", "");
            rehash(reply);
            definition.remove("authRef");
            definition.put("authConfigured", false);
        }
        var declaration = Json.tree(generate(published));
        assertThat(declaration.path("tools").size()).isEqualTo(6);
        assertCode("CAPABILITY_BINDING_CONFLICT", () -> resolve(select(declaration), published));

        ((ObjectNode) published.path(0).path("definition")).put("authConfigured", true);
        assertCode("CAPABILITY_BINDING_DIGEST_MISMATCH", () -> generate(published));
    }

    @Test
    void publishedPathGuardAndConnectionRevisionAreRecheckedAtResolution() {
        var data = receipts();
        var declaration = declarationTree();
        var changedGuard = (ObjectNode) data.get(0);
        ((ObjectNode) changedGuard.at("/definition/guard")).putArray("roles").add("APPROVER");
        rehash(changedGuard);
        refreshPin(declaration, changedGuard);
        assertCode("CAPABILITY_BINDING_CONFLICT", () -> resolve(select(declaration), data));

        var changedReadback = receipts();
        var wrongWrite = (ObjectNode) changedReadback.get(1);
        ((ObjectNode) wrongWrite.at("/definition/reconciliation")).put("endpoint", ORIGIN + "/wrong");
        rehash(wrongWrite);
        var declaredWrite = declarationTree();
        refreshPin(declaredWrite, wrongWrite);
        assertCode("CAPABILITY_BINDING_CONFLICT", () -> resolve(select(declaredWrite), changedReadback));

        var changedConnection = receipts();
        var verified = (ObjectNode) changedConnection.get(5);
        ((ObjectNode) verified.at("/definition/bindingRefs/0")).put("bindingRev", 4);
        rehash(verified);
        var mixedRevisions = declarationTree();
        refreshPin(mixedRevisions, verified);
        var mixed = select(mixedRevisions);
        var individuallyValid = resolve(mixed, changedConnection);
        assertCode("CAPABILITY_BINDING_CONFLICT", () -> mixed.requireCompleteMapping(individuallyValid));
    }

    private static Map<String, Object> generate(ArrayNode receipts) {
        return PlatformDocsDeclaration.generate(receipts, ENVIRONMENT, ORIGIN, "1.0.0", "test-build");
    }

    private static ObjectNode declarationTree() {
        return (ObjectNode) Json.tree(generate(receipts()));
    }

    private static CapabilityBinding select(JsonNode declaration) {
        return CapabilityBinding.select(CapabilityValues.object(Json.read(declaration.toString(), Map.class)), PLAN);
    }

    private static List<Map<String, Object>> resolve(CapabilityBinding selected, ArrayNode data) {
        var result = new ArrayList<Map<String, Object>>();
        for (int i = 0; i < selected.tools().size(); i++) {
            var tool = selected.tools().get(i);
            result.add(selected.mapping(tool, selected.reference(tool), Json.read(data.get(i).toString(), Map.class)));
        }
        return result;
    }

    private static void refreshPin(ObjectNode declaration, ObjectNode receipt) {
        for (var tool : declaration.path("tools")) {
            if (receipt.path("code").equals(tool.path("skillRef").path("code")))
                ((ObjectNode) tool.path("skillRef")).put("sha256", receipt.path("sha256").asText());
        }
    }

    private static void assertCode(String code, Runnable action) {
        assertThatThrownBy(action::run).isInstanceOfSatisfying(PlatformException.class,
                error -> assertThat(error.code()).isEqualTo(code));
    }
}
