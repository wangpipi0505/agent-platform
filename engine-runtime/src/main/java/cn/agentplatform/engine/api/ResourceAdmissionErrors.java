package cn.agentplatform.engine.api;

import cn.agentplatform.common.ApiResponse;
import cn.agentplatform.common.TraceContextFilter;
import cn.agentplatform.engine.application.ResourceManifestService.ResourceRejected;
import org.springframework.core.annotation.Order;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

import java.util.Map;

@Order(-1)
@RestControllerAdvice
public class ResourceAdmissionErrors {
    @ExceptionHandler(ResourceRejected.class)
    ResponseEntity<ApiResponse<Object>> unavailable(ResourceRejected rejected) {
        return ResponseEntity.status(rejected.status()).body(new ApiResponse<>(rejected.code(), rejected.getMessage(),
                Map.of("resources", rejected.resources()), TraceContextFilter.current(), rejected.getMessage(),
                rejected.status() == 422 ? "PARAM" : "TRANSPORT", false));
    }
}
