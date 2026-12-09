// U04 一站式快速构建向导——纯逻辑层测试（readonly 预填/保存门预填零契约错误/评测骨架
// 合成兜底/提示词生成说明/嵌入片段模板/草稿续接关联/角色红线）+ 页面接线锚点。
import { readFileSync } from "node:fs";
import { expect, it } from "vitest";
import {
  ADMIN_HANDOVER_NOTE,
  SkipSynthesis,
  acceptanceCases,
  acceptancePassed,
  buildEvalCases,
  buildEvalSkeleton,
  buildHostEmbedHtml,
  buildPromptDescription,
  buildTicketProxyTemplate,
  connectionPassed,
  deriveAppCode,
  deriveSkillCode,
  emptyQuickBuildValue,
  humanizeOperationId,
  matchCreatedDrafts,
  prefillOperationForm,
  synthesizeValue,
  WIZARD_STEPS,
} from "../shared/quick-build";
import {
  buildOpenApiImport,
  newOperationForm,
  type OpenApiOperation,
} from "../shared/openapi-import";

const op = (overrides: Partial<OpenApiOperation> = {}): OpenApiOperation => ({
  operationId: "listDevices",
  method: "GET",
  path: "/devices",
  supported: true,
  diagnostics: [],
  inputSchema: {
    type: "object",
    properties: { region: { type: "string" }, level: { type: "integer", minimum: 1 } },
    required: ["region"],
  },
  outputSchema: { type: "object", properties: { devices: { type: "array", items: { type: "string" } } } },
  ...overrides,
});

it("derives valid skill codes and readable names from operationId", () => {
  expect(deriveSkillCode("listDevices")).toBe("list_devices");
  expect(deriveSkillCode("get-user_profile")).toBe("get_user_profile");
  expect(deriveSkillCode("2ndOp")).toBe("op_2nd_op");
  for (const id of ["listDevices", "2ndOp", "X-Ray/Query"]) {
    expect(deriveSkillCode(id)).toMatch(/^[a-z][a-z0-9_]{1,63}$/);
  }
  expect(humanizeOperationId("listDevices")).toBe("查询列表devices");
  expect(humanizeOperationId("get_user_profile")).toBe("查询user profile");
  expect(humanizeOperationId("syncPlan")).toBe("Sync Plan");
});

it("prefills readonly for GET and side-effect with approval chain for writes (卡面②)", () => {
  const read = prefillOperationForm(op());
  expect(read.writeApproval).toBe(false);
  expect(read.form.execution).toEqual({ readonly: true, sideEffect: false, idempotent: true, cancellable: false });
  expect(read.form.roles).toBe("");
  // 守卫属性逐参数登记（保存门要求），静态收窄留空=全部已授权值。
  expect(read.form.attributes.map((item) => item.name)).toEqual(["region", "level"]);
  expect(read.form.attributes.every((item) => item.values === "")).toBe(true);
  expect(read.form.confirmRoles).toBe("");
  expect(read.form.timeoutMs).toBe(30000);
  expect(read.form.structuredPath).toBe("$");

  const write = prefillOperationForm(op({ operationId: "createDevice", method: "POST", path: "/devices" }));
  expect(write.writeApproval).toBe(true);
  expect(write.form.execution).toEqual({ readonly: false, sideEffect: true, idempotent: false, cancellable: false });
  expect(write.form.confirmRoles).toBe("ADMIN");
  expect(write.form.roles).toBe("");
  expect(write.form.attributes.map((item) => item.name)).toEqual(["region", "level"]);
});

it("falls back to a role guard when the operation has no parameters", () => {
  const read = prefillOperationForm(op({ inputSchema: { type: "object", properties: {} } }));
  expect(read.form.attributes).toEqual([]);
  expect(read.form.roles).toBe("EDITOR");
  const write = prefillOperationForm(op({ operationId: "syncDevice", method: "POST", inputSchema: { type: "object", properties: {} } }));
  expect(write.form.attributes).toEqual([]);
  expect(write.form.roles).toBe("EDITOR");
  expect(write.form.confirmRoles).toBe("ADMIN");
});

