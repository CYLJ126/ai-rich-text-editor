import {useEffect, useRef, useState} from 'react';
import {
  CHAT_DEFAULTS_CHANGED,
  type ChatCommandIntent,
  type ChatDefaults,
  type ChatPreview,
  type ChatSendReceipt,
  type ChatSendRequest,
  closeChatCommand,
  continueChatCommand,
  getChatCommandStatus,
  getChatDefaults,
  getRecentChatCommands,
  type MediaChatCommandIntent,
  preflightChat,
  type RegenerateMediaChatCommandIntent,
  sendChatCommand,
} from '@/services/arte-ai/chatCommands';
import {clearAcceptedDraft} from './chatComposerDraft';
import {AiApiError, currentAiCredential} from '@/services/arte-ai/request';
import {type BrowserContext, readValue, removeValue, sameScope, storageKey, writeValue} from './storage';

interface SavedSend {
  key: string;
  workArea: string;
  draftRevision: string;
  request: ChatSendRequest;
}

const expired = (date: string) => Date.parse(date) <= Date.now();
const versionChanged = (error: unknown) => error instanceof AiApiError && error.code === '205030';

function validSavedSend(value: SavedSend | null, context: BrowserContext, conversationId: string) {
  return !value || (typeof value.key === 'string' && typeof value.workArea === 'string' &&
    typeof value.draftRevision === 'string' && sameScope(value.request?.scope, context.scope) &&
    value.request.intent?.conversationId === conversationId && typeof value.request.confirmation === 'string' &&
    ['ONCE', 'REMEMBER', 'REUSE'].includes(value.request.mode));
}

