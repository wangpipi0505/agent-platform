package cn.agentplatform.execution;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

@Timeout(10)
class FrozenFlowExecutionTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final FrozenFlowExecution.Events NO_EVENTS = new FrozenFlowExecution.Events() {};

    @Test
    void frozenConditionLaunchesOnlySelectedAgentAndRunsItsBoundedToolLoop() throws Exception {
        var definition = compile(
                """
                [{"id":"start","type":"START"},
                 {"id":"choose","type":"CONDITION","branches":[
                    {"when":"${input.score} > 3 && !isEmpty(${input.question})","to":"child"},
                    {"else":"empty"}]},
                 {"id":"child","type":"AGENT","args":{"question":"${input.question}"}},
                 {"id":"empty","type":"CODE","expression":"'no child'"},
                 {"id":"end","type":"END"}]
                """,
                """
                [{"from":"start","to":"choose"},{"from":"choose","to":"child","when":"matched"},
                 {"from":"choose","to":"empty","when":"else"},{"from":"child","to":"end"},{"from":"empty","to":"end"}]
                """,
                """
                [{"name":"score","type":"NUMBER","required":true},{"name":"question","type":"STRING","required":true}]
                """,
                """
                [{"name":"summary","from":"${child.output.text}"},{"name":"fallback","from":"${empty.output}"}]
                """, "[]");
        var rounds = new AtomicInteger();
        var calls = new AtomicInteger();
        var childStarts = new AtomicInteger();
        var ports = new FrozenFlowExecution.Ports(
                ignored -> { throw new AssertionError("A graph skill was not expected"); },
                node -> {
                    assertEquals("child", node.id());
                    assertEquals("release data", node.arguments().path("question").asText());
                    childStarts.incrementAndGet();
                    return new FrozenFlowExecution.AgentTurn(
                            new ChatExecution.Definition("primary", Set.of("chat", "tools"),
                                    Map.of("local-lookup", declaration("local-lookup")), 3),
                            List.of(Map.of("role", "user", "content", "release data")),
                            (round, request, partial) -> {
                                rounds.incrementAndGet();
                                if (round == 0) {
                                    assertEquals(1, request.tools().size());
                                    return toolCall("look-1", "local-lookup", "release");
                                }
                                assertTrue(request.messages().getLast().get("content").toString().contains("observed"));
                                return answer("authorized summary");
                            },
                            invocation -> {
                                assertEquals("local-lookup", invocation.name());
                                calls.incrementAndGet();
                                return JSON.createObjectNode().put("observed", "sample");
                            });
                });

        var result = run(definition, JSON.createObjectNode().put("score", 4).put("question", "release data"), ports);
        assertEquals("authorized summary", result.output().path("summary").asText());
        assertTrue(result.output().path("fallback").isNull());
        assertEquals(FrozenFlowExecution.Status.SKIPPED, result.nodes().get("empty").status());
        assertEquals(1, childStarts.get());
        assertEquals(2, rounds.get());
        assertEquals(1, calls.get());

        var other = run(definition, JSON.createObjectNode().put("score", 1).put("question", "release data"), ports);
        assertEquals("no child", other.output().path("fallback").asText());
        assertEquals(FrozenFlowExecution.Status.SKIPPED, other.nodes().get("child").status());
        assertEquals(1, childStarts.get());
    }

    @Test
    void sharedAnyJoinStartsOnFirstSuccessAndDoesNotCancelAnIndependentConsumer() throws Exception {
        var definition = compile(
                """
                [{"id":"start","type":"START"},
                 {"id":"first","type":"SKILL","skillRef":{"code":"fast","version":1},"args":{"value":"${input.value}"}},
                 {"id":"second","type":"SKILL","skillRef":{"code":"slow","version":2},"args":{"value":"${input.value}"}},
                 {"id":"join","type":"SKILL","skillRef":{"code":"consume-fast","version":1}},
                 {"id":"independent","type":"CODE","expression":"size(${second.output.list})"},
                 {"id":"end","type":"END"}]
                """,
                """
                [{"from":"start","to":"first"},{"from":"start","to":"second"},{"from":"first","to":"join"},
                 {"from":"second","to":"join"},{"from":"second","to":"independent"},
                 {"from":"join","to":"end"},{"from":"independent","to":"end"}]
                """,
                "[]",
                """
                [{"name":"chosen","from":"${join.output.result}"},{"name":"independentSize","from":"${independent.output}"}]
                """,
                """
                [{"nodeId":"join","semantics":"ANY","allowSharedUpstream":true}]
                """);
        var parallelStarted = new CountDownLatch(2);
        var joined = new CountDownLatch(1);
        var ports = new FrozenFlowExecution.Ports(node -> switch (node.id()) {
            case "first" -> {
                parallelStarted.countDown();
                await(parallelStarted);
                yield JSON.createObjectNode().put("result", node.arguments().path("value").asText());
            }
            case "second" -> {
                assertEquals(2, node.definition().path("skillRef").path("version").intValue());
                parallelStarted.countDown();
                await(parallelStarted);
                await(joined);
                yield JSON.createObjectNode().set("list", JSON.createArrayNode().add(1).add(2));
            }
            case "join" -> {
                joined.countDown();
                yield JSON.createObjectNode().put("result", "first completion");
            }
            default -> throw new AssertionError(node.id());
        }, ignored -> { throw new AssertionError("The model was not expected"); });

        var result = run(definition, JSON.createObjectNode().put("value", "fixture"), ports);
        assertEquals("first completion", result.output().path("chosen").asText());
        assertEquals(2, result.output().path("independentSize").intValue());
        assertEquals("first", result.nodes().get("join").winner());
        assertEquals(FrozenFlowExecution.Status.SUCCEEDED, result.nodes().get("second").status());
    }

    @Test
    void rejectsCyclesAndUnsupportedExecutableNodesBeforePortsAreUsed() throws Exception {
        var cycle = graph(
                """
                [{"id":"start","type":"START"},{"id":"work","type":"CODE","expression":"1 + 2"},
                 {"id":"end","type":"END"}]
                """, """
                [{"from":"start","to":"work"},{"from":"work","to":"work"},{"from":"work","to":"end"}]
                """, "[]", "[]", "[]");
        assertEquals("FLOW_DAG_REQUIRED", rejected(() -> FrozenFlowExecution.compile(cycle)));
        var unsupported = graph(
                """
                [{"id":"start","type":"START"},{"id":"work","type":"CONFIRM"},{"id":"end","type":"END"}]
                """,
                """
                [{"from":"start","to":"work"},{"from":"work","to":"end"}]
                """, "[]", "[]", "[]");
        assertEquals("FLOW_NODE_UNSUPPORTED", rejected(() -> FrozenFlowExecution.compile(unsupported)));
        ((ObjectNode) unsupported.path("nodes").get(1)).put("type", "CODE").put("expression", "unsupported(3)");
        assertEquals("FLOW_EXPRESSION_INVALID", rejected(() -> FrozenFlowExecution.compile(unsupported)));
    }

    @Test
    void refusesAnAgentToolOutsideItsDeclaredScopeWithoutInvokingThePort() throws Exception {
        var definition = compile(
                """
                [{"id":"start","type":"START"},{"id":"child","type":"AGENT"},{"id":"end","type":"END"}]
                """,
                """
                [{"from":"start","to":"child"},{"from":"child","to":"end"}]
                """, "[]", "[]", "[]");
        var called = new AtomicInteger();
        var ports = new FrozenFlowExecution.Ports(ignored -> { throw new AssertionError("unexpected skill"); },
                ignored -> new FrozenFlowExecution.AgentTurn(
                        new ChatExecution.Definition("primary", Set.of("chat", "tools"),
                                Map.of("allowed", declaration("allowed")), 2), List.of(),
                        (round, request, output) -> toolCall("disallowed-1", "outside", "ignored"),
                        invocation -> {
                            called.incrementAndGet();
                            throw new AssertionError("a denied tool reached the port");
                        }));
        assertEquals("TOOL_NOT_DECLARED", rejected(() -> run(definition, JSON.createObjectNode(), ports)));
        assertEquals(0, called.get());
    }

    @Test
    void preservesErrorEdgeAndStopsAnUnresolvedWriteEvenWhenADefaultIsDeclared() throws Exception {
        var declaration = graph(
                """
                [{"id":"start","type":"START"},
                 {"id":"tool","type":"SKILL","skillRef":{"code":"fixture","version":3},
                  "errorPolicy":{"onFail":"ERROR_EDGE","errorEdgeTo":"recover"}},
                 {"id":"normal","type":"CODE","expression":"'normal'"},
                 {"id":"recover","type":"CODE","expression":"${error.code}"},
                 {"id":"end","type":"END"}]
                """,
                """
                [{"from":"start","to":"tool"},{"from":"tool","to":"normal"},{"from":"tool","to":"recover","when":"ERROR"},
                 {"from":"normal","to":"end"},{"from":"recover","to":"end"}]
                """, "[]", """
                [{"name":"reason","from":"${recover.output}"}]
                """, "[]");
        var result = run(FrozenFlowExecution.compile(declaration), JSON.createObjectNode(), new FrozenFlowExecution.Ports(
                node -> { throw new IllegalArgumentException("TOOL_RESPONSE_UNAVAILABLE"); },
                ignored -> { throw new AssertionError("The model was not expected"); }));
        assertEquals("TOOL_RESPONSE_UNAVAILABLE", result.output().path("reason").asText());
        assertEquals(FrozenFlowExecution.Status.SKIPPED, result.nodes().get("normal").status());

        var blocked = compile(
                """
                [{"id":"start","type":"START"},
                 {"id":"tool","type":"SKILL","skillRef":{"code":"fixture","version":3},
                  "errorPolicy":{"onFail":"DEFAULT_VALUE","defaultValue":{"fallBack":true}}},
                 {"id":"other","type":"SKILL","skillRef":{"code":"another","version":1}},
                 {"id":"end","type":"END"}]
                """,
                """
                [{"from":"start","to":"tool"},{"from":"tool","to":"other"},{"from":"other","to":"end"}]
                """, "[]", "[]", "[]");
        var attempted = new AtomicInteger();
        for (String code : List.of("WRITE_OUTCOME_UNKNOWN", "TOOL_GRANT_DENIED", "TOOL_GRANT_EXPIRED", "UNPLANNED_TOOL_CALL")) {
            assertEquals(code, rejected(() -> run(blocked, JSON.createObjectNode(),
                    new FrozenFlowExecution.Ports(node -> {
                        if ("tool".equals(node.id())) throw new IllegalArgumentException(code);
                        attempted.incrementAndGet();
                        return JSON.createObjectNode();
                    }, ignored -> { throw new AssertionError("The model was not expected"); }))));
        }
        assertEquals(0, attempted.get());
    }

    @Test
    void rejectsParallelOutputAliasesAndOnlyCancelsAnExclusiveAnyLoser() throws Exception {
        var conflicting = graph(
                """
                [{"id":"start","type":"START"},
                 {"id":"left","type":"CODE","expression":"1","output":{"value":"$"}},
                 {"id":"right","type":"CODE","expression":"2","output":{"value":"$"}},
                 {"id":"end","type":"END"}]
                """, """
                [{"from":"start","to":"left"},{"from":"start","to":"right"},
                 {"from":"left","to":"end"},{"from":"right","to":"end"}]
                """, "[]", "[]", "[]");
        assertEquals("FLOW_PARALLEL_OUTPUT_WRITE", rejected(() -> FrozenFlowExecution.compile(conflicting)));

        var definition = compile(
                """
                [{"id":"start","type":"START"},
                 {"id":"first","type":"SKILL","skillRef":{"code":"fast","version":1}},
                 {"id":"second","type":"SKILL","skillRef":{"code":"slow","version":1}},
                 {"id":"end","type":"END"}]
                """, """
                [{"from":"start","to":"first"},{"from":"start","to":"second"},
                 {"from":"first","to":"end"},{"from":"second","to":"end"}]
                """, "[]", """
                [{"name":"chosen","from":"${first.output.value}"},{"name":"ignored","from":"${second.output.value}"}]
                """, """
                [{"nodeId":"end","semantics":"ANY"}]
                """);
        var slowStarted = new CountDownLatch(1);
        var slowCancelled = new CountDownLatch(1);
        var result = run(definition, JSON.createObjectNode(), new FrozenFlowExecution.Ports(node -> {
            if ("first".equals(node.id())) {
                await(slowStarted);
                return JSON.createObjectNode().put("value", "chosen");
            }
            slowStarted.countDown();
            try {
                new CountDownLatch(1).await();
                throw new AssertionError("Exclusive path should be cancelled");
            } catch (InterruptedException abandoned) {
                slowCancelled.countDown();
                return JSON.createObjectNode().put("value", "late value must not replace winner");
            }
        }, ignored -> { throw new AssertionError("The model was not expected"); }));
        await(slowCancelled);
        assertEquals("chosen", result.output().path("chosen").asText());
        assertTrue(result.output().path("ignored").isNull());
        assertEquals("first", result.nodes().get("end").winner());
        assertEquals(FrozenFlowExecution.Status.ABANDONED, result.nodes().get("second").status());
    }

    @Test
    void rejectsUnboundOrExternalRetrievalAndOnlyPassesQueryArgumentsToAnExplicitLocalPort() throws Exception {
        var graph = graph(
                """
                [{"id":"start","type":"START"},{"id":"prepare","type":"SKILL","skillRef":{"code":"fixture","version":1}},
                 {"id":"memory","type":"RETRIEVE","args":{"query":"${input.question}","limit":3}},
                 {"id":"end","type":"END"}]
                """,
                """
                [{"from":"start","to":"prepare"},{"from":"prepare","to":"memory"},{"from":"memory","to":"end"}]
                """, """
                [{"name":"question","type":"STRING","required":true}]
                """, """
                [{"name":"matched","from":"${memory.output.items}"}]
                """, "[]");
        var prepared = new AtomicInteger();
        var ports = new FrozenFlowExecution.Ports(node -> {
            prepared.incrementAndGet();
            return JSON.createObjectNode();
        }, node -> { throw new AssertionError("The model was not expected"); });
        var definition = FrozenFlowExecution.compile(graph);
        var input = JSON.createObjectNode().put("question", "local query");
        assertEquals("FLOW_RETRIEVAL_UNAVAILABLE", rejected(() -> run(definition, input, ports)));
        assertEquals(0, prepared.get());

        var local = new FrozenFlowExecution.Ports(ports.skills(), ports.models(), node -> {
            assertEquals("memory", node.id());
            assertEquals("local query", node.arguments().path("query").asText());
            assertEquals(3, node.arguments().path("limit").asInt());
            var output = JSON.createObjectNode();
            output.putArray("items").add("only session-local evidence");
            return output;
        });
        var result = run(definition, input, local);
        assertEquals("only session-local evidence", result.output().path("matched").path(0).asText());
        assertEquals(1, prepared.get());

        var retrieve = (ObjectNode) graph.path("nodes").get(2);
        ((ObjectNode) retrieve.path("args")).put("sessionId", "untrusted-target");
        assertEquals("FLOW_RETRIEVAL_UNSUPPORTED", rejected(() -> FrozenFlowExecution.compile(graph)));
        ((ObjectNode) retrieve.path("args")).remove("sessionId");
        retrieve.putObject("skillRef").put("code", "external-retriever").put("version", 1);
        assertEquals("FLOW_RETRIEVAL_UNSUPPORTED", rejected(() -> FrozenFlowExecution.compile(graph)));
    }

    private static FrozenFlowExecution.Definition compile(String nodes, String edges, String inputs,
                                                           String outputs, String joins) throws Exception {
        return FrozenFlowExecution.compile(graph(nodes, edges, inputs, outputs, joins));
    }

    private static ObjectNode graph(String nodes, String edges, String inputs, String outputs, String joins) throws Exception {
        var graph = JSON.createObjectNode().put("definitionVersion", "1.0").put("trigger", "TASK").put("entry", "start");
        graph.set("nodes", JSON.readTree(nodes));
        graph.set("edges", JSON.readTree(edges));
        graph.set("inputs", JSON.readTree(inputs));
        graph.set("outputs", JSON.readTree(outputs));
        graph.set("joins", JSON.readTree(joins));
        graph.putObject("executionRules").put("parallel", true).put("maxParallel", 2).put("cyclesForbidden", true);
        return graph;
    }

    private static FrozenFlowExecution.Result run(FrozenFlowExecution.Definition definition, JsonNode input,
                                                  FrozenFlowExecution.Ports ports) {
        return FrozenFlowExecution.run(definition, input, JSON.createObjectNode(), ports, NO_EVENTS);
    }

    private static JsonNode declaration(String name) {
        var declaration = JSON.createObjectNode().put("type", "function");
        declaration.putObject("function").put("name", name).putObject("parameters").put("type", "object");
        return declaration;
    }

    private static ObjectNode answer(String text) {
        var result = JSON.createObjectNode().put("text", text);
        result.putArray("toolCalls");
        return result;
    }

    private static JsonNode toolCall(String id, String name, String query) {
        var result = answer("");
        ((ArrayNode) result.get("toolCalls")).addObject().put("id", id).put("name", name)
                .putObject("arguments").put("query", query);
        return result;
    }

    private static void await(CountDownLatch latch) {
        try {
            assertTrue(latch.await(3, TimeUnit.SECONDS), "parallel dependency did not become ready");
        } catch (InterruptedException cancelled) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(cancelled);
        }
    }

    private static String rejected(org.junit.jupiter.api.function.Executable action) {
        return assertThrows(IllegalArgumentException.class, action).getMessage();
    }
}
