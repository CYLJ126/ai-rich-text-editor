import {compile} from '@tailwindcss/node';
import {Scanner} from '@tailwindcss/oxide';
import {transform as svgComponent} from '@svgr/core';
import {readFile} from 'node:fs/promises';
import {dirname, resolve} from 'node:path';
import {fileURLToPath} from 'node:url';
import {createServer, transformWithEsbuild} from 'vite';

const directory = dirname(fileURLToPath(import.meta.url));
const frontend = resolve(directory, '../..');
const at = '2026-11-12T09:00:00Z';
const scope = {tenantId: 'tenant-r1', workspaceId: 'workspace-shared'};
const secondScope = {tenantId: 'tenant-r1', workspaceId: 'workspace-other'};
const document = text => ({
  schemaVersion: 'article-tiptap-v1', canonicalJson: JSON.stringify({
    type: 'doc', content: [
      {type: 'heading', attrs: {nodeId: 'section-a', level: 2}, content: [{type: 'text', text: '验收章节'}]},
      {type: 'paragraph', attrs: {nodeId: 'paragraph-a'}, content: [{type: 'text', text}]},
    ]
  })
});
const summary = (articleId, scope, title) => ({
  articleId, scope, title, author: 'writer', updatedBy: 'writer', articleVersion: 1, revisionNo: 1, updatedAt: at,
});
const article = {
  article: summary('article-r1-demo', scope, '写作验收文章'),
  metadata: {summary: '', cover: null, articleType: 'generic'}, document: document('初始正文'), characterCount: 4,
};
const other = summary('article-r1-other', secondScope, '另一空间文章');

