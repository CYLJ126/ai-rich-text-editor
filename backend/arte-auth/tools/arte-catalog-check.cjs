// One bounded run. Invoke periodically from the authorized job runner.
const {readFile, stat} = require('node:fs/promises');
const {randomUUID} = require('node:crypto');

const client = 'arte-catalog-check';
const scopeName = 'mcp:article-catalog:read';
const tool = 'article_catalog.v1.list';
const protocol = '2026-07-28';
const maxBytes = 512 * 1024;
const maxPages = 10;

async function json(url, options, deadline) {
  const response = await fetch(url, {...options, redirect: 'error', signal: AbortSignal.any([deadline, AbortSignal.timeout(15000)])});
  if (!response.ok || !response.headers.get('content-type')?.startsWith('application/json')) {
    await response.body?.cancel();
    throw new Error('Unexpected endpoint response');
  }
  const reader = response.body.getReader();
  const chunks = [];
  let length = 0;
  try {
    for (;;) {
      const {value, done} = await reader.read();
      if (done) break;
      length += value.byteLength;
      if (length > maxBytes) throw new Error('Response exceeded budget');
      chunks.push(value);
    }
    return JSON.parse(Buffer.concat(chunks).toString('utf8'));
  } finally {
    await reader.cancel();
  }
}

function identifier(value) {
  return typeof value === 'string' && value.length > 0 && value.length <= 256 && value === value.trim();
}

async function run() {
  const issuer = new URL(process.env.ARTE_CATALOG_ISSUER);
  const scope = {tenantId: process.env.ARTE_CATALOG_TENANT_ID, workspaceId: process.env.ARTE_CATALOG_WORKSPACE_ID};
  if (issuer.protocol !== 'https:' || issuer.username || issuer.password || issuer.pathname !== '/'
      || issuer.search || issuer.hash || !identifier(scope.tenantId) || !identifier(scope.workspaceId)) {
    throw new Error('Invalid catalog settings');
  }
  const file = process.env.ARTE_CATALOG_CLIENT_SECRET_FILE;
  const fileInfo = await stat(file);
  if (!fileInfo.isFile() || fileInfo.size > 256) throw new Error('Invalid secret file');
  const secret = (await readFile(file, 'utf8')).trim();
  if (!/^[A-Za-z0-9_-]{32,64}$/.test(secret)) throw new Error('Invalid client secret');
  const deadline = AbortSignal.timeout(45000);
  const resource = new URL('/arte/mcp/article-catalog', issuer);
  const token = await json(new URL('/oauth2/token', issuer), {method: 'POST',
    headers: {Authorization: 'Basic ' + Buffer.from(client + ':' + secret).toString('base64')},
    body: new URLSearchParams({grant_type: 'client_credentials', resource: resource.href, scope: scopeName})}, deadline);
  if (typeof token.access_token !== 'string' || token.access_token.length > 8192
      || token.token_type?.toLowerCase() !== 'bearer' || token.scope !== scopeName || token.refresh_token) {
    throw new Error('Invalid catalog token response');
  }
  const cursors = new Set();
  let cursor;
  for (let page = 0; page < maxPages; page++) {
    const id = randomUUID();
    const reply = await json(resource, {method: 'POST', headers: {
      'Content-Type': 'application/json', Accept: 'application/json, text/event-stream', Authorization: 'Bearer ' + token.access_token,
      'MCP-Protocol-Version': protocol, 'Mcp-Method': 'tools/call', 'Mcp-Name': tool},
    body: JSON.stringify({jsonrpc: '2.0', id, method: 'tools/call', params: {name: tool,
      arguments: {scope, limit: 20, cursor}, _meta: {'io.modelcontextprotocol/protocolVersion': protocol,
        'io.modelcontextprotocol/clientInfo': {name: client, version: '1'}, 'io.modelcontextprotocol/clientCapabilities': {}}}})}, deadline);
    const result = reply.result?.structuredContent;
    if (reply.id !== id || reply.jsonrpc !== '2.0' || reply.error || reply.result?.isError || !Array.isArray(result?.items)
        || result.items.length > 20 || !result.items.every(item => identifier(item?.articleId) && typeof item.title === 'string'
          && Object.keys(item).length === 2)) {
      throw new Error('Invalid catalog page');
    }
    cursor = result.nextCursor;
    if (cursor === undefined) return;
    if (typeof cursor !== 'string' || cursor.length === 0 || cursor.length > 4096 || cursors.has(cursor)) {
      throw new Error('Invalid catalog cursor');
    }
    cursors.add(cursor);
  }
  throw new Error('Incomplete catalog within page budget');
}

const started = performance.now();
run().then(() => {
  console.log(JSON.stringify({status: 'ok', elapsedMs: Math.round(performance.now() - started)}));
}).catch(() => {
  console.error(JSON.stringify({status: 'failed', elapsedMs: Math.round(performance.now() - started)}));
  process.exitCode = 1;
});
