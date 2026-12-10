package cn.agentplatform.skill.application;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import cn.agentplatform.common.*;

import org.junit.jupiter.api.*;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;

import java.util.*;

class OpenApiImportsTest {
    SkillCatalog catalog = mock(SkillCatalog.class);
    OpenApiImports imports = new OpenApiImports(catalog);

    @BeforeEach
    void actor() {
        var jwt =
                Jwt.withTokenValue("verified-test")
                        .header("alg", "HS256")
                        .subject("editor")
                        .claim("tenant_id", "openapi-tests")
                        .claim("roles", List.of("EDITOR"))
                        .build();
        SecurityContextHolder.getContext().setAuthentication(new JwtAuthenticationToken(jwt));
    }

    @AfterEach
    void clear() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void fixedApiKeyHeaderRequiresAnAdminReferenceAndSurvivesDraftCreation() {
        var doc = document() + """
                security: [{keyAuth: []}]
                components:
                  securitySchemes:
                    keyAuth: {type: apiKey, in: header, name: x-api-key}
                """;
        var op = Json.tree(imports.preview(Map.of("document", doc))).path("operations").get(0);
        assertTrue(op.path("supported").asBoolean());
        assertTrue(op.path("requiresAuth").asBoolean());
        assertEquals("API_KEY", op.path("authScheme").asText());
        var body = request(doc);
        assertEquals("OPENAPI_AUTH_REQUIRED",
                assertThrows(PlatformException.class, () -> imports.create(body)).code());
        var manual = ((Map<String, Map<String, Object>>) body.get("overrides")).get("readItem");
        manual.put("authRef", "vault:test");
        manual.put("authScheme", "BEARER");
        assertEquals(403, assertThrows(PlatformException.class, () -> imports.create(body)).status());
        verifyNoInteractions(catalog);
        var admin = Jwt.withTokenValue("verified-test").header("alg", "HS256").subject("admin")
                .claim("tenant_id", "openapi-tests").claim("roles", List.of("ADMIN")).build();
        SecurityContextHolder.getContext().setAuthentication(new JwtAuthenticationToken(admin));
        try (var vault = mockStatic(SecretVault.class)) {
            when(catalog.create(anyMap())).thenAnswer(call -> call.getArgument(0));
            var draft = Json.tree(imports.create(body)).path("drafts").get(0);
            vault.verify(() -> SecretVault.resolve("vault:test"));
            assertEquals("API_KEY", draft.path("authScheme").asText());
            assertEquals("vault:test", draft.path("authRef").asText());
        }
        for (String bad : List.of(doc.replace("in: header", "in: query"),
                doc.replace("x-api-key", "Authorization"), doc.replace("keyAuth: []", "keyAuth: [read]"))) {
            var invalid = Json.tree(imports.preview(Map.of("document", bad))).path("operations").get(0);
            assertFalse(invalid.path("supported").asBoolean());
        }
        var bearer = doc.replace("type: apiKey, in: header, name: x-api-key", "type: http, scheme: bearer");
        assertEquals("BEARER", Json.tree(imports.preview(Map.of("document", bearer)))
                .path("operations").get(0).path("authScheme").asText());
    }

    @Test
    void rejectsExternalReferenceBeforeAnyResolverCanReadNetworkOrFile() {
        var failure =
                assertThrows(
                        PlatformException.class,
                        () ->
                                imports.preview(
                                        Map.of(
                                                "document",
                                                document()
                                                        .replace(
                                                                "type: string",
                                                                "$ref: 'file:///never-read'"))));
        assertEquals("OPENAPI_EXTERNAL_REF", failure.code());
        verifyNoInteractions(catalog);
    }

    @Test
    void previewsYamlPathQueryAndJsonSchemasWithoutTrustingDocumentExtensions() {
        var preview = imports.preview(Map.of("document", document()));
        assertEquals(Digest.sha256(document()), preview.get("documentSha256"));
        var operations = (List<Map<String, Object>>) preview.get("operations");
        assertEquals(1, operations.size());
        var operation = operations.getFirst();
        assertEquals("readItem", operation.get("operationId"));
        assertEquals(true, operation.get("supported"));
        assertEquals(List.of("id"), SkillCatalog.object(operation.get("httpMapping")).get("path"));
        assertFalse(Json.write(operation).contains("vault:from-document"));
    }

    @Test
    void unsupportedBodyMediaAndSecurityCombinationsAreDiagnosticAndCannotSave() {
        var doc =
                document()
                        .replace("get:", "post:")
                        .replace(
                                "      responses:",
                                "      security:\n"
                                        + "        - first: []\n"
                                        + "          second: []\n"
                                        + "      requestBody:\n"
                                        + "        content:\n"
                                        + "          text/plain:\n"
                                        + "            schema: {type: string}\n"
                                        + "      responses:");
        var op =
                ((List<Map<String, Object>>)
                                imports.preview(Map.of("document", doc)).get("operations"))
                        .getFirst();
        assertEquals(false, op.get("supported"));
        assertFalse(((List<?>) op.get("diagnostics")).isEmpty());
        assertThrows(PlatformException.class, () -> imports.create(request(doc)));
        verifyNoInteractions(catalog);
    }

