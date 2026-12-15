import assert from 'node:assert/strict';
import {spawn} from 'node:child_process';
import {mkdtemp, readFile, rm} from 'node:fs/promises';
import {tmpdir} from 'node:os';
import {join} from 'node:path';
import {startArticleFixture} from './server.mjs';

const originalId = 'original-a';
const originalChat = 'chat-a';
const copyChat = 'chat-b';
const originalTitle = 'RAG 基础';
const copyTitle = 'RAG 汇总';
const mixedAnswer = '结合 RAG 基础与 RAG 汇总的回答';
const ordinaryChat = 'chat-ordinary';
const preparedChat = 'chat-prepared';
const adoptAtCursor = process.env.ARTICLE_AC8_ADOPT_AT_CURSOR === '1';
const time = new Date().toISOString();
const ordinaryMessageTime = '2024-12-15T05:19:42Z';
const ordinaryDateSelector = `[data-conversation-id="${ordinaryChat}"] .ai-directory-date`;
const digest = 'a'.repeat(64);
const records = new Map([
  [originalChat, [{question: 'A 的历史提问', answer: 'A 的历史回答'}]],
  [ordinaryChat, [{question: '本文普通提问', answer: '本文普通回答'}]],
]);
const submissions = [];
const creates = [];
const historyReads = [];
let archiveFailedOnce = false;
let staleArchivedResult = false;
let completeConversationCreation;
let adopted, proposal, archived;
const ref = id => ({resourceType: 'article', resourceId: id, version: '1', contentDigest: digest});
const source = (id, citationId) => ({resource: ref(id), citationId, excerptDigest: digest});
const candidate = (id, index) => ({kind: 'INVOCATION', executionId: `${id}-execution-${index}`});
const turnId = (id, index) => `${id}-turn-${index}`;
const resultRef = (id, index) => ({
  resultId: `result-${id}-${index}`, resultType: 'GENERATION', schemaVersion: 1, contentDigest: digest, partial: false,
});
const chatTitle = id => id === originalChat ? '原文讨论' : id === ordinaryChat ? '本文普通会话'
  : id === preparedChat ? '本文提问草稿' : '副本讨论';
const chat = id => ({
  conversationId: id, title: chatTitle(id), version: records.get(id).length, chatProfile: null, resources: [],
  publicChatCommands: true, state: 'ACTIVE', createdAt: time, updatedAt: time,
});
const status = (id, index) => ({
  invocationId: candidate(id, index).executionId,
  kind: 'GENERATION',
  conversation: {conversationId: id, turnId: turnId(id, index)},
  state: 'SUCCEEDED',
  blocksConversation: false,
  version: 2,
  budgetState: 'SETTLED',
  resultAvailable: true,
  acceptedAt: time,
  updatedAt: time,
});
const result = (id, index) => ({
  kind: 'GENERATION', invocationId: candidate(id, index).executionId,
  result: {
    value: {
      resultId: `model-response-${id}-${index}`,
      complete: true,
      model: {providerId: 'fixture', modelId: 'text', revision: null},
      finishReason: 'STOP',
      outputs: [{
        messageId: `answer-${id}-${index}`, role: 'ASSISTANT', content: [{text: records.get(id)[index].answer}],
        toolCalls: [], toolCallId: null
      }],
      usage: {inputTokens: 10, outputTokens: 20},
    }
  },
});

function execution(executionId) {
  const [, id, index] = /^(.+)-execution-(\d+)$/.exec(executionId);
  return [id, Number(index)];
}

