import {articleRandomId} from '@/services/arte-article/browserCrypto';
import type {JSONContent} from '@tiptap/core';
import {Alert, Button} from 'antd';
import {useEffect, useState} from 'react';
import ArticleLoading from '@/components/Article/ArticleLoading';
import {type ArticleFeedBookmark, ArticleWritingHome} from '@/components/Article/ArticleWritingHome';
import RichTextEditor from '@/components/Article/RichTextEditor';
import type {ArticleScope} from '@/services/arte-article/contract';
import {ARTICLE_SCHEMA} from '@/services/arte-article/contract';
import type {SearchMode} from '@/services/arte-article/search';
import {governanceRead} from '@/services/arte-article/governance';
import {type FeedView, organizationWrite} from '@/services/arte-article/organization';
import {
  type ArticleDetail,
  type ArticleTarget,
  createWritingArticle,
  locateWritingArticle
} from '@/services/arte-article/writing';
import type {ArticleWritingRouter} from './ArticleWritingEntry';

export default function ArticleWritingPage({
                                             subjectId,
                                             loginName,
                                             chatUserId,
                                             organization,
                                             publicTags,
                                             governance,
                                             collaboration,
                                             distributedImport,
                                             canvasWriting,
                                             canvasHandwriting,
                                             canvasAi,
                                             keywordSearch,
                                             esProjection,
                                             aiWriting,
                                             aiSharedChat,
                                             automation,
                                             automationAgent,
                                             router,
                                             onArticleLoaded,
                                           }: {
  subjectId: string;
  loginName?: string | null;
  chatUserId: string;
  organization: boolean;
  publicTags?: boolean;
  governance?: boolean;
  aiWriting?: boolean;
  aiSharedChat?: boolean;
  automation?: boolean;
  automationAgent?: boolean;
  collaboration: boolean;
  distributedImport?: boolean;
  canvasWriting?: boolean;
  canvasHandwriting?: boolean;
  canvasAi?: boolean;
  keywordSearch: boolean;
  esProjection: boolean;
  router: ArticleWritingRouter;
  onArticleLoaded?: (article: ArticleTarget) => void;
}) {
  const {params, setParams, hash} = router;
  const articleId = params.get('articleId');
  const [detail, setDetail] = useState<ArticleDetail>();
  const [error, setError] = useState('');
  const [retry, setRetry] = useState(0);
  const [accessStatus, setAccessStatus] = useState('');
  const [accessBusy, setAccessBusy] = useState(false);
  const [filter, setFilter] = useState<ArticleScope | null>();
  const [view, setView] = useState<FeedView>('ALL');
  const [keyword, setKeyword] = useState('');
  const [searchMode, setSearchMode] = useState<SearchMode>('SQL');
  const [tag, setTag] = useState<string>();
  const [bookmark, setBookmark] = useState<ArticleFeedBookmark>();

  useEffect(() => {
    const controller = new AbortController();
    setDetail(undefined);
    setError('');
    setAccessStatus('');
    if (articleId) locateWritingArticle(articleId, controller.signal).then(article => {
      if (!controller.signal.aborted) {
        setDetail(article);
        onArticleLoaded?.(article.article);
        if (organization) {
          void organizationWrite('reading/update', {
            scope: article.article.scope, articleId: article.article.articleId,
          }).catch(() => undefined);
        }
      }
    }).catch(error => {
      if (!controller.signal.aborted) setError(error instanceof Error ? error.message : '文章不可用');
    });
    return () => controller.abort();
  }, [articleId, subjectId, retry, organization, onArticleLoaded]);

  const open = (id: string, nodeId?: string) => {
    const next = new URLSearchParams(params);
    next.set('articleId', id);
    if (id !== articleId) {
      next.delete('aiConversation');
      next.delete('tenantId');
      next.delete('workspaceId');
    }
    if (nodeId) next.set('node', nodeId);
    else next.delete('node');
    setParams(next);
  };
  const close = () => {
    const next = new URLSearchParams(params);
    next.delete('articleId');
    next.delete('aiConversation');
    next.delete('node');
    next.delete('tenantId');
    next.delete('workspaceId');
    setParams(next);
  };
  const tenantId = params.get('tenantId');
  const workspaceId = params.get('workspaceId');
  let headingId = params.get('node') ?? undefined;
  try {
    if (!headingId && hash) headingId = decodeURIComponent(hash.slice(1));
  } catch { /* invalid fragment */
  }

  return <div className="h-full">
    {!articleId ? <ArticleWritingHome {...{
        onOpen: open, subjectId, userId: chatUserId, filter, onFilter: setFilter,
        organization,
        governance,
        collaboration,
        distributedImport,
        keywordSearch,
        esProjection,
        keyword,
        onKeyword: setKeyword,
        searchMode,
        onSearchMode: setSearchMode,
        view,
        onView: setView,
        tag,
        onTag: setTag,
        bookmark,
        onBookmark: setBookmark
      }}/>
      : detail?.article.articleId === articleId ? <RichTextEditor key={`${subjectId}:${articleId}`} writing={{
          detail,
          subjectId,
          loginName,
          chatUserId,
          headingId,
          aiWriting,
          aiSharedChat,
          automation,
          automationAgent,
          aiConversationId: params.get('aiConversation') ?? undefined,
          onBackHome: close,
          organization,
          publicTags,
          governance,
          collaboration,
          canvasWriting,
          canvasHandwriting,
          canvasAi,
          keywordSearch,
          onOpenArticle: open,
          onOpenCopy: async (title, document) => {
            const copied = await createWritingArticle(detail.article.scope, title, {
              schemaVersion: ARTICLE_SCHEMA.schemaVersion, json: copyIds(document),
            }, articleRandomId());
            open(copied.value.articleId);
          },
        }}/>
        : error ? <div className="space-y-3 p-5">
          <Alert type="error" title={error} showIcon/>
          <Button onClick={close}>返回主页</Button>
          <Button onClick={() => setRetry(attempt => attempt + 1)}>重试</Button>
          {governance && tenantId && workspaceId && <Button loading={accessBusy} onClick={async () => {
            setAccessBusy(true);
            try {
              await governanceRead('access/request', {scope: {tenantId, workspaceId}, articleId});
              setAccessStatus('已登记申请。若可以转交，将通过站内通知处理。');
            } catch {
              setAccessStatus('当前无法提交申请。');
            } finally {
              setAccessBusy(false);
            }
          }}>申请访问</Button>}
          {accessStatus && <div role="status">{accessStatus}</div>}
        </div> : <ArticleLoading/>}
  </div>;
}

function copyIds(node: JSONContent): JSONContent {
  const attrs = node.attrs?.nodeId ? {...node.attrs, nodeId: articleRandomId()} : node.attrs;
  return {...node, attrs, content: node.content?.map(copyIds)};
}
