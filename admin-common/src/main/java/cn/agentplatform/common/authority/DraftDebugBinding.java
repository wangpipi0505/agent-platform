package cn.agentplatform.common.authority;

import cn.agentplatform.common.Json;
import cn.agentplatform.common.PlatformException;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;

import java.io.IOException;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/** Scope and selectors for portal debug of a single saved FLOW revision. */
public final class DraftDebugBinding {
    public static final String KIND = "draft-debug-candidate";
    public static final String START = "/admin/debug-runs";
    public static final String START_ACTION = "proxy.engine.post.RunController.debug";
    public static final String ACCESS = "/internal/platform-authorization/draft-debug";
    public static final String ACCESS_ACTION = "app.draft-debug.access";
    public static final String READ = "/internal/apps/{code}/draft-debug-candidate";
    public static final String READ_ACTION = "app.draft-debug.candidate.read";
    public static final String STALE = "DRAFT_DEBUG_CANDIDATE_STALE";
    public static final String FLOW_REQUIRED = "DRAFT_DEBUG_FLOW_REQUIRED";
    public static final int START_MAX_BYTES = 256 * 1024;

    private static final String CODE = "[A-Za-z][A-Za-z0-9_-]{0,63}";
    private static final String SHA = "[a-f0-9]{64}";
    private static final Pattern READ_PATH = Pattern.compile("/internal/apps/(" + CODE + ")/draft-debug-candidate");
    private static final Pattern REV_PARAM = Pattern.compile("draftRev=([1-9][0-9]{0,18})");
    private static final Pattern SHA_PARAM = Pattern.compile("candidateSha256=(" + SHA + ")");
    private static final Set<String> SELECTORS = Set.of("appCode", "draftRev", "candidateSha256");
    private static final Set<String> START_FIELDS = Set.of(
            "appCode", "draftRev", "candidateSha256", "mode", "inputs", "breakpoints", "mocks");
    private static final Set<String> MOCK_FIELDS = Set.of("skillCode", "mode", "fixedResponse", "sourceCallId");

    public record Candidate(String appCode, long draftRev, String candidateSha256) {
        public Candidate {
            if (appCode == null || !appCode.matches(CODE) || draftRev < 1
                    || candidateSha256 == null || !candidateSha256.matches(SHA)) throw invalid();
        }

        public ResourceBinding resource() {
            return new ResourceBinding(KIND, appCode + "@" + draftRev, candidateSha256);
        }

        public Map<String, Object> selectors() {
            return Map.of("appCode", appCode, "draftRev", draftRev, "candidateSha256", candidateSha256);
        }
    }

    public record Start(Candidate candidate, String mode, JsonNode inputs, JsonNode breakpoints, JsonNode mocks) {}

    private DraftDebugBinding() {}

    public static ResourceBinding of(String appCode, long draftRev, String candidateSha256) {
        return new Candidate(appCode, draftRev, candidateSha256).resource();
    }

    public static boolean starts(String method, String path) {
        return "POST".equals(method) && START.equals(path);
    }

    public static String readApp(String method, String path) {
        if (!"GET".equals(method)) return null;
        var match = READ_PATH.matcher(path);
        return match.matches() ? match.group(1) : null;
    }

    public static Candidate parseSelectors(JsonNode body) {
        requireAllowedFields(body, SELECTORS);
        return candidate(body);
    }

