package cn.agentplatform.standalone;

import cn.agentplatform.bundle.BundleVerifier;
import cn.agentplatform.execution.FrozenFlowExecution;
import com.fasterxml.jackson.databind.JsonNode;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.Path;
import java.sql.SQLException;
import java.time.Clock;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

final class LiteRuntime implements AutoCloseable {
    private final RuntimeHttp http;
    private final FileChannel lockChannel;
    private final FileLock lock;
    private final RuntimeInstaller.Installation installation;
    private final DiagnosticCollector diagnostics;

    private LiteRuntime(RuntimeHttp http, FileChannel lockChannel, FileLock lock,
            RuntimeInstaller.Installation installation, DiagnosticCollector diagnostics) {
        this.http = http;
        this.lockChannel = lockChannel;
        this.lock = lock;
        this.installation = installation;
        this.diagnostics = diagnostics;
    }

    static LiteRuntime start(Path configFile, InstallConfiguration config, RuntimeInstaller installer,
            Path suppliedBundle, Clock clock) throws IOException, SQLException {
        return start(configFile, config, installer, suppliedBundle, null, clock);
    }

    static LiteRuntime start(Path configFile, InstallConfiguration config, RuntimeInstaller installer,
            Path suppliedBundle, Path confirmationSpool, Clock clock) throws IOException, SQLException {
        var channel = installer.openRuntimeLock();
        FileLock held;
        RuntimeHttp http = null;
        DiagnosticCollector diagnostics = null;
        try {
            held = channel.tryLock();
            if (held == null) throw activeInstance();
            // Read the active state only after acquiring the lock shared with local restore.
            var active = installer.runtimeAssets();
            var installed = active.installation();
            if (suppliedBundle != null) installer.requireActiveBundle(suppliedBundle, installed);
            var wiring = bindRelease(configFile, active.bundle(), clock);
            var writes = WriteLedger.initialize(config.runtimeRoot(), installed.tenant(), installed.appCode(), clock);
            writes.recoverInterrupted();
            var approval = WriteApproval.read(wiring.settings().path("writeConfirmation"),
                    configFile.toAbsolutePath().getParent(), confirmationSpool, clock);
            var confirmations = new ConfirmedWrites(writes, clock, approval);
            var documentService = wiring.tools().documents();
            if (documentService != null) checkDocumentService(documentService);
            wiring.model().client().probe();
            var sessions = new SessionState(active.database(), installed.tenant(), active.bundle().app(), installed.releaseId(),
                    installed.contentDigest(), clock);
            sessions.recoverInterrupted();
            var documents = new LocalDocumentAssets(active.database(), installed.tenant(), installed.appCode(), clock, documentService != null);
            var assets = new LocalSessionAssets(active.database(), installed.tenant(), installed.appCode(), clock, documents, documentService != null);
            diagnostics = DiagnosticCollector.open(configFile, config,
                    new RuntimeInstaller.MaintenanceState(installed, active.database()), clock,
                    active.bundle().diagnosticSettings());
            var collector = diagnostics;
            var maintenance = installer.maintenance();
            var engine = new RuntimeExecution(active.bundle().app().systemPrompt(), wiring.slot(), wiring.requirements(),
                    wiring.tools(), active.bundle().skillIdentities(), wiring.model().client(), clock,
                    (context, tool, request, callId) -> invokeWrite(context, tool, request, callId,
                            active.bundle().skillIdentities().get(tool.code()).version(), confirmations, maintenance, clock,
                            documentService, documents, writes),
                    new RuntimeExecution.Signals() {
                        @Override public void event(RuntimeExecution.Context context, String type, Map<String, Object> fields) {
                            try {
                                sessions.executionEvent(context.session(), context.user(),
                                        new SessionState.Turn(context.run(), context.turn(), "RUNNING", false), type, fields);
                            } catch (SQLException failure) {
                                throw new InstallRejected("STATE_UNAVAILABLE", "Cannot persist scoped runtime events");
                            }
                        }
                        @Override public void evidence(RuntimeExecution.Context context, String tool,
                                                       JsonNode arguments, JsonNode result) {
                            collector.toolEvidence(context.run(), tool, arguments, result);
                        }
                    }, wiring.flow(), active.bundle().frozenDefinition().path("definition"), assets, wiring.nodeOnlyTools());
            var guard = wiring.guard();
            http = new RuntimeHttp(HttpServer.create(guard.listener(), 32), guard, sessions, installed.appCode(),
                    wiring.model().id(), wiring.model().digest(), active.bundle().planMode(), engine, clock,
                    maintenance, assets, collector::completed);
            var runtime = new LiteRuntime(http, channel, held, installed, collector);
            http.start();
            return runtime;
        } catch (IOException | SQLException | RuntimeException failure) {
            if (http != null) http.close();
            if (diagnostics != null) diagnostics.close();
            try {
                channel.close();
            } catch (IOException cleanup) {
                failure.addSuppressed(cleanup);
            }
            if (failure instanceof OverlappingFileLockException) throw activeInstance();
            throw failure;
        }
    }

