// Run only against the isolated performance instance, after collecting timing samples.
import assert from 'node:assert/strict';
import {createRequire} from 'node:module';
import {randomUUID} from 'node:crypto';
import {readFile} from 'node:fs/promises';

const base = 'http://127.0.0.1:12637/arte/';
const pin = JSON.parse(await readFile('docs/performance/.local/article-pin.json', 'utf8'));
const userName = process.env.ARTE_PERF_LOGIN_USER;
assert.ok(userName, 'Set the local fixture account');
const passwordPath = 'docs/performance/.local/login-password';
const frontendRequire = createRequire(new URL('../../../frontend/package.json', import.meta.url));
const {sm2} = frontendRequire('sm-crypto');

let token;
async function post(path, body, {write = false, status = 200} = {}) {
  const headers = {'Content-Type': 'application/json'};
  if (token) headers.Authorization = 'Bearer ' + token;
  if (write) headers['Idempotency-Key'] = randomUUID();
  const response = await fetch(new URL(path, base), {
    method: 'POST', headers, body: JSON.stringify(body), redirect: 'error',
    signal: AbortSignal.timeout(30000),
  });
  const result = await response.json();
  assert.equal(response.status, status, `${path}: HTTP ${response.status}, code ${result.code}`);
  if (status === 200) assert.equal(String(result.code), '100000', `${path}: code ${result.code}`);
  return result.data;
}

const publicKey = await post('auth/getPubKey', {});
const password = (await readFile(passwordPath, 'utf8')).trim();
token = await post('auth/login', {userName, password: sm2.doEncrypt(password, publicKey, 1)});

const scope = pin.scope;
const discovery = 'ai/configuration/discoverChatOptions';
const before = await post(discovery, {scope});
const broad = await post(discovery, {scope, includeUnpreparedModels: true});
const key = option => JSON.stringify(option.binding);
const visible = new Set(broad.modelOptions.map(key));
assert.ok(before.modelOptions.length > 0);
assert.ok(before.modelOptions.every(option => visible.has(key(option)) && option.budgetRefs.length > 0));
const wrongScope = {...scope, workspaceId: randomUUID()};
await post(discovery, {scope: wrongScope, includeUnpreparedModels: true}, {status: 403});

const resourcePath = 'resource/access/';
async function findGrant() {
  for (const option of before.modelOptions.filter(option => option.resourceId)) {
    const target = {scope, resourceType: 'model', resourceId: option.resourceId};
    const access = await post(resourcePath + 'getResourceAccess', {target});
    const page = await post(resourcePath + 'listResourceGrants', {target, current: 1, size: 100});
    const grants = page.records.filter(grant => grant.action === 'model:use' && grant.state === 'ACTIVE');
    if (grants.length === 1) return {option, target, aclVersion: access.aclVersion, grant: grants[0]};
  }
  throw new Error('Fixture requires a visible model with exactly one active use grant');
}

const {option, target, aclVersion, grant} = await findGrant();
assert.ok(Number.isInteger(aclVersion) && Number.isInteger(grant.version));
const revoked = await post(resourcePath + 'revokeResourceGrant',
  {target, grantId: grant.id, expectedAclVersion: aclVersion, expectedGrantVersion: grant.version}, {write: true});
assert.equal(revoked.status, 1);
assert.equal(revoked.resultVersion, aclVersion + 1);

for (const includeUnpreparedModels of [false, true]) {
  const current = await post(discovery, {scope, includeUnpreparedModels});
  const previous = (includeUnpreparedModels ? broad : before).modelOptions;
  assert.deepEqual(current.modelOptions.map(key), previous.filter(item => key(item) !== key(option)).map(key));
  assert.deepEqual(current.mediaOptions ?? [], (includeUnpreparedModels ? broad : before).mediaOptions ?? []);
}
console.log(JSON.stringify({
  preparedOptions: before.modelOptions.length,
  allOptions: broad.modelOptions.length,
  mediaOptions: broad.mediaOptions?.length ?? 0,
  wrongWorkspaceDenied: true,
  useGrantRevoked: true,
  revokedBindingMissingInBothModes: true,
  unaffectedBindingsPreserved: true,
}, null, 2));
