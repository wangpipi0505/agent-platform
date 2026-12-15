package cn.agentplatform.standalone;

import static cn.agentplatform.bundle.PortableDocumentTool.MAX_FILE_BYTES;
import static cn.agentplatform.bundle.PortableDocumentTool.MIME;
import static java.nio.charset.StandardCharsets.UTF_8;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.StreamReadFeature;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.net.ProxySelector;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpRequest.BodyPublishers;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.Signature;
import java.security.interfaces.RSAPrivateKey;
import java.security.spec.PKCS8EncodedKeySpec;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/** Sends only the signed DOCX operation to the single locally approved origin. */
final class LocalDocumentService {
    private static final String AUDIENCE = "urn:agent-platform:service:doc-toolkit";
    private static final int MAX_PARAMS = 64 * 1024;
    private static final int MAX_JSON = 256 * 1024;
    private static final ObjectMapper JSON = new ObjectMapper(JsonFactory.builder()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION).build())
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    private static final Base64.Encoder BASE64URL = Base64.getUrlEncoder().withoutPadding();
    private final URI origin;
    private final String issuer;
    private final String caller;
    private final String tenant;
    private final String application;
    private final String keyId;
    private final RSAPrivateKey key;
    private final Clock clock;
    private final HttpClient client;
    private final Semaphore transfers = new Semaphore(2);

    private LocalDocumentService(URI origin, String issuer, String caller, String tenant, String application,
                                 String keyId, RSAPrivateKey key, Clock clock) {
        this.origin = origin;
        this.issuer = issuer;
        this.caller = caller;
        this.tenant = tenant;
        this.application = application;
        this.keyId = keyId;
        this.key = key;
        this.clock = clock;
        this.client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5))
                .proxy(ProxySelector.of(null)).followRedirects(HttpClient.Redirect.NEVER).build();
    }

    static LocalDocumentService read(JsonNode config, Path base, String tenant, String application, Clock clock) {
        if (!config.isObject() || config.size() != 5 || !identifier(tenant) || !identifier(application)) throw badConfig();
        for (String field : List.of("origin", "issuer", "caller", "keyId", "signingKeyRef")) {
            if (!config.path(field).isTextual()) throw badConfig();
        }
        URI origin;
        try {
            origin = LocalTools.origin(config.path("origin"));
        } catch (InstallRejected invalid) {
            throw badConfig();
        }
        if ("http".equals(origin.getScheme()) && !Set.of("127.0.0.1", "[::1]").contains(origin.getHost())) throw badConfig();
        String issuer = config.path("issuer").asText();
        String caller = config.path("caller").asText();
        String keyId = config.path("keyId").asText();
        String reference = config.path("signingKeyRef").asText();
        if (!identifier(issuer) || !identifier(caller) || !identifier(keyId) || !LocalSecret.reference(reference)) throw badConfig();
        String material = LocalSecret.readMaterial(reference, base, "DOCUMENT_SIGNING_KEY_UNAVAILABLE").strip();
        if (material.startsWith("-----BEGIN PRIVATE KEY-----") && material.endsWith("-----END PRIVATE KEY-----")) {
            material = material.substring("-----BEGIN PRIVATE KEY-----".length(),
                    material.length() - "-----END PRIVATE KEY-----".length()).replaceAll("[\\r\\n]", "").strip();
        }
        RSAPrivateKey key;
        try {
            byte[] der = Base64.getDecoder().decode(material);
            var decoded = KeyFactory.getInstance("RSA").generatePrivate(new PKCS8EncodedKeySpec(der));
            if (!(decoded instanceof RSAPrivateKey rsa) || rsa.getModulus().bitLength() < 2048 || rsa.getModulus().bitLength() > 4096) {
                throw badKey();
            }
            key = rsa;
        } catch (GeneralSecurityException | IllegalArgumentException invalid) {
            throw badKey();
        }
        return new LocalDocumentService(origin, issuer, caller, tenant, application, keyId, key, clock);
    }

    URI origin() { return origin; }

    void probe() throws IOException, InterruptedException {
        var result = exchange(HttpRequest.newBuilder(URI.create(origin + "/healthz"))
                .header("Accept", "application/json").GET(), deadline(5), 4096);
        if (result.statusCode() != 200 || !"ready".equals(object(result.body()).path("status").textValue())) {
            throw rejected("DOCUMENT_SERVICE_UNAVAILABLE", "The locally configured DOCX service failed its check");
        }
    }

    record Binding(String release, String user, String session, String run, String request, long created,
                   String skill, long skillVersionId, String contractDigest, String paramsDigest, String inputDigest) {
        Binding {
            if (release == null || !release.matches("sha256:[a-f0-9]{64}") || user == null || !user.matches("[\\x21-\\x7E]{1,128}") || user.contains(",")
                    || session == null || !session.matches("s_[a-f0-9]{32}") || run == null || !run.matches("r_[a-f0-9]{32}")
                    || request == null || !request.matches("docx_[a-f0-9]{64}") || created <= 0
                    || skillVersionId <= 0 || !cn.agentplatform.bundle.PortableDocumentTool.supports(skill)
                    || contractDigest == null || !contractDigest.matches("sha256:[a-f0-9]{64}")
                    || !digestValue(paramsDigest) || inputDigest != null && !digestValue(inputDigest)) {
                throw rejected("DOCUMENT_BINDING_INVALID", "The request does not match a frozen document invocation");
            }
        }
    }

    private record Input(byte[] parameters, LocalDocumentAssets.File file) {}

    @FunctionalInterface
    interface BeforeWrite { void persist(Binding binding) throws SQLException; }

    void preflight(RuntimeExecution.Context context, LocalTools.Prepared prepared, LocalDocumentAssets assets) {
        parameterBytes(prepared);
        String file = fileReference(prepared);
        if (file == null) return;
        try {
            assets.requireInput(context.user(), context.session(), file);
        } catch (RequestRejected missing) {
            throw rejected(missing.code(), missing.getMessage());
        } catch (SQLException unavailable) {
            throw rejected("STATE_UNAVAILABLE", "The scoped document input is unavailable");
        }
    }

    JsonNode read(RuntimeExecution.Context context, LocalTools.Prepared request, LocalDocumentAssets assets)
            throws IOException, InterruptedException {
        enter();
        try {
            Input input = input(context, request, assets);
            Binding binding = binding(context, request, input, UUID.randomUUID().toString());
            context.grant().require(request.owner().code(), clock);
            return request.owner().validatedResult(post(request, input, binding, false, deadline(30)));
        } finally {
            transfers.release();
        }
    }

    JsonNode write(RuntimeExecution.Context context, LocalTools.Prepared request, LocalDocumentAssets assets,
                   String dispatchKey, BeforeWrite journal) throws IOException, InterruptedException {
        if (dispatchKey == null || dispatchKey.isBlank() || !request.owner().sideEffect()) {
            throw rejected("TOOL_DISPATCH_DENIED", "A DOCX write requires the committed write permit");
        }
        enter();
        long deadline = deadline(60);
        try {
            Input input = input(context, request, assets);
            Binding binding = binding(context, request, input, dispatchKey);
            // A failed durable binding aborts the POST; a recovery request can only reuse this exact record.
            journal.persist(binding);
            context.grant().require(request.owner().code(), clock);
            var result = request.owner().validatedResult(post(request, input, binding, true, deadline));
            return archive(binding, result, assets, deadline);
        } catch (SQLException unavailable) {
            throw rejected("STATE_UNAVAILABLE", "The document write receipt could not be recorded");
        } finally {
            transfers.release();
        }
    }

    JsonNode recover(Binding binding, LocalDocumentAssets assets) throws IOException, InterruptedException, SQLException {
        if (!"doc_docx_write".equals(binding.skill())) throw badConfig();
        enter();
        try {
            long deadline = deadline(60);
            var receipt = get("/v1/receipts/" + binding.request(), "doc-toolkit.receipt.read", binding, null, "application/json", deadline, MAX_JSON);
            if (receipt.statusCode() == 404) return state("UNKNOWN");
            requireSuccess(receipt.statusCode());
            var result = object(receipt.body());
            if (!binding.request().equals(result.path("requestId").textValue())) throw invalidReceipt();
            requireReceiptTime(binding, result.path("expiresAt").asText());
            return switch (result.path("state").asText()) {
                case "SUCCEEDED" -> state("SUCCEEDED").set("artifact", archive(binding, result.path("result"), assets, deadline));
                case "PROCESSING" -> state("PROCESSING");
                case "NOT_APPLIED" -> state("NOT_APPLIED");
                default -> throw invalidReceipt();
            };
        } finally {
            transfers.release();
        }
    }

    private static ObjectNode state(String value) { return JSON.createObjectNode().put("state", value); }

    private Binding binding(RuntimeExecution.Context context, LocalTools.Prepared req, Input input, String nonce) {
        String request = "docx_" + ConfirmedWrites.digest(nonce.getBytes(UTF_8)).substring("sha256:".length());
        var source = req.owner().documentSource();
        return new Binding(context.releaseId(), context.user(), context.session(), context.run(), request,
                clock.instant().getEpochSecond(), req.owner().code(), source.path("skillVersionId").asLong(),
                "sha256:" + source.path("sha256").asText(), digest(input.parameters()), input.file() == null ? null : input.file().digest());
    }

    private static Input input(RuntimeExecution.Context context, LocalTools.Prepared request, LocalDocumentAssets assets) {
        byte[] params = parameterBytes(request);
        String file = fileReference(request);
        try {
            return new Input(params, file == null ? null : assets.input(context.user(), context.session(), file));
        } catch (RequestRejected missing) {
            throw rejected(missing.code(), missing.getMessage());
        } catch (SQLException unavailable) {
            throw rejected("STATE_UNAVAILABLE", "The scoped document input is unavailable");
        }
    }

    private static byte[] parameterBytes(LocalTools.Prepared request) {
        var value = request.arguments().path("params");
        if (!value.isTextual()) throw badInputs();
        byte[] bytes = value.textValue().getBytes(UTF_8);
        if (bytes.length == 0 || bytes.length > MAX_PARAMS || !UTF_8.newEncoder().canEncode(value.textValue())) throw badInputs();
        try {
            if (!JSON.readTree(bytes).isObject()) throw badInputs();
        } catch (IOException invalid) {
            throw badInputs();
        }
        return bytes;
    }

    private static String fileReference(LocalTools.Prepared request) {
        boolean write = request.owner().sideEffect();
        String argument = write ? "templateArtifactId" : "artifactId";
        var allowed = Set.of("params", argument, write ? request.owner().businessIntentField() : "");
        if (request.arguments().properties().stream().anyMatch(value -> !allowed.contains(value.getKey()))) throw badInputs();
        var reference = request.arguments().path(argument);
        if (write && reference.isMissingNode()) return null;
        if (!reference.isTextual() || !reference.textValue().matches("art_[a-f0-9]{32}")) throw badInputs();
        return reference.textValue();
    }

    private byte[] post(LocalTools.Prepared request, Input input, Binding binding, boolean write, long deadline)
            throws IOException, InterruptedException {
        String boundary = "docx-" + UUID.randomUUID();
        var parts = new java.util.ArrayList<HttpRequest.BodyPublisher>();
        parts.add(BodyPublishers.ofString("--" + boundary + "\r\nContent-Disposition: form-data; name=\"params\"\r\n"
                + "Content-Type: application/json\r\n\r\n", UTF_8));
        parts.add(BodyPublishers.ofByteArray(input.parameters()));
        if (input.file() != null) {
            parts.add(BodyPublishers.ofString("\r\n--" + boundary + "\r\nContent-Disposition: form-data; name=\"file\"; filename=\""
                    + request.owner().documentFilename() + "\"\r\nContent-Type: " + MIME + "\r\n\r\n", UTF_8));
            parts.add(BodyPublishers.ofByteArray(input.file().bytes()));
        }
        parts.add(BodyPublishers.ofString("\r\n--" + boundary + "--\r\n", UTF_8));
        var http = HttpRequest.newBuilder(request.destination()).header("Accept", "application/json")
                .header("Authorization", "Bearer " + ticket(write ? "doc-toolkit.docx.write" : "doc-toolkit.docx.read", binding, null))
                .header("Content-Type", "multipart/form-data; boundary=" + boundary)
                .POST(BodyPublishers.concat(parts.toArray(HttpRequest.BodyPublisher[]::new)));
        if (write) http.header("Idempotency-Key", binding.request());
        var response = exchange(http, deadline, Math.min(MAX_JSON, request.owner().outputMaxBytes()));
        requireSuccess(response.statusCode());
        return response.body();
    }

    private JsonNode archive(Binding binding, JsonNode receipt, LocalDocumentAssets assets, long deadline)
            throws IOException, InterruptedException, SQLException {
        String file = receipt.path("outputFileId").asText();
        String digest = receipt.path("sha256").asText();
        var size = receipt.path("size");
        if (!binding.request().equals(receipt.path("requestId").textValue()) || !file.matches("f_[a-f0-9]{32}")
                || !MIME.equals(receipt.path("mime").textValue()) || !digestValue(digest)
                || !receipt.path("filename").asText().matches("[A-Za-z0-9_-]{1,64}\\.docx")
                || !size.isIntegralNumber() || !size.canConvertToInt() || size.intValue() < 4 || size.intValue() > MAX_FILE_BYTES) {
            throw invalidReceipt();
        }
        requireReceiptTime(binding, receipt.path("expiresAt").asText());
        var response = get("/v1/files/" + file + "/download", "doc-toolkit.file.read", binding, file, MIME, deadline, size.intValue());
        requireSuccess(response.statusCode());
        var content = response.body();
        if (!response.headers().allValues("Content-Type").equals(List.of(MIME)) || content.length != size.intValue()
                || !digest.equals(digest(content))) throw invalidReceipt();
        var local = assets.archive(binding.user(), binding.session(), binding.run(), binding.release(), binding.request(), digest, content);
        return JSON.createObjectNode().put("artifactId", local.artifactId()).put("downloadPath", local.downloadPath())
                .put("filename", local.artifactId() + ".docx").put("mime", MIME).put("size", local.bytes()).put("sha256", local.digest());
    }

    private void requireReceiptTime(Binding binding, String expiresAt) {
        try {
            var end = Instant.parse(expiresAt);
            if (!end.isAfter(clock.instant()) || end.isAfter(Instant.ofEpochSecond(binding.created()).plus(Duration.ofHours(24)))) {
                throw invalidReceipt();
            }
        } catch (java.time.format.DateTimeParseException invalid) {
            throw invalidReceipt();
        }
    }

    private HttpResponse<byte[]> get(String path, String action, Binding binding, String file, String mime, long deadline, int limit)
            throws IOException, InterruptedException {
        return exchange(HttpRequest.newBuilder(URI.create(origin + path)).GET().header("Accept", mime)
                .header("Authorization", "Bearer " + ticket(action, binding, file)), deadline, limit);
    }

    private HttpResponse<byte[]> exchange(HttpRequest.Builder request, long deadline, int limit) throws IOException, InterruptedException {
        long remaining = deadline - System.nanoTime();
        if (remaining <= 0) throw timeout();
        var result = client.sendAsync(request.timeout(Duration.ofNanos(remaining)).build(), info -> new LocalTools.LimitedBody(limit));
        try {
            return result.get(remaining, TimeUnit.NANOSECONDS);
        } catch (TimeoutException expired) {
            result.cancel(true);
            throw timeout();
        } catch (ExecutionException failed) {
            if (failed.getCause() instanceof java.net.http.HttpTimeoutException) throw timeout();
            if (failed.getCause() instanceof InstallRejected rejected) throw rejected;
            throw new IOException("The local document endpoint did not return a complete response");
        } catch (InterruptedException interrupted) {
            result.cancel(true);
            throw interrupted;
        }
    }

    private String ticket(String action, Binding binding, String file) {
        long now = clock.instant().getEpochSecond();
        if (binding.created() > now || binding.created() + 86400 <= now) throw invalidReceipt();
        var header = JSON.createObjectNode().put("alg", "RS256").put("typ", "at+jwt").put("kid", keyId);
        var payload = JSON.createObjectNode().put("iss", issuer).put("aud", AUDIENCE).put("sub", binding.user())
                .put("caller", caller).put("client_id", caller).put("tenant_id", tenant).put("target", "doc-toolkit")
                .put("token_use", "service").put("authority_mode", "offline").put("scope", action).put("action", action)
                .put("iat", now).put("nbf", now).put("exp", now + 60).put("jti", UUID.randomUUID().toString());
        payload.putObject("resource").put("kind", "standalone-app-release").put("id", application).put("version_digest", binding.release());
        payload.putObject("document_invocation").put("request_id", binding.request()).put("created_at", binding.created())
                .put("skill_code", binding.skill()).put("skill_version_id", binding.skillVersionId()).put("contract_sha256", binding.contractDigest())
                .put("session_id", binding.session()).put("run_id", binding.run()).put("params_sha256", binding.paramsDigest())
                .put("input_file_sha256", binding.inputDigest());
        if (file != null) payload.put("file_id", file);
        String data = BASE64URL.encodeToString(header.toString().getBytes(UTF_8)) + "."
                + BASE64URL.encodeToString(payload.toString().getBytes(UTF_8));
        try {
            var signer = Signature.getInstance("SHA256withRSA");
            signer.initSign(key);
            signer.update(data.getBytes(UTF_8));
            return data + "." + BASE64URL.encodeToString(signer.sign());
        } catch (GeneralSecurityException failure) {
            throw badKey();
        }
    }

    private void enter() {
        if (!transfers.tryAcquire()) throw rejected("DOCUMENT_SERVICE_BUSY", "The document transfer limit has been reached");
    }

    private static void requireSuccess(int status) {
        if (status >= 200 && status < 300) return;
        if (status == 401 || status == 403) throw rejected("TOOL_AUTH_FAILED", "The local document service rejected the ticket");
        if (Set.of(400, 413, 415, 422).contains(status)) throw badInputs();
        throw rejected("DOCUMENT_SERVICE_UNAVAILABLE", "The local document service did not complete the operation");
    }

    private static ObjectNode object(byte[] body) {
        try {
            if (JSON.readTree(body) instanceof ObjectNode result) return result;
        } catch (IOException malformed) {
            throw invalidReceipt();
        }
        throw invalidReceipt();
    }

    private static long deadline(int seconds) { return System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds); }
    private static boolean identifier(String value) { return value != null && value.matches("[A-Za-z0-9._:@-]{1,128}"); }
    private static boolean digestValue(String value) { return value != null && value.matches("[a-f0-9]{64}"); }
    private static String digest(byte[] value) { return ConfirmedWrites.digest(value).substring("sha256:".length()); }
    private static InstallRejected badConfig() { return rejected("DOCUMENT_BINDING_INVALID", "A scoped local document service configuration is required"); }
    private static InstallRejected badKey() { return rejected("DOCUMENT_SIGNING_KEY_UNAVAILABLE", "A valid local PKCS#8 RSA key is required"); }
    private static InstallRejected invalidReceipt() { return rejected("DOCUMENT_RECEIPT_INVALID", "The document result does not match the original invocation"); }
    private static InstallRejected timeout() { return rejected("TOOL_TIMEOUT", "The document service did not return within the frozen timeout"); }
    private static InstallRejected badInputs() { return rejected("TOOL_INPUT_SCHEMA_INVALID", "Provide bounded DOCX parameters and a scoped artifact ID"); }
    private static InstallRejected rejected(String code, String message) { return new InstallRejected(code, message); }
}
