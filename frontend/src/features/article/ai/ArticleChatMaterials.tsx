import {Alert, Button, Checkbox, Flex, InputNumber, Select} from 'antd';
import {useEffect, useId, useRef, useState} from 'react';
import {ARTICLE_HEADING_INDENT, articleHeadingHierarchy} from '@/components/Article/articleHeadingHierarchy';
import ChatArticlePicker from '@/features/ai/ChatArticlePicker';
import {ARTICLE_MARKDOWN_RANGE, type ComposerMaterial} from '@/features/ai/chatComposerDraft';
import {type ArticleAiBase, prepareArticleChatVersion} from '@/services/arte-article/ai';
import {getWritingCapabilities, type ArticleTarget} from '@/services/arte-article/writing';
import type {CapturedRange} from './ArticleAiPanel';
import type {CapturedChatCursor, CapturedChatSpan} from './ArticleChatProposal';

type Kind = 'formal' | 'draft' | 'chapter' | 'range' | 'cursor' | 'summary' | 'retrieval' | 'reference'
  | 'draftRetrieval' | 'historyRetrieval';
type Chapter = {id: string; title: string; level?: number};

function selectedChapters(chapters: Chapter[], chosen: string[]) {
  const selected: Chapter[] = [];
  let coveredLevel: number | undefined;
  for (const chapter of chapters) {
    const level = chapter.level ?? 1;
    if (coveredLevel !== undefined && level <= coveredLevel) coveredLevel = undefined;
    if (coveredLevel === undefined && chosen.includes(chapter.id)) {
      selected.push(chapter);
      coveredLevel = level;
    }
  }
  return selected;
}

