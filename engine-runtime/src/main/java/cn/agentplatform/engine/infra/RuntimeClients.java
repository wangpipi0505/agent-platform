package cn.agentplatform.engine.infra;

import cn.agentplatform.common.*;
import cn.agentplatform.common.authority.*;
import cn.agentplatform.common.authority.HttpCurrentAuthorityClient.RetainedAuthorization;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.Map;
import java.util.Set;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

@Component
public class RuntimeClients implements AutoCloseable {
    private static final String PUBLISHED_PROOF = RuntimeClients.class.getName() + ".publishedProof";
    private static final String PUBLISHED_DEADLINE =
            RuntimeClients.class.getName() + ".publishedDeadline";
    private final boolean iam;
    private final CurrentAuthorityClient authority;
    private final boolean isolatedLoopback;
    private final java.net.URI publishedOrigin;
    private final org.apache.hc.client5.http.impl.classic.CloseableHttpClient publishedHttp;
    private final java.util.concurrent.ExecutorService publishedExecutor;
    private java.net.URI initialOrigin;
    private org.apache.hc.client5.http.impl.classic.CloseableHttpClient initialHttp;
    private java.util.concurrent.ScheduledExecutorService initialTimer;
    private final java.util.Set<org.apache.hc.client5.http.classic.methods.HttpPost> initialRequests =
            java.util.concurrent.ConcurrentHashMap.newKeySet();
    private final java.util.concurrent.atomic.AtomicBoolean closed = new java.util.concurrent.atomic.AtomicBoolean();

    /** Explicit legacy construction for dev/test callers. Spring always uses deployment input. */
    public RuntimeClients() {
        iam = false;
        authority = null;
        isolatedLoopback = false;
        publishedOrigin = null;
        publishedHttp = null;
        publishedExecutor = null;
    }

    @Autowired
    public RuntimeClients(
            AuthorityProperties properties,
            ObjectProvider<CurrentAuthorityClient> capability,
            @Value("${agent.services.app:http://127.0.0.1:18081}") String origin,
            @Value("${agent.services.model:http://127.0.0.1:18084}") String modelOrigin,
            org.springframework.core.env.Environment environment) {
        this(properties, capability.getIfAvailable(), origin, java.util.Arrays.asList(environment.getActiveProfiles()).contains("test"));
        if (iam) configureInitial(modelOrigin, environment.acceptsProfiles(org.springframework.core.env.Profiles.of("test")));
    }

    /**
     * Explicit isolated assembly; loopback is limited to 127.0.0.1 and never inferred from a
     * ticket.
     */
    public RuntimeClients(
            AuthorityProperties properties,
            CurrentAuthorityClient capability,
            String origin,
            boolean isolatedLoopback) {
        this(properties, capability, origin, isolatedLoopback, (java.util.concurrent.ExecutorService) null);
    }

    /** Explicit component assembly for isolated tests. */
    public RuntimeClients(AuthorityProperties properties, CurrentAuthorityClient capability,
            String appOrigin, boolean isolatedLoopback, String modelOrigin) {
        this(properties, capability, appOrigin, isolatedLoopback);
        configureInitial(modelOrigin, isolatedLoopback);
    }

    private void configureInitial(String modelOrigin, boolean isolatedLoopback) {
        org.apache.hc.client5.http.impl.io.PoolingHttpClientConnectionManager manager = null;
        try {
            if (!iam) throw new IllegalArgumentException("INITIAL_IAM_REQUIRED");
            var uri = java.net.URI.create(java.util.Objects.requireNonNull(modelOrigin));
            boolean loopback = isolatedLoopback && "http".equals(uri.getScheme()) && "127.0.0.1".equals(uri.getHost());
            if ((!"https".equals(uri.getScheme()) && !loopback) || uri.getHost() == null
                    || uri.getUserInfo() != null || uri.getRawQuery() != null || uri.getRawFragment() != null
                    || !uri.getRawPath().isEmpty() || uri.getPort() == 0 || uri.getPort() < -1 || uri.getPort() > 65535)
                throw new IllegalArgumentException("MODEL_ORIGIN_INVALID");
            initialOrigin = uri;
            manager = org.apache.hc.client5.http.impl.io.PoolingHttpClientConnectionManagerBuilder.create()
                    .setMaxConnTotal(8).setMaxConnPerRoute(8)
                    .setDefaultConnectionConfig(org.apache.hc.client5.http.config.ConnectionConfig.custom()
                            .setConnectTimeout(org.apache.hc.core5.util.Timeout.ofSeconds(1))
                            .setSocketTimeout(org.apache.hc.core5.util.Timeout.ofSeconds(5)).build()).build();
            initialHttp = org.apache.hc.client5.http.impl.classic.HttpClients.custom().setConnectionManager(manager)
                    .disableAutomaticRetries().disableRedirectHandling().disableAuthCaching().disableCookieManagement()
                    .disableContentCompression().disableConnectionState()
                    .setDefaultRequestConfig(org.apache.hc.client5.http.config.RequestConfig.custom()
                            .setConnectionRequestTimeout(org.apache.hc.core5.util.Timeout.ofSeconds(1))
                            .setResponseTimeout(org.apache.hc.core5.util.Timeout.ofSeconds(15))
                            .setAuthenticationEnabled(false).setHardCancellationEnabled(true).build())
                    .addRequestInterceptorLast((request, entity, context) -> {
                        if (!(context.getAttribute("engine.initial.beforeSend") instanceof Runnable check))
                            throw RunAuthorityStore.denied();
                        check.run(); // Concrete owner thread, after lease/connect/TLS waits.
                    }).build();
            initialTimer = java.util.concurrent.Executors.newSingleThreadScheduledExecutor(r -> {
                var thread = new Thread(r, "engine-initial-cancel"); thread.setDaemon(true); return thread;
            });
        } catch (RuntimeException | Error failure) {
            try { if (initialHttp == null && manager != null) manager.close(); }
            catch (Throwable cleanup) { failure.addSuppressed(cleanup); }
            try { close(); } catch (Throwable cleanup) { failure.addSuppressed(cleanup); }
            throw failure;
        }
    }

