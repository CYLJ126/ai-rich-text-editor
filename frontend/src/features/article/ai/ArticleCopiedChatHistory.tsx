import {Alert, Button, Flex, Select, Spin, Typography} from 'antd';
import {useEffect, useRef, useState} from 'react';
import {ChatArticleHistory} from '@/features/ai/ChatArticleHistory';
import {DocumentDownload, HistoricalChatImage, useHistoryDocuments} from '@/features/ai/ChatImageUploads';
import ChatMarkdownCitations from '@/features/ai/ChatMarkdownCitations';
import {StreamingMarkdownText} from '@/features/ai/MarkdownText';
import type {BrowserContext} from '@/features/ai/storage';
import {getInvocationSnapshot, type InvocationResultResponse} from '@/services/arte-ai';
import {
  type ChatResultCandidate,
  type ChatResultEvidence,
  getChatResultEvidence
} from '@/services/arte-ai/chatCommands';
import {candidateKey, getRunResult} from '@/services/arte-ai/toolChat';
import {articleCopiedHistory, type ArticleCopiedHistoryPage} from '@/services/arte-article/ai';
import type {ArticleTarget} from '@/services/arte-article/writing';

type ArchivedMessage = ArticleCopiedHistoryPage['messages'][number];
type ArchivedResult = { result: InvocationResultResponse | null };

export default function ArticleCopiedChatHistory({context, target, conversationId, focusAnswer}: {
  context: BrowserContext;
  target: ArticleTarget;
  conversationId: string;
  focusAnswer: boolean;
}) {
  const [page, setPage] = useState<ArticleCopiedHistoryPage>();
  const [request, setRequest] = useState<{ offset?: number }>({});
  const [loading, setLoading] = useState(true);
  const [failed, setFailed] = useState(false);
  const anchor = useRef<HTMLDivElement>(null);
  const focused = useRef(false);
  const selected = page?.selected;
  const documents = useHistoryDocuments(context, selected?.conversationId ?? '', !!selected, page?.messages.map(({turn}) => turn.turnId) ?? []);
  useEffect(() => {
    const controller = new AbortController();
    setLoading(true);
    setFailed(false);
    void articleCopiedHistory(target, conversationId, request.offset, {signal: controller.signal}).then(({body: {data}}) => {
      if (controller.signal.aborted) return;
      setPage(data);
    }).catch(() => {
      if (controller.signal.aborted) return;
      setPage(undefined);
      setFailed(true);
    }).finally(() => {
      if (!controller.signal.aborted) setLoading(false);
    });
    return () => controller.abort();
  }, [target, conversationId, request]);

  useEffect(() => {
    if (!focusAnswer || focused.current || !anchor.current) return;
    focused.current = true;
    const frame = requestAnimationFrame(() => anchor.current?.scrollIntoView({block: 'nearest'}));
    return () => cancelAnimationFrame(frame);
  }, [focusAnswer, page]);

  if (failed) return <Alert className="article-ai-copied-history" type="warning" title="暂时无法查看此会话的复制历史。"
                            action={<Button size="small" onClick={() => setRequest({...request})}>重试</Button>}/>;
  if (!selected || !page) return null;
  return <Flex vertical gap={12} className="article-ai-copied-history" aria-label="复制的会话历史">
    <div>
      <Typography.Text strong>来自《{page.sourceTitle}》的会话历史</Typography.Text>
      <div><Typography.Text
        type="secondary">仅供回看。本会话的新问题默认使用本文和在这里产生的会话历史。</Typography.Text></div>
    </div>
    {page.previousOffset != null && <Button size="small" disabled={loading} onClick={() =>
      setRequest({offset: page.previousOffset!})}>查看更早的复制消息</Button>}
    {page.messages.map(message => <div key={message.turn.turnId}
                                       ref={message.turn.turnId === selected.turnId ? anchor : undefined}>
      <CopiedChatTurn scope={context.scope} context={context} message={message}
                      sourceConversationId={selected.conversationId}
                      adopted={message.turn.turnId === selected.turnId ? selected : undefined}
                      documents={documents.filter(document => document.turnId === message.turn.turnId)}/>
    </div>)}
    {page.nextOffset != null && <Button size="small" disabled={loading} onClick={() =>
      setRequest({offset: page.nextOffset!})}>查看较新的复制消息</Button>}
    {loading && <Spin size="small" aria-label="正在读取复制历史"/>}
    <Typography.Text type="secondary">本文会话</Typography.Text>
  </Flex>;
}