    @Test
    void convertsSelectedOperationAndExplicitSixDimensionsIntoEditableDraft() {
        when(catalog.create(anyMap()))
                .thenAnswer(
                        invocation -> {
                            var result =
                                    new LinkedHashMap<String, Object>(invocation.getArgument(0));
                            result.put("status", "DRAFT");
                            return result;
                        });
        var response = imports.create(request(document()));
        var draft = ((List<Map<String, Object>>) response.get("drafts")).getFirst();
        assertEquals("DRAFT", draft.get("status"));
        assertEquals("https://example.test/api/items/{id}", draft.get("endpoint"));
        assertEquals("GET", draft.get("httpMethod"));
        assertEquals("HTTP", draft.get("type"));
        assertEquals("readItem", SkillCatalog.object(draft.get("importSource")).get("operationId"));
        assertEquals(
                Digest.sha256(document()),
                SkillCatalog.object(draft.get("importSource")).get("documentSha256"));
        assertEquals("", draft.get("authRef"));
        assertEquals(List.of("READER"), SkillCatalog.object(draft.get("guard")).get("roles"));
        verify(catalog).create(anyMap());
        verifyNoMoreInteractions(catalog);
    }

    @Test
    void requiresExplicitAccessAndFailureSemanticsRatherThanDocumentDefaults() {
        var request = request(document());
        var overrides = SkillCatalog.object(request.get("overrides"));
        var manual = SkillCatalog.object(overrides.get("readItem"));
        manual.remove("guard");
        assertThrows(PlatformException.class, () -> imports.create(request));
        verifyNoInteractions(catalog);
    }

    @Test
    void boundsDocumentAndRejectsDuplicateOperationIdsAndRecursiveSchemas() {
        assertThrows(
                PlatformException.class,
                () -> imports.preview(Map.of("document", " ".repeat(1_048_577))));
        var duplicated =
                document()
                        .replace(
                                "paths:",
                                "paths:\n"
                                        + "  /other:\n"
                                        + "    get:\n"
                                        + "      operationId: readItem\n"
                                        + "      responses: {'200': {description: ok, content:"
                                        + " {application/json: {schema: {type: object}}}}}");
        assertThrows(
                PlatformException.class, () -> imports.preview(Map.of("document", duplicated)));
        var recursive =
                document()
                        + "\n"
                        + "components:\n"
                        + "  schemas:\n"
                        + "    Recursive:\n"
                        + "      type: object\n"
                        + "      properties:\n"
                        + "        child: {$ref: '#/components/schemas/Recursive'}\n";
        recursive =
                recursive.replace(
                        "schema: {type: object}",
                        "schema: {$ref: '#/components/schemas/Recursive'}");
        var op =
                ((List<Map<String, Object>>)
                                imports.preview(Map.of("document", recursive)).get("operations"))
                        .getFirst();
        assertEquals(false, op.get("supported"));
    }

    @Test
    void rejectsNonEditorAndRejectsUnconfiguredAuthReferenceFromExplicitAdminInput() {
        var jwt =
                Jwt.withTokenValue("verified-test")
                        .header("alg", "HS256")
                        .subject("viewer")
                        .claim("tenant_id", "openapi-tests")
                        .claim("roles", List.of("VIEWER"))
                        .build();
        SecurityContextHolder.getContext().setAuthentication(new JwtAuthenticationToken(jwt));
        assertEquals(
                403,
                assertThrows(
                                PlatformException.class,
                                () -> imports.preview(Map.of("document", document())))
                        .status());
        jwt =
                Jwt.withTokenValue("verified-test")
                        .header("alg", "HS256")
                        .subject("admin")
                        .claim("tenant_id", "openapi-tests")
                        .claim("roles", List.of("ADMIN"))
                        .build();
        SecurityContextHolder.getContext().setAuthentication(new JwtAuthenticationToken(jwt));
        var request = request(document());
        SkillCatalog.object(SkillCatalog.object(request.get("overrides")).get("readItem"))
                .put("authRef", "vault:not-a-valid-ref");
        assertEquals(
                "OPENAPI_AUTH_REF",
                assertThrows(PlatformException.class, () -> imports.create(request)).code());
        verifyNoInteractions(catalog);
    }

    @Test
    void rejectsJsonDuplicateKeysYamlAliasesAndTrailingDocuments() {
        for (String doc :
                List.of(
                        "{\"openapi\":\"3.0.3\",\"openapi\":\"3.0.3\"}",
                        document() + "\n---\nfoo: bar\n",
                        document() + "\nmalicious: &a [1,2]\nexpanded: [*a,*a]\n"))
            assertThrows(PlatformException.class, () -> imports.preview(Map.of("document", doc)));
    }

