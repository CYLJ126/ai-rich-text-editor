import ArticleTooltip from '@/components/Article/components/ArticleTooltip';
import {useQuery} from '@tanstack/react-query';
import {Button} from 'antd';
import type {ReactNode} from 'react';
import {AiApiError} from '@/services/arte-ai/request';
import {
  type ArticleTarget,
  type DraftReceipt,
  type DraftSummary,
  getWritingDrafts
} from '@/services/arte-article/writing';
import {getI18nLocale, i18nText} from '@/utils/i18n';

export const draftMessage = (key: string, values?: Record<string, number>) => i18nText(`app.article.drafts.${key}`, values);

export function useArticleDrafts(target: ArticleTarget, subjectId: string, active: boolean) {
  return useQuery({
    queryKey: ['article-drafts', subjectId, target],
    enabled: active,
    queryFn: ({signal}) => getWritingDrafts(target, signal),
    retry: false,
    gcTime: 0,
  });
}

export function ArticleDraftsPanel({
                                     drafts,
                                     current,
                                     receipt,
                                     localDrafts,
                                     latest,
                                     latestVersion,
                                     busy,
                                     canEnter,
                                     canDiscard,
                                     status,
                                     error,
                                     pending,
                                     onRetry,
                                     onCreate,
                                     onOpen,
                                     onCompare,
                                     onDiscard,
                                     activeActions
                                   }: {
  drafts: ReturnType<typeof useArticleDrafts>;
  current?: DraftReceipt;
  receipt?: { draft: DraftReceipt; updatedAt: string | null };
  localDrafts: ReadonlySet<string>;
  latest: number;
  latestVersion: number;
  busy: boolean;
  canEnter: boolean;
  canDiscard: boolean;
  status: string;
  error?: string;
  pending: boolean;
  onRetry: () => void;
  onCreate: () => void;
  onOpen: (draft: DraftReceipt, recoverLocal: boolean) => void;
  onCompare: (draft: DraftReceipt) => void;
  onDiscard: (draft: DraftReceipt) => void;
  activeActions?: ReactNode;
}) {
  const accessLost = drafts.error instanceof AiApiError && [401, 403, 404].includes(drafts.error.httpStatus);
  const items = accessLost ? [] : (drafts.data ?? []).filter(item => item.draft.state === 'EDITING'
    && !(item.draft.draftId === receipt?.draft.draftId && receipt.draft.state !== 'EDITING'))
    .map(item => receipt?.draft.draftId === item.draft.draftId && receipt.updatedAt
    && receipt.draft.draftRevision > item.draft.draftRevision
      ? {draft: receipt.draft, updatedAt: receipt.updatedAt} : item);
  const active = accessLost ? undefined : current;
  const currentItem = active ? items.find(item => item.draft.draftId === active.draftId) : undefined;
  const editing = active ? {
    draft: active, updatedAt: receipt?.draft.draftId === active.draftId
    && receipt.draft.draftRevision === active.draftRevision && receipt.updatedAt
      ? receipt.updatedAt : currentItem?.draft.draftRevision === active.draftRevision ? currentItem.updatedAt : undefined
  } : undefined;

  function draftCard({draft, updatedAt}: Omit<DraftSummary, 'updatedAt'> & { updatedAt?: string }, isCurrent = false) {
    const local = localDrafts.has(draft.draftId);
    return <li key={draft.draftId}
               className="space-y-1 rounded-md border border-[var(--ant-color-border-secondary)] p-2">
      <div className="flex flex-wrap gap-2">
        <strong>{draftMessage(isCurrent ? 'editingDraft' : 'draftNumber', {number: draft.draftRevision})}</strong>
        <span>{draftMessage('baseRevision', {revision: draft.baseRevision})}</span>
      </div>
      <div className="flex flex-wrap gap-2 text-xs text-[var(--ant-color-text-secondary)]">
        {isCurrent ? <span>{status}</span> : local ? <span>{draftMessage('localOnly')}</span> :
          <span>{draftMessage('synced')}</span>}
        {updatedAt && <ArticleTooltip title={draftMessage('lastSync')}>
          <time dateTime={updatedAt}>{new Date(updatedAt).toLocaleString(getI18nLocale())}</time>
        </ArticleTooltip>}
        {draft.baseRevision < latest && <span>{draftMessage('baseBehind', {revision: latest})}</span>}
        {draft.baseRevision === latest && draft.baseArticleVersion < latestVersion &&
          <span>{draftMessage('resourceBehind')}</span>}
      </div>
      <div className="flex flex-wrap gap-1">
        {!isCurrent &&
          <Button type="text" size="small" disabled={!canEnter || busy} onClick={() => onOpen(draft, local)}>
            {draftMessage(local ? 'continueLocal' : 'continue')}
          </Button>}
        <Button type="text" size="small" disabled={busy}
                onClick={() => onCompare(draft)}>{draftMessage('compareBase')}</Button>
        <Button type="text" size="small" danger disabled={busy || !canDiscard || !!active && !isCurrent}
                onClick={() => onDiscard(draft)}>{draftMessage('discard')}</Button>
        {isCurrent && activeActions}
      </div>
    </li>;
  }

  return <section aria-label={draftMessage('mine')}
                  className="mb-4 space-y-2 border-b border-[var(--ant-color-border-secondary)] pb-3">
    <div className="flex flex-wrap items-center justify-between gap-2">
      <h2 className="m-0 text-sm font-semibold">{draftMessage('mine')}</h2>
      {!current && <Button size="small" disabled={!canEnter || busy || accessLost}
                           onClick={onCreate}>{draftMessage('create')}</Button>}
    </div>
    {error && <p role="alert" className="text-sm">{error}</p>}
    {pending && <div role="status" className="flex flex-wrap gap-2 text-sm">
      {i18nText('app.article.versions.receiptUncertain')}
      <Button size="small" onClick={onRetry}>{i18nText('app.article.versions.checkReceipt')}</Button>
    </div>}
    {drafts.isPending && <p role="status" className="text-sm">{draftMessage('loading')}</p>}
    {drafts.isError && <div role="alert" className="flex flex-wrap gap-2 text-sm">
      {draftMessage('loadFailed')}
      <Button size="small" loading={drafts.isFetching}
              onClick={() => void drafts.refetch()}>{i18nText('app.article.versions.retry')}</Button>
    </div>}
    {!editing && !items.length && drafts.isSuccess && <p className="text-sm">{draftMessage('empty')}</p>}
    <ul className="m-0 list-none space-y-2 p-0">
      {editing && draftCard(editing, true)}
      {items.filter(item => item.draft.draftId !== active?.draftId).map(item => draftCard(item))}
    </ul>
  </section>;
}
