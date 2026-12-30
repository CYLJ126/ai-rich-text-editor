import {useInfiniteQuery} from '@tanstack/react-query';
import {Button} from 'antd';
import {type ReactNode, useEffect, useRef, useState} from 'react';
import {AiApiError} from '@/services/arte-ai/request';
import {type ArticleTarget, getWritingHistory, type RevisionSummary} from '@/services/arte-article/writing';
import {getI18nLocale, i18nText} from '@/utils/i18n';

const historyPageSize = 50;
const messageKey = 'app.article.versions.';
const origins = new Map([
  ['CREATE', 'created'], ['COPY', 'copied'], ['AUTO_SAVE', 'autoSaved'], ['MANUAL_SAVE', 'saved'],
  ['METADATA', 'metadata'], ['RESTORE', 'restored'], ['DRAFT_COMMIT', 'draftCommitted'],
]);

function groupRevisions(revisions: RevisionSummary[]) {
  const groups: RevisionSummary[][] = [];
  for (const revision of revisions) {
    const group = groups.at(-1);
    const previous = group?.at(-1);
    if (group && previous?.origin === 'AUTO_SAVE' && revision.origin === 'AUTO_SAVE'
      && previous.createdBy === revision.createdBy && previous.revisionNo === revision.revisionNo + 1
      && !previous.checkpointNames.length && !revision.checkpointNames.length) {
      group.push(revision);
    } else {
      groups.push([revision]);
    }
  }
  return groups;
}

function RevisionRecord({revision, onPreview, onCompare, action}: {
  revision: RevisionSummary;
  onPreview: (revision: number) => void;
  onCompare?: (revision: number) => void;
  action?: ReactNode;
}) {
  return <div className="space-y-1">
    <div className="flex flex-wrap items-baseline gap-x-2 gap-y-1">
      <strong>R{revision.revisionNo}</strong>
      <span
        className="min-w-0 break-words">{revision.title || i18nText('app.article.historysidebar.articlehistorypanel.dd95649a')}</span>
    </div>
    <div className="flex flex-wrap gap-x-2 gap-y-1 text-xs text-[var(--ant-color-text-secondary)]">
      <span className="break-all">{revision.createdByLoginName || revision.createdBy}</span>
      <time dateTime={revision.createdAt}>{new Date(revision.createdAt).toLocaleString(getI18nLocale())}</time>
      <span>{i18nText(messageKey + (origins.get(revision.origin) ?? 'otherOrigin'))}</span>
    </div>
    {!!revision.checkpointNames.length && <ul className="m-0 flex list-none flex-wrap gap-1 p-0 text-xs">
      {revision.checkpointNames.map((name, index) => <li key={`${name}:${index}`}
                                                         className="max-w-full break-words rounded bg-[var(--ant-color-fill-tertiary)] px-2 py-0.5">{name}</li>)}
    </ul>}
    <div className="flex flex-wrap gap-1">
      <Button type="text" size="small"
              aria-label={i18nText(messageKey + 'previewRevision', {revision: revision.revisionNo})}
              onClick={() => onPreview(revision.revisionNo)}>{i18nText(messageKey + 'preview')}</Button>
      {onCompare && <Button type="text" size="small"
                            aria-label={i18nText(messageKey + 'compareRevision', {revision: revision.revisionNo})}
                            onClick={() => onCompare(revision.revisionNo)}>{i18nText(messageKey + 'compare')}</Button>}
      {action}
    </div>
  </div>;
}

export function useArticleVersionHistory(target: ArticleTarget, subjectId: string, knownRevision: number, active: boolean) {
  const history = useInfiniteQuery({
    queryKey: ['article-revisions', subjectId, target],
    enabled: active,
    queryFn: ({pageParam, signal}) => getWritingHistory(target, pageParam, signal),
    initialPageParam: undefined as number | undefined,
    getNextPageParam: page => {
      const last = page.at(-1)?.revisionNo;
      return page.length === historyPageSize && last && last > 1 ? last : undefined;
    },
    retry: false,
    gcTime: 0,
  });
  // 重试期间查询错误会暂时清空，读取成功之前不能重新开放图片。
  const denied = history.error instanceof AiApiError && [401, 403, 404].includes(history.error.httpStatus);
  const [blocked, setBlocked] = useState(false);
  useEffect(() => {
    if (denied) setBlocked(true);
    else if (history.isSuccess) setBlocked(false);
  }, [denied, history.isSuccess]);
  const accessLost = denied || blocked;
  const revisions = accessLost ? [] : history.data?.pages.flat() ?? [];
  const currentRevision = revisions[0]?.revisionNo;
  const {isFetching, refetch} = history;
  const lastKnownRevision = useRef(knownRevision);
  useEffect(() => {
    if (!active || isFetching || knownRevision <= lastKnownRevision.current) return;
    lastKnownRevision.current = knownRevision;
    if ((currentRevision ?? 0) < knownRevision) void refetch();
  }, [active, currentRevision, isFetching, knownRevision, refetch]);
  return {history, revisions, accessLost, retryAccess: () => { void history.refetch(); }};
}

