import {Alert, Button, Checkbox, Flex, Select, Typography} from 'antd';
import {useEffect, useRef, useState} from 'react';
import type {ResourceSelection} from '@/services/arte-ai/chatCommands';
import type {AiScope} from '@/services/arte-ai/types';
import {applyArticleChatTrial, type ArticleTrialPreview, prepareArticleChatTrial} from '@/services/arte-article/ai';
import {getWritingCapabilities} from '@/services/arte-article/writing';
import type {ComposerMaterial} from './chatComposerDraft';
import type {ChatDraftSources} from './ChatSourcesPanel';
import ArticleChatQuestionField, {
  ArticleChatQuestionActions,
  ArticleChatQuestionFeedback,
  useArticleChatQuestion
} from './ArticleChatQuestionField';
import ChatSettingsCollapse from './ChatSettingsCollapse';

const materialKey = ({selection}: ComposerMaterial) =>
  JSON.stringify([selection.resourceId, selection.version, selection.draftId, selection.draftRevision, selection.rangeRef]);

export default function ArticleTrialPanel({scope, draft, onApply}: {
  scope: AiScope;
  draft: ChatDraftSources;
  onApply: (original: ComposerMaterial, selection: ResourceSelection) => boolean;
}) {
  const [enabled, setEnabled] = useState(false);
  const [choice, setChoice] = useState<string>();
  const eligible = draft.items.filter(({selection}) => selection.resourceType === 'article' &&
    (!selection.draftId || selection.rangeRef === '@retrieve-version-v1') &&
    Number.isSafeInteger(Number(selection.version)) && Number(selection.version) > 0);
  const article = eligible.find(item => materialKey(item) === choice) ?? eligible[0];
  const articleKey = article ? JSON.stringify(article.selection) : '';
  const questionField = useArticleChatQuestion(draft);
  const question = questionField.text.trim();
  const [result, setResult] = useState<ArticleTrialPreview>();
  const [checked, setChecked] = useState<number[]>([]);
  const [busy, setBusy] = useState<'search' | 'apply'>();
  const [problem, setProblem] = useState<string>();
  const [notice, setNotice] = useState<string>();
  const [expired, setExpired] = useState(false);
  const request = useRef<AbortController | undefined>(undefined);

  useEffect(() => {
    const controller = new AbortController();
    void getWritingCapabilities(controller.signal).then(({data}) => {
      if (!controller.signal.aborted) setEnabled(data.capabilities.chatPassageTrial === true);
    }).catch(() => {});
    return () => controller.abort();
  }, []);

  useEffect(() => {
    request.current?.abort();
    setBusy(undefined);
    setResult(undefined);
    setChecked([]);
    setProblem(undefined);
    return () => request.current?.abort();
  }, [articleKey, question]);

  useEffect(() => {
    setExpired(false);
    if (!result) return;
    const timer = window.setTimeout(() => setExpired(true), Math.max(0, Date.parse(result.expiresAt) - Date.now()));
    return () => window.clearTimeout(timer);
  }, [result]);

  if (!enabled || !article) return null;
  const selectedEstimate = result?.evidence.filter(item => checked.includes(item.index))
    .reduce((total, item) => total + (item.estimatedInputTokens ?? 0), 0) ?? 0;
  const target = {scope, conversationId: draft.conversationId,
    articleId: article.selection.resourceId, revision: Number(article.selection.version),
    ...(article.selection.rangeRef?.startsWith('@md1:chapter:') ? {chapter: article.selection.rangeRef.slice('@md1:chapter:'.length)} : {}),
    ...(article.selection.rangeRef === '@retrieve-version-v1' ? {
      retained: true, draftId: article.selection.draftId, draftRevision: article.selection.draftRevision,
    } : {})};

  async function operate(kind: 'search' | 'apply') {
    request.current?.abort();
    const controller = new AbortController();
    request.current = controller;
    setBusy(kind);
    setProblem(undefined);
    setNotice(undefined);
    try {
      if (kind === 'search') {
        setResult(undefined);
        setChecked([]);
        const {body: {data}} = await prepareArticleChatTrial(target, question, controller.signal);
        if (!controller.signal.aborted) setResult(data);
      } else if (result && article) {
        const {body: {data}} = await applyArticleChatTrial(target, result.token, checked, controller.signal);
        if (!controller.signal.aborted) {
          if (onApply(article, data)) setNotice('所选片段已加入待发送资料。');
          else setProblem('待发送资料已变更，请重新选择。');
        }
      }
    } catch (error) {
      if (!controller.signal.aborted) setProblem(error instanceof Error ? error.message : '资料操作失败，请重试。');
    } finally {
      if (!controller.signal.aborted) setBusy(undefined);
    }
  }

  return <ChatSettingsCollapse compact items={[{
    key: 'trial', label: '试检索', children:
      <Flex vertical gap={8}>
      {eligible.length > 1 ? <Select aria-label="试检索文章" value={materialKey(article)}
                                    options={eligible.map(item => ({value: materialKey(item), label: item.label}))}
                                    onChange={setChoice}/>
        : <Typography.Text>{article.label} · 修订 {target.revision}</Typography.Text>}
        <ArticleChatQuestionField label="试检索查询词" maxLength={16000} question={questionField}/>
        <ArticleChatQuestionActions question={questionField}>
          <Button size="small" style={{flex: 1}} loading={busy === 'search'} disabled={!question || busy === 'apply'}
                  onClick={() => void operate('search')}>开始试检索</Button>
        </ArticleChatQuestionActions>
        <ArticleChatQuestionFeedback question={questionField}/>
      {problem && <Alert type="warning" title={problem}/>}
      {notice && <Typography.Text role="status">{notice}</Typography.Text>}
      {result && <>
        <Typography.Text type="secondary">
          命中 {result.evidence.length} 项 · Top {result.topK} · {expired ? '结果已过期' :
          `有效至 ${new Date(result.expiresAt).toLocaleTimeString()}`}
        </Typography.Text>
        {!draft.model && <Typography.Text type="secondary">选择模型后可对照输入额度。</Typography.Text>}
        {!!draft.model && selectedEstimate > 0 &&
          <Typography.Text type={selectedEstimate > draft.model.maxInputTokens ? 'danger' : 'secondary'}>
            已勾选资料约 {selectedEstimate} Token，会话输入上限 {draft.model.maxInputTokens} Token。完整输入以正式预检为准。
          </Typography.Text>}
        {result.evidence.length === 0 && <Typography.Text>未找到足够相关的段落。</Typography.Text>}
        {result.evidence.map(item => <Flex key={item.index} vertical gap={4}>
          <Checkbox disabled={expired} checked={checked.includes(item.index)} onChange={event =>
            setChecked(values => event.target.checked ? [...values, item.index] : values.filter(index => index !== item.index))}>
            片段 {item.index + 1} · {item.characters} 字符
          </Checkbox>
          <details>
            <summary>查看 Markdown 摘录</summary>
            <Typography.Paragraph style={{whiteSpace: 'pre-wrap', overflowWrap: 'anywhere'}}>{item.markdown}</Typography.Paragraph>
          </details>
        </Flex>)}
        {!!result.evidence.length && <Button size="small" type="primary" loading={busy === 'apply'}
                                            disabled={!draft.canApplyTrial || expired || !checked.length}
                                            onClick={() => void operate('apply')}>加入待发送资料</Button>}
      </>}
      </Flex>,
  }]}/>;
}
