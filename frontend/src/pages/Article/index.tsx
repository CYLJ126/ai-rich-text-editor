import {useLocation, useModel, useSearchParams} from '@umijs/max';
import {Spin} from 'antd';
import {lazy, Suspense, useRef, useState} from 'react';
import ArticleHome, {
  type ArticleHomeRef,
  type ArticleHomeSelection,
  useArticleHomeCapabilities
} from '@/components/Article/ArticleHome';
import {type ArticleNavigationRef, ArticleSidebarLayout} from '@/components/Article/ArticleSidebarLayout';
import ArticleCatalogSidebar from '@/components/Article/components/sidebar/ArticleCatalogSidebar';
import type {ArticleTarget} from '@/services/arte-article/writing';

const ArticleWritingEntry = lazy(() => import('@/pages/Writing/BasicWriting/ArticleWritingEntry'));

export default function ArticlePage() {
  const {initialState} = useModel('@@initialState');
  const user = initialState?.currentUser;
  const userId = String(user?.id ?? user?.userid ?? '');
  return userId ? <ArticleWorkspace key={userId} userId={userId}/> : null;
}

function ArticleWorkspace({userId}: { userId: string }) {
  const [params, setParams] = useSearchParams();
  const location = useLocation();
  const articleId = params.get('articleId');
  const viewingArticle = !!articleId;
  const [loadedArticle, setLoadedArticle] = useState<ArticleTarget>();
  const navigation = useRef<ArticleNavigationRef['current']>(null);
  const home = useRef<ArticleHomeRef>(null);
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
  return <ArticleSidebarLayout viewingArticle={viewingArticle} navigation={navigation}
                               catalog={organization ? active => (
                                 <ArticleCatalogSidebar active={active} userId={userId}
                                                        onOpenArticle={openCatalogArticle}
                                                        currentArticle={loadedArticle?.articleId === articleId ? loadedArticle : undefined}
                                                        onSearchFolder={!viewingArticle && capabilities.keywordSearch
                                                          ? (selection, workspace) => home.current?.searchInFolder(selection, workspace) : undefined}/>
                               ) : undefined}>
    <div className="h-full" hidden={viewingArticle}>
      <ArticleHome ref={home} userId={userId} onArticleSelect={openArticle} onArticleCreated={openArticle}/>
    </div>
    {viewingArticle && <Suspense fallback={<Spin/>}>
      <ArticleWritingEntry key={userId} identity={userId} chatUserId={userId} legacy={null}
                           onArticleLoaded={setLoadedArticle}
                           router={{params, setParams, hash: location.hash}}/>
    </Suspense>}
  </ArticleSidebarLayout>;
}
