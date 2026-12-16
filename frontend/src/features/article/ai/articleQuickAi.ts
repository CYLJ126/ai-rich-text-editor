import {type ChatTestConfig, taskTokenLimits} from '@/features/ai/config';
import {recoveryRead} from '@/features/ai/recoveryRead';
import {isActive} from '@/features/ai/useChatSession';
import {type ChatModelOption, getConversation, getInvocationSnapshot, watchInvocation} from '@/services/arte-ai';
import {getChatCommandStatus, getChatDefaults, preflightChat, sendChatCommand} from '@/services/arte-ai/chatCommands';
import {AiApiError} from '@/services/arte-ai/request';
import {
  articleAiProposal,
  articleAiReceipt,
  type ArticleAiSubmit,
  type ArticleAiTask,
  createArticleChat,
  prepareArticleAi,
  resumeArticleAi,
  submitArticleAi,
} from '@/services/arte-article/ai';
import {articleAiResultProblems} from './articleAiResultProblems';

export const quickTaskLabels = {
  EXPLAIN: '解读', TRANSLATE: '翻译', CONTINUE: '续写', REWRITE: '改写',
  POLISH: '润色', PROOFREAD: '纠错', EXPAND: '扩写', CONDENSE: '缩写',
} as const satisfies Partial<Record<ArticleAiTask, string>>;

export type QuickSelectionTask = keyof typeof quickTaskLabels;
export type QuickTask = QuickSelectionTask | 'WRITE_AT_CURSOR' | 'INLINE_COMPLETE' | 'QUESTION';

export function quickModelInput(config: ChatTestConfig, inlineModel?: ChatModelOption) {
  const limits = inlineModel ? taskTokenLimits(inlineModel, config.maxInputTokens, 512)
    : {maxInputTokens: config.maxInputTokens, maxOutputTokens: Math.min(config.maxOutputTokens, 2048)};
  return {
    capability: {type: 'capability' as const, id: config.capabilityId, version: config.capabilityVersion},
    binding: {type: 'binding' as const, id: config.bindingId, version: config.bindingVersion},
    budgetRef: config.budgetRef,
    maxInputTokens: limits.maxInputTokens,
    generation: {maxOutputTokens: limits.maxOutputTokens, stopSequences: []},
    timeoutSeconds: config.timeoutSeconds,
  };
}

type QuickOutput = 'text' | 'json' | 'inline';
const SNAPSHOT_POLL_INTERVAL_MS = 1000;
const CONNECTED_SNAPSHOT_INTERVAL_MS = 10_000;

function inlinePreviewText(text: string) {
  return /[\u0000-\u001F\u007F-\u009F\u2028\u2029]/.test(text) ? '' : text.replace(/[\uD800-\uDBFF]$/, '');
}

export function quickResultText(raw: string, output: QuickOutput) {
  if (output === 'text') return raw;
  const fence = output === 'inline' ? /^\s*```(?:json)?[ \t]*\r?\n/i.exec(raw) : null;
  const first = raw.trimStart().charAt(0);
  if (output === 'inline' && !fence && first && !'{}[]"`'.includes(first)) {
    return inlinePreviewText(raw);
  }
  const json = fence ? raw.slice(fence[0].length) : raw;
  const opening = /^\s*\{\s*"text"\s*:\s*"/.exec(json);
  if (!opening) return '';
  // Decode only a contiguous JSON string prefix. The final text always comes from the validated proposal.
  const body = json.slice(opening[0].length);
  const prefix = /^(?:[^"\\\u0000-\u001f]|\\(?:["\\/bfnrt]|u[\da-fA-F]{4}))*/.exec(body)?.[0] ?? '';
  try {
    const text = JSON.parse('"' + prefix + '"') as string;
    return output === 'inline' ? inlinePreviewText(text) : text.replace(/[\uD800-\uDBFF]$/, '');
  } catch {
    return '';
  }
}

export class QuickInvocationFailed extends Error {
}

