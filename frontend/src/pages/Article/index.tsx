import {useQueryClient} from '@tanstack/react-query';
import {useLocation, useModel, useSearchParams} from '@umijs/max';
import {Alert, Button, Modal} from 'antd';
import {lazy, Suspense, useLayoutEffect, useRef, useState} from 'react';
import ArticleHome, {
  type ArticleHomeRef,
  type ArticleHomeSelection,
  useArticleHomeCapabilities
} from '@/components/Article/ArticleHome';
import ArticleLoading from '@/components/Article/ArticleLoading';
import {type ArticleNavigationRef, ArticleSidebarLayout} from '@/components/Article/ArticleSidebarLayout';
import {ArticleWorkspacePicker} from '@/components/Article/ArticleWorkspacePicker';
import {errorText} from '@/components/Article/ArticleDiscussionPanel';
import type {WorkspaceSelection} from '@/components/Workspace';
import ArticleCatalogSidebar from '@/components/Article/components/sidebar/ArticleCatalogSidebar';
import type {CatalogChange} from '@/components/Article/components/sidebar/ArticleCatalogActions';
import {copyPublicArticle, readAddress} from '@/services/arte-article/collaboration';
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
    next.delete('publicationId');
    next.delete('publicationItem');
    next.set('articleId', articleId);
    next.set('tenantId', scope.tenantId);
    next.set('workspaceId', scope.workspaceId);
    next.delete('aiConversation');
    if (nodeId) next.set('node', nodeId);
    else next.delete('node');
    setParams(next);
  };
  const openPublicCopy = (target: ArticleTarget) => {
    void queryClient.invalidateQueries({queryKey: ['article-home', userId]});
    void queryClient.invalidateQueries({queryKey: ['article-catalog', userId]});
    openArticle(target);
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
    if (location.state && typeof location.state === 'object' && 'fromArticleList' in location.state
      && location.state.fromArticleList === true) {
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
                                                        governance={capabilities.governance}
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
        {viewingArticle && <Suspense fallback={<ArticleLoading/>}>
          <ArticleWritingEntry key={userId} identity={userId} chatUserId={userId}
                               onArticleLoaded={setLoadedArticle}
                               router={{params, setParams, hash: location.hash}}/>
        </Suspense>}
      </ArticleSidebarLayout>
    </div>
    {publicationId &&
      <PublicArticleReader key={publicationId} id={publicationId} item={params.get('publicationItem')}
                           userId={userId} onBack={closePublication} onCopy={openPublicCopy}/>}
  </>;
}

interface CopySnapshot {
  articleId: string;
  generation: number;
  title: string;
}

function PublicArticleReader({id, item, userId, onBack, onCopy}: {
  id: string;
  item: string | null;
  userId: string;
  onBack: () => void;
  onCopy: (target: ArticleTarget) => void;
}) {
  const height = useComponentHeight(0, 300);
  const back = useRef<HTMLButtonElement>(null);
  const frame = useRef<HTMLIFrameElement>(null);
  const [snapshot, setSnapshot] = useState<CopySnapshot>();
  const [chooseWorkspace, setChooseWorkspace] = useState(false);
  const [copy, setCopy] = useState<{ snapshot: CopySnapshot; workspace: WorkspaceSelection; key: string }>();
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState('');
  const active = useRef(false);

  useLayoutEffect(() => {
    active.current = true;
    back.current?.focus();
    const receive = (event: MessageEvent) => {
      if (event.origin !== window.location.origin || event.source !== frame.current?.contentWindow
        || event.data?.type !== 'article-publication-snapshot' || event.data?.id !== id) return;
      const value = event.data.copy;
      setSnapshot(value && typeof value.title === 'string' && typeof value.articleId === 'string'
      && Number.isSafeInteger(value.generation) && value.generation > 0
      && (!item || value.articleId === item) ? value : undefined);
    };
    window.addEventListener('message', receive);
    return () => {
      active.current = false;
      window.removeEventListener('message', receive);
    };
  }, [id, item]);

  const submit = async () => {
    if (!copy || busy) return;
    setBusy(true);
    setError('');
    try {
      const {workspace: {scope}, snapshot: {articleId, generation}, key} = copy;
      const receipt = await copyPublicArticle(scope, id, articleId, generation, key);
      if (active.current) onCopy({scope, articleId: receipt.value.articleId});
    } catch (failure) {
      if (active.current) setError(errorText(failure));
    } finally {
      if (active.current) setBusy(false);
    }
  };

  const address = new URL(readAddress('publication', id));
  if (item) address.searchParams.set('article', item);
  return <div className="flex flex-col" style={{height}}>
    <div className="flex justify-between gap-2 border-b border-[var(--ant-color-border-secondary)] px-4 py-2">
      <Button ref={back} onClick={onBack}>{i18nText('app.article.sidebar.catalog.public.back')}</Button>
      {snapshot && <Button onClick={() => setChooseWorkspace(true)}>另存到我的空间</Button>}
    </div>
    <iframe ref={frame} className="w-full min-h-0 flex-1 border-0" src={address.href}
            title={i18nText('app.article.sidebar.catalog.public.reader')}/>
    {chooseWorkspace && snapshot && <ArticleWorkspacePicker userId={userId} workspaces={[]} title="选择副本的工作空间"
                                                            purpose="article-copy-scope"
                                                            onClose={() => setChooseWorkspace(false)}
                                                            onSelect={workspace => {
                                                              setCopy({snapshot, workspace, key: crypto.randomUUID()});
                                                              setChooseWorkspace(false);
                                                              setError('');
                                                            }}/>}
    {copy && <Modal open title="另存到我的空间" okText="创建私有副本" cancelText="取消"
                    confirmLoading={busy} cancelButtonProps={{disabled: busy}} closable={!busy}
                    onCancel={() => {
                      if (!busy) setCopy(undefined);
                    }} onOk={() => void submit()}>
      <p>将《{copy.snapshot.title || '未命名文章'}》的当前公开版本保存到「{copy.workspace.name}」的根目录。</p>
      {error && <Alert type="error" title={error} showIcon/>}
    </Modal>}
  </div>;
}