    public JsonNode chatInitialStream(byte[] accepted, String materialRef,
            java.util.function.Supplier<RetainedAuthorization> current,
            java.util.function.LongSupplier remainingMillis, java.util.function.Consumer<String> chunks) {
        if (initialHttp == null || initialTimer == null || closed.get()) throw RunAuthorityStore.denied();
        if (accepted == null || accepted.length < 1 || accepted.length > 2097152 || materialRef == null
                || !materialRef.matches("/internal/material-scopes/model-input/m_[a-f0-9]{32}\\?version=[a-f0-9]{64}"))
            throw initialStreamInvalid();
        if (org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive())
            throw new IllegalStateException("INITIAL_HTTP_REQUIRES_NO_TRANSACTION");
        var owner = Thread.currentThread();
        long duration = Math.min(15000, remainingMillis.getAsLong());
        if (duration < 1) throw initialStreamInvalid();
        long until = System.nanoTime() + java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(duration);
        Runnable gate = () -> {
            if (Thread.currentThread() != owner || owner.isInterrupted() || closed.get()
                    || System.nanoTime() >= until || remainingMillis.getAsLong() < 1) throw initialStreamInvalid();
            current.get().requireVerified();
            if (System.nanoTime() >= until || remainingMillis.getAsLong() < 1) throw initialStreamInvalid();
        };
        var proof = current.get();
        var ticket = authority.forward(proof.current(), new ServiceCall("model", "model.chat-stream", proof.current().call().resource()));
        proof.requireVerified(); gate.run();
        String query = java.net.URLEncoder.encode(materialRef, java.nio.charset.StandardCharsets.UTF_8);
        var request = new org.apache.hc.client5.http.classic.methods.HttpPost(initialOrigin.resolve(
                "/internal/model/chat/stream?profile=initial-chat-main-v1&materialRef=" + query));
        request.setHeader("Authorization", "Bearer " + ticket.value());
        request.setHeader(TraceContextFilter.HEADER, TraceContextFilter.current());
        request.setHeader("Accept", "text/event-stream");
        request.setEntity(new org.apache.hc.core5.http.io.entity.ByteArrayEntity(accepted.clone(), org.apache.hc.core5.http.ContentType.APPLICATION_JSON));
        var context = org.apache.hc.client5.http.protocol.HttpClientContext.create();
        context.setAttribute("engine.initial.beforeSend", gate);
        java.util.concurrent.ScheduledFuture<?> cancel = null;
        java.util.concurrent.ScheduledFuture<?> idle = null;
        initialRequests.add(request);
        try {
            if (closed.get()) throw initialStreamInvalid();
            cancel = initialTimer.schedule(request::cancel, Math.max(1, until - System.nanoTime()), java.util.concurrent.TimeUnit.NANOSECONDS);
            try (var response = initialHttp.executeOpen(null, request, context)) {
                var activity = new java.util.concurrent.atomic.AtomicLong(System.nanoTime());
                idle = initialTimer.scheduleAtFixedRate(() -> {
                    if (System.nanoTime() - activity.get() >= java.util.concurrent.TimeUnit.SECONDS.toNanos(5)) request.cancel();
                }, 500, 500, java.util.concurrent.TimeUnit.MILLISECONDS);
                gate.run();
                var types = response.getHeaders("Content-Type");
                if (response.getCode() != 200 || types.length != 1
                        || !types[0].getValue().split(";", 2)[0].trim().equalsIgnoreCase("text/event-stream")
                        || response.getEntity() == null) throw initialStreamInvalid();
                try (var input = new java.io.BufferedInputStream(response.getEntity().getContent(), 8192)) {
                    return readInitialEvents(input, gate, chunks, () -> activity.set(System.nanoTime()));
                }
            }
        } catch (java.io.IOException failure) {
            var unavailable = new PlatformException(502, "INITIAL_STREAM_UNAVAILABLE", "模型流未完整返回"); unavailable.initCause(failure); throw unavailable;
        } finally {
            request.cancel();
            if (cancel != null) cancel.cancel(false);
            if (idle != null) idle.cancel(false);
            initialRequests.remove(request);
        }
    }

    private static JsonNode readInitialEvents(java.io.InputStream input, Runnable gate,
            java.util.function.Consumer<String> chunks, Runnable activity) throws java.io.IOException {
        var mapper = new com.fasterxml.jackson.databind.ObjectMapper(com.fasterxml.jackson.core.JsonFactory.builder()
                .enable(com.fasterxml.jackson.core.StreamReadFeature.STRICT_DUPLICATE_DETECTION)
                .streamReadConstraints(com.fasterxml.jackson.core.StreamReadConstraints.builder().maxNestingDepth(32).build()).build())
                .enable(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
        byte[] line = new byte[65536];
        int used = 0, total = 0, eventBytes = 0;
        String event = null;
        var data = new StringBuilder();
        JsonNode answer = null;
        String failureCode = null;
        for (;;) {
            int next = input.read();
            if (next < 0) {
                if (used != 0 || event != null || !data.isEmpty() || (answer == null && failureCode == null)) throw initialStreamInvalid();
                gate.run();
                if (failureCode != null) throw new ConfirmedModelUnavailable(failureCode);
                return answer;
            }
            activity.run();
            if (++total > 4194304) throw initialStreamInvalid();
            if (next != '\n') {
                if (used == line.length) throw initialStreamInvalid();
                line[used++] = (byte) next; continue;
            }
            int length = used > 0 && line[used - 1] == '\r' ? used - 1 : used;
            String value;
            try { value = java.nio.charset.StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
                    .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)
                    .decode(java.nio.ByteBuffer.wrap(line, 0, length)).toString(); }
            catch (java.nio.charset.CharacterCodingException invalid) { throw initialStreamInvalid(); }
            eventBytes += used + 1; used = 0;
            if (eventBytes > 2097152) throw initialStreamInvalid();
            if (value.isEmpty()) {
                if (event == null && data.isEmpty()) { eventBytes = 0; continue; }
                if (event == null || data.isEmpty() || answer != null || failureCode != null) throw initialStreamInvalid();
                JsonNode body;
                try { body = mapper.readTree(data.toString()); }
                catch (com.fasterxml.jackson.core.JsonProcessingException invalid) { throw initialStreamInvalid(); }
                if (body == null || !body.isObject()) throw initialStreamInvalid();
                gate.run();
                if (event.equals("chunk")) {
                    if (body.size() != 1 || !body.path("text").isTextual()) throw initialStreamInvalid();
                    chunks.accept(body.path("text").textValue());
                } else if ("failed".equals(event)) {
                    var code = body.path("code").textValue();
                    if (body.size() != 1 || !("SYS-MODEL-503".equals(code) || "SYS-MODEL-504".equals(code)))
                        throw initialStreamInvalid();
                    failureCode = code;
                } else if (event.equals("final")) answer = body;
                else throw initialStreamInvalid();
                event = null; data.setLength(0); eventBytes = 0;
            } else if (value.startsWith(":")) {
                // Comments count against every transport bound and cannot keep a silent call alive indefinitely.
            } else if (value.startsWith("event:")) {
                if (event != null) throw initialStreamInvalid();
                event = value.substring(6).stripLeading();
            } else if (value.startsWith("data:")) {
                if (!data.isEmpty()) data.append('\n');
                data.append(value.substring(5).stripLeading());
            } else throw initialStreamInvalid();
        }
    }

