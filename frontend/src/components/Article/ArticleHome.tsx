import {ReadOutlined} from '@ant-design/icons';
import {useInfiniteQuery, useQuery} from '@tanstack/react-query';
import {Alert, Button, Empty, Row, Spin, Typography} from 'antd';
import {useEffect, useRef, useState} from 'react';
import {allAccessibleArticles} from '@/services/arte-article/contract';
import {listOrganizedArticles} from '@/services/arte-article/organization';
import {type ArticleMatch, searchArticles} from '@/services/arte-article/search';
import {type ArticleTarget, getWritingCapabilities, listWritingArticles} from '@/services/arte-article/writing';
import {i18nText} from '@/utils/i18n';
import {useComponentHeight} from '@/utils/useDynamicHeight';
import {ArticleCardPreview} from './components/article/ArticleCard';
import ArticleSearch from './components/article/ArticleSearch';
import ArticleSkeleton from './components/article/ArticleSkeleton';

export type ArticleHomeSelection = ArticleTarget & {nodeId?: string};

interface ArticleHomeProps {
  userId: string;
  onArticleSelect?: (selection: ArticleHomeSelection) => void;
}

const {Title} = Typography;

export default function ArticleHome({userId, onArticleSelect}: ArticleHomeProps) {
  const [submittedKeyword, setKeyword] = useState('');
  const [submittedTag, setTag] = useState('');
  const pageHeight = useComponentHeight(0, 500);
  const scroll = useRef<HTMLDivElement>(null);
  const sentinel = useRef<HTMLDivElement>(null);

  const capabilities = useQuery({
    queryKey: ['article-home-capabilities', userId],
    enabled: !!userId,
    queryFn: async ({signal}) => {
      const result = await getWritingCapabilities(signal);
      const capabilities = result.data?.capabilities;
      if (!result.success || typeof capabilities?.writing !== 'boolean') {
        throw new Error('Invalid article capabilities');
      }
      return capabilities;
    },
    retry: false,
    gcTime: 0,
  });
  const writing = capabilities.data?.writing === true;
  const keywordSearch = writing && capabilities.data?.keywordSearch === true;
  const tagSearch = writing && capabilities.data?.organization === true;
  const keyword = keywordSearch ? submittedKeyword : '';
  const tag = tagSearch ? submittedTag : '';
  const showRecent = !keyword && !tag;
  const feed = useInfiniteQuery({
    queryKey: ['article-home', userId, keyword, tag],
    enabled: writing,
    initialPageParam: undefined as string | undefined,
    queryFn: async ({pageParam: cursor, signal}) => {
      const query = {...allAccessibleArticles(), limit: showRecent ? 40 : 10, cursor};
      if (keyword) return searchArticles({...query, keyword, tag: tag || undefined, mode: 'SQL', view: 'ALL'}, signal);
      const page = tag
        ? await listOrganizedArticles(query, 'ALL', tag, signal)
        : await listWritingArticles(query, signal);
      return {...page, items: page.items.map((article): ArticleMatch => ({article}))};
    },
    getNextPageParam: page => page.nextCursor ?? undefined,
    retry: false,
    gcTime: 0,
  });
  const {hasNextPage, isFetching, isFetchNextPageError, fetchNextPage} = feed;
  const data = writing ? feed.data : undefined;
  const pageCount = data?.pages.length ?? 0;
  useEffect(() => {
    if (scroll.current) scroll.current.scrollTop = 0;
  }, [keyword, tag]);
  useEffect(() => {
    const root = scroll.current;
    const target = sentinel.current;
    if (!writing || !root || !target || !hasNextPage || isFetching || feed.isError) return;
    const observer = new IntersectionObserver(([entry]) => {
      if (entry?.isIntersecting) void fetchNextPage({cancelRefetch: false});
    }, {root, rootMargin: '0px 0px 100px 0px'});
    observer.observe(target);
    return () => observer.disconnect();
  }, [feed.isError, fetchNextPage, hasNextPage, isFetching, pageCount, writing]);

  const articles = new Map<string, ArticleMatch>();
  for (const page of data?.pages ?? []) {
    for (const match of page.items) {
      const {scope, articleId} = match.article;
      articles.set(JSON.stringify([scope.tenantId, scope.workspaceId, articleId]), match);
    }
  }

  const loading = capabilities.isLoading || feed.isLoading;
  const unavailable = capabilities.isSuccess && !writing;
  const failed = capabilities.isError || feed.isError;
  const retry = () => {
    if (capabilities.isError) void capabilities.refetch();
    else if (isFetchNextPageError) void fetchNextPage({cancelRefetch: false});
    else void feed.refetch();
  };

  return (
    <div className="w-full flex flex-col p-5 overflow-hidden" style={{height: pageHeight}}>
      <div className="mt-2.5 mb-5 text-center">
        <Title level={2}>
          <ReadOutlined className="mr-2"/>
          {i18nText('app.article.article.articlehome.327a85a5')}
        </Title>
      </div>
      <div className={`flex justify-center ${showRecent ? 'mb-7.5' : ''}`}>
        <ArticleSearch
          width="80%"
          homeSearch={{
            keywordSearch,
            tagSearch,
            onKeywordSearch: value => setKeyword(value.trim()),
            onTagSearch: value => setTag(value.trim()),
          }}
        />
      </div>

      {failed && <Alert type="error" showIcon className="mx-auto mb-3 w-[80%]"
                        title={i18nText('app.article.article.articlehome.loadFailed')}
                        action={<Button size="small" onClick={retry}>{i18nText('app.article.article.articlehome.retry')}</Button>}/>}
      {unavailable && <Alert type="info" showIcon className="mx-auto mb-3 w-[80%]"
        title={i18nText('app.article.article.articlehome.unavailable')}/>}

      {loading && (showRecent ? <Row gutter={[16, 16]} className="mx-24"><ArticleSkeleton showType="cards"/></Row>
        : <div className="ml-[10%] w-[80%]"><ArticleSkeleton showType="list"/></div>)}

      {writing && feed.isSuccess && !hasNextPage && articles.size === 0 &&
        <Empty description={i18nText('app.article.article.articlehome.da627558')}/>}

      {!showRecent && articles.size > 0 && <div className="ml-[10%] mb-3 text-[#8c8c8c]">
        {i18nText(hasNextPage ? 'app.article.article.articlehome.loaded' : 'app.article.article.articlehome.c9824fab')}{' '}
        {articles.size} {i18nText('app.article.article.articlehome.fff6d41f')}
      </div>}

      <div ref={scroll} className="flex-1 min-h-0 overflow-y-auto scrollbar-none">
        <div className={`flex flex-wrap gap-3.75 ${!showRecent ? 'justify-center' : ''}`}>
          {Array.from(articles, ([key, {article, excerpt, nodeId}]) => (
            <ArticleCardPreview
              key={key}
              showType={showRecent ? 'card' : 'list'}
              title={article.title}
              cover={article.cover ?? undefined}
              summary={article.summary ?? undefined}
              content={excerpt || article.summary || undefined}
              keyword={keyword}
              onClick={() => onArticleSelect?.({scope: article.scope, articleId: article.articleId, nodeId: nodeId ?? undefined})}
            />
          ))}
        </div>
        <div ref={sentinel} className="h-px"/>
        {feed.isFetchingNextPage && <div className="py-4 text-center">
          <Spin size="small"/>
          <span className="ml-2 text-[#8c8c8c]">{i18nText('app.article.article.articlehome.be8b77fe')}</span>
        </div>}
      </div>
    </div>
  );
}
