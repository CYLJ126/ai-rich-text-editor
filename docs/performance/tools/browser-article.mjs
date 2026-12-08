import assert from 'node:assert/strict';
import {spawn} from 'node:child_process';
import {mkdtemp, readFile, rm} from 'node:fs/promises';
import {createServer, request as relay} from 'node:http';
import {createRequire} from 'node:module';
import {tmpdir} from 'node:os';
import {extname, join, resolve} from 'node:path';
import {setTimeout as wait} from 'node:timers/promises';

const require = createRequire(new URL('../../../frontend/package.json', import.meta.url));
const {build} = require('esbuild');
const {sm2} = require('sm-crypto');
const work = await mkdtemp(join(tmpdir(), 'arte-perf-browser-'));
const api = 'http://127.0.0.1:18090';
const root = resolve('docs/performance/browser');
const pin = JSON.parse(await readFile('docs/performance/.local/article-pin.json', 'utf8'));
const userName = process.env.ARTE_PERF_LOGIN_USER;
assert.ok(userName);

async function post(path, body, token) {
  const response = await fetch(api + '/arte/' + path, {
    method: 'POST', redirect: 'error',
    headers: {'Content-Type': 'application/json', ...(token && {Authorization: 'Bearer ' + token})},
    body: JSON.stringify(body),
  });
  const value = await response.json();
  assert.ok(response.ok && value.code === '100000', `${path}: ${response.status}:${value.code}`);
  return value.data;
}

