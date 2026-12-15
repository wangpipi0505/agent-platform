package cn.agentplatform.execution;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.NullNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorCompletionService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

/** Evaluates the published Graph v1.0 DAG through the deployment's authenticated execution ports. */
public final class FrozenFlowExecution {
    private static final JsonNodeFactory VALUES = JsonNodeFactory.instance;
    private static final int MAX_NODES = 512;
    private static final int MAX_EDGES = 2048;
    private static final int MAX_AGENT_ENTRIES = 2;
    private static final int MAX_AGENT_ROUNDS = 25;
    private static final long RUN_BUDGET_NANOS = Duration.ofMinutes(15).toNanos();
    private static final Set<String> TYPES = Set.of("START", "END", "CODE", "CONDITION", "SKILL", "LLM", "AGENT", "RETRIEVE");
    private static final Set<String> LOCAL_RETRIEVAL_FIELDS = Set.of("id", "type", "name", "args", "output", "errorPolicy");
    private static final Set<String> INPUT_TYPES = Set.of("STRING", "NUMBER", "BOOLEAN", "OBJECT", "ARRAY", "NULL");
    private static final Set<String> ADMISSION_FAILURES = Set.of(
            "WRITE_OUTCOME_UNKNOWN", "TOOL_RECONCILIATION_REQUIRED", "TOOL_GRANT_DENIED", "TOOL_GRANT_EXPIRED",
            "TOOL_GRANT_INVALID", "TOOL_DISPATCH_DENIED", "TOOL_NOT_DECLARED", "UNPLANNED_TOOL_CALL",
            "WRITE_INTENT_REQUIRED", "PLAN_INTENT_CHANGED", "WRITE_ADMISSION_UNAVAILABLE",
            "RUNTIME_MAINTENANCE_READ_ONLY", "FULL_TASK_LEASE_LOST", "FULL_TASK_PAYLOAD_INVALID",
            "FULL_CHECKPOINT_SCOPE_INVALID", "FULL_CHECKPOINT_CONFLICT", "FULL_CHECKPOINT_INTERRUPTED",
            "FULL_CHECKPOINT_UNAVAILABLE", "FULL_WRITE_ADAPTER_REQUIRED", "FULL_WRITE_PERMIT_INVALID");

    public enum Status { SUCCEEDED, FAILED, SKIPPED, ABANDONED }
    private enum Readiness { WAIT, RUN, FAILED, SKIPPED }
    private enum FailurePolicy { TERMINATE, ERROR_EDGE, DEFAULT_VALUE }

    public record NodeCall(String id, String type, JsonNode definition, JsonNode arguments) {}
    public record NodeResult(Status status, JsonNode output, String winner, String failureCode) {}
    public record Result(JsonNode output, Map<String, NodeResult> nodes) {}

    @FunctionalInterface
    public interface SkillPort {
        /** Resolve the exact frozen skill and enforce the current execution grant before sending. */
        JsonNode invoke(NodeCall node);
    }

    @FunctionalInterface
    public interface ModelSetup {
        /** Bind the published model, prompts, and authorized tool subset for this node. */
        AgentTurn bind(NodeCall node);
    }

    @FunctionalInterface
    public interface RetrievalPort {
        /** Read within the deployment's current session scope. Node arguments carry no authority. */
        JsonNode retrieve(NodeCall node);
    }

    public record AgentTurn(ChatExecution.Definition definition, List<Map<String, Object>> messages,
                            ChatExecution.ModelPort model, ChatExecution.ToolPort tools) {}
    public record Ports(SkillPort skills, ModelSetup models, RetrievalPort retrieval) {
        public Ports(SkillPort skills, ModelSetup models) {
            this(skills, models, null);
        }
    }
    public interface Events {
        default void nodeStarted(String id, String type) {}
        default void nodeSettled(String id, String type, NodeResult result) {}
    }

    /** Authorization, approval, and unresolved external effects are never substituted by a business default. */
    public static final class Stop extends IllegalArgumentException {
        public Stop(String code) {
            super(code != null && code.matches("[A-Z][A-Z0-9_]{1,95}") ? code : "FLOW_NODE_FAILED");
        }
    }

