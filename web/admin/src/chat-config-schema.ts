/**
 * 应用对话配置的表单化 Schema（U07：ChatConfig「完整配置编辑」由裸 JSON textarea 改为
 * SchemaForm 生成；「源码」模式保留满足高级场景）。
 *
 * 契约纪律：这里只描述既有 ChatConfig 表单覆盖的字段（提示词模板/技能引用/守卫/
 * 数据分类等），不收紧服务端契约——所有属性均可缺省，additionalProperties 不设 false，
 * 未声明键在 SchemaForm 中以"透传字段"行呈现且原样保存，载荷与既有 API 逐字段一致。
 */

export const CHAT_CONFIG_SCHEMA: Record<string, unknown> = {
  type: "object",
  properties: {
    modelBinding: {
      type: "object",
      title: "模型绑定",
      properties: {
        // 与模型下拉和服务端冻结引用一致，字符串 ID 无法被识别为模型依赖。
        modelEntryId: { type: "integer", minimum: 1, title: "推理模型条目 ID" },
      },
    },
    promptRefs: {
      type: "array",
      title: "提示词模板引用",
      items: {
        type: "object",
        properties: {
          code: { type: "string", title: "模板编码" },
          version: { type: "integer", title: "模板版本", minimum: 1 },
          sha256: { type: "string", title: "内容摘要" },
        },
      },
    },
    skillRefs: {
      type: "array",
      title: "可调用技能引用",
      items: {
        type: "object",
        properties: {
          code: { type: "string", title: "技能编码" },
        },
      },
    },
    systemPrompt: { type: "string", title: "系统提示词", maxLength: 20000 },
    guard: {
      type: "object",
      title: "权限守卫",
      properties: {
        roles: { type: "array", title: "允许角色", items: { type: "string" } },
        rolesMode: { type: "string", title: "角色匹配方式", enum: ["all", "any"] },
        attributes: { type: "object", title: "属性限制" },
      },
    },
    requiredLabels: {
      type: "array",
      title: "数据分类要求",
      items: { type: "string" },
    },
  },
};
