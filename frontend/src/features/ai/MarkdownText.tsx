import React, {memo, useLayoutEffect} from 'react';
import Markdown from 'react-markdown';
import remarkGfm from 'remark-gfm';
import {type StreamTextMode, useStreamText} from '@/hooks/useStreamText';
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
const MarkdownBlock = memo(function MarkdownBlock({text}: { text: string }) {
  return <Markdown skipHtml remarkPlugins={[remarkGfm]} components={components}>{text}</Markdown>;
});

// Consecutive single-line prose paragraphs and ATX headings are safe to reuse once
// a blank line closes them. Keep reference links, tables, lists and other syntax
// together in the remaining source so the Markdown parser can resolve them.
function MarkdownBody({text}: { text: string }) {
  const blocks: React.ReactNode[] = [];
  let start = 0;
  for (const separator of text.matchAll(/\r?\n[ \t]*\r?\n(?:[ \t]*\r?\n)*/g)) {
    const paragraph = text.slice(start, separator.index);
    if (!/^(?:#{1,6}[ \t]+)?\p{L}[^\r\n\[\]<|]*$/u.test(paragraph)) break;
    blocks.push(<MarkdownBlock key={start} text={paragraph}/>);
    start = separator.index + separator[0].length;
  }
  return <>{blocks}{start < text.length && <MarkdownBlock key={start} text={text.slice(start)}/>}</>;
}

const MarkdownText = memo(function MarkdownText({text, invocationId}: {
  text: string;
  invocationId?: string
}) {
  const hasText = text.length > 0;
  useLayoutEffect(() => {
    if (invocationId && hasText) return markChatDomCommit(invocationId);
    return undefined;
  }, [invocationId, hasText]);
  return <div className="ai-markdown"><MarkdownBody text={text}/></div>;
});

export default MarkdownText;

export const StreamingMarkdownText = memo(function StreamingMarkdownText({
                                                                           text,
                                                                           mode = 'streaming',
                                                                           invocationId,
                                                                           displayed
                                                                         }: {
  text: string;
  mode?: StreamTextMode;
  invocationId?: string;
  displayed?: React.RefObject<{ id: string; text: string } | null>;
}) {
  const previous = displayed?.current;
  const visible = useStreamText(text, mode, previous?.id === invocationId ? previous?.text : undefined);
  useLayoutEffect(() => {
    if (displayed && invocationId) displayed.current = {id: invocationId, text: visible};
  }, [displayed, invocationId, visible]);
  return <MarkdownText text={visible} invocationId={invocationId}/>;
});