const fixture = await startArticleFixture(({
                                             path,
                                             body,
                                             request,
                                             send,
                                             envelope,
                                             article,
                                             detail,
                                             target,
                                             scope,
                                             model,
                                             document
                                           }) => {
  const id = body.conversationId ?? body.intent?.conversationId;
  const reply = value => {
    send(envelope(value));
    return true;
  };
  const origin = chatId => ({
    conversationId: chatId, target: chatId === originalChat ? {scope, articleId: originalId} : target,
    title: chatId === originalChat ? originalTitle : copyTitle, chatProfile: null,
    hasCopiedHistory: chatId === copyChat && !!archived,
  });
  switch (path) {
    case '/arte/article/articles/locate':
    case '/arte/article/articles/get':
      if (body.articleId !== target.articleId) return false;
      return reply({...detail(), article: {...article.article, title: copyTitle}});
    case '/arte/article/revisions/list':
      return reply([{
        revisionNo: 1, title: body.target.articleId === originalId ? originalTitle : copyTitle,
        origin: 'CREATE', createdAt: time, createdBy: 'writer', checkpointNames: []
      }]);
    case '/arte/article/revisions/get':
      return reply({
        summary: {revisionNo: 1, title: body.target.articleId === originalId ? originalTitle : copyTitle},
        document: document('固定版本正文'), metadata: article.metadata
      });
    case '/arte/ai/conversation/queryConversationWindow':
    case '/arte/article/ai/conversations/window': {
      const articleDirectory = path.startsWith('/arte/article/');
      if (articleDirectory) {
        assert.equal(body.target.articleId, target.articleId);
        if (typeof body.workspace !== 'boolean') {
          send({code: 'BAD_QUERY', message: '会话范围参数缺失'}, 400);
          return true;
        }
      }
      const visible = [...records.keys()].filter(key => (!articleDirectory || body.workspace === true || key !== originalChat) &&
        chatTitle(key).includes(body.title ?? ''));
      const rows = visible.map(key => ({
        conversationId: key,
        title: chatTitle(key),
        metadataVersion: 1,
        pinned: false,
        previewText: null,
        userMessageCount: records.get(key).length,
        lastMessageGeneratedAt: key === ordinaryChat ? ordinaryMessageTime : null,
        sortActivityAt: time,
        createdAt: time,
        statisticsReady: true,
        titleManuallyEdited: true,
        autoTitleResolved: false
      }));
      return reply({
        pinned: {records: [], nextCursor: null, hasMore: false, total: 0},
        normal: {records: rows, nextCursor: null, hasMore: false, total: rows.length},
        anchorConversationId: null, anchorFallback: false
      });
    }
    case '/arte/article/ai/conversations/origin':
      return reply({link: origin(id)});
    case '/arte/article/ai/conversations/public-create':
      assert.equal(body.target.articleId, target.articleId);
      creates.push(request.headers['idempotency-key']);
      completeConversationCreation = () => {
        completeConversationCreation = undefined;
        records.set(preparedChat, []);
        reply(origin(preparedChat));
      };
      return true;
    case '/arte/ai/configuration/discoverChatOptions':
      return reply({modelOptions: [model]});
    case '/arte/ai/conversation/getConversation':
      return reply(chat(id));
    case '/arte/ai/conversation/getConversationExecutionState':
      return reply({conversationId: id, version: records.get(id).length, activeExecution: null, observedAt: time});
    case '/arte/ai/conversation/queryTurnsOfConversation': {
      const turns = records.get(id).map(({question}, index) => ({
        turnId: turnId(id, index),
        conversationId: id,
        sequence: index + 1,
        parentTurnId: null,
        supersedesTurnId: null,
        userMessage: {
          messageId: `question-${id}-${index}`,
          role: 'USER',
          content: [{text: question}],
          toolCalls: [],
          toolCallId: null
        },
        invocationIds: [candidate(id, index).executionId],
        selectedInvocationId: candidate(id, index).executionId,
        candidates: [candidate(id, index)],
        selectedCandidate: candidate(id, index),
        version: 1,
        createdAt: time,
        updatedAt: time,
      }));
      send({...envelope(null), records: turns, total: turns.length, current: 1, size: 20});
      return true;
    }
    case '/arte/ai/invocation/getInvocationSnapshots':
      return reply(body.invocationIds.map(key => {
        const args = execution(key);
        const storedResultId = staleArchivedResult && args[0] === originalChat && args[1] === 0
          ? 'different-stored-result' : resultRef(...args).resultId;
        return {invocationId: key, status: status(...args), result: result(...args), storedResultId, missing: false};
      }));
    case '/arte/ai/invocation/getInvocationResult':
      return reply(result(...execution(body.invocationId)));
    case '/arte/ai/chat/commands/turn-articles':
      return reply({
        recorded: true, unavailable: false,
        articles: [ref(body.turnId === turnId(originalChat, 0) ? originalId : target.articleId)]
      });
    case '/arte/ai/chat/commands/result-evidence': {
      const args = execution(body.candidate.candidate.executionId);
      const originalOnly = args[0] === originalChat && args[1] === 0;
      const historical = args[0] === originalChat && !originalOnly ? [source(originalId, 'history-a')] : [];
      return reply({
        query: body.candidate,
        result: resultRef(...args),
        executionVersion: 2,
        text: records.get(args[0])[args[1]].answer,
        sources: [originalOnly ? source(originalId, 'direct-a') : source(target.articleId, 'direct-b'), ...historical],
        historySources: historical,
        truncations: [],
        adoption: 'ELIGIBLE'
      });
    }
    case '/arte/ai/chat/commands/send': {
      const {intent} = body;
      assert.equal(intent.resources[0].resourceId, target.articleId);
      assert.equal(intent.resources[0].version, id === originalChat ? '1' : '2');
      submissions.push(body.intent);
      const items = records.get(id);
      const index = items.length;
      items.push({question: intent.text, answer: id === originalChat ? mixedAnswer : 'B 的新生成正文'});
      return reply({
        operationKey: request.headers['idempotency-key'], conversationId: id, state: 'ACCEPTED', kind: 'INVOCATION',
        deadline: time, acceptedAt: time, turnId: turnId(id, index), executionId: candidate(id, index).executionId
      });
    }
    case '/arte/article/ai/chat-proposal/availability':
      assert.equal(body.candidate.conversationId, originalChat);
      assert.equal(body.sourceArticle.articleId, originalId);
      if (body.candidate.turnId === turnId(originalChat, 0)) return reply({actions: [], reason: 'PROPAGATION_DENIED'});
      return reply({actions: ['APPEND', 'INSERT_AT_CURSOR'], reason: null});
    case '/arte/article/ai/chat-proposal/prepare':
      assert.equal(body.locate.sourceArticle.articleId, originalId);
      assert.equal(body.locate.candidate.turnId, turnId(originalChat, 1));
      assert.equal(body.locate.candidate.conversationId, originalChat);
      assert.ok(body.action === 'APPEND' || adoptAtCursor && body.action === 'INSERT_AT_CURSOR');
      if (body.action === 'INSERT_AT_CURSOR') assert.deepEqual(body.insertion, {nodeId: 'paragraph-a', offset: 2});
      proposal = {
        proposalId: 'proposal-b', fixed: {selection: body, expiresAt: new Date(Date.now() + 120000).toISOString()},
        suggestedText: records.get(originalChat)[1].answer,
        originalText: body.action === 'INSERT_AT_CURSOR' ? '初始〔插入位置〕正文' : null
      };
      return reply(proposal);
    case '/arte/article/ai/chat-proposal/adopt': {
      assert.equal(body.target.articleId, target.articleId);
      assert.equal(body.proposalId, proposal.proposalId);
      assert.equal(records.has(copyChat), false);
      adopted = body.target.articleId;
      assert.equal(proposal.fixed.selection.action, adoptAtCursor ? 'INSERT_AT_CURSOR' : 'APPEND');
      article.document = document(adoptAtCursor ? `初始${proposal.suggestedText}正文` : proposal.suggestedText);
      article.article = {...article.article, articleVersion: 2, revisionNo: 2};
      records.set(copyChat, []);
      archived = {
        sourceTitle: originalTitle,
        selected: proposal.fixed.selection.locate.candidate,
        previousOffset: null,
        nextOffset: null,
        messages: records.get(originalChat).map(({question}, index) => ({
          turn: {
            turnId: turnId(originalChat, index), sequence: index + 1, selected: candidate(originalChat, index),
            answers: [{candidate: candidate(originalChat, index), resultId: resultRef(originalChat, index).resultId}]
          },
          question: {
            messageId: `question-${index}`,
            role: 'USER',
            content: [{text: question}],
            toolCalls: [],
            toolCallId: null
          },
        }))
      };
      return reply({
        operationId: 'adopt-copy', status: 1, delivery: 0, value: {
          invocationId: candidate(originalChat, 1).executionId,
          resultVersion: 2,
          resultDigest: digest,
          fragmentDigest: digest,
          documentDigest: digest,
          edited: false,
          destination: 'EDITOR',
          originalTarget: target,
          target,
          articleVersion: 2,
          revisionNo: 2,
          draftId: null,
          draftRevision: null,
          sources: [],
          decision: 'COPY_APPROVED',
          copiedConversationId: copyChat,
        }
      });
    }
    case '/arte/article/ai/chat-proposal/copied-history':
      assert.equal(body.target.articleId, target.articleId);
      historyReads.push(id);
      if (id === ordinaryChat || !archiveFailedOnce) {
        archiveFailedOnce = id === copyChat;
        send({...envelope(null), success: false, code: '503', desc: '复制历史暂时不可用'}, 503);
        return true;
      }
      return reply(archived);
    default:
      return false;
  }
});
fixture.state.mode = 'shared-chat';
const profile = await mkdtemp(join(tmpdir(), 'arte-cross-article-chrome-'));
const chrome = spawn(process.env.ARTICLE_AC8_CHROME ?? '/Applications/Google Chrome.app/Contents/MacOS/Google Chrome',
  ['--headless=new', '--disable-gpu', '--no-first-run', `--user-data-dir=${profile}`, '--remote-debugging-port=0', 'about:blank'],
  {stdio: 'ignore'});
