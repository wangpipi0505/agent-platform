import assert from 'node:assert/strict';
import { createHash } from 'node:crypto';
import { mkdir, readFile, writeFile } from 'node:fs/promises';
import { join } from 'node:path';
import { parseArgs } from 'node:util';
import { chromium } from 'playwright';

const { values } = parseArgs({
  options: {
    origin: { type: 'string' },
    archive: { type: 'string' },
    output: { type: 'string' },
    tenant: { type: 'string' },
    principal: { type: 'string' },
    source: { type: 'string' },
    'expected-top1': { type: 'string' },
    'work-order': { type: 'string' },
    'denied-import': { type: 'string' },
  },
});

const origin = new URL(values.origin);
assert.ok(origin.protocol === 'http:' && origin.hostname === '127.0.0.1' && origin.href === origin.origin + '/',
  'Supply the local workbench origin');
assert.ok(values.output && values.tenant && values.principal && values.source &&
  /^[A-Za-z0-9][A-Za-z0-9_-]{0,63}$/.test(values.source), 'Supply the output directory, IAM identity and source');
const deniedImport = values['denied-import'];
if (deniedImport) assert.match(deniedImport, /^di_[a-f0-9]{32}$/);
else assert.ok(values.archive && values['expected-top1'] && values['work-order'],
  'Supply a signed archive, expected Top1 and authorized work order');
const ticket = process.env.AGENT_M4_BROWSER_TICKET;
if (!/^[\w-]+\.[\w-]+\.[\w-]+$/.test(ticket || '')) throw new Error('Supply a local IAM-issued test ticket');
delete process.env.AGENT_M4_BROWSER_TICKET;

const hash = (bytes) => createHash('sha256').update(bytes).digest('hex');
const importsPath = '/admin/diagnostics/sources/' + values.source + '/imports';
await mkdir(values.output, { recursive: true });
const browser = await chromium.launch({ channel: 'chrome', headless: true });
const context = await browser.newContext({ acceptDownloads: true, viewport: { width: 1366, height: 1000 } });
await context.addInitScript((accessToken) => {
  window.agentPlatformPortal = {
    getAccessToken: async () => accessToken,
    onSessionChanged: () => () => {},
  };
}, ticket);
const page = await context.newPage();
page.setDefaultTimeout(20000);
const button = (name) => page.getByRole('button', { name, exact: true });
const formItem = (label) => page.locator('.el-form-item').filter({
  has: page.locator('.el-form-item__label').filter({ hasText: new RegExp('^' + label + '$') }),
});
const responseAt = (method, path) => page.waitForResponse((response) => {
  const seen = new URL(response.url());
  return seen.origin === origin.origin && response.request().method() === method &&
    (typeof path === 'string' ? seen.pathname === path : path.test(seen.pathname));
}, { timeout: 30000 });

async function ok(response) {
  const envelope = await response.json();
  assert.equal(response.status(), 200, response.request().method() + ' ' + new URL(response.url()).pathname +
    ' returned ' + (envelope?.code || 'an unrecognized response'));
  assert.equal(envelope?.code, 'OK');
  return envelope.data;
}