    public static final class Definition {
        private final String trigger;
        private final int parallelism;
        private final List<Node> nodes;
        private final Map<String, Node> byId;
        private final Map<String, List<Edge>> incoming;
        private final Map<String, List<Edge>> outgoing;
        private final Map<String, Join> joins;
        private final List<Input> inputs;
        private final List<Output> outputs;

        private Definition(String trigger, int parallelism, List<Node> nodes, Map<String, Node> byId,
                           Map<String, List<Edge>> incoming, Map<String, List<Edge>> outgoing, Map<String, Join> joins,
                           List<Input> inputs, List<Output> outputs) {
            this.trigger = trigger;
            this.parallelism = parallelism;
            this.nodes = nodes;
            this.byId = byId;
            this.incoming = incoming;
            this.outgoing = outgoing;
            this.joins = joins;
            this.inputs = inputs;
            this.outputs = outputs;
        }

        public String trigger() {
            return trigger;
        }
    }

    private record Input(String name, String type, boolean required) {}
    private record Output(String name, JsonNode from) {}
    private record Edge(String from, String to, boolean error) {}
    private record Join(boolean any, boolean skipPass, boolean shared) {}
    private record Branch(FrozenFlowValues.Expression when, String to) {}
    private record Node(String id, String type, JsonNode definition, FrozenFlowValues.Expression code, List<Branch> branches,
                        FailurePolicy policy, String errorEdge, JsonNode defaultValue, long timeoutNanos) {}
    private record Ready(Readiness action, String winner) {}
    private record Complete(JsonNode output, RuntimeException failure) {}
    private record Work(Node node, String winner, long deadline) {}

    private FrozenFlowExecution() {}

    public static Definition compile(JsonNode graph) {
        if (graph == null || !graph.isObject() || !"1.0".equals(graph.path("definitionVersion").asText())
                || !Set.of("TASK", "CHAT").contains(graph.path("trigger").asText(""))) throw invalidGraph();
        var rules = graph.path("executionRules");
        var parallel = rules.path("parallel");
        var maximum = rules.path("maxParallel");
        if (!parallel.isBoolean() || !maximum.isIntegralNumber() || !maximum.canConvertToInt()
                || maximum.intValue() < 1 || maximum.intValue() > 128
                || !rules.path("cyclesForbidden").isBoolean() || !rules.path("cyclesForbidden").booleanValue()) {
            throw failure("FLOW_DAG_REQUIRED");
        }

        var declared = graph.path("nodes");
        if (!declared.isArray() || declared.isEmpty() || declared.size() > MAX_NODES) throw invalidGraph();
        var byId = new LinkedHashMap<String, Node>();
        for (var value : declared) {
            var node = readNode(value);
            if (byId.putIfAbsent(node.id(), node) != null) throw invalidGraph();
        }
        String entry = graph.path("entry").textValue();
        if (!byId.containsKey(entry) || !"START".equals(byId.get(entry).type())
                || byId.values().stream().filter(n -> "START".equals(n.type())).count() != 1
                || byId.values().stream().noneMatch(n -> "END".equals(n.type()))) throw invalidGraph();

        var incoming = new LinkedHashMap<String, List<Edge>>();
        var outgoing = new LinkedHashMap<String, List<Edge>>();
        byId.keySet().forEach(id -> {
            incoming.put(id, new ArrayList<>());
            outgoing.put(id, new ArrayList<>());
        });
        var edgeList = graph.path("edges");
        if (!edgeList.isArray() || edgeList.size() > MAX_EDGES) throw invalidGraph();
        for (var value : edgeList) {
            String from = value.path("from").textValue();
            String to = value.path("to").textValue();
            if (!byId.containsKey(from) || !byId.containsKey(to)
                    || incoming.get(to).stream().anyMatch(edge -> edge.from().equals(from))) throw invalidGraph();
            var owner = byId.get(from);
            boolean error = "ERROR".equals(value.path("when").asText()) || to.equals(owner.errorEdge());
            if ("END".equals(owner.type()) || error && !to.equals(owner.errorEdge())
                    || value.has("when") && !error && !"CONDITION".equals(owner.type())) throw invalidGraph();
            var edge = new Edge(from, to, error);
            outgoing.get(from).add(edge);
            incoming.get(to).add(edge);
        }
        var ordered = topological(entry, byId, incoming, outgoing);
        validateBranches(ordered, outgoing);
        validateParallelOutputs(ordered, incoming);
        var joins = readJoins(graph.path("joins"), incoming, outgoing);
        return new Definition(graph.path("trigger").asText(), parallel.booleanValue() ? maximum.intValue() : 1, ordered,
                Map.copyOf(byId), copyEdges(incoming), copyEdges(outgoing), joins, readInputs(graph.path("inputs")),
                readOutputs(graph.path("outputs")));
    }

