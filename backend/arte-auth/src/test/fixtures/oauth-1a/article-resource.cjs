// Development regression for two real Arte resource nodes using the isolated 1A issuer.
const assert = require('node:assert/strict');
const {execFileSync} = require('node:child_process');
const {createHash, createPrivateKey, randomBytes, randomUUID, sign} = require('node:crypto');
const {readFileSync} = require('node:fs');
const {resolve} = require('node:path');
const {login, send, changePassword, createSiteAccount} = require('./site-account.cjs');

const origin = new URL(process.env.ARTE_PROBE_ORIGIN);
const resource = new URL(process.env.ARTE_PROBE_RESOURCE);
const callback = new URL(process.env.ARTE_PROBE_CALLBACK);
const account = JSON.parse(readFileSync(process.env.ARTE_PROBE_ARTE_LOGIN, 'utf8'));
const client = process.env.ARTE_PROBE_CLIENT_ID;
const database = process.env.ARTE_TEST_DB;
const {chromium} = require(resolve(process.env.INSPECTOR_DIR, 'clients/web/node_modules/playwright'));
const scope = {tenantId: account.tenant, workspaceId: account.workspace};
const scopeName = 'mcp:article:read';
const revision = '2026-07-28';
const names = ['article.v1.list_collections', 'article.v1.read_version', 'article.v1.search'];
const metadataUrl = new URL('/.well-known/oauth-protected-resource' + resource.pathname, origin);

assert.equal(origin.protocol, 'https:');
assert.equal(origin.hostname, '127.0.0.1');
assert.equal(resource.origin, origin.origin);
assert.equal(callback.hostname, '127.0.0.1');
assert.match(database, /^arte-oauth-1a-[a-z0-9]+-db$/);

function sql(input) {
  return execFileSync('docker', ['exec', '-i', database, 'sh', '-c',
    'MYSQL_PWD="$MYSQL_ROOT_PASSWORD" exec mysql -N -B -uroot "$MYSQL_DATABASE"'],
  {input: input + '\n', encoding: 'utf8', timeout: 12000}).trim();
}

function quoted(value) {
  assert.match(value, /^[A-Za-z0-9_=-]+$/);
  return "'" + value + "'";
}

async function rpc(node, token, method, params = {}, path = resource.pathname) {
  const headers = {'X-Arte-Probe-Target': node, Accept: 'application/json, text/event-stream',
    'Content-Type': 'application/json', 'MCP-Protocol-Version': revision, 'Mcp-Method': method};
  if (token) headers.Authorization = 'Bearer ' + token;
  if (method === 'tools/call') headers['Mcp-Name'] = params.name;
  const id = randomUUID();
  const body = JSON.stringify({jsonrpc: '2.0', id, method, params: {...params, _meta: {
    'io.modelcontextprotocol/protocolVersion': revision,
    'io.modelcontextprotocol/clientInfo': {name: 'arte-1b-regression', version: '1'},
    'io.modelcontextprotocol/clientCapabilities': {}}}});
  const response = await fetch(new URL(path, origin), {method: 'POST', headers, body, signal: AbortSignal.timeout(15000)});
  const text = await response.text();
  assert.equal(response.headers.get('mcp-session-id'), null);
  let json;
  if (response.headers.get('content-type')?.startsWith('application/json')) {
    json = JSON.parse(text);
  } else if (text.includes('data:')) {
    for (const event of text.split(/\r?\n\r?\n/)) {
      const data = event.split(/\r?\n/).filter(line => line.startsWith('data:')).map(line => line.slice(5).trimStart()).join('\n');
      if (data) {
        const frame = JSON.parse(data);
        if (frame.id === id) json = frame;
      }
    }
  }
  return {status: response.status, headers: response.headers, json, text};
}

function result(response, label) {
  assert.equal(response.status, 200, label + ' HTTP status');
  assert.ok(response.json?.result && !response.json.result.isError, label + ' result ('
    + (response.json?.error?.code ?? response.json?.result?.content?.[0]?.text ?? 'missing response') + ')');
  return response.json.result.structuredContent ?? response.json.result;
}

function rejected(response, label) {
  assert.ok(response.status >= 400 || response.json?.error || response.json?.result?.isError, label);
}

function call(node, token, name, args) {
  return rpc(node, token, 'tools/call', {name, arguments: args});
}

