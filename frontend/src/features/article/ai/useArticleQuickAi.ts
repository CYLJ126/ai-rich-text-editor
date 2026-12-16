import {useCallback, useEffect, useRef, useState} from 'react';
import {chatConfigSchema, type ChatTestConfig} from '@/features/ai/config';
import {recoveryRead} from '@/features/ai/recoveryRead';
import {type BrowserContext, readValue, sameScope, storageKey} from '@/features/ai/storage';
import {cancelInvocation, type ChatModelOption, discoverChatOptions} from '@/services/arte-ai';
import {getChatCommandStatus} from '@/services/arte-ai/chatCommands';
import {AiApiError, currentAiCredential} from '@/services/arte-ai/request';
import {
  adoptArticleAi,
  articleAdoptionReceipt,
  type ArticleAiAdopted,
  type ArticleAiApply,
  type ArticleAiBase,
  type ArticleAiOperation,
  type ArticleAiProposal,
  type ArticleAiRange,
  articleAiReceipt,
  type ArticleAiSelection,
  listArticleAiTasks,
} from '@/services/arte-article/ai';
import type {ArticleTarget} from '@/services/arte-article/writing';
import {useActionConfigurationRevision} from './articleAiPreferences';
import {
  observeQuickInvocation,
  QuickInvocationFailed,
  quickModelInput,
  type QuickTask,
  quickTaskProposal,
  quickTaskReceipt,
  startQuickQuestion,
  startQuickTask,
} from './articleQuickAi';

export interface QuickAiEntry {
  task: QuickTask;
  rect: { top: number; left: number };
  draftId?: string;
  selection: ArticleAiSelection;
  excerpt?: string;
  nodeText?: string;
  questionRange?: ArticleAiRange;
  translationMode?: 'PREVIEW' | NonNullable<ArticleAiApply['translationPlacement']>;
}

type Result = {
  text: string;
  proposal?: ArticleAiProposal;
  citations?: { scope: ArticleTarget['scope']; sources: ArticleAiProposal['sources'] };
};
type Run = {
  key: string; invocationId?: string; operation?: ArticleAiOperation; conversationId?: string;
  entry: QuickAiEntry; instruction: string; structured: boolean; credential: string | null | undefined;
};
type Adoption = { key: string; input: ArticleAiApply; base?: ArticleAiBase };

class QuickModelConfigurationError extends Error {
}

export function appliesQuickTranslation(entry?: QuickAiEntry) {
  return !!entry?.translationMode && entry.translationMode !== 'PREVIEW';
}

interface Options {
  target: ArticleTarget;
  context: BrowserContext;
  shared: boolean;
  instance: string;
  title: string;
  enabled: boolean;
  synchronize: (entry: QuickAiEntry, signal: AbortSignal) => Promise<ArticleAiSelection>;
  savedBase: () => ArticleAiBase | undefined;
  onAdopt: (value: ArticleAiAdopted, base?: ArticleAiBase) => Promise<void>;
  onAdopting: (active: boolean) => void;
}

function message(error: unknown) {
  return error instanceof Error ? error.message : '文章 AI 操作未完成。';
}

function configuredModel(models: ChatModelOption[], config: ChatTestConfig) {
  return models.find(item => item.binding.id === config.bindingId && item.binding.version === config.bindingVersion
    && item.capability.id === config.capabilityId && item.capability.version === config.capabilityVersion);
}

