package cn.agentplatform.standalone;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;
import static java.nio.file.StandardOpenOption.CREATE;
import static java.nio.file.StandardOpenOption.WRITE;

import cn.agentplatform.execution.ChatExecution;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.Path;
import java.sql.SQLException;
import java.time.Clock;
import java.util.ArrayList;
import java.util.Map;

final class LiteRuntime implements AutoCloseable {
    private final RuntimeHttp http;
    private final FileChannel lockChannel;
    private final FileLock lock;
    private final RuntimeInstaller.Installation installation;

    private LiteRuntime(RuntimeHttp http, FileChannel lockChannel, FileLock lock,
            RuntimeInstaller.Installation installation) {
        this.http = http;
        this.lockChannel = lockChannel;
        this.lock = lock;
        this.installation = installation;
    }

    static LiteRuntime start(Path configFile, InstallConfiguration config, RuntimeInstaller installer,
            Path suppliedBundle, Clock clock) throws IOException, SQLException {
        var active = installer.runtimeAssets();
        var installed = active.installation();
        if (suppliedBundle != null) installer.requireActiveBundle(suppliedBundle, installed);
        var definition = active.bundle().app();
        if (!"CHAT".equals(definition.type()) || definition.systemPrompt().isBlank()) {
            throw new InstallRejected("RUNTIME_APP_UNSUPPORTED", "This runtime requires a frozen chat definition and prompt");
        }
        // Bindings for tools preserve their frozen guards. Until a tool adapter is available, reject at startup.
        if (!active.bundle().enabledSkills().isEmpty()) {
            throw new InstallRejected("TOOL_BINDINGS_REQUIRED", "The installed application requires frozen tool bindings");
        }
        var root = InstallConfiguration.parse(InstallConfiguration.configurationBytes(configFile));
        var guard = HostAccess.read(root.path("access"), configFile.toAbsolutePath().getParent());
        var selected = new RuntimeModels(configFile, active.bundle().models(), clock).active();
        var slots = active.bundle().models().slots();
        String primary = slots.containsKey("primary") ? "primary" : slots.keySet().stream().sorted().findFirst().orElseThrow();
        var chat = new ChatExecution.Definition(primary, slots.get(primary).requiredCapabilities(), Map.of(), 25);

        var channel = FileChannel.open(config.runtimeRoot().resolve("runtime.lock"), CREATE, WRITE, NOFOLLOW_LINKS);
        FileLock held;
        RuntimeHttp http = null;
        try {
            held = channel.tryLock();
            if (held == null) throw activeInstance();
            var writes = WriteLedger.initialize(config.runtimeRoot(), installed.tenant(), installed.appCode(), clock);
            writes.recoverInterrupted();
            selected.client().probe();
            var sessions = new SessionState(active.database(), installed.tenant(), definition, installed.releaseId(), clock);
            sessions.recoverInterrupted();
            http = new RuntimeHttp(HttpServer.create(guard.listener(), 32), guard, sessions, installed.appCode(),
                    selected.id(), selected.digest(), messages -> {
                        var transcript = new ArrayList<Map<String, Object>>();
                        transcript.add(Map.of("role", "system", "content", definition.systemPrompt()));
                        transcript.addAll(messages);
                        return ChatExecution.run(chat, transcript, selected.client(), invocation -> {
                            throw new InstallRejected("TOOL_NOT_DECLARED", "This run has no configured tool bindings");
                        }, new ChatExecution.Events() {}, chunk -> {}).path("text").asText();
                    });
            var runtime = new LiteRuntime(http, channel, held, installed);
            http.start();
            return runtime;
        } catch (IOException | SQLException | RuntimeException failure) {
            if (http != null) http.close();
            try {
                channel.close();
            } catch (IOException cleanup) {
                failure.addSuppressed(cleanup);
            }
            if (failure instanceof OverlappingFileLockException) throw activeInstance();
            throw failure;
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
