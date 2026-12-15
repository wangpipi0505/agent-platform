package cn.agentplatform.standalone;

import static java.nio.charset.StandardCharsets.UTF_8;

import cn.agentplatform.bundle.BundleVerifier.SkillIdentity;
import cn.agentplatform.execution.ChatExecution;
import cn.agentplatform.execution.FrozenFlowExecution;
import cn.agentplatform.execution.PlanValidator;
import cn.agentplatform.execution.ToolCallRounds;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.sql.SQLException;
import java.time.Clock;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Live chat and the explicitly approved plan share the same authorized tool dispatch. */
final class RuntimeExecution {
    private static final int ROUND_BUDGET = 25;
    private static final int MAX_PLAN_BYTES = 128 * 1024;
    private static final ObjectMapper JSON = new ObjectMapper();
    private final String systemPrompt;
    private final String slot;
    private final Set<String> requirements;
    private final LocalTools tools;
    private final Map<String, SkillIdentity> identities;
    private final ChatExecution.ModelPort model;
    private final Clock clock;
    private final WriteDispatch writes;
    private final Signals signals;
    private final FrozenFlowExecution.Definition flow;
    private final JsonNode frozenGraph;
    private final LocalSessionAssets assets;
    private final Set<String> nodeOnlyTools;

    record Context(String releaseId, String user, String session, String run, int turn, ScopedToolGrant grant,
                   FullExecutionCheckpoints checkpoints) {
        Context(String releaseId, String user, String session, String run, int turn, ScopedToolGrant grant) {
            this(releaseId, user, session, run, turn, grant, null);
        }

        Context {
            if (checkpoints != null) checkpoints.requireScope(releaseId, user, run);
        }
    }

    @FunctionalInterface
    interface WriteDispatch {
        JsonNode invoke(Context context, LocalTools.Tool tool, LocalTools.Prepared request, String callId);
    }

    interface Signals {
        default void event(Context context, String type, Map<String, Object> fields) {}
        default void evidence(Context context, String tool, JsonNode arguments, JsonNode result) {}
    }

    RuntimeExecution(String systemPrompt, String slot, Set<String> requirements, LocalTools tools,
            Map<String, SkillIdentity> identities, ChatExecution.ModelPort model, Clock clock, WriteDispatch writes,
            Signals signals) {
        this(systemPrompt, slot, requirements, tools, identities, model, clock, writes, signals, null, null, null, Set.of());
    }

    RuntimeExecution(String systemPrompt, String slot, Set<String> requirements, LocalTools tools,
            Map<String, SkillIdentity> identities, ChatExecution.ModelPort model, Clock clock, WriteDispatch writes,
            Signals signals, FrozenFlowExecution.Definition flow, JsonNode frozenGraph, LocalSessionAssets assets,
            Set<String> nodeOnlyTools) {
        this.systemPrompt = systemPrompt;
        this.slot = slot;
        this.requirements = Set.copyOf(requirements);
        this.tools = tools;
        this.identities = Map.copyOf(identities);
        this.model = model;
        this.clock = clock;
        this.writes = writes;
        this.signals = signals;
        this.flow = flow;
        this.frozenGraph = frozenGraph;
        this.assets = assets;
        this.nodeOnlyTools = Set.copyOf(nodeOnlyTools);
    }

    Set<String> toolCodes() {
        return tools.codes();
    }

    boolean isFlow() {
        return flow != null;
    }

    String trigger() {
        return flow == null ? null : flow.trigger();
    }

    String direct(Context context, List<Map<String, Object>> history) {
        if (flow != null) return executeFlow(context, flowInputs(history));
        var definitions = declarations(context);
        var contract = new ChatExecution.Definition(slot, requirements, definitions, ROUND_BUDGET);
        try {
            return text(ChatExecution.run(contract, transcript(history), executionModel(context, "direct"), invocation -> {
                var tool = tools.require(invocation.name());
                return invoke(context, tool, prepare(context, tool, invocation.arguments()), invocation.callId());
            }, new ChatExecution.Events() {}, unused -> {}));
        } catch (InstallRejected rejected) {
            throw rejected;
        } catch (IllegalArgumentException invalid) {
            String code = invalid.getMessage();
            if (code != null && Set.of("TOOL_NOT_DECLARED", "TOOL_CALL_INVALID", "NO_PROGRESS", "BUDGET_STEPS").contains(code)) {
                throw rejected(code, "The model attempted an invalid or unsupported execution step");
            }
            throw rejected("MODEL_RESPONSE_INVALID", "The model returned an invalid response");
        }
    }