    @Test
    void expandsLocalSchemaReferencesAndConvertsRequiredJsonBody() {
        var doc =
                document()
                                .replace("get:", "post:")
                                .replace(
                                        "      responses:",
                                        "      requestBody:\n"
                                                + "        required: true\n"
                                                + "        content:\n"
                                                + "          application/json:\n"
                                                + "            schema: {$ref:"
                                                + " '#/components/schemas/Body'}\n"
                                                + "      responses:")
                        + "\n"
                        + "components:\n"
                        + "  schemas:\n"
                        + "    Body:\n"
                        + "      type: object\n"
                        + "      required: [name]\n"
                        + "      properties:\n"
                        + "        name: {type: string}\n";
        var op =
                ((List<Map<String, Object>>)
                                imports.preview(Map.of("document", doc)).get("operations"))
                        .getFirst();
        assertEquals(true, op.get("supported"));
        assertEquals("body", SkillCatalog.object(op.get("httpMapping")).get("body"));
        var props =
                SkillCatalog.object(SkillCatalog.object(op.get("inputSchema")).get("properties"));
        assertEquals(List.of("name"), SkillCatalog.object(props.get("body")).get("required"));
    }

    @Test
    void convertsOpenApiNullableIntoTheCanonicalUnionInsteadOfRejectingIt() {
        // OpenAPI 3.0 的 nullable 是方言输入写法，不是契约形状：导入只负责把它变成 [T,"null"]，
        // 归一与落库形状由技能侧统一入口决定，避免导入器里再写一份可空语义。
        var doc = document().replace("schema: {type: object}", "schema: {type: string, nullable: true}");
        var op =
                ((List<Map<String, Object>>)
                                imports.preview(Map.of("document", doc)).get("operations"))
                        .getFirst();
        assertEquals(true, op.get("supported"));
        var output = SkillCatalog.object(op.get("outputSchema"));
        assertEquals(List.of("string", "null"), output.get("type"));
        assertFalse(output.containsKey("nullable"), "nullable 必须在归一后被 type 联合取代");
    }

    @Test
    void givesDiagnosticsForUnsupportedSchemaAndSecurity() {
        for (String doc :
                List.of(
                        document()
                                .replace(
                                        "schema: {type: object}",
                                        "schema: {oneOf: [{type: string}, {type: number}]}"),
                        document()
                                        .replace(
                                                "      responses:",
                                                "      security:\n"
                                                        + "        - keyAuth: []\n"
                                                        + "      responses:")
                                + "\n"
                                + "components:\n"
                                + "  securitySchemes:\n"
                                + "    keyAuth: {type: apiKey, in: header, name: X-Key}\n")) {
            var op =
                    ((List<Map<String, Object>>)
                                    imports.preview(Map.of("document", doc)).get("operations"))
                            .getFirst();
            assertEquals(false, op.get("supported"));
            assertFalse(((List<?>) op.get("diagnostics")).isEmpty());
        }
    }

    static Map<String, Object> request(String doc) {
        var manual = new LinkedHashMap<String, Object>();
        manual.put("code", "read_item");
        manual.put("name", "读条目");
        manual.put("description", "按条目ID读取公开详情；不用于修改。示例：id=42。");
        manual.put(
                "execution",
                Map.of(
                        "readonly",
                        true,
                        "sideEffect",
                        false,
                        "idempotent",
                        true,
                        "cancellable",
                        false));
        manual.put("guard", Map.of("roles", List.of("READER"), "attributes", Map.of()));
        manual.put("errorSemantics", List.of(Map.of("code", "PARAM_ERROR", "retryable", false)));
        // R04/R01附录I：示例按唯一目标方言构造（summaryTemplate仅是前端表单字段）。
        manual.put(
                "returnSpec",
                Map.of(
                        "modelSummary",
                        Map.of("mode", "TEMPLATE", "tpl", "已查询条目"),
                        "structuredPath",
                        "$",
                        "fileRefPaths",
                        List.of()));
        return new LinkedHashMap<>(
                Map.of(
                        "document",
                        doc,
                        "includeOps",
                        List.of("readItem"),
                        "defaults",
                        Map.of("baseUrl", "https://example.test/api"),
                        "overrides",
                        new LinkedHashMap<>(Map.of("readItem", manual))));
    }

    static String document() {
        return """
        openapi: 3.0.3
        info: {title: Items, version: '1'}
        x-authRef: vault:from-document
        x-roles: [ADMIN]
        paths:
          /items/{id}:
            get:
              operationId: readItem
              parameters:
                - name: id
                  in: path
                  required: true
                  schema: {type: string}
                - name: verbose
                  in: query
                  schema: {type: boolean}
              responses:
                '200':
                  description: ok
                  content:
                    application/json:
                      schema: {type: object}
        """;
    }
}
