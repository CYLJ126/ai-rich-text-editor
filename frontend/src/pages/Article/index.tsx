import {useQueryClient} from '@tanstack/react-query';
import {useLocation, useModel, useSearchParams} from '@umijs/max';
import {Button, Spin} from 'antd';
import {lazy, Suspense, useLayoutEffect, useRef, useState} from 'react';
import ArticleHome, {
  type ArticleHomeRef,
  type ArticleHomeSelection,
  useArticleHomeCapabilities
} from '@/components/Article/ArticleHome';
import {type ArticleNavigationRef, ArticleSidebarLayout} from '@/components/Article/ArticleSidebarLayout';
import ArticleCatalogSidebar from '@/components/Article/components/sidebar/ArticleCatalogSidebar';
import type {CatalogChange} from '@/components/Article/components/sidebar/ArticleCatalogActions';
import {readAddress} from '@/services/arte-article/collaboration';
import type {ArticleTarget} from '@/services/arte-article/writing';
import type {TagSelection} from '@/services/platform/resourceTags';
import {i18nText} from '@/utils/i18n';
import {useComponentHeight} from '@/utils/useDynamicHeight';

const ArticleWritingEntry = lazy(() => import('@/pages/Writing/BasicWriting/ArticleWritingEntry'));

export default function ArticlePage() {
  const {initialState} = useModel('@@initialState');
  const user = initialState?.currentUser;
  const userId = String(user?.id ?? user?.userid ?? '');
  return userId ? <ArticleWorkspace key={userId} userId={userId}/> : null;
}

function ArticleWorkspace({userId}: { userId: string }) {
  const [params, setParams] = useSearchParams();
  const latestParams = useRef(params);
  latestParams.current = params;
  const location = useLocation();
  const articleId = params.get('articleId');
  const publicationId = params.get('publicationId');
  const viewingArticle = !!articleId;
  const tagId = params.get('tagId');
  const tagTenant = params.get('tagTenantId');
  const tagWorkspace = params.get('tagWorkspaceId');
  const tagSelection = tagId && tagTenant && tagWorkspace ? {
    tagId,
    scope: {tenantId: tagTenant, workspaceId: tagWorkspace}
  } : undefined;
  const setTagSelection = (tag?: TagSelection, fromArticle = false) => {
    const next = new URLSearchParams(params);
    for (const key of ['tagId', 'tagTenantId', 'tagWorkspaceId']) next.delete(key);
    if (tag) {
      next.set('tagId', tag.tagId);
      next.set('tagTenantId', tag.scope.tenantId);
      next.set('tagWorkspaceId', tag.scope.workspaceId);
    }
    if (fromArticle) {
      for (const key of ['articleId', 'tenantId', 'workspaceId', 'node', 'aiConversation']) next.delete(key);
    }
    setParams(next);
  };
  const [loadedArticle, setLoadedArticle] = useState<ArticleTarget>();
  const navigation = useRef<ArticleNavigationRef['current']>(null);
  const home = useRef<ArticleHomeRef>(null);
  const queryClient = useQueryClient();
  const {data: capabilities} = useArticleHomeCapabilities(userId);
  const organization = capabilities?.writing && capabilities.organization;
  const openArticle = ({scope, articleId, nodeId}: ArticleHomeSelection) => {
    const next = new URLSearchParams(params);
    next.set('articleId', articleId);
    next.set('tenantId', scope.tenantId);
    next.set('workspaceId', scope.workspaceId);
    next.delete('aiConversation');
    if (nodeId) next.set('node', nodeId);
    else next.delete('node');
    setParams(next);
  };
  const openCatalogArticle = (article: ArticleTarget) => {
    if (article.articleId === articleId) return;
    const navigate = () => openArticle(article);
    if (viewingArticle && navigation.current) navigation.current(navigate);
    else navigate();
  };
  const catalogChanged = ({kind, target, previous}: CatalogChange) => {
    if (target.articleId !== latestParams.current.get('articleId')) return;
    if (kind === 'move') {
      navigation.current?.moved(previous);
      return;
    }
    const next = new URLSearchParams(latestParams.current);
    for (const key of ['articleId', 'tenantId', 'workspaceId', 'node', 'aiConversation']) next.delete(key);
    setParams(next, {replace: true});
  };
  const openPublication = (id: string, item: string) => {
    const next = new URLSearchParams(params);
    next.set('publicationId', id);
    next.set('publicationItem', item);
    setParams(next, {state: {fromArticleList: true}});
  };
  const closePublication = () => {
    if (location.state?.fromArticleList === true) {
      window.history.back();
      return;
    }
    const next = new URLSearchParams(params);
    next.delete('publicationId');
    next.delete('publicationItem');
    setParams(next, {replace: true});
  };
  return <>
    <div hidden={!!publicationId}>
      <ArticleSidebarLayout viewingArticle={viewingArticle} navigation={navigation}
                            onTagFilter={tag => setTagSelection(tag, true)}
                            onTagsChanged={() => void queryClient.invalidateQueries({queryKey: ['article-home', userId]})}
                               catalog={organization ? active => (
                                 <ArticleCatalogSidebar active={active} userId={userId}
                                                        onOpenArticle={openCatalogArticle}
                                                        collaboration={capabilities.collaboration}
                                                        canChangeArticle={target => target.articleId !== latestParams.current.get('articleId')
                                                          || navigation.current?.canChangeCatalog() === true}
                                                        currentArticleVersion={target => target.articleId === latestParams.current.get('articleId')
                                                          ? navigation.current?.catalogArticleVersion() : undefined}
                                                        onArticleChanged={catalogChanged}
                                                        currentArticle={loadedArticle?.articleId === articleId ? loadedArticle : undefined}
                                                        onSearchFolder={!viewingArticle && capabilities.keywordSearch
                                                          ? (selection, workspace) => home.current?.searchInFolder(selection, workspace) : undefined}/>
                               ) : undefined}>
        <div className="h-full" hidden={viewingArticle}>
          <ArticleHome ref={home} userId={userId} onArticleSelect={openArticle} onArticleCreated={openArticle}
                       onPublicArticleSelect={openPublication} readingPublicArticle={!!publicationId}
                       tagSelection={tagSelection} onTagSelection={setTagSelection} readingArticle={viewingArticle}/>
        </div>
        {viewingArticle && <Suspense fallback={<Spin/>}>
          <ArticleWritingEntry key={userId} identity={userId} chatUserId={userId} legacy={null}
                               onArticleLoaded={setLoadedArticle}
                               router={{params, setParams, hash: location.hash}}/>
        </Suspense>}
      </ArticleSidebarLayout>
    </div>
    {publicationId &&
      <PublicArticleReader id={publicationId} item={params.get('publicationItem')} onBack={closePublication}/>}
  </>;
}

function PublicArticleReader({id, item, onBack}: { id: string; item: string | null; onBack: () => void }) {
  const height = useComponentHeight(0, 300);
  const back = useRef<HTMLButtonElement>(null);
  useLayoutEffect(() => back.current?.focus(), []);
  const address = new URL(readAddress('publication', id));
  if (item) address.searchParams.set('article', item);
  return <div className="flex flex-col" style={{height}}>
    <div className="border-b border-[var(--ant-color-border-secondary)] px-4 py-2">
      <Button ref={back} onClick={onBack}>{i18nText('app.article.sidebar.catalog.public.back')}</Button>
    </div>
    <iframe className="w-full min-h-0 flex-1 border-0" src={address.href}
            title={i18nText('app.article.sidebar.catalog.public.reader')}/>
  </div>;
}
