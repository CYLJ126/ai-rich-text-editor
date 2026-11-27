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

function selectOption(label) {
  return until(label, () => evaluate(`(() => {
    const option = [...document.querySelectorAll('[role=option], .ant-popover-content span')]
      .find(el => el.childElementCount === 0 && el.textContent.trim() === ${JSON.stringify(label)} && el.getClientRects().length);
    if (!option) return false;
    option.click(); return true;
  })()`));
}

const has = text => evaluate(`document.body?.innerText.includes(${JSON.stringify(text)}) ?? false`);
const navigate = url => call('Page.navigate', {url});
const screenshot = async name => writeFile(join(output, name),
  Buffer.from((await call('Page.captureScreenshot', {format: 'png'})).data, 'base64'));
await mkdir(output, {recursive: true});
for (const file of ['failure.json', 'browser.json', 'basicwriting-reader-390.png', 'thinking-sidebar-390.png']) {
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
  await call('Page.bringToFront');
  await call('Emulation.setDeviceMetricsOverride', {width: 1365, height: 900, deviceScaleFactor: 1, mobile: false});
  await navigate(url);
  await until('能力读取失败状态', () => has('无法读取文章工作台状态'));
  assert.equal(await has('旧入口夹具'), false);
  state.mode = 'writing';
  await click('重试');
  await until('跨空间首页', () => has('另一空间文章'));
  await click('写作验收文章');
  await until('正文编辑器', () => evaluate("document.querySelector('.tiptap')?.innerText.includes('初始正文')"));
  assert.equal(await has('状态：未变化'), true);
  assert.equal(await has('文章 AI'), false);
  checks.push('capability-retry', 'workspace-home-and-detail', 'writing-without-ai');
  await click('章节');
  await until('章节导航', () => evaluate("document.querySelector('aside')?.innerText.includes('验收章节')"));
  await click('版本');
  await until('历史版本侧栏', () => evaluate("!!document.querySelector('section[aria-label=版本]')"));
  await click('章节');
  checks.push('outline-and-history');
  const byLabel = label => until(label, () => evaluate(`(() => {
    const button = document.querySelector('button[aria-label=' + CSS.escape(${JSON.stringify(label)}) + ']');
    if (!button || button.disabled) return false;
    button.click(); return true;
  })()`));
  const format = async name => {
    await byLabel('左右屏切换');
    await selectOption(name);
  };
  await format('纯文本显示');
  await until('Markdown 原文', () => evaluate("document.querySelector('textarea[aria-label=\"Markdown 正文\"]')?.value.includes('初始正文')"));
  await format('富文本显示');
  await until('恢复富文本', () => evaluate("document.querySelector('.tiptap')?.offsetWidth > 0"));
  await byLabel('编辑模式');
  await selectOption('阅读模式');
  await until('关闭编辑', () => evaluate("document.querySelector('.tiptap')?.getAttribute('contenteditable') === 'false'"));
  await byLabel('阅读模式');
  await selectOption('编辑模式');
  await until('恢复编辑', () => evaluate("document.querySelector('.tiptap')?.getAttribute('contenteditable') === 'true'"));
  assert.equal(await has('状态：未变化'), true);
  assert.equal(state.saves, 0);
  checks.push('reading-editing-and-markdown-without-save');

  state.loseAcknowledgement = true;
  await evaluate("(() => { const p = document.querySelector('.tiptap p'); p.closest('.tiptap').focus(); const r = document.createRange(); r.selectNodeContents(p); r.collapse(false); getSelection().removeAllRanges(); getSelection().addRange(r); })()");
  await call('Input.insertText', {text: ' 已确认保存'});
  await until('正文输入', () => has('已确认保存'));
  await byLabel('保存文章内容');
  await until('丢失受理响应', () => has('保存结果待确认'));
  await click('重试或核对原操作');
  await until('原键回执', async () => await has('状态：保存成功') && state.receipts === 1);
  assert.equal(state.saves, 1);
  assert.equal(state.receipts, 1);
  await byLabel('返回主页');
  await until('返回跨空间首页', () => has('另一空间文章'));
  checks.push('save-lost-response-original-receipt', 'return-to-home');

  await call('Emulation.setDeviceMetricsOverride', {width: 390, height: 844, deviceScaleFactor: 1, mobile: false});
  await navigate(url + '/?account=reader&articleId=article-r1-demo');
  await until('读者正文', () => has('已确认保存'));
  assert.equal(await evaluate('!!document.querySelector("button[aria-label=保存文章内容]")'), false);
  assert.equal(await evaluate("document.querySelector('.tiptap').getAttribute('contenteditable')"), 'false');
  assert.equal(await has('状态：未变化'), true);
  const viewport = await evaluate('({width: innerWidth, body: document.documentElement.scrollWidth, editor: Math.ceil(document.querySelector(".tiptap").getBoundingClientRect().right)})');
  assert.ok(viewport.body <= viewport.width && viewport.editor <= viewport.width, JSON.stringify(viewport));
  await screenshot('basicwriting-reader-390.png');
  checks.push('readonly-reader-and-390px');
  state.mode = 'shared-chat';
  await call('Emulation.setDeviceMetricsOverride', {width: 1365, height: 900, deviceScaleFactor: 1, mobile: false});
  await navigate(url + '/?articleId=article-r1-demo');
  await until('已打开作者文章', () => evaluate(`!!document.querySelector('.tiptap[contenteditable=true]')`));
  await click('AI');
  const tab = label => until(label, () => evaluate(`(() => {
    const tab = [...document.querySelectorAll('[role=tab]')].find(el => el.textContent.trim() === ${JSON.stringify(label)});
    if (!tab) return false;
    tab.click();
    return true;
  })()`));
  await until('文章 AI 四页签', () => evaluate(`['写作任务','会话列表','会话配置','消息列表'].every(name =>
    [...document.querySelectorAll('[role=tab]')].some(tab => tab.textContent.trim() === name))`));
  await tab('会话列表');
  await until('关联会话待确认', () => has('发送待确认'));
  await byLabel('配置会话：关联验收会话');
  await until('同会话配置', () => has('在 ChatNew 打开'));
  await tab('会话列表');
  await byLabel('打开会话：关联验收会话');
  const hasArticleComposer = () => evaluate(`!!document.querySelector('.article-ai-sidebar textarea[aria-label="输入问题"]')?.getClientRects().length`);
  await until('共享消息输入框', hasArticleComposer);
  assert.equal(await evaluate('!!document.querySelector("[aria-label=当前发送模型]")'), false);
  assert.ok(state.articleConversationOpens.length >= 2 && state.articleConversationOpens.every(id => id === 'conversation-r1'));
  assert.equal(state.aiSubmits, 0);
  checks.push('shared-directory-settings-and-messages-without-submission');
  const chatLayout = () => evaluate(`(() => {
    const sidebar = document.querySelector('.article-ai-sidebar');
    const model = sidebar.querySelector('.article-ai-model').getBoundingClientRect();
    const tabs = sidebar.querySelector('[role=tablist]').getBoundingClientRect();
    const messages = sidebar.querySelector('.ainew-messages');
    const list = messages.getBoundingClientRect();
    const composer = sidebar.querySelector('.ainew-composer').getBoundingClientRect();
    const drawer = sidebar.closest('.ant-drawer-body');
    const outerScroll = [];
    for (let node = messages.parentElement; node; node = node.parentElement) outerScroll.push(node.scrollTop);
    return {
      modelTop: model.top, tabsTop: tabs.top, composerBottom: composer.bottom,
      visible: model.top >= 0 && tabs.bottom <= list.top + 1 && list.height > 0 && list.bottom <= composer.top + 1 &&
        composer.height > 0 && composer.bottom <= Math.min(innerHeight, drawer.getBoundingClientRect().bottom) + 1,
      x: Math.round(list.left + list.width / 2), y: Math.round(list.top + list.height / 2),
      scrollTop: messages.scrollTop, scrollRange: messages.scrollHeight - messages.clientHeight,
      outerScroll,
    };
  })()`);
  const checkChatScroll = async () => {
    await until('消息历史可滚动', async () => (await chatLayout()).scrollRange > 700);
    await evaluate(`(() => {
      const messages = document.querySelector('.article-ai-sidebar .ainew-messages');
      messages.scrollTop = messages.scrollHeight;
    })()`);
    const before = await chatLayout();
    assert.ok(before.visible, JSON.stringify(before));
    await call('Input.dispatchMouseEvent', {type: 'mouseWheel', x: before.x, y: before.y, deltaX: 0, deltaY: -320});
    const after = await until('滚动消息历史', async () => {
      const current = await chatLayout();
      return current.scrollTop < before.scrollTop - 100 && current;
    });
    assert.ok(after.visible, JSON.stringify(after));
    for (const key of ['modelTop', 'tabsTop', 'composerBottom', 'outerScroll']) assert.deepEqual(after[key], before[key], key);
  };
  await checkChatScroll();
  checks.push('article-ai-desktop-scrolls-only-messages');
  const composerRows = () => evaluate(`(() => {
    const composer = document.querySelector('.article-ai-sidebar .ainew-composer');
    const rows = Array.from(composer.querySelectorAll('.ainew-compose-row'), row => {
      const rect = row.getBoundingClientRect();
      const controls = Array.from(row.children, control => control.getBoundingClientRect());
      const centers = controls.map(control => control.top + control.height / 2);
      return {
        count: controls.length, singleLine: Math.max(...centers) - Math.min(...centers) <= 1,
        fillsRow: Math.max(...controls.map(control => control.right)) >= rect.right - 1,
        smallestSelect: Math.min(...Array.from(row.querySelectorAll(':scope > .ant-select'), select => select.getBoundingClientRect().width)),
        overflow: row.scrollWidth - row.clientWidth, scrollLeft: row.scrollLeft,
        x: Math.round(rect.left + rect.width / 2), y: Math.round(rect.top + rect.height / 2),
      };
    });
    return {rows, text: composer.innerText};
  })()`);
  const checkComposerRows = async () => {
    const {rows, text} = await composerRows();
    assert.equal(rows.length, 2);
    assert.ok(rows.every(row => row.count >= 2 && row.singleLine && row.fillsRow && row.smallestSelect >= 125), JSON.stringify(rows));
    assert.doesNotMatch(text, /本次不附正文|请选择模型和兼容预算/);
    return rows;
  };
  await checkComposerRows();
  await call('Emulation.setDeviceMetricsOverride', {width: 1100, height: 900, deviceScaleFactor: 1, mobile: false});
  await until('窄侧栏的两行发送控件均可横向滚动', async () => (await composerRows()).rows.every(row => row.overflow > 10));
  const narrowComposer = await checkComposerRows();
  for (const [index, row] of narrowComposer.entries()) {
    await call('Input.dispatchMouseEvent', {type: 'mouseWheel', x: row.x, y: row.y, deltaX: 260, deltaY: 0});
    await until('横向滚动发送控件', async () => (await composerRows()).rows[index].scrollLeft > row.scrollLeft + 5);
  }
  checks.push('article-ai-composer-rows-scroll-horizontally');
  await call('Emulation.setDeviceMetricsOverride', {width: 390, height: 844, deviceScaleFactor: 1, mobile: false});
  await until('窄屏保持原消息容器', () => evaluate(`document.querySelector('.article-ai-mobile-drawer [aria-modal=true] [aria-label="聊天内容"]')?.getBoundingClientRect().width > 250`));
  await checkChatScroll();
  await checkComposerRows();
  assert.equal(await evaluate('document.querySelectorAll("[aria-label=聊天内容]").length'), 1);
  checks.push('same-article-chat-on-narrow-screen', 'article-ai-mobile-scrolls-only-messages');
  await navigate(url + '/?articleId=article-r1-demo&aiConversation=conversation-r1');
  await until('按会话直达窄屏消息', hasArticleComposer);
  checks.push('article-deep-link-restores-authorized-conversation');
  await call('Emulation.setDeviceMetricsOverride', {width: 1365, height: 900, deviceScaleFactor: 1, mobile: false});
  await tab('会话配置');
  await click('在ChatNew打开');
  await until('实际 ChatNew 显示来源', () => has('返回文章'));
  assert.equal(await evaluate(`(() => {
    const toolbar = document.querySelector('[aria-label="聊天操作"]');
    const back = toolbar?.querySelector('button[title="关联验收会话"]')?.getBoundingClientRect();
    const refresh = Array.from(toolbar?.querySelectorAll('button') ?? []).find(button => button.textContent === '刷新历史')?.getBoundingClientRect();
    return !!back && !!refresh && Math.abs(back.top - refresh.top) <= 1 &&
      Math.abs(toolbar.getBoundingClientRect().right - parseFloat(getComputedStyle(toolbar).paddingRight) - back.right) <= 1;
  })()`), true);
  await byLabel('收起聊天操作');
  await until('聊天操作整行收起', () => evaluate(`(() => {
    const toolbar = document.querySelector('[aria-label="聊天操作"]');
    return toolbar?.childElementCount === 1 && !!toolbar.querySelector('[aria-label="展开聊天操作"]') &&
      getComputedStyle(toolbar).position === 'absolute';
  })()`));
  await byLabel('展开聊天操作');
  checks.push('article-return-aligned-at-end-of-chat-toolbar', 'article-return-collapses-with-chat-toolbar');
  await until('无前端开关时 ChatNew 按后端能力启用共享输入区', () => evaluate(
    `['助手使用方式', '工具使用方式'].every(label => document.querySelector('[aria-label="' + label + '"]'))`));
  await click('返回文章·关联验收会话');
  await until('返回文章直接恢复原会话', hasArticleComposer);
  assert.equal(state.aiSubmits, 0);
  checks.push('same-conversation-round-trip-through-chatnew');
  state.mode = 'legacy';
  await navigate(url + '/?articleId=article-r1-demo&aiConversation=linked');
  await until('新链接在关闭时保留提示', () => has('文章工作台未启用'));
  assert.equal(await has('旧入口夹具'), false);
  await click('返回主页');
  await until('返回主页后清除文章会话链接', () => evaluate(`!location.search.includes('articleId=') && !location.search.includes('aiConversation=')`));
  checks.push('modern-link-does-not-enter-legacy');
  await navigate(url + '/?articleId=42');
  await until('历史数字链接也显示工作台未启用', () => has('文章工作台未启用'));
  assert.equal(state.legacyCalls, 0);
  checks.push('numeric-link-does-not-enter-legacy');

  state.mode = 'shared-chat';
  state.thinkingScenario = true;
  state.thinkingStage = 0;
  await evaluate(`(() => {
    const config = {tenantId: 'tenant-r1', workspaceId: 'workspace-shared', bindingId: 'deepseek', bindingVersion: 'v1',
      capabilityId: 'text', capabilityVersion: 'v1', budgetRef: 'budget', maxInputTokens: 4096, maxOutputTokens: 512,
      timeoutSeconds: 60, temperature: null, topP: null};
    const save = (store, kind, target) => store.setItem('arte.ainew.' + kind + '.v1.' +
      encodeURIComponent(JSON.stringify(['writer', config.tenantId, config.workspaceId, target])),
      JSON.stringify({schemaVersion: 1, value: config}));
    save(localStorage, 'configuration', 'conversation-r1');
    save(sessionStorage, 'article-sidebar-chat-config', 'article-r1-demo');
  })()`);
  const chatUrl = url + '/AI/ChatNew?articleConversation=conversation-r1&tenantId=tenant-r1&workspaceId=workspace-shared';
  const thinkingButton = (label, action = 'click') => until(label, () => evaluate(`(() => {
    const button = document.querySelector('button[aria-label=' + CSS.escape(${JSON.stringify(label)}) + ']');
    if (!button?.getClientRects().length || button.disabled) return false;
    button.${action}();
    return true;
  })()`));
  await navigate(chatUrl);
  await thinkingButton('思考：关闭', 'focus');
  await call('Input.dispatchKeyEvent', {
    type: 'keyDown',
    key: 'ArrowDown',
    code: 'ArrowDown',
    windowsVirtualKeyCode: 40
  });
  await call('Input.dispatchKeyEvent', {type: 'keyUp', key: 'ArrowDown', code: 'ArrowDown', windowsVirtualKeyCode: 40});
  await until('思考菜单展示实际值域', () => evaluate(`(() => {
    const items = [...document.querySelectorAll('[role=menuitemradio], [role=menuitem]')].filter(el => el.getClientRects().length);
    return items.map(el => el.textContent.trim()).join(',') === '关闭,低,高,最高';
  })()`));
  await evaluate(`[...document.querySelectorAll('[role=menuitemradio], [role=menuitem]')].find(el => el.textContent.trim() === '低').click()`);
  await thinkingButton('思考：低', 'focus');
  assert.equal(state.aiSubmits, 0);
  await evaluate(`document.querySelector('[aria-label="输入问题"]').focus()`);
  await call('Input.insertText', {text: '首期思考验收问题'});
  await byLabel('发送');
  await until('本轮思考强度固定到预检与发送', () => state.preflightEffort === 'low' && state.sentEffort === 'low');
  await until('无思考片段时等待', () => has('等待模型回复…'));
  assert.equal(await evaluate('!!document.querySelector(".ainew-thinking")'), false);
  state.thinkingStage = 1;
  const thoughtExpanded = () => evaluate(`document.querySelector('.ainew-thinking-toggle')?.getAttribute('aria-expanded')`);
  await until('正文前思考展开、断线补读', async () => state.thinkingDisconnected &&
    (state.thinkingReads > 0 || state.thinkingConnections > state.thinkingDisconnected) &&
    await thoughtExpanded() === 'true' && await has('独立思考😀。'));
  assert.equal(await has('独立正文已生成。'), false);
  state.thinkingStage = 2;
  await until('正文独立流式展示', () => has('独立正文已生成。'));
  assert.equal(await thoughtExpanded(), 'true');
  assert.equal(await evaluate(`!!(document.querySelector('.ainew-thinking').compareDocumentPosition(
    document.querySelector('.ainew-thinking + div')) & Node.DOCUMENT_POSITION_FOLLOWING)`), true);
  state.thinkingStage = 3;
  await until('终态自动折叠并清理本轮选择', async () => await thoughtExpanded() === 'false' &&
    await evaluate(`!!document.querySelector('button[aria-label="思考：关闭"]')`));
  assert.equal(await has('独立正文已生成。'), true);
  assert.equal(state.aiSubmits, 1);
  checks.push('thinking-native-options-and-preflight', 'thinking-stream-reconnect-answer-first-fold-at-terminal');

  await navigate(chatUrl);
  await until('刷新后历史默认折叠', async () => await thoughtExpanded() === 'false');
  await evaluate(`document.querySelector('.ainew-thinking-toggle').click()`);
  await until('按需展开已授权历史', () => has('独立思考😀。'));
  state.thinkingDenied = true;
  await evaluate(`window.dispatchEvent(new Event('focus'))`);
  await until('权限撤销清除思考', () => evaluate('!document.querySelector(".ainew-thinking")'));
  assert.equal(await has('独立正文已生成。'), true);
  state.thinkingDenied = false;
  checks.push('thinking-history-reload-and-revocation');

  await call('Emulation.setDeviceMetricsOverride', {width: 390, height: 844, deviceScaleFactor: 1, mobile: false});
  await navigate(url + '/?articleId=article-r1-demo&aiConversation=conversation-r1');
  await until('文章侧栏复用终态思考', async () => await hasArticleComposer() && await thoughtExpanded() === 'false');
  await thinkingButton('思考：关闭', 'focus');
  await until('窄屏发送按钮保持可见', () => evaluate(`(() => {
    const button = document.querySelector('.article-ai-sidebar button[aria-label="发送"]');
    const rect = button.getBoundingClientRect();
    const thought = document.querySelector('.article-ai-sidebar button[aria-label="思考：关闭"]');
    const thoughtRect = thought.getBoundingClientRect();
    return thoughtRect.width > 0 && thoughtRect.left >= 0 && thoughtRect.right <= rect.left &&
      rect.width > 0 && rect.right <= innerWidth &&
      !button.closest('.ainew-compose-scroll') && !thought.closest('.ainew-compose-scroll');
  })()`));
  await thinkingButton('思考：关闭');
  await until('文章窄屏菜单没有裁切', () => evaluate(`(() => {
    const menu = [...document.querySelectorAll('[role=menu]')].find(x => x.getClientRects().length && x.textContent.includes('最高'));
    if (!menu) return false;
    const rect = menu.getBoundingClientRect();
    return rect.left >= 0 && rect.top >= 0 && rect.right <= innerWidth && rect.bottom <= innerHeight &&
      getComputedStyle(menu.closest('.ant-dropdown')).opacity === '1';
  })()`));
  await screenshot('thinking-sidebar-390.png');
  assert.equal(state.aiSubmits, 1);
  assert.deepEqual(pageErrors, []);
  checks.push('thinking-shared-in-article-390px');

  state.runThinkingScenario = true;
  state.runThinkingStage = 0;
  await call('Emulation.setDeviceMetricsOverride', {width: 1365, height: 900, deviceScaleFactor: 1, mobile: false});
  await navigate(chatUrl);
  const runThought = text => evaluate(`document.querySelector('.ainew-tool-chat .ainew-thinking')?.innerText.includes(${JSON.stringify(text)}) ?? false`);
  const runExpanded = () => evaluate(`document.querySelector('.ainew-tool-chat .ainew-thinking-toggle')?.getAttribute('aria-expanded')`);
  await until('ChatNew 无思考片段时显示等待', () => runThought('正在等待模型输出'));
  state.runThinkingStage = 1;
  await until('Run 思考断线补读', async () => state.runThinkingDropped && state.runThinkingReads > 0 && await runThought('第一轮工具前的思考。'));
  state.runThinkingStage = 2;
  await until('Run 审批暂停保留思考', async () => await has('等待人工确认／审批') && await runExpanded() === 'true' && await runThought('第一轮工具前的思考。'));
  state.runThinkingStage = 3;
  await until('Run 第二轮与正文预览并存', async () => await runThought('第二轮生成前的思考。') && await has('工具 Run 正文预览。'));
  state.runThinkingStage = 4;
  await until('Run 终态自动折叠', async () => await runExpanded() === 'false' && await has('工具 Run 最终正文。'));
  checks.push('chatnew-run-thinking-reconnect-approval-terminal');

  await call('Emulation.setDeviceMetricsOverride', {width: 390, height: 844, deviceScaleFactor: 1, mobile: false});
  await navigate(url + '/?articleId=article-r1-demo&aiConversation=conversation-r1');
  await until('文章侧栏读取 Run 终态', async () => await hasArticleComposer() && await runExpanded() === 'false');
  await evaluate(`document.querySelector('.article-ai-sidebar .ainew-tool-chat .ainew-thinking-toggle').click()`);
  await until('文章侧栏展开两轮原始展示快照', async () => await runThought('第一轮工具前的思考。') && await runThought('第二轮生成前的思考。'));
  assert.equal(await evaluate(`(() => {
    const region = document.querySelector('.article-ai-sidebar .ainew-thinking-body');
    return region.getBoundingClientRect().right <= innerWidth && region.tabIndex === 0;
  })()`), true);
  state.thinkingDenied = true;
  await evaluate(`window.dispatchEvent(new Event('focus'))`);
  await until('文章侧栏按当前权限清除 Run 各轮思考', async () => !await runThought('第一轮工具前的思考。') && !await runThought('第二轮生成前的思考。'));
  assert.equal(await has('工具 Run 最终正文。'), true);
  assert.equal(state.aiSubmits, 1);
  assert.deepEqual(pageErrors, []);
  checks.push('article-run-thinking-390px-history-and-revocation');
  const report = {
    scope: 'Chrome / production ArticleWritingEntry, ArticleWritingPage, Tiptap and ChatNew / synthetic HTTP',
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
    aiState: socket?.readyState === WebSocket.OPEN ? await evaluate(`({
      path: location.pathname,
      toggle: [...document.querySelectorAll('aside button')].find(button => button.textContent.trim() === 'AI')?.outerHTML,
      drawer: document.querySelector('.ant-drawer-section')?.getAttribute('aria-labelledby'),
      tabs: [...document.querySelectorAll('[role=tab]')].map(tab => tab.textContent.trim()),
    })`).catch(() => null) : null,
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