export async function startArticleFixture(overrideApi) {
  const style = await compile(await readFile(resolve(frontend, 'tailwind.css'), 'utf8'), {
    base: frontend,
    onDependency() {
    }
  });
  const candidates = new Scanner({
    sources: [{
      base: resolve(frontend, 'src'),
      pattern: '**/*.{tsx,ts}',
      negated: false
    }]
  }).scan();
  const css = style.build(candidates);
  const state = {
    mode: 'unavailable',
    loseAcknowledgement: false,
    saves: 0,
    receipts: 0,
    legacyCalls: 0,
    aiSubmits: 0,
    automationAdvances: 0,
    articleConversationOpens: [],
  };
  const receipts = new Map();
  const revisions = [];
  const recordRevision = (origin, title = article.article.title) => revisions.unshift({
    summary: {
      revisionNo: article.article.revisionNo, title, origin, createdBy: 'writer',
      createdAt: at, checkpointNames: []
    },
    metadata: article.metadata, document: article.document,
  });
  recordRevision('CREATE', '初始修订');
  const target = {scope, articleId: article.article.articleId};
  const conversation = {
    conversationId: 'conversation-r1', title: '关联验收会话', version: 1, chatProfile: null,
    resources: [], state: 'ACTIVE', createdAt: at, updatedAt: at
  };
  const link = {target, conversationId: conversation.conversationId, title: conversation.title, chatProfile: null};
  const directoryItem = {
    conversationId: conversation.conversationId, title: conversation.title,
    metadataVersion: 1, pinned: false, previewText: null, userMessageCount: 0, lastMessageGeneratedAt: null,
    sortActivityAt: at, createdAt: at, statisticsReady: true, titleManuallyEdited: true, autoTitleResolved: false,
    executionState: 'PENDING'
  };
  const directoryPage = records => ({records, nextCursor: null, hasMore: false, total: records.length});
  const model = {
    displayName: 'DeepSeek Flash', binding: {type: 'binding', id: 'deepseek', version: 'v1'},
    capability: {type: 'capability', id: 'text', version: 'v1'}, contextWindowTokens: 16384, budgetRefs: ['budget'],
    limits: {
      maxInputTokens: 8192,
      maxOutputTokens: 4096,
      maxInputBytes: 65536,
      maxOutputBytes: 65536,
      maxTimeoutSeconds: 120
    },
    defaults: {maxInputTokens: 4096, maxOutputTokens: 512, timeoutSeconds: 60},
    thinking: {
      configurable: true, options: [{value: 'off', label: '关闭'}, {value: 'low', label: '低'},
        {value: 'high', label: '高'}, {value: 'max', label: '最高'}],
      defaultValue: 'off', visibility: 'TEXT', streaming: true, tools: false, maxOutputTokens: 4096,
    }
  };
  const invocationId = 'thinking-invocation';
  const attemptId = 'thinking-attempt';
  const thought = '独立思考😀。';
  const answer = '独立正文已生成。';
  const status = () => ({
    invocationId, kind: 'GENERATION', conversation: {conversationId: conversation.conversationId, turnId: 'turn-19'},
    blocksConversation: state.thinkingStage < 3,
    state: state.thinkingStage < 3 ? 'RUNNING' : 'SUCCEEDED',
    version: state.thinkingStage < 3 ? 1 : 2, activeAttemptId: attemptId, thinkingEnabled: true,
    budgetState: state.thinkingStage < 3 ? 'RESERVED' : 'SETTLED',
    resultAvailable: state.thinkingStage >= 3, acceptedAt: at, updatedAt: at,
  });
  const result = {
    kind: 'GENERATION', invocationId, result: {
      id: 'think-result', value: {
        complete: true,
        model: {providerId: 'deepseek', modelId: 'deepseek-flash', revision: null},
        finishReason: 'STOP',
        outputs: [{
          messageId: 'think-answer',
          role: 'ASSISTANT',
          content: [{text: answer}],
          toolCalls: [],
          toolCallId: null
        }],
        usage: {inputTokens: 10, outputTokens: 20}
      }
    }
  };
  const thinkingView = () => ({
    invocationId, attemptId, terminal: state.thinkingStage >= 3,
    state: state.thinkingStage >= 3 ? 'COMPLETE' : state.thinkingStage ? 'STREAMING' : 'WAITING',
  });
  const runId = 'thinking-run';
  const modelIds = ['run-model-0', 'run-model-1'];
  const runThoughts = ['第一轮工具前的思考。', '第二轮生成前的思考。'];
  const runStatus = () => {
    const stage = state.runThinkingStage;
    const terminal = stage === 4;
    const approval = stage === 2;
    const roundIndex = stage >= 3 ? 1 : 0;
    return {
      runId, version: stage, state: terminal ? 'SUCCEEDED' : approval ? 'WAITING_APPROVAL' : 'RUNNING',
      checkpoint: {
        roundIndex, phase: terminal ? 'FINISHED' : approval ? 'WAITING_APPROVAL' : 'WAITING_MODEL',
        children: terminal ? [] : approval ? ['approval-child'] : [modelIds[roundIndex]]
      },
      modelSteps: roundIndex + 1, toolSteps: stage >= 2 ? 1 : 0, resultAvailable: terminal,
      cancellationRequested: false, error: null, acceptedAt: at, updatedAt: at,
      thinkingSteps: modelIds.slice(0, roundIndex + 1).map((invocationId, roundIndex) => ({invocationId, roundIndex})),
    };
  };
  const runThinking = id => {
    const round = modelIds.indexOf(id);
    const terminal = state.runThinkingStage >= (round === 0 ? 2 : 4);
    const available = state.runThinkingStage >= (round === 0 ? 1 : 3);
    const view = {
      invocationId: id, attemptId: id + '-attempt', terminal,
      state: !available ? 'WAITING' : terminal ? 'COMPLETE' : 'STREAMING'
    };
    const block = {blockId: id + '-block', blockIndex: 0, kind: 'TEXT', text: runThoughts[round]};
    return {view, block, available};
  };
  const history = Array.from({length: 20}, (_, index) => ({
    turnId: `turn-${index}`, conversationId: conversation.conversationId, sequence: index + 1,
    parentTurnId: null, supersedesTurnId: null,
    userMessage: {
      messageId: `question-${index}`,
      role: 'USER',
      content: [{text: `历史消息 ${index + 1}。${'这是一段用于验证滚动的正文。'.repeat(12)}`}],
      toolCalls: [],
      toolCallId: null,
    },
    invocationIds: [], selectedInvocationId: null, version: 0, createdAt: at, updatedAt: at,
  }));
  const outlineDigest = 'b'.repeat(64);
  const automation = {
    id: 'a'.repeat(64),
    revision: 3,
    intent: {kind: 'DRAFTING', skill: null, target: {version: '2'}, maxCost: {amount: '1', currency: 'CNY'}},
    deadline: at,
    state: 'WAITING_CONFIRMATION',
    next: 'DRAFT',
    perStep: {amount: '0.1', currency: 'CNY'},
    steps: [{kind: 'OUTLINE', invocationId: 'outline', requestDigest: outlineDigest, outputDigest: outlineDigest}],
  };
  const fixed = {target, revisionNo: 1};
  const review = {
    review: {
      id: 'review-1',
      fixed,
      requester: 'writer',
      reviewer: 'reader',
      instruction: '核对固定版本',
      state: 'APPROVED',
      version: 2
    },
    currentRevision: false, reviewerAvailable: true, notes: [],
  };
  const notice = {
    id: 'notice-1', target, title: article.article.title, kind: 'REVIEW_UPDATE', referenceId: 'review-1',
    createdAt: at, readAt: null
  };
  const envelope = data => ({success: true, code: '000000', desc: 'OK', data});
  const failure = desc => ({success: false, code: 'FIXTURE', desc});
  const server = await createServer({
    root: directory,
    configFile: false,
    cacheDir: resolve(frontend, 'node_modules/.vite-article-ac8'),
    esbuild: {jsx: 'automatic'},
    define: {
      'process.env': JSON.stringify({NODE_ENV: 'development', UMI_ENV: 'dev'}),
    },
    resolve: {
      dedupe: ['react', 'react-dom'], alias: {
        '@': resolve(frontend, 'src'), '@root': frontend,
        '@@/exports': resolve(directory, 'umi.ts'), '@@/core/history': resolve(directory, 'umi.ts'),
        '@umijs/max': resolve(directory, 'umi.ts')
      }
    },
    server: {host: '127.0.0.1', port: 0, hmr: false, fs: {allow: [frontend]}},
    plugins: [{
      name: 'article-ac8-fixture',
      enforce: 'pre',
      resolveId(id, importer) {
        if (importer && id.startsWith('.') && id.endsWith('.less') && !id.endsWith('.module.less')) {
          return resolve(dirname(importer), id.replace(/\.less$/, '.module.less'));
        }
      },
      load(id) {
        if (id.endsWith('.module.less')) return readFile(id.replace(/\.module\.less$/, '.less'), 'utf8');
      },
      async transform(code, id) {
        if (id.endsWith('.svg?ac8-component')) {
          const svg = await readFile(id.split('?')[0], 'utf8');
          const jsx = await svgComponent(svg, {
            plugins: ['@svgr/plugin-jsx'],
            exportType: 'named'
          }, {componentName: 'SvgAsset'});
          return transformWithEsbuild(jsx, id + '.jsx', {loader: 'jsx'});
        }
        if (id.endsWith('.tsx')) {
          const next = code.replace(/(import\s+\{\s*ReactComponent[^}]*\}\s+from\s+['"])([^'"]+\.svg)(['"])/g, '$1$2?ac8-component$3');
          return next === code ? undefined : next;
        }
      },
      configureServer(vite) {
        vite.middlewares.use(async (req, res, next) => {
          if (req.url === '/fixture-tailwind.css') {
            res.setHeader('Content-Type', 'text/css');
            return res.end(css);
          }
          if (!req.url?.startsWith('/arte/')) return next();
          const parts = [];
          for await (const part of req) parts.push(part);
          const body = parts.length ? JSON.parse(Buffer.concat(parts).toString()) : {};
          const send = (value, status = 200) => {
            res.writeHead(status, {'Content-Type': 'application/json'});
            res.end(JSON.stringify(value));
          };
          const role = req.headers['x-fixture-account'];
          const writer = role === 'writer';
          const detail = () => ({...article, editable: writer});
          const path = req.url.split('?')[0];
          if (overrideApi?.({
            path,
            body,
            send,
            envelope,
            failure,
            writer,
            request: req,
            detail,
            article,
            target,
            scope,
            model,
            document
          })) return;
          switch (path) {
            case '/arte/article/capabilities':
              return state.mode === 'unavailable' ? send(failure('能力暂不可用'), 503)
                : send(envelope({
                  capabilities: {
                    writing: state.mode !== 'legacy',
                    aiWriting: state.mode === 'writing-ai' || state.mode === 'automation' || state.mode === 'shared-chat',
                    aiSharedChat: state.mode === 'shared-chat',
                    governance: state.mode === 'governance',
                    automation: state.mode === 'automation'
                  }
                }));
            case '/arte/article/session':
              return send(envelope({subjectId: role}));
            case '/arte/article/articles/list':
              return send(envelope({items: writer ? [article.article, other] : [article.article], nextCursor: null}));
            case '/arte/article/articles/locate':
            case '/arte/article/articles/get':
              return body.articleId === article.article.articleId
                ? send(envelope(detail())) : send(failure('文章不可见'), 404);
            case '/arte/article/revisions/list':
              return send(envelope(revisions.map(revision => revision.summary)
                .filter(revision => body.before == null || revision.revisionNo < body.before).slice(0, 50)));
            case '/arte/article/revisions/get': {
              const snapshot = body.target?.articleId === target.articleId &&
                revisions.find(revision => revision.summary.revisionNo === body.revisionNo);
              return snapshot ? send(envelope(snapshot)) : send(failure('修订不可见'), 404);
            }
            case '/arte/article/governance/references/list':
              return send(envelope({incoming: [], outgoing: []}));
            case '/arte/article/governance/templates/list':
              return send(envelope([]));
            case '/arte/article/governance/reviews/list':
              return send(envelope([review]));
            case '/arte/article/governance/reviews/reviewers':
              return send(envelope(['reader']));
            case '/arte/article/governance/maintenance/get':
              return send(envelope(null));
            case '/arte/article/governance/writing/get':
              return send(envelope({
                personalVersion: 0, personal: {enabled: false, muted: false},
                termsVersion: 0, terms: {enabled: false, requireApprovedPublicRevision: false}, canManageTerms: writer
              }));
            case '/arte/article/governance/inbox/list':
              return send(envelope([notice]));
            case '/arte/article/governance/inbox/read':
              if (body.id !== notice.id) return send(failure('通知不存在'), 404);
              notice.readAt = at;
              return send(envelope(true));
            case '/arte/article/articles/save': {
              if (!writer || body.scope?.workspaceId !== scope.workspaceId) return send(failure('拒绝写入'), 403);
              if (body.expectedVersion !== article.article.articleVersion) return send(failure('版本冲突'), 409);
              const key = req.headers['idempotency-key'];
              state.saves++;
              article.article = {
                ...article.article, title: body.title,
                articleVersion: article.article.articleVersion + 1, revisionNo: article.article.revisionNo + 1
              };
              article.document = {
                schemaVersion: body.document.schemaVersion,
                canonicalJson: JSON.stringify(body.document.json)
              };
              recordRevision(body.reason);
              const receipt = {
                operationId: 'save-fixture-' + state.saves, status: 1, delivery: 0,
                value: {...article.article, contentDigest: 'a'.repeat(64), noChange: false}
              };
              receipts.set(key, receipt);
              if (state.loseAcknowledgement) {
                state.loseAcknowledgement = false;
                return send(failure('保存结果待确认'), 502);
              }
              return send(envelope(receipt));
            }
            case '/arte/article/operations/receipt': {
              state.receipts++;
              const receipt = receipts.get(body.operationKey);
              return receipt ? send(envelope(receipt)) : send(failure('回执不存在'), 404);
            }
            case '/arte/article/ai/conversations/list':
            case '/arte/article/ai/operations':
              return send(envelope([]));
            case '/arte/article/ai/conversations/window': {
              if (!writer || body.target?.articleId !== target.articleId || body.target?.scope?.workspaceId !== scope.workspaceId)
                return send(failure('会话不可读'), 403);
              const match = directoryItem.title.includes(body.title ?? '');
              return send(envelope({
                pinned: directoryPage([]), normal: directoryPage(match ? [directoryItem] : []),
                anchorConversationId: null, anchorFallback: false
              }));
            }
            case '/arte/article/ai/conversations/origin':
              return send(envelope({
                link: writer && body.conversationId === link.conversationId && body.scope?.workspaceId === scope.workspaceId
                  ? link : null
              }));
            case '/arte/workspace/getWorkspace':
              return send(envelope({scope, name: '验收空间', state: 0, currentRole: 0, version: 1}));
            case '/arte/workspace/ai/getConfiguration':
              return send(envelope({
                mode: 'DATABASE', configuration: null, workspaceVersion: 1, canManage: false,
                needsImport: false, templateVersion: 0, models: [], defaults: null
              }));
            case '/arte/ai/conversation/getConversation':
              if (body.conversationId !== conversation.conversationId || body.scope?.workspaceId !== scope.workspaceId)
                return send(failure('会话不可读'), 404);
              state.articleConversationOpens.push(body.conversationId);
              return send(envelope({...conversation, publicChatCommands: state.mode === 'shared-chat'}));
            case '/arte/ai/conversation/getConversationExecutionState':
              return send(envelope({
                conversationId: conversation.conversationId,
                version: 1,
                activeExecution: state.runThinkingScenario ? state.runThinkingStage < 4 ? {
                    kind: 'RUN',
                    executionId: runId
                  } : null
                  : state.thinkingStage < 3 && state.thinkingReceipt ? {
                  kind: 'INVOCATION',
                  executionId: invocationId
                } : null,
                observedAt: at
              }));
            case '/arte/ai/conversation/queryConversationWindow':
              return send(envelope({
                pinned: directoryPage([]), normal: directoryPage([directoryItem]),
                anchorConversationId: null, anchorFallback: false
              }));
            case '/arte/ai/conversation/queryTurnsOfConversation':
              return send({
                ...envelope(null), records: state.runThinkingScenario
                  ? [...history.slice(0, -1), {
                    ...history.at(-1),
                    candidates: [{kind: 'TOOL_CHAT_RUN', executionId: runId}],
                    selectedCandidate: state.runThinkingStage === 4 ? {kind: 'TOOL_CHAT_RUN', executionId: runId} : null
                  }]
                  : state.thinkingReceipt
                  ? [...history.slice(0, -1), {
                    ...history.at(-1),
                    invocationIds: [invocationId],
                    selectedInvocationId: invocationId
                  }]
                  : history, current: 1, size: 20, total: history.length
              });
            case '/arte/ai/chat/commands/defaults/get':
              return send(envelope({version: 0, settings: {assistant: null, tools: []}}));
            case '/arte/ai/chat/commands/recent':
              return send(envelope([]));
            case '/arte/ai/chat/commands/confirmation/get':
              return send(envelope(null));
            case '/arte/ai/chat/commands/preflight':
              state.preflightEffort = body.intent.generation.thinkingEffort;
              return send(envelope({
                confirmation: 'fixture-ticket',
                effective: {assistant: null, tools: []},
                kind: 'INVOCATION',
                fees: [],
                accountRefs: [],
                inputTokens: 10,
                maxInputTokens: 4096,
                maxOutputTokens: 512,
                historyTurnIds: [],
                canRemember: false,
                canReuse: false,
                materials: null,
                expiresAt: new Date(Date.now() + 60000).toISOString()
              }));
            case '/arte/ai/chat/commands/send':
              state.aiSubmits++;
              state.sentEffort = body.intent.generation.thinkingEffort;
              state.thinkingReceipt = {
                operationKey: req.headers['idempotency-key'],
                conversationId: conversation.conversationId,
                state: 'ACCEPTED',
                kind: 'INVOCATION',
                deadline: at,
                acceptedAt: at,
                turnId: 'turn-19',
                executionId: invocationId
              };
              return send(envelope(state.thinkingReceipt));
            case '/arte/ai/chat/commands/status':
              return send(envelope(body.operationKey === state.thinkingReceipt?.operationKey ? state.thinkingReceipt : null));
            case '/arte/ai/budget/getBudget':
              return send(envelope({
                budgetRef: 'budget', currency: 'CNY', limit: '10', held: '0', charged: '0', available: '10', version: 1,
                accountRef: {type: 'budget-account', resourceId: 'budget', tenantId: scope.tenantId},
                reconciliationHandling: {status: 'UNASSIGNED', responsible: null}
              }));
            case '/arte/ai/invocation/getInvocationSnapshots':
              return send(envelope(body.invocationIds.map(id => ({
                invocationId: id, status: status(), result: state.thinkingStage >= 3 ? result : null, missing: false
              }))));
            case '/arte/ai/invocation/getInvocationResult':
              return send(envelope(result));
            case '/arte/ai/tool-chat/getRunStatus':
              return body.runId === runId ? send(envelope(runStatus())) : send(failure('Run 不可读'), 404);
            case '/arte/ai/tool-chat/getRunBudget':
              return send(envelope([]));
            case '/arte/ai/tool-chat/replayRunEvents': {
              const current = runStatus();
              return send(envelope(Array.from({length: current.version + 1 - body.afterSequence}, (_, index) => ({
                runId,
                sequence: body.afterSequence + index + 1,
                state: current.state,
                checkpoint: current.checkpoint,
                occurredAt: at,
              }))));
            }
            case '/arte/ai/tool-chat/getRunResult':
              return send(envelope({
                runId, finalInvocationId: modelIds[1], result: {
                  ...result.result, value: {
                    ...result.result.value,
                    outputs: [{...result.result.value.outputs[0], content: [{text: '工具 Run 最终正文。'}]}],
                  }
                }
              }));
            case '/arte/ai/invocation/getInvocationThinking':
              if (state.thinkingDenied) return send(failure('无权读取思考'), 403);
              if (modelIds.includes(body.invocationId)) {
                const {view, block, available} = runThinking(body.invocationId);
                state.runThinkingReads = (state.runThinkingReads ?? 0) + 1;
                return send(envelope({
                  ...view,
                  snapshot: available ? {
                    executionId: view.invocationId,
                    attemptId: view.attemptId,
                    blocks: [block]
                  } : null
                }));
              }
              state.thinkingReads = (state.thinkingReads ?? 0) + 1;
              return send(envelope({
                ...thinkingView(), snapshot: state.thinkingStage ? {
                  executionId: invocationId,
                  attemptId,
                  blocks: [{blockId: 'block', blockIndex: 0, kind: 'TEXT', text: thought}]
                } : null
              }));
            case '/arte/ai/invocation/watchInvocation':
            case '/arte/ai/invocation/watchInvocationThinking': {
              const thinking = path.endsWith('watchInvocationThinking');
              if (modelIds.includes(body.invocationId)) {
                res.setHeader('Content-Type', 'text/event-stream');
                const frame = (event, payload) => res.write(`event: ${event}\ndata: ${JSON.stringify(payload)}\n\n`);
                let emitted = false;
                const initial = runThinking(body.invocationId).view;
                if (thinking) frame('thinking-state', {...initial, terminal: false, reset: true});
                const timer = setInterval(() => {
                  const {view, block, available} = runThinking(body.invocationId);
                  if (!emitted && available) {
                    emitted = true;
                    if (thinking) {
                      frame('thinking-delta', {
                        ...block,
                        executionId: view.invocationId,
                        attemptId: view.attemptId,
                        offset: 0
                      });
                      if (body.invocationId === modelIds[0] && !state.runThinkingDropped) {
                        state.runThinkingDropped = true;
                        return res.end();
                      }
                    } else if (body.invocationId === modelIds[1]) {
                      frame('text-delta', {
                        executionId: view.invocationId,
                        attemptId: view.attemptId,
                        offset: 0,
                        text: '工具 Run 正文预览。'
                      });
                    }
                  }
                  if (view.terminal) {
                    if (thinking) frame('thinking-state', {...view, reset: false});
                    res.end();
                  }
                }, 80);
                res.once('close', () => clearInterval(timer));
                return;
              }
              const connection = thinking ? (state.thinkingConnections = (state.thinkingConnections ?? 0) + 1) : 0;
              res.writeHead(200, {'Content-Type': 'text/event-stream'});
              res.write(': connected\n\n');
              const frame = (event, data, id) => res.write((id ? `id: ${id}\n` : '') + `event: ${event}\ndata: ${JSON.stringify(data)}\n\n`);
              let emitted = false;
              if (thinking) frame('thinking-state', {...thinkingView(), terminal: false, reset: true});
              const progress = () => {
                if (thinking && state.thinkingDenied) {
                  frame('error', {httpStatus: 403});
                  return res.end();
                }
                if (!emitted && thinking && state.thinkingStage >= 1) {
                  emitted = true;
                  frame('thinking-delta', {
                    executionId: invocationId, attemptId, blockId: 'block',
                    kind: 'TEXT', blockIndex: 0, offset: 0, text: thought
                  });
                  frame('thinking-state', {...thinkingView(), terminal: false, reset: false});
                  if (!state.thinkingDisconnected) {
                    state.thinkingDisconnected = connection;
                    return res.end();
                  }
                }
                if (!emitted && !thinking && state.thinkingStage >= 2) {
                  emitted = true;
                  frame('text-delta', {executionId: invocationId, attemptId, offset: 0, text: answer});
                }
                if (state.thinkingStage >= 3) {
                  if (thinking) frame('thinking-state', {...thinkingView(), reset: false});
                  else frame('invocation', {executionId: invocationId, sequence: 2, kind: 'TERMINAL'}, '2');
                  res.end();
                }
              };
              const timer = setInterval(progress, 50);
              res.once('close', () => clearInterval(timer));
              return;
            }
            case '/arte/article/automation/skills/list':
              return send(envelope([]));
            case '/arte/article/automation/runs/recent':
              return send(envelope([automation]));
            case '/arte/article/automation/runs/output':
              return send(envelope({
                invocationId: 'outline',
                resultId: 'result-outline',
                digest: outlineDigest,
                text: '自动化验收提纲',
                sources: []
              }));
            case '/arte/article/automation/runs/advance':
              if (body.command?.id !== automation.id || body.command.confirmOutputDigest !== outlineDigest) {
                return send(failure('提纲确认不匹配'), 409);
              }
              state.automationAdvances++;
              return send(envelope({...automation, revision: 4, state: 'RUNNING', next: null}));
            case '/arte/ai/configuration/discoverChatOptions':
              return send(envelope({modelOptions: state.thinkingScenario ? [model] : []}));
            default:
              if (path.startsWith('/arte/richText')) state.legacyCalls++;
              if (path.endsWith('/turnsForChat') || path.endsWith('/ai/submit') || path.endsWith('/conversations/create') ||
                path.endsWith('/conversations/public-create') || path.endsWith('/commands/send')) state.aiSubmits++;
              return send(failure('未定义的夹具端点'), 404);
          }
        });
      },
    }],
  });
  await server.listen();
  const {port} = server.httpServer.address();
  return {server, state, url: `http://127.0.0.1:${port}`};
}