async function verifyAuthorized(session) {
  const archiveDigest = hash(await readFile(values.archive));
  assert.ok(!await page.getByLabel('确认导入未签名归档').isChecked());
  await button('诊断归档').setInputFiles(values.archive);
  const [uploadResponse, report, analysis, original] = await Promise.all([
    responseAt('POST', importsPath),
    responseAt('GET', new RegExp('^' + importsPath + '/di_[a-f0-9]{32}$')).then(ok),
    responseAt('GET', new RegExp('^' + importsPath + '/di_[a-f0-9]{32}/analysis$')).then(ok),
    responseAt('GET', new RegExp('^' + importsPath + '/di_[a-f0-9]{32}/conclusion$')).then(ok),
    button('导入归档').click(),
  ]);
  assert.equal(uploadResponse.status(), 200);
  const upload = new URL(uploadResponse.url());
  assert.equal(upload.searchParams.get('archiveSha256'), archiveDigest);
  assert.equal(upload.searchParams.get('confirmUnsigned'), 'false');
  const reportPath = importsPath + '/' + report.importId;
  assert.match(report.importId, /^di_[a-f0-9]{32}$/);
  assert.equal(report.sourceId, values.source);
  assert.equal(report.trust, 'SIGNED');
  assert.equal(report.archiveSha256, 'sha256:' + archiveDigest);
  assert.equal(report.profile, 'redacted');
  assert.ok(report.reportId);
  assert.ok(report.report.run?.runId);
  assert.ok(report.files.length > 0);
  assert.equal(original.revision, 0);
  assert.equal(analysis.top1?.code, values['expected-top1']);
  assert.ok(analysis.top1.evidence.length > 0 && analysis.top1.suggestions.length > 0);
  await page.getByText('签名已验证', { exact: true }).waitFor();
  await page.getByText(report.report.run.runId, { exact: true }).waitFor();
  await page.getByRole('heading', { name: analysis.top1.title, exact: true }).waitFor();
  for (const evidence of analysis.top1.evidence) {
    const row = page.getByRole('row').filter({
      has: page.getByRole('cell', { name: evidence.path, exact: true }),
    });
    await row.getByRole('cell', { name: String(evidence.value), exact: true }).waitFor();
  }
  for (const suggestion of analysis.top1.suggestions) {
    await page.getByText(suggestion, { exact: true }).waitFor();
  }
  await page.screenshot({ path: join(values.output, 'top1.png'), fullPage: true });

  await formItem('结论状态').getByText('待核对', { exact: true }).click();
  await page.getByRole('option', { name: '已确认', exact: true }).click();
  const note = '本机正式网关浏览器验收';
  await formItem('核对记录').getByRole('textbox').fill(note);
  await formItem('授权工单引用').getByRole('textbox').fill(values['work-order']);
  const conclusionPath = reportPath + '/conclusion';
  const [[command, saved]] = await Promise.all([
    responseAt('PUT', conclusionPath).then(async response => [response.request().postDataJSON(), await ok(response)]),
    button('保存结论').click(),
  ]);
  assert.equal(command.expectedRevision, 0);
  assert.match(command.requestId, /^[a-f0-9-]{36}$/);
  assert.equal(saved.importId, report.importId);
  assert.equal(saved.revision, 1);
  assert.equal(saved.conclusion.assessment, 'CONFIRMED');
  assert.equal(saved.conclusion.candidateCode, values['expected-top1']);
  assert.equal(saved.conclusion.note, note);
  assert.equal(saved.conclusion.workOrderRef, values['work-order']);

  const [reloaded] = await Promise.all([
    responseAt('GET', conclusionPath).then(ok),
    button('查看报告').click(),
  ]);
  assert.deepEqual(reloaded.conclusion, saved.conclusion);
  assert.equal(reloaded.revision, 1);
  await button('下载签名结论').waitFor();
  assert.equal(await formItem('核对记录').getByRole('textbox').inputValue(), note);
  assert.equal(await formItem('授权工单引用').getByRole('textbox').inputValue(), values['work-order']);
  await page.screenshot({ path: join(values.output, 'conclusion.png'), fullPage: true });

  const [exportResponse, download] = await Promise.all([
    responseAt('GET', conclusionPath + '/exports/1'),
    page.waitForEvent('download', { timeout: 30000 }),
    button('下载签名结论').click(),
  ]);
  assert.equal(exportResponse.status(), 200);
  const headers = await exportResponse.allHeaders();
  assert.equal(headers['content-type']?.split(';')[0], 'application/zip');
  const name = 'diagnostic-conclusion-' + report.importId + '-v1.zip';
  assert.equal(download.suggestedFilename(), name);
  assert.match(saved.conclusion.conclusionId, /^dc_[a-f0-9]{32}$/);
  const serverName = 'conclusion-' + saved.conclusion.conclusionId + '.zip';
  assert.ok(/^attachment;/i.test(headers['content-disposition'] || '') &&
    headers['content-disposition'].includes(serverName));
  const archive = await exportResponse.body();
  const outputFile = join(values.output, name);
  await download.saveAs(outputFile);
  assert.ok((await readFile(outputFile)).equals(archive), 'The saved browser bytes must match the Gateway body');
  const digest = 'sha256:' + hash(archive);
  assert.equal(headers['x-diagnostic-archive-sha256'], digest);
  return {
    browserVersion: browser.version(),
    tenant: session.tenantId,
    principal: session.principalId,
    sourceId: report.sourceId,
    importId: report.importId,
    reportId: report.reportId,
    runId: report.report.run.runId,
    inputDigest: report.archiveSha256,
    inputManifestDigest: report.manifestSha256,
    rulesVersion: analysis.rulesVersion,
    top1: analysis.top1,
    archiveFileCount: report.files.length,
    revision: reloaded.revision,
    conclusionId: reloaded.conclusion.conclusionId,
    assessment: reloaded.conclusion.assessment,
    note,
    workOrderRef: reloaded.conclusion.workOrderRef,
    download: { name, bytes: archive.length, digest, digestHeader: headers['x-diagnostic-archive-sha256'] || null },
  };
}

async function verifyDenied(session) {
  const reportPath = importsPath + '/' + deniedImport;
  await formItem('导入编号').getByRole('textbox').fill(deniedImport);
  const [detail, analysis, conclusion] = await Promise.all([
    responseAt('GET', reportPath),
    responseAt('GET', reportPath + '/analysis'),
    responseAt('GET', reportPath + '/conclusion'),
    button('查看报告').click(),
  ]);
  for (const response of [detail, analysis, conclusion]) {
    assert.equal(response.status(), 403);
    const rejection = await response.json();
    assert.equal(rejection.code, 'DIAGNOSTIC_ROLE_REQUIRED');
    assert.equal(rejection.data || null, null);
  }
  await page.getByRole('alert').getByText('当前账号没有此操作权限，请联系管理员。', { exact: true }).waitFor();
  assert.equal(await page.getByText('签名已验证', { exact: true }).count(), 0);
  assert.equal(await page.getByRole('heading', { name: '人工结论', exact: true }).count(), 0);
  await page.screenshot({ path: join(values.output, 'denied.png'), fullPage: true });
  return { tenant: session.tenantId, principal: session.principalId, sourceId: values.source,
    importId: deniedImport, detail: detail.status(), analysis: analysis.status(), conclusion: conclusion.status(),
    code: 'DIAGNOSTIC_ROLE_REQUIRED' };
}

try {
  const [session] = await Promise.all([
    responseAt('GET', '/auth/session').then(ok),
    page.goto(origin.origin + '/#/diagnostics'),
  ]);
  assert.equal(session.tenantId, values.tenant);
  assert.equal(session.principalId, values.principal);
  await formItem('诊断来源').getByRole('textbox').fill(values.source);
  const outcome = deniedImport ? await verifyDenied(session) : await verifyAuthorized(session);
  await writeFile(join(values.output, 'result.json'), JSON.stringify(outcome, null, 2) + '\n', 'utf8');
  console.log(JSON.stringify(outcome));
} catch (error) {
  await page.screenshot({ path: join(values.output, 'failure.png'), fullPage: true }).catch(() => {});
  throw error;
} finally {
  await browser.close();
}
