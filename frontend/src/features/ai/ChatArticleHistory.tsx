import {Alert, Button, Flex, Modal, Spin, Typography} from 'antd';
import {lazy, Suspense, useEffect, useRef, useState} from 'react';
import {
  type ChatResultEvidence,
  type FixedResourceReference,
  getChatTurnArticles
} from '@/services/arte-ai/chatCommands';
import {currentAiCredential} from '@/services/arte-ai/request';
import {type ArticleRevision, getWritingHistory, getWritingRevision} from '@/services/arte-article/writing';
import {ARTICLE_MARKDOWN_RANGE, ARTICLE_MARKDOWN_WHOLE} from './chatComposerDraft';
import type {BrowserContext} from './storage';

const VersionPreview = lazy(() => import('@/components/Article/ArticleVersionView')
  .then(module => ({default: module.VersionPreview})));

function articleRange(range?: string | null) {
  if (!range || range === ARTICLE_MARKDOWN_WHOLE) return ' · 整篇正文';
  if (range === `${ARTICLE_MARKDOWN_RANGE}summary`) return ' · 已保存摘要';
  if (range.startsWith(`${ARTICLE_MARKDOWN_RANGE}before:`)) return ' · 前文';
  if (range.startsWith(`${ARTICLE_MARKDOWN_RANGE}after:`)) return ' · 后文';
  if (range.startsWith('chapter:') || range.startsWith(`${ARTICLE_MARKDOWN_RANGE}chapter:`)) return ' · 章节';
  const selection = range?.match(/:(\d+):(\d+)$/);
  if (selection) return ` · 选区 ${selection[1]}–${selection[2]}`;
  return ' · 正文片段';
}

type Entry = {
  ref: FixedResourceReference;
  title?: string;
  attached?: boolean;
  used?: boolean;
  history?: boolean;
};

type Materials = Awaited<ReturnType<typeof getChatTurnArticles>>;

function articleEntries(submitted: Materials | undefined, evidence: ChatResultEvidence | null) {
  const entries = new Map<string, Entry>();
  const add = (ref: FixedResourceReference, flag: 'attached' | 'used' | 'history') => {
    if (ref.resourceType !== 'article') return;
    const key = JSON.stringify([ref.resourceId, ref.version, ref.draftId, ref.draftRevision, ref.rangeRef]);
    const entry = entries.get(key) ?? {ref};
    entry[flag] = true;
    entries.set(key, entry);
  };
  submitted?.articles.forEach(ref => add(ref, 'attached'));
  const historyIds = new Set(evidence?.historySources?.map(source => source.citationId));
  evidence?.sources.forEach(({resource, citationId}) => {
    if (!historyIds.has(citationId)) add(resource, 'used');
  });
  evidence?.historySources?.forEach(({resource}) => add(resource, 'history'));
  return [...entries.values()];
}

