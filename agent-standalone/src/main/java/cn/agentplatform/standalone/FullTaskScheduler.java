package cn.agentplatform.standalone;

import java.sql.SQLException;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/** Executes the task admitted by this host request, with a short renewable database lease. */
final class FullTaskScheduler implements AutoCloseable {
    private static final Duration LEASE = Duration.ofSeconds(30);
    private final FullTaskJournal journal;
    private final ExecutorService workers;
    private final ScheduledExecutorService renewals =
            Executors.newSingleThreadScheduledExecutor(Thread.ofPlatform().daemon().name("full-task-renewal").factory());
    private final String worker = "runtime-" + UUID.randomUUID();

    FullTaskScheduler(FullTaskJournal journal, ExecutorService workers) {
        this.journal = journal;
        this.workers = workers;
    }

    FullTaskJournal journal() {
        return journal;
    }

    boolean owns(FullTaskJournal.TaskScope scope, String runId) throws SQLException {
        return journal.find(scope).filter(task -> matchesRun(task, runId)).isPresent();
    }

    void dispatch(FullTaskJournal.TaskScope scope, String runId, Runnable authorize,
            Consumer<FullTaskJournal.Lease> execute) throws SQLException {
        var task = journal.find(scope).filter(candidate -> matchesRun(candidate, runId)).orElseThrow(() ->
                new InstallRejected("FULL_TASK_SCOPE_INVALID", "The queue entry does not match this runtime task"));
        if (task.state() == FullTaskJournal.State.AWAITING_AUTHORIZATION) {
            try {
                journal.resumeAuthorized(scope, authorize);
            } catch (InstallRejected changed) {
                // A concurrent authorized retry may already have acquired the same task.
                if (!"FULL_TASK_AUTHORIZATION_UNAVAILABLE".equals(changed.code())) throw changed;
                return;
            }
        }
        authorize.run();
        var claimed = journal.claim(scope, worker, LEASE);
        if (claimed.isEmpty()) return;
        var lease = claimed.orElseThrow();
        try {
            workers.submit(() -> run(lease, execute));
        } catch (RejectedExecutionException stopping) {
            journal.awaitAuthorization(lease);
            throw new RequestRejected(503, "RUNTIME_STOPPING", "The runtime is stopping");
        }
    }

    private void run(FullTaskJournal.Lease lease, Consumer<FullTaskJournal.Lease> execute) {
        Thread executing = Thread.currentThread();
        var renewal = renewals.scheduleWithFixedDelay(() -> {
            try {
                journal.renew(lease, LEASE);
            } catch (SQLException | InstallRejected unavailable) {
                executing.interrupt();
            }
        }, 5, 5, TimeUnit.SECONDS);
        try {
            execute.accept(lease);
        } finally {
            renewal.cancel(false);
        }
    }

    private static boolean matchesRun(FullTaskJournal.Task task, String runId) {
        return runId.equals(task.input().inputs().path("runId").textValue());
    }

    @Override
    public void close() {
        renewals.shutdownNow();
    }
}
