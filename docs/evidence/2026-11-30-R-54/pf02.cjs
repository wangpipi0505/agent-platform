const assert = require('node:assert/strict');
const { createRequire } = require('node:module');
const { resolve } = require('node:path');
const { chromium } = createRequire(resolve('web/package.json'))('playwright');

async function run() {
  const origin = new URL(process.env.PF02_ORIGIN || 'http://127.0.0.1:25254').origin;
  const prefix = process.env.PF02_CONSOLE_PATH || '/';
  const ticket = process.env.PF02_PORTAL_TICKET;
  const failed = process.env.PF02_FAILED_RUN_ID;
  const failedApp = process.env.PF02_FAILED_APP;
  const failureCode = process.env.PF02_FAILURE_CODE;
  const browser = await chromium.launch({channel: 'chrome'});
  const suffix = Date.now().toString(36);

  async function pageAt(route) {
    const page = await browser.newPage();
    if (ticket) {
      await page.addInitScript(({origin, ticket}) => {
        if (location.origin !== origin) return;
        window.agentPlatformPortal = {getAccessToken: async () => ticket, onSessionChanged: () => () => {}};
      }, {origin, ticket});
    }
    await page.goto(origin + prefix + '#' + route);
    return page;
  }

  function count(page, key) {
    const actions = [];
    return {
      key,
      button: name => page.getByRole('button', {name, exact: true}).first(),
      label: name => page.getByLabel(name, {exact: true}).first(),
      async step(description, locator, value) {
        if (value === undefined) await locator.click({timeout: 10000});
        else await locator.fill(value, {timeout: 10000});
        actions.push({action: description, page: new URL(page.url()).hash});
      },
      done(limit) {
        assert.ok(actions.length <= limit, key + ' exceeded ' + limit);
        return {key, steps: actions.length, actions, target: new URL(page.url()).hash};
      }
    };
  }

  const results = [];
  try {
    const aPage = await pageAt('/apps');
    const a = count(aPage, 'a');
    await a.step('打开创建', a.button('创建智能体'));
    await a.step('填写名称', a.label('智能体名称'), 'R54 浏览器样例');
    await a.step('填写编码', a.label('唯一编码'), 'r54_app_' + suffix);
    await a.step('选择内联提示词', aPage.getByText('稍后配置内联提示词', {exact: true}).first());
    await a.step('保存并进入预检', a.button('保存'));
    await aPage.waitForURL(/\/orchestration\/publish$/);
    const precheckResult = ticket ? aPage.waitForResponse(response =>
      response.url().includes('/publish/precheck') && response.request().method() === 'POST') : null;
    await a.step('运行发布预检', a.button('预检'));
    if (precheckResult) {
      const response = await precheckResult;
      assert.ok([200, 409].includes(response.status()));
    }
    await aPage.waitForFunction(() => [...document.querySelectorAll('button')].some(button =>
      button.textContent.trim() === '预检' && !button.disabled && !button.classList.contains('is-loading')));
    results.push(a.done(6));
    await aPage.close();

    if (failed && failedApp && failureCode) {
      const bPage = await pageAt('/apps/' + encodeURIComponent(failedApp));
      const b = count(bPage, 'b');
      const scopedPath = '/v1/runs/' + encodeURIComponent(failed);
      const detailRead = bPage.waitForResponse(response =>
        new URL(response.url()).pathname === scopedPath && response.status() === 200);
      await b.step('打开运行记录', bPage.getByText('运行记录', {exact: true}).first());
      const row = bPage.getByRole('row').filter({hasText: failed});
      await b.step('打开失败运行', row.getByRole('link', {name: failed, exact: true}).or(row.getByRole('button', {name: /查看|详情/})).first());
      const detail = (await (await detailRead).json()).data;
      assert.equal(detail.status, 'FAILED');
      assert.equal(detail.reason, failureCode);
      await bPage.getByText(failureCode, {exact: true}).first().waitFor();
      results.push(b.done(4));
      await bPage.close();
    }

    const cPage = await pageAt('/skills');
    const c = count(cPage, 'c');
    const code = 'r54_skill_' + suffix;
    await c.step('打开登记', c.button('注册技能'));
    await c.step('填写技能编码', c.label('技能编码'), code);
    await c.step('填写技能名称', c.label('技能名称'), 'R54 公开文档');
    await c.step('填写技能说明', c.label('说明（帮助模型理解何时使用）'), '用于浏览器核对的公共文档');
    await c.step('进入接口契约', c.button('下一步'));
    await c.step('填写公开文档端点', c.label('调用端点'), 'https://example.invalid/public-document');
    await c.step('确认登记', c.button('确认注册'));
    await cPage.waitForURL(new RegExp('#/skills/' + code + '$'));
    await cPage.getByText(/草稿|DRAFT/).first().waitFor();
    results.push(c.done(8));
    console.log(JSON.stringify({environment: ticket ? 'portal' : 'browser fixture', results}, null, 2));
  } finally {
    await browser.close();
  }
}
run().catch(error => {
  console.error(error.message);
  process.exitCode = 1;
});
