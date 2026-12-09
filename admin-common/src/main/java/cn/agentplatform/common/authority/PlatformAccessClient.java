package cn.agentplatform.common.authority;

import cn.agentplatform.common.Json;
import cn.agentplatform.common.PlatformException;
import cn.agentplatform.common.TraceContextFilter;
import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;

import java.net.http.HttpClient;
import java.time.Duration;

public final class PlatformAccessClient {
    private final RestClient app;

    public PlatformAccessClient(@Value("${agent.services.app}") String origin) {
        var http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2))
                .followRedirects(HttpClient.Redirect.NEVER).build();
        var factory = new JdkClientHttpRequestFactory(http);
        factory.setReadTimeout(Duration.ofSeconds(2));
        app = RestClient.builder().baseUrl(origin).requestFactory(factory).build();
    }

    public JsonNode session(ServiceTicket ticket, SubjectKey subject) {
        var access = read(PlatformBuildRoutes.SESSION, ticket, subject);
        if (access.path("roles").isArray() && access.path("capabilities").isArray()
                && access.path("pages").isArray()) return access;
        throw unavailable();
    }

    public JsonNode runtime(ServiceTicket ticket, SubjectKey subject) {
        return read(PortalRuntimeRoutes.ACCESS_PATH, ticket, subject).path("roleScopes");
    }

    private JsonNode read(String path, ServiceTicket ticket, SubjectKey subject) {
        try {
            var envelope = app.get().uri(path)
                    .headers(headers -> headers.setBearerAuth(ticket.value()))
                    .retrieve().body(JsonNode.class);
            if (envelope != null && "OK".equals(envelope.path("code").asText())) {
                var access = envelope.path("data");
                if (subject.tenantId().equals(access.path("tenantId").asText())
                        && subject.principalId().equals(access.path("principalId").asText())) return access;
            }
        } catch (RestClientException unavailable) {
            throw unavailable();
        }
        throw unavailable();
    }

    public void require(ServiceTicket ticket, SubjectKey subject, String capability) {
        requireCapability(session(ticket, subject), capability);
    }

    public void requireBuildWrite(ServiceTicket ticket, SubjectKey subject, String method, String template) {
        requireDecision(PlatformBuildRoutes.BUILD_WRITE, ticket, subject,
                java.util.Map.of("method", method, "template", template));
    }

    public void requireConsoleRead(ServiceTicket ticket, SubjectKey subject, String template, String appCode) {
        var body = new java.util.LinkedHashMap<String, String>();
        body.put("template", template);
        if (appCode != null) body.put("appCode", appCode);
        requireDecision(ConsoleReadRoutes.ACCESS, ticket, subject, body);
    }

    public void requireDraftDebug(ServiceTicket ticket, SubjectKey subject, DraftDebugBinding.Candidate candidate) {
        requireDecision(DraftDebugBinding.ACCESS, ticket, subject, candidate.selectors());
    }

    private void requireDecision(String path, ServiceTicket ticket, SubjectKey subject, java.util.Map<String, ?> body) {
        try {
            var envelope = app.post().uri(path)
                    .headers(headers -> headers.setBearerAuth(ticket.value()))
                    .header(TraceContextFilter.HEADER, TraceContextFilter.current())
                    .body(body)
                    .retrieve().body(JsonNode.class);
            if (envelope != null && "OK".equals(envelope.path("code").asText())) {
                var access = envelope.path("data");
                if (access.path("allowed").asBoolean(false)
                        && subject.tenantId().equals(access.path("tenantId").asText())
                        && subject.principalId().equals(access.path("principalId").asText())) return;
            }
        } catch (RestClientResponseException failure) {
            if (failure.getStatusCode().value() == 403 && platformDenial(failure.getResponseBodyAsString()))
                throw new PlatformException(403, "PLATFORM_CAPABILITY_DENIED", "当前平台授权不允许此操作");
            if (DraftDebugBinding.ACCESS.equals(path)) {
                String code = errorCode(failure.getResponseBodyAsString());
                if (failure.getStatusCode().value() == 409 && DraftDebugBinding.STALE.equals(code))
                    throw DraftDebugBinding.stale();
                if (failure.getStatusCode().value() == 409 && DraftDebugBinding.FLOW_REQUIRED.equals(code))
                    throw DraftDebugBinding.flowRequired();
                if (failure.getStatusCode().value() == 404 && "APP_NOT_FOUND".equals(code))
                    throw new PlatformException(404, "APP_NOT_FOUND", "应用不存在");
            }
        } catch (RestClientException failure) {
            throw unavailable();
        }
        throw unavailable();
    }

    private static boolean platformDenial(String body) {
        return "PLATFORM_CAPABILITY_DENIED".equals(errorCode(body));
    }

    private static String errorCode(String body) {
        try {
            return Json.read(body).path("code").asText();
        } catch (RuntimeException invalid) {
            return "";
        }
    }

    public void requireApplicationView(ServiceTicket ticket, SubjectKey subject, String appCode) {
        var access = session(ticket, subject);
        requireCapability(access, "agent.view");
        var scope = access.path("viewScope");
        if (!scope.path("all").isBoolean() || !scope.path("codes").isArray()) throw unavailable();
        if (!scope.path("all").booleanValue() && !contains(scope.path("codes"), appCode))
            throw new PlatformException(403, "PLATFORM_CAPABILITY_DENIED", "当前平台授权不允许访问此应用");
    }

    boolean isGlobalAdministrator(ServiceTicket ticket, SubjectKey subject, String capability) {
        var access = session(ticket, subject);
        requireCapability(access, capability);
        var roles = access.path("globalRoles");
        if (!roles.isArray()) throw unavailable();
        return contains(roles, "ADMIN");
    }

    private static void requireCapability(JsonNode access, String capability) {
        if (contains(access.path("capabilities"), capability)) return;
        throw new PlatformException(403, "PLATFORM_CAPABILITY_DENIED", "当前平台授权不允许此操作");
    }

    private static boolean contains(JsonNode values, String expected) {
        for (var value : values)
            if (value.isTextual() && expected.equals(value.textValue())) return true;
        return false;
    }

    private static PlatformException unavailable() {
        return new PlatformException(503, "PLATFORM_ACCESS_UNAVAILABLE", "平台授权暂不可用");
    }
}
