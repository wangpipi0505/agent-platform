package cn.agentplatform.app.application;

import cn.agentplatform.app.domain.AppDigest;
import cn.agentplatform.bundle.PortableDocumentTool;
import cn.agentplatform.common.Digest;
import cn.agentplatform.common.Json;
import cn.agentplatform.common.PlatformException;
import cn.agentplatform.execution.FrozenFlowExecution;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.net.URI;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/** Projects a checked publication into portable files before a signer or downstream adapter can be used. */
final class FrozenBundleSource {
    private static final Set<String> PORTABLE_CONFIG = Set.of("guard", "inputs", "output", "skillRefs", "sampling",
            "params", "context", "timeout", "budgets", "maxOutputTokens", "requiredLabels");
    private static final Set<String> PROJECTED_CONFIG = Set.of("modelBinding", "systemPrompt", "promptSource", "promptRefs", "bindingRefs");
    private static final Set<String> TOOL_FIELDS = Set.of("type", "invocationKind", "httpMethod", "description",
            "inputSchema", "outputSchema", "guard", "execution", "httpMapping", "returnSpec", "errorSemantics",
            "reconciliation", "timeoutMs", "outputMaxBytes", "riskLevel");
    private static final Set<String> CREDENTIAL_FIELDS = Set.of("authorization", "cookie", "setcookie", "apikey",
            "password", "clientsecret", "accesstoken", "refreshtoken", "privatekey", "credentialvalue", "authref");
    private static final Set<String> FLOW_GRAPH_FIELDS = Set.of("definitionVersion", "trigger", "entry", "inputs",
            "outputs", "nodes", "edges", "joins", "executionRules");
    private static final Set<String> FLOW_NODE_FIELDS = Set.of("id", "type", "name", "args", "output", "expression",
            "branches", "errorPolicy", "skillRef", "modelSlot", "promptRef", "modelBinding", "modelOverride");
    private static final Set<String> FLOW_DEPENDENCIES = Set.of("skillRefs", "modelRefs", "frozenPrompts");
    private static final Set<String> FLOW_SKILL_FIELDS = Set.of("code", "version", "skillVersionId", "sha256", "enabled",
            "usage", "guard");

    record Selection(String tenant, String appCode, int versionNo, String candidateSha256, String profile) {
        Selection {
            if (tenant == null || tenant.isBlank() || appCode == null || !appCode.matches("[A-Za-z][A-Za-z0-9_-]{0,63}")
                    || versionNo < 1 || !sha256(candidateSha256)
                    || !("lite".equals(profile) || "full".equals(profile))) {
                throw new PlatformException(400, "BUNDLE_SELECTION_INVALID", "离线导出需要精确发布版本、摘要和目标档位");
            }
        }
    }

    record Materials(ObjectNode manifest, Map<String, JsonNode> files) {}

    private record FlowSkills(ArrayNode declarations, Map<String, JsonNode> pins) {}

    private FrozenBundleSource() {}

