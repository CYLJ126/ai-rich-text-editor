// Creates a synthetic account through the actual site's RBAC and personal workspace APIs.
const assert = require('node:assert/strict');
const {randomBytes, randomInt, randomUUID} = require('node:crypto');
const {readFileSync, writeFileSync} = require('node:fs');
const {resolve} = require('node:path');

const root = resolve(__dirname, '../../../../../..');
const {sm2} = require(resolve(root, 'frontend/node_modules/sm-crypto'));
const station = new URL(process.env.ARTE_TEST_STATION_URL);
const fixture = process.env.ARTE_PROBE_ARTE_LOGIN;
assert.equal(station.hostname, '127.0.0.1');

async function send(route, {token, body} = {}) {
  const response = await fetch(station.href + route, {method: 'POST', headers: {'Accept': 'application/json',
    'Idempotency-Key': randomUUID(), ...(body ? {'Content-Type': 'application/json'} : {}),
    ...(token ? {Authorization: 'Bearer ' + token} : {})}, body: body && JSON.stringify(body),
  signal: AbortSignal.timeout(12000)});
  const result = await response.json();
  assert.ok(response.ok && result.success === true, route + ': HTTP ' + response.status + ' ' + (result.code ?? ''));
  return result.data;
}

async function login(username, password) {
  const key = await send('/auth/getPubKey');
  return send('/auth/login', {body: {userName: username, password: sm2.doEncrypt(password, key, 1)}});
}

async function createSiteAccount() {
  const initial = readFileSync(process.env.ARTE_TEST_ACCOUNT_PASSWORD_FILE, 'utf8').trim();
  const adminPassword = readFileSync(resolve(root, 'deploy/readme.md'), 'utf8').match(/初始密码为 `([^`]+)`/)[1];
  const admin = await login('admin', adminPassword);
  const username = 'oauth-' + randomUUID().slice(0, 8);
  await send('/rbac/user/addUser', {token: admin, body: {userName: username, status: 1,
    mobile: '139' + randomInt(10_000_000, 99_999_999), email: username + '@test.invalid'}});
  const token = await login(username, initial);
  return {username, password: initial, token};
}

async function provision() {
  const {username, password, token} = await createSiteAccount();
  const {value} = await send('/workspace/initializePersonalWorkspace', {token});
  writeFileSync(fixture, JSON.stringify({username, password, workspace: value.workspace.scope.workspaceId,
    tenant: value.workspace.scope.tenantId}), {mode: 0o600, flag: 'wx'});
  console.log('Test account and personal workspace provisioned via ARTE');
}

async function changePassword(account) {
  const token = await login(account.username, account.password);
  const key = await send('/auth/getPubKey');
  const password = 'Aa8-' + randomBytes(12).toString('hex');
  await send('/auth/changePassword', {token, body: {userName: account.username,
    oldPassword: sm2.doEncrypt(account.password, key, 1), newPassword: sm2.doEncrypt(password, key, 1)}});
  return password;
}

module.exports = {changePassword, createSiteAccount, login, send};

if (require.main === module) provision().catch(error => {
  console.error(error.message);
  process.exitCode = 1;
});