let chrome, socket, server;
try {
  const pub = await post('auth/getPubKey', {});
  const password = (await readFile('docs/performance/.local/login-password', 'utf8')).trim();
  const token = await post('auth/login', {userName, password: sm2.doEncrypt(password, pub, 1)});
  const user = await post('auth/onlineInfo', {}, token);
  await build({
     logLimit: 12, entryPoints: [join(root, 'article-entry.tsx')], bundle: true, splitting: true, format: 'esm', jsx: 'automatic',
    outdir: join(work, 'bundle'), nodePaths: [resolve('frontend/node_modules')],
    alias: {'@': resolve('frontend/src'), '@umijs/max': join(root, 'umi-adapter.ts'), umi: join(root, 'umi-adapter.ts'), '@@/exports': join(root, 'umi-adapter.ts'), path: 'path-browserify'},
    conditions: ['production', 'style'],
    plugins: [{name: 'svg-components', setup(plugin) {
      plugin.onLoad({filter: /\.svg$/}, async args => {
        const source = 'data:image/svg+xml;base64,' + (await readFile(args.path)).toString('base64');
        return {loader: 'jsx', contents: `export default ${JSON.stringify(source)};
          export const ReactComponent = props => <img {...props} src={${JSON.stringify(source)}} />;`};
      });
    }}],
    loader: {'.ttf': 'file', '.woff2': 'file', '.woff': 'file', '.svg': 'dataurl', '.png': 'dataurl', '.less': 'empty', '.md': 'text'},
    define: {'process.env': '{}', 'process.env.NODE_ENV': '"production"', global: 'globalThis',
      __ARTE_BUILD_SHA__: '""', __ARTE_VERSION__: '"performance"'},
  });
  server = createServer(async (req, res) => {
    const path = new URL(req.url, 'http://localhost').pathname;
    if (path.startsWith('/arte/')) {
      const upstream = relay(api + req.url, {method: req.method, headers: req.headers}, response => {
        res.writeHead(response.statusCode, response.headers);
        response.pipe(res);
      });
      upstream.on('error', () => res.writeHead(502).end());
      req.pipe(upstream);
      return;
    }
    if (path.startsWith('/bundle/') && /^\/bundle\/[A-Za-z0-9_.-]+$/.test(path)) {
      try {
        const types = {'.js': 'application/javascript', '.css': 'text/css'};
        res.setHeader('Content-Type', types[extname(path)] ?? 'application/octet-stream');
        res.end(await readFile(join(work, path)));
      } catch {
        res.writeHead(404).end();
      }
      return;
    }
    if (path !== '/Article') return res.writeHead(404).end();
    res.setHeader('Content-Type', 'text/html;charset=utf-8');
    res.end('<!doctype html><link rel="stylesheet" href="/bundle/article-entry.css"><div id="root"></div><script type="module" src="/bundle/article-entry.js"></script>');
  });
  await new Promise((yes, no) => server.once('error', no).listen(0, '127.0.0.1', yes));
  const origin = `http://127.0.0.1:${server.address().port}`;
  chrome = spawn(process.env.CHROME_PATH ?? '/Applications/Google Chrome.app/Contents/MacOS/Google Chrome', [
    '--headless=new', '--no-first-run', '--disable-background-networking', '--disable-sync', '--no-proxy-server',
    '--host-resolver-rules=MAP * ~NOTFOUND, EXCLUDE 127.0.0.1', '--disable-component-update',
    '--remote-debugging-port=0', '--user-data-dir=' + join(work, 'chrome'), 'about:blank',
  ]);
  const ws = await new Promise((yes, no) => {
    const deadline = setTimeout(() => no(new Error('Chrome startup deadline')), 15000);
    chrome.once('error', no);
    chrome.stderr.on('data', buffer => {
      const match = /DevTools listening on (ws:\/\/\S+)/.exec(buffer.toString());
      if (match) {clearTimeout(deadline); yes(match[1]);}
    });
  });
  socket = new WebSocket(ws);
  await new Promise((yes, no) => {
    socket.addEventListener('open', yes, {once: true});
    socket.addEventListener('error', no, {once: true});
  });
  let id = 0;
  const pending = new Map(), network = new Map(), failures = [];
  socket.addEventListener('message', event => {
    const msg = JSON.parse(event.data);
    const args = msg.params;
    if (msg.method === 'Runtime.exceptionThrown') failures.push(args.exceptionDetails.exception?.description?.split('\n')[0]);
    if (msg.method === 'Network.requestWillBeSent' && args.request.url.startsWith(origin + '/arte/')) {
      network.set(args.requestId, {path: new URL(args.request.url).pathname, started: args.timestamp});
    }
    const flow = network.get(args?.requestId);
    if (flow && msg.method === 'Network.responseReceived') flow.status = args.response.status;
    if (flow && msg.method === 'Network.loadingFailed') flow.canceled = !!args.canceled;
    if (flow && msg.method === 'Network.loadingFinished') flow.ms = Math.round((args.timestamp - flow.started) * 1000);
    const item = pending.get(msg.id);
    if (item) {pending.delete(msg.id); msg.error ? item.no(new Error(msg.error.message)) : item.yes(msg.result);}
  });
  const send = (method, params = {}, sessionId) => new Promise((yes, no) => {
    pending.set(++id, {yes, no});
    socket.send(JSON.stringify({id, method, params, sessionId}));
  });
  const {targetId} = await send('Target.createTarget', {url: 'about:blank'});
  const {sessionId} = await send('Target.attachToTarget', {targetId, flatten: true});
  const call = (method, params) => send(method, params, sessionId);
  await call('Runtime.enable');
  await call('Network.enable');
  await call('Page.enable');
  await call('Emulation.setDeviceMetricsOverride', {width: 1440, height: 980, deviceScaleFactor: 1, mobile: false});
  await call('Page.addScriptToEvaluateOnNewDocument', {source: `
    if (location.origin === ${JSON.stringify(origin)}) {
      localStorage.setItem('user_token', ${JSON.stringify(token)});
      window.performanceUser = ${JSON.stringify({id: String(user.id)})};
    }
  `});
  const start = performance.now();
  await call('Page.navigate', {url: origin + '/Article?articleId=' + encodeURIComponent(pin.articleId)});
  let visible = false;
  for (let count = 0; count < 120; count++) {
    const {result} = await call('Runtime.evaluate', {returnByValue: true, expression:
      'Boolean(document.querySelector(".tiptap, .ProseMirror")?.textContent?.trim())'});
    if (result.value) {visible = true; break;}
    await wait(200);
  }
  const articleVisibleMs = Math.round(performance.now() - start);
  await wait(1300);
  const requests = [...network.values()].map(({started, ...request}) => request);
  console.log(JSON.stringify({visible, articleVisibleMs, requests, failures}, null, 2));
  assert.ok(visible, 'Article editor did not render readable text');
  const locate = requests.filter(request => request.path === '/arte/article/articles/locate');
  assert.ok(locate.some(request => request.status === 200), 'Article locate did not reach the local server');
  assert.ok(!requests.some(request => request.path === '/arte/article/articles/list'), 'The hidden article feed fetched on a direct link');
  assert.ok(requests.every(request => !request.status || request.status < 400), 'An article API returned an error');
  assert.equal(failures.length, 0, 'An exception interrupted the article page');
} finally {
  socket?.close();
  if (chrome && chrome.exitCode === null) {
    const stopped = new Promise(resolve => chrome.once('exit', resolve));
    chrome.kill();
    await Promise.race([stopped, wait(2000)]);
  }
  server?.closeAllConnections();
  server?.close();
  await rm(work, {recursive: true, force: true, maxRetries: 3, retryDelay: 100});
}