async function issue(page, user = account, authorizedScope = scope, target = {client, resource, scopeName}) {
  const verifier = randomBytes(40).toString('base64url');
  const state = randomBytes(18).toString('base64url');
  const request = new URL('/oauth2/authorize', origin);
  request.search = new URLSearchParams({response_type: 'code', client_id: target.client, redirect_uri: callback.href,
    resource: target.resource.href, scope: target.scopeName, state, code_challenge_method: 'S256',
    code_challenge: createHash('sha256').update(verifier).digest('base64url')});
  await page.goto(request.href);
  if (new URL(page.url()).pathname === '/oauth2/login') {
    await page.getByLabel('账号').fill(user.username);
    await page.getByLabel('密码').fill(user.password);
    await page.getByRole('button', {name: '登录'}).click();
  }
  await page.waitForURL(url => url.pathname === '/oauth2/consent');
  const csrf = await page.locator('input[name="_csrf"]').getAttribute('value');
  const consent = await page.request.post(new URL('/oauth2/authorize', origin).href, {maxRedirects: 0,
    form: {_csrf: csrf, client_id: target.client, state: new URL(page.url()).searchParams.get('state'), scope: target.scopeName, workspace: authorizedScope.workspaceId}});
  assert.equal(consent.status(), 303);
  const returned = new URL(consent.headers().location);
  assert.equal(returned.origin + returned.pathname, callback.href);
  assert.equal(returned.searchParams.get('state'), state);
  assert.equal(returned.searchParams.get('iss'), origin.origin);
  const token = await fetch(new URL('/oauth2/token', origin), {method: 'POST', body: new URLSearchParams({
    grant_type: 'authorization_code', client_id: target.client, code: returned.searchParams.get('code'),
    code_verifier: verifier, resource: target.resource.href, redirect_uri: callback.href}), signal: AbortSignal.timeout(10000)});
  assert.equal(token.status, 200);
  const json = await token.json();
  assert.ok(json.access_token);
  return json.access_token;
}

function jwtBody(token) {
  return JSON.parse(Buffer.from(token.split('.')[1], 'base64url'));
}

function signedFixture(token, overrides) {
  const [header] = token.split('.');
  const body = Buffer.from(JSON.stringify({...jwtBody(token), ...overrides})).toString('base64url');
  const input = header + '.' + body;
  const {keys} = JSON.parse(readFileSync(process.env.ARTE_TEST_SIGNING_JWK, 'utf8'));
  return input + '.' + sign('RSA-SHA256', Buffer.from(input), createPrivateKey({key: keys[0], format: 'jwk'})).toString('base64url');
}