    public static Start start(byte[] body) {
        if (body == null || body.length == 0) throw invalid();
        if (body.length > START_MAX_BYTES)
            throw new PlatformException(413, "PAYLOAD_TOO_LARGE", "草稿调试请求超过大小限制");
        JsonNode json;
        try {
            json = Json.mapper().readerFor(JsonNode.class)
                    .with(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
                    .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                    .readValue(body);
        } catch (IOException malformed) {
            throw invalid();
        }
        return start(json);
    }

    public static Start start(JsonNode body) {
        requireAllowedFields(body, START_FIELDS);
        var candidate = candidate(body);
        var mode = body.path("mode");
        var inputs = body.path("inputs");
        if (!mode.isTextual() || !Set.of("FULL", "STEP").contains(mode.textValue()) || !inputs.isObject())
            throw invalid();
        var breakpoints = array(body, "breakpoints");
        var mocks = array(body, "mocks");
        checkBreakpoints(breakpoints);
        checkMocks(mocks);
        return new Start(candidate, mode.textValue(), inputs, breakpoints, mocks);
    }

    public static Candidate readSelectors(String code, String query) {
        if (query == null || query.length() > 112) throw invalid();
        var fields = query.split("&", -1);
        if (fields.length != 2) throw invalid();
        String revision = fields[0].startsWith("draftRev=") ? fields[0] : fields[1];
        String digest = fields[0].startsWith("draftRev=") ? fields[1] : fields[0];
        var rev = REV_PARAM.matcher(revision);
        var sha = SHA_PARAM.matcher(digest);
        if (!rev.matches() || !sha.matches()) throw invalid();
        try {
            return new Candidate(code, Long.parseLong(rev.group(1)), sha.group(1));
        } catch (NumberFormatException invalidRevision) {
            throw invalid();
        }
    }

    public static VerifiedAuthority requirePortal(String caller, String target, String action, Candidate candidate) {
        var current = AuthorityContext.current();
        AuthorityProtocol.same(caller, current.caller());
        AuthorityProtocol.same(new ServiceCall(target, action, candidate.resource()), current.call());
        AuthorityProtocol.same("PORTAL", current.operation().sourceKind());
        AuthorityProtocol.same("PORTAL", current.operation().originKind());
        return AuthorityContext.requireFor(current.actor(), candidate.resource());
    }

    public static PlatformException stale() {
        return new PlatformException(409, STALE, "草稿已变更，请刷新后重新调试");
    }

    public static PlatformException flowRequired() {
        return new PlatformException(409, FLOW_REQUIRED, "当前草稿不是可调试的 FLOW");
    }

    public static PlatformException invalid() {
        return new PlatformException(400, "DRAFT_DEBUG_REQUEST_INVALID", "草稿调试请求参数无效");
    }

    private static Candidate candidate(JsonNode body) {
        var revision = body.path("draftRev");
        if (!revision.isIntegralNumber() || !revision.canConvertToLong()) throw invalid();
        return new Candidate(body.path("appCode").textValue(), revision.longValue(),
                body.path("candidateSha256").textValue());
    }

    private static void requireAllowedFields(JsonNode body, Set<String> fields) {
        if (body == null || !body.isObject()) throw invalid();
        body.fieldNames().forEachRemaining(key -> {
            if (!fields.contains(key)) throw invalid();
        });
    }

    private static JsonNode array(JsonNode body, String name) {
        if (!body.has(name)) return Json.mapper().createArrayNode();
        var value = body.get(name);
        if (!value.isArray()) throw invalid();
        return value;
    }

    private static void checkBreakpoints(JsonNode breakpoints) {
        var seen = new HashSet<String>();
        for (var breakpoint : breakpoints) {
            if (!breakpoint.isTextual() || breakpoint.textValue().isBlank()
                    || breakpoint.textValue().length() > 128 || !seen.add(breakpoint.textValue())) throw invalid();
        }
    }

    private static void checkMocks(JsonNode mocks) {
        var skills = new HashSet<String>();
        for (var mock : mocks) {
            requireAllowedFields(mock, MOCK_FIELDS);
            var skill = mock.path("skillCode");
            if (!skill.isTextual() || !skill.textValue().matches(CODE) || !skills.add(skill.textValue())) throw invalid();
            var fixed = mock.path("fixedResponse");
            var prior = mock.path("sourceCallId");
            switch (mock.path("mode").asText()) {
                case "FIXED" -> {
                    if (!fixed.isObject() || !prior.isMissingNode()) throw invalid();
                }
                case "LAST_REAL" -> {
                    if (!fixed.isMissingNode() || !prior.isMissingNode()
                            && (!prior.isIntegralNumber() || !prior.canConvertToLong() || prior.asLong() < 1)) throw invalid();
                }
                default -> throw invalid();
            }
        }
    }
}