    JsonNode propose(Context context, List<Map<String, Object>> history) {
        if (flow != null) return proposeFlow(context, flowInputs(history));
        var allowed = declarations(context);
        var transcript = transcript(history);
        transcript.add(1, Map.of("role", "system", "content", """
                Propose one bounded execution of the user's request. If any available tools are needed, propose them as
                function calls with their exact arguments now. This planning request does not execute tools. If no tools
                are needed, supply the answer directly in the response.
                """));
        var reply = complete(context, "proposal", 0, transcript, List.copyOf(allowed.values()));
        var calls = reply.path("toolCalls");
        if (calls.size() > ROUND_BUDGET) throw rejected("PLAN_BUDGET", "The proposed plan exceeds the step budget");
        var plan = JSON.createObjectNode().put("text", reply.path("text").textValue());
        var approvedCalls = plan.putArray("calls");
        var steps = plan.putArray("steps");
        Set<String> callIds = new HashSet<>();
        for (JsonNode call : calls) {
            String code = call.path("name").textValue();
            String id = call.path("id").textValue();
            if (code == null || !allowed.containsKey(code) || id == null || !id.matches("[A-Za-z0-9_.:-]{1,128}")
                    || !callIds.add(id)) {
                throw rejected("PLAN_TOOL_INVALID", "A planned call is outside the current host authorization");
            }
            var tool = tools.require(code);
            var prepared = prepare(context, tool, call.path("arguments"));
            var frozen = approvedCalls.addObject().put("id", id).put("name", code);
            frozen.set("arguments", prepared.arguments());
            if (!tool.businessIntentField().isEmpty()) {
                frozen.put("intentExpiresAt", context.grant().intents().get(code).expiresAt().toString());
            }
            String step = "step-" + approvedCalls.size();
            var definition = steps.addObject().put("stepId", step).put("kind", "SKILL")
                    .put("targetRef", identities.get(code).planReference());
            var dependencies = definition.putArray("dependsOn");
            if (approvedCalls.size() > 1) dependencies.add("step-" + (approvedCalls.size() - 1));
            definition.set("inputBindings", prepared.arguments());
        }
        if (!PlanValidator.validate(plan, allowed.keySet()).valid()
                || plan.toString().getBytes(UTF_8).length > MAX_PLAN_BYTES) {
            throw rejected("PLAN_INVALID", "The planned steps are not valid for this release");
        }
        return plan;
    }

    void validateApproval(Context context, JsonNode plan) {
        if (flow != null) {
            flowContext(context, plan);
            return;
        }
        for (var call : plan.path("calls")) {
            String code = call.path("name").asText();
            var tool = tools.require(code);
            var arguments = call.path("arguments");
            var prepared = prepare(context, tool, arguments);
            if (!prepared.arguments().equals(arguments)) {
                throw rejected("PLAN_INTENT_CHANGED", "The approved write has a different host intent");
            }
            if (!tool.businessIntentField().isEmpty()) {
                var intent = context.grant().intents().get(code);
                if (!intent.expiresAt().toString().equals(call.path("intentExpiresAt").textValue())) {
                    throw rejected("PLAN_INTENT_CHANGED", "The approved write has a different host intent expiry");
                }
            }
        }
    }

    String executePlan(Context context, List<Map<String, Object>> history, JsonNode plan) {
        if (flow != null) return executeFlow(flowContext(context, plan), plan.path("inputs"));
        validateApproval(context, plan);
        var calls = plan.path("calls");
        if (calls.isEmpty()) return text(plan);
        var transcript = transcript(history);
        transcript.add(ToolCallRounds.assistantMessage(plan.path("text").asText(), calls));
        for (var call : calls) {
            var tool = tools.require(call.path("name").asText());
            var request = prepare(context, tool, call.path("arguments"));
            var result = invoke(context, tool, request, call.path("id").asText());
            transcript.add(ToolCallRounds.toolMessage(call, result.toString()));
        }
        // A continuation may summarize the approved output, but cannot introduce another side effect.
        var answer = complete(context, "plan-continuation", 1, transcript, List.of());
        if (!answer.path("toolCalls").isEmpty()) {
            throw rejected("UNPLANNED_TOOL_CALL", "A new tool action requires a new plan");
        }
        return text(answer);
    }