    static void checkCandidate(Path configFile, RuntimeInstaller.VerifiedInstall candidate, Clock clock)
            throws IOException, SQLException {
        var wiring = bindRelease(configFile, candidate.bundle(), clock);
        if (wiring.tools().documents() != null) checkDocumentService(wiring.tools().documents());
        wiring.model().client().probe();
    }

    static void checkDocumentCandidate(Path configFile, RuntimeInstaller.VerifiedInstall candidate, Clock clock) throws IOException {
        var settings = InstallConfiguration.parse(InstallConfiguration.configurationBytes(configFile));
        var directory = configFile.toAbsolutePath().getParent();
        requireDocumentIngress(HostAccess.read(settings.path("access"), directory));
        checkDocumentService(documentService(settings, directory, candidate.bundle(), clock));
    }

    private static void checkDocumentService(LocalDocumentService service) throws IOException {
        try {
            service.probe();
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new InstallRejected("DOCUMENT_SERVICE_UNAVAILABLE", "The local document endpoint check was interrupted");
        }
    }

    record Wiring(JsonNode settings, HostAccess guard, LocalTools tools, RuntimeModels.ActiveModel model,
                  String slot, Set<String> requirements, FrozenFlowExecution.Definition flow, Set<String> nodeOnlyTools) {}

    static Wiring bindRelease(Path configFile, BundleVerifier.VerifiedDelivery bundle, Clock clock)
            throws IOException, SQLException {
        FrozenFlowExecution.Definition flow = null;
        if ("FLOW".equals(bundle.app().type())) {
            var graph = bundle.frozenDefinition().path("definition");
            validateFlowBindings(graph, bundle);
            try {
                flow = FrozenFlowExecution.compile(graph);
            } catch (IllegalArgumentException unsupported) {
                var message = unsupported.getMessage();
                throw new InstallRejected(message != null && message.matches("[A-Z][A-Z0-9_]{1,79}")
                        ? message : "FLOW_DEFINITION_INVALID", "The frozen graph is not supported by the runtime");
            }
        } else if (!"CHAT".equals(bundle.app().type()) || bundle.app().systemPrompt().isBlank()) {
            throw new InstallRejected("RUNTIME_APP_UNSUPPORTED", "This runtime requires a frozen dialog or flow definition");
        }
        var settings = InstallConfiguration.parse(InstallConfiguration.configurationBytes(configFile));
        Path directory = configFile.toAbsolutePath().getParent();
        var guard = HostAccess.read(settings.path("access"), directory);
        boolean documentEnabled = bundle.enabledSkills().keySet().stream().anyMatch(cn.agentplatform.bundle.PortableDocumentTool::supports);
        if (documentEnabled) requireDocumentIngress(guard);
        var tools = LocalTools.read(bundle.enabledSkills(), settings.path("tools"), directory,
                documentEnabled ? documentService(settings, directory, bundle, clock) : null);
        var model = new RuntimeModels(configFile, bundle.models(), clock).active();
        var slots = bundle.models().slots();
        String slot = slots.containsKey("primary") ? "primary" : slots.keySet().stream().sorted().findFirst().orElseThrow();
        var nodeOnly = flow == null ? Set.<String>of() : nodeOnlyTools(bundle.frozenDefinition());
        return new Wiring(settings, guard, tools, model, slot, slots.get(slot).requiredCapabilities(), flow, nodeOnly);
    }

