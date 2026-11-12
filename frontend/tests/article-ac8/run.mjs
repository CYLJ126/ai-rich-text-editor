import assert from 'node:assert/strict';
import {execFileSync, spawn} from 'node:child_process';
import {mkdir, mkdtemp, readFile, rm, writeFile} from 'node:fs/promises';
import {tmpdir} from 'node:os';
import {join} from 'node:path';
import {startArticleFixture} from './server.mjs';

const output = process.env.ARTICLE_AC8_OUTPUT_DIR ?? join(tmpdir(), 'arte-article-ac8');
const profile = await mkdtemp(join(tmpdir(), 'arte-article-ac8-chrome-'));
const browserPath = process.env.ARTICLE_AC8_CHROME ?? '/Applications/Google Chrome.app/Contents/MacOS/Google Chrome';
const delay = ms => new Promise(resolve => setTimeout(resolve, ms));
const pending = new Map();
const pageErrors = [];
const checks = [];
let server, chrome, socket, sequence = 0;

async function until(label, test) {
  const deadline = Date.now() + 30_000;
  do {
    const result = await test();
    if (result) return result;
    await delay(80);
  } while (Date.now() < deadline);
  throw new Error('等待超时 ' + label);
}

function call(method, params = {}) {
  const id = ++sequence;
  return new Promise((resolve, reject) => {
    const timeout = setTimeout(() => {
      pending.delete(id);
      reject(new Error(method + ' timeout'));
    }, 30_000);
    pending.set(id, {resolve, reject, timeout});
    socket.send(JSON.stringify({id, method, params}));
  });
}

async function evaluate(expression) {
  const value = await call('Runtime.evaluate', {expression, returnByValue: true, awaitPromise: true});
  if (value.exceptionDetails) throw new Error(value.exceptionDetails.exception?.description ?? value.exceptionDetails.text);
  return value.result.value;
}

function click(label) {
  const value = JSON.stringify(label);
  return until(label, () => evaluate(`(() => {
    const button = [...document.querySelectorAll('button')].find(b => !b.disabled && b.textContent.trim().replace(/\u0020/g, '') === ${value});
    if (!button) return false;
    button.click();
    return true;
  })()`));
}

const has = text => evaluate(`document.body.innerText.includes(${JSON.stringify(text)})`);
const navigate = url => call('Page.navigate', {url});
const screenshot = async name => writeFile(join(output, name),
  Buffer.from((await call('Page.captureScreenshot', {format: 'png'})).data, 'base64'));
