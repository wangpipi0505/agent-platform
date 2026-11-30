package cn.agentplatform.common;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;

/** Strict startup uses the existing, separate control-plane gateway. */
public final class ReleaseGateProbe {
    private ReleaseGateProbe() {}

    public static void main(String[] args) {
        try {
            var base = URI.create(System.getenv("AGENT_RELEASE_GATE_URL"));
            boolean localHttp = "http".equals(base.getScheme())
                    && ("127.0.0.1".equals(base.getHost()) || "[::1]".equals(base.getHost()));
            if (base.getHost() == null || !("https".equals(base.getScheme()) || localHttp)
                    || base.getUserInfo() != null || base.getQuery() != null || base.getFragment() != null
                    || !(base.getPath().isEmpty() || "/".equals(base.getPath())))
                throw new IllegalArgumentException();
            String token = Files.readString(Path.of(System.getenv("AGENT_RELEASE_GATE_TOKEN_FILE"))).strip();
            if (token.isBlank() || token.length() > 8192 || !token.matches("[A-Za-z0-9._~-]+"))
                throw new IllegalArgumentException();
            byte[] manifest;
            try (var stream = Files.newInputStream(Path.of(System.getenv("AGENT_RELEASE_EVIDENCE_MANIFEST")))) {
                manifest = stream.readNBytes(1024 * 1024 + 1);
            }
            if (manifest.length == 0 || manifest.length > 1024 * 1024) throw new IllegalArgumentException();
            String expected = Digest.sha256(manifest);
            var request = HttpRequest.newBuilder(base.resolve("/admin/release-gate?scopeType=PLATFORM&scopeId=platform"))
                    .header("Authorization", "Bearer " + token)
                    .header("Accept", "application/json")
                    .timeout(Duration.ofSeconds(5))
                    .build();
            try (var client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build()) {
                var response = client.send(request, HttpResponse.BodyHandlers.ofInputStream());
                com.fasterxml.jackson.databind.JsonNode body;
                try (var stream = response.body()) {
                    byte[] bytes = stream.readNBytes(65537);
                    if (bytes.length > 65536) throw new IllegalArgumentException();
                    body = Json.read(new String(bytes, java.nio.charset.StandardCharsets.UTF_8));
                }
                var data = body.path("data");
                if (response.statusCode() == 200 && "OK".equals(body.path("code").asText())
                        && "RELEASABLE".equals(data.path("state").asText())
                        && "PLATFORM".equals(data.path("scope").path("type").asText())
                        && "platform".equals(data.path("scope").path("id").asText())
                        && expected.equals(data.path("evidenceManifestSha256").asText()))
                    return;
            }
        } catch (Exception failure) {
            if (failure instanceof InterruptedException) Thread.currentThread().interrupt();
        }
        System.err.println("Deployment blocked: platform release authorization unavailable or invalid.");
        System.exit(78);
    }
}
