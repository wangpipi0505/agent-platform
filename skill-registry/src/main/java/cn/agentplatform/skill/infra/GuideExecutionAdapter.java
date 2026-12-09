package cn.agentplatform.skill.infra;

import cn.agentplatform.common.Json;
import org.springframework.stereotype.Component;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * V321 双轨补全（台账 v1.211/记录 168；阶段三 UI 走查 10 号 S2 解除条件②）：GUIDE 执行单元。
 * 此前 GUIDE 契约（SKILL.md 五字段形状）无 {@code type} 字段，适配器分发按 {@code contract.type}
 * 索引找不到任何单元——受控调试 PARAM_ERROR，发布门禁（连接测试+选型验收双证据）不可达
 * （U12 证据 README 遗留 R1「GUIDE 双轨发布门禁不可达」，其药方即「为 GUIDE 补执行单元」）。
 *
 * <p>执行语义：GUIDE 无外部执行面——invoke 仅把契约正文投影为 {@code {"text": content, "guide": name}}
 * 结构化输出；运行期 GUIDE 的消费主路径仍是引擎 GuideDirectory 目录注入，本单元只服务
 * 发布门禁取证（受控调试走真实 DEBUG 执行链）与直调兜底。发布口对 GUIDE 已豁免 TOOL 的
 * 执行预检（{@code SkillCatalog.publish} V321 注），证据门禁与指针交换和 TOOL 完全同链。
 */
@Component
public class GuideExecutionAdapter implements SkillAdapter {

    @Override public String type() {
        return "GUIDE";
    }

    @Override public Set<String> supportedKinds() {
        return Set.of("SYNC");
    }

    @Override
    public SkillAdapters.Raw invoke(
            SkillAdapters host,
            Map<String, Object> contract,
            Map<String, Object> arguments,
            String key,
            long callId,
            boolean queryOnly,
            String runId,
            long expectedAttempt) {
        String content = contract.get("content") instanceof String text ? text : "";
        if (content.isBlank())
            throw new SkillAdapters.Failure("PARAM_ERROR", false, "GUIDE 契约缺正文（content），无法执行");
        var payload = new LinkedHashMap<String, Object>();
        payload.put("text", content);
        payload.put("guide", Objects.toString(contract.get("name"), ""));
        // 读取管道的输出上限无缺省守卫且无 Schema 即 OUTPUT_INVALID（TOOL 契约由 normalize 补默认，
        // GUIDE 契约没有这些键）；上限按 256KB 正文给足一倍余量，输出为自由 object 校验
        var effective = new LinkedHashMap<>(contract);
        effective.putIfAbsent("outputMaxBytes", 512 * 1024);
        effective.putIfAbsent("outputSchema", Map.of("type", "object"));
        effective.putIfAbsent(
                "inputSchema", Map.of("type", "object", "properties", Map.of(), "required", List.of()));
        try {
            return host.read(
                    new ByteArrayInputStream(Json.write(payload).getBytes(StandardCharsets.UTF_8)),
                    effective,
                    callId,
                    runId,
                    expectedAttempt,
                    0);
        } catch (IOException broken) {
            throw new SkillAdapters.Failure("OUTPUT_INVALID", false, "GUIDE 正文投影失败");
        }
    }
}
