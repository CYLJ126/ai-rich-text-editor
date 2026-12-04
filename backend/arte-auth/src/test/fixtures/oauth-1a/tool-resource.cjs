// Runs the real durable local text tool and exercises revocation between acceptance and dispatch.
const assert = require('node:assert/strict');
const {execFileSync} = require('node:child_process');
const {randomUUID} = require('node:crypto');
const {readFileSync} = require('node:fs');
const {resolve} = require('node:path');
const {setTimeout: delay} = require('node:timers/promises');
const {issue, rpc, result, rejected, sql, jwtBody, signedFixture} = require('./article-resource.cjs');
const {login, send} = require('./site-account.cjs');

const root = resolve(__dirname, '../../../../../..');
const origin = new URL(process.env.ARTE_PROBE_ORIGIN);
const resource = new URL('/arte/mcp/tools', origin);
const target = {client: 'arte-inspector-tools', resource, scopeName: 'mcp:tools:invoke'};
const name = 'text.countCodePoints';
const tool = {type: 'tool', id: name, version: 'v1'};
const account = JSON.parse(readFileSync(process.env.ARTE_PROBE_ARTE_LOGIN, 'utf8'));
const scope = {tenantId: account.tenant, workspaceId: account.workspace};
const {chromium} = require(resolve(process.env.INSPECTOR_DIR, 'clients/web/node_modules/playwright'));
const text = 'A😀中';

function quoted(value) {
  assert.match(value, /^[A-Za-z0-9-]+$/);
  return "'" + value + "'";
}

async function until(check, description, timeout = 6500) {
  const deadline = Date.now() + timeout;
  while (Date.now() < deadline) {
    const value = await check();
    if (value) return value;
    await delay(120);
  }
  throw new Error(description + ' did not complete');
}

function call(node, token, args, toolName = name) {
  return rpc(node, token, 'tools/call', {name: toolName, arguments: args}, resource.pathname);
}

async function count(node, token, args) {
  for (let attempt = 0; attempt < 3; attempt++) {
    const response = result(await call(node, token, args), 'text tool');
    if (response.status !== 'pending') return response;
  }
  throw new Error('Text tool did not finish within its original execution deadline');
}