export function ChatArticleHistory({context, conversationId, turnId, evidence, evidenceLoading, evidenceUnavailable}: {
  context: BrowserContext;
  conversationId: string;
  turnId: string;
  evidence: ChatResultEvidence | null;
  evidenceLoading?: boolean;
  evidenceUnavailable: boolean;
}) {
  const [submitted, setSubmitted] = useState<Materials>();
  const [loadError, setLoadError] = useState(false);
  const [attempt, setAttempt] = useState(0);
  const [titles, setTitles] = useState<Record<string, string | null>>({});
  const [preview, setPreview] = useState<{
    ref: FixedResourceReference;
    revision?: ArticleRevision;
    error?: boolean
  }>();
  const previewRead = useRef<AbortController | null>(null);
  const entries = articleEntries(submitted, evidence);
  const titleKey = (ref: FixedResourceReference) => JSON.stringify([ref.resourceId, ref.version]);
  const titleKeys = JSON.stringify([...new Set(entries.map(({ref}) => titleKey(ref)))]);
  const {scope} = context;

  useEffect(() => {
    const controller = new AbortController();
    const credential = currentAiCredential();
    setLoadError(false);
    void getChatTurnArticles(scope, conversationId, turnId, {signal: controller.signal}).then(value => {
      if (!controller.signal.aborted && credential === currentAiCredential()) setSubmitted(value);
    }).catch(() => {
      if (!controller.signal.aborted && credential === currentAiCredential()) setLoadError(true);
    });
    return () => controller.abort();
  }, [scope, conversationId, turnId, attempt]);

  useEffect(() => {
    const controller = new AbortController();
    const credential = currentAiCredential();
    const keys = JSON.parse(titleKeys) as string[];
    setTitles({});
    void Promise.all(keys.map(async key => {
      const [articleId, version] = JSON.parse(key) as [string, string];
      const revision = Number(version);
      if (!Number.isSafeInteger(revision) || revision < 1 || revision >= Number.MAX_SAFE_INTEGER) return [key, null] as const;
      try {
        const rows = await getWritingHistory({scope, articleId}, revision + 1, controller.signal);
        return [key, rows.find(row => row.revisionNo === revision)?.title?.trim() || null] as const;
      } catch {
        return [key, null] as const;
      }
    })).then(rows => {
      if (!controller.signal.aborted && credential === currentAiCredential()) setTitles(Object.fromEntries(rows));
    });
    return () => controller.abort();
  }, [scope, titleKeys]);

  useEffect(() => () => previewRead.current?.abort(), []);

  function previewRevision(ref: FixedResourceReference) {
    previewRead.current?.abort();
    const controller = new AbortController();
    const credential = currentAiCredential();
    previewRead.current = controller;
    setPreview({ref});
    void getWritingRevision({
      scope,
      articleId: ref.resourceId
    }, Number(ref.version), controller.signal).then(revision => {
      if (revision.summary.revisionNo !== Number(ref.version)) throw new Error('Revision changed');
      if (!controller.signal.aborted && credential === currentAiCredential()) setPreview({ref, revision});
    }).catch(() => {
      if (!controller.signal.aborted && credential === currentAiCredential()) setPreview({ref, error: true});
    });
  }

  const articles = new Map<string, Entry[]>();
  for (const entry of entries) {
    const group = articles.get(entry.ref.resourceId) ?? [];
    group.push({...entry, title: titles[titleKey(entry.ref)] ?? undefined});
    articles.set(entry.ref.resourceId, group);
  }
  const visible = [...articles.entries()].filter(([, group]) => group.some(entry => entry.title));
  const unavailable = !!submitted?.unavailable || evidenceUnavailable || entries.some(({ref}) => titles[titleKey(ref)] === null);

  return <Flex vertical gap={4}>
    {(evidenceLoading || (!submitted && !loadError)) &&
      <Spin size="small" aria-label={evidenceLoading ? '正在读取回答资料' : '正在读取提问资料'}/>}
    {loadError && <Alert type="warning" title="提问资料读取失败"
                         action={<Button size="small" onClick={() => setAttempt(value => value + 1)}>重试</Button>}/>}
    {submitted && !submitted.recorded &&
      <Typography.Text type="secondary">该轮未记录提问附带的资料详情。</Typography.Text>}
    {visible.length > 0 && <Typography.Text strong>引用文章 · {visible.length} 篇</Typography.Text>}
    {visible.map(([id, group]) => <div key={id}>
      <Typography.Text strong>{group.find(entry => entry.title)?.title}</Typography.Text>
      {group.filter(entry => entry.title).map(({ref, attached, used, history}) => <Flex key={JSON.stringify(ref)}
                                                                                        align="center" wrap gap={4}>
        {ref.draftId
          ? <Typography.Text>私有草稿 · 版本 {ref.draftRevision ?? ref.version}</Typography.Text>
          : <Button type="link" size="small" onClick={() => previewRevision(ref)}>修订 {ref.version}</Button>}
        <Typography.Text type="secondary" title={ref.rangeRef ?? undefined}>{articleRange(ref.rangeRef)}
          {attached ? ' · 提问附带' : ''}{used ? ' · 回答使用' : ''}{history ? ' · 由会话历史带入' : ''}
        </Typography.Text>
      </Flex>)}
    </div>)}
    {unavailable && <Typography.Text type="secondary">资料不可查看。</Typography.Text>}
    {submitted?.recorded && !unavailable && !entries.length && evidence &&
      <Typography.Text type="secondary">本轮没有引用文章。</Typography.Text>}
    {preview && <Modal open title={`文章修订 ${preview.ref.version}`} footer={null}
                       onCancel={() => {
                         previewRead.current?.abort();
                         setPreview(undefined);
                       }}>
      {preview.error ? <Alert type="warning" title="资料不可查看。"/> : preview.revision ?
        <Suspense fallback={<Spin size="small"/>}>
          <VersionPreview subjectId={context.userId} target={{scope, articleId: preview.ref.resourceId}} revision={preview.revision}/>
        </Suspense> : <Spin size="small" aria-label="正在读取文章修订"/>}
    </Modal>}
  </Flex>;
}
