// Development and joint checks for a real SERVICE token and two real catalog resource nodes.
const assert = require('node:assert/strict');
const {execFileSync, spawnSync} = require('node:child_process');
const {randomUUID} = require('node:crypto');
const {readFileSync} = require('node:fs');
const {resolve} = require('node:path');
const {issue, rpc, result, rejected, sql} = require('./article-resource.cjs');
const {createSiteAccount, login, send} = require('./site-account.cjs');

const root = resolve(__dirname, '../../../../../..');
const origin = new URL(process.env.ARTE_CATALOG_ISSUER);
const article = new URL(process.env.ARTE_PROBE_RESOURCE);
const catalog = new URL('/arte/mcp/article-catalog', origin);
const scopeName = 'mcp:article-catalog:read';
const tool = 'article_catalog.v1.list';
const account = JSON.parse(readFileSync(process.env.ARTE_TEST_CATALOG_LOGIN, 'utf8'));
const scope = {tenantId: account.tenant, workspaceId: account.workspace};
const secret = readFileSync(process.env.ARTE_CATALOG_CLIENT_SECRET_FILE, 'utf8').trim();
const database = process.env.ARTE_TEST_DB;
const {chromium} = require(resolve(process.env.INSPECTOR_DIR, 'clients/web/node_modules/playwright'));

assert.equal(origin.hostname, '127.0.0.1');
assert.equal(origin.protocol, 'https:');
assert.equal(article.origin, origin.origin);
assert.match(database, /^arte-oauth-1a-[a-z0-9]+-db$/);

function quoted(value) {
  assert.match(value, /^[A-Za-z0-9-]+$/);
  return "'" + value + "'";
}

function operator(command) {
  return execFileSync('docker', ['exec', database, 'bash', '/arte-catalog-subject-admin.sh',
    '/tmp/catalog-operator.cnf', 'arte_acceptance', command], {encoding: 'utf8', timeout: 10000}).trim();
}

async function token({resource = catalog.href, scope = scopeName, password = secret, basic = true} = {}) {
  const auth = Buffer.from('arte-catalog-check:' + password).toString('base64');
  const response = await fetch(new URL('/oauth2/token', origin), {method: 'POST', redirect: 'error',
    headers: basic ? {Authorization: 'Basic ' + auth} : {}, body: new URLSearchParams({grant_type: 'client_credentials',
      resource, scope, ...(!basic ? {client_id: 'arte-catalog-check', client_secret: password} : {})}),
    signal: AbortSignal.timeout(12000)});
  return {status: response.status, json: await response.json()};
}

async function issued() {
  const response = await token();
  assert.equal(response.status, 200, 'Client Credentials issuance: ' + (response.json.error ?? ''));
  assert.equal(response.json.scope, scopeName);
  assert.equal(response.json.refresh_token, undefined);
  return response.json.access_token;
}

function claims(accessToken) {
  return JSON.parse(Buffer.from(accessToken.split('.')[1], 'base64url'));
}

function list(node, accessToken, arguments_ = {scope, limit: 20}) {
  return rpc(node, accessToken, 'tools/call', {name: tool, arguments: arguments_}, catalog.pathname);
}

function job(shouldPass) {
  const attempt = spawnSync(process.execPath, [resolve(root, 'backend/arte-auth/tools/arte-catalog-check.cjs')],
    {encoding: 'utf8', env: process.env, timeout: 52000});
  assert.equal(attempt.status, shouldPass ? 0 : 1);
  const response = JSON.parse((shouldPass ? attempt.stdout : attempt.stderr).trim());
  assert.deepEqual(Object.keys(response).sort(), ['elapsedMs', 'status']);
  assert.equal(response.status, shouldPass ? 'ok' : 'failed');
}

async function restartIssuer() {
  execFileSync('docker', ['restart', database.replace(/-db$/, '-auth')], {timeout: 15000, stdio: 'ignore'});
  for (let attempt = 0; attempt < 30; attempt++) {
    try {
      const response = await fetch(new URL('/.well-known/oauth-authorization-server', origin), {signal: AbortSignal.timeout(1500)});
      if (response.ok && (await response.json()).grant_types_supported.includes('client_credentials')) return;
    } catch (error) {
      if (!(error instanceof TypeError) && error.name !== 'TimeoutError') throw error;
    }
    await new Promise(resolve => setTimeout(resolve, 500));
  }
  throw new Error('Catalog issuer did not restart');
}

async function publicationPolicy(stationToken, space) {
  for (const tenant of [true, false]) {
    await send('/article/delivery/policy/update', {token: stationToken, body: {scope: space, tenant, expectedVersion: 0,
      publicPublication: true, publicFollowLatest: false, shareLinks: null, remoteImageHosts: []}});
  }
}