it("uses summary when preview provides it (operationId+summary 预填)", () => {
  const read = prefillOperationForm(op({ ...({ summary: "查询设备台账列表" } as any) }));
  expect(read.form.name).toBe("查询设备台账列表");
  expect(read.form.capability).toContain("查询设备台账列表");
  expect(read.form.summaryTemplate).toContain("查询设备台账列表");
  expect(read.form.errors).toEqual([
    { code: "BIZ_ERROR", message: "业务处理失败，请按返回说明排查或联系接口提供方", retryable: false },
  ]);
  expect(read.form.errorsConfirmed).toBe(true);
});

// U04-02 前置：预填契约过保存门（buildOpenApiImport 同一套校验）零契约错误。
it("prefilled contracts pass the existing save gate without contract errors", () => {
  const operations = [
    op(),
    op({ operationId: "getDeviceStatus", method: "GET", path: "/devices/{id}", inputSchema: { type: "object", properties: { id: { type: "string" } } } }),
    op({ operationId: "syncDevice", method: "POST", path: "/devices/sync", inputSchema: { type: "object", properties: {} } }),
  ];
  for (const operation of operations) {
    const { form } = prefillOperationForm(operation);
    const body = buildOpenApiImport("doc", "https://devices.example.com", operations, [form], true);
    expect(body.includeOps).toEqual([operation.operationId]);
    expect(JSON.stringify(body.overrides)).not.toContain("inputSchema");
  }
  // requiresAuth 操作必须有 authRef；非管理员配不了认证引用（保存门口径=卡面角色矩阵）。
  const gatedOp = op({ operationId: "listSecrets", requiresAuth: true });
  const gatedForm = prefillOperationForm(gatedOp).form;
  expect(() => buildOpenApiImport("doc", "https://x.example.com", [gatedOp], [gatedForm], false)).toThrow(/认证引用/);
  expect(() => buildOpenApiImport("doc", "https://x.example.com", [gatedOp], [{ ...gatedForm, authRef: "vault:ref" }], false)).toThrow(/管理员/);
  expect(() => buildOpenApiImport("doc", "https://x.example.com", [gatedOp], [{ ...gatedForm, authRef: "vault:ref" }], true)).not.toThrow();
});

it("synthesizes legal args from inputSchema and skips binary / deep shapes (合成兜底)", () => {
  expect(synthesizeValue({ type: "string" })).toBe("示例文本");
  expect(synthesizeValue({ type: "integer", minimum: 3 })).toBe(3);
  expect(synthesizeValue({ type: "string", enum: ["A", "B"] })).toBe("A");
  expect(synthesizeValue({ type: "string", format: "date-time" })).toBe("1970-01-01T00:00:00.000Z");
  expect(synthesizeValue({ example: { x: 1 } })).toEqual({ x: 1 });
  expect(synthesizeValue({ type: "object", properties: { a: { type: "string" } }, required: ["a"] })).toEqual({ a: "示例文本" });
  expect(synthesizeValue({ type: "array", items: { type: "string" } })).toEqual(["示例文本"]);

  expect(() => synthesizeValue({ type: "string", format: "binary" })).toThrow(SkipSynthesis);
  expect(() => synthesizeValue({ type: "string", contentEncoding: "base64" })).toThrow(SkipSynthesis);
  let depth = { type: "object", properties: {} } as any;
  for (let index = 0; index < 6; index++) depth = { type: "object", properties: { nested: depth }, required: ["nested"] };
  expect(() => synthesizeValue(depth)).toThrow(SkipSynthesis);
});

