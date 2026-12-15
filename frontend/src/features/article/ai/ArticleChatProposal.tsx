import {Alert, Button, Flex, Input, Modal, Select, Typography} from 'antd';
import {useEffect, useRef, useState} from 'react';
import {sidebarConfirmButton} from '@/components/Article/components/sidebar/sidebarDialogShortcut';
import type {ChatResultEvidence} from '@/services/arte-ai/chatCommands';
import {AiApiError} from '@/services/arte-ai/request';
import {
  adoptArticleChatProposal,
  type ArticleAiAdopted,
  type ArticleAiBase,
  type ArticleAiInsertion,
  type ArticleChatAction,
  articleChatAdoptionReceipt,
  type ArticleChatConfirm,
  type ArticleChatLocate,
  type ArticleChatPreview,
  prepareArticleChatProposal,
} from '@/services/arte-article/ai';
import {type ArticleTarget, getWritingHistory} from '@/services/arte-article/writing';
import {sameArticleBase} from '@/services/arte-article/contract';
import {type BrowserContext, readValue, removeValue, storageKey, writeValue} from '@/features/ai/storage';
import type {CapturedRange} from './ArticleAiPanel';

const actionLabels: Record<ArticleChatAction, string> = {
  APPEND: '追加到正文末尾', INSERT_AT_CURSOR: '插入到当前光标位置', REPLACE: '替换当前选区',
  SUMMARY: '采纳为文章摘要', NEW_ARTICLE: '另存为私有文章',
};

export type CapturedChatCursor = { base: ArticleAiBase; insertion: ArticleAiInsertion; hasBefore?: boolean; hasAfter?: boolean };
export type CapturedChatSpan = {
  base: ArticleAiBase;
  start: ArticleAiInsertion;
  end: ArticleAiInsertion;
  text: string;
  hasBefore: boolean;
  hasAfter: boolean;
};
export type ChatAdoption = {
  evidence: ChatResultEvidence;
  availability: Availability;
  cursor?: CapturedChatCursor;
  sourceArticle?: { target: ArticleTarget; title: string };
  newConversationQuestion?: string;
};

interface PendingAdoption {
  key: string;
  input: ArticleChatConfirm;
  base?: ArticleAiBase;
  action: ArticleChatAction;
}

export function readPendingArticleAdoption(context: BrowserContext, target: ArticleTarget) {
  const stored = readValue<PendingAdoption>(storageKey(context, 'article-shared-chat-adoption', target.articleId));
  const pending = stored.value;
  if (pending && (!pending.key || !pending.input?.proposalId || pending.input.target?.articleId !== target.articleId ||
    pending.input.target?.scope?.tenantId !== target.scope.tenantId || pending.input.target?.scope?.workspaceId !== target.scope.workspaceId ||
    !Object.hasOwn(actionLabels, pending.action))) return {value: null, warning: '采纳记录与当前文章不匹配。'};
  return stored;
}

export function articleRejection(error: unknown) {
  return error instanceof AiApiError && !!error.code && [400, 409, 410, 422].includes(error.httpStatus) &&
    !['205027', 'IDEMPOTENCY_CONFLICT'].includes(error.code);
}

export interface Availability {
  actions: ArticleChatAction[];
  reason: string | null;
}