    private static Node readNode(JsonNode source) {
        String id = source.path("id").textValue();
        String type = source.path("type").asText("");
        if (id == null || !id.matches("[A-Za-z0-9_-]{1,64}") || Set.of("input", "context", "error").contains(id)) {
            throw invalidGraph();
        }
        if (!TYPES.contains(type)) throw failure("FLOW_NODE_UNSUPPORTED");
        if (source.hasNonNull("outputContract")) throw failure("FLOW_OUTPUT_CONTRACT_UNSUPPORTED");
        if (source.has("args") && !source.path("args").isObject()) throw invalidGraph();
        FrozenFlowValues.validateTemplate(source.path("args"));
        if (source.has("output")) {
            var mapping = source.path("output");
            if (!mapping.isObject()) throw invalidGraph();
            for (var field : mapping.properties()) {
                if (field.getKey().isBlank() || !field.getValue().isTextual()) throw invalidGraph();
                FrozenFlowValues.validatePath(field.getValue().textValue());
            }
        }
        if ("SKILL".equals(type)) {
            var ref = source.path("skillRef");
            var version = ref.path("version");
            if (!ref.path("code").asText("").matches("[A-Za-z0-9][A-Za-z0-9_-]{0,63}")
                    || !version.isIntegralNumber() || !version.canConvertToInt() || version.intValue() < 1) {
                throw invalidGraph();
            }
        }
        if ("RETRIEVE".equals(type)) validateLocalRetrieval(source);
        var policy = source.path("errorPolicy");
        if (!policy.isMissingNode() && !policy.isObject()) throw invalidGraph();
        if (policy.has("retries") && (!policy.path("retries").isIntegralNumber() || policy.path("retries").intValue() != 0)) {
            throw failure("FLOW_AUTOMATIC_RETRY_UNSUPPORTED");
        }
        FailurePolicy failurePolicy;
        try {
            failurePolicy = FailurePolicy.valueOf(policy.path("onFail").asText("TERMINATE"));
        } catch (IllegalArgumentException unknown) {
            throw invalidGraph();
        }
        String errorEdge = policy.path("errorEdgeTo").textValue();
        if (failurePolicy == FailurePolicy.ERROR_EDGE && (errorEdge == null || errorEdge.isBlank())
                || failurePolicy != FailurePolicy.ERROR_EDGE && errorEdge != null
                || failurePolicy == FailurePolicy.DEFAULT_VALUE && !policy.has("defaultValue")) throw invalidGraph();
        long timeout = RUN_BUDGET_NANOS;
        if (policy.has("timeoutMs")) {
            var time = policy.path("timeoutMs");
            if (!time.isIntegralNumber() || !time.canConvertToLong() || time.longValue() < 1) throw invalidGraph();
            timeout = Math.min(TimeUnit.MILLISECONDS.toNanos(time.longValue()), RUN_BUDGET_NANOS);
        }
        var code = "CODE".equals(type) ? FrozenFlowValues.expression(source.path("expression").textValue()) : null;
        return new Node(id, type, source.deepCopy(), code, "CONDITION".equals(type) ? readBranches(source) : List.of(),
                failurePolicy, errorEdge, policy.path("defaultValue").deepCopy(), timeout);
    }

    private static List<Branch> readBranches(JsonNode node) {
        var rules = node.path("branches");
        if (!rules.isArray() || rules.isEmpty()) throw invalidGraph();
        var branches = new ArrayList<Branch>();
        boolean foundElse = false;
        for (var rule : rules) {
            if (!rule.isObject() || foundElse) throw invalidGraph();
            if (rule.path("else").isTextual() && !rule.has("when") && !rule.has("to")) {
                branches.add(new Branch(null, rule.path("else").textValue()));
                foundElse = true;
            } else if (rule.path("when").isTextual() && rule.path("to").isTextual() && !rule.has("else")) {
                branches.add(new Branch(FrozenFlowValues.expression(rule.path("when").textValue()), rule.path("to").textValue()));
            } else {
                throw invalidGraph();
            }
        }
        return List.copyOf(branches);
    }

