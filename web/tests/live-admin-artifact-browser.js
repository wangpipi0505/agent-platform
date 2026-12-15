async page => {
  const entry = new URL(page.url());
  const runId = entry.searchParams.get('run') || '';
  const wantedArtifact = entry.searchParams.get('artifact');
  if (entry.protocol !== 'http:' || entry.hostname !== '127.0.0.1' || !/^r_[a-zA-Z0-9_-]{1,100}$/.test(runId)) {
    throw new Error('Open the local admin console with the run ID from dynamic fixture creation.');
  }
  const responseAt = (response, path, method) => {
    const url = new URL(response.url());
    return url.origin === entry.origin && url.pathname === path && response.request().method() === method;
  };
  const login = page.waitForResponse(response => responseAt(response, '/auth/dev-token', 'POST'));
  await page.getByRole('button', {name: '进入开发工作台', exact: true}).click();
  if ((await login).status() !== 200) throw new Error('Local gateway authentication failed.');

  const detailPath = '/admin/runs/' + runId;
  const terminal = new Set(['SUCCEEDED', 'FAILED', 'CANCELLED']);
  const details = page.waitForResponse(async response => {
    if (!responseAt(response, detailPath, 'GET')) return false;
    return response.status() !== 200 || terminal.has((await response.json()).data?.status);
  }, {timeout: 45000});
  await page.evaluate(id => { location.hash = '/runs/' + id; }, runId);
  const detail = await details;
  const record = (await detail.json()).data;
  if (detail.status() !== 200 || record?.status !== 'SUCCEEDED' || record.runId !== runId) {
    throw new Error('The run detail did not return the successful fixture run. HTTP ' + detail.status());
  }
  const files = record.fileRefs || record.output?.fileRefs || [];
  const index = wantedArtifact ? files.findIndex(item => item.artifactId === wantedArtifact) : files.length === 1 ? 0 : -1;
  if (index < 0) throw new Error('Supply the artifact identifier if the fixture generated several files.');
  const file = files[index];
  const path = '/admin/artifacts/' + file.artifactId + '/download';
  const size = Number(file.bytes ?? file.sizeBytes ?? file.size);
  const sha256 = String(file.sha256 || '').replace(/^sha256:/, '');
  if (!/^[A-Za-z0-9_-]{1,128}$/.test(file.artifactId) || file.downloadUrl !== path ||
      !Number.isSafeInteger(size) || size <= 0 || !/^[a-f0-9]{64}$/.test(sha256)) {
    throw new Error('The run did not expose a bounded admin artifact reference with a size and SHA-256.');
  }
  const attachments = page.locator('section').filter({has: page.getByRole('heading', {name: '结果附件', exact: true})});
  const button = attachments.getByRole('button', {name: '下载附件', exact: true}).nth(index);
  const pending = page.waitForResponse(response => responseAt(response, path, 'GET'));
  const saving = page.waitForEvent('download');
  await button.click();
  const response = await pending;
  const saved = await saving;
  const received = await response.body();
  const disposition = response.headers()['content-disposition'] || '';
  const serverFilename = /^attachment;\s*filename="([^"/\\]+)"$/i.exec(disposition)?.[1];
  const name = file.name || file.fileName || serverFilename;
  const mediaType = (response.headers()['content-type'] || '').split(';')[0];
  if (response.status() !== 200 || received.byteLength !== size || !name || saved.suggestedFilename() !== name ||
      mediaType !== (file.contentType || file.mimeType)) {
    throw new Error('The browser download did not match its metadata: ' + JSON.stringify({
      status: response.status(), responseBytes: received.byteLength, expectedBytes: size,
      filename: saved.suggestedFilename(), expectedName: name, mediaType,
    }));
  }
  const downloaded = await saved.createReadStream();
  let offset = 0;
  for await (const chunk of downloaded) {
    if (!received.subarray(offset, offset + chunk.length).equals(chunk)) throw new Error('The saved browser bytes differ from the HTTP response.');
    offset += chunk.length;
  }
  if (offset !== size) throw new Error('The saved file is incomplete.');
  const measured = await page.evaluate(async encoded => {
    const bytes = Uint8Array.from(atob(encoded), character => character.charCodeAt(0));
    const digest = await crypto.subtle.digest('SHA-256', bytes);
    return Array.from(new Uint8Array(digest), byte => byte.toString(16).padStart(2, '0')).join('');
  }, received.toString('base64'));
  if (measured !== sha256) throw new Error('The SHA-256 of the download does not match the run detail.');
  const output = '../.local/q36/output/playwright/admin-artifact-' + runId;
  await page.screenshot({path: output + '.png', fullPage: true});
  return {runId, artifactId: file.artifactId, path, status: response.status(), filename: name,
    serverFilename, mediaType, bytes: offset, sha256: measured};
}
