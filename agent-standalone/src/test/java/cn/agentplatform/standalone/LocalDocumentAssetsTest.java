package cn.agentplatform.standalone;

import static cn.agentplatform.bundle.PortableDocumentTool.MIME;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import cn.agentplatform.bundle.BundleVerifier;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

class LocalDocumentAssetsTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String RELEASE = "sha256:" + "e".repeat(64);
    @TempDir Path root;

    @Test
    @Timeout(20)
    void isolatesUploadsAndDownloadByCaseSensitiveSessionOwnerAndRun() throws Exception {
        var app = new BundleVerifier.AppInfo("test-app", "Test App", 3, "CHAT", "Test", 24, 20);
        var clock = Clock.systemUTC();
        var db = root.resolve("state.sqlite");
        var state = new SessionState(db, "tenant", app, RELEASE, RELEASE, clock);
        var assets = new LocalDocumentAssets(db, "tenant", app.code(), clock, true);
        var combined = new LocalSessionAssets(db, "tenant", app.code(), clock, assets, true);
        var config = HostAccess.read(JSON.readTree("{\"allowedClientIps\":[\"127.0.0.1\"]}"), root);
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var input = Files.readAllBytes(Path.of("../contracts/document-toolkit/fixtures/source.docx"));
        var output = Files.readAllBytes(Path.of("../contracts/document-toolkit/fixtures/template.docx"));
        String owner = "Alice";
        String session = state.create(owner);
        String otherSession = state.create(owner);
        String run = state.submit(session, owner, "request", "document question", "fixture", "fixture").runId();
        String otherRun = state.submit(otherSession, owner, "request", "another question", "fixture", "fixture").runId();
        try (var runtime = new RuntimeHttp(server, config, state, app.code(), "fixture", "fixture", "off", null, clock,
                null, combined, ignored -> {}); var client = HttpClient.newHttpClient()) {
            runtime.start();
            String base = "http://127.0.0.1:" + runtime.port();
            String uploads = base + "/v1/apps/test-app/sessions/" + session + "/artifacts";
            assertEquals(404, upload(client, uploads, "alice", MIME, input).statusCode());
            assertEquals(415, upload(client, uploads, owner, "text/plain", input).statusCode());
            assertEquals(415, upload(client, uploads, owner, MIME, new byte[] {1, 2, 3}).statusCode());
            var accepted = upload(client, uploads, owner, MIME, input);
            assertEquals(200, accepted.statusCode());
            String artifact = JSON.readTree(accepted.body()).path("data").path("artifactId").asText();
            assertArrayEquals(input, assets.input(owner, session, artifact).bytes());
            assertThrows(RequestRejected.class, () -> assets.input("alice", session, artifact));
            assertThrows(RequestRejected.class, () -> assets.input(owner, otherSession, artifact));
            assertThrows(RequestRejected.class, () -> assets.input(owner, session, "file:///private.docx"));

            String request = "docx_" + "c".repeat(64);
            String digest = ConfirmedWrites.digest(output).substring(7);
            var generated = assets.archive(owner, session, run, RELEASE, request, digest, output);
            assertEquals(generated, assets.archive(owner, session, run, RELEASE, request, digest, output));
            assertThrows(InstallRejected.class, () -> assets.archive(owner, otherSession, otherRun, RELEASE, request, digest, output));
            assertThrows(InstallRejected.class, () -> assets.archive(owner, session, run,
                    "sha256:" + "1".repeat(64), request, digest, output));
            assertEquals(1, combined.documentArtifacts(owner, run).size());
            assertEquals(0, combined.documentArtifacts("alice", run).size());
            var downloaded = get(client, base + generated.downloadPath(), owner);
            assertEquals(200, downloaded.statusCode());
            assertArrayEquals(output, downloaded.body());
            assertEquals(MIME, downloaded.headers().firstValue("Content-Type").orElseThrow());
            assertTrue(downloaded.headers().firstValue("Content-Disposition").orElseThrow().endsWith(".docx\""));
            assertEquals(404, get(client, base + generated.downloadPath(), "alice").statusCode());
            assertEquals(404, get(client, base + generated.downloadPath().replace(run, otherRun), owner).statusCode());
            assertEquals(404, get(client, base + generated.downloadPath().replace(generated.artifactId(), artifact), owner).statusCode());
        }

        var snapshot = SqliteBackup.copy(db, root.resolve("copy.sqlite"));
        assertTrue(snapshot.sha256().startsWith("sha256:"));
        var reopened = new LocalDocumentAssets(root.resolve("copy.sqlite"), "tenant", app.code(), clock, false);
        assertEquals(1, reopened.list(owner, run).size());
        String savedId = reopened.list(owner, run).getFirst().artifactId();
        assertThrows(RequestRejected.class, () -> new LocalDocumentAssets(db, "different-tenant", app.code(), clock, false)
                .input(owner, session, savedId));
    }

    private static HttpResponse<byte[]> upload(HttpClient client, String path, String user, String type, byte[] bytes) throws Exception {
        return client.send(request(path, user).header("Content-Type", type).POST(HttpRequest.BodyPublishers.ofByteArray(bytes)).build(),
                HttpResponse.BodyHandlers.ofByteArray());
    }

    private static HttpResponse<byte[]> get(HttpClient client, String path, String user) throws Exception {
        return client.send(request(path, user).GET().build(), HttpResponse.BodyHandlers.ofByteArray());
    }

    private static HttpRequest.Builder request(String path, String user) {
        return HttpRequest.newBuilder(URI.create(path)).header("X-User-Key", user).timeout(Duration.ofSeconds(4));
    }
}