    private JsonNode proposeFlow(Context context, JsonNode inputs) {
        var proposal = JSON.createObjectNode().put("flow", true).put("releaseId", context.releaseId());
        proposal.set("inputs", inputs);
        var granted = proposal.putArray("tools");
        authorizedCodes(context).stream().sorted().forEach(granted::add);
        var intents = proposal.putObject("intents");
        context.grant().intents().forEach((code, intent) -> intents.putObject(code)
                .put("id", intent.id()).put("expiresAt", intent.expiresAt().toString()));
        var steps = proposal.putArray("steps");
        for (var node : frozenGraph.path("nodes")) {
            var step = steps.addObject().put("stepId", node.path("id").asText()).put("kind", node.path("type").asText());
            if ("SKILL".equals(node.path("type").asText())) {
                step.put("targetRef", identity(node.path("skillRef")).planReference());
            }
        }
        if (proposal.toString().getBytes(UTF_8).length > MAX_PLAN_BYTES) {
            throw rejected("PLAN_BUDGET", "The frozen flow plan exceeds the supported size");
        }
        return proposal;
    }

    private Context flowContext(Context context, JsonNode plan) {
        if (!plan.path("flow").asBoolean() || !context.releaseId().equals(plan.path("releaseId").textValue())) {
            throw rejected("PLAN_RELEASE_MISMATCH", "The reviewed graph belongs to a different release");
        }
        var codes = new HashSet<String>();
        var intents = new LinkedHashMap<String, ScopedToolGrant.Intent>();
        plan.path("tools").forEach(code -> {
            context.grant().require(code.textValue(), clock);
            codes.add(code.textValue());
        });
        for (var item : plan.path("intents").properties()) {
            String code = item.getKey();
            var current = context.grant().intents().get(code);
            if (current == null || !current.id().equals(item.getValue().path("id").textValue())
                    || !current.expiresAt().toString().equals(item.getValue().path("expiresAt").textValue())) {
                throw rejected("PLAN_INTENT_CHANGED", "The approved graph has a different host intent");
            }
            intents.put(code, current);
        }
        return new Context(context.releaseId(), context.user(), context.session(), context.run(), context.turn(),
                new ScopedToolGrant(codes, intents, context.grant().expiresAt()), context.checkpoints());
    }

    private JsonNode flowInputs(List<Map<String, Object>> history) {
        if (history.isEmpty() || !(history.getLast().get("content") instanceof String message)) {
            throw rejected("FLOW_INPUT_INVALID", "The frozen graph requires object inputs");
        }
        try {
            var input = JSON.readTree(message);
            if (input != null && input.isObject()) return input;
        } catch (IOException invalid) {
            throw rejected("FLOW_INPUT_INVALID", "The frozen graph requires object inputs");
        }
        throw rejected("FLOW_INPUT_INVALID", "The frozen graph requires object inputs");
    }