    static JsonNode requireVersion(Selection selected, ObjectNode snapshot, JsonNode receipt) {
        var candidate = new LinkedHashMap<>(AppService.object(Json.mapper().convertValue(snapshot, Map.class)));
        candidate.put("code", selected.appCode());
        String semantic = AppDigest.semantic(AppService.candidate(candidate));
        String receiptNo = text(receipt, "requestNo");
        JsonNode frozenRevision = snapshot.path("draftRev");
        // JDBC bigint and a parsed JSON revision can have different numeric node types.
        JsonNode committedRevision = receipt.path("draftRev");
        if (!identifies(snapshot, selected) || !identifies(receipt, selected) || !"COMMITTED".equals(text(receipt, "status"))
                || receiptNo.isBlank() || receiptNo.length() > 128 || !positive(frozenRevision) || !positive(committedRevision)
                || frozenRevision.longValue() != committedRevision.longValue()
                || !selected.candidateSha256().equals(AppService.sha(candidate))) {
            throw rejected("BUNDLE_SOURCE_VERSION", "发布收据与冻结应用版本不一致");
        }
        JsonNode proof = snapshot.path("publicationEvidence");
        if (!(proof instanceof ObjectNode evidence)) {
            throw rejected("BUNDLE_SOURCE_EVALUATION", "冻结版本缺少评测证据");
        }
        var unsigned = evidence.deepCopy();
        var digest = unsigned.remove("evidenceSha256");
        if (!selected.tenant().equals(text(proof, "tenantId")) || !selected.appCode().equals(text(proof, "appCode"))
                || !selected.candidateSha256().equals(text(proof, "candidateSha256"))
                || !semantic.equals(text(proof, "candidateSemanticDigest"))
                || !same(proof, snapshot, "draftRev") || !"ACCEPTED".equals(text(proof, "status"))
                || !proof.path("qualityAccepted").asBoolean(false) || !sha256(text(proof, "datasetSha256"))
                || text(proof, "datasetVersion").isBlank()
                || !text(proof, "evalReportId").matches("er_[a-f0-9-]{36}")
                || digest == null || !hash(unsigned).equals(digest.asText())) {
            throw rejected("BUNDLE_SOURCE_EVALUATION", "冻结版本的接受评测证据缺失或漂移");
        }
        var confirmation = snapshot.path("evaluationEnvironmentConfirmation");
        boolean confirmedDemo = "DEMO".equals(text(proof, "environment"))
                && "NON_PRODUCTION".equals(text(snapshot, "publicationTarget"))
                && confirmation.path("confirmed").asBoolean(false)
                && same(confirmation, proof, "evalReportId") && same(confirmation, proof, "evidenceSha256");
        if (!"REAL".equals(text(proof, "environment")) && !confirmedDemo) {
            throw rejected("BUNDLE_SOURCE_ENVIRONMENT", "发布来源的评测环境缺少可核验的确认记录");
        }
        return proof;
    }