    private static void validateLocalRetrieval(JsonNode source) {
        var args = source.path("args");
        if (!args.path("query").isTextual() || args.path("query").textValue().isBlank()
                || !Set.of("query", "limit").containsAll(args.properties().stream().map(Map.Entry::getKey).toList())
                || !LOCAL_RETRIEVAL_FIELDS.containsAll(source.properties().stream().map(Map.Entry::getKey).toList())) {
            throw failure("FLOW_RETRIEVAL_UNSUPPORTED");
        }
    }

    private static List<Node> topological(String entry, Map<String, Node> byId, Map<String, List<Edge>> incoming,
                                          Map<String, List<Edge>> outgoing) {
        var remaining = new HashMap<String, Integer>();
        incoming.forEach((id, edges) -> remaining.put(id, edges.size()));
        var ready = new ArrayDeque<String>();
        if (remaining.get(entry) == 0) ready.add(entry);
        var order = new ArrayList<Node>();
        while (!ready.isEmpty()) {
            String id = ready.removeFirst();
            order.add(byId.get(id));
            for (var edge : outgoing.get(id)) {
                int parents = remaining.compute(edge.to(), (ignored, count) -> count - 1);
                if (parents == 0) ready.addLast(edge.to());
            }
        }
        if (order.size() != byId.size()) throw failure("FLOW_DAG_REQUIRED");
        return List.copyOf(order);
    }

    private static void validateBranches(List<Node> nodes, Map<String, List<Edge>> outgoing) {
        for (var node : nodes) {
            var edges = outgoing.get(node.id());
            if (node.errorEdge() != null && edges.stream().noneMatch(edge -> edge.error() && edge.to().equals(node.errorEdge()))) {
                throw invalidGraph();
            }
            if (!"CONDITION".equals(node.type())) continue;
            var branches = new HashSet<String>();
            node.branches().forEach(branch -> branches.add(branch.to()));
            var targets = new HashSet<String>();
            edges.stream().filter(edge -> !edge.error()).forEach(edge -> targets.add(edge.to()));
            if (!targets.equals(branches)) throw invalidGraph();
        }
    }

    private static void validateParallelOutputs(List<Node> order, Map<String, List<Edge>> incoming) {
        var layers = new HashMap<String, Integer>();
        var outputNames = new HashMap<Integer, Set<String>>();
        for (var node : order) {
            int layer = incoming.get(node.id()).stream().mapToInt(edge -> layers.get(edge.from()) + 1).max().orElse(0);
            layers.put(node.id(), layer);
            var written = outputNames.computeIfAbsent(layer, ignored -> new HashSet<>());
            for (var field : node.definition().path("output").properties()) {
                if (!written.add(field.getKey())) throw failure("FLOW_PARALLEL_OUTPUT_WRITE");
            }
        }
    }

    private static Map<String, Join> readJoins(JsonNode declarations, Map<String, List<Edge>> incoming,
                                              Map<String, List<Edge>> outgoing) {
        if (!declarations.isArray()) throw invalidGraph();
        var discovered = new LinkedHashMap<String, Join>();
        for (var item : declarations) {
            String id = item.path("nodeId").textValue();
            String semantics = item.path("semantics").asText("");
            String skip = item.path("skipCountsAs").asText("PASS");
            if (!incoming.containsKey(id) || incoming.get(id).size() < 2 || !Set.of("ALL", "ANY").contains(semantics)
                    || !Set.of("PASS", "BLOCK").contains(skip)
                    || item.has("allowSharedUpstream") && !item.path("allowSharedUpstream").isBoolean()) {
                throw invalidGraph();
            }
            boolean shared = item.path("allowSharedUpstream").asBoolean(false);
            boolean any = semantics.equals("ANY");
            if (any && !shared && incoming.get(id).stream().anyMatch(edge -> !exclusive(edge.from(), id, outgoing))) {
                throw failure("FLOW_ANY_SHARED_UPSTREAM");
            }
            if (discovered.putIfAbsent(id, new Join(any, skip.equals("PASS"), shared)) != null) throw invalidGraph();
        }
        return Map.copyOf(discovered);
    }

