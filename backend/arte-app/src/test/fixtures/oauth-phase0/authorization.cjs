// Test-only OAuth fixture. It accepts a synthetic consent click and holds codes in memory.
const {createHash, randomBytes, sign} = require('node:crypto');
const {readFileSync} = require('node:fs');
const http = require('node:http');

const origin = new URL(process.env.ARTE_PROBE_ORIGIN);
const callback = new URL(process.env.ARTE_PROBE_CALLBACK);
if (origin.hostname !== '127.0.0.1' || origin.href !== origin.origin + '/' ||
    callback.origin !== 'http://127.0.0.1:' + callback.port || callback.pathname !== '/oauth/callback'
    || callback.search || callback.hash || !callback.port) {
  throw new Error('Loopback origin and Inspector callback are required');
}

const resourceUrl = new URL(process.env.ARTE_PROBE_RESOURCE ?? origin.origin + '/arte/mcp/article');
if (resourceUrl.hostname !== '127.0.0.1' || resourceUrl.pathname !== '/arte/mcp/article'
    || resourceUrl.search || resourceUrl.hash || resourceUrl.username || resourceUrl.password) {
  throw new Error('A canonical loopback MCP resource is required');
}
const resource = resourceUrl.href;
const client = 'arte-inspector-phase0';
const scope = 'mcp:article:read';
const privateKey = readFileSync(process.env.ARTE_PROBE_PRIVATE_KEY);
const consents = new Map();
const codes = new Map();
const base64 = value => Buffer.from(JSON.stringify(value)).toString('base64url');
const nonce = () => randomBytes(24).toString('base64url');

function reply(res, status, payload) {
  res.writeHead(status, {'Content-Type': 'application/json', 'Cache-Control': 'no-store'});
  res.end(JSON.stringify(payload));
}

async function form(req) {
  const chunks = [];
  let bytes = 0;
  for await (const chunk of req) {
    bytes += chunk.length;
    if (bytes > 4096) throw new Error('Form too large');
    chunks.push(chunk);
  }
  return new URLSearchParams(Buffer.concat(chunks).toString());
}

function redirect(res, record, result) {
  const location = new URL(callback);
  for (const [key, value] of Object.entries({...result, state: record.state, iss: origin.origin})) {
    location.searchParams.set(key, value);
  }
  res.writeHead(303, {Location: location.href, 'Cache-Control': 'no-store', 'Referrer-Policy': 'no-referrer'});
  res.end();
}

function authorize(query, res) {
  if (query.get('client_id') !== client || query.get('redirect_uri') !== callback.href
    || query.get('response_type') !== 'code' || query.get('scope') !== scope
    || query.get('resource') !== resource || query.get('code_challenge_method') !== 'S256'
    || !/^[A-Za-z0-9_-]{43}$/.test(query.get('code_challenge') ?? '') || !query.get('state')) {
    reply(res, 400, {error: 'invalid_request'});
    return;
  }
  const id = nonce();
  consents.set(id, {challenge: query.get('code_challenge'), state: query.get('state'), expires: Date.now() + 120_000});
  res.writeHead(200, {'Content-Type': 'text/html; charset=utf-8', 'Cache-Control': 'no-store',
    'Referrer-Policy': 'same-origin', 'Content-Security-Policy': "default-src 'none'; form-action 'self' http://127.0.0.1:*"});
  res.end('<title>Arte OAuth phase 0</title><h1>Synthetic article access</h1>'
    + '<form action="/oauth2/consent" method="post"><input type="hidden" name="consent" value="' + id
    + '"><button name="decision" value="approve">Approve probe</button>'
    + '<button name="decision" value="deny">Deny probe</button></form>');
}

async function consent(req, res) {
  const input = await form(req);
  const id = input.get('consent');
  const record = consents.get(id);
  consents.delete(id);
  if (req.headers.origin !== origin.origin || !record || record.expires <= Date.now()) {
    reply(res, 400, {error: 'invalid_request'});
    return;
  }
  if (input.get('decision') !== 'approve') {
    redirect(res, record, {error: 'access_denied'});
    return;
  }
  const code = nonce();
  codes.set(code, {...record, expires: Date.now() + 60_000});
  redirect(res, record, {code});
}

function token() {
  const issued = Math.floor(Date.now() / 1000);
  const header = base64({alg: 'RS256', kid: 'phase0-run', typ: 'at+jwt'});
  const claims = base64({iss: origin.origin, sub: 'phase0-synthetic', aud: resource, client_id: client,
    scope, iat: issued, exp: issued + 300, jti: nonce(), arte_grant_id: nonce()});
  const value = header + '.' + claims;
  return value + '.' + sign('RSA-SHA256', Buffer.from(value), privateKey).toString('base64url');
}

async function exchange(req, res) {
  const input = await form(req);
  const code = input.get('code');
  const record = codes.get(code);
  const verifier = input.get('code_verifier') ?? '';
  if (input.get('grant_type') !== 'authorization_code' || input.get('client_id') !== client
    || input.get('redirect_uri') !== callback.href || input.get('resource') !== resource
    || !record || record.expires <= Date.now() || !/^[A-Za-z0-9._~-]{43,128}$/.test(verifier)
    || createHash('sha256').update(verifier).digest('base64url') !== record.challenge) {
    reply(res, 400, {error: 'invalid_grant'});
    return;
  }
  codes.delete(code);
  reply(res, 200, {access_token: token(), token_type: 'Bearer', expires_in: 300, scope});
}

const server = http.createServer(async (req, res) => {
  try {
    const url = new URL(req.url, origin);
    if (req.method === 'GET' && url.pathname === '/.well-known/oauth-authorization-server') {
      reply(res, 200, {issuer: origin.origin, authorization_endpoint: origin.origin + '/oauth2/authorize',
        token_endpoint: origin.origin + '/oauth2/token', response_types_supported: ['code'],
        grant_types_supported: ['authorization_code'], token_endpoint_auth_methods_supported: ['none'],
        code_challenge_methods_supported: ['S256'], authorization_response_iss_parameter_supported: true,
        scopes_supported: [scope]});
    } else if (req.method === 'GET' && url.pathname === '/oauth2/authorize') {
      authorize(url.searchParams, res);
    } else if (req.method === 'POST' && url.pathname === '/oauth2/consent') {
      await consent(req, res);
    } else if (req.method === 'POST' && url.pathname === '/oauth2/token') {
      await exchange(req, res);
    } else if (req.method === 'GET' && url.pathname === '/health') {
      reply(res, 200, {ready: true});
    } else {
      reply(res, 404, {error: 'not_found'});
    }
  } catch {
    if (!res.headersSent) reply(res, 400, {error: 'invalid_request'});
    else res.end();
  }
});
server.listen(Number(process.env.ARTE_PROBE_PORT), process.env.ARTE_PROBE_BIND ?? '127.0.0.1');
