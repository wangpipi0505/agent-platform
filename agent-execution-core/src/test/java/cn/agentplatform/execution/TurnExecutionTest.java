package cn.agentplatform.execution;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.TextNode;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

class TurnExecutionTest {
    @Test
    void consumesInputAfterTheCompletedEvent() {
        var trace = new RecordedTurn();
        var output = TextNode.valueOf("output");

        var result = trace.run(false, input -> {
            assertEquals("prepared", input.asText());
            trace.events.add("step");
            return output;
        });

        assertSame(output, result);
        assertEquals(List.of("claim", "start", "prepare", "step", "COMPLETED", "consume"), trace.events);
    }

    @Test
    void endsACancelledTurnWithoutClaimingOrDispatching() {
        var trace = new RecordedTurn();

        assertNull(trace.run(true, input -> {
            throw new AssertionError("Cancelled turn ran a step");
        }));

        assertEquals(List.of("ABORTED"), trace.events);
    }

    @Test
    void retainsInputAfterAnInterruptedStepAndPropagatesTheOriginalFailure() {
        var trace = new RecordedTurn();
        var failure = new IllegalStateException("provider interrupted");

        var thrown = assertThrows(IllegalStateException.class, () -> trace.run(false, input -> {
            trace.events.add("step");
            throw failure;
        }));

        assertSame(failure, thrown);
        assertEquals(List.of("claim", "start", "prepare", "step", "INTERRUPTED"), trace.events);
    }

    private static final class RecordedTurn implements TurnExecution.Inputs<String>, TurnExecution.Events {
        private final List<String> events = new ArrayList<>();

        JsonNode run(boolean cancelled, java.util.function.UnaryOperator<JsonNode> step) {
            return TurnExecution.run(cancelled, this, this, () -> {
                events.add("prepare");
                return TextNode.valueOf("prepared");
            }, step);
        }

        @Override
        public String claim() {
            events.add("claim");
            return "claim-token";
        }

        @Override
        public void consume(String claim) {
            assertEquals("claim-token", claim);
            events.add("consume");
        }

        @Override
        public void start() {
            events.add("start");
        }

        @Override
        public void finish(TurnExecution.Outcome outcome) {
            events.add(outcome.name());
        }
    }
}
