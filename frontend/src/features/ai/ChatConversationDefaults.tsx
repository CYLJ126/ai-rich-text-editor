import React, {useEffect, useRef, useState} from 'react';
import {Alert, Button, Flex, Select, type SelectProps, Typography} from 'antd';
import {
  applyChatDefaults,
  CHAT_DEFAULTS_CHANGED,
  type ChatDefaults,
  type ChatDefaultSettings,
  getChatDefaults,
  getConfirmedChatScope,
  revokeConfirmedChatScope
} from '@/services/arte-ai/chatCommands';
import {AiApiError} from '@/services/arte-ai/request';
import {referenceKey, toolBindingReference, useChatSelectionDirectory} from './ChatComposer';
import {type BrowserContext, readValue, removeValue, storageKey, writeValue} from './storage';
import {ACTION_SUCCESS_NOTICE_MS, useActionNotice} from './useActionNotice';

interface PendingDefaults {
  key: string;
  expectedVersion: number;
  settings: ChatDefaultSettings;
}

/** Mount for a single subject, scope and conversation. Both entries use the same version and command. */
function readPendingDefaults(key: string) {
  const saved = readValue<PendingDefaults>(key);
  return saved.value && (typeof saved.value.key !== 'string' || !Number.isSafeInteger(saved.value.expectedVersion) ||
    !Array.isArray(saved.value.settings?.tools))
    ? {value: null, warning: '默认配置恢复记录无法读取。'} : saved;
}