    public static final class ConfirmedModelUnavailable extends PlatformException {
        private ConfirmedModelUnavailable(String code) {
            super("SYS-MODEL-504".equals(code) ? 504 : 503, code,
                    "SYS-MODEL-504".equals(code) ? "模型供应商响应超时" : "模型供应商暂时不可用");
        }
    }

    private static PlatformException initialStreamInvalid() {
        return new PlatformException(502, "INITIAL_STREAM_INVALID", "模型流不符合已冻结的初始调用契约");
    }

    /** The supplied executor transfers ownership to this concrete client after successful assembly. */
    RuntimeClients(
            AuthorityProperties properties,
            CurrentAuthorityClient capability,
            String origin,
            boolean isolatedLoopback,
            java.util.concurrent.ExecutorService ownedExecutor) {
        java.util.Objects.requireNonNull(properties).validate(isolatedLoopback);
        if (!"engine".equals(properties.serviceId()))
            throw new IllegalArgumentException("ENGINE_TRUST_REQUIRED");
        iam = "iam".equals(properties.mode());
        authority = capability;
        this.isolatedLoopback = isolatedLoopback;
        app = origin;
        if (iam) {
            if (authority == null) throw new IllegalStateException("IAM_CLIENT_REQUIRED");
            var uri = java.net.URI.create(java.util.Objects.requireNonNull(origin));
            boolean isolated =
                    isolatedLoopback
                            && "http".equals(uri.getScheme())
                            && "127.0.0.1".equals(uri.getHost());
            if ((!"https".equals(uri.getScheme()) && !isolated)
                    || uri.getHost() == null
                    || uri.getUserInfo() != null
                    || uri.getRawQuery() != null
                    || uri.getRawFragment() != null
                    || !uri.getRawPath().isEmpty()
                    || uri.getPort() == 0
                    || uri.getPort() < -1
                    || uri.getPort() > 65535)
                throw new IllegalArgumentException("APP_ORIGIN_INVALID");
            publishedOrigin = uri;
            var manager =
                    org.apache.hc.client5.http.impl.io.PoolingHttpClientConnectionManagerBuilder
                            .create()
                            .setDefaultConnectionConfig(
                                    org.apache.hc.client5.http.config.ConnectionConfig.custom()
                                            .setConnectTimeout(
                                                    org.apache.hc.core5.util.Timeout.ofMilliseconds(
                                                            1000))
                                            .setSocketTimeout(
                                                    org.apache.hc.core5.util.Timeout.ofMilliseconds(
                                                            2000))
                                            .build())
                            .build();
            publishedHttp =
                    org.apache.hc.client5.http.impl.classic.HttpClients.custom()
                            .setConnectionManager(manager)
                            .disableAutomaticRetries()
                            .disableRedirectHandling()
                            .disableCookieManagement()
                            .disableAuthCaching()
                            .disableContentCompression()
                            .disableConnectionState()
                            .addRequestInterceptorLast(
                                    (request, entity, context) -> {
                                        if (!(context.getAttribute(PUBLISHED_PROOF)
                                                        instanceof RetainedAuthorization proof)
                                                || !(context.getAttribute(PUBLISHED_DEADLINE)
                                                        instanceof Long deadline))
                                            throw RunAuthorityStore.denied();
                                        // Apache 5.4.4 ConnectExec finishes lease/connect/TLS before
                                        // MainClientExec runs these interceptors, then sends GET.
                                        // Verify the private capture here without rebinding a caller
                                        // ThreadLocal frame on this transport thread.
                                        proof.requireVerified();
                                        if (deadline - System.nanoTime() <= 0) throw unavailable();
                                    })
                            .setDefaultRequestConfig(
                                    org.apache.hc.client5.http.config.RequestConfig.custom()
                                            .setConnectionRequestTimeout(
                                                    org.apache.hc.core5.util.Timeout.ofMilliseconds(
                                                            1000))
                                            .setResponseTimeout(
                                                    org.apache.hc.core5.util.Timeout.ofMilliseconds(
                                                            2000))
                                            .setAuthenticationEnabled(false)
                                            .setHardCancellationEnabled(true)
                                            .build())
                            .build();
            publishedExecutor =
                    ownedExecutor != null
                            ? ownedExecutor
                            : java.util.concurrent.Executors.newThreadPerTaskExecutor(
                                    Thread.ofVirtual().name("app-published-", 0).factory());
        } else {
            publishedOrigin = null;
            publishedHttp = null;
            publishedExecutor = null;
        }
    }

    public boolean iamEnabled() {
        return iam;
    }

    public Runnable portalSessionStream(String code, String session, Actor actor) {
        var call = new ServiceCall("engine", PortalRuntimeRoutes.STREAM_ACTION,
                PortalRuntimeRoutes.sessionResource(code, session));
        var auth = org.springframework.security.core.context.SecurityContextHolder.getContext().getAuthentication();
        if (authority == null || auth == null
                || !(auth.getPrincipal() instanceof org.springframework.security.oauth2.jwt.Jwt ticket))
            throw RunAuthorityStore.denied();
        var opening = AuthorityContext.requireInitialFor(actor, call.resource());
        var current = opening.current();
        if (!call.equals(current.call()) || !"gateway".equals(current.caller())
                || !"PORTAL".equals(current.operation().sourceKind())
                || !"PORTAL".equals(current.operation().originKind())) throw RunAuthorityStore.denied();
        // The pump has no thread-bound request frame. It rechecks this exact ticket and never renews it.
        return new Runnable() {
            private RetainedAuthorization latest = opening;
            private long nextCheck = System.nanoTime();
            @Override public void run() {
                long now = System.nanoTime();
                if (now - nextCheck >= 0) {
                    latest = authority.authorizeRetained(ticket.getTokenValue(), call);
                    if (!actor.equals(latest.current().actor())
                            || !current.delegation().equals(latest.current().delegation())
                            || !current.authorizationVersion().equals(latest.current().authorizationVersion()))
                        throw RunAuthorityStore.denied();
                    nextCheck = now + java.util.concurrent.TimeUnit.SECONDS.toNanos(1);
                }
                latest.requireVerified();
            }
        };
    }