async function createArticle(stationToken, space, title, marker, publish = true) {
  const {value} = await send('/article/articles/create', {token: stationToken, body: {scope: space, title,
    document: {schemaVersion: 'article-tiptap-v1', json: {type: 'doc', content: [{type: 'paragraph', attrs: {nodeId: 'p1'},
      content: [{type: 'text', text: marker}]}]}}}});
  const source = {scope: space, resource: {tenantId: space.tenantId, type: 'article', resourceId: value.articleId}};
  const publication = publish ? (await send('/article/publication/publish', {token: stationToken, body: {source,
    mode: 'FIXED', items: [{articleId: value.articleId, revisionNo: value.revisionNo}], label: '', allowCopy: false}})).receipt.value : null;
  return {source, publication, value, title};
}

async function main() {
  const station = await login(account.username, account.password);
  const marker = 'joint-published-body-' + randomUUID().slice(0, 8);
  await publicationPolicy(station, scope);
  const first = await createArticle(station, scope, 'First published', marker);
  const second = await createArticle(station, scope, 'Second published', marker);
  const unpublished = await createArticle(station, scope, 'Unpublished', marker, false);
  const withdrawn = await createArticle(station, scope, 'Withdrawn', marker);
  await send('/article/publication/withdraw', {token: station, body: {source: withdrawn.source, id: withdrawn.publication.id,
    expectedVersion: withdrawn.publication.version}});
  const outside = await createSiteAccount();
  const otherScope = (await send('/workspace/initializePersonalWorkspace', {token: outside.token})).value.workspace.scope;
  await publicationPolicy(outside.token, otherScope);
  const other = await createArticle(outside.token, otherScope, 'Other workspace publication', marker);

  if (process.env.ARTE_TEST_CATALOG_MODE === 'joint') {
    const reference = {resourceId: first.value.articleId, version: String(first.value.revisionNo), contentDigest: first.value.contentDigest};
    const report = execFileSync(process.execPath, [resolve(root, 'backend/arte-app/src/test/fixtures/oauth-phase0/inspector.cjs')], {
      encoding: 'utf8', timeout: 65000, env: {...process.env, ARTE_PROBE_ARTE_LOGIN: process.env.ARTE_TEST_CATALOG_LOGIN,
        ARTE_PROBE_INSPECTOR_ARTICLE: JSON.stringify({arguments: {scope, reference}, marker})}});
    console.log(report.trim());
  }

  const metadataUrl = new URL('/.well-known/oauth-protected-resource' + catalog.pathname, origin);
  const anonymous = await rpc('a', null, 'tools/list', {}, catalog.pathname);
  assert.equal(anonymous.status, 401);
  assert.ok(anonymous.headers.get('www-authenticate').includes(metadataUrl.href));
  const metadata = await (await fetch(metadataUrl)).json();
  assert.equal(metadata.resource, catalog.href);
  assert.deepEqual(metadata.scopes_supported, [scopeName]);
  assert.equal((await token({resource: article.href})).json.error, 'invalid_target');
  assert.equal((await token({scope: 'mcp:article:read'})).json.error, 'invalid_scope');
  assert.ok((await token({password: 'invalid-client-secret'})).status >= 400);
  assert.ok((await token({basic: false})).status >= 400);
  sql(`CREATE TRIGGER catalog_fail_issuance BEFORE INSERT ON oauth2_authorization FOR EACH ROW
       SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='isolated signing store failure';`);
  try {
    const failed = await token();
    assert.equal(failed.json.error, 'server_error');
    assert.ok(!failed.json.access_token);
  } finally {
    sql('DROP TRIGGER catalog_fail_issuance;');
  }

  const initial = await issued();
  const principal = claims(initial);
  assert.equal(principal.arte_actor_kind, 'SERVICE');
  assert.equal(principal.client_id, 'arte-catalog-check');
  assert.equal(principal.arte_grant_id, undefined);
  assert.deepEqual([principal.aud].flat(), [catalog.href]);
  assert.equal(principal.arte_workspace_id, scope.workspaceId);
  assert.equal(principal.arte_tenant_id, scope.tenantId);
  assert.ok(operator('status').includes(principal.sub));
  for (const node of ['a', 'b']) {
    const registered = result(await rpc(node, initial, 'tools/list', {}, catalog.pathname), 'catalog tools').tools;
    assert.deepEqual(registered.map(item => item.name), [tool]);
    assert.equal(registered[0].annotations.readOnlyHint, true);
    rejected(await rpc(node, initial, 'tools/call', {name: 'article.v1.read_version', arguments: {}}, catalog.pathname), 'separate tool lists');
    assert.equal((await rpc(node, initial, 'tools/list')).status, 401);
    assert.equal((await rpc(node, initial, 'tools/list', {}, '/arte/mcp')).status, 401);
  }

  const browser = await chromium.launch({executablePath: process.env.ARTE_PROBE_BROWSER
    ?? '/Applications/Google Chrome.app/Contents/MacOS/Google Chrome', args: ['--disable-background-networking',
    '--ignore-certificate-errors-spki-list=' + process.env.ARTE_PROBE_CERT_SPKI]});
  try {
    const context = await browser.newContext({ignoreHTTPSErrors: true});
    await context.route('**/*', route => new URL(route.request().url()).origin === origin.origin ? route.continue() : route.abort());
    const interactive = await issue(await context.newPage(), account, scope);
    assert.equal((await rpc('b', interactive, 'tools/list', {}, catalog.pathname)).status, 401);
    assert.equal((await rpc('b', interactive, 'tools/list')).status, 200);

    const page = result(await list('a', initial, {scope, limit: 1}), 'first catalog page');
    assert.ok(page.nextCursor);
    const next = result(await list('b', initial, {scope, limit: 1, cursor: page.nextCursor}), 'catalog cross-node cursor');
    assert.equal(next.nextCursor, undefined);
    assert.deepEqual(new Set([...page.items, ...next.items].map(row => row.articleId)), new Set([first.value.articleId, second.value.articleId]));
    for (const item of [...page.items, ...next.items]) assert.deepEqual(Object.keys(item).sort(), ['articleId', 'title']);
    for (const id of [unpublished.value.articleId, withdrawn.value.articleId, other.value.articleId]) {
      assert.ok(!JSON.stringify([page, next]).includes(id));
    }
    rejected(await list('a', initial, {scope: otherScope, limit: 20}), 'other workspace denied');
    const where = `tenant_id=${quoted(scope.tenantId)} AND workspace_id=${quoted(scope.workspaceId)}`;
    sql(`UPDATE arte_platform_workspace_policy SET rules=JSON_SET(rules, '$.egressTypes', JSON_ARRAY()) WHERE ${where};`);
    try {
      assert.deepEqual(result(await list('b', initial), 'workspace egress disabled').items, []);
    } finally {
      sql(`UPDATE arte_platform_workspace_policy SET rules=JSON_SET(rules, '$.egressTypes', JSON_ARRAY('article','collection')) WHERE ${where};`);
    }
    job(true);

    operator('disable');
    for (const node of ['b', 'a']) assert.equal((await list(node, initial)).status, 401);
    assert.equal((await token()).json.error, 'unauthorized_client');
    job(false);
    await restartIssuer();
    assert.equal((await token()).json.error, 'unauthorized_client');
    assert.equal((await list('a', initial)).status, 401);
    operator('enable');
    assert.equal((await list('b', initial)).status, 401);
    const afterSubject = await issued();
    assert.equal(claims(afterSubject).sub, principal.sub);
    assert.equal(claims(afterSubject).arte_service_epoch, principal.arte_service_epoch + 1);
    rejected(await list('b', afterSubject, {scope, limit: 1, cursor: page.nextCursor}), 'old generation cursor rejected');

    operator('disable-client');
    for (const node of ['a', 'b']) assert.equal((await list(node, afterSubject)).status, 401);
    assert.equal((await token()).json.error, 'unauthorized_client');
    assert.equal((await rpc('b', interactive, 'tools/list')).status, 200);
    operator('enable-client');
    assert.equal((await list('a', afterSubject)).status, 401);
    const afterClient = await issued();
    assert.equal(claims(afterClient).arte_client_epoch, principal.arte_client_epoch + 1);
    assert.equal((await list('b', afterClient)).status, 200);

    sql('RENAME TABLE arte_oauth_catalog_subject TO arte_oauth_catalog_offline;');
    try {
      assert.equal((await list('b', afterClient)).status, 503);
      assert.equal((await token()).json.error, 'server_error');
      assert.equal((await rpc('a', interactive, 'tools/list')).status, 200);
    } finally {
      sql('RENAME TABLE arte_oauth_catalog_offline TO arte_oauth_catalog_subject;');
    }
    job(true);
    console.log(JSON.stringify({clientCredentials: true, signingRollback: true, serviceIdentity: true, nodes: ['a', 'b'],
      unsupportedAuthDenied: true, audienceIsolation: true, oneWorkspace: true, publicationAndEgress: true,
      crossNodeCursor: true, subjectAndClientRevocation: true, disablePersistsThroughRestart: true,
      authorityUnavailable: 503, scheduledCommand: true}));
  } finally {
    await browser.close();
  }
}

main().catch(error => {
  console.error(error.message.replace(/https?:\/\/[^\s"<>]+/g, '[loopback URL]'));
  const callSite = error.stack?.split('\n').find(line => /at (async )?main/.test(line));
  if (callSite) console.error(callSite.trim());
  process.exitCode = 1;
});