export default function ChatConversationDefaults({context, conversationId, writable, active, selectProps}: {
  context: BrowserContext; conversationId: string; writable: boolean; active: boolean;
  selectProps?: Pick<SelectProps, 'classNames' | 'maxTagCount' | 'virtual'>;
}) {
  const target = storageKey(context, 'chat-defaults-apply', conversationId);
  const query = {scope: context.scope, conversationId};
  const directory = useChatSelectionDirectory(context, active);
  const [applied, setApplied] = useState<ChatDefaults | null>(null);
  const [draft, setDraft] = useState<{ expectedVersion: number; settings: ChatDefaultSettings } | null>(null);
  const [saved, setSaved] = useState(() => readPendingDefaults(target));
  const [confirmed, setConfirmed] = useState<Awaited<ReturnType<typeof getConfirmedChatScope>>>(null);
  const [loading, setLoading] = useState(false);
  const [notice, setNotice] = useActionNotice();
  const requests = useRef<AbortController | null>(null);
  const mounted = useRef<AbortController | null>(null);
  const run = async (action: (signal: AbortSignal) => Promise<void>) => {
    if (requests.current || !mounted.current || mounted.current.signal.aborted) return;
    const request = new AbortController();
    requests.current = request;
    setLoading(true);
    try {
      await action(request.signal);
    } catch (error) {
      if (!request.signal.aborted)
        setNotice(error instanceof AiApiError ? error.message : '请求未确认，请重试原操作。');
    } finally {
      if (requests.current === request) requests.current = null;
      if (!request.signal.aborted) setLoading(false);
    }
  };

  const read = async (signal: AbortSignal) => {
    const [settings, permission] = await Promise.all([getChatDefaults(query, {signal}), getConfirmedChatScope(query, {signal})]);
    signal.throwIfAborted();
    setApplied(settings);
    setConfirmed(permission);
  };
  const reload = () => void run(read);

  useEffect(() => {
    if (!active) return;
    const controller = new AbortController();
    mounted.current = controller;
    const logout = (event: Event) => {
      if ((event as CustomEvent).detail !== context.userId) return;
      controller.abort();
      requests.current?.abort();
    };
    directory.open();
    setLoading(false);
    reload();
    window.addEventListener('focus', reload);
    window.addEventListener('arte-account-session-cleared', logout);
    return () => {
      controller.abort();
      requests.current?.abort();
      requests.current = null;
      window.removeEventListener('focus', reload);
      window.removeEventListener('arte-account-session-cleared', logout);
    };
  }, [active, target]);

  function apply() {
    if (!applied || !writable || saved.warning || (!draft && !saved.value)) return;
    void run(async signal => {
      const stored = readPendingDefaults(target);
      if (stored.warning) {
        setSaved(stored);
        return;
      }
      const original = stored.value ?? (draft && {...draft, key: crypto.randomUUID()});
      if (!original) {
        setSaved(stored);
        return;
      }
      if (!writeValue(target, original)) {
        setNotice('浏览器无法保存原配置操作，请检查存储。');
        return;
      }
      setSaved({value: original, warning: null});
      try {
        const result = await applyChatDefaults(query, {
          expectedVersion: original.expectedVersion,
          settings: original.settings
        }, original.key, {signal});
        signal.throwIfAborted();
        setApplied(result);
        setDraft(null);
        setNotice('会话默认值已保存，两个入口共用。', ACTION_SUCCESS_NOTICE_MS);
        window.dispatchEvent(new CustomEvent(CHAT_DEFAULTS_CHANGED, {detail: target}));
      } catch (error) {
        if (!(error instanceof AiApiError && error.httpStatus >= 400 && error.httpStatus < 500)) throw error;
        setDraft({expectedVersion: original.expectedVersion, settings: original.settings});
        setNotice('配置未应用。请查看最新默认值，再决定是否使用保留的选择。');
        await read(signal);
      }
      if (removeValue(target)) setSaved({value: null, warning: null});
      else setNotice('操作结果已核对，浏览器恢复记录仍待清除。');
    });
  }

  const value = draft?.settings ?? applied?.settings;
  const stale = !!draft && !!applied && draft.expectedVersion !== applied.version;
  const edit = (settings: ChatDefaultSettings) => {
    if (applied) setDraft({expectedVersion: draft?.expectedVersion ?? applied.version, settings});
  };
  const disabled = !writable || !applied || loading || !!saved.value || !!saved.warning;
  const assistantRefs = [...new Map([...(value?.assistant ? [value.assistant] : []), ...directory.assistants.map(x => x.chatProfile)]
    .map(ref => [referenceKey(ref), ref])).values()];
  const toolRefs = [...new Map([...(value?.tools ?? []), ...directory.tools.map(toolBindingReference)].map(ref => [referenceKey(ref), ref])).values()];

  return <Flex vertical gap={8}>
    {saved.warning && <Alert type="warning" title="默认配置恢复记录无法读取，请检查浏览器存储。"/>}
    <Select {...selectProps} aria-label="会话默认助手" placeholder="默认助手 · 无" allowClear disabled={disabled}
            loading={directory.loading} value={value?.assistant ? referenceKey(value.assistant) : undefined}
            options={assistantRefs.map(ref => ({value: referenceKey(ref), label: directory.assistantName(ref)}))}
            onChange={key => value && edit({
              ...value,
              assistant: assistantRefs.find(ref => referenceKey(ref) === key) ?? null
            })}/>
    <Select {...selectProps} mode="multiple" aria-label="会话默认工具" placeholder="默认工具 · 无" disabled={disabled}
            loading={directory.loading} value={value?.tools.map(referenceKey) ?? []}
            options={toolRefs.map(ref => ({value: referenceKey(ref), label: directory.toolName(ref)}))}
            onChange={keys => value && edit({
              ...value,
              tools: keys.flatMap(key => toolRefs.filter(ref => referenceKey(ref) === key))
            })}/>
    <Typography.Text type="secondary">两个入口共用会话默认值。保存后，新消息仍按实际资料和费用预检。</Typography.Text>
    {directory.issue && <Alert type="warning" title={directory.issue}
                               action={<Button onClick={directory.retry}>重读目录</Button>}/>}
    {stale && <Alert type="warning" title="另一入口已更新会话默认值"
                     description={applied && `当前助手 ${applied.settings.assistant ? directory.assistantName(applied.settings.assistant) : '无'}，工具 ${applied.settings.tools.map(directory.toolName).join('、') || '无'}。`}
                     action={<Button disabled={disabled} onClick={() => setDraft({
                       expectedVersion: applied!.version,
                       settings: draft!.settings
                     })}>保留我的选择</Button>}/>}
    <Flex gap={8} wrap className="ai-chat-defaults-actions">
      <Button onClick={apply} loading={loading}
              disabled={!writable || !applied || (!saved.value && (!draft || stale)) || !!saved.warning}>
        {saved.value ? '核对原默认配置操作' : '应用会话默认值'}
      </Button>
      {draft && !saved.value && <Button disabled={loading} onClick={() => setDraft(null)}>取消修改</Button>}
      <Button onClick={reload} disabled={loading}>刷新会话配置</Button>
    </Flex>
    {confirmed && <details>
      <summary>已允许在相同范围内沿用</summary>
      <div className="ai-chat-defaults-scope">
        <div>模型 {confirmed.binding.id}@{confirmed.binding.version}</div>
        <div>助手 {confirmed.effective.assistant ? directory.assistantName(confirmed.effective.assistant) : '无'}</div>
        <div>工具 {confirmed.effective.tools.map(directory.toolName).join('、') || '无'}</div>
        <div>账户 {confirmed.accountRefs.join('、')}</div>
        <div>费用上限 {confirmed.fees.map(fee => `${fee.amount} ${fee.currency}`).join('、')}</div>
        <Button disabled={!writable || loading} onClick={() => void run(async signal => {
          const revoked = await revokeConfirmedChatScope(query, confirmed.version, {signal});
          signal.throwIfAborted();
          await read(signal);
          if (revoked) {
            setNotice('已撤回沿用授权。', ACTION_SUCCESS_NOTICE_MS);
          } else {
            setNotice('该确认范围已变更，请核对当前授权。');
          }
        })}>撤回沿用授权</Button>
      </div>
    </details>}
    {notice && <Typography.Text role="status">{notice}</Typography.Text>}
  </Flex>;
}