    public JsonNode publishedForRuntime(String code, Actor actor) {
        return publishedForRuntime(code, actor, null);
    }

    public JsonNode publishedForRuntime(String code, Actor actor, String environment) {
        if (!iam) return environment == null
                ? get("app", "/internal/apps/" + code + "/published", actor)
                : configRequest(() -> get("app", "/internal/apps/" + code + "/published?environment=" + environment, actor));
        var current = AuthorityContext.current();
        var resource = PortalRuntimeRoutes.isPinnedTaskCall(current.call(), code) || PortalRuntimeRoutes.isSessionTurn(current)
                || PortalRuntimeRoutes.memoryForApp(current.call().resource(), code)
                ? current.call().resource() : PortalRuntimeRoutes.appResource(code);
        var retained = AuthorityContext.requireInitialFor(actor, resource);
        return published(code, retained, environment);
    }

    public JsonNode published(String code, RetainedAuthorization retained) {
        return published(code, retained, null);
    }

    public JsonNode published(String code, RetainedAuthorization retained, String environment) {
        if (environment == null) return readPublished(code, retained, null);
        return configRequest(() -> readPublished(code, retained, environment));
    }

    private JsonNode readPublished(String code, RetainedAuthorization retained, String environment) {
        if (!iam || publishedHttp == null || publishedExecutor.isShutdown()) throw unavailable();
        AuthorityContext.requireBound(retained);
        MetadataSelectors.code(code);
        var current = retained.current();
        var root = current.call().resource();
        boolean runtimeRead = PortalRuntimeRoutes.permitsPublishedRead(current.call().action())
                && PortalRuntimeRoutes.appResource(code).equals(root)
                || Set.of("proxy.engine.get.MemoryController.get", "proxy.engine.patch.MemoryController.patch")
                       .contains(current.call().action())
                    && PortalRuntimeRoutes.memoryForApp(root, code)
                || PortalRuntimeRoutes.isSessionTurn(current) && PortalRuntimeRoutes.sessionForApp(root, code);
        boolean runRead = ("proxy.engine.post.RunController.run".equals(current.call().action())
                && "app-version".equals(root.kind())
                && root.id().matches(java.util.regex.Pattern.quote(code) + "@[1-9][0-9]*"))
                || PortalRuntimeRoutes.isPinnedTaskCall(current.call(), code);
        boolean portal = "PORTAL".equals(current.operation().sourceKind()) && "PORTAL".equals(current.operation().originKind());
        boolean integrated = IntegrationTaskRoutes.starts(current.call(), code)
                && "INTEGRATION".equals(current.operation().sourceKind()) && "INTEGRATION".equals(current.operation().originKind());
        if (!"gateway".equals(current.caller())
                || !"engine".equals(current.call().target())
                || !(runtimeRead || runRead)
                || !(portal || integrated)
                || !root.equals(current.operation().resource()))
            throw RunAuthorityStore.denied();
        String selector = environment == null ? "" : "?environment=" + environment;
        if (environment != null && !environment.matches("[a-z][a-z0-9-]{0,31}"))
            throw new PlatformException(400, "INVALID_INPUT", "environment 格式不合法");
        var request = new org.apache.hc.client5.http.classic.methods.HttpGet(
                publishedOrigin.resolve("/internal/apps/" + code + "/published" + selector));
        var value = authorizedResourceRequest(request, "app", "app.published.read", retained, environment != null);
        var no = value.path("versionNo");
        var id = value.path("appVersionId");
        var alias = value.path("versionId");
        if (!value.path("appCode").isTextual()
                || !code.equals(value.path("appCode").textValue())
                || !no.isIntegralNumber()
                || !no.canConvertToLong()
                || no.longValue() < 1
                || !id.isIntegralNumber()
                || !id.canConvertToLong()
                || id.longValue() < 1
                || !alias.isIntegralNumber()
                || !alias.canConvertToLong()
                || alias.longValue() != id.longValue()
                || !(code + "@" + no.longValue()).equals(value.path("appVersionKey").asText())
                || !value.path("candidateSha256").asText().matches("[0-9a-f]{64}")
                || (runRead && (!root.id().equals(value.path("appVersionKey").asText())
                        || !root.versionDigest().equals(value.path("candidateSha256").asText()))))
            throw unavailable();
        AuthorityContext.requireBound(retained);
        return value;
    }

    public JsonNode deployResourceSnapshot(String code, String releaseId, String digest, String environment,
            boolean admission, Actor actor, RetainedAuthorization retained) {
        MetadataSelectors.code(code);
        var url = org.springframework.web.util.UriComponentsBuilder
                .fromPath("/internal/apps/" + code + "/deploy-resource-snapshot");
        if (releaseId != null) url.queryParam("configReleaseId", releaseId);
        if (digest != null) url.queryParam("releaseDigest", digest);
        if (environment != null) url.queryParam("environment", environment);
        if (admission) url.queryParam("admission", true);
        String path = url.build().encode().toUriString();
        if (!iam) return configRequest(() -> get("app", path, actor));
        var request = new org.apache.hc.client5.http.classic.methods.HttpGet(publishedOrigin.resolve(path));
        return configRequest(() -> authorizedResourceRequest(request, "app", DeployResourceRoutes.SNAPSHOT, retained, true));
    }

    public JsonNode deployResourceChecks(String service, JsonNode body, Actor actor, RetainedAuthorization retained) {
        String path = "/internal/deploy/resources/check";
        if (!iam) return post(service, path, body, actor);
        String action = switch (service) {
            case "model" -> DeployResourceRoutes.MODEL;
            case "skill" -> DeployResourceRoutes.SKILL;
            default -> throw RunAuthorityStore.denied();
        };
        var uri = java.net.URI.create(base(service));
        boolean loopback = isolatedLoopback && "http".equals(uri.getScheme()) && "127.0.0.1".equals(uri.getHost());
        if ((!"https".equals(uri.getScheme()) && !loopback) || uri.getHost() == null || uri.getUserInfo() != null
                || uri.getRawQuery() != null || uri.getRawFragment() != null
                || !uri.getRawPath().isEmpty()) throw unavailable();
        var request = new org.apache.hc.client5.http.classic.methods.HttpPost(uri.resolve(path));
        request.setEntity(new org.apache.hc.core5.http.io.entity.StringEntity(Json.write(body),
                org.apache.hc.core5.http.ContentType.APPLICATION_JSON));
        return authorizedResourceRequest(request, service, action, retained, false);
    }

