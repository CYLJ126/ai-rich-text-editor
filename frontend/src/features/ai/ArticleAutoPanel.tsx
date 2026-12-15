import {Alert, Button, Flex, Typography} from 'antd';
import {useEffect, useRef, useState} from 'react';
import type {ResourceSelection} from '@/services/arte-ai/chatCommands';
import {type ArticleAutoQuote, type ArticleAutoStatus, confirmArticleChatAuto, getArticleChatAuto,
  quoteArticleChatAuto} from '@/services/arte-article/ai';
import {getWritingCapabilities} from '@/services/arte-article/writing';
import type {ComposerMaterial} from './chatComposerDraft';
import type {ChatDraftSources} from './ChatSourcesPanel';
import {type BrowserContext, readValue, storageKey, writeValue} from './storage';

type SavedPreparation = {draftKey: string; identity: string; quote?: ArticleAutoQuote};
const pending = new Set(['ACCEPTED', 'QUEUED', 'RUNNING', 'AWAITING_ACCEPTANCE']);
const labels = {FACT: '文内相关段落', OVERVIEW: '目录、摘要及正文摘录', REVIEW: '已保存全文', UNCERTAIN: '需要手动选择'};

export default function ArticleAutoPanel({context, draft, onApply}: {
  context: BrowserContext;
  draft: ChatDraftSources;
  onApply: (original: ComposerMaterial, selection: ResourceSelection) => boolean;
}) {
  const [enabled, setEnabled] = useState(false);
  const [snapshot, setSnapshot] = useState<SavedPreparation>();
  const [status, setStatus] = useState<ArticleAutoStatus>();
  const [busy, setBusy] = useState(false);
  const [problem, setProblem] = useState<string>();
  const operation = useRef<AbortController | undefined>(undefined);
  const article = draft.items.find(({selection}) => selection.resourceType === 'article' && !selection.draftId &&
    Number.isSafeInteger(Number(selection.version)) && Number(selection.version) > 0);
  const model = draft.model;
  const key = storageKey(context, 'article-auto-preparation', JSON.stringify([draft.conversationId, article?.selection.resourceId]));
  const identity = JSON.stringify([draft.draftRevision, article?.selection.version, model?.bindingId, model?.bindingVersion, model?.budgetRef]);

  useEffect(() => {
    const controller = new AbortController();
    void getWritingCapabilities(controller.signal).then(({data}) => {
      if (!controller.signal.aborted) setEnabled(data.capabilities.chatArticleAuto === true);
    }).catch(() => {});
    return () => controller.abort();
  }, []);

  useEffect(() => {
    operation.current?.abort();
    const saved = readValue<SavedPreparation>(key).value;
    setSnapshot(saved?.identity === identity ? saved : undefined);
    setStatus(undefined);
    setBusy(false);
    setProblem(undefined);
    return () => operation.current?.abort();
  }, [key, identity]);

  if (!enabled || !article || draft.autoSelected) return null;
  const question = draft.question?.trim() ?? '';
  const quote = snapshot?.quote;

  function save(saved: SavedPreparation) {
    if (!writeValue(key, saved)) throw new Error('无法保存原判别操作，请检查浏览器存储。');
    setSnapshot(saved);
  }

  async function operate(action: 'quote' | 'confirm' | 'check') {
    if (!article || !model || !draft.draftRevision) return;
    operation.current?.abort();
    const controller = new AbortController();
    const {signal} = controller;
    operation.current = controller;
    setBusy(true);
    setProblem(undefined);
    try {
      if (action === 'quote') {
        const original = snapshot ?? {draftKey: crypto.randomUUID(), identity};
        save(original);
        const {body: {data}} = await quoteArticleChatAuto({
          scope: context.scope, conversationId: draft.conversationId, articleId: article.selection.resourceId,
          revision: Number(article.selection.version), draftKey: original.draftKey, draftVersion: draft.draftRevision,
          question, binding: {type: 'binding', id: model.bindingId, version: model.bindingVersion},
          capability: {type: 'capability', id: model.capabilityId, version: model.capabilityVersion}, budgetRef: model.budgetRef,
        }, signal);
        if (!signal.aborted) save({...original, quote: data});
      } else if (quote) {
        const result = action === 'confirm'
          ? await confirmArticleChatAuto(context.scope, quote, signal)
          : await getArticleChatAuto(context.scope, quote.preparationId, signal);
        let current = result.body.data;
        if (!signal.aborted) setStatus(current);
        for (let attempt = 0; attempt < 20 && pending.has(current.state) && !signal.aborted; attempt++) {
          await new Promise(resolve => window.setTimeout(resolve, 750));
          if (signal.aborted) return;
          current = (await getArticleChatAuto(context.scope, quote.preparationId, signal)).body.data;
          if (!signal.aborted) setStatus(current);
        }
      }
    } catch (error) {
      if (!signal.aborted) setProblem(error instanceof Error ? error.message : '资料判别失败，请核对原状态。');
    } finally {
      if (!signal.aborted) setBusy(false);
    }
  }

  return <details>
    <summary>自动选择</summary>
    <Flex vertical gap={8} style={{marginTop: 8}}>
      <Typography.Text>{article.label} · 修订 {article.selection.version}</Typography.Text>
      <Typography.Text type="secondary">{model ? '准备资料时将用当前模型额外调用一次 AI 判别范围，可能产生费用。'
        : '请先选择可用的文本模型。'}</Typography.Text>
      {problem && <Alert type="warning" title={problem}/>}
      {!quote && <Button size="small" disabled={!model || !draft.canApplyTrial || !question || question.length > 2000}
                         loading={busy} onClick={() => void operate('quote')}>获取判别报价</Button>}
      {quote && <>
        <Typography.Text type="secondary">资料判别费用上限 {quote.quote.maximum.amount} {quote.quote.maximum.currency}</Typography.Text>
        <Flex wrap gap={6}>
          {(!status || status.state === 'QUOTED' || status.state === 'AWAITING_ACCEPTANCE') && <Button size="small"
                type="primary" loading={busy} disabled={Date.parse(quote.quoteUntil) <= Date.now()}
                onClick={() => void operate('confirm')}>确认并判别</Button>}
          <Button size="small" disabled={busy} onClick={() => void operate('check')}>核对判别状态</Button>
        </Flex>
      </>}
      {status?.state === 'UNKNOWN' && <Alert type="warning" title="资料判别待核对"/>}
      {status && pending.has(status.state) && <Typography.Text role="status">正在判别资料范围…</Typography.Text>}
      {status && ['FAILED', 'EXPIRED', 'CANCELLED', 'TIMED_OUT', 'INTERRUPTED'].includes(status.state) &&
        <Alert type="warning" title="资料判别未完成，请改用手动取材。"/>}
      {status?.intent && <Typography.Text>判别结果 · {labels[status.intent]}</Typography.Text>}
      {status?.intent && status.intent !== 'UNCERTAIN' && <Button size="small" disabled={!draft.canApplyTrial || busy}
        onClick={() => {
          if (!onApply(article, {resourceType: 'article', resourceId: article.selection.resourceId, version: article.selection.version,
            rangeRef: '@auto-classified-v1', credential: status.preparationId})) {
            setProblem('待发送资料已变更，请重新选择。');
          }
        }}>使用判别结果</Button>}
    </Flex>
  </details>;
}
