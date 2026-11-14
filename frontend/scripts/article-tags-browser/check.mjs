import assert from 'node:assert/strict';
import {spawn} from 'node:child_process';
import {mkdtempSync, readFileSync, rmSync} from 'node:fs';
import {createRequire} from 'node:module';
import {fileURLToPath} from 'node:url';
import {join, resolve} from 'node:path';
import {tmpdir} from 'node:os';
import {createServer} from 'vite';

const root = fileURLToPath(new URL('.', import.meta.url));
const frontend = resolve(root, '../..');
const readyFile = process.argv[2];
if (!readyFile) throw new Error('Pass the bridge ready-file path');
const target = readFileSync(readyFile, 'utf8').trim();
assert.match(target, /^http:\/\/127\.0\.0\.1:\d+$/);
const chromePath = process.env.CHROME_PATH ?? '/Applications/Google Chrome.app/Contents/MacOS/Google Chrome';
const require = createRequire(import.meta.url);
const WebSocket = require('ws');
const server = await createServer({
  root, configFile: false, define: {'process.env': {}}, plugins: [{
    name: 'umi-assets',
    enforce: 'pre',
    transform(code, id) {
      if (!/\.[jt]sx?$/.test(id)) return;
      const transformed = code.replace(/(import\s+\w+\s+from\s+['"])(\.[^'"]+)(?<!\.module)\.less(['"])/g,
        '$1$2.less.module.less$3')
        .replace(/(import\s+\{[^}]*ReactComponent[^}]*}\s+from\s+['"])([^'"]+\.svg)(['"])/g, '$1$2?fixture-component$3');
      if (transformed !== code) return transformed;
    },
    resolveId(id, importer) {
      if (!importer || !id.startsWith('.') || !id.endsWith('.less.module.less')) return;
      return resolve(importer, '..', id);
    },
    load(id) {
      if (id.endsWith('.less.module.less')) return readFileSync(id.slice(0, -'.module.less'.length), 'utf8');
      if (id.endsWith('.svg?fixture-component')) {
        const svg = readFileSync(id.split('?')[0], 'utf8');
        return `import React from 'react'; export function ReactComponent(props) {
          return React.createElement('span', {...props, dangerouslySetInnerHTML: {__html: ${JSON.stringify(svg)}}});
        }`;
      }
    },
  }],
  server: {host: '127.0.0.1', port: 0, proxy: {'/arte': target}, fs: {allow: [frontend]}},
  resolve: {
    alias: [{find: /^(?:@umijs\/max|@@\/exports|@@\/core\/history)$/, replacement: join(root, 'shim.ts')},
      {find: '@', replacement: join(frontend, 'src')}]
  },
});
const profile = mkdtempSync(join(tmpdir(), 'arte-tag-browser-'));
const chrome = spawn(chromePath, [
  '--headless=new', '--disable-background-networking', '--no-first-run', '--remote-debugging-port=0', '--user-data-dir=' + profile,
]);
let socket;
try {
  await server.listen();
  const url = 'http://127.0.0.1:' + server.httpServer.address().port;
  const endpoint = await new Promise((done, fail) => {
    const timer = setTimeout(() => fail(new Error('Chrome DevTools did not start')), 8000);
    chrome.stderr.on('data', buffer => {
      const result = buffer.toString().match(/DevTools listening on (ws:\/\/\S+)/);
      if (result) {
        clearTimeout(timer);
        done(result[1]);
      }
    });
    chrome.once('error', fail);
  });
  socket = new WebSocket(endpoint);
  await new Promise((done, fail) => {
    socket.once('open', done);
    socket.once('error', fail);
  });
  let seq = 0;
  const pending = new Map();
  const errors = [];
  socket.on('message', raw => {
    const reply = JSON.parse(raw);
    if (reply.method === 'Runtime.exceptionThrown') errors.push(reply.params.exceptionDetails.exception?.description);
    if (!reply.id) return;
    const callbacks = pending.get(reply.id);
    pending.delete(reply.id);
    if (reply.error) callbacks.fail(reply.error); else callbacks.done(reply.result);
  });

  function send(method, params = {}, sessionId) {
    return new Promise((done, fail) => {
      pending.set(++seq, {done, fail});
      socket.send(JSON.stringify({id: seq, method, params, sessionId}));
    });
  }

  async function tab(path, width = 1000) {
    const {targetId} = await send('Target.createTarget', {url: 'about:blank'});
    const {sessionId} = await send('Target.attachToTarget', {targetId, flatten: true});
    const call = (method, params) => send(method, params, sessionId);
    await call('Runtime.enable');
    const evaluate = async expression => {
      const value = await call('Runtime.evaluate', {expression, returnByValue: true, awaitPromise: true});
      if (value.exceptionDetails) throw new Error(value.exceptionDetails.exception?.description ?? expression);
      return value.result.value;
    };
    const wait = async expression => {
      for (let i = 0; i < 100; i++) {
        if (await evaluate(expression)) return;
        await new Promise(done => setTimeout(done, 120));
      }
      throw new Error(expression + '\n' + await evaluate('document.body.innerText') + '\n' + errors.join('\n'));
    };
    const load = async address => {
      await call('Page.navigate', {url: address});
      await wait(`location.href === ${JSON.stringify(address)} && !!document.querySelector('main')`);
    };
    const click = async (selector, name) => {
      const match = `Array.from(document.querySelectorAll(${JSON.stringify(selector)})).find(el =>
        el.getClientRects().length && !el.disabled && el.getAttribute('aria-disabled') !== 'true' &&
        (el.getAttribute('aria-label') === ${JSON.stringify(name)} ||
         el.textContent.replace(/\\s+/g, '') === ${JSON.stringify(name.replace(/\s+/g, ''))}))`;
      await wait(`!!(${match})`);
      await evaluate(`(${match}).click()`);
    };
    const text = value => wait(`document.body.innerText.includes(${JSON.stringify(value)})`);
    const fill = async (label, value) => {
      const input = `document.querySelector(${JSON.stringify('[aria-label="' + label + '"]')})`;
      await wait(`!!${input}`);
      await evaluate(`(() => {const input = ${input};
        Object.getOwnPropertyDescriptor(HTMLInputElement.prototype, 'value').set.call(input, ${JSON.stringify(value)});
        input.dispatchEvent(new Event('input', {bubbles: true}));})()`);
    };
    const key = async (key, windowsVirtualKeyCode, text) => {
      await call('Input.dispatchKeyEvent', {type: 'keyDown', key, windowsVirtualKeyCode, text, unmodifiedText: text});
      await call('Input.dispatchKeyEvent', {type: 'keyUp', key, windowsVirtualKeyCode});
    };
    await call('Emulation.setDeviceMetricsOverride', {width, height: 870, deviceScaleFactor: 1, mobile: width < 600});
    await load(url + path);
    return {call, evaluate, wait, load, click, text, fill, key};
  }

  async function api(user, path, data, key = undefined, status = 200) {
    const response = await fetch(url + '/arte/' + path, {
      method: data === undefined ? 'GET' : 'POST',
      headers: {'X-Fixture-User': user, 'Content-Type': 'application/json', ...(key ? {'Idempotency-Key': key} : {})},
      body: data === undefined ? undefined : JSON.stringify(data),
    });
    const body = await response.json();
    assert.equal(response.status, status, JSON.stringify(body));
    return path === 'tag-fixture' ? body : body.data;
  }

  const {scope, articleId} = await api('alice', 'tag-fixture');
  const target = {scope, resource: {tenantId: scope.tenantId, type: 'article', resourceId: articleId}};
  const current = id => api('carol', 'tags/tree/get', {scope, tagId: id});
  const roots = () => api('carol', 'tags/tree/list', {scope, parentId: null});
  const manager = await tab('/?panel=workspace&user=carol');
  await manager.text('工作空间暂无可用标签');

  async function createRoot(name) {
    await manager.click('button', '添加');
    await manager.fill('标签名称', name);
    await manager.click('[role="dialog"] button', '创建标签');
    await manager.wait(`Array.from(document.querySelectorAll('.workspace-tag-name')).some(el => el.textContent === ${JSON.stringify(name)})`);
  }

  await createRoot('技术');
  const parent = (await roots()).records[0];
  await manager.click('button', '添加 技术 的子标签');
  await manager.fill('标签名称', 'Java');
  await manager.click('[role="dialog"] button', '创建标签');
  await manager.text('Java');
  const child = (await api('carol', 'tags/tree/list', {scope, parentId: parent.id})).records[0];
  await createRoot('工程');
  await createRoot('生活');
  const peers = (await roots()).records;
  const destination = peers.find(tag => tag.name === '工程');
  const movable = peers.find(tag => tag.name === '生活');
  assert.ok(destination && movable);
  await api('bob', 'tags/tree/create', {scope, name: '越权'}, 'reader-create', 403);

  async function inaccessibleBinding(user) {
    const response = await fetch(url + '/arte/tags/bindings/get', {
      method: 'POST',
      headers: {'X-Fixture-User': user, 'Content-Type': 'application/json'}, body: JSON.stringify(target)
    });
    assert.ok([403, 404].includes(response.status), `binding unexpectedly accessible by ${user}`);
  }

  await inaccessibleBinding('carol');
  assert.equal((await api('carol', 'tags/bindings/listResources', {scope, tagId: child.id})).total, 0);

  const editor = await tab('/?panel=article&user=alice');
  await editor.click('button', '展开 技术');
  await editor.click('label', 'Java');
  await editor.wait(`Array.from(document.querySelectorAll('label')).find(el => el.textContent === 'Java')?.querySelector('input').checked`);
  assert.equal(await editor.evaluate(`Array.from(document.querySelectorAll('label')).find(el => el.textContent === '技术').querySelector('input').checked`), false);
  await editor.click('button', '切换标签页');
  await editor.click('button', '切换标签页');
  await editor.wait(`Array.from(document.querySelectorAll('label')).find(el => el.textContent === 'Java')?.querySelector('input').checked`);
  const saved = await api('alice', 'tags/bindings/get', target);
  assert.deepEqual(saved.tags.map(tag => tag.id), [child.id]);
  assert.equal(saved.resourceVersion, 2);

  const reader = await tab('/?panel=article&user=bob');
  await reader.text('Java');
  assert.equal(await reader.evaluate(`document.querySelectorAll('[aria-label="文章标签"] input[type=checkbox]').length`), 0);
  await reader.click('button', 'Java');
  await reader.text('技术 / Java');
  await reader.text('验收文章');
  const bookmark = await reader.evaluate('location.href');

  await manager.click('button', 'Java 的操作');
  await manager.click('[role="menuitem"]', '改名');
  await manager.fill('标签名称', 'JVM');
  await manager.click('[role="dialog"] button', '改名');
  await manager.text('JVM');
  await reader.load(bookmark);
  await reader.text('技术 / JVM');
  assert.equal((await api('bob', 'article/articles/organized', {
    workspaceFilters: [scope],
    view: 'ALL',
    tag: 'java'
  })).items.length, 0);
  assert.equal((await api('bob', 'article/articles/organized', {
    workspaceFilters: [scope],
    view: 'ALL',
    tag: 'ＪＶＭ'
  })).items.length, 1);

  const dragAction = `(() => {
    const rows = Array.from(document.querySelectorAll('.workspace-tag-row'));
    const source = rows.find(el => el.querySelector('.workspace-tag-name').textContent === '生活');
    const end = rows.find(el => el.querySelector('.workspace-tag-name').textContent === '工程');
    const transfer = new DataTransfer();
    const middle = end.getBoundingClientRect().top + end.getBoundingClientRect().height / 2;
    const event = type => new DragEvent(type, {dataTransfer: transfer, clientY: middle, bubbles: true, cancelable: true});
    source.querySelector('[draggable=true]').dispatchEvent(event('dragstart'));
    end.dispatchEvent(event('dragover'));
    end.dispatchEvent(event('drop'));
  })()`;
  await manager.evaluate(dragAction);
  await manager.wait(`Array.from(document.querySelectorAll('.workspace-tag-children .workspace-tag-name')).some(el => el.textContent === '生活')`);
  const dragged = await current(movable.id);
  assert.equal(dragged.parentId, destination.id);
  await api('carol', 'tags/tree/move', {
    scope,
    tagId: movable.id,
    expectedVersion: dragged.version,
    placement: 'LAST',
    targetParentId: null
  }, 'reset-move');
  const narrow = await tab('/?panel=workspace&user=carol', 390);
  await narrow.wait(`!!document.querySelector('[aria-label="生活 的操作"]')`);
  assert.equal(await narrow.evaluate('document.documentElement.scrollWidth'), 390);
  await narrow.evaluate(`document.querySelector('[aria-label="生活 的操作"]').focus()`);
  await narrow.key('Enter', 13);
  await narrow.wait(`document.activeElement.closest('[role="menu"]') !== null`);
  for (let i = 0; i < 8; i++) {
    if (await narrow.evaluate(`document.activeElement.textContent.trim().startsWith('移动到')`)) break;
    await narrow.key('ArrowDown', 40);
    await new Promise(done => setTimeout(done, 80));
  }
  assert.ok(await narrow.evaluate(`document.activeElement.textContent.trim().startsWith('移动到')`));
  await narrow.key('Enter', 13);
  await narrow.wait(`Array.from(document.querySelectorAll('[role="dialog"] label')).some(el => el.textContent.includes('工程'))`);
  await narrow.evaluate(`Array.from(document.querySelectorAll('[role="dialog"] label')).find(el => el.textContent.includes('工程')).querySelector('input').focus()`);
  await narrow.key(' ', 32, ' ');
  await narrow.evaluate(`Array.from(document.querySelectorAll('[role="dialog"] button')).find(el => el.textContent === '移动标签').focus()`);
  await narrow.key('Enter', 13, '\r');
  await narrow.wait(`Array.from(document.querySelectorAll('.workspace-tag-children .workspace-tag-name')).some(el => el.textContent === '生活')`);
  const keyboardMoved = await current(movable.id);
  assert.equal(keyboardMoved.parentId, dragged.parentId);
  assert.equal(keyboardMoved.rank, dragged.rank);

  await manager.load(url + '/?panel=workspace&user=carol');
  await manager.click('button', '展开 技术');
  await manager.click('button', '归档 JVM');
  await manager.wait(`!Array.from(document.querySelectorAll('.workspace-tag-name')).some(el => el.textContent === 'JVM')`);
  await reader.load(bookmark);
  await reader.text('技术 / JVM · 已归档');
  await reader.text('验收文章');
  await manager.click('button', '显示归档');
  await manager.wait(`Array.from(document.querySelectorAll('.workspace-tag-children .workspace-tag-row[data-archived="true"] .workspace-tag-name')).some(el => el.textContent === 'JVM')`);
  await manager.click('button', '恢复 JVM');
  await manager.wait(`Array.from(document.querySelectorAll('.workspace-tag-children .workspace-tag-row[data-archived="false"] .workspace-tag-name')).some(el => el.textContent === 'JVM')`);
  await reader.load(bookmark);
  await reader.text('技术 / JVM');
  await reader.text('验收文章');
  assert.ok(!(await reader.evaluate('document.body.innerText')).includes('已归档'));
  assert.equal((await api('bob', 'tags/bindings/get', target)).resourceVersion, 2);

  await api('alice', 'tag-fixture/project', {});
  const indexedQuery = {
    workspaceFilters: [scope], view: 'ALL', limit: 20, mode: 'INDEXED', keyword: '验收文章',
    tagSelection: {scope, tagId: child.id}
  };
  let indexed;
  for (let attempt = 0; attempt < 30; attempt++) {
    indexed = await api('bob', 'article/search/query', indexedQuery);
    if (indexed.items.length) break;
    await new Promise(done => setTimeout(done, 250));
  }
  assert.equal(indexed?.mode, 'INDEXED');
  assert.equal(indexed?.items.length, 1);
  await api('alice', 'tag-fixture/revoke', {});
  await inaccessibleBinding('bob');
  assert.equal((await api('bob', 'article/search/query', indexedQuery)).items.length, 0);
  assert.equal((await api('bob', 'tags/bindings/listResources', {scope, tagId: child.id})).total, 0);
  assert.equal((await api('bob', 'tags/tree/get', {scope, tagId: child.id})).id, child.id);
  await reader.load(bookmark);
  await reader.text('技术 / JVM');
  await reader.wait(`!!document.querySelector('.ant-empty') && !document.body.innerText.includes('验收文章')`);

  console.log('PASS Chrome + Spring MVC + MySQL 8.4 + Elasticsearch/IK: role isolation, immediate binding, scoped bookmark, rename/archive/restore, drag/keyboard equivalence, revocation.');
} finally {
  socket?.close();
  chrome.kill();
  await server.close();
  await new Promise(done => {
    if (chrome.exitCode !== null || chrome.signalCode !== null) done(); else chrome.once('close', done);
  });
  rmSync(profile, {recursive: true, force: true, maxRetries: 2});
}
