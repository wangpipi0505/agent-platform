package cn.agentplatform.standalone;

import static java.nio.charset.StandardCharsets.UTF_8;

import cn.agentplatform.bundle.BundleVerifier.SkillIdentity;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.Console;
import java.io.IOException;
import java.nio.file.Path;
import java.sql.SQLException;
import java.time.Clock;
import java.util.List;
import java.util.Objects;

/** Full writes consume a PostgreSQL review fact and a one-use dispatch permit before entering the tool adapter. */
final class FullWriteDispatch {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final long REVIEW_POLL_MILLIS = 180;
    private static final String NOT_SENT_PROOF = ConfirmedWrites.digest("full-local-refusal-before-transport-v1".getBytes(UTF_8));

    private final FullTaskJournal journal;
    private final FullWriteApprovals reviews;
    private final String tenant;
    private final String app;
    private final Clock clock;
    private final ConfirmedWrites.Admission admission;

    private record Invocation(FullTaskJournal.Lease lease, String step, String argumentsDigest,
                              FullTaskJournal.WriteAction action, ObjectNode binding, LocalTools.Prepared request) {}

    record Summary(long dispatched, long unknown) {}

    FullWriteDispatch(FullTaskJournal journal, WriteApproval approval, String tenant, String app, Clock clock,
                      ConfirmedWrites.Admission admission) {
        this.journal = Objects.requireNonNull(journal);
        this.reviews = new FullWriteApprovals(journal, Objects.requireNonNull(approval));
        if (tenant == null || tenant.isBlank() || app == null || app.isBlank()) {
            throw rejected("FULL_WRITE_ACTION_INVALID", "The full write deployment must own one tenant and application");
        }
        this.tenant = tenant;
        this.app = app;
        this.clock = Objects.requireNonNull(clock);
        this.admission = Objects.requireNonNull(admission);
    }

    JsonNode dispatch(FullTaskJournal.Lease lease, RuntimeExecution.Context context, LocalTools.Tool tool,
                      LocalTools.Prepared request, String callId, SkillIdentity identity) {
        return execute(lease, context, tool, request, callId, identity, true);
    }

    JsonNode dispatchReady(FullTaskJournal.Lease lease, RuntimeExecution.Context context, LocalTools.Tool tool,
                           LocalTools.Prepared request, String callId, SkillIdentity identity) {
        return execute(lease, context, tool, request, callId, identity, false);
    }

    List<ObjectNode> pending() throws SQLException {
        return reviews.pendingViews();
    }

    Summary summary() throws SQLException {
        return journal.transaction(connection -> {
            try (var query = FullTaskJournal.prepare(connection, """
                    SELECT count(*) FILTER (WHERE state='DISPATCHED'),count(*) FILTER (WHERE state='UNKNOWN')
                    FROM full_write_attempt
                    """); var row = query.executeQuery()) {
                if (!row.next()) throw new SQLException("Cannot read full write status");
                return new Summary(row.getLong(1), row.getLong(2));
            }
        });
    }

    ObjectNode interactiveConfirm(String id, Console terminal) throws SQLException {
        return reviews.interactiveConfirm(id, terminal);
    }

    ObjectNode applyReceipt(Path file) throws IOException, SQLException {
        return applyReceipt(file, null);
    }

    ObjectNode applyReceipt(Path file, JsonNode observedResult) throws IOException, SQLException {
        return reviews.applyReceipt(file, observedResult);
    }

    ObjectNode interactiveReconcile(String id, String evidenceDigest, JsonNode observedResult, Console terminal)
            throws SQLException {
        return reviews.interactiveReconcile(id, evidenceDigest, observedResult, terminal);
    }

    static String resultEvidenceDigest(JsonNode observedResult) {
        return FullWriteApprovals.resultDigest(observedResult);
    }

