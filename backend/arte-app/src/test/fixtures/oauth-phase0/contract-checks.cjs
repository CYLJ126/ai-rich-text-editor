// Exercises grant exchange invariants against the synthetic phase-0 issuer.
const assert = require('node:assert/strict');
const {createHash} = require('node:crypto');
const origin = new URL(process.env.ARTE_PROBE_ORIGIN);
const callback = new URL(process.env.ARTE_PROBE_CALLBACK);
const resource = new URL(process.env.ARTE_PROBE_RESOURCE);
assert.ok([origin, callback, resource].every(url => url.hostname === '127.0.0.1'));
const client = 'arte-inspector-phase0';
const scope = 'mcp:article:read';
const verifier = 'A'.repeat(43);
const state = 'phase0-contract-test';
const parameters = {client_id: client, redirect_uri: callback.href, response_type: 'code', resource: resource.href,
  scope, code_challenge_method: 'S256', code_challenge: createHash('sha256').update(verifier).digest('base64url'), state};

function request(path, options) {
  return fetch(new URL(path, origin), {...options, redirect: 'manual', signal: AbortSignal.timeout(5000)});
}

function authorize(changes = {}) {
  return request('/oauth2/authorize?' + new URLSearchParams({...parameters, ...changes}));
}

function form(path, fields) {
  return request(path, {method: 'POST', headers: {Origin: origin.origin}, body: new URLSearchParams(fields)});
}

async function decide(decision) {
  const page = await authorize();
  assert.equal(page.status, 200);
  const html = await page.text();
  const consent = html.match(/name="consent" value="([A-Za-z0-9_-]+)"/)?.[1];
  assert.ok(consent);
  const response = await form('/oauth2/consent', {consent, decision});
  assert.equal(response.status, 303);
  const redirect = new URL(response.headers.get('location'));
  assert.equal(redirect.origin + redirect.pathname, callback.href);
  assert.equal(redirect.searchParams.get('state'), state);
  assert.equal(redirect.searchParams.get('iss'), origin.origin);
  return redirect.searchParams;
}

function exchange(code, changes = {}) {
  return form('/oauth2/token', {grant_type: 'authorization_code', client_id: client,
    redirect_uri: callback.href, resource: resource.href, code, code_verifier: verifier, ...changes});
}

async function main() {
  assert.equal((await authorize({redirect_uri: callback.href + '-wrong'})).status, 400);
  assert.equal((await authorize({code_challenge_method: 'plain'})).status, 400);
  assert.equal((await authorize({resource: origin.origin + '/arte/mcp'})).status, 400);
  const denied = await decide('deny');
  assert.equal(denied.get('error'), 'access_denied');
  assert.equal(denied.has('code'), false);
  const code = (await decide('approve')).get('code');
  assert.ok(code);
  assert.equal((await exchange(code, {code_verifier: 'B'.repeat(43)})).status, 400);
  assert.equal((await exchange(code, {redirect_uri: callback.href + '-wrong'})).status, 400);
  assert.equal((await exchange(code, {resource: origin.origin + '/arte/mcp'})).status, 400);

  const concurrent = await Promise.all([exchange(code), exchange(code)]);
  assert.deepEqual(concurrent.map(response => response.status).sort(), [200, 400]);
  assert.equal((await exchange(code)).status, 400);
  const issued = await concurrent.find(response => response.status === 200).json();
  assert.equal(issued.expires_in, 300);
  assert.equal(issued.scope, scope);
  assert.ok(issued.access_token);
  assert.equal(Object.hasOwn(issued, 'refresh_token'), false);
  console.log(JSON.stringify({exchangeFixture: true, wrongCallback: 400, wrongPkce: 400, wrongResource: 400,
    deniedConsent: 'access_denied', concurrentRedemption: [200, 400], replay: 400, refreshToken: false}));
}

main().catch(error => {
  console.error(error.message);
  process.exitCode = 1;
});