    private JsonNode authorizedResourceRequest(org.apache.hc.client5.http.classic.methods.HttpUriRequestBase request,
            String target, String action, RetainedAuthorization retained, boolean configErrors) {
        if (!iam || publishedHttp == null || publishedExecutor.isShutdown()) throw unavailable();
        AuthorityContext.requireBound(retained);
        var current = retained.current();
        var root = current.call().resource();
        if (!"gateway".equals(current.caller()) || !"engine".equals(current.call().target())
                || current.operation() == null || !root.equals(current.operation().resource()))
            throw RunAuthorityStore.denied();
        var forwarded = authority.forward(current, new ServiceCall(target, action, root));
        AuthorityContext.requireBound(retained);
        request.setHeader("Authorization", "Bearer " + forwarded.value());
        String traceId = TraceContextFilter.current();
        request.setHeader(TraceContextFilter.HEADER, traceId);
        request.setHeader("Accept", "application/json");
        request.setHeader("Accept-Encoding", "identity");
        java.util.concurrent.Future<PublishedResponse> response = null;
        try {
            long deadline =
                    System.nanoTime()
                            + java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(2000);
            var context = org.apache.hc.client5.http.protocol.HttpClientContext.create();
            context.setAttribute(PUBLISHED_PROOF, retained);
            context.setAttribute(PUBLISHED_DEADLINE, deadline);
            // Disable Apache's request retry/redirect/auth/compression chains per instance. This
            // constrains actual HTTP dispatch; TCP address connection attempts are not GET replays.
            response =
                    publishedExecutor.submit(
                            () -> {
                                try (var trace = TraceContextFilter.bind(traceId)) {
                                    return publishedHttp.execute(
                                            request,
                                            context,
                                            upstream -> {
                                                try {
                                                    for (var encoding :
                                                            upstream.getHeaders("Content-Encoding"))
                                                        if (!"identity"
                                                                .equalsIgnoreCase(
                                                                        encoding.getValue()))
                                                            throw new java.io.IOException(
                                                                    "APP_CONTENT_ENCODING");
                                                    var bytes = new java.io.ByteArrayOutputStream();
                                                    if (upstream.getEntity() != null)
                                                        try (var input =
                                                                upstream.getEntity().getContent()) {
                                                            byte[] part = new byte[8192];
                                                            int count;
                                                            while ((count = input.read(part))
                                                                    != -1) {
                                                                if (count
                                                                        > 4194304 - bytes.size()) {
                                                                    // Cancel before stream/response
                                                                    // close: graceful close may
                                                                    // drain an
                                                                    // unbounded entity. Apache
                                                                    // discards the endpoint
                                                                    // immediately.
                                                                    request.cancel();
                                                                    throw new java.io.IOException(
                                                                            "APP_BODY_LIMIT");
                                                                }
                                                                bytes.write(part, 0, count);
                                                            }
                                                        }
                                                    return new PublishedResponse(
                                                            upstream.getCode(),
                                                            bytes.toByteArray());
                                                } catch (java.io.IOException
                                                        | RuntimeException failure) {
                                                    request.cancel();
                                                    throw failure;
                                                }
                                            });
                                }
                            });
            // Socket response timeouts reset with activity. The outer future covers headers and
            // the entire body together, including a body which stalls after initial bytes.
            long remaining = deadline - System.nanoTime();
            if (remaining <= 0) throw unavailable();
            var result = response.get(remaining, java.util.concurrent.TimeUnit.NANOSECONDS);
            AuthorityContext.requireBound(retained);
            int status = result.status();
            if (status != 200) {
                if (PlanImportBinding.WRITE.equals(action)) throw planImportError(status, result.body());
                if (configErrors) throw configError(status, result.body());
                if (status >= 400 && status <= 599)
                    throw new PlatformException(status, "APP_PUBLISHED_HTTP_" + status, "应用发布读取失败");
                throw unavailable();
            }
            JsonNode envelope;
            try {
                envelope =
                        Json.read(
                                new String(result.body(), java.nio.charset.StandardCharsets.UTF_8));
            } catch (RuntimeException invalidJson) {
                throw unavailable();
            }
            if (!envelope.isObject()
                    || !"OK".equals(envelope.path("code").asText())
                    || !envelope.path("data").isObject()) throw unavailable();
            return envelope.path("data");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw unavailable();
        } catch (java.util.concurrent.ExecutionException e) {
            if (e.getCause() instanceof PlatformException failure) throw failure;
            throw unavailable();
        } catch (java.util.concurrent.TimeoutException
                | java.util.concurrent.CancellationException e) {
            throw unavailable();
        } catch (PlatformException e) {
            throw e;
        } catch (RuntimeException e) {
            throw unavailable();
        } finally {
            request.cancel();
            if (response != null && !response.isDone()) response.cancel(true);
        }
    }

    private static JsonNode configRequest(java.util.function.Supplier<JsonNode> request) {
        try {
            return request.get();
        } catch (org.springframework.web.client.RestClientResponseException upstream) {
            throw configError(upstream.getStatusCode().value(), upstream.getResponseBodyAsByteArray());
        } catch (org.springframework.web.client.ResourceAccessException failure) {
            org.slf4j.LoggerFactory.getLogger(RuntimeClients.class).warn("DEPLOY_SNAPSHOT_TRANSPORT_UNAVAILABLE");
            throw configUnavailable();
        } catch (PlatformException failure) {
            if (failure.code().startsWith("APP_PUBLISHED_")) {
                org.slf4j.LoggerFactory.getLogger(RuntimeClients.class)
                        .warn("DEPLOY_SNAPSHOT_FAILED reason={}", failure.code());
                throw configUnavailable();
            }
            throw failure;
        }
    }