    private JsonNode execute(FullTaskJournal.Lease lease, RuntimeExecution.Context context, LocalTools.Tool tool,
                             LocalTools.Prepared request, String callId, SkillIdentity identity, boolean wait) {
        var call = bind(lease, context, tool, request, callId, identity);
        Runnable authorize = () -> verifyGrant(context, call, tool.code());
        try {
            while (true) {
                authorize.run();
                FullTaskJournal.WriteAdmission awarded;
                try {
                    awarded = claim(call, authorize);
                } catch (InstallRejected rejected) {
                    if (!"CONFIRMATION_PENDING".equals(rejected.code())) throw rejected;
                    var review = reviews.request(lease, call.step(), call.binding(), call.action().intentExpiresAt());
                    reviews.publishAndPoll(review);
                    if (!wait) throw rejected;
                    Thread.sleep(REVIEW_POLL_MILLIS);
                    continue;
                }
                if (awarded.permit() != null) return send(call, awarded.permit(), authorize);
                authorize.run();
                return awarded.completedResult();
            }
        } catch (SQLException unavailable) {
            throw rejected("WRITE_ADMISSION_UNAVAILABLE", "The full write control transaction could not be verified");
        } catch (IOException unavailable) {
            throw rejected("CONFIRMATION_UNAVAILABLE", "The local full write confirmation directory could not be read");
        } catch (InterruptedException stopping) {
            Thread.currentThread().interrupt();
            throw interrupted();
        }
    }

    private FullTaskJournal.WriteAdmission claim(Invocation call, Runnable authorize) throws SQLException {
        FullTaskJournal.WriteAdmission awarded = null;
        try (var gate = Objects.requireNonNull(admission.open())) {
            String bindingDigest = ConfirmedWrites.argumentsDigest(call.binding());
            awarded = journal.beginConfirmedWrite(call.lease(), call.step(), call.argumentsDigest(), call.action(),
                    authorize, connection -> reviews.consume(connection, call.lease(), call.step(), bindingDigest));
            return awarded;
        } catch (IOException unavailable) {
            if (awarded != null && awarded.permit() != null) recordNotSent(call, awarded.permit());
            throw rejected("WRITE_ADMISSION_UNAVAILABLE", "Full write maintenance admission is unavailable");
        } catch (RuntimeException refusal) {
            if (awarded != null && awarded.permit() != null) recordNotSent(call, awarded.permit());
            throw refusal;
        }
    }

    private JsonNode send(Invocation call, FullTaskJournal.WritePermit permit, Runnable authorize) {
        try {
            authorize.run();
            journal.requireConfirmedDispatch(call.lease(), permit);
            authorize.run();
        } catch (SQLException | RuntimeException refusal) {
            recordNotSent(call, permit);
            if (refusal instanceof RuntimeException safe) throw safe;
            throw rejected("WRITE_ADMISSION_UNAVAILABLE", "The full write permit could not be verified");
        }
        try {
            var result = call.request().owner().send(call.request(), permit.key());
            journal.completeWrite(call.lease(), permit, result);
            return journal.checkpoint(call.lease(), call.step(), call.argumentsDigest()).orElseThrow(FullWriteDispatch::unknown);
        } catch (InterruptedException stopping) {
            recordUnknown(call, permit);
            Thread.currentThread().interrupt();
            throw unknown();
        } catch (IOException | SQLException | RuntimeException ambiguous) {
            recordUnknown(call, permit);
            throw unknown();
        }
    }

    private void recordNotSent(Invocation call, FullTaskJournal.WritePermit permit) {
        try {
            journal.recordPreTransportRefusal(call.lease(), permit, NOT_SENT_PROOF);
        } catch (SQLException | RuntimeException unavailable) {
            recordUnknown(call, permit);
            throw unknown();
        }
    }

    private void recordUnknown(Invocation call, FullTaskJournal.WritePermit permit) {
        try {
            journal.markWriteUnknown(call.lease(), permit);
        } catch (SQLException | RuntimeException unavailable) {
            // A previously committed attempt still fences retries until PostgreSQL recovery can inspect it.
        }
    }