    static Materials prepare(Selection selected, ObjectNode snapshot, JsonNode receipt, JsonNode report,
                             JsonNode dataset, Map<String, JsonNode> skills, Set<String> platformOrigins) {
        var proof = requireVersion(selected, snapshot, receipt);
        requireEvaluation(proof, report, dataset);
        var config = snapshot.path("config");
        var graph = snapshot.path("definition");
        var deps = snapshot.path("dependencyVersions");
        boolean flow = "FLOW".equals(text(snapshot, "type"));
        boolean builtin = config.has(AppBuiltinSkills.REFS);
        if ((!flow && !"CHAT".equals(text(snapshot, "type"))) || !graph.isObject()
                || (!flow && !graph.isEmpty()) || !config.isObject()
                || config.properties().stream().anyMatch(field ->
                        !PORTABLE_CONFIG.contains(field.getKey()) && !PROJECTED_CONFIG.contains(field.getKey())
                                && !(builtin && Set.of(AppBuiltinSkills.REFS, AppBuiltinSkills.ORIGINS).contains(field.getKey())))) {
            throw rejected("BUNDLE_DEFINITION_UNSUPPORTED", "当前导出适配器不支持此应用定义或平台专属配置");
        }
        var flowTypes = flow ? requireFlow(graph, deps) : Set.<String>of();

        var manifest = Json.object().put("schemaVersion", 1).put("appCode", selected.appCode())
                .put("appName", text(snapshot, "name"));
        manifest.putObject("source").put("versionNo", selected.versionNo())
                .put("candidateSha256", selected.candidateSha256())
                .put("semanticDigest", text(proof, "candidateSemanticDigest"))
                .put("publishRequestNo", text(receipt, "requestNo"));
        var caps = manifest.putObject("runtime").put("profile", selected.profile())
                .put("minVersion", "1.0.0").put("maxVersion", "1.x")
                .putArray("requiredCapabilities").add("chat").add("model.byo");
        if (flow) {
            caps.add("flow.execute");
            if ("TASK".equals(text(graph, "trigger"))) caps.add("task");
            if (flowTypes.contains("AGENT")) caps.add("flow.subagents");
            if (flowTypes.contains("RETRIEVE")) caps.add("memory.local-read");
        }
        var policy = manifest.putObject("runtimePolicy").put("planMode", "confirm");
        policy.putObject("session").put("ttlHours", 24).put("maxConcurrent", 20);
        var diagnostics = manifest.putObject("diagnostics").put("retentionDays", 30).put("defaultExport", "redacted");
        diagnostics.putObject("fieldClassification");
        manifest.putArray("artifacts");
        var secrets = manifest.putArray("secrets");
        var smoke = manifest.putObject("smoke");
        smoke.putArray("cases").addObject().put("id", "offline-closure").put("path", "smoke/offline-closure.json");

        Map<String, JsonNode> files = new LinkedHashMap<>();
        var expectedSkills = skillPinsForDelivery(snapshot);
        var projected = builtin ? freezeBuiltinSkills(config, graph, expectedSkills)
                : flow ? freezeFlowSkills(config, graph, expectedSkills) : null;
        var refs = projected == null ? config.path("skillRefs") : projected.declarations();
        boolean reads = false;
        boolean writes = false;
        boolean documentTools = false;
        boolean modelTools = false;
        var inventory = Json.object();
        var toolSources = inventory.putArray("skills");
        Set<JsonNode> documentBindings = new HashSet<>();
        if ((!refs.isMissingNode() && !refs.isArray()) || (!expectedSkills.isArray())
                || (!flow && refs.size() != expectedSkills.size()) || skills.size() != refs.size()) {
            throw rejected("BUNDLE_SKILL_CLOSURE", "应用技能引用与冻结技能记录不一致");
        }
        Set<String> seen = new HashSet<>();
        for (var ref : refs) {
            String code = text(ref, "code");
            var frozen = projected == null ? exactSkill(expectedSkills, code) : projected.pins().get(code);
            var skill = skills.get(code);
            if (!code.matches("[A-Za-z0-9][A-Za-z0-9_-]{0,63}") || !seen.add(code)
                    || skill == null || !code.equals(text(skill, "code")) || !same(frozen, ref, "version")
                    || frozen.path("enabled").asBoolean(true) != ref.path("enabled").asBoolean(true)
                    || !same(frozen, skill, "skillVersionId")
                    || !same(frozen, skill, "sha256") || !sha256(text(frozen, "sha256"))
                    || !positive(frozen.path("version")) || !positive(frozen.path("skillVersionId"))
                    || !frozen.path("version").equals(skill.path("versionNo"))
                    || !skill.path("registered").asBoolean(false) || !"PUBLISHED".equals(text(skill, "status"))
                    || !hash(skill.path("definition")).equals(text(skill, "sha256"))) {
                throw rejected("BUNDLE_SKILL_CLOSURE", "无法解析应用所引用的精确已发布技能版本");
            }
            var contract = portableTool(code, skill.path("definition"), frozen, platformOrigins);
            boolean enabled = ref.path("enabled").asBoolean(true);
            if (enabled && PortableDocumentTool.AUTH.equals(text(contract, "authScheme"))) {
                documentTools = true;
                documentBindings.add(skill.path("definition").path("bindingRefs").path(0));
            }
            if (enabled && contract.has("secretRef")) secrets.add(text(contract, "secretRef"));
            if (enabled && contract.path("execution").path("sideEffect").asBoolean()) writes = true;
            if (enabled && contract.path("execution").path("readonly").asBoolean()) reads = true;
            if (enabled && (!flow || flowTypes.contains("AGENT") && !ref.path("explicitNodeOnly").asBoolean())) {
                modelTools = true;
            }
            files.put("skills/" + code + ".json", contract);
            toolSources.add(frozen.deepCopy());
        }
        requireDocumentBindings(config.path("bindingRefs"), documentBindings);
        if (reads || writes) caps.add("tool.http");
        if (writes) caps.add("confirm.local");
        if (documentTools) caps.add(PortableDocumentTool.CAPABILITY);
        var model = freezeModel(config, deps, modelTools);
        files.put("models/requirements.json", model);
        inventory.set("modelSource", deps.path("modelRefs").path(0).path("modelBindingRef"));

        var app = Json.object().put("appCode", selected.appCode()).put("type", text(snapshot, "type"));
        app.set("definition", graph);
        var portableConfig = app.putObject("config");
        copy(config, portableConfig, PORTABLE_CONFIG);
        if (projected != null) portableConfig.set("skillRefs", refs);
        portableConfig.putObject("modelBinding").put("slotId", "primary");
        var prompt = freezePrompt(config, deps);
        if ((flowTypes.contains("LLM") || flowTypes.contains("AGENT"))
                && (text(prompt, "body").isBlank() || !prompt.path("variables").isEmpty()
                || !prompt.path("outputContract").isEmpty())) {
            throw rejected("FLOW_PROMPT_UNSUPPORTED", "流程模型节点需要预先固定且无需渲染的应用系统提示词");
        }
        portableConfig.put("systemPromptFile", "prompts/system.json");
        files.put("app/definition.json", app);
        files.put("prompts/system.json", prompt);
        files.put("policies/runtime-policy.json", policy);
        files.put("diagnostics/config.json", diagnostics);
        files.put("smoke/manifest.json", smoke);
        var test = Json.object().put("mock", true).put("kind", "EXPORT_CLOSURE");
        test.putObject("inputs").put("appCode", selected.appCode()).put("modelSlot", "primary");
        test.putObject("expected").put("skillCount", seen.size()).put("platformRequests", 0);
        files.put("smoke/offline-closure.json", test);
        var archivedDataset = Json.object().put("datasetSha256", text(dataset, "datasetSha256"))
                .put("datasetVersion", text(dataset, "datasetVersion"));
        archivedDataset.set("cases", dataset.path("cases"));
        files.put("evals/baseline/dataset.json", archivedDataset);
        var archivedReport = Json.object().put("appCode", selected.appCode()).put("status", "ACCEPTED")
                .put("reportId", text(proof, "evalReportId")).put("candidateSha256", selected.candidateSha256())
                .put("semanticDigest", text(proof, "candidateSemanticDigest")).put("environment", text(proof, "environment"))
                .put("datasetSha256", text(proof, "datasetSha256")).put("evidenceSha256", text(proof, "evidenceSha256"));
        files.put("evals/reports/platform.json", archivedReport);
        files.put("sbom/dependencies.json", inventory);
        files.values().forEach(FrozenBundleSource::requireNoCredentials);
        return new Materials(manifest, Map.copyOf(files));
    }

