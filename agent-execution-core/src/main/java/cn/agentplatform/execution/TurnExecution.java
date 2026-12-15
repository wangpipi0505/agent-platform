package cn.agentplatform.execution;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;

/** Orders input leases, turn events and execution without owning their deployment adapters. */
public final class TurnExecution {
    public enum Outcome { COMPLETED, ABORTED, INTERRUPTED }

    public interface Inputs<C> {
        C claim();
        void consume(C claim);
    }

    public interface Events {
        void start();
        void finish(Outcome outcome);
    }

    private TurnExecution() {}

    public static <C> JsonNode run(boolean cancelled, Inputs<C> inputs, Events events,
            Supplier<JsonNode> prepare, UnaryOperator<JsonNode> step) {
        if (cancelled) {
            events.finish(Outcome.ABORTED);
            return null;
        }

        C claim = inputs.claim();
        events.start();
        JsonNode effective = prepare.get();
        JsonNode result;
        try {
            result = step.apply(effective);
        } catch (RuntimeException failure) {
            // Keep the input claim recoverable when a step interrupts the turn.
            events.finish(Outcome.INTERRUPTED);
            throw failure;
        }
        events.finish(Outcome.COMPLETED);
        inputs.consume(claim);
        return result;
    }
}
