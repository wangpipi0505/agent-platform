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

    static RuntimeHttp start(Path config, JsonNode settings, RuntimeInstaller.FullInstall full, FullPostgres postgres,
            Path spool, Clock clock) throws IOException, SQLException {
        var install = full.installation();
        var bundle = full.bundle();
        postgres.check(install);
        var wiring = LiteRuntime.bindRelease(config, bundle, clock);
        var writes = writeOperations(config, settings, install, postgres, spool, clock);
        var reviewerSettings = settings.path("writeConfirmation").path("reviewers");
        if (wiring.tools().codes().stream().anyMatch(code -> wiring.tools().require(code).sideEffect())
                && reviewerSettings.isEmpty()) {
            throw new InstallRejected("WRITE_CONFIRMATION_UNAVAILABLE", "Configure a local reviewer for the signed write skills");
        }
        wiring.model().client().probe();
        var journal = new FullTaskJournal(postgres::open);
        var sessions = new SessionState(postgres, install, bundle.app(), clock);
        var assets = new LocalSessionAssets(postgres, install, clock);
        var execution = new RuntimeExecution(bundle.app().systemPrompt(), wiring.slot(), wiring.requirements(),
                wiring.tools(), bundle.skillIdentities(), wiring.model().client(), clock,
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
                }, wiring.flow(), bundle.frozenDefinition().path("definition"), assets, wiring.nodeOnlyTools());

        var http = new RuntimeHttp(HttpServer.create(wiring.guard().listener(), 32), wiring.guard(), sessions,
                install.appCode(), wiring.model().id(), wiring.model().digest(), bundle.planMode(), execution, clock,
                null, assets, ignored -> {}, journal, writes);
        try {
            http.start();
            return http;
        } catch (RuntimeException failure) {
            http.close();
            throw failure;
        }
    }

    static FullWriteDispatch writeOperations(Path config, JsonNode settings, RuntimeInstaller.Installation install,
            FullPostgres postgres, Path spool, Clock clock) throws IOException {
        var approval = WriteApproval.read(settings.path("writeConfirmation"), config.getParent(), spool, clock);
        return new FullWriteDispatch(new FullTaskJournal(postgres::open), approval, install.tenant(), install.appCode(),
                clock, () -> () -> {});
    }
}
