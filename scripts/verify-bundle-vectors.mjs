import assert from 'node:assert/strict';
import { createHash } from 'node:crypto';
import { readFile } from 'node:fs/promises';

const fixture = new URL('../contracts/agent-bundle/release-id-vectors.json', import.meta.url);
const vectors = JSON.parse(await readFile(fixture, 'utf8'));

function canonicalJson(value) {
  if (Array.isArray(value)) return '[' + value.map(canonicalJson).join(',') + ']';
  if (value === null || typeof value !== 'object') return JSON.stringify(value);
  const entries = Object.keys(value).sort().map(key =>
    JSON.stringify(key) + ':' + canonicalJson(value[key]));
  return '{' + entries.join(',') + '}';
}

function sha256(utf8) {
  return createHash('sha256').update(utf8, 'utf8').digest('hex');
}

for (const encoded of vectors.inputs) {
  const manifest = JSON.parse(encoded);
  delete manifest.releaseId;
  const preimage = canonicalJson(manifest);
  assert.equal(preimage, vectors.preimage);
  manifest.releaseId = 'sha256:' + sha256(preimage);
  assert.equal(manifest.releaseId, vectors.releaseId);
  const signingInput = canonicalJson(manifest);
  assert.equal(signingInput, vectors.signingInput);
  assert.equal(sha256(signingInput), vectors.signingInputSha256);
}

const changed = JSON.parse(vectors.preimage);
changed.appName += '!';
assert.notEqual('sha256:' + sha256(canonicalJson(changed)), vectors.releaseId);
console.log('Bundle 附录 D：两份输入的 JCS 预映像、releaseId 和签名输入一致，内容篡改反例通过');

const contentFixture = new URL('../contracts/agent-bundle/content-digest-vector.json', import.meta.url);
const contentVector = JSON.parse(await readFile(contentFixture, 'utf8'));
const manifest = contentVector.manifest;
const contentPrefixes = ['app/', 'prompts/', 'skills/', 'models/', 'policies/', 'ui/',
  'diagnostics/', 'smoke/', 'evals/baseline/'];
const utf8Order = field => (left, right) => Buffer.compare(Buffer.from(left[field]), Buffer.from(right[field]));
const material = {
  schemaVersion: manifest.schemaVersion,
  appCode: manifest.appCode,
  files: manifest.files.filter(({path}) => contentPrefixes.some(prefix => path.startsWith(prefix)))
    .sort(utf8Order('path')),
  artifacts: manifest.artifacts.map(({artifactId, type, contentDigest}) => ({artifactId, type, contentDigest}))
    .sort(utf8Order('artifactId')),
};
const contentPreimage = canonicalJson(material);
assert.equal(contentPreimage, contentVector.preimage);
assert.equal('sha256:' + sha256(contentPreimage), contentVector.contentDigest);
console.log('Bundle contentDigest：应用内容、评测基线和随附制品的预映像一致');