/** The panel is mounted for one signed-in subject, actual scope and conversation. */
export function useChatCommands(
  context: BrowserContext,
  conversationId: string,
  workArea: string,
  enabled: boolean,
  draftRevision: string,
  configurationIdentity: string,
  onAccepted: (receipt: Extract<ChatSendReceipt, {
    state: 'ACCEPTED'
  }>, draftRevision: string | undefined, observeImmediately: boolean, media?: boolean) => void,
  onVersionChanged: () => void,
  onConfigurationUnavailable?: () => void,
) {
  const query = {scope: context.scope, conversationId};
  const key = storageKey(context, 'public-chat-send', conversationId);
  const [initial] = useState(() => {
    const stored = readValue<SavedSend>(key);
    const valid = validSavedSend(stored.value, context, conversationId);
    return {saved: valid ? stored.value : null, damaged: !!stored.warning || !valid};
  });
  const local = useRef(initial.saved);
  const [unregistered, setUnregistered] = useState(!!initial.saved);
  const [pending, setPending] = useState<Extract<ChatSendReceipt, { state: 'PENDING' }> | null>(null);
  const [lastReceipt, setLastReceipt] = useState<ChatSendReceipt | null>(null);
  const [defaults, setDefaults] = useState<ChatDefaults | null>(null);
  const [ready, setReady] = useState(false);
  const [foreground, setForeground] = useState<'send' | 'check' | 'other' | null>(null);
  const busy = foreground !== null;
  const [problem, setProblem] = useState('');
  const [refreshProblem, setRefreshProblem] = useState('');
  const [storageError, setStorageError] = useState(initial.damaged);
  const [previews, setPreviews] = useState<Record<string, ChatPreview>>({});
  const [prepared, setPrepared] = useState<{revision: string; identity: string; plan: ChatPreview; automaticIntent?: string}>();
  const previewByOperation = useRef(new Map<string, ChatPreview>());
  const [correction, setCorrection] = useState<'tool-history' | 'tool-settings' | null>(null);
  const observed = useRef(new Set<string>());
  const closed = useRef(new Set<string>());
  const foreignKey = useRef<string | undefined>(undefined);
  const active = useRef<{controller: AbortController; background: boolean} | null>(null);
  const mounted = useRef<AbortController | null>(null);
  const callbacks = useRef({
    onAccepted,
    onVersionChanged,
    onConfigurationUnavailable,
    draftRevision,
    configurationIdentity
  });
  callbacks.current = {onAccepted, onVersionChanged, onConfigurationUnavailable, draftRevision, configurationIdentity};
  const available = enabled || !!initial.saved || initial.damaged;

  function accept(value: ChatSendReceipt, observeImmediately = true) {
    if (value.state !== 'ACCEPTED' || observed.current.has(value.operationKey)) return true;
    const saved = local.current?.key === value.operationKey ? local.current : null;
    if (saved && saved.request.intent.mode !== 'REGENERATE' && !clearAcceptedDraft(context, conversationId, saved.workArea, saved.draftRevision)) {
      setStorageError(true);
      return false;
    }
    const matchingDraft = saved?.workArea === workArea && saved.request.intent.mode !== 'REGENERATE' ? saved.draftRevision : undefined;
    if (saved?.request.intent.mode) {
      callbacks.current.onAccepted(value, matchingDraft, observeImmediately, true);
    } else {
      callbacks.current.onAccepted(value, matchingDraft, observeImmediately);
    }
    observed.current.add(value.operationKey);
    return true;
  }

  function finishLocal(operationKey: string) {
    if (local.current?.key !== operationKey) return;
    const saved = readValue<SavedSend>(key);
    if (saved.warning || (saved.value?.key === operationKey && !removeValue(key))) {
      setStorageError(true);
      return;
    }
    local.current = null;
    setUnregistered(false);
    setStorageError(false);
  }

  function requireReceipt(value: ChatSendReceipt, expectedKey?: string) {
    if (value.conversationId !== conversationId || !value.operationKey ||
      (expectedKey && value.operationKey !== expectedKey) || !['PENDING', 'ACCEPTED', 'NOT_ACCEPTED'].includes(value.state) ||
      !['INVOCATION', 'RUN'].includes(value.kind) || !Number.isFinite(Date.parse(value.deadline)) ||
      value.state === 'ACCEPTED' && (!value.executionId || !value.turnId || !value.acceptedAt))
      throw new Error('Invalid chat command receipt');
    return value;
  }

  function apply(value: ChatSendReceipt) {
    requireReceipt(value);
    if (value.state === 'PENDING') {
      if (closed.current.has(value.operationKey)) return;
      setPending(value);
      if (local.current?.key === value.operationKey) setUnregistered(false);
      return;
    }
    closed.current.add(value.operationKey);
    if (foreignKey.current === value.operationKey) foreignKey.current = undefined;
    setPending(old => old?.operationKey === value.operationKey ? null : old);
    setLastReceipt(value);
    if (value.state === 'ACCEPTED') {
      const preview = previewByOperation.current.get(value.operationKey);
      if (preview) setPreviews(previous => ({
        ...previous,
        [`${value.kind === 'RUN' ? 'TOOL_CHAT_RUN' : value.kind}:${value.executionId}`]: preview
      }));
    }
    previewByOperation.current.delete(value.operationKey);
    if (!accept(value)) return;
    finishLocal(value.operationKey);
  }

  function findLocal() {
    const stored = readValue<SavedSend>(key);
    if (stored.warning || !validSavedSend(stored.value, context, conversationId)) {
      setStorageError(true);
      throw new Error('Invalid saved chat command');
    }
    if (stored.value && stored.value.key !== local.current?.key) {
      local.current = stored.value;
      setUnregistered(true);
    }
    return local.current;
  }

  async function refresh(signal: AbortSignal, includeRecent: boolean) {
    const options = {signal};
    const original = findLocal();
    const foreign = foreignKey.current;
    const [known, waiting, recent, settings, previousForeign] = await Promise.all([
      original ? getChatCommandStatus({...query, operationKey: original.key}, options) : null,
      getChatCommandStatus(query, options),
      includeRecent ? getRecentChatCommands(query, options) : [],
      getChatDefaults(query, options),
      foreign && foreign !== original?.key
        ? getChatCommandStatus({...query, operationKey: foreign}, options) : null,
    ]);
    signal.throwIfAborted();
    setDefaults(settings);
    if (known && original) requireReceipt(known, original.key);
    const originalReceipt = known ?? recent.find(value => value.operationKey === original?.key);
    if (originalReceipt) apply(originalReceipt);
    if (previousForeign) apply(requireReceipt(previousForeign, foreign));
    if (waiting) {
      if (waiting.operationKey !== original?.key && waiting.state === 'PENDING') foreignKey.current = waiting.operationKey;
      apply(waiting);
    } else if (originalReceipt?.state !== 'PENDING' && previousForeign?.state !== 'PENDING') setPending(null);
    const latestAccepted = recent.find(value => value.state === 'ACCEPTED');
    if (latestAccepted && originalReceipt?.operationKey !== latestAccepted.operationKey) accept(requireReceipt(latestAccepted), false);
    setReady(true);
    return {receipt: waiting ?? originalReceipt ?? previousForeign, settings};
  }

  // Explicit actions do their own fresh reads and can supersede a passive refresh.
  async function run(action: (signal: AbortSignal) => Promise<void>, fallback: string,
                     kind: 'background' | 'send' | 'check' | 'other' = 'other') {
    const background = kind === 'background';
    const previous = active.current;
    if (!mounted.current || mounted.current.signal.aborted || (previous && (background || !previous.background))) return;
    previous?.controller.abort();
    const controller = new AbortController();
    const credential = currentAiCredential();
    const operation = {controller, background};
    active.current = operation;
    setForeground(background ? null : kind);
    if (!background) {
      setProblem('');
      setCorrection(null);
    }
    try {
      await action(controller.signal);
      if (!controller.signal.aborted && credential === currentAiCredential()) setRefreshProblem('');
    } catch (error) {
      if (!controller.signal.aborted && credential === currentAiCredential()) {
        if (background) {
          setRefreshProblem(error instanceof AiApiError ? error.message : fallback);
        } else if (error instanceof AiApiError && error.code === '205008') {
          setCorrection('tool-history');
          setProblem('当前工具无法使用这组资料或历史。可以停用本轮工具，或调整历史后再预检。');
        } else if (error instanceof AiApiError && ['205035', '205036', '205052'].includes(error.code ?? '')) {
          setCorrection('tool-settings');
          setProblem(error.message);
        } else {
          setProblem(versionChanged(error) ? '会话、资料或确认已变化，请核对更新后的配置，再发起预检。'
            : error instanceof AiApiError ? error.message : fallback);
        }
        if (versionChanged(error)) callbacks.current.onVersionChanged();
        if (error instanceof AiApiError && error.code === '205001') callbacks.current.onConfigurationUnavailable?.();
      }
    } finally {
      if (active.current === operation) {
        active.current = null;
        if (!controller.signal.aborted && credential === currentAiCredential()) setForeground(null);
      }
    }
  }

  const reload = (background = false) => run(async signal => {
    await refresh(signal, true);
  }, '无法读取发送和会话配置，请重试。', background ? 'background' : 'other');

  useEffect(() => {
    if (!available) return;
    const controller = new AbortController();
    mounted.current = controller;
    const refreshInBackground = () => void reload(true);
    const logout = (event: Event) => {
      if ((event as CustomEvent).detail === context.userId) {
        controller.abort();
        active.current?.controller.abort();
      }
    };
    const storage = (event: StorageEvent) => {
      if (event.key === key) refreshInBackground();
    };
    const visible = () => {
      if (document.visibilityState !== 'hidden') refreshInBackground();
    };
    const defaultsChanged = (event: Event) => {
      if ((event as CustomEvent).detail === storageKey(context, 'chat-defaults-apply', conversationId)) refreshInBackground();
    };
    refreshInBackground();
    window.addEventListener(CHAT_DEFAULTS_CHANGED, defaultsChanged);
    window.addEventListener('focus', refreshInBackground);
    document.addEventListener('visibilitychange', visible);
    window.addEventListener('storage', storage);
    window.addEventListener('arte-account-session-cleared', logout);
    return () => {
      controller.abort();
      active.current?.controller.abort();
      active.current = null;
      window.removeEventListener(CHAT_DEFAULTS_CHANGED, defaultsChanged);
      window.removeEventListener('focus', refreshInBackground);
      document.removeEventListener('visibilitychange', visible);
      window.removeEventListener('storage', storage);
      window.removeEventListener('arte-account-session-cleared', logout);
    };
  }, [key, available]);

  async function transmit(original: SavedSend, signal: AbortSignal, firstAttempt = false) {
    try {
      const receipt = await sendChatCommand(original.request, original.key, {signal});
      signal.throwIfAborted();
      apply(requireReceipt(receipt, original.key));
    } catch (error) {
      signal.throwIfAborted();
      // A coded, pre-registration refusal can release this attempt only when the exact key has no receipt.
      // An absent read after a timeout or transport failure never releases the attempt.
      const definitive = error instanceof AiApiError && !!error.code &&
        [400, 401, 403, 404, 409, 410, 422].includes(error.httpStatus);
      // Version conflict after resubmitting the identical ticket is terminal pre-registration:
      // an accepted or pending registration of that exact key is checked before ticket validation.
      if (definitive && (firstAttempt || versionChanged(error))) {
        const {receipt} = await refresh(signal, true);
        if (receipt?.operationKey === original.key || local.current?.key !== original.key) return;
        finishLocal(original.key);
      }
      throw error;
    }
  }

  function start(intent: Omit<ChatCommandIntent, 'defaultsVersion'> | Omit<MediaChatCommandIntent, 'defaultsVersion'>
                   | Omit<RegenerateMediaChatCommandIntent, 'defaultsVersion'>, revision: string,
                 confirmFee?: (plan: ChatPreview) => Promise<boolean>) {
    if (!enabled || !ready || local.current || pending || storageError) return;
    const identity = callbacks.current.configurationIdentity;
    return run(async signal => {
      setLastReceipt(null);
      const {receipt, settings} = await refresh(signal, false);
      if (receipt?.state === 'PENDING' || local.current) return;
      const versioned = {...intent, defaultsVersion: settings.version};
      const automaticIntent = 'resources' in versioned && versioned.resources.some(resource => resource.rangeRef === '@auto-classified-v1')
        ? JSON.stringify(versioned) : undefined;
      const reuse = automaticIntent && prepared?.automaticIntent === automaticIntent && prepared.revision === revision
        && prepared.identity === identity && !expired(prepared.plan.expiresAt);
      const plan = reuse ? prepared.plan : await preflightChat({scope: context.scope, intent: versioned}, {signal});
      signal.throwIfAborted();
      setPrepared({revision, identity, plan, automaticIntent});
      if (automaticIntent && !reuse) return;
      if (plan.requiresImageConfirmation || plan.requiresDocumentConfirmation) {
        if (!confirmFee || !await confirmFee(plan)) {
          return;
        }
        signal.throwIfAborted();
      }
      if (callbacks.current.draftRevision !== revision || callbacks.current.configurationIdentity !== identity) {
        setProblem('发送内容或配置已更改，请重新发送。');
        return;
      }
      if (expired(plan.expiresAt)) {
        setProblem('本轮预检已过期，请重新发送。');
        return;
      }
      if (findLocal()) {
        await refresh(signal, true);
        return;
      }
      const original: SavedSend = {
        key: crypto.randomUUID(), workArea, draftRevision: revision,
        request: {scope: context.scope, intent: versioned, confirmation: plan.confirmation, mode: 'ONCE'},
      };
      if (!writeValue(key, original)) {
        setStorageError(true);
        return;
      }
      previewByOperation.current.set(original.key, plan);
      local.current = original;
      setUnregistered(true);
      await transmit(original, signal, true);
    }, '预检或原发送尚未确认，请核对当前状态。', 'send');
  }

  function recover(action: 'check' | 'continue' | 'withdraw') {
    return run(async signal => {
      const original = findLocal();
      const originalKey = original?.key ?? pending?.operationKey ?? foreignKey.current;
      const known = originalKey ? await getChatCommandStatus({...query, operationKey: originalKey}, {signal}) : null;
      if (known) requireReceipt(known, originalKey);
      const waiting = known ?? await getChatCommandStatus(query, {signal});
      signal.throwIfAborted();
      if (waiting) apply(waiting);
      else setPending(null);
      if (waiting?.state === 'PENDING') {
        const target = {...query, operationKey: waiting.operationKey};
        const result = action === 'withdraw' ? await closeChatCommand(target, 'withdraw', {signal})
          : expired(waiting.deadline) ? await closeChatCommand(target, 'reconcile', {signal})
            : action === 'continue' ? await continueChatCommand(target, {signal}) : null;
        signal.throwIfAborted();
        if (result) apply(requireReceipt(result, target.operationKey));
      } else if (!waiting && original) {
        if (action === 'continue') await transmit(original, signal);
      } else if (action === 'check') {
        await refresh(signal, true);
      }
    }, '暂无明确的受理结论，请继续核对原发送。', action === 'check' ? 'check' : 'other');
  }

  return {
    available,
    ready,
    defaults,
    busy,
    sending: foreground === 'send',
    checking: foreground === 'check',
    problem: problem || refreshProblem,
    correction,
    storageError,
    pending,
    unregistered,
    lastReceipt,
    previews,
    draftPreview: prepared && prepared.revision === draftRevision && prepared.identity === configurationIdentity &&
      !expired(prepared.plan.expiresAt) ? prepared.plan : undefined,
    reload,
    start,
    recover,
    retryStorage: () => {
      const current = readValue<SavedSend>(key);
      if (!current.warning && validSavedSend(current.value, context, conversationId)) {
        setStorageError(false);
        void reload();
      }
    },
  };
}
