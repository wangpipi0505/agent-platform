package cn.agentplatform.standalone;

import cn.agentplatform.execution.ChatExecution;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.function.Consumer;

/** A deployment-owned fallback order whose inputs are fixed for the life of a run. */
final class FullModelRoute implements ChatExecution.ModelPort {
    private final List<RuntimeModels.ActiveModel> models;
    private final String digest;

    FullModelRoute(List<RuntimeModels.ActiveModel> models) {
        this.models = List.copyOf(models);
        var identity = new ObjectMapper().valueToTree(this.models.stream()
                .map(model -> List.of(model.id(), model.digest())).toList());
        digest = ConfirmedWrites.digest(identity.toString().getBytes(StandardCharsets.UTF_8));
    }

    String primaryId() {
        return models.getFirst().id();
    }

    String digest() {
        return digest;
    }

    ChatExecution.ModelPort client() {
        return this;
    }

    void probe() throws IOException {
        for (int i = 0; i < models.size(); i++) {
            try {
                models.get(i).client().probe();
                return;
            } catch (InstallRejected failure) {
                if (i == models.size() - 1 || !retryable(failure)) throw failure;
            }
        }
        throw new IllegalStateException("A full route requires a default model");
    }

    @Override
    public JsonNode complete(int round, ChatExecution.ModelRequest request, Consumer<String> chunks) {
        for (int i = 0; i < models.size(); i++) {
            var model = models.get(i);
            boolean[] emitted = {false};
            try {
                var result = (ObjectNode) model.client().complete(round, request, chunk -> {
                    emitted[0] = true;
                    chunks.accept(chunk);
                });
                return result.put("actualConnectionId", model.id());
            } catch (InstallRejected failure) {
                // Keep a provider choice once it has emitted output for this round.
                if (emitted[0] || i == models.size() - 1 || !retryable(failure)) throw failure;
            }
        }
        throw new IllegalStateException("A full route requires a default model");
    }

    private static boolean retryable(InstallRejected failure) {
        if ("MODEL_CONNECTION_UNAVAILABLE".equals(failure.code())) return true;
        int status = failure.upstreamStatus();
        return "MODEL_HTTP_FAILED".equals(failure.code()) && (status == 429 || status >= 500 && status <= 599);
    }
}
