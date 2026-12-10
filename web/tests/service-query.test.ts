import { readFileSync } from "node:fs";
import { compileScript, parse } from "@vue/compiler-sfc";
import ts from "typescript";
import * as Vue from "vue";
import { describe, expect, it } from "vitest";
import * as service from "../admin/src/pages/service-admin";

const source = readFileSync(new URL("../admin/src/pages/ServiceManagementPage.vue", import.meta.url), "utf8");
const script = compileScript(parse(source).descriptor, { id: "service-query" });
const js = ts.transpileModule(script.content, {
  compilerOptions: { module: ts.ModuleKind.CommonJS, target: ts.ScriptTarget.ES2022 },
}).outputText;

function page(q?: string) {
  const route = Vue.reactive({ query: { q } });
  const deps: Record<string, unknown> = {
    vue: { ...Vue, onMounted: () => {} },
    "vue-router": { useRoute: () => route },
    "./service-admin": service,
    "../usePageOperation": { usePageTitle: () => {}, usePageOperation: () => ({ auth: {} }) },
    "../../../shared/hooks/useDataPageColumns": { useDataPageColumns: () => ({}) },
  };
  const exports: any = {};
  new Function("exports", "require", js)(exports, (id: string) => deps[id] ?? {});
  const state = Vue.proxyRefs(exports.default.setup({}, { expose: () => {} })) as any;
  state.rows = [{ name: "网关", code: "gateway" }, { name: "引擎", code: "engine" }];
  return { route, state };
}

describe("服务健康下钻", () => {
  it("首次按编码过滤，路由复用时按名称重新筛选并回到第一页", async () => {
    const { route, state } = page("GATEWAY");
    expect(state.keyword).toBe("GATEWAY");
    expect(state.paginatedRows).toEqual([state.rows[0]]);
    state.page = 2;
    route.query.q = "引擎";
    await Vue.nextTick();
    expect(state.page).toBe(1);
    expect(state.paginatedRows).toEqual([state.rows[1]]);
    route.query.q = undefined;
    await Vue.nextTick();
    expect(state.filteredRows).toEqual(state.rows);
  });

  it("无 q 展示全部，允许手动输入与清空", () => {
    const { state } = page();
    expect(state.keyword).toBe("");
    expect(state.filteredRows).toEqual(state.rows);
    state.keyword = "引擎";
    expect(state.filteredRows).toEqual([state.rows[1]]);
    state.clearFilters();
    expect(state.filteredRows).toEqual(state.rows);
  });
});