export function useArticleQuickAi(options: Options) {
  const [unavailableTasks, setUnavailableTasks] = useState<string[]>([]);
  const configurationRevision = useActionConfigurationRevision(options.target.scope);
  const [entry, setEntry] = useState<QuickAiEntry>();
  const [result, setResult] = useState<Result>();
  const [preview, setPreview] = useState('');
  const [error, setError] = useState('');
  const [busy, setBusy] = useState(false);
  const [writingTranslation, setWritingTranslation] = useState(false);
  const [configuration, setConfiguration] = useState<'prompt' | 'sidebar'>();
  const [handoff, setHandoff] = useState<Pick<Run, 'operation' | 'conversationId'>>();
  const [recovery, setRecovery] = useState(false);
  const request = useRef<AbortController | null>(null);
  const run = useRef<Run | undefined>(undefined);
  const adoption = useRef<Adoption | undefined>(undefined);
  const applying = useRef(false);
  const sidebarConfig = useRef<ChatTestConfig | null | undefined>(undefined);
  const [modelName, setModelName] = useState<string>();
  const conversation = useRef<string | undefined>(undefined);
  const configKey = storageKey(options.context, options.shared ? 'article-writing-model' : 'article-ai-config', options.target.articleId);
  const legacyKey = options.shared ? storageKey(options.context, 'article-sidebar-chat-config', options.target.articleId) : null;
  const config = useCallback(() => sidebarConfig.current === undefined
    ? chatConfigSchema.safeParse(readValue(configKey).value ?? (legacyKey ? readValue(legacyKey).value : null)).data ?? null
    : sidebarConfig.current, [configKey, legacyKey]);
  const onModel = useCallback((value: ChatTestConfig | null | undefined, label?: string) => {
    sidebarConfig.current = value;
    setModelName(label);
  }, []);
  const active = (controller: AbortController, value: Run) => !controller.signal.aborted &&
    request.current === controller && run.current === value && currentAiCredential() === value.credential;

  useEffect(() => () => request.current?.abort(), []);
  useEffect(() => {
    if (!options.enabled) return;
    const controller = new AbortController();
    void listArticleAiTasks(options.target, {signal: controller.signal}, configurationRevision).then(({body}) => {
      if (!controller.signal.aborted) setUnavailableTasks(body.data.filter(task => !task.available).map(task => task.task));
    }).catch(() => undefined);
    return () => controller.abort();
  }, [options.enabled, options.target.articleId, options.target.scope.tenantId, options.target.scope.workspaceId, configurationRevision]);
  useEffect(() => {
    if (!options.enabled && !applying.current) close();
  }, [options.enabled]);
  const {tenantId, workspaceId} = options.target.scope;
  useEffect(() => {
    if (!options.enabled || entry?.task !== 'WRITE_AT_CURSOR' || modelName) return;
    const selected = config();
    const scope = {tenantId, workspaceId};
    if (!selected || !sameScope(selected, scope)) return;
    const fromSidebar = sidebarConfig.current;
    const controller = new AbortController();
    const {signal} = controller;
    void discoverChatOptions({scope, includeUnpreparedModels: true}, {signal}).then(({body}) => {
      if (signal.aborted || sidebarConfig.current !== fromSidebar) return;
      const label = configuredModel(body.data.modelOptions, selected)?.displayName;
      if (label) setModelName(current => current ?? label);
    }).catch(() => undefined);
    return () => controller.abort();
  }, [config, entry?.task, modelName, options.enabled, tenantId, workspaceId]);

  function close(stop = false) {
    if (applying.current) return;
    request.current?.abort();
    request.current = null;
    const value = run.current;
    if (stop && value && !result && currentAiCredential() === value.credential) {
      const scope = options.target.scope;
      void (async () => {
        let id = value.invocationId;
        if (!id && value.entry.task !== 'QUESTION') {
          id = (await articleAiReceipt(options.target, value.key)).body.data.invocationId ?? undefined;
        } else if (!id && value.conversationId) {
          const original = await getChatCommandStatus({
            scope,
            conversationId: value.conversationId,
            operationKey: value.key
          });
          if (original?.state === 'ACCEPTED') id = original.executionId;
        }
        if (id && currentAiCredential() === value.credential)
          await cancelInvocation({scope, invocationId: id}, crypto.randomUUID());
      })().catch(() => undefined);
    }
    run.current = undefined;
    conversation.current = undefined;
    adoption.current = undefined;
    setEntry(undefined);
    setResult(undefined);
    setPreview('');
    setError('');
    setBusy(false);
    setConfiguration(undefined);
    setRecovery(false);
    setHandoff(undefined);
  }

  function open(next: QuickAiEntry) {
    if (!options.enabled || applying.current || request.current && appliesQuickTranslation(run.current?.entry)) return;
    close();
    setEntry(next);
  }

  async function waitForResult(controller: AbortController, value: Run) {
    if (!active(controller, value)) return;
    const invocationId = value.invocationId;
    if (!invocationId) throw new Error('AI 请求待确认，请核对原操作。');
    const output = value.entry.task === 'INLINE_COMPLETE' ? 'inline' : value.structured ? 'json' : 'text';
    const observed = await observeQuickInvocation(options.target.scope, invocationId, output,
      controller.signal, appliesQuickTranslation(value.entry) ? undefined : text => {
        if (active(controller, value)) setPreview(text);
      });
    if (!active(controller, value)) return;
    const scope = options.target.scope;
    if (value.entry.task === 'QUESTION') {
      const answer = observed.kind === 'GENERATION' ? observed.result.value : undefined;
      const text = answer?.complete ? answer.outputs.flatMap(output => output.content)
          .flatMap(part => 'text' in part ? [part.text] : []).join('') : '';
      if (!text.trim()) throw new Error('本次提问没有完整结果，请在侧栏核对。');
      setResult({text, citations: answer?.sources?.length ? {scope, sources: answer.sources} : undefined});
    } else {
      const proposal = await quickTaskProposal(options.target, invocationId, controller.signal);
      if (active(controller, value)) {
        setResult({
          text: proposal.text!,
          proposal,
          citations: proposal.sources?.length ? {scope, sources: proposal.sources} : undefined
        });
        if (appliesQuickTranslation(value.entry)) {
          return apply(undefined, {proposal, value, controller});
        }
      }
    }
    return true;
  }

  async function execute(next: QuickAiEntry, instruction: string, keepEntry = false) {
    if (!options.enabled || applying.current || request.current &&
      (keepEntry || next.translationMode || appliesQuickTranslation(run.current?.entry))) return;
    if (!keepEntry) open(next);
    const value: Run = {
      key: crypto.randomUUID(),
      entry: next,
      instruction,
      structured: false,
      credential: currentAiCredential()
    };
    run.current = value;
    const controller = new AbortController();
    request.current = controller;
    const {signal} = controller;
    setBusy(true);
    setResult(undefined);
    setPreview('');
    setError('');
    setConfiguration(undefined);
    setRecovery(false);
    let mayHaveSubmitted = false;
    try {
      const selected = config();
      if (!selected || !sameScope(selected, options.target.scope)) throw new QuickModelConfigurationError();
      const [{body: {data: discovered}}, tasks] = await Promise.all([
        discoverChatOptions({scope: options.target.scope}, {signal}),
        listArticleAiTasks(options.target, {signal}, configurationRevision),
      ]);
      const model = configuredModel(discovered.modelOptions, selected);
      if (!model) throw new QuickModelConfigurationError('所选模型已不可用，请重新配置 AI');
      if (active(controller, value)) setModelName(model.displayName);
      if (!model.budgetRefs.includes(selected.budgetRef)) throw new QuickModelConfigurationError('所选模型缺少兼容预算，请重新配置 AI');
      const task = next.task === 'QUESTION' ? undefined : next.task;
      const availability = tasks.body.data.find(item => item.task === next.task);
      if (availability && !availability.available) throw new Error(availability.reason || '当前任务不可用。');
      if ((next.task === 'WRITE_AT_CURSOR' || next.task === 'INLINE_COMPLETE') && !availability?.available)
        throw new Error('当前环境尚未开放此正文 AI 任务。');
      const selection = await options.synchronize(next, signal);
      if (!active(controller, value)) return;
      const input = {
        target: options.target, task, text: instruction, selection: {
          ...selection, before: selection.before ?? availability?.includeBefore,
          after: selection.after ?? availability?.includeAfter,
        }, ...quickModelInput(selected, next.task === 'INLINE_COMPLETE' ? model : undefined),
      };
      value.structured = !!availability?.available && next.task !== 'QUESTION' && next.task !== 'EXPLAIN';
      if (next.task === 'QUESTION') {
        const receipt = await startQuickQuestion(input, options.title, value.key, signal, id => {
          value.conversationId = id;
          if (active(controller, value)) {
            conversation.current = id;
            setHandoff({conversationId: id});
          }
        }, conversation.current);
        if (receipt.state !== 'ACCEPTED') throw new Error('提问状态待确认，请在侧栏核对原会话。');
        value.invocationId = receipt.executionId;
      } else {
        const operation = await startQuickTask(input, value.structured, value.key, signal, () => {
          mayHaveSubmitted = true;
        });
        value.operation = operation;
        value.invocationId = operation.invocationId ?? undefined;
        if (active(controller, value)) setHandoff({operation});
      }
      await waitForResult(controller, value);
    } catch (failure) {
      if (active(controller, value)) {
        if (failure instanceof QuickModelConfigurationError) setConfiguration('prompt');
        setError(failure instanceof QuickModelConfigurationError ? failure.message || '请先配置 AI' : message(failure));
        setRecovery(mayHaveSubmitted && value.entry.task !== 'QUESTION'
          && (!appliesQuickTranslation(value.entry) || !(failure instanceof QuickInvocationFailed))
          && (!(failure instanceof AiApiError) || failure.httpStatus >= 500 || !!value.invocationId));
      }
    } finally {
      if (request.current === controller) {
        request.current = null;
        setBusy(false);
      }
    }
  }

  async function recover() {
    const value = run.current;
    if (!value || request.current || currentAiCredential() !== value.credential) return;
    const controller = new AbortController();
    request.current = controller;
    setBusy(true);
    setError('');
    try {
      if (!value.invocationId) {
        const operation = await quickTaskReceipt(options.target, value.key, controller.signal);
        value.operation = operation;
        value.invocationId = operation.invocationId ?? undefined;
        if (active(controller, value)) setHandoff({operation});
      }
      const completed = await waitForResult(controller, value);
      if (active(controller, value) && completed) setRecovery(false);
    } catch (failure) {
      if (active(controller, value)) {
        setError(message(failure));
        if (appliesQuickTranslation(value.entry) && failure instanceof QuickInvocationFailed) setRecovery(false);
      }
    } finally {
      if (request.current === controller) {
        request.current = null;
        setBusy(false);
      }
    }
  }

  async function apply(edited?: string, automatic?: {
    proposal: ArticleAiProposal;
    value: Run;
    controller: AbortController
  }) {
    const proposal = automatic?.proposal ?? result?.proposal;
    const base = proposal?.selection.base;
    const value = automatic?.value ?? run.current;
    if (!proposal?.resultDigest || !base || !value || currentAiCredential() !== value.credential
      || request.current && !automatic || applying.current || value.entry.task === 'EXPLAIN'
      || automatic && !active(automatic.controller, value)) return false;
    const saved = options.savedBase();
    if (!adoption.current && (!saved || saved.articleVersion !== base.articleVersion || saved.revisionNo !== base.revisionNo
      || saved.draftId !== (base.draftId ?? undefined) || saved.draftRevision !== (base.draftRevision ?? undefined))) {
      setError(appliesQuickTranslation(value.entry) ? '正文已修改，请重试或复制译文。' : '正文基准已变化，建议已保留，请核对原位置。');
      return false;
    }
    applying.current = true;
    const placement = value.entry.translationMode;
    const translating = !!placement && placement !== 'PREVIEW';
    if (translating) setWritingTranslation(true);
    options.onAdopting(true);
    const controller = automatic?.controller ?? new AbortController();
    request.current = controller;
    const recovering = !!adoption.current;
    const operation = adoption.current ?? {
      key: crypto.randomUUID(), base, input: {
        target: options.target, invocationId: proposal.invocationId, resultDigest: proposal.resultDigest,
        destination: 'EDITOR' as const, editorInstance: options.instance, edited,
        ...(translating
          ? {translationPlacement: placement} : {}),
      },
    };
    adoption.current = operation;
    setBusy(true);
    setError('');
    const readReceipt = () => recoveryRead(signal => {
      if (!active(controller, value)) throw new DOMException('Aborted', 'AbortError');
      return articleAdoptionReceipt(operation.input.target, operation.key, {signal});
    }, controller.signal, {continueInBackground: true}).catch(failure => {
      if (!(failure instanceof AiApiError) || failure.httpStatus !== 404) throw failure;
      return undefined;
    });
    try {
      const response = recovering ? await readReceipt() : undefined;
      if (!active(controller, value)) return;
      const receipt = response ?? await adoptArticleAi(operation.input, operation.key, {signal: controller.signal})
        .catch(async failure => {
          if (!automatic || recovering || !active(controller, value)
            || failure instanceof AiApiError && failure.httpStatus < 500) throw failure;
          const committed = await readReceipt().catch(() => undefined);
          if (!committed) throw failure;
          return committed;
        });
      if (!active(controller, value)) return;
      await options.onAdopt(receipt.body.data.value, base);
      applying.current = false;
      close();
      return true;
    } catch (failure) {
      if (active(controller, value)) {
        if (failure instanceof AiApiError && failure.httpStatus < 500) adoption.current = undefined;
        setError(message(failure));
        if (automatic) setRecovery(!(failure instanceof AiApiError) || failure.httpStatus >= 500);
      }
      return false;
    } finally {
      applying.current = false;
      if (translating) setWritingTranslation(false);
      options.onAdopting(false);
      if (request.current === controller) {
        request.current = null;
        setBusy(false);
      }
    }
  }

  function retryTranslation() {
    const value = run.current;
    if (value?.entry.task !== 'TRANSLATE' || currentAiCredential() !== value.credential) return;
    if (recovery) void recover();
    else void execute(value.entry, value.instruction, true);
  }

  return {
    unavailableTasks,
    modelName,
    entry,
    result,
    preview,
    busy,
    writingTranslation,
    configuration,
    configureInSidebar: () => setConfiguration('sidebar'),
    canContinueTranslation: configuration === 'sidebar' && entry?.task === 'TRANSLATE',
    retryTranslation,
    error,
    recovery,
    handoff,
    open,
    close,
    execute,
    apply,
    recover,
    onModel
  };
}