async function setupTool() {
  const adminPassword = readFileSync(resolve(root, 'deploy/readme.md'), 'utf8').match(/初始密码为 `([^`]+)`/)[1];
  const admin = await login('admin', adminPassword);
  const adminScope = (await send('/workspace/initializePersonalWorkspace', {token: admin})).value.workspace.scope;
  await send('/workspace/ai/initializeCatalog', {token: admin});
  sql(`INSERT INTO arte_rbac_relation (source, target, binding_type, create_by, create_time) VALUES
       ('admin', 'aiTool:manage', 'user_to_operation', 'test', CURRENT_TIMESTAMP),
       (${quoted(account.username)}, 'aiTool:invoke', 'user_to_operation', 'test', CURRENT_TIMESTAMP),
       (${quoted(account.username)}, 'aiTool:list', 'user_to_operation', 'test', CURRENT_TIMESTAMP);`);
  const station = await login(account.username, account.password);
  const original = await send('/workspace/ai/getConfiguration', {token: station, body: {scope}});
  const prepared = (await send('/workspace/ai/prepareConfiguration', {token: station, body: {scope,
    expectedWorkspaceVersion: original.workspaceVersion, expectedTemplateVersion: original.templateVersion}})).value;
  if (!prepared.configuration.enabled) {
    await send('/workspace/ai/updateConfiguration', {token: station, body: {scope, enabled: true, models: [],
      expectedWorkspaceVersion: prepared.workspaceVersion, expectedVersion: prepared.configuration.version}});
  }
  const discovery = await send('/ai/tool/refreshLocalCatalog', {token: admin, body: {scope: adminScope, reason: 'S12 isolated fixture'}});
  assert.equal(discovery.nodeDiscoveryHealthy, true);
  const published = await send('/ai/tool/publishTool', {token: admin, body: {scope: adminScope, tool, expectedVersion: '0',
    reason: 'S12 isolated fixture', review: {examples: [{input: {text}, output: {codePoints: 3}}],
      riskEvidence: 'Free fixed local text counting only', minimumApproval: 'NONE'}}});
  assert.equal(published.outcome, 'APPLIED');
  const binding = await send('/ai/tool/prepareDefaultBinding', {token: station, body: {scope, tool, configuration: {}}});
  assert.ok(binding.bindingId);
  return {station, bindingId: binding.bindingId, adminScope};
}

async function revoke(page, token) {
  await page.goto(new URL('/oauth2/grants', origin).href);
  const csrf = await page.locator('input[name="_csrf"]').first().getAttribute('value');
  const response = await page.request.post(new URL('/oauth2/grants/revoke', origin).href, {maxRedirects: 0,
    form: {_csrf: csrf, grant: jwtBody(token).arte_grant_id}});
  assert.equal(response.status(), 303);
}

async function main() {
  const {station, bindingId, adminScope} = await setupTool();
  const args = {scope, bindingId, operationId: randomUUID(), text};
  const report = execFileSync(process.execPath, [resolve(root, 'backend/arte-app/src/test/fixtures/oauth-phase0/inspector.cjs')], {
    encoding: 'utf8', timeout: 80000, env: {...process.env, ARTE_PROBE_RESOURCE: resource.href, ARTE_PROBE_CLIENT_ID: target.client,
      ARTE_PROBE_SCOPE: target.scopeName, ARTE_PROBE_INSPECTOR_TEXT: JSON.stringify({arguments: args})}});
  console.log(report.trim());

  const metadataUrl = new URL('/.well-known/oauth-protected-resource' + resource.pathname, origin);
  const anonymous = await rpc('a', null, 'tools/list', {}, resource.pathname);
  assert.equal(anonymous.status, 401);
  assert.match(anonymous.headers.get('www-authenticate'), /resource_metadata/);
  const metadata = await (await fetch(metadataUrl)).json();
  assert.equal(metadata.resource, resource.href);
  assert.deepEqual(metadata.scopes_supported, [target.scopeName]);
  assert.equal((await rpc('b', station, 'tools/list', {}, resource.pathname)).status, 401);
  const catalogResource = new URL('/arte/mcp/article-catalog', origin);
  const catalogSecret = readFileSync(process.env.ARTE_CATALOG_CLIENT_SECRET_FILE, 'utf8').trim();
  const basic = Buffer.from('arte-catalog-check:' + catalogSecret).toString('base64');
  const catalogToken = await fetch(new URL('/oauth2/token', origin), {method: 'POST',
    headers: {Authorization: 'Basic ' + basic}, body: new URLSearchParams({grant_type: 'client_credentials',
      resource: catalogResource.href, scope: 'mcp:article-catalog:read'}), signal: AbortSignal.timeout(12000)});
  assert.equal(catalogToken.status, 200);
  assert.equal((await rpc('b', (await catalogToken.json()).access_token, 'tools/list', {}, resource.pathname)).status, 401);

  const browser = await chromium.launch({executablePath: process.env.ARTE_PROBE_BROWSER
    ?? '/Applications/Google Chrome.app/Contents/MacOS/Google Chrome', args: ['--disable-background-networking',
    '--ignore-certificate-errors-spki-list=' + process.env.ARTE_PROBE_CERT_SPKI]});
  try {
    const context = await browser.newContext({ignoreHTTPSErrors: true});
    await context.route('**/*', route => new URL(route.request().url()).origin === origin.origin ? route.continue() : route.abort());
    const page = await context.newPage();
    const token = await issue(page, account, scope, target);
    const article = await issue(page);
    assert.equal((await rpc('a', article, 'tools/list', {}, resource.pathname)).status, 401);
    for (const path of ['/arte/mcp', '/arte/mcp/article', '/arte/mcp/article-catalog']) {
      assert.equal((await rpc('a', token, 'tools/list', {}, path)).status, 401);
    }
    assert.equal((await rpc('b', signedFixture(token, {client_id: 'arte-inspector'}), 'tools/list', {}, resource.pathname)).status, 401);
    assert.equal((await rpc('b', signedFixture(token, {scope: 'mcp:article:read'}), 'tools/list', {}, resource.pathname)).status, 401);
    assert.equal((await rpc('b', signedFixture(token, {exp: Math.floor(Date.now() / 1000) - 1}), 'tools/list', {}, resource.pathname)).status, 401);
    for (const node of ['a', 'b']) {
      const entries = result(await rpc(node, token, 'tools/list', {}, resource.pathname), 'tool list').tools;
      assert.deepEqual(entries.map(entry => entry.name), [name]);
      assert.equal(entries[0].annotations.readOnlyHint, true);
      rejected(await call(node, token, args, 'workspace.updateDetails'), 'other tool');
      rejected(await call(node, token, {...args, scope: adminScope}), 'unauthorized workspace');
    }

    const before = Number(sql('SELECT COUNT(*) FROM arte_ai_tool_execution_snapshot;'));
    assert.deepEqual(await count('a', token, args), {status: 'succeeded', codePoints: 3});
    assert.deepEqual(await count('b', token, args), {status: 'succeeded', codePoints: 3});
    assert.equal(Number(sql('SELECT COUNT(*) FROM arte_ai_tool_execution_snapshot;')), before + 1);
    rejected(await call('a', token, {...args, text: 'changed'}), 'same operation with different arguments');
    assert.equal(result(await rpc('a', station, 'tools/list', {}, '/arte/mcp'), 'station list').tools.length, 4);

    const queuedToken = await issue(page, account, scope, target);
    const grantId = jwtBody(queuedToken).arte_grant_id;
    assert.match(grantId, /^[a-f0-9-]{36}$/);
    sql(`CREATE TRIGGER oauth_tool_pause_dispatch BEFORE INSERT ON arte_ai_outbox FOR EACH ROW
         SET NEW.lease_until=IF(NEW.kind='DISPATCH', ${Date.now() + 60000}, NEW.lease_until);`);
    try {
      const waiting = call('a', queuedToken, {...args, operationId: randomUUID()});
      const invocationKey = await until(() => sql(`SELECT s.invocation_key FROM arte_ai_tool_execution_snapshot s
           JOIN arte_ai_outbox o ON o.invocation_key=s.invocation_key AND o.kind='DISPATCH'
           WHERE JSON_UNQUOTE(JSON_EXTRACT(s.snapshot, '$.body.request.context.authorization.grantRef'))='oauth-mcp-tool:${grantId}'
             AND o.worker_id IS NULL;`), 'Queued OAuth invocation');
      await revoke(page, queuedToken);
      sql(`UPDATE arte_ai_outbox SET lease_until=0 WHERE kind='DISPATCH' AND invocation_key=${quoted(invocationKey)};`);
      assert.equal((await waiting).status, 401);
      await until(() => sql(`SELECT finished FROM arte_ai_outbox WHERE kind='DISPATCH' AND invocation_key=${quoted(invocationKey)};`) === '1',
        'Revoked dispatch terminal state');
      assert.equal(sql(`SELECT COUNT(*) FROM arte_ai_attempt WHERE invocation_key=${quoted(invocationKey)};`), '0');
      assert.equal((await call('b', queuedToken, args)).status, 401);
    } finally {
      sql('DROP TRIGGER oauth_tool_pause_dispatch;');
    }
    await revoke(page, token);
    assert.equal((await call('b', token, args)).status, 401);
    const healthy = await issue(page, account, scope, target);
    sql('RENAME TABLE arte_oauth_grant TO arte_oauth_grant_offline;');
    try {
      assert.equal((await call('b', healthy, args)).status, 503);
      assert.equal((await rpc('b', station, 'tools/list', {}, '/arte/mcp')).status, 200);
    } finally {
      sql('RENAME TABLE arte_oauth_grant_offline TO arte_oauth_grant;');
    }
    console.log(JSON.stringify({oneTool: true, oneSpace: true, threeEndpointIsolation: true, scopeAndClientBound: true,
      expiry: true, crossNodeIdempotency: true, revokedBeforeDispatchNoAttempt: true, replayAfterRevocationDenied: true,
      authorityUnavailable: 503}));
  } finally {
    await browser.close();
  }
}

main().catch(error => {
  console.error(error.message.replace(/https?:\/\/[^\s"<>]+/g, '[loopback URL]'));
  const callSite = error.stack?.split('\n').find(line => /at (async )?(main|setupTool|until)/.test(line));
  if (callSite) console.error(callSite.trim());
  process.exitCode = 1;
});