const pending = new Map();
let socket, serial = 0;
const until = async (label, check) => {
  const deadline = Date.now() + 25000;
  while (Date.now() < deadline) {
    const value = await check();
    if (value) return value;
    await new Promise(resolve => setTimeout(resolve, 80));
  }
  throw new Error('等待超时 ' + label);
};
const call = (method, params = {}) => new Promise((resolve, reject) => {
  const id = ++serial;
  pending.set(id, {resolve, reject});
  socket.send(JSON.stringify({id, method, params}));
});
const evaluate = async expression => {
  const value = await call('Runtime.evaluate', {expression, returnByValue: true});
  if (value.exceptionDetails) throw new Error(value.exceptionDetails.exception?.description ?? value.exceptionDetails.text);
  return value.result.value;
};
const click = label => until(label, () => evaluate(`(() => {
  const row = [...document.querySelectorAll('button, [role=tab], [role=menuitem]')].find(el => !el.disabled && el.getClientRects().length &&
    (el.getAttribute('aria-label') === ${JSON.stringify(label)} || el.textContent.trim().replace(/\\s+/g, '').endsWith(${JSON.stringify(label.replace(/\s+/g, ''))})));
  if (!row) return false;
  row.click(); return true;
})()`));
const has = value => evaluate(`document.body.innerText.includes(${JSON.stringify(value)})`);
const expectHoverTooltip = (selector, label) => until(`Tooltip 显示 ${label}`, async () => {
  const point = await evaluate(`(() => {
    const element = document.querySelector(${JSON.stringify(selector)});
    if (!element?.getClientRects().length) return null;
    const bounds = element.getBoundingClientRect();
    const x = bounds.x + bounds.width / 2;
    const y = bounds.y + bounds.height / 2;
    return element.contains(document.elementFromPoint(x, y)) ? {x, y} : null;
  })()`);
  if (!point) return false;
  await call('Input.dispatchMouseEvent', {type: 'mouseMoved', ...point});
  return has(label);
});
const expectOrdinaryDate = () => until('列表显示跨年时间标签', () => evaluate(`(() => {
  const time = document.querySelector(${JSON.stringify(ordinaryDateSelector + ' time')});
  if (!time?.getClientRects().length || time.dateTime !== ${JSON.stringify(ordinaryMessageTime)}) return false;
  return getComputedStyle(time).visibility === 'visible' && time.textContent === '24-12-15';
})()`));
const expectAttachmentMenuColors = async () => {
  const add = 'button[aria-label="添加附件或资料"]';
  await expectHoverTooltip(add, '上传图片');
  await until('添加菜单使用默认文字与图标颜色', () => evaluate(`(() => {
    const trigger = document.querySelector(${JSON.stringify(add)});
    const menu = document.getElementById(trigger?.getAttribute('aria-controls'));
    if (!menu?.getClientRects().length) return false;
    const actions = [...menu.querySelectorAll('button[aria-disabled="false"]')];
    const menuColor = getComputedStyle(menu).color;
    return actions.length > 0 && getComputedStyle(trigger).color !== menuColor &&
      actions.every(action => getComputedStyle(action).color === menuColor &&
        getComputedStyle(action.querySelector('svg')).color === menuColor);
  })()`));
  await call('Input.dispatchMouseEvent', {type: 'mouseMoved', x: 1, y: 1});
};
try {
  const port = await until('Chrome', () => readFile(join(profile, 'DevToolsActivePort'), 'utf8')
    .then(value => Number(value.split('\n')[0])).catch(() => null));
  const tab = await (await fetch(`http://127.0.0.1:${port}/json/new?about:blank`, {method: 'PUT'})).json();
  socket = new WebSocket(tab.webSocketDebuggerUrl);
  await new Promise((resolve, reject) => {
    socket.onopen = resolve;
    socket.onerror = reject;
  });
  socket.onmessage = ({data}) => {
    const message = JSON.parse(String(data));
    if (message.method === 'Runtime.exceptionThrown') console.error(message.params.exceptionDetails);
    const response = pending.get(message.id);
    if (response) {
      pending.delete(message.id);
      if (message.error) response.reject(new Error(message.error.message));
      else response.resolve(message.result);
    }
  };
  await call('Runtime.enable');
  await call('Page.enable');
  await call('Emulation.setDeviceMetricsOverride', {width: 1365, height: 900, deviceScaleFactor: 1, mobile: false});
  await call('Page.navigate', {url: fixture.url + '/?articleId=article-r1-demo&colorTextTertiary=%23a8a8a8'});
  await until('B 已打开', () => evaluate("!!document.querySelector('.tiptap[contenteditable=true]')"));
  await evaluate(`(() => {
    const value = {tenantId: 'tenant-r1', workspaceId: 'workspace-shared', bindingId: 'deepseek', bindingVersion: 'v1',
      capabilityId: 'text', capabilityVersion: 'v1', budgetRef: 'budget', maxInputTokens: 4096, maxOutputTokens: 512,
      timeoutSeconds: 60, temperature: null, topP: null};
    const key = (kind, id) => 'arte.ai.' + kind + '.v1.' +
      encodeURIComponent(JSON.stringify(['writer', value.tenantId, value.workspaceId, id]));
    const config = JSON.stringify({schemaVersion: 1, value});
    localStorage.setItem(key('configuration', 'chat-a'), config);
    localStorage.setItem(key('recentConfiguration', ''), config);
  })()`);
  await click('AI');
  await click('会话列表');
  await expectOrdinaryDate();
  await expectHoverTooltip(ordinaryDateSelector, '2024-12-15 13:19:42');
  const ordinaryMenuLabel = '会话操作：本文普通会话';
  await click(ordinaryMenuLabel);
  await until('更多菜单打开时隐藏完整时间提示', () => evaluate(`(() => {
    const shown = selector => [...document.querySelectorAll(selector)].some(element =>
      element.getClientRects().length && getComputedStyle(element).visibility === 'visible');
    return shown('.ai-directory-menu [role="menuitem"]') && !shown('[role="tooltip"]');
  })()`));
  await click(ordinaryMenuLabel);
  await call('Emulation.setTouchEmulationEnabled', {enabled: true});
  await until('启用触屏模式', () => evaluate("matchMedia('(hover: none)').matches"));
  await expectOrdinaryDate();
  await call('Emulation.setTouchEmulationEnabled', {enabled: false});
  await call('Input.dispatchMouseEvent', {type: 'mouseMoved', x: 1, y: 1});
  await click('打开会话：本文普通会话');
  await until('普通会话的历史回答正常出现', () => has('本文普通回答'));
  assert.equal(historyReads.includes(ordinaryChat), false);
  assert.equal(await has('暂时无法查看此会话的复制历史。'), false);
  await click('会话列表');
  const scopeLabel = '只显示当前文章会话';
  const scopeSelector = `button[aria-label="${scopeLabel}"]`;
  const createSelector = 'button[aria-label="为本文新建会话"]';
  const searchSelector = 'input[aria-label="搜索会话"]';
  await evaluate(`document.querySelector('${searchSelector}').focus()`);
  await call('Input.insertText', {text: '原文'});
  const scopeState = () => evaluate(`(() => {
    const button = document.querySelector('${scopeSelector}');
    const icon = button?.querySelector('[data-icon="file-done"]');
    const createButton = document.querySelector('${createSelector}');
    const createIcon = createButton?.querySelector('[data-icon="plus-square"]');
    const search = document.querySelector('${searchSelector}')?.closest('.ant-input-affix-wrapper');
    const directory = button?.closest('.ai-directory');
    if (!icon || !createIcon || !search || !directory) return null;
    const bounds = button.getBoundingClientRect();
    const searchBounds = search.getBoundingClientRect();
    const scopeIconBounds = icon.getBoundingClientRect();
    const createIconBounds = createIcon.getBoundingClientRect();
    const directoryBounds = directory.getBoundingClientRect();
    const style = getComputedStyle(button);
    const createStyle = getComputedStyle(createIcon);
    const visibleBorder = style => style.borderTopStyle !== 'none' && style.borderTopWidth !== '0px' && style.borderTopColor !== 'rgba(0, 0, 0, 0)';
    return {pressed: button.getAttribute('aria-pressed'), text: button.textContent.trim(),
      color: getComputedStyle(icon).color, createColor: createStyle.color, createStroke: createStyle.stroke,
      hasBorder: visibleBorder(style), createHasBorder: visibleBorder(getComputedStyle(createButton)),
      width: bounds.width, iconWidth: scopeIconBounds.width,
      createWidth: createButton.getBoundingClientRect().width, createIconWidth: createIconBounds.width,
      gaps: [searchBounds.left - directoryBounds.left, scopeIconBounds.left - searchBounds.right,
        createIconBounds.left - scopeIconBounds.right, directoryBounds.right - createIconBounds.right]};
  })()`);
  const articleScope = await until('显示本文范围图标', scopeState);
  assert.equal(articleScope.pressed, 'true');
  assert.equal(articleScope.text, '');
  assert.equal(articleScope.color, 'rgb(100, 189, 137)');
  assert.equal(articleScope.createColor, articleScope.color);
  assert.equal(articleScope.createStroke, 'none');
  assert.equal(articleScope.createHasBorder, false);
  assert.equal(articleScope.hasBorder, false);
  const iconWidth = Math.round(articleScope.iconWidth);
  assert.equal(iconWidth, Math.round(articleScope.createIconWidth));
  assert.ok(Math.round(articleScope.width) >= iconWidth);
  assert.ok(Math.round(articleScope.createWidth) >= iconWidth);
  assert.deepEqual(articleScope.gaps.map(Math.round), [12, 9, 9, 12]);
  await expectHoverTooltip(createSelector, '创建新会话');
  await expectHoverTooltip(scopeSelector, scopeLabel);
  await click(scopeLabel);
  await expectHoverTooltip(scopeSelector, '显示本空间会话');
  const spaceScope = await scopeState();
  assert.equal(spaceScope.pressed, 'false');
  assert.equal(spaceScope.text, '');
  assert.equal(spaceScope.color, 'rgb(168, 168, 168)');
  assert.equal(spaceScope.createColor, articleScope.createColor);
  assert.equal(spaceScope.hasBorder, false);
  assert.equal(Math.round(spaceScope.iconWidth), iconWidth);
  assert.equal(await evaluate(`document.querySelector('${searchSelector}').value`), '原文');
  await until('本空间出现 A', () => has('原文讨论'));
  await until('双击原会话行', () => evaluate(`(() => {
    const open = document.querySelector('[aria-label="打开会话：原文讨论"]');
    const row = open?.closest('li');
    if (!row) return false;
    row.dispatchEvent(new MouseEvent('dblclick', {bubbles: true, detail: 2})); return true;
  })()`));
  await until('仍在侧栏的 A 历史回答', () => has('A 的历史回答'));
  await click('查看资料');
  await until('原回答的资料显示 RAG 基础', async () =>
    await has('引用文章 · 1 篇') && await has(originalTitle) && await has('提问附带'));
  await click('修订 1');
  await until('历史固定修订可预览', () => has('固定版本正文'));
  await call('Input.dispatchKeyEvent', {type: 'keyDown', key: 'Escape', code: 'Escape', windowsVirtualKeyCode: 27});
  await call('Input.dispatchKeyEvent', {type: 'keyUp', key: 'Escape', code: 'Escape', windowsVirtualKeyCode: 27});
  await until('默认引用 B，提示位于输入框上方', () => evaluate(`(() => {
    const composer = document.querySelector('.article-ai-sidebar .ai-composer');
    const notice = composer?.querySelector('.ai-composer-status');
    const close = notice?.querySelector('[aria-label="关闭会话引用提示"]');
    return !!close && notice.innerText.includes('本轮引用《RAG 汇总》') &&
      close.getBoundingClientRect().width > 0 && notice.getBoundingClientRect().bottom < composer.getBoundingClientRect().top;
  })()`));
  await click('关闭会话引用提示');
  await until('关闭提示后仍选中 B', async () =>
    !(await has(`本轮引用《${copyTitle}》`)) && await evaluate(`!!document.querySelector(
      '.article-ai-sidebar .ai-composer-attachments [aria-label="移除文章 · ${copyTitle}"]')`));
  await expectAttachmentMenuColors();
  const textarea = '.article-ai-sidebar textarea[aria-label="输入问题"]';
  await evaluate(`document.querySelector('${textarea}').focus()`);
  await call('Input.insertText', {text: '请对照副本 B'});
  await click('发送');
  await until('A 的新回答', () => has(mixedAnswer));
  assert.equal(submissions[0].conversationId, originalChat);
  assert.equal(submissions[0].historyMode, 'DEFAULT');
  assert.equal(creates.length, 0);
  const answerAction = (text, label) => until(`在指定回答点击${label}`, () => evaluate(`(() => {
    const answer = [...document.querySelectorAll('.article-ai-sidebar .ai-answer')]
      .find(row => row.innerText.includes(${JSON.stringify(text)}));
    const button = answer?.querySelector('[aria-label="${label}"]');
    if (!button || button.disabled) return false;
    button.click();
    return true;
  })()`));
  const adoptAnswer = text => answerAction(text, '采纳到本文正文');
  await answerAction(mixedAnswer, '查看资料');
  await until('新回答展示两篇实际资料', async () =>
    await has('引用文章 · 2 篇') && await has('由会话历史带入') && await has(originalTitle) && await has(copyTitle));
  const closePreview = () => until('关闭采纳弹窗', () => evaluate(`(() => {
    const button = [...document.querySelectorAll('.ant-modal-close')].find(node => node.getClientRects().length);
    if (!button) return false;
    button.click();
    return true;
  })()`));
  await adoptAnswer('A 的历史回答');
  await until('只引用 A 的旧回答阻止采纳', () => has(`此回答使用了《${originalTitle}》的资料，未引用本文，无法采纳到本文。`));
  await click('在本文新建会话并带入问题');
  await until('创建请求已发出', () => !!completeConversationCreation);
  const pendingCreateButton = 'button[aria-label="确认原创建操作"]';
  await until('请求期间加号加载且不可用', () => evaluate(`(() => {
    const button = document.querySelector('${pendingCreateButton}');
    return button?.disabled && button.getAttribute('aria-busy') === 'true';
  })()`));
  await evaluate(`document.querySelector('${pendingCreateButton}').click()`);
  assert.equal(creates.length, 1);
  completeConversationCreation();
  await until('一次点击后直接进入本文会话并带入原问题', () => evaluate(`document.querySelector('${textarea}')?.value === 'A 的历史提问' &&
    document.body.innerText.includes('会话：本文提问草稿') &&
    !!document.querySelector('.article-ai-sidebar [aria-label="移除文章 · ${copyTitle}"]')`));
  assert.equal(creates.length, 1);
  assert.equal(submissions.length, 1);
  assert.equal(records.has(copyChat), false);
  assert.equal(adopted, undefined);
  await click('会话列表');
  await click('打开会话：原文讨论');
  await until('返回 A 的会话继续检查原来的回答', () => has(mixedAnswer));
  const chooseAdoptionAction = async label => {
    await until('采纳方式可选', () => evaluate(`(() => {
      const selector = document.querySelector('[aria-label="采纳方式"]');
      if (!selector?.getClientRects().length) return false;
      selector.focus();
      return true;
    })()`));
    await call('Input.dispatchKeyEvent', {
      type: 'keyDown',
      key: 'ArrowDown',
      code: 'ArrowDown',
      windowsVirtualKeyCode: 40
    });
    await call('Input.dispatchKeyEvent', {
      type: 'keyUp',
      key: 'ArrowDown',
      code: 'ArrowDown',
      windowsVirtualKeyCode: 40
    });
    await until(`选中采纳方式 ${label}`, () => evaluate(`(() => {
      const item = [...document.querySelectorAll('.ant-select-item-option')]
        .find(node => node.getClientRects().length && node.textContent.trim() === ${JSON.stringify(label)});
      if (!item) return false;
      item.click();
      return true;
    })()`));
    await click('预览提案');
  };
  await adoptAnswer(mixedAnswer);
  await until('先选采纳方式', () => has('选择采纳方式'));
  assert.equal(proposal, undefined);
  assert.equal(await has('直接采纳'), false);
  await chooseAdoptionAction('追加到正文末尾');
  await until('选定方式后显示双来源回答预览', () => has(`确认后将在《${copyTitle}》保留一份来自《${originalTitle}》的会话历史。`));
  assert.equal(await has('回答的资料来源或目标文章的权限不允许采纳。'), false);
  await closePreview();
  assert.equal(records.has(copyChat), false);
  assert.equal(adopted, undefined);
  if (adoptAtCursor) await until('将正文光标放在段落中间', () => evaluate(`(() => {
    const editor = document.querySelector('.tiptap')?.editor;
    let position;
    editor?.state.doc.descendants((node, index) => {
      if (node.attrs.nodeId === 'paragraph-a') position = index + 3;
    });
    return position !== undefined && editor.commands.setTextSelection(position);
  })()`));
  await adoptAnswer(mixedAnswer);
  await chooseAdoptionAction(adoptAtCursor ? '插入到当前光标位置' : '追加到正文末尾');
  if (adoptAtCursor) await until('预览固定插入位置', () => has('初始〔插入位置〕正文'));
  await click('直接采纳');
  const expected = adoptAtCursor ? `初始${mixedAnswer}正文` : mixedAnswer;
  await until('B 正文生效', () => evaluate(`document.querySelector('.tiptap')?.innerText.includes(${JSON.stringify(expected)})`));
  assert.equal(adopted, 'article-r1-demo');
  const archivedVisible = () => evaluate(`(() => {
    const history = document.querySelector('[aria-label="复制的会话历史"]');
    return !!history && history.innerText.includes('A 的历史回答') && history.innerText.includes(${JSON.stringify(mixedAnswer)}) &&
      history.querySelector('.is-adopted')?.innerText.includes('本次采纳的回答');
  })()`);
  await until('已知有复制历史的会话读取失败时提示', () => has('暂时无法查看此会话的复制历史。'));
  await click('重试');
  await until('打开 B 的会话并保留两轮历史', archivedVisible);
  assert.equal(submissions.length, 1);
  assert.equal(creates.length, 1);
  assert.equal(records.get(copyChat).length, 0);
  // 打开其他会话再返回，确保历史从持久化接口恢复，而非取自采纳弹窗。
  await click('会话列表');
  await click('打开会话：原文讨论');
  await until('切回 A', () => has('会话：原文讨论'));
  await click('会话列表');
  await click('打开会话：副本讨论');
  await until('重新打开 B 保留历史', archivedVisible);
  const reloadCopiedSession = async () => {
    const previousNavigation = await evaluate('performance.timeOrigin');
    await call('Page.reload');
    await until('刷新后的正文已打开', () => evaluate(`performance.timeOrigin !== ${previousNavigation} &&
      !!document.querySelector('.tiptap[contenteditable=true]')`));
    const sidebarVisible = () => evaluate(`!!document.querySelector('.article-ai-sidebar')?.getClientRects().length`);
    if (!await sidebarVisible()) await click('AI');
    await click('消息列表');
  };
  staleArchivedResult = true;
  await reloadCopiedSession();
  await until('已存结果引用不匹配时仅隐藏对应回答', () => evaluate(`(() => {
    const history = document.querySelector('[aria-label="复制的会话历史"]');
    return !!history && history.innerText.includes('该回答已无法读取。') && !history.innerText.includes('A 的历史回答') &&
      history.querySelector('.is-adopted')?.innerText.includes(${JSON.stringify(mixedAnswer)});
  })()`));
  staleArchivedResult = false;
  await reloadCopiedSession();
  await until('刷新浏览器后仍可查看 B 的复制历史', archivedVisible);
  await evaluate(`document.querySelector('${textarea}').focus()`);
  await call('Input.insertText', {text: '从本文会话继续'});
  await click('发送');
  await until('B 可以独立续聊', () => has('B 的新生成正文'));
  assert.equal(submissions[1].conversationId, copyChat);
  assert.equal(records.get(copyChat).length, 1);
  for (const title of [chatTitle(copyChat), chatTitle(ordinaryChat), chatTitle(copyChat), chatTitle(ordinaryChat), chatTitle(copyChat)]) {
    await click('会话列表');
    await click(`配置会话：${title}`);
    const defaultsCount = await until(`已打开 ${title} 的会话配置`, () => evaluate(`(() => {
      const settings = document.querySelector('.article-ai-settings');
      const name = settings?.querySelector('.article-ai-conversation-title');
      if (!name?.getClientRects().length || name.textContent !== ${JSON.stringify(`会话：${title}`)}) return null;
      return [...settings.querySelectorAll('.ai-chat-defaults-actions')].filter(row => row.getClientRects().length).length;
    })()`));
    assert.equal(defaultsCount, 1, `${title} 应只显示一组会话默认值`);
  }
  await call('Page.navigate', {
    url: fixture.url + `/AI/Chat?articleConversation=${copyChat}&tenantId=tenant-r1&workspaceId=workspace-shared`,
  });
  await until('聊天页新建会话图标显示绿色', () => evaluate(`(() => {
    const button = document.querySelector('.ai-directory-header button[aria-label="新建会话"]');
    if (!button?.getClientRects().length || button.disabled) return false;
    const outline = button.querySelector('[data-icon="message"] path:last-child');
    return !!outline && getComputedStyle(outline).fill === 'rgb(100, 189, 137)';
  })()`));
  await expectOrdinaryDate();
  await expectHoverTooltip(ordinaryDateSelector, '2024-12-15 13:19:42');
  await expectAttachmentMenuColors();
  console.log(`PASS browser fixture: the two-source RAG answer can be ${adoptAtCursor ? 'inserted at the cursor' : 'appended'}, and copied history survives reload.`);
} catch (error) {
  if (socket?.readyState === WebSocket.OPEN) {
    console.error(await evaluate('document.body.innerText.slice(-4500)').catch(() => '页面状态不可读取'));
  }
  throw error;
} finally {
  completeConversationCreation?.();
  socket?.close();
  chrome.kill();
  await fixture.server.close();
  await rm(profile, {recursive: true, force: true, maxRetries: 5});
}
