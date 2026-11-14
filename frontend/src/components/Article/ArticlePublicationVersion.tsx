import {useQuery} from '@tanstack/react-query';
import {Button} from 'antd';
import {useId, useState} from 'react';
import {AiApiError} from '@/services/arte-ai/request';
import type {Delivery} from '@/services/arte-article/collaboration';
import type {Container} from '@/services/arte-article/organization';
import {articlePost} from '@/services/arte-article/writing';
import {draftMessage} from './ArticleDraftsPanel';
import {ArticleDeliveryPanel} from './ArticleDeliveryPanel';

export function useArticlePublicationVersion(source: Container, subjectId: string, active: boolean) {
  return useQuery({
    queryKey: ['article-publication-version', subjectId, source],
    queryFn: ({signal}) => articlePost<Delivery[]>('publication/list', source, signal),
    enabled: active,
    gcTime: 0,
    retry: false,
    refetchInterval: query => query.state.data?.some(record => record.state === 'ACTIVE' && record.mode === 'FOLLOW'
      && record.updateState === 'PENDING') ? 5000 : false,
  });
}

export function ArticlePublicationVersion({query, source, latest}: {
  query: ReturnType<typeof useArticlePublicationVersion>;
  source: Container;
  latest: number;
}) {
  const [expanded, setExpanded] = useState(false);
  const [visited, setVisited] = useState(false);
  const controlsId = useId();
  const accessDenied = query.error instanceof AiApiError && [401, 403, 404].includes(query.error.httpStatus);
  if (!query.data || accessDenied) return null;
  const publication = query.data.find(record => record.state === 'ACTIVE');
  const item = publication?.items.find(item => item.articleId === source.resource.resourceId && item.deliverable);
  return <div className="mb-4 space-y-1 border-b border-[var(--ant-color-border-secondary)] pb-2 text-sm">
    <div className="flex flex-wrap items-center justify-between gap-2">
      <strong>{item ? draftMessage('publishedRevision', {revision: item.revisionNo}) : draftMessage('unpublished')}</strong>
      <Button size="small" type="text" aria-expanded={expanded} aria-controls={controlsId}
              onClick={() => {
                setVisited(true);
                setExpanded(value => !value);
              }}>
        {draftMessage(expanded ? 'collapsePublication' : 'managePublication')}
      </Button>
    </div>
    {item && publication && <div className="flex flex-wrap gap-2 text-xs text-[var(--ant-color-text-secondary)]">
      <span>{draftMessage(publication.mode === 'FOLLOW' ? 'followPublication' : 'fixedPublication')}</span>
      {(publication.hasUnpublishedChanges || item.revisionNo < latest) &&
        <span>{draftMessage('unpublishedChanges')}</span>}
      {publication.mode === 'FOLLOW' && ['PENDING', 'NEEDS_CONFIRMATION', 'FAILED'].includes(publication.updateState) &&
        <span>{draftMessage(`publication${publication.updateState}`)}</span>}
    </div>}
    <section id={controlsId} hidden={!expanded} aria-label={draftMessage('managePublication')}>
      {visited && <ArticleDeliveryPanel source={source} channel="publication" revisionNo={latest} inline={{
        records: query.data, refreshing: query.isFetching, refresh: async () => {
          await query.refetch({throwOnError: true});
        },
      }}/>}
    </section>
  </div>;
}
