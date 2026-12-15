package cn.agentplatform.skill.infra;

import cn.agentplatform.common.DocumentToolkitOperations;
import cn.agentplatform.common.PlatformException;
import cn.agentplatform.common.authority.DocumentToolkitPreview;
import java.io.ByteArrayInputStream;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.Map;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

/** Sends only the authorized preview, with the same owner-checked input stream as a normal call. */
@Component
public final class DocumentToolkitPreviewHttp {
    private final DocumentToolkitAccess access;
    private final ArtifactStore artifacts;
    private final RestClient shortPreview;
    private final RestClient longPreview;

    public DocumentToolkitPreviewHttp(DocumentToolkitAccess access, ArtifactStore artifacts) {
        this.access = access;
        this.artifacts = artifacts;
        var client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3))
                .followRedirects(HttpClient.Redirect.NEVER).build();
        shortPreview = previewClient(client, 30);
        longPreview = previewClient(client, 60);
    }

    public String test(Map<String, Object> approved, Map<String, Object> inputs, DocumentToolkitPreview preview) {
        var endpoint = access.previewEndpoint(approved, preview);
        if (!MultipartFormMapping.declared(approved))
            throw new PlatformException(400, "DOCUMENT_PREVIEW_INPUT_INVALID", "文档预检需要已声明的 multipart 输入");
        var form = MultipartFormMapping.build(approved, inputs, id -> artifacts.download(id, null));
        try {
            String expected = access.previewId(preview);
            var operation = DocumentToolkitOperations.forSkill(preview.skillCode());
            var http = operation.timeoutMs() > 30_000 ? longPreview : shortPreview;
            return http.post().uri(endpoint).header("Authorization", access.previewBearer(preview))
                    .contentType(MediaType.MULTIPART_FORM_DATA).body(form).exchange((request, response) -> {
                        int status = response.getStatusCode().value();
                        if (status == 400 || status == 413 || status == 415)
                            throw new PlatformException(status, "DOCUMENT_PREVIEW_INPUT_INVALID", "文档预检输入不符合服务约束");
                        if (status == 401 || status == 403)
                            throw new PlatformException(403, "DOCUMENT_PREVIEW_AUTHORITY_DENIED", "文档服务拒绝预检票据");
                        if (status != 200) throw unavailable();
                        byte[] bytes = response.getBody().readNBytes(4097);
                        if (bytes.length > 4096) throw unavailable();
                        var body = ArtifactStore.readJson(new ByteArrayInputStream(bytes));
                        if (!body.isObject() || body.size() != 5 || !body.path("ok").isBoolean() || !body.path("ok").asBoolean()
                                || !expected.equals(body.path("previewId").textValue())
                                || !body.path("skillVersionId").isIntegralNumber()
                                || body.path("skillVersionId").longValue() != preview.skillVersionId()
                                || !preview.contractSha256().equals(body.path("contractSha256").textValue())
                                || !preview.operation().equals(body.path("operation").textValue())) throw unavailable();
                        return expected;
                    });
        } catch (RestClientException error) {
            throw unavailable();
        } finally {
            MultipartFormMapping.closeFiles(form);
        }
    }

    private static RestClient previewClient(HttpClient client, int timeoutSeconds) {
        var factory = new JdkClientHttpRequestFactory(client);
        factory.setReadTimeout(Duration.ofSeconds(timeoutSeconds));
        return RestClient.builder().requestFactory(factory).build();
    }

    private static PlatformException unavailable() {
        return new PlatformException(503, "DOCUMENT_PREVIEW_UNAVAILABLE", "文档服务未返回有效预检证据");
    }
}