export default function ArticleChatMaterials({
                                               materials,
                                               onChange,
                                               disabled,
                                               active,
                                               target,
                                               base,
                                               savedRevision,
                                               currentSummary,
                                               clean,
                                               chapters,
                                               capture,
                                               captureCursor,
                                               captureSpan,
                                               onClose,
                                             }: {
  materials: ComposerMaterial[];
  onChange: (materials: ComposerMaterial[]) => void;
  disabled: boolean;
  active: boolean;
  target: ArticleTarget;
  base: ArticleAiBase;
  savedRevision?: number;
  currentSummary?: string;
  clean: boolean;
  chapters: Chapter[];
  capture: () => CapturedRange;
  captureCursor?: () => CapturedChatCursor | undefined;
  captureSpan?: () => CapturedChatSpan | undefined;
  onClose: () => void;
}) {
  const [kind, setKind] = useState<Kind>();
  const [chosen, setChosen] = useState<string[]>([]);
  const [before, setBefore] = useState(0);
  const [after, setAfter] = useState(0);
  const [supplement, setSupplement] = useState(false);
  const [error, setError] = useState('');
  const [retrievalAvailable, setRetrievalAvailable] = useState(false);
  const [versionsAvailable, setVersionsAvailable] = useState(false);
  const [historyRevision, setHistoryRevision] = useState<number>();
  const [revisionStatus, setRevisionStatus] = useState<'PENDING' | 'RUNNING' | 'DONE' | 'FAILED' | 'EXPIRED'>();
  const [indexBusy, setIndexBusy] = useState(false);
  const indexWork = useRef<AbortController | undefined>(undefined);
  const isVersionRetrieval = kind === 'draftRetrieval' || kind === 'historyRetrieval';
  const indexRevision = kind === 'draftRetrieval' ? base.revisionNo : historyRevision;
  const windowId = useId();

  useEffect(() => {
    if (!active) return;
    const request = new AbortController();
    void Promise.resolve().then(() => getWritingCapabilities(request.signal)).then(result => {
      if (!request.signal.aborted) {
        setRetrievalAvailable(result.success && result.data.capabilities.chatPassageSearch === true);
        setVersionsAvailable(result.success && result.data.capabilities.chatPassageVersions === true);
      }
    }).catch(() => {
      if (!request.signal.aborted) setRetrievalAvailable(false);
    });
    return () => request.abort();
  }, [active, target.scope.tenantId, target.scope.workspaceId]);

  useEffect(() => {
    indexWork.current?.abort();
    setIndexBusy(false);
    setRevisionStatus(undefined);
    return () => indexWork.current?.abort();
  }, [active, target.articleId, kind, indexRevision, base.draftId, base.draftRevision]);

  async function checkVersion() {
    if (!isVersionRetrieval || !indexRevision || !active) return;
    indexWork.current?.abort();
    const request = new AbortController();
    indexWork.current = request;
    setError('');
    setIndexBusy(true);
    try {
      const {body: {data}} = await prepareArticleChatVersion({
        scope: target.scope, articleId: target.articleId, revision: indexRevision, retry: revisionStatus === 'FAILED',
        ...(kind === 'draftRetrieval' ? {draftId: base.draftId ?? undefined, draftRevision: base.draftRevision ?? undefined} : {}),
      }, request.signal);
      if (!request.signal.aborted) setRevisionStatus(data.state);
    } catch (failure) {
      if (!request.signal.aborted) setError(failure instanceof Error ? failure.message : '版本索引暂不可用。');
    } finally {
      if (!request.signal.aborted) setIndexBusy(false);
    }
  }

  function add() {
    setError('');
    if (!kind || kind === 'reference' || disabled) return;
    try {
      if (!clean && kind !== 'formal' && kind !== 'summary' && kind !== 'retrieval' && kind !== 'historyRetrieval') {
        throw new Error('请先同步修改，再选取当前编辑资料。');
      }
      if (kind === 'draft' && (!base.draftId || base.draftRevision == null)) throw new Error('当前没有已同步私有草稿。');
      const span = kind === 'range' ? captureSpan?.() : undefined;
      const range = kind === 'range' && !span ? capture() : undefined;
      const cursor = kind === 'cursor' ? captureCursor?.() : undefined;
      if (kind === 'cursor' && !cursor) throw new Error('请将光标放在已同步的正文段落或标题内。');
      const fixed = span?.base ?? range?.base ?? cursor?.base ?? base;
      const formal = kind === 'formal' || kind === 'summary' || kind === 'retrieval';
      const draft = !formal && !!fixed.draftId;
      const material = (label: string, selector: string, excerpt?: string): ComposerMaterial => ({
        label,
        ...(excerpt ? {preview: excerpt.length > 120 ? `${excerpt.slice(0, 120).replace(/[\uD800-\uDBFF]$/, '')}…` : excerpt} : {}),
        selection: {
          resourceType: 'article', resourceId: target.articleId, version: String(formal ? savedRevision ?? base.revisionNo : fixed.revisionNo),
          ...(draft ? {draftId: fixed.draftId, draftRevision: fixed.draftRevision} : {}),
          rangeRef: ARTICLE_MARKDOWN_RANGE + selector,
        },
      });
      const items: ComposerMaterial[] = [];
      if (span) {
        items.push(material('跨节点选区', `span:${span.start.nodeId}:${span.start.offset}:${span.end.nodeId}:${span.end.offset}`, span.text));
        if (before && span.hasBefore) items.push(material('选区前文', `before:${span.start.nodeId}:${span.start.offset}:${before}`));
        if (after && span.hasAfter) items.push(material('选区后文', `after:${span.end.nodeId}:${span.end.offset}:${after}`));
      } else if (range) {
        const {nodeId, from, to} = range.range;
        items.push(material('正文选区', `range:${nodeId}:${from}:${to}`, range.text.trim().replace(/\s+/g, ' ')));
        if (before && (range.before.trim() || range.adjacentBefore?.trim())) items.push(material('选区前文', `before:${nodeId}:${from}:${before}`));
        if (after && (range.after.trim() || range.adjacentAfter?.trim())) items.push(material('选区后文', `after:${nodeId}:${to}:${after}`));
      } else if (cursor) {
        const {nodeId, offset} = cursor.insertion;
        if (before && cursor.hasBefore !== false) items.push(material('光标前文', `before:${nodeId}:${offset}:${before}`));
        if (after && cursor.hasAfter !== false) items.push(material('光标后文', `after:${nodeId}:${offset}:${after}`));
        if (!items.length) throw new Error('所选方向没有可引用的正文。');
      } else if (kind === 'chapter') {
        items.push(...selectedChapters(chapters, chosen).map(chapter => material(chapter.title, `chapter:${chapter.id}`)));
      } else if (kind === 'summary') {
        if (!currentSummary?.trim()) throw new Error('当前正式修订暂无已保存摘要。');
        items.push(material('已保存摘要', 'summary', currentSummary));
      } else if (isVersionRetrieval) {
        if (revisionStatus !== 'DONE' || !indexRevision) throw new Error('请先准备该版本的索引。');
        const name = kind === 'draftRetrieval' ? '同步草稿相关段落' : '历史修订相关段落';
        items.push({label: name, selection: {
          resourceType: 'article', resourceId: target.articleId, version: String(indexRevision), rangeRef: '@retrieve-version-v1',
          ...(kind === 'draftRetrieval' ? {draftId: base.draftId, draftRevision: base.draftRevision} : {}),
        }});
      } else if (kind === 'retrieval') {
        if (!retrievalAvailable) throw new Error('文内检索尚不可用。');
        const placeholder = material('文内相关段落', 'whole');
        items.push({...placeholder, selection: {...placeholder.selection, rangeRef: '@retrieve-v1'}});
      } else {
        items.push(material(draft ? '整篇已同步草稿' : '整篇正式正文', 'whole'));
      }
      if (!items.length) return;
      if (supplement && retrievalAvailable && !draft && (kind === 'chapter' || kind === 'range')) {
        const evidence = material('相关段落补充', 'whole');
        items.push({...evidence, selection: {...evidence.selection, rangeRef: '@retrieve-plus-v1'}});
      }
      const otherMaterials = materials.filter(({selection}) => selection.resourceType !== 'article' || selection.resourceId !== target.articleId);
      if (otherMaterials.length + items.length > 16) throw new Error('最多添加 16 项资料。');
      onChange([...items, ...otherMaterials]);
      onClose();
    } catch (failure) {
      setError(failure instanceof Error ? failure.message : '当前资料无法选取。');
    }
  }

  return <Flex vertical gap={8} className="ai-material-picker">
    <Select size="small" aria-label="选择资料类型" placeholder="选择资料类型" allowClear value={kind}
              disabled={disabled} defaultOpen={active && !disabled} autoFocus={active && !disabled}
              options={[
                {value: 'formal', label: '整篇正式正文'},
                {value: 'draft', label: '整篇已同步草稿', disabled: !base.draftId || !clean},
                {value: 'chapter', label: '固定章节', disabled: !chapters.length || !clean},
                {value: 'range', label: '当前选区', disabled: !clean},
                {value: 'cursor', label: '光标附近', disabled: !clean || !captureCursor},
                {value: 'summary', label: '已保存摘要', disabled: !currentSummary?.trim()},
                ...(retrievalAvailable ? [{value: 'retrieval', label: '文内相关段落'}] : []),
                ...(versionsAvailable ? [
                  {value: 'historyRetrieval', label: '历史修订相关段落', disabled: (savedRevision ?? base.revisionNo) <= 1},
                  {value: 'draftRetrieval', label: '同步草稿相关段落', disabled: !base.draftId || !clean},
                ] : []),
                {value: 'reference', label: '同空间参考文章'},
              ]}
              onChange={value => {
                setKind(value);
                setChosen([]);
                setBefore(value === 'cursor' ? 1 : 0);
                setAfter(value === 'cursor' ? 1 : 0);
                setSupplement(false);
                setError('');
              }}/>
    {kind === 'chapter' &&
      <Select<string[], {value: string; label: string; depth: number}>
              size="small" mode="multiple" aria-label="选择固定章节" value={chosen} placeholder="选择章节" onChange={setChosen}
              showSearch={{optionFilterProp: 'label'}}
              options={articleHeadingHierarchy(chapters).map(({depth}, index) => ({
                value: chapters[index].id, label: chapters[index].title, depth,
              }))}
              optionRender={({data}) => <span className="block truncate"
                                              style={{paddingInlineStart: data.depth * ARTICLE_HEADING_INDENT}}>
                {data.label}
              </span>}/>}
    {(kind === 'range' || kind === 'cursor') && <Flex gap={8} wrap>
      <label htmlFor={`${windowId}-before`}>前文段落数 <InputNumber id={`${windowId}-before`} min={0} max={20} precision={0}
          size="small" value={before} onChange={value => setBefore(value ?? 0)}/></label>
      <label htmlFor={`${windowId}-after`}>后文段落数 <InputNumber id={`${windowId}-after`} min={0} max={20} precision={0}
          size="small" value={after} onChange={value => setAfter(value ?? 0)}/></label>
    </Flex>}
    {retrievalAvailable && !base.draftId && (kind === 'chapter' || kind === 'range') &&
      <Checkbox checked={supplement} onChange={event => setSupplement(event.target.checked)}>同时检索相关段落</Checkbox>}
    {isVersionRetrieval && <Flex vertical gap={6}>
      {kind === 'historyRetrieval' && <InputNumber aria-label="指定历史修订" placeholder="输入历史修订号" value={historyRevision}
          min={1} max={(savedRevision ?? base.revisionNo) - 1} precision={0} onChange={value => setHistoryRevision(value ?? undefined)}/>}
      <Button size="small" loading={indexBusy} disabled={!indexRevision || disabled} onClick={() => void checkVersion()}>
        {revisionStatus === 'FAILED' ? '重试构建索引' : revisionStatus === 'PENDING' || revisionStatus === 'RUNNING' ? '刷新索引状态' : '准备版本索引'}
      </Button>
      {revisionStatus && <span role="status">{({DONE: '索引已就绪', PENDING: '索引已排队', RUNNING: '索引构建中',
        FAILED: '索引构建失败', EXPIRED: '索引已过期'})[revisionStatus]}</span>}
    </Flex>}
    {kind === 'reference' && active && <ChatArticlePicker scope={target.scope} excludeArticleId={target.articleId}
                                                          materials={materials} onChange={onChange} disabled={disabled}
                                                          onClose={onClose}/>}
    {kind && kind !== 'reference' && <Button size="small" disabled={disabled || isVersionRetrieval && revisionStatus !== 'DONE' || (kind === 'chapter' && !chosen.length) ||
      (kind === 'cursor' && !before && !after)}
                       onMouseDown={event => event.preventDefault()} onClick={add}>添加资料</Button>}
      {!!materials.length &&
        <Button size="small" disabled={disabled} onClick={() => onChange([])}>清除本轮资料</Button>}
      {error && <Alert type="warning" title={error}/>}
  </Flex>;
}