async function main() {
  const station = await login(account.username, account.password);
  const tag = randomUUID().slice(0, 8);
  const title = 'OAuth article ' + tag;
  const description = 'unpublished collection detail ' + tag;
  async function createArticle(name) {
    const {value} = await send('/article/articles/create', {token: station, body: {scope, title: name,
      document: {schemaVersion: 'article-tiptap-v1', json: {type: 'doc', content: [{type: 'paragraph', attrs: {nodeId: 'p1'},
        content: [{type: 'text', text: 'Body ' + name}]}]}}}});
    return {resourceId: value.articleId, version: String(value.revisionNo), contentDigest: value.contentDigest};
  }
  const reference = await createArticle(title);
  await createArticle(title + ' second');
  for (const suffix of [' A', ' B']) {
    await send('/article/collections/create', {token: station, body: {scope, name: 'OAuth collection' + suffix, description}});
  }
  const reader = await createSiteAccount();
  const member = await send('/workspace/findInvitationTarget', {token: station,
    body: {tenantId: scope.tenantId, scope, account: reader.username}});
  const workspace = await send('/workspace/getWorkspace', {token: station, body: {scope}});
  const invitation = (await send('/workspace/inviteWorkspaceMember', {token: station,
    body: {scope, expectedWorkspaceVersion: workspace.version, targetSubjectId: member.subjectId, role: 2}})).value;
  const accepted = (await send('/workspace/acceptWorkspaceInvitation', {token: reader.token,
    body: {invitationId: invitation.invitationId, expectedInvitationVersion: invitation.version}})).value.member;
  const target = {scope, resourceType: 'article', resourceId: reference.resourceId};
  const access = await send('/resource/access/getResourceAccess', {token: station, body: {target}});
  await send('/resource/access/grantResourceAccess', {token: station, body: {target,
    expectedAclVersion: access.aclVersion, recipient: {kind: 'SUBJECT', subjectId: member.subjectId}, actions: ['article:read']}});

  const browser = await chromium.launch({executablePath: process.env.ARTE_PROBE_BROWSER
    ?? '/Applications/Google Chrome.app/Contents/MacOS/Google Chrome', args: ['--disable-background-networking',
    '--ignore-certificate-errors-spki-list=' + process.env.ARTE_PROBE_CERT_SPKI]});
  try {
    const context = await browser.newContext({ignoreHTTPSErrors: true});
    await context.route('**/*', route => new URL(route.request().url()).origin === origin.origin ? route.continue() : route.abort());
    const page = await context.newPage();
    const anonymous = await rpc('a', null, 'tools/list');
    assert.equal(anonymous.status, 401);
    assert.ok(anonymous.headers.get('www-authenticate').includes('resource_metadata="' + metadataUrl.href + '"'));
    const metadata = await (await fetch(metadataUrl)).json();
    assert.equal(metadata.resource, resource.href);
    assert.deepEqual(metadata.authorization_servers, [origin.origin]);
    assert.equal((await rpc('b', station, 'tools/list')).status, 401);
    assert.equal((await rpc('a', station, 'tools/list', {}, resource.pathname + '/neighbor')).status, 404);

    const token = await issue(page);
    const another = await issue(page);
    const readerContext = await browser.newContext({ignoreHTTPSErrors: true});
    const readerToken = await issue(await readerContext.newPage(), reader);
    await readerContext.close();
    const firstGrant = jwtBody(token).arte_grant_id;
    const discovery = result(await rpc('a', token, 'server/discover'), 'OAuth discover');
    assert.deepEqual(discovery.supportedVersions, [revision]);
    for (const node of ['a', 'b']) {
      const tools = result(await rpc(node, token, 'tools/list'), 'OAuth list').tools;
      assert.deepEqual(tools.map(item => item.name).sort(), names);
      assert.ok(tools.every(tool => tool.annotations?.readOnlyHint && tool.outputSchema));
      rejected(await call(node, token, 'article.v1.prepare_edit', {}), 'hidden write preview');
      assert.equal((await rpc(node, token, 'tools/list', {}, '/arte/mcp')).status, 401);
      const legacy = result(await rpc(node, station, 'tools/list', {}, '/arte/mcp'), 'station list').tools;
      assert.deepEqual(legacy.map(item => item.name).sort(), [...names, 'article.v1.prepare_edit'].sort());
    }
    for (const overrides of [{aud: [origin.origin + '/other']}, {iss: origin.origin + '/other'},
      {exp: Math.floor(Date.now() / 1000) - 60}]) {
      assert.equal((await rpc('b', signedFixture(token, overrides), 'tools/list')).status, 401);
    }
    sql(`UPDATE arte_oauth_grant SET granted_scope='mcp:other' WHERE grant_id=${quoted(firstGrant)};`);
    try {
      const insufficient = await rpc('a', signedFixture(token, {scope: 'mcp:other'}), 'tools/list');
      assert.equal(insufficient.status, 403);
      assert.match(insufficient.headers.get('www-authenticate'), /insufficient_scope/);
    } finally {
      sql(`UPDATE arte_oauth_grant SET granted_scope='${scopeName}' WHERE grant_id=${quoted(firstGrant)};`);
    }

    const query = {scope, keyword: title, limit: 1};
    const search = result(await call('a', token, names[2], query), 'search');
    assert.equal(search.items.length, 1);
    assert.ok(search.nextCursor);
    const second = result(await call('b', token, names[2], {...query, cursor: search.nextCursor}), 'cross-node cursor');
    assert.equal(second.items.length, 1);
    assert.notEqual(second.items[0].reference.resourceId, search.items[0].reference.resourceId);
    assert.equal(second.nextCursor ?? null, null);
    rejected(await call('b', another, names[2], {...query, cursor: search.nextCursor}), 'cursor is grant-bound');
    rejected(await call('b', token, names[2], {...query, scope: {...scope, workspaceId: randomUUID()}}), 'workspace boundary');
    const read = result(await call('b', token, names[1], {scope, reference}), 'fixed version');
    assert.equal(read.text, 'Body ' + title);
    const selection = result(await call('a', token, names[1], {scope, reference: {...reference, rangeRef: 'p1:0:4'}}), 'node selection');
    assert.equal(selection.text, 'Body');
    rejected(await call('a', token, names[1], {scope, reference: {...reference, contentDigest: '0'.repeat(64)}}), 'wrong digest');
    const collections = result(await call('a', token, names[0], {scope, limit: 1}), 'collection page');
    assert.ok(collections.nextCursor);
    assert.equal(collections.items.length, 1);
    assert.deepEqual(Object.keys(collections.items[0]).sort(), ['id', 'name']);
    assert.ok(!JSON.stringify(collections).includes(description));
    const lastCollection = result(await call('b', token, names[0], {scope, limit: 1, cursor: collections.nextCursor}), 'collection cursor');
    assert.notEqual(lastCollection.items[0].id, collections.items[0].id);
    assert.equal(lastCollection.nextCursor ?? null, null);

    const stationReader = await rpc('a', reader.token, 'tools/call', {name: names[1], arguments: {scope,
      reference: {resourceType: 'article', ...reference}}}, '/arte/mcp');
    assert.ok(JSON.stringify(result(stationReader, 'member may read shared article at site')).includes(title));
    rejected(await call('b', readerToken, names[1], {scope, reference}), 'article:read alone does not grant egress');
    const readerPage = result(await call('a', readerToken, names[2], query), 'member search no authorized egress');
    assert.deepEqual(readerPage.items, []);
    assert.equal(readerPage.nextCursor ?? null, null);
    const beforeRemoval = await send('/workspace/getWorkspace', {token: station, body: {scope}});
    await send('/workspace/removeWorkspaceMember', {token: station, body: {scope, memberId: accepted.memberId,
      expectedMemberVersion: accepted.version, expectedWorkspaceVersion: beforeRemoval.version}});
    assert.equal((await rpc('b', readerToken, 'tools/list')).status, 401);
    assert.equal((await rpc('a', readerToken, 'tools/list')).status, 401);

    const where = `tenant_id=${quoted(scope.tenantId)} AND workspace_id=${quoted(scope.workspaceId)}`;
    sql(`UPDATE arte_platform_workspace_policy SET rules=JSON_SET(rules, '$.egressTypes', JSON_ARRAY()) WHERE ${where};`);
    try {
      const deniedSearch = result(await call('b', token, names[2], query), 'filtered search');
      assert.deepEqual(deniedSearch.items, []);
      assert.equal(deniedSearch.nextCursor ?? null, null);
      rejected(await call('a', token, names[1], {scope, reference}), 'egress policy read denial');
      const deniedCollections = result(await call('b', token, names[0], {scope, limit: 1}), 'filtered collections');
      assert.deepEqual(deniedCollections.items, []);
      assert.equal(deniedCollections.nextCursor ?? null, null);
      const siteRead = await rpc('a', station, 'tools/call', {name: names[1], arguments: {scope,
        reference: {resourceType: 'article', ...reference}}}, '/arte/mcp');
      assert.ok(JSON.stringify(result(siteRead, 'station still reads')).includes(title));
    } finally {
      sql(`UPDATE arte_platform_workspace_policy SET rules=JSON_SET(rules, '$.egressTypes', JSON_ARRAY('article','collection')) WHERE ${where};`);
    }

    const grants = new URL('/oauth2/grants', origin);
    await page.goto(grants.href);
    const csrf = await page.locator('input[name="_csrf"]').first().getAttribute('value');
    const revoked = await page.request.post(new URL('/oauth2/grants/revoke', origin).href, {maxRedirects: 0,
      form: {_csrf: csrf, grant: firstGrant}});
    assert.equal(revoked.status(), 303);
    for (const node of ['b', 'a']) {
      assert.equal((await rpc(node, token, 'tools/list')).status, 401);
      assert.equal((await call(node, token, names[1], {scope, reference})).status, 401);
      assert.ok(result(await call(node, another, names[1], {scope, reference}), 'independent grant').text.includes(title));
    }
    sql('RENAME TABLE arte_oauth_grant TO arte_oauth_grant_offline;');
    try {
      assert.equal((await call('b', another, names[1], {scope, reference})).status, 503);
      assert.equal((await rpc('b', station, 'tools/list', {}, '/arte/mcp')).status, 200);
    } finally {
      sql('RENAME TABLE arte_oauth_grant_offline TO arte_oauth_grant;');
    }
    assert.equal((await rpc('b', another, 'tools/list')).status, 200);
    await changePassword(account);
    assert.equal((await call('a', another, names[1], {scope, reference})).status, 401);
    assert.equal((await call('b', another, names[1], {scope, reference})).status, 401);

    console.log(JSON.stringify({realIssuer: true, resourceNodes: ['a', 'b'], revision, threeReadOnlyTools: true,
      endpointIsolation: true, crossNodeGrantBoundCursor: true, fixedRevisionAndSelection: true, collectionFieldPolicy: true,
      articleAndCollectionEgress: true, invalidIssuerAndAudience: true, scopeDenied: 403,
      aclEgressRequired: true, membershipRevokedOnBothNodes: true, revokedOnBothNodes: true,
      independentGrantSurvived: true, authorityUnavailable: 503, sitePasswordRevoked: true}));
  } finally {
    await browser.close();
  }
}

module.exports = {issue, call, rpc, result, rejected, sql, jwtBody, signedFixture};

if (require.main === module) main().catch(error => {
  console.error(error.message.replace(/https?:\/\/[^\s"<>]+/g, '[loopback URL]'));
  const callSite = error.stack?.split('\n').find(line => /at (async )?main/.test(line));
  if (callSite) console.error(callSite.trim());
  process.exitCode = 1;
});