    private static boolean exclusive(String branch, String join, Map<String, List<Edge>> outgoing) {
        return outgoing.get(branch).stream().allMatch(edge -> join.equals(edge.to()));
    }

    private static Map<String, List<Edge>> copyEdges(Map<String, List<Edge>> edges) {
        var copy = new LinkedHashMap<String, List<Edge>>();
        edges.forEach((id, list) -> copy.put(id, List.copyOf(list)));
        return Map.copyOf(copy);
    }

    private static List<Input> readInputs(JsonNode inputs) {
        if (inputs.isMissingNode()) return List.of();
        if (!inputs.isArray() || inputs.size() > MAX_NODES) throw invalidGraph();
        var entries = new ArrayList<Input>();
        var names = new HashSet<String>();
        for (var input : inputs) {
            String name = input.path("name").textValue();
            String type = input.path("type").asText("");
            if (name == null || name.isBlank() || !names.add(name) || !INPUT_TYPES.contains(type)
                    || input.has("required") && !input.path("required").isBoolean()) throw invalidGraph();
            if (input.properties().stream().anyMatch(field -> !Set.of("name", "type", "required", "default",
                    "desc", "description").contains(field.getKey()))) throw failure("FLOW_INPUT_CONTRACT_UNSUPPORTED");
            entries.add(new Input(name, type, input.path("required").asBoolean()));
        }
        return List.copyOf(entries);
    }

    private static List<Output> readOutputs(JsonNode outputs) {
        if (outputs.isMissingNode()) return List.of();
        if (!outputs.isArray() || outputs.size() > MAX_NODES) throw invalidGraph();
        var entries = new ArrayList<Output>();
        var names = new HashSet<String>();
        for (var output : outputs) {
            String name = output.path("name").textValue();
            var from = output.path("from");
            if (name == null || name.isBlank() || !names.add(name) || !from.isTextual()) throw invalidGraph();
            FrozenFlowValues.validateTemplate(from);
            entries.add(new Output(name, from));
        }
        return List.copyOf(entries);
    }

    public static Result run(Definition definition, JsonNode inputs, JsonNode context, Ports ports, Events events) {
        if (inputs == null || !inputs.isObject() || context == null || !context.isObject()) throw failure("FLOW_INPUT_INVALID");
        if (ports.retrieval() == null && definition.nodes.stream().anyMatch(node -> "RETRIEVE".equals(node.type()))) {
            throw failure("FLOW_RETRIEVAL_UNAVAILABLE");
        }
        validateInputs(definition, inputs);
        var run = new Run(definition, inputs.deepCopy(), context.deepCopy(), ports, events);
        return run.execute();
    }

    private static void validateInputs(Definition definition, JsonNode input) {
        for (var field : definition.inputs) {
            JsonNode value = input.path(field.name());
            if (value.isMissingNode()) {
                if (field.required()) throw failure("FLOW_INPUT_INVALID");
                continue;
            }
            boolean valid = switch (field.type()) {
                case "STRING" -> value.isTextual();
                case "NUMBER" -> value.isNumber();
                case "BOOLEAN" -> value.isBoolean();
                case "OBJECT" -> value.isObject();
                case "ARRAY" -> value.isArray();
                case "NULL" -> value.isNull();
                default -> false;
            };
            if (!valid) throw failure("FLOW_INPUT_INVALID");
        }
    }

    private static final class Run {
        private final Definition definition;
        private final JsonNode inputs;
        private final JsonNode context;
        private final Ports ports;
        private final Events events;
        private final Map<String, NodeResult> finished = new LinkedHashMap<>();
        private final Map<Future<Complete>, Work> running = new LinkedHashMap<>();
        private int agentEntries;

        Run(Definition definition, JsonNode inputs, JsonNode context, Ports ports, Events events) {
            this.definition = definition;
            this.inputs = inputs;
            this.context = context;
            this.ports = Objects.requireNonNull(ports);
            this.events = Objects.requireNonNull(events);
        }

