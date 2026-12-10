import {chromium} from '../../../../web/node_modules/playwright/index.mjs';
import {fileURLToPath} from 'node:url';
import {writeFile} from 'node:fs/promises';
import assert from 'node:assert/strict';
const local = name => fileURLToPath(new URL(name, import.meta.url));
const browser = await chromium.launch({channel:'chrome',headless:true});
try {
  const page = await browser.newPage({viewport:{width:1550,height:1100}});
  page.setDefaultTimeout(10000);
  await page.goto('http://127.0.0.1:15173/#/apps');
  const entry = page.getByRole('button',{name:'进入开发工作台'});
  const wizard = page.getByRole('button',{name:'从接口文档构建'});
  await entry.or(wizard).first().waitFor();
  if (await entry.isVisible()) await entry.click();
  await wizard.click();
  const dialog = page.locator('.quick-build');
  const response = page.waitForResponse(r=>r.url().endsWith('/admin/skills/import-openapi/preview') && r.request().method()==='POST');
  await dialog.locator('input[type=file]').setInputFiles(local('um-openapi.json'));
  const {code,data,traceId} = await (await response).json();
  assert.equal(code,'OK');
  console.log(data.operations.map(o=>[o.operationId,o.supported,o.authScheme]));
  assert.equal(data.operations.length,5);
  assert(data.operations.every(o=>o.supported && o.requiresAuth && o.authScheme==='API_KEY'));
  const next = dialog.getByRole('button',{name:/下一步/});
  await next.click();
  await dialog.getByText('需要 X-API-Key 认证').first().waitFor();
  assert.equal(await dialog.getByText('需要 X-API-Key 认证').count(),5);
  assert.equal(await dialog.getByText('将预填为只读').count(),3);
  await dialog.screenshot({animations:'disabled',path:local('operations.png')});
  await next.click();
  await dialog.locator('.contract-collapse > .el-collapse-item').first().waitFor();
  assert.equal(await dialog.locator('.contract-collapse > .el-collapse-item').count(),5);
  const forms = [];
  for (const [i, op] of data.operations.entries()) {
    const card = dialog.locator('.contract-collapse > .el-collapse-item').nth(i);
    const header = card.locator('.el-collapse-item__header').first();
    await header.click();
    const region = card.getByRole('region',{name:'执行属性',exact:true});
    await region.waitFor();
    const labels = (await region.innerText()).replace(/\s+/g,'');
    const read = op.method === 'GET';
    assert(labels.includes('只读操作' + (read ? '是' : '否')),labels);
    assert(labels.includes('存在副作用' + (read ? '否' : '是')),labels);
    if (!read) assert.equal(await card.getByRole('textbox',{name:'confirmRoles'}).inputValue(),'ADMIN');
    forms.push({operationId:op.operationId,readOnly:read,sideEffect:!read});
    if (op.operationId === 'approve') {
      await card.getByText(/该操作声明了副作用/).first().waitFor();
      await dialog.screenshot({animations:'disabled',path:local('contracts.png')});
    }
    await header.click();
  }
  await writeFile(local('preview.json'),JSON.stringify({code,traceId,forms,...data},null,2)+'\n');
} finally {await browser.close();}
