// Drives the installed Inspector CLI and its real loopback callback using an isolated browser.
const assert = require('node:assert/strict');
const {spawn} = require('node:child_process');
const {mkdirSync, writeFileSync} = require('node:fs');
const {join, resolve} = require('node:path');

const checkout = resolve(process.env.INSPECTOR_DIR);
const runtime = resolve(process.env.ARTE_PROBE_CLIENT_DIR);
const resource = new URL(process.env.ARTE_PROBE_RESOURCE);
const issuer = new URL(process.env.ARTE_PROBE_ORIGIN);
const callback = new URL(process.env.ARTE_PROBE_CALLBACK);
assert.ok([resource, issuer, callback].every(url => url.hostname === '127.0.0.1'));
const {chromium} = require(join(checkout, 'clients/web/node_modules/playwright'));
const launcher = join(checkout, 'clients/launcher/build/index.js');
const scope = process.env.ARTE_PROBE_SCOPE ?? 'mcp:article:read';
const clientId = process.env.ARTE_PROBE_CLIENT_ID ?? 'arte-inspector-phase0';
const loginFixture = process.env.ARTE_PROBE_ARTE_LOGIN;
const articleCall = process.env.ARTE_PROBE_INSPECTOR_ARTICLE ? JSON.parse(process.env.ARTE_PROBE_INSPECTOR_ARTICLE) : null;
const textCall = process.env.ARTE_PROBE_INSPECTOR_TEXT ? JSON.parse(process.env.ARTE_PROBE_INSPECTOR_TEXT) : null;
const authCache = join(runtime, 'oauth.json');
const clientConfig = join(runtime, 'client.json');
mkdirSync(runtime, {mode: 0o700, recursive: true});
writeFileSync(clientConfig, '{}', {mode: 0o600, flag: 'wx'});

const environment = {...process.env, NO_COLOR: '1', MCP_AUTO_OPEN_ENABLED: 'false',
  MCP_STORAGE_DIR: runtime, MCP_INSPECTOR_OAUTH_STATE_PATH: authCache, MCP_CLIENT_CONFIG_PATH: clientConfig,
  MCP_INSPECTOR_SECRET_STORE: 'file', MCP_INSPECTOR_SECRET_FILE: join(runtime, 'secrets.json')};
delete environment.NODE_TLS_REJECT_UNAUTHORIZED;

function credentials(url) {
  assert.equal(url.origin, issuer.origin);
  assert.equal(url.pathname, '/oauth2/authorize');
  assert.equal(url.searchParams.get('client_id'), clientId);
  assert.equal(url.searchParams.get('redirect_uri'), callback.href);
  assert.equal(url.searchParams.get('resource'), resource.href);
  assert.equal(url.searchParams.get('scope'), scope);
  assert.equal(url.searchParams.get('code_challenge_method'), 'S256');
  assert.ok(url.searchParams.get('state'));
}

async function approve(url) {
  credentials(url);
  const args = ['--disable-background-networking'];
  if (process.env.ARTE_PROBE_CERT_SPKI) {
    args.push('--ignore-certificate-errors-spki-list=' + process.env.ARTE_PROBE_CERT_SPKI);
  }
  const browser = await chromium.launch({executablePath: process.env.ARTE_PROBE_BROWSER
    ?? '/Applications/Google Chrome.app/Contents/MacOS/Google Chrome', args, timeout: 15000});
  try {
    const context = await browser.newContext();
    await context.route('**/*', route => {
      const target = new URL(route.request().url());
      return target.origin === issuer.origin || target.origin === callback.origin ? route.continue() : route.abort();
    });
    const page = await context.newPage();
    await page.goto(url.href, {timeout: 10000});
    let consentPost = '/oauth2/consent';
    let button = 'Approve probe';
    if (loginFixture) {
      const {readFileSync} = require('node:fs');
      const {username, password, workspace} = JSON.parse(readFileSync(loginFixture, 'utf8'));
      assert.equal(new URL(page.url()).pathname, '/oauth2/login');
      await page.getByLabel('账号').fill(username);
      await page.getByLabel('密码').fill(password);
      await page.getByRole('button', {name: '登录'}).click();
      await page.waitForURL(value => value.pathname === '/oauth2/consent', {timeout: 10000});
      await page.getByLabel('工作空间').selectOption(workspace);
      consentPost = '/oauth2/authorize';
      button = '同意授权';
    }
    const outcome = page.waitForResponse(response => new URL(response.url()).pathname === consentPost
      && response.request().method() === 'POST', {timeout: 10000});
    await page.getByRole('button', {name: button}).click();
    assert.equal((await outcome).status(), 303, 'consent must redirect');
    await page.waitForURL(value => value.origin === callback.origin && value.pathname === callback.pathname, {timeout: 10000});
    const returned = new URL(page.url());
    assert.equal(returned.searchParams.get('state'), url.searchParams.get('state'));
    assert.equal(returned.searchParams.get('iss'), issuer.origin);
    assert.ok(returned.searchParams.get('code'));
  } finally {
    await browser.close();
  }
}