    private static PlatformException configError(int status, byte[] bytes) {
        String code;
        try {
            code = Json.read(new String(bytes, java.nio.charset.StandardCharsets.UTF_8)).path("code").asText();
        } catch (RuntimeException invalid) {
            code = "";
        }
        if (status == 400 && "INVALID_INPUT".equals(code))
            return new PlatformException(400, code, "发布资源请求参数无效");
        if (status == 404 && "CONFIG_RELEASE_NOT_FOUND".equals(code))
            return new PlatformException(404, code, "未找到指定配置发布");
        if (status == 409 && Set.of("RELEASE_DIGEST_MISMATCH", "APP_PUBLICATION_CHANGED").contains(code))
            return new PlatformException(409, "RELEASE_DIGEST_MISMATCH", "配置发布与当前上下文不符");
        if (status == 401 || status == 403) {
            if (!Set.of("CONFIG_ENVIRONMENT_DENIED", "PLATFORM_CAPABILITY_DENIED", "RESOURCE_MANIFEST_FORBIDDEN").contains(code))
                code = "SYS-AUTH-403";
            return new PlatformException(403, code, "当前权限不允许读取该发布");
        }
        org.slf4j.LoggerFactory.getLogger(RuntimeClients.class).warn("DEPLOY_SNAPSHOT_FAILED upstreamStatus={}", status);
        return configUnavailable();
    }

    private static PlatformException configUnavailable() {
        return new PlatformException(503, "RUN_CONFIG_UNAVAILABLE", "权威发布快照服务暂不可用");
    }

    private static PlatformException unavailable() {
        return new PlatformException(503, "APP_PUBLISHED_UNAVAILABLE", "应用发布读取暂不可用");
    }

    private record PublishedResponse(int status, byte[] body) {}