// U04-04 骨架：每技能 1 正例；断言=SCHEMA 绑 outputSchema；不可合成跳过并标注。
it("builds one positive case per skill with SCHEMA bound to outputSchema", () => {
  const summarized = op({ ...({ summary: "查询设备台账列表" } as any) });
  const forms = [prefillOperationForm(summarized).form];
  const skeleton = buildEvalSkeleton(
    [{ code: "list_devices", name: "查询设备台账列表", version: 1, status: "DRAFT" }],
    forms,
    [summarized],
  );
  expect(skeleton).toHaveLength(1);
  expect(skeleton[0].skipped).toBe(false);
  expect(skeleton[0].assertion).toBe("SCHEMA");
  expect(skeleton[0].expectedSchema).toEqual(op().outputSchema);
  expect(skeleton[0].question).toContain("查询设备台账列表");
  const cases = buildEvalCases(skeleton);
  expect(cases).toEqual([
    { inputs: { message: skeleton[0].question }, expected: op().outputSchema, assertion: "SCHEMA" },
  ]);
});

it("skips un-synthesizable cases with a visible reason without blocking the chain", () => {
  const binaryOp = op({ operationId: "uploadFile", inputSchema: { type: "object", properties: { file: { type: "string", format: "binary" } }, required: ["file"] } });
  const noOutputOp = op({ operationId: "fireAndForget", outputSchema: undefined });
  const forms = [binaryOp, noOutputOp].map((item) => prefillOperationForm(item).form);
  const skeleton = buildEvalSkeleton(
    [
      { code: "upload_file", name: "上传文件", version: 1, status: "DRAFT" },
      { code: "fire_and_forget", name: "触发即忘", version: 1, status: "DRAFT" },
    ],
    forms,
    [binaryOp, noOutputOp],
  );
  expect(skeleton.every((item) => item.skipped)).toBe(true);
  expect(skeleton[0].skipReason).toContain("需人工补用例");
  expect(skeleton[1].skipReason).toContain("需人工补用例");
  expect(buildEvalCases(skeleton)).toEqual([]);
});

it("composes the prompt generation description from duties and business notes", () => {
  const forms = [prefillOperationForm(op({ ...({ summary: "查询设备台账列表" } as any) })).form];
  const description = buildPromptDescription(
    [{ code: "list_devices", name: "查询设备台账列表", version: 1, status: "DRAFT" }],
    forms,
    "设备报修场景，用户先查后报。",
  );
  expect(description).toContain("list_devices");
  expect(description).toContain("查询设备台账列表");
  expect(description).toContain("设备报修场景");
});

it("fills embed placeholders per app and never embeds secret material", () => {
  const ctx = { appCode: "device-assistant", credentialId: "cred_9", allowedOrigins: ["https://host.example.com"], platformBase: "https://platform.example.com", hostBackendBase: "https://backend.example.com" };
  const proxy = buildTicketProxyTemplate(ctx);
  const html = buildHostEmbedHtml(ctx);
  for (const snippet of [proxy, html]) {
    expect(snippet).toContain("device-assistant");
    expect(snippet).toContain("https://host.example.com");
    expect(snippet).toMatch(/allowedOrigins|来源白名单/);
    expect(snippet).not.toMatch(/secretOnce|apiKeyOnce/);
  }
  expect(proxy).toContain("process.env.AGENT_PLATFORM_API_KEY");
  expect(proxy).toContain("cred_9");
  expect(proxy.split("\n").length).toBeGreaterThanOrEqual(35);
  expect(html).toContain("assistant.js");
  expect(html).toContain("AIAssistant.init"); // e961097c：全局名对齐 SDK 构建名 window.AIAssistant
  expect(html).toContain("ticket");
  // 未签发时凭据 id 走占位符而非编造。
  const placeholder = buildTicketProxyTemplate({ appCode: "x", allowedOrigins: [] });
  expect(placeholder).toContain("<credentialId>");
  expect(placeholder).toContain("宿主前端地址");
});