    private static LocalDocumentService documentService(JsonNode settings, Path directory, BundleVerifier.VerifiedDelivery bundle, Clock clock) {
        return LocalDocumentService.read(settings.path("documentToolkit"), directory, settings.path("tenant").asText(), bundle.appCode(), clock);
    }

    private static void requireDocumentIngress(HostAccess access) {
        if (!access.protectedChannel()) {
            throw new InstallRejected("DOCUMENT_HOST_ACCESS_UNPROTECTED", "DOCX requires the existing protected host channel");
        }
    }

    private static Set<String> nodeOnlyTools(JsonNode definition) {
        var result = new HashSet<String>();
        for (var ref : definition.path("config").path("skillRefs")) {
            if (ref.has("explicitNodeOnly") && !ref.path("explicitNodeOnly").isBoolean()) {
                throw new InstallRejected("FLOW_TOOL_REFERENCE_INVALID", "The frozen node-only flag must be boolean");
            }
            if (ref.path("enabled").asBoolean(true) && ref.path("explicitNodeOnly").asBoolean()) {
                result.add(ref.path("code").asText());
            }
        }
        return Set.copyOf(result);
    }

    private static void validateFlowBindings(JsonNode graph, BundleVerifier.VerifiedDelivery bundle) {
        for (var node : graph.path("nodes")) {
            String type = node.path("type").asText();
            if ("SKILL".equals(type)) {
                var reference = node.path("skillRef");
                var identity = bundle.skillIdentities().get(reference.path("code").asText());
                if (identity == null || identity.version() != reference.path("version").asInt(-1)) {
                    throw new InstallRejected("FLOW_TOOL_REFERENCE_INVALID", "The graph requires a frozen tool version");
                }
            }
            if (Set.of("LLM", "AGENT").contains(type) && (bundle.app().systemPrompt().isBlank() || node.hasNonNull("promptRef"))) {
                throw new InstallRejected("FLOW_PROMPT_UNSUPPORTED", "The model node requires a prompt available in the signed release");
            }
        }
    }

    private static JsonNode invokeWrite(RuntimeExecution.Context context, LocalTools.Tool tool, LocalTools.Prepared request,
            String callId, int version, ConfirmedWrites confirmations, RuntimeMaintenance maintenance, Clock clock,
            LocalDocumentService docs, LocalDocumentAssets files, WriteLedger ledger) {
        var intent = context.grant().intents().get(tool.code());
        boolean supportsIntent = !tool.businessIntentField().isEmpty();
        if (supportsIntent && intent == null) {
            throw new InstallRejected("WRITE_INTENT_REQUIRED", "The host must authorize a business intent");
        }
        var action = new WriteLedger.Action(tool.code(), Integer.toString(version), context.releaseId(), context.session(),
                context.run(), callId, context.user(), ConfirmedWrites.argumentsDigest(request.arguments()), supportsIntent,
                supportsIntent ? intent.id() : null, supportsIntent ? intent.expiresAt() : null);
        try {
            return confirmations.execute(action, request.arguments(), () -> context.grant().require(tool.code(), clock),
                    () -> maintenance.admit()::close, (dispatchKey, arguments) -> tool.document()
                        ? docs.write(context, request, files, dispatchKey, binding -> ledger.persistDocumentBinding(dispatchKey, binding))
                        : tool.send(request, dispatchKey));
        } catch (SQLException failure) {
            throw new InstallRejected("STATE_UNAVAILABLE", "Cannot persist the local write state");
        }
    }

    int port() {
        return http.port();
    }

    RuntimeInstaller.Installation installation() {
        return installation;
    }

    @Override
    public void close() {
        http.close();
        diagnostics.close();
        try (lockChannel) {
            if (lock.isValid()) lock.release();
        } catch (IOException cleanup) {
            System.err.println("{\"event\":\"runtime_lock_close_failed\"}");
        }
    }

    private static InstallRejected activeInstance() {
        return new InstallRejected("RUNTIME_ALREADY_ACTIVE", "An instance already owns this installation");
    }
}
