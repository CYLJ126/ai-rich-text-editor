import {useQueries} from '@tanstack/react-query';
import type {JSONContent} from '@tiptap/core';
import {Button} from 'antd';
import {type ReactNode, useCallback, useEffect, useRef, useState} from 'react';
import {readAttachment} from '@/services/arte-article/collaboration';
import {supportsArticleSchema} from '@/services/arte-article/contract';
import {type ArticleRevision, type ArticleTarget, getWritingRevision} from '@/services/arte-article/writing';
import {FixedCanvasCard} from './extension/canvas/ArticleFixedCanvasView';
import {i18nText} from '@/utils/i18n';
import {ArticleSnapshot} from './ArticleSnapshot';
import type {useArticleVersionHistory} from './ArticleVersionsPanel';
import {ArticleHistoryDiff} from './ArticleHistoryDiff';
import {draftMessage} from './ArticleDraftsPanel';
import {ArticleAttachmentContext, useArticleImageSources} from './extension/articleAttachmentMedia';
import {imagePlaceholder, useArticleImage} from './extension/image/useArticleImage';

export type ArticleVersionSelection = { kind: 'preview'; revision: number }
  | { kind: 'compare'; left: number; right: number; latestAtOpen: number }
  | {
  kind: 'draft'; base: number; draftId: string; revision: number; document: ArticleRevision['document'];
  submission?: { latest: number; left: 'base' | 'latest' }
}
  | { kind: 'restore'; source: number; base: { revision: number; version: number } };

const messages = 'app.article.versions.';
const compareMessages = 'app.article.historysidebar.articlehistorycompare.';
const untitled = () => i18nText('app.article.historysidebar.articlehistorypanel.dd95649a');
const versionSelectClass = 'h-[var(--ant-control-height-sm,24px)] rounded border border-[var(--ant-color-border)] bg-[var(--ant-color-bg-container)] px-2 py-0';

function snapshotText(node: JSONContent): string {
  const children = node.content ?? [];
  switch (node.type) {
    case 'hardBreak':
      return '\n';
    case 'inlineMath':
    case 'blockMath':
      return node.attrs?.latex ?? '';
    case 'fileAttachment':
      return node.attrs?.name ?? '';
    case 'image':
      return node.attrs?.alt ?? '';
    case 'text':
      return node.text ?? '';
    case 'tableRow':
      return children.map(snapshotText).join('\t');
    case 'paragraph':
    case 'heading':
    case 'codeBlock':
    case 'mermaid':
      return children.map(snapshotText).join('');
    default:
      return children.map(snapshotText).join('\n');
  }
}

function VersionImage({id, alt, attrs}: {id: string; alt: string; attrs?: JSONContent['attrs']}) {
  const image = useArticleImage(id);
  const {width, aspectRatio} = imagePlaceholder(Number(attrs?.width) || undefined, Number(attrs?.height) || undefined, image.size);
  return <div ref={image.ref} style={{width, maxWidth: '100%', aspectRatio: image.url ? undefined : aspectRatio}}>
    {image.url ? <img src={image.url} alt={alt} decoding="async" onLoad={event => image.measured(event.currentTarget)}
                     onError={event => image.invalidate(event.currentTarget.src)}/>
      : <span>［{alt}］{!image.loading && image.retry &&
        <button type="button" onClick={image.retry}>{i18nText('app.article.versions.retry')}</button>}</span>}
  </div>;
}

export function VersionPreview({revision, target, draft, subjectId}: {
  revision: ArticleRevision;
  target: ArticleTarget;
  draft?: Extract<ArticleVersionSelection, { kind: 'draft' }>;
  subjectId: string;
}) {
  const number = draft?.revision ?? revision.summary.revisionNo;
  const {scope: {tenantId, workspaceId}, articleId} = target;
  const draftId = draft?.draftId;
  const loadAttachment = useCallback((id: string, signal: AbortSignal) =>
      readAttachment({scope: {tenantId, workspaceId}, articleId}, id, number, draftId, signal),
    [tenantId, workspaceId, articleId, number, draftId]);
  const imageSources = useArticleImageSources(loadAttachment,
    JSON.stringify([subjectId, tenantId, workspaceId, articleId, draftId, number]));
  return <article className="mx-auto w-full max-w-5xl p-4">
    <h2 className="my-2 break-words text-lg">{draft ? draftMessage('draftNumber', {number})
      : `R${number} · ${revision.summary.title || untitled()}`}</h2>
    <ArticleAttachmentContext.Provider value={{load: loadAttachment, imageSources}}>
      <ArticleSnapshot canonical={(draft?.document ?? revision.document).canonicalJson}
                       referencedCanvas={node => {
                         const attrs = node.attrs;
                         if (!attrs?.canvasId || !attrs.canvasVersionId) return undefined;
                         return <FixedCanvasCard fixed={{
                           ...target, nodeId: attrs.nodeId, canvasId: attrs.canvasId,
                           canvasVersionId: attrs.canvasVersionId,
                           branch: {kind: draft ? 'DRAFT' : 'FORMAL', revisionNo: number, draftId: draft?.draftId}
                         }}
                                                 title={attrs.title} type={attrs.canvasType}/>;
                       }}
                     referencedImage={(id, alt, attrs) => <VersionImage id={id} alt={alt} attrs={attrs}/>}/>
    </ArticleAttachmentContext.Provider>
  </article>;
}