    private Invocation bind(FullTaskJournal.Lease lease, RuntimeExecution.Context context, LocalTools.Tool tool,
                            LocalTools.Prepared request, String callId, SkillIdentity identity) {
        var task = lease.task();
        var scope = task.scope();
        if (!scope.releaseId().equals(context.releaseId()) || !scope.userKey().equals(context.user())
                || request.owner() != tool || !tool.sideEffect() || identity == null || identity.version() < 1
                || !tool.code().equals(identity.code()) || identity.sha256() == null
                || !identity.sha256().matches("sha256:[a-f0-9]{64}") || callId == null || callId.isBlank()) {
            throw rejected("FULL_WRITE_ACTION_INVALID", "The write does not match this admitted task and frozen tool");
        }
        context.grant().require(tool.code(), clock);
        var frozen = tool.prepare(request.arguments().deepCopy());
        boolean supportsIntent = !tool.businessIntentField().isEmpty();
        var intent = supportsIntent ? context.grant().intents().get(tool.code()) : null;
        if (supportsIntent && (intent == null || !intent.id().equals(frozen.arguments().path(tool.businessIntentField()).textValue())
                || !intent.expiresAt().isAfter(clock.instant()))) {
            throw rejected("WRITE_INTENT_REQUIRED", "A full write requires the current host business intent");
        }
        var action = new FullTaskJournal.WriteAction(tool.code(), Integer.toString(identity.version()),
                intent == null ? null : intent.id(), intent == null ? null : intent.expiresAt());
        String argumentsDigest = ConfirmedWrites.argumentsDigest(frozen.arguments());
        String step = "write-" + ConfirmedWrites.digest((context.turn() + "\n" + callId).getBytes(UTF_8))
                .substring("sha256:".length());
        var binding = JSON.createObjectNode().put("profile", "full").put("tenant", tenant).put("appCode", app)
                .put("releaseId", context.releaseId()).put("taskId", task.id()).put("requestId", scope.requestId())
                .put("userKey", context.user()).put("sessionId", context.session()).put("runId", context.run())
                .put("callId", callId).put("stepId", step).put("generation", lease.generation())
                .put("toolCode", action.tool()).put("toolVersion", action.toolVersion()).put("toolSha256", identity.sha256())
                .put("argumentsSha256", argumentsDigest)
                .put("destinationSha256", ConfirmedWrites.digest(frozen.destination().toASCIIString().getBytes(UTF_8)))
                .put("intentId", action.intentId())
                .put("intentExpiresAt", action.intentExpiresAt() == null ? null : action.intentExpiresAt().toString());
        return new Invocation(lease, step, argumentsDigest, action, binding, frozen);
    }

    private void verifyGrant(RuntimeExecution.Context context, Invocation call, String tool) {
        if (Thread.currentThread().isInterrupted()) throw interrupted();
        context.grant().require(tool, clock);
        if (call.action().intentId() != null) {
            var intent = context.grant().intents().get(tool);
            if (intent == null || !call.action().intentId().equals(intent.id()) || !intent.expiresAt().isAfter(clock.instant())
                    || call.action().intentExpiresAt().toEpochMilli() != intent.expiresAt().toEpochMilli()) {
                throw rejected("WRITE_INTENT_REQUIRED", "The current host business intent no longer authorizes this write");
            }
        }
    }

    private static InstallRejected interrupted() {
        return rejected("CONFIRMATION_INTERRUPTED", "The full task stopped before write dispatch");
    }

    private static InstallRejected unknown() {
        return rejected("WRITE_OUTCOME_UNKNOWN", "The full write requires local outcome reconciliation");
    }

    private static InstallRejected rejected(String code, String message) {
        return new InstallRejected(code, message);
    }
}
