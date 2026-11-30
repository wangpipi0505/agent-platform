package cn.agentplatform.app.api;

import cn.agentplatform.app.application.ReleaseGate;
import cn.agentplatform.common.Actor;
import cn.agentplatform.common.ApiResponse;
import cn.agentplatform.common.authority.PlatformBuildRoutes;
import java.time.Instant;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class ReleaseGateController {
    private final ReleaseGate gate;

    public ReleaseGateController(ReleaseGate gate) {
        this.gate = gate;
    }

    @GetMapping(PlatformBuildRoutes.RELEASE_GATE)
    public Object state(@RequestParam String scopeType, @RequestParam String scopeId) {
        return ApiResponse.ok(gate.inspect(Actor.current(), new ReleaseGate.Scope(scopeType, scopeId)));
    }

    @PostMapping(PlatformBuildRoutes.RELEASE_DECISIONS)
    public Object decide(@RequestBody Change change) {
        return ApiResponse.ok(gate.decide(Actor.current(), new ReleaseGate.Scope(change.scopeType(), change.scopeId()),
                change.decision(), change.evidenceManifestSha256(), change.validUntil()));
    }

    public record Change(String scopeType, String scopeId, String decision, String evidenceManifestSha256,
                         Instant validUntil) {}
}
