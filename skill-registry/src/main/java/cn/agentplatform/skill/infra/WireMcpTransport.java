package cn.agentplatform.skill.infra;

import static cn.agentplatform.skill.application.SkillCatalog.object;

import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Production discovery uses the same explicit transport and protocol handling as skill calls. */
@Component
public final class WireMcpTransport implements McpTransport {
    @Override
    public McpCatalog fetch(McpEndpointSpec spec) {
        var contract = new LinkedHashMap<String, Object>();
        contract.put("endpoint", spec.endpoint());
        contract.put("authRef", spec.secretRef());
        contract.put("timeoutMs", spec.timeoutMs());
        contract.put("mcpBinding", Map.of("transport", spec.transport()));
        if (spec.approved() != null) contract.put(ApprovedConnectionExecution.KEY, spec.approved());
        try {
            var data = new McpAdapter().discover(contract);
            var tools = ((List<?>) data.get("tools")).stream().map(raw -> {
                var tool = object(raw);
                return new McpToolDescriptor(tool.get("name").toString(), tool.get("description").toString(),
                        object(tool.get("inputSchema")), tool.containsKey("outputSchema") ? object(tool.get("outputSchema")) : null);
            }).toList();
            return new McpCatalog(McpHandshake.ok(data.get("protocolVersion").toString(), data.get("serverInfo")), tools);
        } catch (McpTransportFailure failure) {
            return new McpCatalog(McpHandshake.fail(failure.category(), failure.getMessage()), List.of());
        } catch (SkillAdapters.Failure failure) {
            return new McpCatalog(McpHandshake.fail(Categories.UNREACHABLE, "MCP 会话容量暂不可用"), List.of());
        }
    }
}