        Result execute() {
            long deadline = System.nanoTime() + RUN_BUDGET_NANOS;
            // Cancelled work remains subject to this worker cap until its adapter stops.
            var executor = Executors.newFixedThreadPool(definition.parallelism, Thread.ofVirtual().factory());
            var completions = new ExecutorCompletionService<Complete>(executor);
            try {
                while (finished.size() < definition.nodes.size()) {
                    if (System.nanoTime() - deadline >= 0) throw failure("FLOW_TIMEOUT");
                    schedule(completions, deadline);
                    if (finished.size() == definition.nodes.size()) break;
                    if (running.isEmpty()) throw failure("FLOW_DAG_REQUIRED");
                    long earliest = running.values().stream().mapToLong(Work::deadline).min().orElseThrow();
                    long waiting = Math.max(0, earliest - System.nanoTime());
                    var completed = completions.poll(waiting, TimeUnit.NANOSECONDS);
                    if (completed == null) {
                        var timedOut = new ArrayList<>(running.entrySet());
                        long now = System.nanoTime();
                        for (var active : timedOut) {
                            if (now - active.getValue().deadline() >= 0) {
                                running.remove(active.getKey());
                                active.getKey().cancel(true);
                                var node = active.getValue().node();
                                RuntimeException timeout = Set.of("SKILL", "AGENT").contains(node.type())
                                        ? new Stop("FLOW_NODE_TIMEOUT") : failure("FLOW_NODE_TIMEOUT");
                                settleFailure(node, active.getValue().winner(), timeout);
                            }
                        }
                    } else {
                        var work = running.remove(completed);
                        if (work == null) continue; // A sealed ANY join already abandoned this result.
                        Complete outcome = completed.get();
                        if (outcome.failure() == null) settle(work.node(), Status.SUCCEEDED, outcome.output(), work.winner(), null);
                        else settleFailure(work.node(), work.winner(), outcome.failure());
                    }
                }
            } catch (InterruptedException stopped) {
                Thread.currentThread().interrupt();
                throw failure("FLOW_INTERRUPTED");
            } catch (ExecutionException internal) {
                if (internal.getCause() instanceof Error fatal) throw fatal;
                throw failure("FLOW_NODE_FAILED");
            } finally {
                running.keySet().forEach(task -> task.cancel(true));
                executor.shutdownNow();
            }
            JsonNode output = definition.nodes.stream().filter(node -> "END".equals(node.type()))
                    .map(node -> finished.get(node.id())).filter(node -> node.status() == Status.SUCCEEDED)
                    .map(NodeResult::output).findFirst().orElse(NullNode.instance);
            return new Result(output.deepCopy(), Collections.unmodifiableMap(new LinkedHashMap<>(finished)));
        }

        private void schedule(ExecutorCompletionService<Complete> completions, long deadline) {
            // Cancel ready exclusive losers before offering them to a worker, including with maxParallel=1.
            for (var join : definition.joins.entrySet()) {
                String id = join.getKey();
                if (!join.getValue().any() || join.getValue().shared() || finished.containsKey(id) || isRunning(id)) continue;
                var ready = readiness(id);
                if (ready.winner() != null) abandonExclusive(id, ready.winner());
            }
            for (var node : definition.nodes) {
                if (finished.containsKey(node.id()) || isRunning(node.id())) continue;
                var ready = readiness(node.id());
                switch (ready.action()) {
                    case WAIT -> {}
                    case SKIPPED -> settle(node, Status.SKIPPED, NullNode.instance, null, null);
                    case FAILED -> settleFailure(node, null, failure("FLOW_DEPENDENCY_FAILED"));
                    case RUN -> {
                        if (ready.winner() != null && !definition.joins.get(node.id()).shared()) {
                            abandonExclusive(node.id(), ready.winner());
                        }
                        if (running.size() >= definition.parallelism) continue;
                        if ("AGENT".equals(node.type()) && ++agentEntries > MAX_AGENT_ENTRIES) throw failure("BUDGET_DEPTH");
                        var scope = scope(node.id(), ready.winner());
                        events.nodeStarted(node.id(), node.type());
                        var task = completions.submit(() -> {
                            try {
                                return new Complete(invoke(node, scope), null);
                            } catch (RuntimeException failed) {
                                return new Complete(null, failed);
                            }
                        });
                        running.put(task, new Work(node, ready.winner(),
                                Math.min(deadline, System.nanoTime() + node.timeoutNanos())));
                    }
                }
            }
        }

