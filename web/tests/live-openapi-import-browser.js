async page => {
  const entry = new URL(page.url());
  const scenario = entry.searchParams.get('scenario') || 'preview';
  const tag = entry.searchParams.get('tag') || String(Date.now());
  const service = new URL(entry.searchParams.get('fixtureOrigin') || 'http://127.0.0.1:28412');
  if (entry.protocol !== 'http:' || entry.hostname !== '127.0.0.1' ||
      service.protocol !== 'http:' || service.hostname !== '127.0.0.1' || !service.port ||
      service.username || service.password || service.pathname !== '/' || service.search || service.hash ||
      !/^[a-z0-9_]{1,24}$/.test(tag) || !['preview', 'yaml', 'draft', 'controlled'].includes(scenario)) {
    throw new Error('Use a local browser origin, a loopback fixture and a valid scenario and tag.');
  }
  const evidence = '../.local/q36/output/playwright/openapi-' + tag;
  const operationPath = '/admin/skills/import-openapi';
  const previewPath = operationPath + '/preview';
  const matchesPost = (request, path) =>
    new URL(request.url()).origin === entry.origin && new URL(request.url()).pathname === path && request.method() === 'POST';

  const login = page.waitForResponse(response => matchesPost(response.request(), '/auth/dev-token'));
  await page.getByRole('button', {name: '进入开发工作台', exact: true}).click();
  if ((await login).status() !== 200) throw new Error('Local gateway authentication failed.');
  await page.evaluate(() => { location.hash = '/skills'; });
  await page.getByRole('button', {name: '注册技能', exact: true}).first().click();
  await page.getByText('OpenAPI 导入', {exact: true}).click();
  const region = page.getByRole('region', {name: 'OpenAPI 导入', exact: true});

  let emptyRequests = 0;
  const countEmpty = request => { if (matchesPost(request, previewPath)) emptyRequests++; };
  page.on('request', countEmpty);
  try {
    await region.getByRole('button', {name: '预览操作', exact: true}).click();
    await page.locator('.el-message').filter({hasText: '请粘贴文档'}).waitFor();
  } finally {
    page.off('request', countEmpty);
  }
  if (emptyRequests !== 0) throw new Error('The empty document reached the gateway.');

  const previewDocument = async () => {
    const pending = page.waitForResponse(response => matchesPost(response.request(), previewPath));
    await region.getByRole('button', {name: /^(预览操作|重新预览)$/}).click();
    const response = await pending;
    if (response.status() !== 200) throw new Error('OpenAPI preview failed with HTTP ' + response.status());
    return (await response.json()).data;
  };
  await region.locator('input[type=file]').setInputFiles('tests/openapi-import.fixture.json');
  const preview = await previewDocument();
  const read = preview.operations.find(operation => operation.operationId === 'readResult');
  const head = preview.operations.find(operation => operation.operationId === 'unsupportedHead');
  if (!read?.supported || head?.supported !== false || !head.diagnostics?.length) {
    throw new Error('Preview lost the supported GET or its unsupported HEAD diagnostic.');
  }
  const rejected = region.locator('.operation-preview').filter({hasText: 'unsupportedHead'});
  await rejected.getByText('不支持导入', {exact: true}).waitFor();
  if (!await rejected.getByRole('checkbox').isDisabled()) throw new Error('Unsupported HEAD was selectable.');
  for (const diagnostic of head.diagnostics) {
    const rendered = typeof diagnostic === 'string' ? diagnostic : JSON.stringify(diagnostic);
    await rejected.getByText(rendered, {exact: true}).waitFor();
  }
  const accepted = region.getByRole('checkbox', {name: /readResult/});
  if (await accepted.isDisabled()) throw new Error('Supported GET was disabled.');
  await region.locator('.el-checkbox').filter({hasText: 'readResult'}).click();
  if (!await accepted.isChecked()) throw new Error('Supported GET could not be selected.');
  await page.screenshot({path: evidence + '-preview.png', fullPage: true});
  await region.getByRole('button', {name: '补充所选操作'}).click();
  await region.getByRole('textbox', {name: '服务基础地址', exact: true}).waitFor();
  const summary = {scenario, previewStatus: 200, emptyRequests, supported: read.operationId,
    unsupported: head.operationId, diagnostics: head.diagnostics, enteredSupplement: true};
  if (scenario === 'preview') return summary;

  if (scenario === 'yaml') {
    await region.getByRole('button', {name: '返回选择操作'}).click();
    const yaml = [
      'openapi: 3.0.3', 'info:', '  title: Browser YAML fixture', "  version: '1'", 'paths:',
      '  /result:', '    get:', '      operationId: yamlResult', '      responses:', "        '200':",
      '          description: result', '          content:', '            application/json:', '              schema:',
      '                type: object', '                properties:', '                  data:', '                    type: string',
    ].join('\n');
    await region.getByRole('textbox', {name: 'OpenAPI 文档文本', exact: true}).fill(yaml);
    if (await region.getByRole('group', {name: '可导入操作'}).count()) throw new Error('The prior JSON preview remained visible.');
    const fromYaml = await previewDocument();
    if (fromYaml.operations[0]?.operationId !== 'yamlResult' || !fromYaml.operations[0]?.supported) {
      throw new Error('The uploaded JSON could not be replaced with YAML.');
    }
    await region.getByText('支持导入', {exact: true}).waitFor();
    await page.screenshot({path: evidence + '-yaml.png', fullPage: true});
    return {...summary, yamlStatus: 200, yamlOperation: 'yamlResult', previousPreviewCleared: true};
  }

  const address = region.getByRole('textbox', {name: '服务基础地址', exact: true});
  const create = region.getByRole('button', {name: '创建 1 个草稿', exact: true});
  let missingAddressRequests = 0;
  const countInvalid = request => { if (matchesPost(request, operationPath)) missingAddressRequests++; };
  page.on('request', countInvalid);
  try {
    await address.fill('');
    await create.click();
    await page.locator('.el-message').filter({hasText: '服务地址'}).waitFor();
  } finally {
    page.off('request', countInvalid);
  }
  if (missingAddressRequests !== 0) throw new Error('A missing service address reached the gateway.');
  await address.fill(service.origin);
  const code = 'browser_openapi_' + tag;
  for (const [name, value] of Object.entries({
    '技能编码': code, '技能名称': 'OpenAPI 本机浏览器验收', '能力职责': '读取验证夹具结果',
    '适用范围': '本机浏览器回归', '不适用范围': '真实业务验收', '参数示例': 'message=fixture，region=LOCAL',
    '所需角色': 'EDITOR', '返回摘要模板': '已读取本机验证结果',
  })) await region.getByRole('textbox', {name, exact: true}).fill(value);
  for (const [label, choice] of [['只读操作', '是'], ['存在副作用', '否'], ['支持幂等', '是'], ['支持取消', '否']]) {
    await region.locator('.el-form-item').filter({hasText: label}).locator('.el-select').click();
    await page.getByRole('listbox', {name: label, exact: true}).getByRole('option', {name: choice, exact: true}).click();
  }
  await region.getByRole('button', {name: '添加守卫属性'}).click();
  await region.locator('.guard-row .el-select').click();
  await page.getByRole('option', {name: 'region', exact: true}).click();
  await region.locator('.el-checkbox').filter({hasText: '已确认失败语义'}).click();
  await page.screenshot({path: evidence + '-supplement.png', fullPage: true});

  const submitting = page.waitForResponse(response => matchesPost(response.request(), operationPath));
  await create.click();
  const response = await submitting;
  const imported = (await response.json()).data?.drafts?.[0];
  const includeOps = response.request().postDataJSON().includeOps;
  if (response.status() !== 200 || imported?.code !== code || imported.status !== 'DRAFT' ||
      JSON.stringify(includeOps) !== '["readResult"]' || imported.importSource?.operationId !== 'readResult') {
    throw new Error('Creating the selected operation did not return its persisted DRAFT. HTTP ' + response.status());
  }
  await region.getByText('导入成功，已创建草稿（DRAFT）', {exact: true}).waitFor();
  await page.screenshot({path: evidence + '-draft.png', fullPage: true});
  const persisted = page.waitForResponse(value => new URL(value.url()).origin === entry.origin &&
    new URL(value.url()).pathname === '/admin/skills/' + code && value.request().method() === 'GET');
  await region.getByRole('button', {name: '进入详情继续验收'}).click();
  await page.waitForURL(url => url.hash === '#/skills/' + code);
  const detail = await persisted;
  if (detail.status() !== 200 || (await detail.json()).data?.code !== code) throw new Error('The stored skill could not be read.');
  const draft = {...summary, code, includeOps, draftStatus: imported.status, detailStatus: detail.status(), missingAddressRequests};
  if (scenario === 'draft') return draft;

  const connectionPanel = page.getByRole('region', {name: '连接调试', exact: true});
  await connectionPanel.getByRole('textbox', {name: '测试输入参数 JSON', exact: true})
    .fill(JSON.stringify({message: 'browser-openapi-' + tag, region: 'LOCAL'}));
  const issuing = page.waitForResponse(value => new URL(value.url()).origin === entry.origin &&
    new URL(value.url()).pathname.endsWith('/connection-test') && value.request().method() === 'POST');
  await connectionPanel.getByRole('button', {name: '发起受控测试', exact: true}).click();
  const connection = await issuing;
  const runId = (await connection.json()).data?.runId;
  if (connection.status() !== 200 || !runId) throw new Error('Controlled skill test was rejected. HTTP ' + connection.status());
  await connectionPanel.locator('.test-result').filter({hasText: runId}).waitFor();
  await page.screenshot({path: evidence + '-controlled.png', fullPage: true});
  return {...draft, runId, connectionStatus: connection.status(), connectionAccepted: true};
}
