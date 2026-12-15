package cn.agentplatform.standalone;

import com.fasterxml.jackson.core.StreamReadFeature;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.Headers;
import java.io.IOException;
import java.time.Clock;
import java.time.DateTimeException;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;

/** The grant is accepted only after the configured host service checks and is specific to one request. */
record ScopedToolGrant(Set<String> tools, Map<String, ScopedToolGrant.Intent> intents, Instant expiresAt) {
    static final String HEADER = "X-Agent-Tool-Grants";
    static final ScopedToolGrant EMPTY = new ScopedToolGrant(Set.of(), Map.of(), Instant.EPOCH);
    private static final Duration GRANT_VALIDITY = Duration.ofMinutes(15);
    private static final Duration MAX_INTENT_VALIDITY = Duration.ofHours(24);
    private static final Set<String> FIELDS = Set.of("path", "releaseId", "requestId", "userKey", "expiresAt", "tools", "intents");
    private static final ObjectMapper JSON = new ObjectMapper(com.fasterxml.jackson.core.JsonFactory.builder()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION).build())
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);

    record Scope(String releaseId, String userKey, String requestId, String path) {}
    record Intent(String id, Instant expiresAt) {}

    ScopedToolGrant {
        tools = Set.copyOf(tools);
        intents = Map.copyOf(intents);
    }

    static ScopedToolGrant read(Headers headers, boolean protectedChannel, Scope scope, Set<String> boundTools, Clock clock) {
        var values = headers.get(HEADER);
        if (values == null) return EMPTY;
        if (!protectedChannel || values.size() != 1) throw invalid();
        String payload = values.getFirst();
        if (!payload.matches("[A-Za-z0-9_-]{1,8192}")) throw invalid();
        try {
            JsonNode grant = JSON.readTree(Base64.getUrlDecoder().decode(payload));
            if (grant == null || !grant.isObject() || grant.properties().stream().anyMatch(field -> !FIELDS.contains(field.getKey()))
                    || !scope.releaseId().equals(grant.path("releaseId").textValue())
                    || !scope.userKey().equals(grant.path("userKey").textValue())
                    || !scope.requestId().equals(grant.path("requestId").textValue())
                    || !scope.path().equals(grant.path("path").textValue())
                    || !grant.path("expiresAt").isTextual() || !grant.path("tools").isArray()) {
                throw invalid();
            }
            Instant now = clock.instant();
            Instant expires = Instant.parse(grant.path("expiresAt").textValue());
            if (!expires.isAfter(now) || expires.isAfter(now.plus(GRANT_VALIDITY))) throw invalid();
            var tools = new LinkedHashSet<String>();
            for (var tool : grant.path("tools")) {
                if (!tool.isTextual() || !boundTools.contains(tool.textValue()) || !tools.add(tool.textValue())) throw invalid();
            }
            return new ScopedToolGrant(tools, readIntents(grant.path("intents"), tools, now), expires);
        } catch (IOException | DateTimeException | IllegalArgumentException malformed) {
            throw invalid();
        }
    }

    private static Map<String, Intent> readIntents(JsonNode declared, Set<String> tools, Instant now) {
        if (declared.isMissingNode()) return Map.of();
        if (!declared.isObject()) throw invalid();
        var intents = new LinkedHashMap<String, Intent>();
        for (var entry : declared.properties()) {
            var value = entry.getValue();
            if (!tools.contains(entry.getKey()) || !value.isObject() || value.size() != 2
                    || !value.path("id").isTextual() || !value.path("id").textValue().matches("[A-Za-z0-9_.:-]{1,128}")
                    || !value.path("expiresAt").isTextual()) {
                throw invalid();
            }
            Instant expiry = Instant.parse(value.path("expiresAt").textValue());
            if (!expiry.isAfter(now) || expiry.isAfter(now.plus(MAX_INTENT_VALIDITY))) throw invalid();
            intents.put(entry.getKey(), new Intent(value.path("id").textValue(), expiry));
        }
        return intents;
    }

    void require(String tool, Clock clock) {
        if (!tools.contains(tool)) {
            throw new InstallRejected("TOOL_GRANT_DENIED", "The host has not authorized this tool for the request");
        }
        if (!expiresAt.isAfter(clock.instant())) {
            throw new InstallRejected("TOOL_GRANT_EXPIRED", "The host authorization has expired");
        }
    }

    private static RequestRejected invalid() {
        return new RequestRejected(403, "TOOL_GRANT_INVALID", "Tool authorization must come from the protected host for this request");
    }
}
