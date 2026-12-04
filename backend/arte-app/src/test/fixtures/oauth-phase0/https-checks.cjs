// Confirms proxy routing with synthetic JWTs signed by this probe run.
const assert = require('node:assert/strict');
const {sign} = require('node:crypto');
const {readFileSync} = require('node:fs');

const resource = new URL(process.env.ARTE_PROBE_RESOURCE);
const origin = new URL(process.env.ARTE_PROBE_ORIGIN);
assert.equal(origin.protocol, 'https:');
assert.equal(origin.hostname, '127.0.0.1');
assert.equal(resource.origin, origin.origin);
const key = readFileSync(process.env.ARTE_PROBE_PRIVATE_KEY);
const scope = 'mcp:article:read';
const metadataUrl = origin.origin + '/.well-known/oauth-protected-resource' + resource.pathname;
const encode = item => Buffer.from(JSON.stringify(item)).toString('base64url');
const now = Math.floor(Date.now() / 1000);

function token(changes = {}) {
  const claims = {iss: origin.origin, aud: resource.href, sub: 'phase0-synthetic', exp: now + 300,
    iat: now, scope, client_id: 'arte-inspector-phase0', jti: 'phase0-route-test', arte_grant_id: 'phase0-test-grant', ...changes};
  const data = encode({alg: 'RS256', typ: 'at+jwt', kid: 'phase0-run'}) + '.' + encode(claims);
  return data + '.' + sign('RSA-SHA256', Buffer.from(data), key).toString('base64url');
}

function request(url, options = {}) {
  return fetch(url, {...options, redirect: 'manual', signal: AbortSignal.timeout(5000)});
}

function rpc(method, {accessToken, session, node, params, notification = false} = {}) {
  return request(resource, {method: 'POST', headers: {'Content-Type': 'application/json',
    Accept: 'application/json, text/event-stream',
    ...(accessToken ? {Authorization: 'Bearer ' + accessToken} : {}),
    ...(session ? {'Mcp-Session-Id': session, 'MCP-Protocol-Version': '2025-11-25'} : {}),
    ...(node ? {'X-Arte-Probe-Target': node} : {})},
  body: JSON.stringify({jsonrpc: '2.0', method, params, ...(notification ? {} : {id: 1})})});
}

async function result(response) {
  assert.equal(response.status, 200);
  if (response.headers.get('content-type')?.startsWith('application/json')) return response.json();
  const stream = await response.text();
  const event = stream.split(/\r?\n\r?\n/).find(item => item.includes('data:'));
  assert.ok(event, 'expected MCP SSE data');
  return JSON.parse(event.split(/\r?\n/).filter(line => line.startsWith('data:'))
    .map(line => line.slice(5).trimStart()).join('\n'));
}

async function main() {
  const accessToken = token();
  if (process.argv[2] === 'closed') {
    assert.equal((await rpc('tools/list', {accessToken})).status, 404);
    assert.equal((await request(metadataUrl)).status, 404);
    console.log('Disabled OAuth route and discovery: 404 with probe token');
    return;
  }
  const challenge = await rpc('tools/list');
  assert.equal(challenge.status, 401);
  assert.ok(challenge.headers.get('www-authenticate')?.includes('resource_metadata="' + metadataUrl + '"'));
  const metadata = await request(metadataUrl);
  assert.equal(metadata.status, 200);
  assert.deepEqual(await metadata.json(), {resource: resource.href, authorization_servers: [origin.origin], scopes_supported: [scope]});
  const directory = await request(origin.origin + '/.well-known/oauth-authorization-server');
  assert.equal(directory.status, 200);
  const discovery = await directory.json();
  assert.equal(discovery.issuer, origin.origin);
  assert.equal(discovery.authorization_endpoint, origin.origin + '/oauth2/authorize');
  assert.equal(discovery.token_endpoint, origin.origin + '/oauth2/token');

  for (const invalid of ['station-fixture', token({iss: 'https://issuer.invalid'}),
    token({aud: origin.origin + '/arte/mcp'}), token({exp: now - 1})]) {
    assert.equal((await rpc('tools/list', {accessToken: invalid})).status, 401);
  }
  const insufficient = await rpc('tools/list', {accessToken: token({scope: 'fixture:other'})});
  assert.equal(insufficient.status, 403);
  assert.match(insufficient.headers.get('www-authenticate'), /insufficient_scope/);
  for (const path of ['/arte/mcp', '/arte/mcp/article/extra']) {
    assert.equal((await request(origin.origin + path, {headers: {Authorization: 'Bearer ' + accessToken}})).status, 404);
  }

  const parameters = {protocolVersion: '2025-11-25', capabilities: {}, clientInfo: {name: 'phase0-route-test', version: '1'}};
  const initialization = await rpc('initialize', {accessToken, params: parameters});
  const session = initialization.headers.get('mcp-session-id');
  assert.ok(session);
  assert.equal((await result(initialization)).result.protocolVersion, '2025-11-25');
  assert.equal((await rpc('notifications/initialized', {accessToken, session, notification: true})).status, 202);
  const listed = await result(await rpc('tools/list', {accessToken, session}));
  assert.deepEqual(listed.result.tools.map(item => item.name), ['probe.status']);
  const hidden = await result(await rpc('tools/call', {accessToken, session, params: {name: 'probe.internal', arguments: {}}}));
  assert.ok(hidden.error || hidden.result?.isError, 'absent tool must be rejected on direct call');
  assert.equal((await rpc('tools/list', {session})).status, 401);
  const crossNode = await rpc('tools/list', {accessToken, session, node: 'b'});
  assert.equal(crossNode.status, 404);
  const nodeB = await result(await rpc('initialize', {accessToken, node: 'b', params: parameters}));
  assert.equal(nodeB.result.protocolVersion, '2025-11-25');
  console.log(JSON.stringify({https: true, canonicalResource: true, issuer: true, invalidToken: 401,
    insufficientScope: 403, neighboringRoutes: 404, hiddenToolRejected: true, reusedSessionWithoutToken: 401,
    sessionOnOtherNode: crossNode.status, newSessionOnOtherNode: true}));
}

main().catch(error => {
  console.error(error.message);
  process.exitCode = 1;
});