export default function ArticleChatProposal({
                                              context, target, result, onClose, base, clean, editable, instance,
                                              capture, onAdopt, onAdoptionPendingChange, onPrepareQuestion, articleTitle
                                            }: {
  context: BrowserContext;
  target: ArticleTarget;
  result: ChatAdoption | null;
  onClose: () => void;
  base: ArticleAiBase;
  clean: boolean;
  editable: boolean;
  instance: string;
  articleTitle: string;
  capture: () => CapturedRange;
  onAdopt: (value: ArticleAiAdopted, original: ArticleAiBase | undefined, metadataOnly: boolean) => Promise<void>;
  onAdoptionPendingChange?: (pending: boolean) => void;
  onPrepareQuestion?: (question: string) => void;
}) {
  const key = storageKey(context, 'article-shared-chat-adoption', target.articleId);
  const [restored, setRestored] = useState(() => readPendingArticleAdoption(context, target));
  const availability = result?.availability;
  const evidence = result?.evidence;
  const sourceArticle = result?.sourceArticle;
  const newConversationQuestion = result?.newConversationQuestion;
  const includesCurrentArticle = evidence?.sources.some(({resource}) =>
    resource.resourceType === 'article' && resource.resourceId === target.articleId);
  const [sourceNames, setSourceNames] = useState<string[]>([]);
  useEffect(() => {
    if (!sourceArticle || !evidence || includesCurrentArticle || availability?.reason !== 'PROPAGATION_DENIED') return;
    const controller = new AbortController();
    const refs = new Map(evidence.sources.map(({resource}) => [resource.resourceId, resource]));
    const foreign = [...refs.values()].filter(ref => ref.resourceType === 'article' && ref.resourceId !== target.articleId);
    void Promise.all(foreign.map(async ref => {
      if (ref.resourceId === sourceArticle.target.articleId) return sourceArticle.title;
      const version = Number(ref.version);
      if (!Number.isSafeInteger(version) || version < 1 || version >= Number.MAX_SAFE_INTEGER) return null;
      try {
        const revisions = await getWritingHistory({
          scope: target.scope,
          articleId: ref.resourceId
        }, version + 1, controller.signal);
        return revisions.find(revision => revision.revisionNo === version)?.title ?? null;
      } catch {
        return null;
      }
    })).then(names => {
      if (!controller.signal.aborted) setSourceNames([...new Set(names.filter((name): name is string => !!name))]);
    });
    return () => controller.abort();
  }, [sourceArticle, evidence, includesCurrentArticle, availability, target]);
  const [action, setAction] = useState<ArticleChatAction>();
  const [preview, setPreview] = useState<ArticleChatPreview>();
  const [edited, setEdited] = useState<string>();
  const [title, setTitle] = useState('');
  const [failure, setFailure] = useState('');
  const [busy, setBusy] = useState(false);
  const active = useRef<AbortController | null>(null);
  useEffect(() => () => active.current?.abort(), []);

  function run(work: (signal: AbortSignal) => Promise<void>, adopting = false) {
    if (active.current) return;
    const controller = new AbortController();
    active.current = controller;
    setBusy(true);
    setFailure('');
    if (adopting) onAdoptionPendingChange?.(true);
    void work(controller.signal).catch(error => {
      if (!controller.signal.aborted) setFailure(error instanceof Error ? error.message : '操作待确认，请重试。');
    }).finally(() => {
      if (adopting) onAdoptionPendingChange?.(false);
      if (active.current === controller) active.current = null;
      if (!controller.signal.aborted) setBusy(false);
    });
  }

  const choices = availability?.actions.filter(value => value === 'NEW_ARTICLE' || editable && (value !== 'SUMMARY' || !base.draftId)) ?? [];
  const text = edited ?? preview?.suggestedText ?? '';
  const stale = !!preview?.fixed.selection.base && (!sameArticleBase(preview.fixed.selection.base, base) || !clean || !editable);
  const cursor = action === 'INSERT_AT_CURSOR' ? result?.cursor : undefined;
  const cursorUnavailable = action === 'INSERT_AT_CURSOR' && (!cursor || !sameArticleBase(cursor.base, base));
  const canPrepare = !!action && !cursorUnavailable && (action === 'NEW_ARTICLE' || clean && editable);
  const [now, setNow] = useState(Date.now);
  useEffect(() => {
    if (!preview) return;
    const remaining = Date.parse(preview.fixed.expiresAt) - Date.now();
    const timer = window.setTimeout(() => setNow(Date.now()), Math.max(0, remaining) + 10);
    return () => window.clearTimeout(timer);
  }, [preview]);
  const expired = !!preview && Date.parse(preview.fixed.expiresAt) <= now;
  const maxLength = preview?.fixed.selection.action === 'SUMMARY' ? 1000 : 128000;

  function prepare() {
    if (!evidence || !action || !canPrepare) return;
    run(async signal => {
      const captured = action === 'REPLACE' ? capture() : undefined;
      const locate: ArticleChatLocate = {target, candidate: evidence.query, sourceArticle: sourceArticle?.target};
      const result = await prepareArticleChatProposal({
        locate, action,
        ...(action !== 'NEW_ARTICLE' ? {base: cursor?.base ?? captured?.base ?? base} : {}),
        ...(captured ? {range: captured.range} : {}),
        ...(cursor ? {insertion: cursor.insertion} : {}),
      }, {signal});
      signal.throwIfAborted();
      setPreview(result.body.data);
      setEdited(undefined);
    });
  }

  function adopt() {
    if (!restored.value && (!preview || stale || expired || !text.trim() || text.length > maxLength)) return;
    run(async signal => {
      const stored = readPendingArticleAdoption(context, target);
      if (stored.warning || restored.warning) throw new Error('无法安全读取原采纳记录。');
      const original = stored.value ?? {
        key: crypto.randomUUID(),
        input: {
          target,
          proposalId: preview!.proposalId,
          edited: edited?.trim(),
          title: title.trim() || undefined,
          editorInstance: instance
        },
        base: preview!.fixed.selection.base ?? undefined,
        action: preview!.fixed.selection.action,
      };
      if (!writeValue(key, original)) throw new Error('浏览器无法保存原采纳键，请检查存储。');
      setRestored({value: original, warning: null});
      let receipt;
      try {
        receipt = stored.value ? await articleChatAdoptionReceipt(target, original.key, {signal}).catch(error => {
          if (error instanceof AiApiError && error.httpStatus === 404) return null;
          throw error;
        }) : null;
        receipt ??= await adoptArticleChatProposal(original.input, original.key, {signal});
      } catch (error) {
        if (articleRejection(error) && removeValue(key)) setRestored({value: null, warning: null});
        throw error;
      }
      signal.throwIfAborted();
      const value = receipt.body.data.value;
      if (receipt.body.data.status !== 1 || value.originalTarget.articleId !== target.articleId ||
        value.originalTarget.scope.tenantId !== target.scope.tenantId || value.originalTarget.scope.workspaceId !== target.scope.workspaceId)
        throw new Error('采纳回执待核对。');
      await onAdopt(value, original.base, original.action === 'SUMMARY');
      if (!removeValue(key)) throw new Error('浏览器无法清除原采纳记录。');
      setRestored({value: null, warning: null});
      setPreview(undefined);
      onClose();
    }, true);
  }

  const open = !!(evidence || restored.value || restored.warning);
  const confirming = busy && !!restored.value;
  return <Modal open={open} title="从会话回答准备文章提案" footer={null}
                onCancel={() => {
                  if (!confirming) onClose();
                }} closable={!confirming} keyboard={!confirming}
                mask={{closable: !confirming}} focusable={{trap: true, focusTriggerAfterClose: true}} destroyOnHidden>
    <Flex vertical gap={8}>
      {failure && <Alert type="warning" title={failure}/>}
      {restored.warning && <Alert type="warning" title="采纳记录无法读取，请检查浏览器存储。"/>}
      {restored.value ? <>
        <Alert type="info" title="原采纳结果待确认" description={actionLabels[restored.value.action]}/>
        <Button {...sidebarConfirmButton} type="primary" loading={busy} onClick={adopt}>核对原采纳操作</Button>
      </> : !preview ? <>
        {!availability && !failure && <Typography.Text role="status">正在核对可用操作…</Typography.Text>}
        {!!choices.length &&
          <Select aria-label="采纳方式" placeholder="选择采纳方式" value={action} onChange={setAction} disabled={busy}
                  options={choices.map(value => ({value, label: actionLabels[value]}))}/>}
        {availability && !choices.length && <>
          <Alert type="info" title={
            availability.reason === 'PROPAGATION_DENIED' && !includesCurrentArticle && sourceNames.length
              ? `此回答使用了${sourceNames.map(name => `《${name}》`).join('、')}的资料，未引用本文，无法采纳到本文。`
              : availability.reason === 'PROPAGATION_DENIED' ? '回答的资料来源或目标文章的权限不允许采纳。'
                : '当前回答在本文没有可用的采纳操作。'
          }/>
          {newConversationQuestion &&
            <Button {...sidebarConfirmButton} type="primary" disabled={!onPrepareQuestion} onClick={() => {
              if (!onPrepareQuestion) return;
            onClose();
              onPrepareQuestion(newConversationQuestion);
            }}>在本文新建会话并带入问题</Button>}
        </>}
        {action === 'REPLACE' && <Typography.Text>请先在正文选中文字，预览会固定当前选区。</Typography.Text>}
        {cursorUnavailable && <Typography.Text>请关闭弹窗，在正文段落或标题内放置光标，再打开采纳。</Typography.Text>}
        {!!action && action !== 'NEW_ARTICLE' && !clean &&
          <Typography.Text type="secondary">请先保存或同步当前正文，再预览采纳。</Typography.Text>}
        {!!choices.length &&
          <Button {...sidebarConfirmButton} type="primary" disabled={!canPrepare} loading={busy}
                  onClick={prepare}>预览提案</Button>}
      </> : <>
        <Typography.Text strong>{actionLabels[preview.fixed.selection.action]}</Typography.Text>
        {sourceArticle && <Typography.Text type="secondary">
          确认后将在《{articleTitle}》保留一份来自《{sourceArticle.title}》的会话历史。
        </Typography.Text>}
        <Typography.Text>目标 {articleTitle}{preview.fixed.selection.base
          ? preview.fixed.selection.base.draftId ? ` · 私有草稿 v${preview.fixed.selection.base.draftRevision} · 仅本人可见`
            : ` · 正式修订 ${preview.fixed.selection.base.revisionNo} · 现有授权读者可见`
          : ' · 当前空间的新私有文章'}</Typography.Text>
        {preview.fixed.selection.range && <Typography.Text>
          选区 {preview.fixed.selection.range.from}–{preview.fixed.selection.range.to}
        </Typography.Text>}
        {preview.originalText !== null && <details open>
          <summary>{action === 'SUMMARY' ? '当前正式摘要' : action === 'INSERT_AT_CURSOR' ? '插入位置' : '固定原文'}</summary>
          <div className="max-h-32 overflow-auto whitespace-pre-wrap">{preview.originalText || '空'}</div>
        </details>}
        {(stale || expired) && <Alert type="warning"
                                      title={expired ? '提案预览已过期，请重新预览。' : '目标版本已变化或正文尚未同步，请重新预览。'}/>}
        {!!evidence?.sources.length && <details>
          <summary>本提案固定来源 · {evidence.sources.length} 项</summary>
          {evidence.sources.map(source => <div key={source.citationId}>
            {source.resource.resourceId} ·
            修订 {source.resource.version}{source.resource.rangeRef && ` · ${source.resource.rangeRef}`}
          </div>)}
        </details>}
        {edited === undefined ? <div className="max-h-48 overflow-auto whitespace-pre-wrap">{text}</div>
          : <Input.TextArea aria-label="编辑提案内容" rows={5} maxLength={maxLength} value={edited}
                            onChange={event => setEdited(event.target.value)}/>}
        {action === 'NEW_ARTICLE' && <Input aria-label="新文章标题" placeholder="AI 写作成果" maxLength={500}
                                            value={title} onChange={event => setTitle(event.target.value)}/>}
        <Flex gap={6} wrap>
          <Button onClick={() => setPreview(undefined)} disabled={busy}>返回</Button>
          {edited === undefined && <Button disabled={busy} onClick={() => setEdited(text)}>编辑建议</Button>}
          <Button {...sidebarConfirmButton} type="primary" loading={busy}
                  disabled={stale || expired || !text.trim() || text.length > maxLength}
                  onClick={adopt}>
            {action === 'SUMMARY' ? '采纳为文章摘要' : edited === undefined ? '直接采纳' : '采纳编辑后的内容'}
          </Button>
        </Flex>
      </>}
    </Flex>
  </Modal>;
}