        private boolean isRunning(String id) {
            return running.values().stream().anyMatch(work -> work.node().id().equals(id));
        }

        private Ready readiness(String id) {
            var incoming = definition.incoming.get(id);
            if (incoming.isEmpty()) return new Ready(Readiness.RUN, null);
            var join = definition.joins.getOrDefault(id, new Join(false, true, false));
            var states = new LinkedHashMap<String, Status>();
            for (var edge : incoming) {
                var result = finished.get(edge.from());
                if (result != null) states.put(edge.from(), edgeStatus(edge, result));
            }
            if (join.any() && states.containsValue(Status.SUCCEEDED)) {
                String winner = finished.keySet().stream()
                        .filter(parent -> states.get(parent) == Status.SUCCEEDED && finished.get(parent).status() == Status.SUCCEEDED)
                        .findFirst().orElse(null);
                return new Ready(Readiness.RUN, winner);
            }
            if (states.size() != incoming.size()) return new Ready(Readiness.WAIT, null);
            if (states.values().stream().allMatch(state -> state == Status.FAILED)) return new Ready(Readiness.FAILED, null);
            if (join.any()) return new Ready(Readiness.SKIPPED, null);
            if (states.containsValue(Status.FAILED)) return new Ready(Readiness.FAILED, null);
            boolean acceptable = states.values().stream().allMatch(state -> state == Status.SUCCEEDED
                    || join.skipPass() && state == Status.SKIPPED);
            return new Ready(acceptable && states.containsValue(Status.SUCCEEDED) ? Readiness.RUN : Readiness.SKIPPED, null);
        }

        private Status edgeStatus(Edge edge, NodeResult result) {
            if (edge.error()) return result.status() == Status.FAILED ? Status.SUCCEEDED : Status.SKIPPED;
            var source = definition.byId.get(edge.from());
            if ("CONDITION".equals(source.type()) && result.status() == Status.SUCCEEDED
                    && !edge.to().equals(result.output().path("selected").asText())) return Status.SKIPPED;
            if (result.status() == Status.FAILED && source.policy() == FailurePolicy.ERROR_EDGE) return Status.SKIPPED;
            return result.status();
        }

        private void abandonExclusive(String join, String winner) {
            for (var edge : definition.incoming.get(join)) {
                String branch = edge.from();
                if (winner.equals(branch) || finished.containsKey(branch) || !exclusive(branch, join, definition.outgoing)) continue;
                var task = running.entrySet().stream().filter(entry -> entry.getValue().node().id().equals(branch))
                        .map(Map.Entry::getKey).findFirst().orElse(null);
                if (task != null) {
                    running.remove(task);
                    task.cancel(true);
                }
                settle(definition.byId.get(branch), Status.ABANDONED, NullNode.instance, null, null);
            }
        }

        private ObjectNode scope(String node, String winner) {
            var object = VALUES.objectNode();
            object.set("input", inputs.deepCopy());
            object.set("context", context.deepCopy());
            var parents = definition.incoming.get(node);
            for (var entry : finished.entrySet()) {
                String id = entry.getKey();
                if (winner != null && !winner.equals(id) && parents.stream().anyMatch(edge -> edge.from().equals(id))) continue;
                var result = entry.getValue();
                var source = object.putObject(id);
                source.set("output", result.output().deepCopy());
                source.set("error", result.failureCode() == null ? NullNode.instance : error(result.failureCode()));
                if (result.status() == Status.FAILED && parents.stream().anyMatch(edge -> edge.error() && edge.from().equals(id))) {
                    object.set("error", error(result.failureCode()));
                }
            }
            return object;
        }

        private static JsonNode error(String code) {
            return VALUES.objectNode().put("code", code).put("semantic", code).put("message", "Frozen flow node failed");
        }

