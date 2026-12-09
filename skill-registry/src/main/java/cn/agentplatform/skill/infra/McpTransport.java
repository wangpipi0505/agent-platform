package cn.agentplatform.skill.infra;

import java.util.List;
import java.util.Map;

/** One handshake and one complete tool directory read in the same bounded MCP session. */
public interface McpTransport {

    McpCatalog fetch(McpEndpointSpec spec);

    /** 失败类别（连接测试与发现共用）：鉴权失败、超时、不可达、协议错误。 */
    final class Categories {
        public static final String OK = "OK";
        public static final String AUTH_FAILED = "AUTH_FAILED";
        public static final String TIMEOUT = "TIMEOUT";
        public static final String UNREACHABLE = "UNREACHABLE";
        public static final String PROTOCOL_ERROR = "PROTOCOL_ERROR";

        private Categories() {}
    }

    /** 按次建连的端点规格：绑定连接修订号，旧修订的会话结果在发布端拦截丢弃。 */
    record McpEndpointSpec(
            String tenantId,
            String connectionCode,
            int connectionRevision,
            String transport,
            String endpoint,
            String secretRef,
            int timeoutMs,
            ApprovedConnectionExecution approved) {}

    /** 握手+鉴权结果。失败类别取 {@link Categories} 枚举。 */
    record McpHandshake(
            boolean ok, String category, String message, String protocolVersion, Object serverInfo) {
        public static McpHandshake ok(String protocolVersion, Object serverInfo) {
            return new McpHandshake(true, Categories.OK, null, protocolVersion, serverInfo);
        }

        public static McpHandshake fail(String category, String message) {
            return new McpHandshake(false, category, message, null, null);
        }
    }

    record McpToolDescriptor(String name, String description, Map<String, Object> inputSchema,
            Map<String, Object> outputSchema) {
        public McpToolDescriptor(String name, String description, Map<String, Object> inputSchema) {
            this(name, description, inputSchema, null);
        }
    }

    record McpCatalog(McpHandshake handshake, List<McpToolDescriptor> tools) {}

    /** 列举中途失败：携带具体失败类别，整批作废（分页不完整不生效）。 */
    final class McpTransportFailure extends RuntimeException {
        private final String category;

        public McpTransportFailure(String category, String message) {
            super(message);
            this.category = category;
        }

        public String category() {
            return category;
        }
    }
}