    private static Set<String> requireFlow(JsonNode graph, JsonNode deps) {
        if (!fieldsAllowed(graph, FLOW_GRAPH_FIELDS) || !deps.isObject() || !fieldsAllowed(deps, FLOW_DEPENDENCIES)) {
            throw rejected("BUNDLE_PLATFORM_DEPENDENCY", "流程包含尚未闭包的离线依赖");
        }
        try {
            FrozenFlowExecution.compile(graph);
        } catch (IllegalArgumentException unsupported) {
            String code = unsupported.getMessage();
            throw rejected(code != null && code.matches("FLOW_[A-Z][A-Z_]{1,74}") ? code : "FLOW_DEFINITION_INVALID",
                    "冻结图不满足独立运行时的流程约束");
        }
        Set<String> types = new HashSet<>();
        for (var node : graph.path("nodes")) {
            String type = text(node, "type");
            if (node.hasNonNull("promptRef")) {
                throw rejected("FLOW_PROMPT_UNSUPPORTED", "流程节点提示词缺少可复用的应用发布冻结材料");
            }
            if (node.hasNonNull("modelOverride") || node.hasNonNull("modelBinding")
                    || node.hasNonNull("modelSlot") && (!Set.of("LLM", "AGENT").contains(type)
                    || !"primary".equals(text(node, "modelSlot")))) {
                throw rejected("FLOW_MODEL_SLOT_UNSUPPORTED", "流程节点只能复用应用已冻结的主模型");
            }
            if (!fieldsAllowed(node, FLOW_NODE_FIELDS) || !"SKILL".equals(type) && node.hasNonNull("skillRef")) {
                throw rejected("BUNDLE_PLATFORM_DEPENDENCY", "流程节点含未提供离线闭包的能力或配置");
            }
            types.add(type);
        }
        return types;
    }