    private String executeFlow(Context context, JsonNode inputs) {
        var ports = new FrozenFlowExecution.Ports(node -> {
            var identity = identity(node.definition().path("skillRef"));
            var tool = tools.require(identity.code());
            return flowInvoke(context, tool, node.arguments(), node.id(), node.id());
        }, node -> {
            if (node.definition().hasNonNull("promptRef")) {
                throw new IllegalArgumentException("FLOW_PROMPT_UNSUPPORTED");
            }
            if (node.definition().hasNonNull("modelSlot") && !slot.equals(node.definition().path("modelSlot").textValue())) {
                throw new IllegalArgumentException("FLOW_MODEL_SLOT_UNSUPPORTED");
            }
            boolean agent = "AGENT".equals(node.type());
            Map<String, JsonNode> granted = agent ? declarations(context) : Map.of();
            var definition = new ChatExecution.Definition(slot, requirements, granted, agent ? ROUND_BUDGET : 1);
            var messages = List.<Map<String, Object>>of(Map.of("role", "system", "content", systemPrompt),
                    Map.of("role", "user", "content", node.arguments().toString()));
            return new FrozenFlowExecution.AgentTurn(definition, messages, flowModel(context, node.id()), invocation -> {
                var tool = tools.require(invocation.name());
                return flowInvoke(context, tool, invocation.arguments(), node.id(), invocation.callId());
            });
        }, assets == null ? null : node -> retrieve(context, node.arguments()));
        try {
            var result = FrozenFlowExecution.run(flow, inputs, JSON.createObjectNode(), ports,
                    new FrozenFlowExecution.Events() {
                        @Override public void nodeStarted(String id, String type) {
                            signals.event(context, "flow/node-start", Map.of("nodeId", id, "nodeType", type));
                        }
                        @Override public void nodeSettled(String id, String type, FrozenFlowExecution.NodeResult result) {
                            var fields = new LinkedHashMap<String, Object>();
                            fields.put("nodeId", id);
                            fields.put("nodeType", type);
                            fields.put("state", result.status().name());
                            if (result.winner() != null) fields.put("winner", result.winner());
                            if (result.failureCode() != null) fields.put("code", result.failureCode());
                            signals.event(context, "flow/node-end", fields);
                        }
                    });
            return result.output().toString();
        } catch (InstallRejected failure) {
            throw failure;
        } catch (RuntimeException failure) {
            String code = failure.getMessage();
            throw rejected(code != null && code.matches("[A-Z][A-Z0-9_]{1,79}") ? code : "FLOW_EXECUTION_FAILED",
                    "The frozen graph stopped before reaching a successful result");
        }
    }

    private JsonNode retrieve(Context context, JsonNode arguments) {
        try {
            return assets.retrieve(context.user(), context.session(), context.run(), arguments.path("query").textValue(),
                    arguments.path("limit").asInt(5));
        } catch (RequestRejected failure) {
            throw new IllegalArgumentException(failure.code(), failure);
        } catch (SQLException failure) {
            throw new IllegalArgumentException("STATE_UNAVAILABLE", failure);
        }
    }

    private SkillIdentity identity(JsonNode ref) {
        var identity = identities.get(ref.path("code").asText());
        if (identity == null || identity.version() != ref.path("version").asInt(-1)) {
            throw rejected("FLOW_TOOL_REFERENCE_INVALID", "A graph node must reference the exact signed tool version");
        }
        return identity;
    }

    private JsonNode flowInvoke(Context context, LocalTools.Tool tool, JsonNode arguments, String node, String call) {
        try {
            String namespacedCall = "flow-" + ConfirmedWrites.digest((node + "\n" + call).getBytes(UTF_8)).substring(7);
            return invoke(context, tool, prepare(context, tool, arguments), namespacedCall);
        } catch (InstallRejected failure) {
            throw new IllegalArgumentException(failure.code(), failure);
        } catch (RequestRejected failure) {
            throw new IllegalArgumentException(failure.code(), failure);
        }
    }

    private Map<String, JsonNode> declarations(Context context) {
        var codes = authorizedCodes(context);
        codes.removeAll(nodeOnlyTools);
        return tools.declarations(codes);
    }

    private Set<String> authorizedCodes(Context context) {
        var codes = new HashSet<String>();
        for (String code : context.grant().tools()) {
            context.grant().require(code, clock);
            var tool = tools.require(code);
            if (tool.businessIntentField().isEmpty() || context.grant().intents().containsKey(code)) codes.add(code);
        }
        return codes;
    }

    private LocalTools.Prepared prepare(Context context, LocalTools.Tool tool, JsonNode arguments) {
        context.grant().require(tool.code(), clock);
        String field = tool.businessIntentField();
        if (!field.isEmpty() && arguments.isObject()) {
            var intent = context.grant().intents().get(tool.code());
            if (intent == null || !intent.expiresAt().isAfter(clock.instant())) {
                throw rejected("WRITE_INTENT_REQUIRED", "A supported write requires a current host business intent");
            }
            if (arguments.has(field) && !intent.id().equals(arguments.path(field).textValue())) {
                throw rejected("PLAN_INTENT_CHANGED", "The model cannot override a host business intent");
            }
            arguments = ((ObjectNode) arguments.deepCopy()).put(field, intent.id());
        }
        var prepared = tool.prepare(arguments);
        if (tool.document()) tools.documents().preflight(context, prepared, assets.documents());
        return prepared;
    }

