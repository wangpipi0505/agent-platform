package cn.agentplatform.monitor.infra;

import cn.agentplatform.common.Digest;
import cn.agentplatform.common.Json;
import cn.agentplatform.common.PlatformException;
import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.PrivateKey;
import java.security.Signature;
import java.security.spec.PKCS8EncodedKeySpec;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static java.nio.charset.StandardCharsets.UTF_8;

@Component
public final class DiagnosticConclusionSigner {
    private static final int MAX_KEY_BYTES = 4096;
    private final String keyId;
    private final PrivateKey key;

    public record Export(String filename, String archiveSha256, byte[] bytes) {}

    public DiagnosticConclusionSigner(
            @Value("${agent.diagnostics.conclusion-signing.key-id:}") String keyId,
            @Value("${agent.diagnostics.conclusion-signing.private-key-file:}") String privateKeyFile) {
        this.keyId = keyId;
        if (keyId.isBlank() && privateKeyFile.isBlank()) {
            this.key = null;
            return;
        }
        if (!keyId.matches("[A-Za-z][A-Za-z0-9_.-]{0,127}") || privateKeyFile.isBlank()) throw invalidConfig();
        try (var input = Files.newInputStream(Path.of(privateKeyFile))) {
            byte[] bytes = input.readNBytes(MAX_KEY_BYTES + 1);
            if (bytes.length > MAX_KEY_BYTES) throw invalidConfig();
            String pem = new String(bytes, UTF_8).replace("-----BEGIN PRIVATE KEY-----", "")
                    .replace("-----END PRIVATE KEY-----", "").replaceAll("\\s", "");
            this.key = KeyFactory.getInstance("Ed25519")
                    .generatePrivate(new PKCS8EncodedKeySpec(Base64.getDecoder().decode(pem)));
        } catch (IOException | GeneralSecurityException | IllegalArgumentException failure) {
            throw invalidConfig();
        }
    }

    public Export export(JsonNode conclusion) {
        if (key == null) throw unavailable();
        String id = conclusion.path("conclusionId").textValue();
        var files = new LinkedHashMap<String, byte[]>();
        files.put("conclusion.json", Json.write(conclusion).getBytes(UTF_8));
        files.put("conclusion.md", markdown(conclusion).getBytes(UTF_8));
        var manifest = Json.object().put("schemaVersion", 1).put("kind", "diagnostic-conclusion").put("conclusionId", id);
        var entries = manifest.putArray("files");
        files.forEach((path, bytes) -> entries.addObject().put("path", path).put("size", bytes.length)
                .put("sha256", "sha256:" + Digest.sha256(bytes)));
        manifest.putObject("signature").put("algorithm", "Ed25519").put("keyId", keyId).put("path", "manifest.sig");
        byte[] manifestBytes = Json.write(manifest).getBytes(UTF_8);
        files.put("manifest.json", manifestBytes);
        try {
            var signer = Signature.getInstance("Ed25519");
            signer.initSign(key);
            signer.update(manifestBytes);
            files.put("manifest.sig", signer.sign());
            var out = new ByteArrayOutputStream();
            try (var zip = new ZipOutputStream(out, UTF_8)) {
                for (var file : files.entrySet()) {
                    var entry = new ZipEntry(file.getKey());
                    entry.setTime(0L);
                    zip.putNextEntry(entry);
                    zip.write(file.getValue());
                    zip.closeEntry();
                }
            }
            byte[] archive = out.toByteArray();
            return new Export("conclusion-" + id + ".zip", "sha256:" + Digest.sha256(archive), archive);
        } catch (GeneralSecurityException | IOException error) {
            throw unavailable();
        }
    }

    private static String markdown(JsonNode conclusion) {
        var text = new StringBuilder("# 诊断结论\n\n")
                .append("- 报告 ").append(conclusion.at("/report/reportId").textValue()).append('\n')
                .append("- 结论编号 ").append(conclusion.path("conclusionId").textValue()).append('\n')
                .append("- 版本 ").append(conclusion.path("revision").asInt()).append('\n')
                .append("- 规则版本 ").append(conclusion.path("rulesVersion").textValue()).append('\n')
                .append("- 复核状态 ").append(conclusion.path("assessment").textValue()).append('\n');
        if (conclusion.path("candidateCode").isTextual()) {
            text.append("- 已选根因 ").append(conclusion.path("candidateCode").textValue()).append('\n');
        }
        if (conclusion.path("workOrderRef").isTextual()) {
            text.append("- 工单 ").append(conclusion.path("workOrderRef").textValue()).append('\n');
        }
        for (var candidate : conclusion.path("candidates")) {
            text.append("\n## ").append(candidate.path("title").textValue()).append("\n\n");
            for (var suggestion : candidate.path("suggestions")) {
                text.append("- ").append(suggestion.textValue()).append('\n');
            }
        }
        return text.toString();
    }

    private static IllegalStateException invalidConfig() {
        return new IllegalStateException("DIAGNOSTIC_CONCLUSION_SIGNING_CONFIG_INVALID");
    }

    private static PlatformException unavailable() {
        return new PlatformException(503, "DIAGNOSTIC_CONCLUSION_SIGNING_UNAVAILABLE", "平台诊断结论签发暂不可用");
    }
}