function CopiedChatTurn({scope, context, message, sourceConversationId, adopted, documents}: {
  scope: BrowserContext['scope'];
  context: BrowserContext;
  message: ArchivedMessage;
  sourceConversationId: string;
  adopted?: ChatResultCandidate;
  documents: ReturnType<typeof useHistoryDocuments>;
}) {
  const {turn, question} = message;
  const imageTarget = {scope, conversationId: sourceConversationId};
  const initial = turn.selected && turn.answers.find(({candidate}) => candidateKey(turn.selected!) === candidateKey(candidate));
  const [viewed, setViewed] = useState(() => (initial || turn.answers.at(-1))?.candidate);
  const answer = viewed && turn.answers.find(({candidate}) => candidateKey(candidate) === candidateKey(viewed));
  const executionId = answer?.candidate.executionId;
  const kind = answer?.candidate.kind;
  const resultId = answer?.resultId;
  const [read, setRead] = useState<ArchivedResult>();
  const [materials, setMaterials] = useState(false);
  const [evidence, setEvidence] = useState<ChatResultEvidence | null>();
  const candidate = answer && {conversationId: sourceConversationId, turnId: turn.turnId, candidate: answer.candidate};
  useEffect(() => {
    if (!executionId || !resultId) return;
    const controller = new AbortController();
    setRead(undefined);
    const request = kind === 'TOOL_CHAT_RUN'
      ? getRunResult(scope, executionId, {signal: controller.signal}).then(({body: {data}}) => data.runId === executionId && data.storedResultId === resultId
        ? {invocationId: executionId, kind: 'GENERATION' as const, result: data.result} : null)
      : getInvocationSnapshot({scope, invocationId: executionId}, {signal: controller.signal}).then(snapshot => {
        const link = snapshot.status?.conversation;
        if (snapshot.missing || link?.conversationId !== sourceConversationId || link.turnId !== turn.turnId
          || snapshot.storedResultId !== resultId) return null;
        return snapshot.result?.invocationId === executionId ? snapshot.result : null;
      });
    void request.then(result => {
      if (!controller.signal.aborted) setRead({result});
    }).catch(() => {
      if (!controller.signal.aborted) setRead({result: null});
    });
    return () => controller.abort();
  }, [scope, sourceConversationId, turn.turnId, executionId, kind, resultId]);

  useEffect(() => {
    if (!materials || !executionId || !kind) return;
    const controller = new AbortController();
    void getChatResultEvidence(scope, {
        conversationId: sourceConversationId,
        turnId: turn.turnId,
        candidate: {kind, executionId}
      },
      {signal: controller.signal}).then(value => {
      if (!controller.signal.aborted) setEvidence(value);
    }).catch(() => {
      if (!controller.signal.aborted) setEvidence(null);
    });
    return () => controller.abort();
  }, [materials, scope, sourceConversationId, turn.turnId, executionId, kind]);

  const text = read?.result?.kind === 'GENERATION'
    ? read.result.result.value.outputs.filter(output => output.role === 'ASSISTANT')
      .flatMap(output => output.content.flatMap(part => 'text' in part ? [part.text] : [])).join('\n')
    : '';
  return <Flex vertical gap={6} className={`article-ai-copied-turn${adopted ? ' is-adopted' : ''}`}>
    <Typography.Text strong>提问</Typography.Text>
    <div
      className="whitespace-pre-wrap">{question.content.flatMap(part => 'text' in part ? [part.text] : []).join('\n')}</div>
    {question.content.flatMap(part => 'modality' in part && part.modality === 'IMAGE'
      ? [<HistoricalChatImage key={part.reference.artifactId} target={imageTarget} id={part.reference.artifactId}
                              version={part.reference.version} mediaType={part.reference.mediaType}/>] : [])}
    {documents.map(link => <DocumentDownload key={link.artifactId} context={context}
                                             conversationId={sourceConversationId} link={link}/>)}
    <Flex align="center" gap={8} wrap>
      <Typography.Text strong>助手</Typography.Text>
      {adopted && executionId === adopted.candidate.executionId &&
        <Typography.Text type="success">本次采纳的回答</Typography.Text>}
      {turn.answers.length > 1 && <Select size="small" aria-label={`浏览第 ${turn.sequence} 轮复制的候选回复`}
                                          value={viewed && candidateKey(viewed)}
                                          options={turn.answers.map(({candidate}, i) => ({
                                            value: candidateKey(candidate),
                                            label: `回复 ${i + 1}`
                                          }))}
                                          onChange={key => {
                                            setRead(undefined);
                                            setEvidence(undefined);
                                            setViewed(turn.answers.find(({candidate}) => candidateKey(candidate) === key)?.candidate);
                                          }}/>}
    </Flex>
    {!answer || read?.result === null ?
      <Typography.Text type="secondary">{answer ? '该回答已无法读取。' : '复制时没有已保存的回答。'}</Typography.Text>
      : !read ? <Spin size="small" aria-label="正在读取复制的回答"/>
        : text ? <ChatMarkdownCitations scope={scope} candidate={candidate} text={text}
                                        sources={read.result?.kind === 'GENERATION' ? read.result.result.value.sources : undefined}>
          <StreamingMarkdownText text={text} mode="complete" invocationId={executionId}/>
        </ChatMarkdownCitations> : read.result?.kind === 'MEDIA' ? read.result.result.value.artifacts.map(artifact =>
            <HistoricalChatImage key={artifact.artifactId} target={imageTarget} id={artifact.artifactId}
                                 version={artifact.version} mediaType={artifact.mediaType}/>)
          : <Typography.Text type="secondary">该回答没有可显示的内容。</Typography.Text>}
    <Button size="small" type="link" className="self-start" aria-expanded={materials}
            onClick={() => setMaterials(value => !value)}>{materials ? '收起资料' : '查看资料'}</Button>
    {materials && <ChatArticleHistory context={context} conversationId={sourceConversationId} turnId={turn.turnId}
                                      evidence={evidence ?? null} evidenceUnavailable={evidence === null}/>}
  </Flex>;
}