export function ArticleVersionsPanel({
                                       versionHistory,
                                       onPreview,
                                       onCompare,
                                       onCheckpoint,
                                       onRestore,
                                       blocked,
                                       notice,
                                       drafts,
                                       publication
                                     }: {
  versionHistory: ReturnType<typeof useArticleVersionHistory>;
  onPreview: (revision: number) => void;
  onCompare: (revision: number, latest: number) => void;
  onCheckpoint?: (revision: number) => void;
  onRestore?: (revision: number) => void;
  blocked?: boolean;
  notice?: ReactNode;
  drafts?: ReactNode;
  publication?: ReactNode;
}) {
  const {history, revisions: [current, ...earlier], accessLost} = versionHistory;
  const groups = groupRevisions(earlier);
  const loadError = (history.isError && !history.isFetchNextPageError) || accessLost;
  const compareWithCurrent = current && ((revision: number) => onCompare(revision, current.revisionNo));

  return <section aria-label={i18nText('app.article.basicwriting.2467722a')}
                  className="h-full overflow-auto p-3" aria-busy={history.isFetching}>
    {notice && <p role="status" className="mb-2 text-sm">{notice}</p>}
    {current && <div
      className="mb-4 rounded-md border border-[var(--ant-color-primary-border)] bg-[var(--ant-color-primary-bg)] p-3">
      <h2 className="mb-2 mt-0 text-xs font-medium">{i18nText(messageKey + 'current')}</h2>
      <RevisionRecord revision={current} onPreview={onPreview} action={onCheckpoint &&
        <Button type="text" size="small" disabled={blocked} onClick={() => onCheckpoint(current.revisionNo)}>
          {i18nText(messageKey + 'nameCheckpoint')}
        </Button>}/>
    </div>}
    {current && onCheckpoint && blocked && <p className="mb-2 text-xs">{i18nText(messageKey + 'writeBlocked')}</p>}
    {publication}
    {drafts}
    <h2 className="mb-2 mt-0 text-sm font-semibold">{i18nText(messageKey + 'history')}</h2>
    {history.isPending && <p role="status">{i18nText(messageKey + 'loading')}</p>}
    {loadError && <div className="mb-2 flex flex-wrap items-center gap-2" role="alert">
      <span>{i18nText(messageKey + 'loadFailed')}</span>
      <Button size="small" loading={history.isFetching}
              onClick={versionHistory.retryAccess}>{i18nText(messageKey + 'retry')}</Button>
    </div>}
    {history.isSuccess && !groups.length &&
      <p
        className="text-sm text-[var(--ant-color-text-secondary)]">{i18nText('app.article.historysidebar.articlehistorypanel.d6c69180')}</p>}
    {!!groups.length && <ol className="m-0 list-none space-y-2 p-0">
      {groups.map(group => <li key={group[0].revisionNo}
                               className="rounded-md border border-[var(--ant-color-border-secondary)] p-2">
        {group.length === 1 ? renderRevision(group[0]) : <details>
          <summary className="cursor-pointer text-sm">
            {i18nText(messageKey + 'autoGroup', {count: group.length})}
            <span className="ml-1 text-xs text-[var(--ant-color-text-secondary)]">
              R{group.at(-1)?.revisionNo}–R{group[0].revisionNo}
            </span>
          </summary>
          <ol className="mt-2 list-none space-y-2 border-l border-[var(--ant-color-border-secondary)] pl-2">
            {group.map(revision => <li key={revision.revisionNo}>
              {renderRevision(revision)}
            </li>)}
          </ol>
        </details>}
      </li>)}
    </ol>}
    {!accessLost && history.hasNextPage && <div className="mt-3 space-y-1">
      {history.isFetchNextPageError && <p role="alert">{i18nText(messageKey + 'pageFailed')}</p>}
      <Button size="small" loading={history.isFetchingNextPage} disabled={history.isFetching}
              onClick={() => void history.fetchNextPage()}>{i18nText(messageKey + 'loadMore')}</Button>
    </div>}
  </section>;

  function renderRevision(revision: RevisionSummary) {
    return <RevisionRecord revision={revision} onPreview={onPreview} onCompare={compareWithCurrent}
                           action={onRestore && <Button type="text" size="small" disabled={blocked}
                                                        aria-label={i18nText(messageKey + 'restoreRevision', {revision: revision.revisionNo})}
                                                        onClick={() => onRestore(revision.revisionNo)}>
                             {i18nText(messageKey + 'restore')}
                           </Button>}/>;
  }
}
