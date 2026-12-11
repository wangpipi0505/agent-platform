import { readFileSync } from "node:fs";
import { describe, expect, it } from "vitest";
import { parse } from "@vue/compiler-sfc";

describe("已保存草稿的工作区试用", () => {
  it("流式和最终正文都交给公共助手组件，保留独立的运行状态和格式警示", () => {
    const source = readFileSync(new URL("../debug-panel/DebugPanel.vue", import.meta.url), "utf8");
    const { descriptor } = parse(source);
    expect(descriptor.scriptSetup?.content).toContain('import AssistantAnswer from "../shared/components/AssistantAnswer.vue"');
    expect(descriptor.template?.content).toMatch(/<AssistantAnswer\b[^>]*:text="turn\.text"[^>]*:streaming="!terminal\(turn\.status\)"/);
    expect(descriptor.template?.content).toContain('v-if="turn.warning"');
    expect(descriptor.template?.content).not.toContain('v-html="safeMarkdown(turn.text)"');
  });
});
