import React, {useEffect, useRef, useState} from 'react';
import {Alert, Button, Flex, Spin, Typography} from 'antd';
import {
  type ChatResultCandidate,
  type ChatResultEvidence,
  getChatResultEvidence
} from '@/services/arte-ai/chatCommands';
import {currentAiCredential} from '@/services/arte-ai/request';
import {ChatArticleHistory} from './ChatArticleHistory';
import type {BrowserContext} from './storage';

/** Candidate identity and source permission are checked by the common evidence endpoint. */
export default function ChatResultActions({
                                            context,
                                            candidate,
                                            onRewrite,
                                            rewriteDisabled,
                                            toolName,
                                            articleMaterials,
                                            answerAvailable = true
                                          }: {
  context: BrowserContext;
  candidate: ChatResultCandidate;
  articleMaterials?: boolean;
  answerAvailable?: boolean;
  onRewrite?: (evidence: ChatResultEvidence) => void;
  rewriteDisabled?: boolean;
  toolName: (tool: NonNullable<ChatResultEvidence['tools']>[number]) => string;
}) {
  const [data, setData] = useState<ChatResultEvidence | null>(null);
  const [error, setError] = useState('');
  const [loading, setLoading] = useState(false);
  const inFlight = useRef<AbortController | null>(null);


  async function open() {
    if (inFlight.current || !answerAvailable) return;
    const controller = new AbortController();
    inFlight.current = controller;
    const credential = currentAiCredential();
    const current = () => !controller.signal.aborted && credential === currentAiCredential();
    setLoading(true);
    setError('');
    try {
      const evidence = await getChatResultEvidence(context.scope, candidate, {signal: controller.signal});
      if (!current()) return;
      if (evidence.query.conversationId !== candidate.conversationId || evidence.query.turnId !== candidate.turnId ||
        evidence.query.candidate.executionId !== candidate.candidate.executionId ||
        evidence.query.candidate.kind !== candidate.candidate.kind) throw new Error('Candidate changed');
      setData(evidence);
    } catch {
      if (current()) setError('无法读取原回答或资料权限已变化。可以重新核对。');
    } finally {
      if (inFlight.current === controller) inFlight.current = null;
      if (current()) setLoading(false);
    }
  }

  useEffect(() => {
    void open();
    return () => {
      inFlight.current?.abort();
      inFlight.current = null;
    };
  }, [answerAvailable]);

  return <Flex vertical gap={4}>
    {loading && !articleMaterials && <Spin size="small" aria-label="正在读取回答来源"/>}
    {articleMaterials &&
      <ChatArticleHistory context={context} conversationId={candidate.conversationId} turnId={candidate.turnId}
                          evidence={data} evidenceLoading={loading} evidenceUnavailable={!!error}/>}
    {data && <>
      <details open>
        <summary>回答来源 · {data.sources.length} 项</summary>
        <Typography.Text type="secondary">助手 {data.assistant?.displayName ?? '无'} ·
          工具 {data.tools?.map(toolName).join('、') || '无'}</Typography.Text>
        {(!articleMaterials ? data.sources : data.sources.filter(source => source.resource.resourceType !== 'article')).map(source =>
          <Typography.Paragraph key={source.citationId}>
          {source.citationId} · {source.resource.resourceId} · {source.resource.version}
          {source.resource.rangeRef && ` · ${source.resource.rangeRef}`}
        </Typography.Paragraph>)}
        {data.truncations.map(item => <Typography.Paragraph key={item.selectionId}>
          {item.selectionId} · 省略 {item.omittedCharacters} 字符
        </Typography.Paragraph>)}
      </details>
      <Flex gap={8} wrap>
        {onRewrite &&
          <Button size="small" disabled={rewriteDisabled} onClick={() => onRewrite(data)}>准备仅改写此回答</Button>}

      </Flex>
    </>}
    {error &&
      <Alert type="warning" title={error} action={<Button size="small" onClick={() => void open()}>重试</Button>}/>}
  </Flex>;
}
