import {Alert, Button, Flex, Tag, Typography} from 'antd';
import type {ChatPreview, ChatResultCandidate, ResourceSelection} from '@/services/arte-ai/chatCommands';
import type {ComposerMaterial} from './chatComposerDraft';
import ChatResultActions from './ChatResultActions';
import type {BrowserContext} from './storage';
import ArticleTrialPanel from './ArticleTrialPanel';
import ArticleAutoPanel from './ArticleAutoPanel';
import type {ChatTestConfig} from './config';

export const CHAT_SOURCES_TAB_LABEL = '资料引用';

export interface ChatDraftSources {
  conversationId: string;
  items: ComposerMaterial[];
  preparing: boolean;
  awaitingReceipt: boolean;
  preview?: ChatPreview;
  question?: string;
  canApplyTrial?: boolean;
  onApplyTrial?: (original: ComposerMaterial, selection: ResourceSelection) => boolean;
  draftRevision?: string;
  model?: ChatTestConfig;
  autoSelected?: boolean;
}

export interface ChatSourcesView {
  candidate: ChatResultCandidate;
  preview?: ChatPreview;
}

export default function ChatSourcesPanel({context, conversationId, draft, result, onReturnToDraft}: {
  context: BrowserContext;
  conversationId?: string;
  draft?: ChatDraftSources;
  result?: ChatSourcesView;
  onReturnToDraft: () => void;
}) {
  if (!conversationId) return <Typography.Text type="secondary">打开会话后查看聊天资料。</Typography.Text>;
  const selected = result?.candidate.conversationId === conversationId ? result : undefined;
  const current = draft?.conversationId === conversationId ? draft : undefined;
  const plan = selected ? selected.preview : current?.preview;
  return <Flex vertical gap={10}>
    <Flex align="center" justify="space-between" gap={8}>
      <Typography.Text strong>{selected ? '所选回答资料' : '本轮草稿资料'}</Typography.Text>
      {selected && <Button size="small" onClick={onReturnToDraft}>返回草稿资料</Button>}
    </Flex>
    {selected ? <ChatResultActions key={JSON.stringify(selected.candidate)} context={context}
                                   candidate={selected.candidate} articleMaterials toolName={tool => tool.id}/>
      : <>
        {current?.awaitingReceipt
          ? <Alert type="warning" title="发送状态待核对" description="在消息列表核对原发送回执。"/>
          : current?.preparing && <Typography.Text role="status">正在准备资料…</Typography.Text>}
        {current?.items.length ? current.items.map(({label, selection}) =>
          <Tag key={JSON.stringify(selection)} style={{alignSelf: 'flex-start', maxWidth: '100%', whiteSpace: 'normal'}}>
            {label}
          </Tag>) : <Typography.Text type="secondary">请在输入区添加或改选资料。</Typography.Text>}
        {current?.onApplyTrial && <ArticleTrialPanel key={conversationId} scope={context.scope} draft={current}
                                                    onApply={current.onApplyTrial}/>}
        {current?.onApplyTrial && <ArticleAutoPanel context={context} draft={current} onApply={current.onApplyTrial}/>}
      </>}
    {!!plan?.materials?.coverage.length && <>
      <Typography.Text strong>{current?.autoSelected && !selected ? '资料已准备' : '预检计划'}</Typography.Text>
      <Typography.Text type="secondary">输入 {plan.inputTokens} / {plan.maxInputTokens} Token</Typography.Text>
      {current?.autoSelected && !selected &&
        <Typography.Text type="secondary">回答费用上限 {plan.fees.map(fee => `${fee.amount} ${fee.currency}`).join('、')}</Typography.Text>}
      {!selected && current?.items.some(({selection}) => selection.rangeRef === '@retrieve-plus-v1' &&
        !plan.materials?.included.some(({resource}) => resource.resourceId === selection.resourceId &&
          resource.rangeRef?.startsWith('@md1:evidence:'))) &&
        <Typography.Text type="secondary">本轮未选入相关段落补充，保留指定范围。</Typography.Text>}
      {plan.materials.coverage.map(({reference, citationId, includedCharacters, omittedCharacters, previewText}) =>
        <details key={JSON.stringify(reference)}>
          <summary>{citationId ? `${citationId} · 已选入` : '未选入'} · 修订 {reference.version}</summary>
          <Typography.Text type="secondary">选入 {includedCharacters} 字符，省略 {omittedCharacters} 字符</Typography.Text>
          {previewText && <Typography.Paragraph style={{whiteSpace: 'pre-wrap', overflowWrap: 'anywhere'}}>
            {previewText}
          </Typography.Paragraph>}
        </details>)}
    </>}
  </Flex>;
}
