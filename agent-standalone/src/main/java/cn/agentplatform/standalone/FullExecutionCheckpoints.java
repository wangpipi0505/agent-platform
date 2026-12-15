package cn.agentplatform.standalone;

import static java.nio.charset.StandardCharsets.UTF_8;

import cn.agentplatform.bundle.BundleVerifier.SkillIdentity;
import cn.agentplatform.execution.ChatExecution;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.sql.SQLException;
import java.util.Objects;
import java.util.Optional;

/** Reuses model turns and read-only results within one leased full task. */
final class FullExecutionCheckpoints {
    private static final ObjectMapper JSON = new ObjectMapper();
    private final FullTaskJournal journal;
    private final FullTaskJournal.Lease lease;
    private final String runId;
    private final String modelBindingDigest;
    private final FullWriteDispatch writes;

    @FunctionalInterface
    interface ReadOnlyCall {
        JsonNode read() throws IOException, InterruptedException;
    }

    FullExecutionCheckpoints(FullTaskJournal journal, FullTaskJournal.Lease lease, String runId, String modelBindingDigest) {
        this(journal, lease, runId, modelBindingDigest, null);
    }

    FullExecutionCheckpoints(FullTaskJournal journal, FullTaskJournal.Lease lease, String runId, String modelBindingDigest,
                             FullWriteDispatch writes) {
        this.journal = Objects.requireNonNull(journal);
        this.lease = Objects.requireNonNull(lease);
        if (runId == null || runId.isBlank() || modelBindingDigest == null || !modelBindingDigest.matches("sha256:[a-f0-9]{64}")) {
            throw rejected("FULL_CHECKPOINT_SCOPE_INVALID", "A full run and a model binding digest are required");
        }
        this.runId = runId;
        this.modelBindingDigest = modelBindingDigest;
        this.writes = writes;
    }

    FullTaskJournal.Lease lease() {
        return lease;
    }

    void requireScope(String releaseId, String user, String run) {
        var scope = lease.task().scope();
        if (!scope.releaseId().equals(releaseId) || !scope.userKey().equals(user) || !runId.equals(run)) {
            throw rejected("FULL_CHECKPOINT_SCOPE_INVALID", "The leased task does not belong to this run");
        }
    }

    ChatExecution.ModelPort model(RuntimeExecution.Context context, String phase, Runnable authorize,
                                  ChatExecution.ModelPort delegate) {
        requireScope(context.releaseId(), context.user(), context.run());
        return (round, request, chunks) -> {
            authorize.run();
            String step = stepId(context, "model", phase + ":" + round);
            var key = JSON.createObjectNode().put("bindingDigest", modelBindingDigest).put("slot", request.slot());
            key.set("capabilities", JSON.valueToTree(request.requiredCapabilities().stream().sorted().toList()));
            key.set("messages", JSON.valueToTree(request.messages()));
            key.set("tools", JSON.valueToTree(request.tools()));
            String inputDigest = ConfirmedWrites.argumentsDigest(key);
            var cached = lookup(step, inputDigest);
            authorize.run();
            if (cached.isPresent()) return cached.orElseThrow();
            var answer = delegate.complete(round, request, chunks);
            if (answer == null || !answer.path("text").isTextual() || !answer.path("toolCalls").isArray()) {
                return answer;
            }
            return record(step, inputDigest, answer);
        };
    }

    JsonNode readTool(RuntimeExecution.Context context, SkillIdentity skill, LocalTools.Prepared prepared, String callId,
                      Runnable authorize, ReadOnlyCall call) throws IOException, InterruptedException {
        requireScope(context.releaseId(), context.user(), context.run());
        if (prepared.owner().sideEffect() || skill == null || !skill.code().equals(prepared.owner().code())) {
            throw rejected("FULL_CHECKPOINT_SCOPE_INVALID", "A read checkpoint requires an exact read-only skill binding");
        }
        authorize.run();
        String step = stepId(context, "read", callId);
        var key = JSON.createObjectNode().put("skill", skill.planReference())
                .put("destination", prepared.destination().toASCIIString());
        key.set("arguments", prepared.arguments());
        String digest = ConfirmedWrites.argumentsDigest(key);
        var cached = lookup(step, digest);
        authorize.run();
        if (cached.isPresent()) return cached.orElseThrow();
        return record(step, digest, call.read());
    }

    JsonNode writeTool(RuntimeExecution.Context context, LocalTools.Tool tool, LocalTools.Prepared prepared,
                       String callId, SkillIdentity skill) {
        requireScope(context.releaseId(), context.user(), context.run());
        if (writes == null) {
            throw rejected("FULL_WRITE_ADAPTER_REQUIRED", "A full task write requires the confirmed journal dispatch adapter");
        }
        return writes.dispatch(lease, context, tool, prepared, callId, skill);
    }

    private static String stepId(RuntimeExecution.Context context, String kind, String label) {
        String identity = context.turn() + "\n" + kind + "\n" + label;
        return kind + "-" + ConfirmedWrites.digest(identity.getBytes(UTF_8)).substring("sha256:".length());
    }

    private Optional<JsonNode> lookup(String step, String inputDigest) {
        try {
            return journal.checkpoint(lease, step, inputDigest);
        } catch (SQLException unavailable) {
            throw unavailable();
        }
    }

    private JsonNode record(String step, String inputDigest, JsonNode result) {
        if (Thread.currentThread().isInterrupted()) {
            throw rejected("FULL_CHECKPOINT_INTERRUPTED", "The interrupted step cannot publish a checkpoint");
        }
        try {
            journal.saveCheckpoint(lease, step, inputDigest, result);
            // JSONB may normalize field order and numbers. Every transcript uses the same committed form.
            return journal.checkpoint(lease, step, inputDigest).orElseThrow(FullExecutionCheckpoints::unavailable);
        } catch (SQLException unavailable) {
            throw unavailable();
        }
    }

    private static InstallRejected unavailable() {
        return rejected("FULL_CHECKPOINT_UNAVAILABLE", "The full task checkpoint store is unavailable");
    }

    private static InstallRejected rejected(String code, String message) {
        return new InstallRejected(code, message);
    }
}