function MetadataChanges({left, right}: { left: ArticleRevision; right: ArticleRevision }) {
  const fields = [
    {key: 'title', before: left.summary.title, after: right.summary.title},
    ...(['summary', 'cover', 'articleType'] as const).map(key => ({
      key,
      before: left.metadata[key],
      after: right.metadata[key]
    })),
  ].filter(({before, after}) => before !== after);
  if (!fields.length) return null;
  return <details className="shrink-0 border-b border-[var(--ant-color-border-secondary)] px-3 py-2">
    <summary className="cursor-pointer">{i18nText(messages + 'metadataChanges', {count: fields.length})}</summary>
    <dl className="my-2 max-h-36 space-y-2 overflow-auto text-sm">
      {fields.map(({key, before, after}) => <div key={key}>
        <dt className="font-medium">{i18nText(messages + key)}</dt>
        <dd className="m-0 grid grid-cols-2 gap-2 whitespace-pre-wrap break-all">
          <span>R{left.summary.revisionNo} · {before || '—'}</span>
          <span>R{right.summary.revisionNo} · {after || '—'}</span>
        </dd>
      </div>)}
    </dl>
  </details>;
}

export function ArticleVersionView({
                                     target, subjectId, selection, onSelect, onClose, versionHistory, knownRevision,
                                     onRestore, onRefreshRestore, onConfirmRestore, restoreBlocked, restoreBusy,
                                     restoreNotice, restoreConflict, pendingRecovery, draftSubmission
                                   }: {
  target: ArticleTarget;
  subjectId: string;
  selection: ArticleVersionSelection;
  onSelect: (selection: ArticleVersionSelection) => void;
  onClose: () => void;
  versionHistory: ReturnType<typeof useArticleVersionHistory>;
  knownRevision: number;
  onRestore?: (revision: number) => void;
  onRefreshRestore: () => void;
  onConfirmRestore: () => void;
  restoreBlocked: boolean;
  restoreBusy: boolean;
  restoreConflict: boolean;
  restoreNotice?: string;
  pendingRecovery?: ReactNode;
  draftSubmission?: {
    blocked: boolean; canConfirm: boolean; conflict?: string; error?: string; onConfirm: () => void;
    onRefresh: () => void; onCreateFromLatest: () => void
  };
}) {
  const {history, revisions, accessLost} = versionHistory;
  const draft = selection.kind === 'draft' ? selection : undefined;
  const submitting = draft?.submission;
  const leftNo = selection.kind === 'draft' ? (submitting?.left === 'latest' ? submitting.latest : selection.base)
    : selection.kind === 'restore' ? selection.base.revision
      : selection.kind === 'compare' ? selection.left : selection.revision;
  const rightNo = selection.kind === 'restore' ? selection.source : selection.kind === 'compare' ? selection.right : leftNo;
  const queries = useQueries({
    queries: [...new Set([leftNo, rightNo])].map(revisionNo => ({
      queryKey: ['article-revision', subjectId, target, revisionNo],
      queryFn: async ({signal}: { signal: AbortSignal }) => {
        const revision = await getWritingRevision(target, revisionNo, signal);
        if (!supportsArticleSchema(revision.document.schemaVersion)) throw new Error('Unsupported schema');
        const document: JSONContent = JSON.parse(revision.document.canonicalJson);
        if (revision.summary.revisionNo !== revisionNo || document?.type !== 'doc') throw new Error('Invalid revision');
        return {revision, document};
      },
      enabled: !accessLost,
      retry: false,
      gcTime: 0,
      staleTime: Infinity,
    }))
  });
  const failed = queries.filter(query => query.isError);
  const loading = queries.some(query => query.isPending || query.isFetching);
  const left = queries[0].data;
  const right = queries.at(-1)?.data;
  const draftDocument: JSONContent | undefined = draft && JSON.parse(draft.document.canonicalJson);
  const [format, setFormat] = useState<'text' | 'structure' | 'preview'>('text');
  const back = useRef<HTMLButtonElement>(null);
  useEffect(() => back.current?.focus(), []);
  const latest = Math.max(knownRevision, revisions[0]?.revisionNo ?? 0);
  const canCompare = selection.kind === 'compare';
  const restoring = selection.kind === 'restore';
  const restoreStale = restoring && (restoreConflict || latest > leftNo);
  const options = Array.from(new Set([...revisions.map(item => item.revisionNo), leftNo, rightNo, latest]))
    .sort((a, b) => b - a);

  return <section aria-label={draft ? draftMessage('compareView')
    : i18nText(messages + (restoring ? 'restoreView' : canCompare ? 'compareView' : 'previewView'))}
                  className="absolute inset-0 z-10 flex min-h-0 min-w-0 flex-col bg-[var(--ant-color-bg-container)]"
                  onKeyDown={event => {
                    if (!event.defaultPrevented && event.key === 'Escape') onClose();
                  }}>
    <header
      className="flex shrink-0 flex-wrap items-center gap-2 border-b border-[var(--ant-color-border-secondary)] px-2 py-[5px]">
      <Button ref={back} size="small" onClick={onClose}>{i18nText(compareMessages + 'ffa54d79')}</Button>
      {selection.kind === 'preview' && <strong>{i18nText(messages + 'previewRevision', {revision: leftNo})}</strong>}
      {draft && <strong>{draftMessage(submitting?.left === 'latest' ? 'commitPair' : 'comparePair',
        {revision: leftNo, number: draft.revision})}</strong>}
      {draft && submitting && <select aria-label={draftMessage('comparisonBase')} value={submitting.left}
                                      onChange={event => onSelect({
                                        ...draft,
                                        submission: {
                                          ...submitting,
                                          left: event.target.value === 'base' ? 'base' : 'latest'
                                        }
                                      })}>
        <option value="latest">{draftMessage('compareLatest', {revision: submitting.latest})}</option>
        <option value="base">{draftMessage('compareOriginal', {revision: draft.base})}</option>
      </select>}
      {restoring && <strong>{i18nText(messages + 'restorePair', {current: leftNo, source: rightNo})}</strong>}
      {canCompare && !accessLost && <>
        {(['left', 'right'] as const).map(side => <select key={side}
                                                          aria-label={i18nText(compareMessages + (side === 'left' ? 'fd9a5c58' : 'b24c8a0a'))}
                                                          className={`${versionSelectClass} max-w-44`}
                                                          value={selection[side]} onChange={event => onSelect({
          ...selection,
          [side]: Number(event.target.value)
        })}>
          {options.map(number => <option key={number} value={number}>R{number}</option>)}
        </select>)}
        {history.hasNextPage && <Button size="small" loading={history.isFetchingNextPage} disabled={history.isFetching}
                                        aria-label={i18nText(messages + 'loadComparisonOptions')}
                                        onClick={() => void history.fetchNextPage()}>{i18nText(messages + 'loadMore')}</Button>}
      </>}
      {(canCompare || restoring || draft) && !accessLost && <select aria-label={i18nText(messages + 'displayFormat')}
                                                                    className={versionSelectClass}
                                                                    value={format}
                                                                    onChange={event => setFormat(event.target.value as typeof format)}>
        {(['text', 'structure', 'preview'] as const).map(value =>
          <option key={value}
                  value={value}>{i18nText(messages + (value === 'preview' ? 'documentPreview' : value))}</option>)}
      </select>}
      {!accessLost && !loading && !failed.length && left && right && <>
        {submitting && draftSubmission?.canConfirm && !draftSubmission.conflict && <Button type="primary" size="small"
                                                                                           disabled={draftSubmission.blocked || submitting.left !== 'latest'}
                                                                                           onClick={draftSubmission.onConfirm}>
          {draftMessage('confirmCommit')}
        </Button>}
        {restoring ? <Button type="primary" size="small" disabled={restoreBlocked || restoreStale}
                             onClick={onConfirmRestore}>{i18nText(messages + 'confirmRestore')}</Button>
          : !draft && onRestore && leftNo < latest &&
          <Button size="small" loading={restoreBusy} disabled={restoreBlocked}
                  onClick={() => onRestore(leftNo)}>{i18nText(messages + 'restoreRevision', {revision: leftNo})}</Button>}
      </>}
    </header>
    {pendingRecovery &&
      <div className="flex flex-wrap items-center gap-2 px-3 py-2" role="status">{pendingRecovery}</div>}
    {submitting && draftSubmission && (draftSubmission.conflict || draftSubmission.error) &&
      <div className="flex flex-wrap items-center gap-2 px-3 py-2" role="alert">
        {draftSubmission.conflict || draftSubmission.error}
        {draftSubmission.conflict && <>
          <Button size="small" disabled={draftSubmission.blocked}
                  onClick={draftSubmission.onRefresh}>{draftMessage('refreshComparison')}</Button>
          <Button size="small" disabled={draftSubmission.blocked}
                  onClick={draftSubmission.onCreateFromLatest}>{draftMessage('newFromLatest')}</Button>
        </>}
      </div>}
    {(restoreNotice || restoreStale) && <div className="flex flex-wrap items-center gap-2 px-3 py-2" role="alert">
      <span>{restoreStale ? i18nText(messages + 'restoreConflict') : restoreNotice}</span>
      {restoreStale && <Button size="small" loading={restoreBusy} disabled={restoreBlocked} onClick={onRefreshRestore}>
        {i18nText(messages + 'compareRestoreLatest')}
      </Button>}
    </div>}
    {restoring && restoreBlocked && !restoreStale && !restoreBusy &&
      <p className="px-3 text-sm">{i18nText(messages + 'writeBlocked')}</p>}
    {canCompare && !accessLost && latest > selection.latestAtOpen && latest !== rightNo &&
      <div className="flex flex-wrap items-center gap-2 px-3 py-2" role="status">
        <span>{i18nText(messages + 'newerRevision', {revision: latest})}</span>
        <Button size="small" onClick={() => onSelect({...selection, right: latest, latestAtOpen: latest})}>
          {i18nText(messages + 'compareLatest')}
        </Button>
      </div>}
    {canCompare && !accessLost && history.isFetchNextPageError &&
      <p role="alert" className="px-3">{i18nText(messages + 'pageFailed')}</p>}
    {accessLost || failed.length ? <div className="p-3" role="alert">
      <span className="mr-2">{i18nText(messages + 'snapshotFailed')}</span>
      <Button size="small" onClick={() => {
        if (accessLost) versionHistory.retryAccess();
        else failed.forEach(query => void query.refetch());
      }}>{i18nText(messages + 'retry')}</Button>
    </div> : loading || !left || !right ? <p role="status" className="p-3">{i18nText(messages + 'snapshotLoading')}</p>
      : !canCompare && !restoring && !draft ? <div className="min-h-0 flex-1 overflow-auto">
        <VersionPreview subjectId={subjectId} key={leftNo} revision={left.revision} target={target}/>
      </div> : <>
        {!draft && <MetadataChanges left={left.revision} right={right.revision}/>}
        {format === 'preview' ? <div className="grid min-h-0 flex-1 overflow-auto sm:grid-cols-2">
          <VersionPreview subjectId={subjectId} key={`left:${leftNo}`} revision={left.revision} target={target}/>
          <VersionPreview subjectId={subjectId} key={draft ? `${draft.draftId}:${draft.revision}` : `right:${rightNo}`}
                          revision={right.revision} target={target} draft={draft}/>
        </div> : <ArticleHistoryDiff
          key={draft ? `${leftNo}:${draft.draftId}:${draft.revision}:${format}` : `${leftNo}:${rightNo}:${format}`}
          original={format === 'structure' ? JSON.stringify(left.document, null, 2) : snapshotText(left.document)}
          modified={format === 'structure' ? JSON.stringify(draftDocument ?? right.document, null, 2) : snapshotText(draftDocument ?? right.document)}
          language={format === 'structure' ? 'json' : 'plaintext'} originalLabel={`R${leftNo}`}
          modifiedLabel={draft ? draftMessage('draftNumber', {number: draft.revision}) : `R${rightNo}`}/>}
      </>}
  </section>;
}
