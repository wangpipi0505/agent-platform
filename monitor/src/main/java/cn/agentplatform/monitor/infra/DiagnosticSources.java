package cn.agentplatform.monitor.infra;

import cn.agentplatform.common.Actor;
import cn.agentplatform.common.Digest;
import cn.agentplatform.common.PlatformException;
import cn.agentplatform.monitor.domain.DiagnosticSchemas;
import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.PublicKey;
import java.security.spec.X509EncodedKeySpec;
import java.util.Base64;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/** Deployment-owned registry. Trust is scoped to an IAM tenant and a specific diagnostic source. */
@Component
public final class DiagnosticSources {
    private static final int MAX_REGISTRY_BYTES = 256 * 1024;

    private record Scope(String tenantId, String sourceId) {}
    public record Source(Set<String> appCodes, Set<String> administrators, Set<String> operators, Set<String> workOrderRefs,
                         boolean allowUnsigned, Map<String, PublicKey> keys) {}

    private final Map<Scope, Source> sources;

    public DiagnosticSources(@Value("${agent.diagnostics.sources-file:}") String file) {
        this.sources = file.isBlank() ? Map.of() : load(Path.of(file));
    }

    public Source require(Actor actor, String sourceId) {
        var source = sources.get(new Scope(actor.tenantId(), sourceId));
        if (source == null) throw new PlatformException(404, "DIAGNOSTIC_IMPORT_NOT_FOUND", "诊断来源或导入记录不存在");
        if (!source.administrators().contains(actor.principalId()) && !source.operators().contains(actor.principalId())) {
            throw new PlatformException(403, "DIAGNOSTIC_ROLE_REQUIRED", "当前账号没有此来源的诊断导入或读取权限");
        }
        return source;
    }

    private static Map<Scope, Source> load(Path file) {
        try (var input = Files.newInputStream(file)) {
            byte[] bytes = input.readNBytes(MAX_REGISTRY_BYTES + 1);
            if (bytes.length > MAX_REGISTRY_BYTES) throw invalid();
            JsonNode registry = DiagnosticSchemas.sources(bytes);
            var loaded = new HashMap<Scope, Source>();
            var ownerOfKey = new HashMap<String, Scope>();
            var keyFactory = KeyFactory.getInstance("Ed25519");
            for (JsonNode source : registry.path("sources")) {
                var scope = new Scope(source.path("tenantId").textValue(), source.path("sourceId").textValue());
                if (scope.tenantId().isBlank() || loaded.containsKey(scope)) throw invalid();
                var keys = new HashMap<String, PublicKey>();
                for (JsonNode key : source.path("signingKeys")) {
                    var publicKey = keyFactory.generatePublic(new X509EncodedKeySpec(
                            Base64.getDecoder().decode(key.path("publicKey").textValue())));
                    String fingerprint = Digest.sha256(publicKey.getEncoded());
                    Scope owner = ownerOfKey.putIfAbsent(fingerprint, scope);
                    if (owner != null && !owner.equals(scope)
                            || keys.putIfAbsent(key.path("keyId").textValue(), publicKey) != null) throw invalid();
                }
                loaded.put(scope, new Source(strings(source.path("appCodes")), strings(source.path("administrators")),
                        strings(source.path("operators")), strings(source.path("workOrderRefs")),
                        source.path("allowUnsigned").asBoolean(true), Map.copyOf(keys)));
            }
            return Map.copyOf(loaded);
        } catch (IOException | GeneralSecurityException | IllegalArgumentException | PlatformException error) {
            throw invalid();
        }
    }

    private static IllegalStateException invalid() {
        return new IllegalStateException("DIAGNOSTIC_SOURCE_CONFIG_INVALID");
    }

    private static Set<String> strings(JsonNode items) {
        var values = new HashSet<String>();
        for (JsonNode item : items) {
            String value = item.textValue();
            if (value.isBlank()) throw invalid();
            values.add(value);
        }
        return Set.copyOf(values);
    }
}