await mkdir(output, {recursive: true});
for (const file of ['failure.json', 'browser.json', 'basicwriting-reader-390.png']) {
  await rm(join(output, file), {force: true});
}
try {
  const fixture = await startArticleFixture();
  ({server} = fixture);
  const {state, url} = fixture;
  let startupError;
  chrome = spawn(browserPath, ['--headless=new', '--disable-gpu', '--no-first-run', '--no-default-browser-check',
    `--user-data-dir=${profile}`, '--remote-debugging-port=0', 'about:blank'], {stdio: 'ignore'});
  chrome.on('error', error => {
    startupError = error;
  });
  const port = await until('Chrome', async () => {
    if (startupError) throw startupError;
    if (chrome.exitCode !== null) throw new Error('Chrome exited ' + chrome.exitCode);
    return readFile(join(profile, 'DevToolsActivePort'), 'utf8').then(text => Number(text.split('\n')[0])).catch(() => null);
  });
  const target = await (await fetch(`http://127.0.0.1:${port}/json/new?about:blank`, {method: 'PUT'})).json();
  socket = new WebSocket(target.webSocketDebuggerUrl);
  await new Promise((resolve, reject) => {
    socket.onopen = resolve;
    socket.onerror = reject;
  });
  socket.onmessage = ({data}) => {
    const message = JSON.parse(String(data));
    if (message.method === 'Runtime.exceptionThrown') pageErrors.push(message.params.exceptionDetails.exception?.description ?? message.params.exceptionDetails.text);
    const response = pending.get(message.id);
    if (!response) return;
    pending.delete(message.id);
    clearTimeout(response.timeout);
    if (message.error) response.reject(new Error(message.error.message));
    else response.resolve(message.result);
  };
  await call('Runtime.enable');
  await call('Page.enable');
  await call('Emulation.setDeviceMetricsOverride', {width: 1365, height: 900, deviceScaleFactor: 1, mobile: false});
  await navigate(url);
  await until('能力读取失败状态', () => has('无法读取文章工作台状态'));
  assert.equal(await has('旧入口夹具'), false);
  state.mode = 'writing';
  await click('重试');
  await until('跨空间首页', () => has('另一空间文章'));
  await click('写作验收文章');
  await until('正文编辑器', () => evaluate("document.querySelector('.tiptap')?.innerText.includes('初始正文')"));
  assert.equal(await evaluate("document.querySelector('[role=status]')?.textContent"), '已保存');
  assert.equal(await has('文章 AI'), false);
  checks.push('capability-retry', 'workspace-home-and-detail', 'writing-without-ai');
  await click('大纲');
  await until('章节导航', () => evaluate("document.querySelector('nav[aria-label=文章大纲]')?.innerText.includes('验收章节')"));
  await click('历史版本');
  await until('历史版本侧栏', () => has('初始正文').then(async ready => ready && evaluate("!!document.querySelector('.ant-drawer-title')")));
  await call('Input.dispatchKeyEvent', {type: 'keyDown', key: 'Escape', code: 'Escape', windowsVirtualKeyCode: 27});
  await until('关闭历史版本侧栏', () => evaluate("!document.querySelector('.ant-drawer-open')"));
  checks.push('outline-and-history');
  const format = name => until(name, () => evaluate(`(() => {
    const label = [...document.querySelectorAll('.ant-segmented-item')].find(el => el.textContent.trim() === ${JSON.stringify(name)});
    if (!label) return false;
    label.click();
    return true;
  })()`));
  await format('Markdown');
  await until('Markdown 原文', () => evaluate("document.querySelector('textarea[aria-label=\"Markdown 正文\"]')?.value.includes('初始正文')"));
  await format('富文本');
  await until('恢复富文本', () => evaluate("document.querySelector('.tiptap')?.offsetWidth > 0"));
  await click('阅读模式');
  await until('关闭编辑', () => evaluate("document.querySelector('.tiptap')?.getAttribute('contenteditable') === 'false'"));
  await click('编辑模式');
  await until('恢复编辑', () => evaluate("document.querySelector('.tiptap')?.getAttribute('contenteditable') === 'true'"));
  assert.equal(await evaluate("document.querySelector('[role=status]')?.textContent"), '已保存');
  assert.equal(state.saves, 0);
  checks.push('reading-editing-and-markdown-without-save');

  state.loseAcknowledgement = true;
  await evaluate("(() => { const p = document.querySelector('.tiptap p'); p.closest('.tiptap').focus(); const r = document.createRange(); r.selectNodeContents(p); r.collapse(false); getSelection().removeAllRanges(); getSelection().addRange(r); })()");
  await call('Input.insertText', {text: ' 已确认保存'});
  await until('正文输入', () => has('已确认保存'));
  await click('立即保存');
  await until('丢失受理响应', () => has('保存结果待确认'));
  await click('重试或核对原操作');
  await until('原键回执', () => has('正式修订 2'));
  assert.equal(state.saves, 1);
  assert.equal(state.receipts, 1);
  await click('返回主页');
  await until('返回跨空间首页', () => has('另一空间文章'));
  checks.push('save-lost-response-original-receipt', 'return-to-home');

  await call('Emulation.setDeviceMetricsOverride', {width: 390, height: 844, deviceScaleFactor: 1, mobile: false});
  await navigate(url + '/?account=reader&articleId=article-r1-demo');
  await until('读者正文', () => has('已确认保存'));
  assert.equal(await has('立即保存'), false);
  assert.equal(await evaluate("document.querySelector('.tiptap').getAttribute('contenteditable')"), 'false');
  assert.equal(await evaluate("document.querySelector('[role=status]')?.textContent"), '已保存');
  const viewport = await evaluate('({width: innerWidth, body: document.documentElement.scrollWidth, editor: Math.ceil(document.querySelector(".tiptap").getBoundingClientRect().right)})');
  assert.ok(viewport.body <= viewport.width && viewport.editor <= viewport.width, JSON.stringify(viewport));
  await screenshot('basicwriting-reader-390.png');
  checks.push('readonly-reader-and-390px');
  state.mode = 'writing-ai';
  await call('Emulation.setDeviceMetricsOverride', {width: 1365, height: 900, deviceScaleFactor: 1, mobile: false});
  await navigate(url + '/?articleId=article-r1-demo');
  await click('文章AI');
  await until('文章 AI 侧栏', () => has('新建会话'));
  assert.equal(state.aiSubmits, 0);
  checks.push('ai-panel-opens-without-submission');
  state.mode = 'governance';
  await navigate(url + '/?articleId=article-r1-demo&fixture=governance');
  await click('知识治理');
  const tab = label => until(label, () => evaluate(`(() => {
    const tab = [...document.querySelectorAll('[role=tab]')].find(el => el.textContent.trim() === ${JSON.stringify(label)});
    if (!tab) return false;
    tab.click();
    return true;
  })()`));
  await tab('审阅');
  await until('历史修订审阅状态', () => has('历史修订 1'));
  await click('查看审阅版本');
  await until('固定审阅内容', () => has('初始修订 · 修订 1'));
  await click('关闭固定版本');
  await tab('站内通知');
  await until('站内通知内容', () => has('审阅更新'));
  await click('标为已读');
  await until('标记通知已读', async () => await has('审阅更新') && !await has('标为已读'));
  checks.push('governance-pinned-review-and-notice-read');
  state.mode = 'automation';
  await navigate(url + '/?articleId=article-r1-demo&fixture=automation');
  await click('文章AI');
  await click('写作自动化');
  await until('恢复固定提纲检查点', () => has('等待确认提纲'));
  assert.equal(state.automationAdvances, 0);
  await click('查看提纲');
  await until('固定提纲预览', () => has('自动化验收提纲'));
  assert.equal(state.automationAdvances, 0);
  await click('确认此提纲并起草');
  await until('确认后继续起草', () => has('执行中'));
  assert.equal(state.automationAdvances, 1);
  checks.push('automation-recovery-and-confirmed-outline');
  state.mode = 'legacy';
  await navigate(url + '/?articleId=article-r1-demo&aiConversation=linked');
  await until('新链接在关闭时保留提示', () => has('此链接需要启用新文章工作台'));
  assert.equal(await has('旧入口夹具'), false);
  await click('返回主页');
  await until('返回旧主页', () => has('旧入口夹具'));
  checks.push('modern-link-does-not-enter-legacy');
  await navigate(url + '/?articleId=42');
  await until('显式旧入口', () => has('旧入口夹具'));
  assert.equal(state.legacyCalls, 0);
  assert.deepEqual(pageErrors, []);
  checks.push('explicit-legacy-capability');
  const report = {
    scope: 'Chrome / production ArticleWritingEntry, ArticleWritingPage, Tiptap / synthetic HTTP',
    revision: execFileSync('git', ['rev-parse', 'HEAD'], {encoding: 'utf8'}).trim(),
    recordedAt: new Date().toISOString(), status: 'PASS', checks, viewport, counters: state, pageErrors
  };
  await writeFile(join(output, 'browser.json'), JSON.stringify(report, null, 2) + '\n');
  console.log(JSON.stringify({output, status: report.status, checks: checks.length}));
} catch (error) {
  const page = socket?.readyState === WebSocket.OPEN ? await evaluate('document.body.innerText').catch(() => null) : null;
  await writeFile(join(output, 'failure.json'), JSON.stringify({
    error: String(error),
    checks,
    page,
    pageErrors
  }, null, 2));
  console.error(error);
  process.exitCode = 1;
} finally {
  socket?.close();
  chrome?.kill('SIGTERM');
  await server?.close();
  await delay(400);
  await rm(profile, {recursive: true, force: true, maxRetries: 5, retryDelay: 200});
}