export async function observeQuickInvocation(scope: ArticleAiSubmit['target']['scope'], invocationId: string,
                                             output: QuickOutput, signal: AbortSignal, preview?: (text: string) => void) {
  const reader = new AbortController();
  const stop = () => reader.abort();
  signal.addEventListener('abort', stop, {once: true});
  let connected = false;
  let reconciliationAvailable = false;
  let terminalSeen = false;
  let refreshPending = false;
  let wake: (() => void) | undefined;
  let snapshotTimer: number | undefined;
  let attempt: string | undefined;
  let raw = '';
  const seenAttempts = new Set<string>();
  const requestRefresh = () => {
    refreshPending = true;
    wake?.();
  };
  const streamClosed = () => {
    if (connected && !terminalSeen && !reader.signal.aborted) requestRefresh();
    connected = false;
  };
  try {
    signal.throwIfAborted();
    void watchInvocation({scope, invocationId, afterSequence: 0}, event => {
      if (event.kind !== 'TERMINAL') return;
      terminalSeen = true;
      requestRefresh();
    }, {
      signal: reader.signal,
      onConnected: () => { connected = true; },
      onReconciliationAvailable: () => {
        reconciliationAvailable = true;
        if (!terminalSeen) window.clearTimeout(snapshotTimer);
      },
      onText: preview && (delta => {
        if (delta.attemptId !== attempt && delta.offset === 0 && !seenAttempts.has(delta.attemptId)) {
          attempt = delta.attemptId;
          seenAttempts.add(attempt);
          raw = '';
        }
        if (attempt !== delta.attemptId || delta.offset !== raw.length || raw.length + delta.text.length > 65536) return;
        raw += delta.text;
        preview(quickResultText(raw, output));
      }),
    }).then(streamClosed, streamClosed);
    for (; ;) {
      signal.throwIfAborted();
      refreshPending = false;
      const snapshot = await recoveryRead(attempt => getInvocationSnapshot({scope, invocationId}, {signal: attempt}),
        signal, {continueInBackground: true});
      signal.throwIfAborted();
      if (snapshot.missing) throw new Error('当前结果不可读。');
      const status = snapshot.status;
      if (status && !isActive(status)) {
        if (status.state === 'UNKNOWN') throw new Error('执行状态待核对，请查询原调用。');
        if (status.state !== 'SUCCEEDED') throw new QuickInvocationFailed(status.state === 'CANCELLED' ? '已停止生成。' : '本次生成未成功。');
        if (snapshot.result) return snapshot.result;
      }
      // A terminal event received during a snapshot read still requires a fresh read.
      if (refreshPending) continue;
      await new Promise<void>(resolve => {
        if (!connected || terminalSeen || !reconciliationAvailable) {
          const interval = connected && !terminalSeen ? CONNECTED_SNAPSHOT_INTERVAL_MS : SNAPSHOT_POLL_INTERVAL_MS;
          snapshotTimer = window.setTimeout(done, interval);
        }

        function done() {
          window.clearTimeout(snapshotTimer);
          snapshotTimer = undefined;
          signal.removeEventListener('abort', done);
          wake = undefined;
          resolve();
        }

        wake = done;
        signal.addEventListener('abort', done, {once: true});
      });
    }
  } finally {
    signal.removeEventListener('abort', stop);
    stop();
  }
}

export async function startQuickTask(input: ArticleAiSubmit, prepared: boolean, key: string, signal: AbortSignal,
                                     onSubmit: () => void) {
  const request = prepared
    ? {...input, prepareId: (await prepareArticleAi(input, {signal})).body.data.preparation.prepareId}
    : input;
  signal.throwIfAborted();
  onSubmit();
  return (await submitArticleAi(request, key, {signal})).body.data;
}

export async function quickTaskReceipt(target: ArticleAiSubmit['target'], key: string, signal: AbortSignal) {
  const operation = (await articleAiReceipt(target, key, {signal})).body.data;
  return operation.invocationId ? operation : (await resumeArticleAi(target, key, {signal})).body.data;
}

export async function quickTaskProposal(target: ArticleAiSubmit['target'], invocationId: string, signal: AbortSignal) {
  const proposal = (await recoveryRead(attempt => articleAiProposal(target, invocationId, {signal: attempt}),
    signal, {continueInBackground: true})).body.data;
  if (proposal.resultStatus === 'INVALID_OUTPUT' && proposal.invalidReason) {
    const reason = articleAiResultProblems[proposal.invalidReason];
    if (reason) throw new QuickInvocationFailed(reason);
  }
  if (proposal.resultStatus !== undefined && proposal.resultStatus !== 'VALID' || !proposal.text || !proposal.resultDigest) {
    throw new QuickInvocationFailed('本次结果未通过文章任务校验。');
  }
  return proposal;
}

export async function startQuickQuestion(input: ArticleAiSubmit, title: string, key: string, signal: AbortSignal,
                                         onConversation: (id: string) => void, existingConversationId?: string) {
  const {target, selection} = input;
  const scope = target.scope;
  const conversationId = existingConversationId ?? (await createArticleChat({
    target, title, settings: {assistant: null, tools: []},
  }, key, {signal})).body.data.conversationId;
  onConversation(conversationId);
  const [conversation, defaults] = await Promise.all([
    getConversation({scope, conversationId}, {signal}),
    getChatDefaults({scope, conversationId}, {signal}),
  ]);
  const range = selection.range;
  const resources = selection.base && selection.material !== 'NONE' ? [{
    resourceType: 'article', resourceId: target.articleId, version: String(selection.base.revisionNo),
    draftId: selection.base.draftId, draftRevision: selection.base.draftRevision,
    ...(range ? {rangeRef: [range.nodeId, range.from, range.to].join(':')} : {}),
  }] : [];
  const intent = {
    conversationId, conversationVersion: conversation.body.data.version, defaultsVersion: defaults.version,
    text: input.text, binding: input.binding, capability: input.capability, modelBudgetRef: input.budgetRef,
    maxInputTokens: input.maxInputTokens, generation: input.generation, timeoutSeconds: input.timeoutSeconds,
    assistant: {mode: 'NONE' as const, values: []}, tools: {mode: 'NONE' as const, values: []},
    resources, historyMode: existingConversationId ? 'DEFAULT' as const : 'NONE' as const,
  };
  const preview = await preflightChat({scope, intent}, {signal});
  signal.throwIfAborted();
  try {
    return await sendChatCommand({scope, intent, confirmation: preview.confirmation, mode: 'ONCE'}, key, {signal});
  } catch (failure) {
    if (signal.aborted || failure instanceof AiApiError && failure.httpStatus >= 400 && failure.httpStatus < 500) throw failure;
    const receipt = await getChatCommandStatus({scope, conversationId, operationKey: key}, {signal});
    if (!receipt) throw failure;
    return receipt;
  }
}
