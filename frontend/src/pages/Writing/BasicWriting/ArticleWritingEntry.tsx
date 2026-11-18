import {Alert, Button, Spin} from 'antd';
import {type ReactNode, useEffect, useState} from 'react';
import {useLocation, useSearchParams} from 'react-router-dom';
import {ArticleSidebarLayout} from '@/components/Article/ArticleSidebarLayout';
import {currentAiCredential} from '@/services/arte-ai/request';
import {type ArticleTarget, getWritingCapabilities, getWritingSession} from '@/services/arte-article/writing';
import ArticleWritingPage from './ArticleWritingPage';

export interface ArticleWritingRouter {
  params: URLSearchParams;
  setParams: (params: URLSearchParams, options?: { replace?: boolean }) => void;
  hash: string;
}

interface ArticleWritingEntryProps {
  identity?: string;
  chatUserId?: string;
  legacy: ReactNode;
  router?: ArticleWritingRouter;
  onArticleLoaded?: (article: ArticleTarget) => void;
}

export default function ArticleWritingEntry(props: ArticleWritingEntryProps) {
  return props.router
    ? <ArticleWritingContent {...props} router={props.router}/>
    : <StandaloneArticleWritingEntry {...props}/>;
}

function StandaloneArticleWritingEntry(props: ArticleWritingEntryProps) {
  const [params, setParams] = useSearchParams();
  const {hash} = useLocation();
  return <ArticleSidebarLayout viewingArticle={!!params.get('articleId')}>
    <ArticleWritingContent {...props} router={{params, setParams, hash}}/>
  </ArticleSidebarLayout>;
}

function ArticleWritingContent({
                                 identity,
                                 chatUserId,
                                 legacy,
                                 router,
                                 onArticleLoaded,
                               }: ArticleWritingEntryProps & { router: ArticleWritingRouter }) {
  const {params, setParams} = router;
  const credential = currentAiCredential();
  const [entry, setEntry] = useState<{
    credential: string | null;
    identity?: string;
    writing: boolean;
    aiWriting?: boolean;
    aiSharedChat?: boolean;
    automation?: boolean;
    automationAgent?: boolean;
    organization?: boolean;
    publicTags?: boolean;
    governance?: boolean;
    collaboration?: boolean;
    canvasWriting?: boolean;
    canvasHandwriting?: boolean;
    canvasAi?: boolean;
    keywordSearch?: boolean;
    esProjection?: boolean;
    subjectId?: string;
    loginName?: string | null;
    failed?: boolean;
  }>();
  const [attempt, setAttempt] = useState(0);
  useEffect(() => {
    const controller = new AbortController();
    setEntry(undefined);
    const load = async () => {
      try {
        const capabilities = await getWritingCapabilities(controller.signal);
        if (controller.signal.aborted || currentAiCredential() !== credential)
          return;
        if (
          !capabilities.success ||
          typeof capabilities.data?.capabilities?.writing !== 'boolean'
        )
          throw new Error();
        if (!capabilities.data.capabilities.writing) {
          setEntry({credential, identity, writing: false});
          return;
        }
        const session = await getWritingSession(controller.signal);
        if (!session.success || !session.data?.subjectId) throw new Error();
        if (!controller.signal.aborted && currentAiCredential() === credential)
          setEntry({
            credential,
            identity,
            writing: true,
            aiWriting: capabilities.data.capabilities.aiWriting,
            aiSharedChat: capabilities.data.capabilities.aiSharedChat,
            automation: capabilities.data.capabilities.automation,
            automationAgent: capabilities.data.capabilities.automationAgent,
            organization: capabilities.data.capabilities.organization,
            publicTags: capabilities.data.capabilities.publicTags,
            governance: capabilities.data.capabilities.governance,
            collaboration: capabilities.data.capabilities.collaboration,
            canvasWriting: capabilities.data.capabilities.canvasWriting,
            canvasHandwriting: capabilities.data.capabilities.canvasHandwriting,
            canvasAi: capabilities.data.capabilities.canvasAi || capabilities.data.capabilities.canvasAiHistory,
            keywordSearch: capabilities.data.capabilities.keywordSearch,
            esProjection: capabilities.data.capabilities.esProjection,
            subjectId: session.data.subjectId,
            loginName: session.data.loginName,
          });
      } catch {
        if (!controller.signal.aborted && currentAiCredential() === credential)
          setEntry({credential, identity, writing: false, failed: true});
      }
    };
    void load();
    return () => controller.abort();
  }, [credential, identity, attempt]);
  if (!entry || entry.credential !== credential || entry.identity !== identity)
    return (
      <div className="p-5">
        <Spin/>
      </div>
    );
  if (entry.failed)
    return (
      <div className="space-y-3 p-5">
        <Alert type="error" title="无法读取文章工作台状态" showIcon/>
        <Button onClick={() => setAttempt((value) => value + 1)}>重试</Button>
      </div>
    );
  const articleId = params.get('articleId');
  const modernLink =
    params.has('aiConversation') ||
    (articleId !== null &&
      (!/^\d+$/.test(articleId) || !Number.isSafeInteger(Number(articleId))));
  if (!entry.writing && modernLink) {
    return (
      <div className="space-y-3 p-5">
        <Alert type="warning" title="此链接需要启用新文章工作台" showIcon/>
        <Button
          onClick={() => {
            const next = new URLSearchParams(params);
            next.delete('articleId');
            next.delete('aiConversation');
            next.delete('node');
            setParams(next, {replace: true});
          }}
        >
          返回主页
        </Button>
      </div>
    );
  }
  return entry.writing && entry.subjectId ? (
    <ArticleWritingPage
      key={entry.subjectId}
      subjectId={entry.subjectId}
      loginName={entry.loginName}
      chatUserId={chatUserId ?? entry.subjectId}
      aiWriting={!!entry.aiWriting} aiSharedChat={!!entry.aiSharedChat}
      automation={entry.automation}
      automationAgent={entry.automationAgent}
      organization={!!entry.organization}
      publicTags={!!entry.publicTags}
      governance={!!entry.governance}
      collaboration={!!entry.collaboration}
      canvasWriting={!!entry.canvasWriting}
      canvasHandwriting={!!entry.canvasHandwriting}
      canvasAi={!!entry.canvasAi}
      keywordSearch={!!entry.keywordSearch}
      esProjection={!!entry.esProjection}
      router={router}
      onArticleLoaded={onArticleLoaded}
    />
  ) : (
    legacy
  );
}
