package cn.agentplatform.app.api;

import cn.agentplatform.app.application.AppService;
import cn.agentplatform.app.application.PlatformAccessService;
import cn.agentplatform.common.ApiResponse;
import cn.agentplatform.common.Json;
import cn.agentplatform.common.PlatformException;
import cn.agentplatform.common.authority.DraftDebugBinding;
import cn.agentplatform.common.authority.DraftDebugBinding.Candidate;
import com.fasterxml.jackson.databind.JsonNode;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

@RestController
public class DraftDebugCandidateController {
    private final AppService apps;
    private final PlatformAccessService access;

    public DraftDebugCandidateController(AppService apps, PlatformAccessService access) {
        this.apps = apps;
        this.access = access;
    }

    @PostMapping(path = DraftDebugBinding.ACCESS, consumes = MediaType.APPLICATION_JSON_VALUE)
    public Object access(@RequestBody JsonNode selectors) {
        var candidate = DraftDebugBinding.parseSelectors(selectors);
        var proof = DraftDebugBinding.requirePortal("gateway", "app", DraftDebugBinding.ACCESS_ACTION, candidate);
        access.requireDraftDebug(proof.actor(), candidate.appCode());
        requireSavedFlow(candidate);
        return ApiResponse.ok(Map.of("allowed", true, "tenantId", proof.actor().tenantId(),
                "principalId", proof.actor().principalId()));
    }

    @GetMapping(DraftDebugBinding.READ)
    public Object read(@PathVariable String code, HttpServletRequest request) {
        var candidate = DraftDebugBinding.readSelectors(code, request.getQueryString());
        var proof = DraftDebugBinding.requirePortal("engine", "app", DraftDebugBinding.READ_ACTION, candidate);
        access.requireDraftDebug(proof.actor(), candidate.appCode());
        requireSavedFlow(candidate);
        Map<String, Object> frozen;
        try {
            frozen = apps.frozenCandidate(candidate.appCode(), candidate.draftRev(), candidate.candidateSha256());
        } catch (PlatformException moved) {
            if ("CANDIDATE_CHANGED".equals(moved.code())) throw DraftDebugBinding.stale();
            throw moved;
        }
        var snapshot = Json.tree(frozen);
        if (!candidate.appCode().equals(snapshot.path("appCode").textValue())
                || candidate.draftRev() != snapshot.path("draftRev").asLong()
                || !candidate.candidateSha256().equals(snapshot.path("candidateSha256").textValue()))
            throw DraftDebugBinding.stale();
        if (!"FLOW".equals(snapshot.path("type").textValue()) || !snapshot.path("definition").isObject())
            throw DraftDebugBinding.flowRequired();
        return ApiResponse.ok(frozen);
    }

    private void requireSavedFlow(Candidate candidate) {
        var draft = apps.get(candidate.appCode());
        if (!candidate.appCode().equals(draft.get("code"))
                || !(draft.get("draftRev") instanceof Number revision)
                || candidate.draftRev() != revision.longValue()
                || !candidate.candidateSha256().equals(draft.get("candidateSha256"))) throw DraftDebugBinding.stale();
        if (!"FLOW".equals(draft.get("type"))) throw DraftDebugBinding.flowRequired();
    }
}

