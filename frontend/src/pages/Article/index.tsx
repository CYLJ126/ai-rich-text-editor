import {useLocation, useModel, useSearchParams} from '@umijs/max';
import {Spin} from 'antd';
import {lazy, Suspense} from 'react';
import ArticleHome, {type ArticleHomeSelection} from '@/components/Article/ArticleHome';
import {ArticleSidebarLayout} from '@/components/Article/ArticleSidebarLayout';

const ArticleWritingEntry = lazy(() => import('@/pages/Writing/BasicWriting/ArticleWritingEntry'));

export default function ArticlePage() {
  const {initialState} = useModel('@@initialState');
  const [params, setParams] = useSearchParams();
  const location = useLocation();
  const user = initialState?.currentUser;
  const userId = String(user?.id ?? user?.userid ?? '');
  const viewingArticle = !!params.get('articleId');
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
  return userId ? <ArticleSidebarLayout key={userId} viewingArticle={viewingArticle}>
    <div className="h-full" hidden={viewingArticle}>
      <ArticleHome key={userId} userId={userId} onArticleSelect={openArticle} onArticleCreated={openArticle}/>
    </div>
    {viewingArticle && <Suspense fallback={<Spin/>}>
      <ArticleWritingEntry key={userId} identity={userId} chatUserId={userId} legacy={null}
                           router={{params, setParams, hash: location.hash}}/>
    </Suspense>}
  </ArticleSidebarLayout> : null;
}