function runInspector(method, interactive) {
  return new Promise((resolve, reject) => {
    const options = [launcher, '--cli', '--server-url', resource.href, '--transport', 'http', '--protocol-era', 'modern',
      '--client-id', clientId, '--callback-url', callback.href, '--method', method, '--format', 'json'];
    if (!interactive) {
      const tool = textCall ? 'text.countCodePoints' : articleCall ? 'article.v1.read_version' : 'probe.status';
      options.push('--stored-auth-only', '--tool-name', tool);
      if (textCall || articleCall) options.push('--tool-args-json', JSON.stringify((textCall ?? articleCall).arguments));
    }
    const command = interactive ? 'python3' : process.execPath;
    const args = interactive ? [join(__dirname, 'inspector-tty.py'), process.execPath, ...options] : options;
    const child = spawn(command, args, {env: environment, stdio: ['pipe', 'pipe', 'pipe']});
    let output = '';
    let authorization;
    let browserFailure;
    const timer = setTimeout(() => {
      child.kill();
      reject(new Error('Inspector timed out'));
    }, 40000);
    function collect(chunk) {
      output += chunk;
      if (output.length > 128_000) {
        child.kill();
        reject(new Error('Inspector produced excessive output'));
      }
      if (!interactive || authorization) return;
      const match = output.match(/Please navigate to: (https?:\/\/[^\s]+)\r?\n/);
      if (match) {
        authorization = approve(new URL(match[1])).catch(error => {
          browserFailure = error;
          child.kill();
        });
      }
    }
    child.stdout.on('data', collect);
    child.stderr.on('data', collect);
    child.on('error', error => {
      clearTimeout(timer);
      reject(error);
    });
    child.on('close', async code => {
      clearTimeout(timer);
      await authorization;
      const safeOutput = output.replace(/https?:\/\/[^\s"<>]+/g, '[loopback URL]');
      writeFileSync(join(runtime, method.replace('/', '-') + '.log'), safeOutput, {mode: 0o600});
      if (browserFailure || code !== 0 || (interactive && !authorization)) {
        if (process.env.ARTE_PROBE_DIAGNOSTIC_DIR) {
          writeFileSync(join(process.env.ARTE_PROBE_DIAGNOSTIC_DIR, 'inspector-failure.log'), safeOutput, {mode: 0o600});
          if (browserFailure) writeFileSync(join(process.env.ARTE_PROBE_DIAGNOSTIC_DIR, 'browser-failure.log'),
            browserFailure.message.replace(/https?:\/\/[^\s"<>]+/g, '[loopback URL]'), {mode: 0o600});
        }
        reject(new Error('Inspector ' + method + ' did not complete (' + (browserFailure?.name ?? code) + ')'));
      } else {
        resolve(output);
      }
    });
  });
}

async function main() {
  if (textCall) {
    assert.match(await runInspector('tools/list', true), /"name"\s*:\s*"text\.countCodePoints"/);
    for (let attempt = 0; attempt < 3; attempt++) {
      const response = await runInspector('tools/call', false);
      if (/"codePoints"\s*:\s*3\b/.test(response)) {
        console.log(JSON.stringify({client: 'Inspector CLI', browserCallback: true, localTextCodePoints: 3}));
        return;
      }
      assert.ok(/"status"\s*:\s*"pending"/.test(response), 'Inspector did not return a count or pending receipt');
    }
    throw new Error('Inspector text tool did not finish within its original execution deadline');
  }
  if (articleCall) {
    const catalog = await runInspector('tools/list', true);
    for (const tool of ['article.v1.read_version', 'article.v1.search', 'article.v1.list_collections']) assert.ok(catalog.includes(tool));
    assert.ok(!catalog.includes('article.v1.prepare_edit'));
    assert.ok((await runInspector('tools/call', false)).includes(articleCall.marker));
    console.log(JSON.stringify({client: 'Inspector CLI', browserCallback: true, realArticleRead: true, readOnlyCatalogue: true}));
    return;
  }
  assert.match(await runInspector('tools/list', true), /"name"\s*:\s*"probe\.status"/);
  assert.match(await runInspector('tools/call', false), /"text"\s*:\s*"arte-phase0-ok"/);
  console.log(JSON.stringify({client: 'Inspector CLI', browserCallback: true, preregistration: true,
    pkce: 'S256', listedTool: 'probe.status', call: 'arte-phase0-ok'}));
}

main().catch(error => {
  console.error(error.message);
  process.exitCode = 1;
});
