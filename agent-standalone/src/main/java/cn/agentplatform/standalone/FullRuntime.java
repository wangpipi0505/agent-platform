package cn.agentplatform.standalone;

import com.fasterxml.jackson.databind.JsonNode;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.nio.file.Path;
import java.sql.SQLException;
import java.time.Clock;
import java.util.Map;

/** Assembles the signed standalone application on an already prepared PostgreSQL deployment. */
final class FullRuntime {
    private FullRuntime() {}

    record Process(RuntimeHttp http, DiagnosticCollector collector) implements AutoCloseable {
        int port() {
            return http.port();
        }

        @Override
        public void close() {
            try {
                http.close();
            } finally {
                collector.close();
            }
        }
    }

    static Process start(Path config, JsonNode settings, RuntimeInstaller.FullInstall full, FullPostgres postgres,
            Path spool, Clock clock) throws IOException, SQLException {
        var install = full.installation();
        var bundle = full.bundle();
        postgres.check(install);
        var wiring = LiteRuntime.bindRelease(config, bundle, clock);
        var writes = writeOperations(config, settings, install, postgres, spool, clock);
        var modelRoute = checkReadiness(config, full, wiring, clock);
        var journal = new FullTaskJournal(postgres::open);
        var sessions = new SessionState(postgres, install, bundle.app(), clock);
        var assets = new LocalSessionAssets(postgres, install, clock);
        var server = HttpServer.create(wiring.guard().listener(), 32);
        DiagnosticCollector collector;
        try {
            collector = DiagnosticCollector.openFull(config, settings, full, postgres, clock);
        } catch (IOException | RuntimeException failure) {
            server.stop(0);
            throw failure;
        }
        var execution = new RuntimeExecution(bundle.app().systemPrompt(), wiring.slot(), wiring.requirements(),
                wiring.tools(), bundle.skillIdentities(), modelRoute.client(), clock,
                (context, tool, args, callId) -> {
                    throw new InstallRejected("FULL_WRITE_TASK_REQUIRED", "Full write execution requires a durable task lease");
                }, new RuntimeExecution.Signals() {
                    @Override
                    public void event(RuntimeExecution.Context context, String type, Map<String, Object> fields) {
                        var lease = context.checkpoints() == null ? null : context.checkpoints().lease();
                        try {
                            sessions.executionEvent(context.session(), context.user(),
                                    new SessionState.Turn(context.run(), context.turn(), "RUNNING", false), type, fields, lease);
                        } catch (SQLException unavailable) {
                            throw new InstallRejected("FULL_CHECKPOINT_UNAVAILABLE", "Cannot persist the scoped runtime event");
                        }
                    }

                    @Override
                    public void evidence(RuntimeExecution.Context context, String tool, JsonNode args, JsonNode result) {
                        collector.toolEvidence(context.run(), tool, args, result);
                    }
                }, wiring.flow(), bundle.frozenDefinition().path("definition"), assets, wiring.nodeOnlyTools());

        var http = new RuntimeHttp(server, wiring.guard(), sessions, install.appCode(), modelRoute.primaryId(),
                modelRoute.digest(), bundle.planMode(), execution, clock, null, assets, collector::completed, journal, writes);
        var process = new Process(http, collector);
        try {
            http.start();
            return process;
        } catch (RuntimeException failure) {
            process.close();
            throw failure;
        }
    }

    static void checkCandidate(Path config, RuntimeInstaller.FullInstall full, Clock clock) throws IOException, SQLException {
        var wiring = LiteRuntime.bindRelease(config, full.bundle(), clock);
        WriteApproval.read(wiring.settings().path("writeConfirmation"), config.getParent(), null, clock);
        checkReadiness(config, full, wiring, clock);
    }

    private static FullModelRoute checkReadiness(Path config, RuntimeInstaller.FullInstall full,
                                                  LiteRuntime.Wiring wiring, Clock clock) throws IOException {
        if (wiring.tools().codes().stream().anyMatch(code -> wiring.tools().require(code).sideEffect())
                && wiring.settings().path("writeConfirmation").path("reviewers").isEmpty()) {
            throw new InstallRejected("WRITE_CONFIRMATION_UNAVAILABLE", "Configure a local reviewer for the signed write skills");
        }
        var route = new RuntimeModels(config, full.bundle().models(), clock).routing();
        route.probe();
        return route;
    }

    static FullWriteDispatch writeOperations(Path config, JsonNode settings, RuntimeInstaller.Installation install,
            FullPostgres postgres, Path spool, Clock clock) throws IOException {
        var approval = WriteApproval.read(settings.path("writeConfirmation"), config.getParent(), spool, clock);
        return new FullWriteDispatch(new FullTaskJournal(postgres::open), approval, install.tenant(), install.appCode(),
                clock, () -> () -> {});
    }
}