    @jakarta.annotation.PreDestroy
    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) return;
        initialRequests.forEach(org.apache.hc.client5.http.classic.methods.HttpPost::cancel);
        Throwable failure = null;
        try { if (initialTimer != null) initialTimer.shutdownNow(); }
        catch (Throwable close) { failure = close; }
        try { if (initialHttp != null) initialHttp.close(org.apache.hc.core5.io.CloseMode.IMMEDIATE); }
        catch (Throwable close) { if (failure == null) failure = close; else failure.addSuppressed(close); }
        try { if (publishedHttp != null) publishedHttp.close(org.apache.hc.core5.io.CloseMode.IMMEDIATE); }
        catch (Throwable close) { if (failure == null) failure = close; else failure.addSuppressed(close); }
        try { skillHttp.shutdownNow(); }
        catch (Throwable close) { if (failure == null) failure = close; else failure.addSuppressed(close); }
        if (publishedExecutor != null) {
            publishedExecutor.shutdownNow();
            try {
                if (!publishedExecutor.awaitTermination(
                        1000, java.util.concurrent.TimeUnit.MILLISECONDS))
                    throw new IllegalStateException("APP_CLIENT_SHUTDOWN_INCOMPLETE");
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                if (failure == null) failure = e; else failure.addSuppressed(e);
            } catch (RuntimeException e) {
                if (failure == null) failure = e; else failure.addSuppressed(e);
            }
        }
        if (initialTimer != null) try {
            if (!initialTimer.awaitTermination(1000, java.util.concurrent.TimeUnit.MILLISECONDS))
                throw new IllegalStateException("INITIAL_CLIENT_SHUTDOWN_INCOMPLETE");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt(); if (failure == null) failure = e; else failure.addSuppressed(e);
        } catch (RuntimeException e) { if (failure == null) failure = e; else failure.addSuppressed(e); }
        if (failure instanceof RuntimeException runtime) throw runtime;
        if (failure instanceof Error error) throw error;
        if (failure != null) throw new IllegalStateException(failure);
    }

    private void legacy(String service) {
        base(service);
        if (iam) throw new PlatformException(403, "IAM_LEGACY_CLIENT_FORBIDDEN", "当前服务调用必须使用已核验授权");
    }

    private static org.springframework.http.client.SimpleClientHttpRequestFactory requestFactory() {
        var factory = new org.springframework.http.client.SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(5000);
        factory.setReadTimeout(120000);
        return factory;
    }

    private final RestClient http = RestClient.builder().requestFactory(requestFactory()).build();
    private final RestClient probes = probeClient();

    private static RestClient probeClient() {
        var factory = requestFactory();
        factory.setReadTimeout(5000);
        return RestClient.builder().requestFactory(factory).build();
    }

    @Value("${agent.services.app:http://127.0.0.1:18081}")
    String app;

    @Value("${agent.services.skill:http://127.0.0.1:18083}")
    String skill;

    @Value("${agent.services.model:http://127.0.0.1:18084}")
    String model;

    public JsonNode planSkill(RetainedAuthorization proof, String code, long callId, Object body) {
        return ownedSkill(proof, code, callId, body, false);
    }

    public JsonNode flowSkill(RetainedAuthorization proof, String code, long callId, Object body) {
        return ownedSkill(proof, code, callId, body, true);
    }

    private JsonNode ownedSkill(RetainedAuthorization proof, String code, long callId, Object body, boolean flow) {
        if (!iam || callId < 1) throw RunAuthorityStore.denied();
        proof.requireVerified();
        var current = proof.current();
        if (!"engine".equals(current.caller()) || !"run.advance".equals(current.call().action())
                || !(flow ? "INTEGRATION" : "PORTAL").equals(current.operation().originKind())
                || !IntegrationTaskRoutes.versionRoot(current.call().resource()))
            throw RunAuthorityStore.denied();
        MetadataSelectors.code(code);
        boolean read = body == null;
        String path = flow ? read ? IntegrationTaskRoutes.FLOW_SKILL_FACT_PATH.replace("{callId}", Long.toString(callId))
                : IntegrationTaskRoutes.FLOW_SKILL_EXECUTE_PATH.replace("{code}", code).replace("{callId}", Long.toString(callId))
                : read ? "/internal/skill-facts/" + callId : "/internal/skills/" + code + "/execute";
        String action = flow ? read ? IntegrationTaskRoutes.FLOW_SKILL_FACT : IntegrationTaskRoutes.FLOW_SKILL_EXECUTE
                : read ? "skill.fact.read" : "skill.execute";
        var ticket = authority.forward(current, new ServiceCall("skill", action, current.call().resource()));
        var request = java.net.http.HttpRequest.newBuilder(java.net.URI.create(skill).resolve(path))
                .timeout(java.time.Duration.ofSeconds(30)).header("Authorization", "Bearer " + ticket.value())
                .header("Content-Type", "application/json").header(TraceContextFilter.HEADER, TraceContextFilter.current());
        if (read) request.GET(); else request.POST(java.net.http.HttpRequest.BodyPublishers.ofString(Json.write(body)));
        proof.requireVerified();
        try {
            var response = skillHttp.send(request.build(), java.net.http.HttpResponse.BodyHandlers.ofInputStream());
            try (var stream = response.body()) {
                if (response.statusCode() != 200) throw new PlatformException(response.statusCode(),
                        "SKILL_SERVICE_FAILED", "技能服务返回 HTTP " + response.statusCode());
                byte[] bytes = stream.readNBytes(2097153);
                if (bytes.length > 2097152) throw unavailable();
                return unwrap(new String(bytes, java.nio.charset.StandardCharsets.UTF_8));
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw unavailable();
        } catch (java.io.IOException unavailable) {
            throw unavailable();
        }
    }

    private final java.net.http.HttpClient skillHttp = java.net.http.HttpClient.newBuilder()
            .connectTimeout(java.time.Duration.ofSeconds(3)).followRedirects(java.net.http.HttpClient.Redirect.NEVER).build();

    public JsonNode get(String service, String path, Actor actor) {
        legacy(service);
        return unwrap(
                (path.startsWith("/internal/skill-facts/") ? probes : http)
                        .get()
                        .uri(base(service) + path)
                        .header("Authorization", "Bearer " + ServiceTokens.issue(actor))
                        .header(TraceContextFilter.HEADER, TraceContextFilter.current())
                        .retrieve()
                        .body(String.class));
    }

    public JsonNode post(String service, String path, Object body, Actor actor) {
        legacy(service);
        return unwrap(
                http.post()
                        .uri(base(service) + path)
                        .header("Authorization", "Bearer " + ServiceTokens.issue(actor))
                        .header(TraceContextFilter.HEADER, TraceContextFilter.current())
                        .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                        .body(body)
                        .retrieve()
                        .body(String.class));
    }

    public JsonNode writePlanDraft(String code, JsonNode request, Actor actor) {
        var path = PlanImportBinding.INTERNAL_TEMPLATE.replace("{code}", MetadataSelectors.code(code));
        if (!iam) {
            try {
                return post("app", path, request, actor);
            } catch (org.springframework.web.client.RestClientResponseException response) {
                throw planImportError(response.getStatusCode().value(), response.getResponseBodyAsByteArray());
            }
        }
        var opening = AuthorityContext.requireInitialFor(actor, PlanImportBinding.draft(code));
        if (!PlanImportBinding.ENTER.equals(opening.current().call().action()))
            throw RunAuthorityStore.denied();
        var outbound = new org.apache.hc.client5.http.classic.methods.HttpPost(publishedOrigin.resolve(path));
        outbound.setEntity(new org.apache.hc.core5.http.io.entity.StringEntity(Json.write(request),
                org.apache.hc.core5.http.ContentType.APPLICATION_JSON));
        return authorizedResourceRequest(outbound, "app", PlanImportBinding.WRITE, opening, false);
    }

    public JsonNode draftDebugCandidate(DraftDebugBinding.Candidate candidate,
            HttpCurrentAuthorityClient.RetainedAuthorization opening) {
        var path = DraftDebugBinding.READ.replace("{code}", candidate.appCode())
                + "?draftRev=" + candidate.draftRev() + "&candidateSha256=" + candidate.candidateSha256();
        var request = new org.apache.hc.client5.http.classic.methods.HttpGet(publishedOrigin.resolve(path));
        try {
            return authorizedResourceRequest(request, "app", DraftDebugBinding.READ_ACTION, opening, false);
        } catch (PlatformException failure) {
            if (failure.status() == 409) throw DraftDebugBinding.stale();
            throw failure;
        }
    }

    public void requireDraftDebugAccess(String appCode, String runId,
            HttpCurrentAuthorityClient.RetainedAuthorization proof) {
        if (!DraftDebugRunBinding.of(runId).equals(proof.current().call().resource())) throw DraftDebugRunBinding.denied();
        var outbound = new org.apache.hc.client5.http.classic.methods.HttpPost(publishedOrigin.resolve(DraftDebugRunBinding.ACCESS));
        outbound.setEntity(new org.apache.hc.core5.http.io.entity.StringEntity(Json.write(Map.of("appCode", appCode, "runId", runId)),
                org.apache.hc.core5.http.ContentType.APPLICATION_JSON));
        try {
            var result = authorizedResourceRequest(outbound, "app", DraftDebugRunBinding.ACCESS_ACTION, proof, false);
            var subject = proof.current().actor();
            if (!result.path("allowed").asBoolean() || !subject.tenantId().equals(result.path("tenantId").textValue())
                    || !subject.principalId().equals(result.path("principalId").textValue())) throw DraftDebugRunBinding.denied();
        } catch (PlatformException failure) {
            if (failure.status() == 403) throw DraftDebugRunBinding.denied();
            throw failure;
        }
    }

    private static PlatformException planImportError(int status, byte[] body) {
        var code = "";
        try {
            code = Json.read(new String(body, java.nio.charset.StandardCharsets.UTF_8)).path("code").asText();
        } catch (RuntimeException ignored) {
            // Only a known response code is exposed to the portal.
        }
        return switch (status) {
            case 400 -> new PlatformException(400, "INVALID_INPUT", "计划导入参数无效");
            case 401, 403 -> new PlatformException(403, "PLAN_IMPORT_FORBIDDEN", "当前权限不允许导入该草稿");
            case 404 -> new PlatformException(404, "APP_NOT_FOUND", "目标应用不存在");
            case 409 -> Set.of("DRAFT_CONFLICT", "REQUEST_REPLAY", "PLAN_DIGEST_CHANGED", "APP_STATE",
                    "APP_TYPE", "CAPABILITY_SOURCE_CONFLICT").contains(code)
                    ? new PlatformException(409, code, "计划导入与现有草稿或请求记录冲突")
                    : new PlatformException(409, "PLAN_IMPORT_CONFLICT", "目标草稿暂不能导入计划");
            default -> new PlatformException(503, "PLAN_IMPORT_UNAVAILABLE", "计划导入服务暂不可用");
        };
    }

    /** 取消专用小收据传输；不改变普通执行的超时，不透传用户票据，也不重试外部动作。 */
    public JsonNode cancelSkillCall(long callId, Object body, Actor actor, long deadline) {
        legacy("skill");
        if (callId < 1) throw new IllegalArgumentException("callId");
        java.net.HttpURLConnection connection = null;
        try {
            var origin = java.net.URI.create(skill);
            if (!java.util.Set.of("http", "https").contains(origin.getScheme()) || origin.getHost() == null
                    || origin.getRawUserInfo() != null || origin.getRawQuery() != null || origin.getRawFragment() != null
                    || !(origin.getPath().isEmpty() || origin.getPath().equals("/"))) throw new IllegalArgumentException("skill origin");
            byte[] request = Json.write(body).getBytes(java.nio.charset.StandardCharsets.UTF_8);
            if (request.length > 1024) throw new IllegalArgumentException("cancel body");
            long until = Math.min(deadline, System.nanoTime() + 2_000_000_000L);
            connection = (java.net.HttpURLConnection) origin.resolve("/internal/skill-calls/" + callId + "/cancel").toURL().openConnection();
            connection.setInstanceFollowRedirects(false); connection.setRequestMethod("POST"); connection.setDoOutput(true);
            connection.setConnectTimeout(Math.min(1000, cancelRemaining(until))); connection.setReadTimeout(cancelRemaining(until));
            connection.setRequestProperty("Authorization", "Bearer " + ServiceTokens.issue(actor));
            connection.setRequestProperty(TraceContextFilter.HEADER, TraceContextFilter.current());
            connection.setRequestProperty("Content-Type", "application/json"); connection.setFixedLengthStreamingMode(request.length);
            try (var output = connection.getOutputStream()) { output.write(request); }
            connection.setReadTimeout(cancelRemaining(until));
            if (connection.getResponseCode() != 200) throw new java.io.IOException("cancel status");
            String response;
            try (var input = connection.getInputStream(); var output = new java.io.ByteArrayOutputStream()) {
                byte[] buffer = new byte[4096];
                while (true) {
                    connection.setReadTimeout(cancelRemaining(until)); int count = input.read(buffer);
                    if (count < 0) break;
                    if (output.size() + count > 65536) throw new java.io.IOException("cancel receipt size");
                    output.write(buffer, 0, count);
                }
                response = output.toString(java.nio.charset.StandardCharsets.UTF_8);
            }
            cancelRemaining(until);
            JsonNode envelope = Json.read(response), data = envelope.path("data");
            if (!"OK".equals(envelope.path("code").asText()) || !data.isObject()
                    || !data.path("localCallMatched").isBoolean() || !data.path("cancelRequested").isBoolean()
                    || !data.path("reason").isTextual() || data.path("reason").asText().isBlank()
                    || data.path("reason").asText().length() > 128) throw new java.io.IOException("cancel receipt shape");
            return Json.tree(java.util.Map.of("localCallMatched", data.path("localCallMatched").asBoolean(),
                    "cancelRequested", data.path("cancelRequested").asBoolean(), "reason", data.path("reason").asText()));
        } catch (Exception failure) {
            throw new PlatformException(502, "PROCESS_CANCEL_UNCONFIRMED", "技能取消请求未确认，运行取消状态保持不变");
        } finally {
            if (connection != null) connection.disconnect();
        }
    }

    private static int cancelRemaining(long deadline) throws java.io.IOException {
        long millis = (deadline - System.nanoTime()) / 1_000_000;
        if (millis < 1) throw new java.io.IOException("cancel deadline");
        return (int) Math.min(2000, millis);
    }

    private String base(String service) {
        if (service == null) throw RunAuthorityStore.denied();
        return switch (service) {
            case "app" -> app;
            case "skill" -> skill;
            case "model" -> model;
            default -> throw RunAuthorityStore.denied();
        };
    }

    private JsonNode unwrap(String text) {
        JsonNode n = Json.read(text);
        if (n.has("code")) {
            if (!n.path("code").asText().equals("OK"))
                throw new PlatformException(502, "UPSTREAM_ERROR", n.path("message").asText());
            return n.path("data");
        }
        return n;
    }

    public JsonNode chatStream(
            Object body, Actor actor, java.util.function.Consumer<String> onChunk) {
        legacy("model");
        java.net.HttpURLConnection connection = null;
        try {
            connection =
                    (java.net.HttpURLConnection)
                            java.net
                                    .URI
                                    .create(model + "/internal/model/chat/stream")
                                    .toURL()
                                    .openConnection();
            connection.setRequestMethod("POST");
            connection.setConnectTimeout(5000);
            connection.setReadTimeout(120000);
            connection.setDoOutput(true);
            connection.setRequestProperty("Content-Type", "application/json");
            connection.setRequestProperty("Accept", "text/event-stream");
            connection.setRequestProperty("Authorization", "Bearer " + ServiceTokens.issue(actor));
            connection.setRequestProperty(TraceContextFilter.HEADER, TraceContextFilter.current());
            try (var output = connection.getOutputStream()) {
                output.write(Json.write(body).getBytes(java.nio.charset.StandardCharsets.UTF_8));
            }
            if (connection.getResponseCode() != 200)
                throw new PlatformException(
                        502, "MODEL_STREAM_ERROR", "模型流请求失败 HTTP " + connection.getResponseCode());
            try (var reader =
                    new java.io.BufferedReader(
                            new java.io.InputStreamReader(
                                    connection.getInputStream(),
                                    java.nio.charset.StandardCharsets.UTF_8))) {
                String event = "message", line;
                StringBuilder data = new StringBuilder();
                while ((line = reader.readLine()) != null) {
                    if (line.length() > 4194304)
                        throw new PlatformException(502, "MODEL_STREAM_LIMIT", "模型流事件超过上限");
                    if (line.startsWith("event:")) event = line.substring(6).trim();
                    else if (line.startsWith("data:")) {
                        if (!data.isEmpty()) data.append('\n');
                        data.append(line.substring(5).stripLeading());
                    } else if (line.isEmpty() && !data.isEmpty()) {
                        JsonNode value = Json.read(data.toString());
                        if (event.equals("chunk")) onChunk.accept(value.path("text").asText());
                        else if (event.equals("final")) return value;
                        else if (event.equals("error"))
                            throw new PlatformException(
                                    502,
                                    "MODEL_STREAM_ERROR",
                                    value.path("message").asText("模型流失败"));
                        data.setLength(0);
                        event = "message";
                    }
                }
            }
            throw new PlatformException(502, "MODEL_STREAM_INCOMPLETE", "模型流缺少最终完整响应");
        } catch (java.io.IOException e) {
            throw new PlatformException(502, "MODEL_STREAM_IO", "模型流连接中断：" + e.getMessage());
        } finally {
            if (connection != null) connection.disconnect();
        }
    }
}