    private static FlowSkills freezeFlowSkills(JsonNode config, JsonNode graph, JsonNode frozen) {
        var appRefs = config.path("skillRefs");
        if ((!appRefs.isMissingNode() && !appRefs.isArray()) || !frozen.isArray()) throw skillClosure();
        var declarations = new ArrayList<JsonNode>();
        appRefs.forEach(declarations::add);
        for (var node : graph.path("nodes")) {
            if ("SKILL".equals(text(node, "type"))) declarations.add(node.path("skillRef"));
        }
        if (declarations.size() != frozen.size()) throw skillClosure();

        // Publication snapshots store app refs followed by each graph occurrence. Only the deployment view is deduplicated.
        var projected = Json.mapper().createArrayNode();
        Map<String, JsonNode> pins = new LinkedHashMap<>();
        for (int index = 0; index < declarations.size(); index++) {
            boolean nodeOnly = index >= appRefs.size();
            var ref = declarations.get(index);
            var pin = frozen.path(index);
            String code = text(ref, "code");
            if (!ref.isObject() || !pin.isObject() || !fieldsAllowed(ref, FLOW_SKILL_FIELDS)
                    || !fieldsAllowed(pin, FLOW_SKILL_FIELDS) || !pin.path("enabled").isBoolean()
                    || (ref.has("enabled") && !ref.path("enabled").isBoolean())
                    || ref.path("enabled").asBoolean(true) != pin.path("enabled").booleanValue()
                    || (nodeOnly && !pin.path("enabled").booleanValue())
                    || ref.properties().stream().anyMatch(field -> !field.getValue().equals(pin.get(field.getKey())))) {
                throw skillClosure();
            }
            var previous = pins.putIfAbsent(code, pin);
            if (previous != null) {
                if (!sameSkillVersion(previous, pin) || !same(previous, pin, "enabled")) throw skillClosure();
                continue;
            }
            var declaration = (ObjectNode) ref.deepCopy();
            if (nodeOnly) declaration.put("explicitNodeOnly", true);
            projected.add(declaration);
        }
        return new FlowSkills(projected, pins);
    }

    static JsonNode skillPinsForDelivery(JsonNode snapshot) {
        var frozen = snapshot.path("dependencyVersions").path("skillRefs");
        var config = snapshot.path("config");
        if (!config.has(AppBuiltinSkills.REFS)) return frozen;
        if (!config.path(AppBuiltinSkills.REFS).isArray() || !frozen.isArray()) throw skillClosure();

        var active = Json.mapper().createArrayNode();
        var seen = new HashSet<String>();
        for (var pin : frozen) {
            if (!pin.isObject() || !pin.path("enabled").isBoolean() || !pin.path("applicationVisible").isBoolean()
                    || !pin.path("origins").isArray() || pin.path("origins").isEmpty() || !seen.add(text(pin, "code"))) {
                throw skillClosure();
            }
            if (pin.path("enabled").booleanValue()) active.add(pin);
        }
        return active;
    }

    private static FlowSkills freezeBuiltinSkills(JsonNode config, JsonNode graph, JsonNode frozen) {
        var declarations = Json.mapper().createArrayNode();
        Map<String, JsonNode> pins = new LinkedHashMap<>();
        for (var snapshot : frozen) {
            // The evaluated snapshot already merged all sources. Keep only the signed, effective tool contract.
            var pin = Json.object();
            copy(snapshot, pin, FLOW_SKILL_FIELDS);
            pins.put(text(pin, "code"), pin);
            var ref = pin.deepCopy();
            if (!snapshot.path("applicationVisible").booleanValue()) ref.put("explicitNodeOnly", true);
            declarations.add(ref);
        }
        var explicitRefs = config.path("skillRefs");
        if (!explicitRefs.isMissingNode() && !explicitRefs.isArray()) throw skillClosure();
        for (var ref : explicitRefs) {
            if (ref.path("enabled").asBoolean(true)) requireProjectedSkill(ref, pins);
        }
        for (var node : graph.path("nodes")) {
            if ("SKILL".equals(text(node, "type"))) requireProjectedSkill(node.path("skillRef"), pins);
        }
        return new FlowSkills(declarations, pins);
    }