        private JsonNode invoke(Node node, JsonNode scope) {
            JsonNode arguments = node.definition().has("args")
                    ? FrozenFlowValues.resolve(node.definition().path("args"), scope) : VALUES.objectNode();
            JsonNode output = switch (node.type()) {
                case "START" -> inputs.deepCopy();
                case "END" -> {
                    if (definition.outputs.isEmpty()) yield arguments;
                    var outputs = VALUES.objectNode();
                    for (var field : definition.outputs) {
                        outputs.set(field.name(), FrozenFlowValues.resolve(field.from(), scope));
                    }
                    yield outputs;
                }
                case "CODE" -> node.code().evaluate(scope);
                case "CONDITION" -> {
                    String selected = "";
                    for (var branch : node.branches()) {
                        if (branch.when() == null || VALUES.booleanNode(true).equals(branch.when().evaluate(scope))) {
                            selected = branch.to();
                            break;
                        }
                    }
                    yield VALUES.objectNode().put("selected", selected);
                }
                case "SKILL" -> ports.skills().invoke(new NodeCall(node.id(), node.type(), node.definition().deepCopy(), arguments));
                case "LLM", "AGENT" -> modelNode(node, arguments);
                case "RETRIEVE" -> retrieve(node, arguments);
                default -> throw failure("FLOW_NODE_UNSUPPORTED");
            };
            if (output == null) throw failure("FLOW_OUTPUT_INVALID");
            var declaration = node.definition().path("output");
            if (declaration.isEmpty()) return output;
            var mapped = VALUES.objectNode();
            declaration.properties().forEach(field -> mapped.set(field.getKey(), FrozenFlowValues.path(output, field.getValue().asText())));
            return mapped;
        }

        private JsonNode retrieve(Node node, JsonNode arguments) {
            var query = arguments.path("query");
            var limit = arguments.path("limit");
            if (!query.isTextual() || query.textValue().isBlank() || query.textValue().length() > 256
                    || !limit.isMissingNode() && (!limit.isIntegralNumber() || !limit.canConvertToInt()
                       || limit.intValue() < 1 || limit.intValue() > 20)) throw failure("FLOW_RETRIEVAL_INPUT_INVALID");
            return ports.retrieval().retrieve(new NodeCall(node.id(), node.type(), node.definition().deepCopy(), arguments));
        }

        private JsonNode modelNode(Node node, JsonNode arguments) {
            var turn = ports.models().bind(new NodeCall(node.id(), node.type(), node.definition().deepCopy(), arguments));
            if (turn == null || turn.definition() == null) throw failure("FLOW_MODEL_BINDING_INVALID");
            boolean agent = "AGENT".equals(node.type());
            if (turn.definition().maxRounds() > MAX_AGENT_ROUNDS || !agent && !turn.definition().tools().isEmpty()) {
                throw failure("FLOW_MODEL_BINDING_INVALID");
            }
            return ChatExecution.run(turn.definition(), turn.messages(), turn.model(), turn.tools(), new ChatExecution.Events() {},
                    ignored -> {});
        }

        private void settleFailure(Node node, String winner, RuntimeException failed) {
            String message = failed.getMessage();
            String code = message != null && message.matches("[A-Z][A-Z0-9_]{1,95}") ? message : "FLOW_NODE_FAILED";
            if (failed instanceof Stop || ADMISSION_FAILURES.contains(code) || code.startsWith("CONFIRMATION_")
                    || code.startsWith("INTENT_")) {
                settle(node, Status.FAILED, NullNode.instance, winner, code);
                throw failed;
            }
            if (node.policy() == FailurePolicy.DEFAULT_VALUE) settle(node, Status.SUCCEEDED, node.defaultValue(), winner, code);
            else {
                settle(node, Status.FAILED, NullNode.instance, winner, code);
                if (node.policy() == FailurePolicy.TERMINATE) throw failed;
            }
        }

        private void settle(Node node, Status status, JsonNode output, String winner, String failureCode) {
            var result = new NodeResult(status, output.deepCopy(), winner, failureCode);
            finished.put(node.id(), result);
            events.nodeSettled(node.id(), node.type(), new NodeResult(status, output.deepCopy(), winner, failureCode));
        }
    }

    private static IllegalArgumentException invalidGraph() {
        return failure("FLOW_DEFINITION_INVALID");
    }

    private static IllegalArgumentException failure(String code) {
        return new IllegalArgumentException(code);
    }
}