    private JsonNode invoke(Context context, LocalTools.Tool tool, LocalTools.Prepared prepared, String callId) {
        context.grant().require(tool.code(), clock);
        long start = System.nanoTime();
        signals.event(context, "tool/start", Map.of("toolCode", tool.code()));
        try {
            JsonNode result = dispatch(context, tool, prepared, callId);
            signals.evidence(context, tool.code(), prepared.arguments(), result);
            signals.event(context, "tool/end", timing(tool.code(), start, null));
            return result;
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw rejected("TOOL_INTERRUPTED", "The runtime stopped waiting for the tool");
        } catch (IOException unavailable) {
            var failure = rejected("TOOL_CONNECTION_UNAVAILABLE", "The configured tool endpoint did not return a response");
            toolFailure(context, tool, prepared, start, failure);
            throw failure;
        } catch (InstallRejected failure) {
            toolFailure(context, tool, prepared, start, failure);
            throw failure;
        }
    }

    private JsonNode dispatch(Context context, LocalTools.Tool tool, LocalTools.Prepared prepared, String callId)
            throws IOException, InterruptedException {
        var checkpoints = context.checkpoints();
        if (tool.sideEffect()) {
            if (checkpoints != null) {
                return checkpoints.writeTool(context, tool, prepared, callId, identities.get(tool.code()));
            }
            return writes.invoke(context, tool, prepared, callId);
        }
        if (tool.document()) return tools.documents().read(context, prepared, assets.documents());
        if (checkpoints == null) return tool.send(prepared, null);
        return checkpoints.readTool(context, identities.get(tool.code()), prepared, callId,
                () -> context.grant().require(tool.code(), clock), () -> tool.send(prepared, null));
    }

    private void toolFailure(Context context, LocalTools.Tool tool, LocalTools.Prepared prepared, long start,
                             InstallRejected failure) {
        signals.evidence(context, tool.code(), prepared.arguments(), null);
        signals.event(context, "tool/failed", timing(tool.code(), start, failure.code()));
    }

    private static Map<String, Object> timing(String code, long start, String failure) {
        var fields = new LinkedHashMap<String, Object>();
        fields.put("toolCode", code);
        fields.put("durationMs", java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start));
        if (failure != null) fields.put("code", failure);
        return fields;
    }

    private ChatExecution.ModelPort executionModel(Context context, String phase) {
        ChatExecution.ModelPort observed = (round, request, output) -> {
            var reply = model.complete(round, request, output);
            if (reply != null && reply.path("actualConnectionId").isTextual()) {
                signals.event(context, "model/connection", Map.of("slot", request.slot(), "round", round,
                        "connectionId", reply.path("actualConnectionId").textValue()));
            }
            return reply;
        };
        if (context.checkpoints() == null) return observed;
        return context.checkpoints().model(context, phase,
                () -> context.grant().tools().forEach(code -> context.grant().require(code, clock)), observed);
    }

    private ChatExecution.ModelPort flowModel(Context context, String node) {
        if (context.checkpoints() == null) return executionModel(context, "flow:" + node);
        var port = executionModel(context, "flow:" + node);
        return (round, request, chunks) -> {
            try {
                return port.complete(round, request, chunks);
            } catch (InstallRejected failure) {
                throw new IllegalArgumentException(failure.code(), failure);
            }
        };
    }

    private JsonNode complete(Context context, String phase, int round, List<Map<String, Object>> transcript,
                              List<JsonNode> declarations) {
        var answer = executionModel(context, phase).complete(round,
                new ChatExecution.ModelRequest(slot, requirements, List.copyOf(transcript), declarations), unused -> {});
        if (answer == null || !answer.path("text").isTextual() || !answer.path("toolCalls").isArray()) {
            throw rejected("MODEL_RESPONSE_INVALID", "The model returned an invalid response");
        }
        return answer;
    }

    private ArrayList<Map<String, Object>> transcript(List<Map<String, Object>> history) {
        var messages = new ArrayList<Map<String, Object>>();
        messages.add(Map.of("role", "system", "content", systemPrompt));
        messages.addAll(history);
        return messages;
    }

    private static String text(JsonNode value) {
        String text = value.path("text").textValue();
        if (text == null || text.isBlank()) throw rejected("MODEL_RESPONSE_INVALID", "The model did not return a final answer");
        return text;
    }

    private static InstallRejected rejected(String code, String message) {
        return new InstallRejected(code, message);
    }
}