    private static void requireProjectedSkill(JsonNode ref, Map<String, JsonNode> pins) {
        var pin = pins.get(text(ref, "code"));
        if (!ref.isObject() || pin == null || !same(ref, pin, "version")
                || ref.has("sha256") && !same(ref, pin, "sha256")
                || ref.has("skillVersionId") && !same(ref, pin, "skillVersionId")) throw skillClosure();
    }

    static boolean sameSkillVersion(JsonNode first, JsonNode next) {
        return same(first, next, "version") && same(first, next, "skillVersionId") && same(first, next, "sha256");
    }

    private static PlatformException skillClosure() {
        return rejected("BUNDLE_SKILL_CLOSURE", "流程技能引用与已冻结的精确技能版本不一致");
    }

    private static boolean identifies(JsonNode row, Selection selected) {
        return selected.appCode().equals(text(row, "appCode"))
                && selected.candidateSha256().equals(text(row, "candidateSha256"))
                && row.path("versionNo").isIntegralNumber() && row.path("versionNo").asLong() == selected.versionNo();
    }

    private static void requireEvaluation(JsonNode proof, JsonNode report, JsonNode dataset) {
        boolean matchingReport = List.of("evalReportId", "appCode", "draftRev", "candidateSha256",
                "candidateSemanticDigest", "datasetVersion", "status").stream().allMatch(key -> same(proof, report, key));
        if (!matchingReport || !report.path("accepted").asBoolean(false)
                || !proof.equals(report.path("publicationEvidence"))
                || !same(dataset, proof, "datasetVersion") || !same(dataset, proof, "datasetSha256")
                || !dataset.path("cases").isArray() || dataset.path("cases").isEmpty()) {
            throw rejected("BUNDLE_SOURCE_EVALUATION", "原始评测或数据集与该发布版本的接受证据不符");
        }
    }

    private static JsonNode exactSkill(JsonNode refs, String code) {
        JsonNode match = null;
        for (var ref : refs) {
            if (!code.equals(text(ref, "code"))) continue;
            if (match != null) throw rejected("BUNDLE_SKILL_CLOSURE", "冻结技能引用重复");
            match = ref;
        }
        if (match == null) throw rejected("BUNDLE_SKILL_CLOSURE", "冻结技能引用缺失");
        return match;
    }

    private static ObjectNode portableTool(String code, JsonNode definition, JsonNode frozen, Set<String> platformOrigins) {
        if (PortableDocumentTool.supports(code)) {
            try {
                if (platformOrigins.contains(origin(text(definition, "endpoint")))) {
                    throw rejected("BUNDLE_PLATFORM_DEPENDENCY", "文档工具依赖平台服务，无法独立交付");
                }
                return PortableDocumentTool.freeze(code, definition, frozen);
            } catch (IllegalArgumentException invalid) {
                throw rejected("BUNDLE_SKILL_UNSUPPORTED", "文档技能缺少可移植的冻结连接、文件取件或原写入回执合同");
            }
        }
        var execution = definition.path("execution");
        String scheme = text(definition, "authScheme");
        if (!"HTTP".equals(text(definition, "type")) || !"SYNC".equals(text(definition, "invocationKind"))
                || !Set.of("NONE", "API_KEY", "BEARER").contains(scheme)
                || !Set.of("GET", "POST", "PUT", "PATCH", "DELETE", "HEAD").contains(text(definition, "httpMethod"))
                || !execution.path("readonly").isBoolean() || !execution.path("sideEffect").isBoolean()
                || execution.path("readonly").asBoolean() == execution.path("sideEffect").asBoolean()
                || definition.path("httpMapping").hasNonNull("multipart")
                || definition.path("returnSpec").hasNonNull("artifactSources")
                || definition.path("reconciliation").hasNonNull("endpoint")
                || definition.properties().stream().anyMatch(field -> !TOOL_FIELDS.contains(field.getKey())
                        && !Set.of("endpoint", "authScheme", "authRef", "authConfigured").contains(field.getKey()))) {
            throw rejected("BUNDLE_SKILL_UNSUPPORTED", "技能依赖的适配器、配置或制品未提供独立交付方式");
        }
        String path;
        try {
            var endpoint = URI.create(text(definition, "endpoint").replace("{", "%7B").replace("}", "%7D"));
            if (platformOrigins.contains(origin(endpoint))) {
                throw rejected("BUNDLE_PLATFORM_DEPENDENCY", "技能依赖平台服务，无法独立交付");
            }
            if (!Set.of("http", "https").contains(endpoint.getScheme()) || endpoint.getHost() == null
                    || endpoint.getRawUserInfo() != null || endpoint.getRawQuery() != null || endpoint.getRawFragment() != null
                    || endpoint.getRawPath().isEmpty() || endpoint.getRawPath().startsWith("//")
                    || !endpoint.normalize().equals(endpoint)) {
                throw new IllegalArgumentException();
            }
            path = endpoint.getRawPath().replaceAll("(?i)%7b", "{").replaceAll("(?i)%7d", "}");
        } catch (IllegalArgumentException failure) {
            throw rejected("BUNDLE_SKILL_UNSUPPORTED", "HTTP 技能地址无法转换为本地端点和可移植相对路由");
        }
        var result = Json.object().put("endpointRef", "tools." + code).put("path", path).put("authScheme", scheme);
        if (!"NONE".equals(scheme)) result.put("secretRef", "tools." + code);
        copy(definition, result, TOOL_FIELDS);
        return result;
    }

