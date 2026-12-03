import React, {memo, useLayoutEffect} from 'react';
import Markdown from 'react-markdown';
import remarkGfm from 'remark-gfm';
import {markChatDomCommit} from '@/services/arte-ai/latency';
import ChatCopyButton from './ChatCopyButton';

function CodeBlock({children, ...props}: React.ComponentProps<'pre'>) {
  const child = React.isValidElement<{ children?: React.ReactNode }>(children) ? children.props.children : children;
  return <div className="ai-code">
    <ChatCopyButton text={String(child ?? '')} label="复制代码"/>
    <pre {...props}>{children}</pre>
  </div>;
}

const components = {pre: CodeBlock};
export default memo(function MarkdownText({text, invocationId}: {
  text: string;
  streaming?: boolean;
  invocationId?: string
}) {
  const hasText = text.length > 0;
  useLayoutEffect(() => {
    if (invocationId && hasText) return markChatDomCommit(invocationId);
    return undefined;
  }, [invocationId, hasText]);
  // 流式状态已在会话层按帧合并，此处直接绘制，避免再等待一帧或持续取消重排。
  return <div className="ai-markdown"><Markdown skipHtml remarkPlugins={[remarkGfm]}
                                                   components={components}>{text}</Markdown></div>;
});
