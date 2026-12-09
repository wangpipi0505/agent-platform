package cn.agentplatform.engine.infra;

import cn.agentplatform.common.Digest;
import cn.agentplatform.common.Json;
import cn.agentplatform.common.authority.DraftDebugBinding;
import cn.agentplatform.common.authority.ServiceCall;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

import static org.assertj.core.api.Assertions.assertThat;

@EnabledIfEnvironmentVariable(named = "ENGINE_PG_URL", matches = ".+")
class DraftDebugPersistencePostgresTest {
    @Test
    void savesTheExactDebugRootAndRetainsItForWorkerContinuation() throws Exception {
        String name = "agent_platform_draft_debug_test";
        try (var fixture = new RunAuthorityFixture(name, EngineTestDatabase.isolatedUrl(name))) {
            String digest = Digest.sha256("fixture-draft");
            var snapshot = Json.read("""
                    {"appCode":"app-a","type":"FLOW","draftRev":7,"candidateSha256":"%s","config":{},
                    "definition":{"nodes":[{"id":"start","type":"START"}]},
                    "debugControls":{"breakpoints":[],"mocks":[]}}
                    """.formatted(digest));
            var opening = DraftDebugBinding.start(Json.read("""
                    {"appCode":"app-a","draftRev":7,"candidateSha256":"%s","mode":"STEP","inputs":{}}
                    """.formatted(digest)));
            var call = new ServiceCall("engine", DraftDebugBinding.START_ACTION, opening.candidate().resource());
            long id = fixture.admitted(call, proof -> fixture.tx.execute(status ->
                    fixture.store.createDraftDebug(proof, snapshot, opening, Json.object(), fixture.budget())));
            var persisted = fixture.store.load(id);
            assertThat(persisted.root()).isEqualTo(opening.candidate().resource());
            assertThat(persisted.scopes()).hasSize(3);
            assertThat(fixture.db.queryForObject("select mode from engine.run where id=?", String.class, id)).isEqualTo("STEP");
        }
    }
}