it("matches created drafts by documentSha256 with code fallback (草稿续接)", () => {
  const sha = "d".repeat(64);
  const skills = [
    { code: "a", name: "A", status: "DRAFT", versions: [{ versionNo: 1, status: "DRAFT", definition: { importSource: { kind: "OPENAPI", documentSha256: sha } } }] },
    { code: "b", name: "B", status: "PUBLISHED", versions: [{ versionNo: 2, definition: {} }] },
    { code: "c", name: "C", status: "DRAFT", definition: { importSource: { kind: "OPENAPI", documentSha256: "e".repeat(64) } } },
  ];
  expect(matchCreatedDrafts(skills, sha, [])).toEqual([{ code: "a", name: "A", version: 1, status: "DRAFT" }]);
  expect(matchCreatedDrafts(skills, "", ["b", "missing"])).toEqual([{ code: "b", name: "B", version: 2, status: "PUBLISHED" }]);
  expect(matchCreatedDrafts([], sha, [])).toEqual([]);
});

it("normalizes acceptance responses from both real and fixture shapes", () => {
  expect(acceptancePassed({ ok: true })).toBe(true);
  expect(acceptancePassed({ ok: false })).toBe(false);
  expect(acceptancePassed({ passed: false })).toBe(false);
  expect(acceptancePassed({ status: "ACCEPTED" })).toBe(true);
  expect(acceptancePassed({})).toBe(false);
  expect(connectionPassed({ status: "PUBLISHED" })).toBe(true);
  expect(acceptanceCases("问法", "skill_a")).toEqual([{ question: "问法", expectSelected: "skill_a" }]);
  expect(deriveAppCode([{ ...newOperationForm(op()), code: "list_devices" }])).toBe("list-devices-assistant");
});

it("keeps wizard draft shape free of credential material and ships eight steps", () => {
  const empty = JSON.stringify(emptyQuickBuildValue());
  expect(empty).not.toMatch(/secret|apiKeyOnce|credentialId/);
  expect(WIZARD_STEPS).toHaveLength(8);
  expect(WIZARD_STEPS.map((step) => step.key)).toEqual(["document", "operations", "contracts", "drafts", "acceptance", "app", "release", "embed"]);
  expect(ADMIN_HANDOVER_NOTE).toContain("需管理员");
});

// 页面接线锚点：入口按钮、八步关键链路、凭证红线与既有 API 复用。
it("wires the entry button and reuses existing API chains in the wizard page", () => {
  const appsPage = readFileSync(new URL("../admin/src/pages/AppsPage.vue", import.meta.url), "utf8");
  expect(appsPage).toContain("从接口文档构建");
  expect(appsPage).toContain("./quick-build/QuickBuildWizard.vue");
  expect(appsPage.indexOf("从接口文档构建")).toBeGreaterThan(appsPage.indexOf("创建智能体"));

  const wizard = readFileSync(new URL("../admin/src/pages/quick-build/QuickBuildWizard.vue", import.meta.url), "utf8");
  // 八步链路全部复用既有端点。
  expect(wizard).toContain('"/admin/skills/import-openapi/preview"');
  expect(wizard).toContain('"/admin/skills/import-openapi"');
  expect(wizard).toContain("/drafts/");
  expect(wizard).toContain("/connection-test");
  expect(wizard).toContain("/acceptance");
  expect(wizard).toContain('"/admin/prompt-template-drafts/generate"');
  expect(wizard).toContain('"/admin/apps"');
  expect(wizard).toContain("/publish/precheck");
  expect(wizard).toContain("/publish/commit");
  expect(wizard).toContain("/integration/credentials");
  expect(wizard).toContain('"/admin/evaluations"');
  expect(wizard).toContain("confirmDanger");
  // 凭证红线：签发响应只进运行时 ref，不进草稿值。
  expect(wizard).toContain("issuedCredential");
  expect(wizard).toContain("el-upload");
  expect(wizard).toContain("draft-key=\"quick-build-wizard\"");
  expect(wizard).toContain("refreshRelatedDrafts");
});