    private static void requireDocumentBindings(JsonNode declared, Set<JsonNode> frozen) {
        if (declared.isMissingNode()) return;
        if (declared.isArray()) {
            for (var ref : declared) {
                if (!frozen.contains(ref)) throw unboundDocumentConnection();
            }
        } else {
            throw unboundDocumentConnection();
        }
    }

    private static PlatformException unboundDocumentConnection() {
        return rejected("BUNDLE_PLATFORM_DEPENDENCY", "应用批准连接存在未随文档工具绑定的独立交付依赖");
    }

    static String origin(String address) {
        return origin(URI.create(address));
    }

    private static String origin(URI endpoint) {
        if (endpoint.getScheme() == null || endpoint.getHost() == null) throw new IllegalArgumentException();
        String scheme = endpoint.getScheme().toLowerCase(Locale.ROOT);
        String host = endpoint.getHost().toLowerCase(Locale.ROOT);
        if (host.endsWith(".")) host = host.substring(0, host.length() - 1);
        if (Set.of("localhost", "[::1]", "0:0:0:0:0:0:0:1", "[0:0:0:0:0:0:0:1]").contains(host)) host = "127.0.0.1";
        int port = endpoint.getPort();
        return scheme + "://" + host + (port == -1 || port == ("https".equals(scheme) ? 443 : 80) ? "" : ":" + port);
    }

    private static ObjectNode freezeModel(JsonNode config, JsonNode deps, boolean tools) {
        var id = config.path("modelBinding").path("modelEntryId");
        var models = deps.path("modelRefs");
        var frozen = models.path(0);
        var entry = frozen.path("entry");
        var binding = frozen.path("modelBindingRef");
        if (!positive(id) || !fieldsAllowed(config.path("modelBinding"), Set.of("modelEntryId", "minContextTokens"))
                || !models.isArray() || models.size() != 1 || !id.equals(frozen.path("modelEntryId"))
                || !id.equals(entry.path("id")) || !positive(binding.path("bindingId"))
                || !hash(entry).equals(text(binding, "sha256"))) {
            throw rejected("BUNDLE_MODEL_CLOSURE", "缺少完整冻结模型绑定，或绑定的内容摘要不一致");
        }
        Set<String> required = new TreeSet<>(Set.of("chat"));
        if (tools) required.add("tools");
        if ("json".equals(text(config.path("output").path("format"), "type"))) required.add("json");
        var declared = new HashSet<String>();
        entry.path("capabilities").forEach(cap -> declared.add("json_mode".equals(cap.asText()) ? "json" : cap.asText()));
        if (!declared.containsAll(required)) {
            throw rejected("BUNDLE_MODEL_CAPABILITY", "冻结模型未声明所需的模型能力");
        }
        var result = Json.object();
        var slot = result.putArray("slots").addObject().put("slotId", "primary");
        var list = slot.putArray("requiredCapabilities");
        required.forEach(list::add);
        var minimum = config.path("modelBinding").path("minContextTokens");
        if (!minimum.isMissingNode()) {
            if (!positive(minimum) || entry.path("contextWindow").asLong() < minimum.asLong()) {
                throw rejected("BUNDLE_MODEL_CAPABILITY", "冻结模型的上下文窗口小于应用要求");
            }
            slot.set("minContextTokens", minimum);
        }
        return result;
    }

    private static ObjectNode freezePrompt(JsonNode config, JsonNode deps) {
        String source = text(config, "promptSource");
        if ("TEMPLATE".equals(source)) {
            var refs = config.path("promptRefs");
            var frozen = deps.path("frozenPrompts");
            var ref = refs.path(0);
            var exact = frozen.path(0);
            if (!refs.isArray() || refs.size() != 1 || !frozen.isArray() || frozen.size() != 1
                    || !same(ref, exact, "code") || !same(ref, exact, "version") || !positive(ref.path("version"))
                    || !same(ref, exact, "sha256") || !"PUBLISHED".equals(text(exact, "status"))
                    || !exact.path("content").isTextual() || !exact.path("variables").isArray()
                    || !exact.path("outputContract").isObject()
                    || !hash(Json.tree(Map.of("content", exact.path("content"), "variables", exact.path("variables"),
                            "outputContract", exact.path("outputContract")))).equals(text(ref, "sha256"))) {
                throw rejected("BUNDLE_PROMPT_CLOSURE", "冻结模板的精确版本或正文摘要不一致");
            }
            var template = Json.object().put("source", "TEMPLATE").put("body", text(exact, "content"));
            copy(exact, template, Set.of("code", "version", "sha256", "variables", "outputContract"));
            return template;
        }
        if (!(source.isEmpty() || "DIRECT".equals(source)) || config.hasNonNull("promptRefs")
                || deps.hasNonNull("frozenPrompts") || !config.path("systemPrompt").isTextual())
            throw rejected("BUNDLE_PROMPT_CLOSURE", "缺少完整冻结的内嵌系统提示词");
        return Json.object().put("body", text(config, "systemPrompt"));
    }

    private static void requireNoCredentials(JsonNode value) {
        if (value.isTextual()) {
            String text = value.asText();
            if (text.contains("vault:") || text.contains("env:AGENT_SECRET_") || text.contains("-----BEGIN PRIVATE KEY-----"))
                throw rejected("BUNDLE_SECRET_MATERIAL", "交付内容含平台凭据材料，需先核对来源内容");
        }
        value.properties().forEach(field -> {
            String name = field.getKey().toLowerCase(Locale.ROOT).replace("-", "").replace("_", "");
            if (CREDENTIAL_FIELDS.contains(name) && field.getValue().isValueNode() && !field.getValue().isNull()) {
                throw rejected("BUNDLE_SECRET_MATERIAL", "交付内容含凭据字段，需先核对来源内容");
            }
        });
        value.forEach(FrozenBundleSource::requireNoCredentials);
    }

    private static boolean fieldsAllowed(JsonNode value, Set<String> allowed) {
        return value.properties().stream().allMatch(field -> allowed.contains(field.getKey()));
    }

    private static void copy(JsonNode source, ObjectNode target, Set<String> keys) {
        source.properties().forEach(field -> {
            if (keys.contains(field.getKey())) target.set(field.getKey(), field.getValue());
        });
    }

    private static boolean same(JsonNode a, JsonNode b, String field) {
        var value = a.get(field);
        return value != null && value.equals(b.get(field));
    }

    private static boolean positive(JsonNode value) {
        return value.isIntegralNumber() && value.canConvertToLong() && value.asLong() > 0;
    }

    private static String text(JsonNode object, String field) {
        return object.path(field).asText("");
    }

    private static String hash(JsonNode value) {
        return Digest.sha256(Json.canonical(value));
    }

    private static boolean sha256(String value) {
        return value != null && value.matches("[0-9a-f]{64}");
    }

    private static PlatformException rejected(String code, String message) {
        return new PlatformException(409, code, message);
    }
}
