import {
  createContext,
  memo,
  type ReactNode,
  type RefObject,
  useContext,
  useEffect,
  useId,
  useLayoutEffect,
  useMemo,
  useState
} from 'react';
import Markdown, {type Components} from 'react-markdown';
import remarkGfm from 'remark-gfm';
import {type StreamTextMode, useStreamText} from '@/hooks/useStreamText';
import {markChatDomCommit} from '@/services/arte-ai/latency';
import 'katex/dist/katex.min.css';
import ChatMarkdownCode from './ChatMarkdownCode';
import {ChatCitations, rehypeChatCitations} from './ChatMarkdownCitations';
import remarkChatMath from './remarkChatMath';

const MathFormula = memo(function MathFormula({latex, display, source}: {
  latex: string;
  display: boolean;
  source: string
}) {
  const [result, setResult] = useState<{ latex: string; display: boolean; html: string }>();
  useEffect(() => {
    let cancelled = false;
    if (latex.length <= 8_000) {
      void import('@/components/Article/extension/MathFormula/renderMathFormula')
        .then(({renderMathFormula}) => {
          if (cancelled) return;
          const {html} = renderMathFormula(latex, {displayMode: display, trust: false, maxSize: 25});
          if (html) setResult({latex, display, html});
        }).catch(() => {
        });
    }
    return () => {
      cancelled = true;
    };
  }, [latex, display]);
  return result?.latex === latex && result.display === display
    ? <span className={display ? 'ai-chat-math-display' : undefined} dangerouslySetInnerHTML={{__html: result.html}}/>
    : <span>{source}</span>;
});

const remarkPlugins = [remarkGfm, remarkChatMath];
const BlockContext = createContext({source: '', streaming: false, footnoteLabel: ''});
const components: Components = {
  pre: function Pre(props) {
    const {source, streaming} = useContext(BlockContext);
    return <ChatMarkdownCode source={source} streaming={streaming} {...props}/>;
  },
  h2: function Heading({node: _node, id, ...props}) {
    const {footnoteLabel} = useContext(BlockContext);
    return <h2 {...props} id={id === 'footnote-label' ? footnoteLabel : id}/>;
  },
  a: function Link({node, href, ...props}) {
    const {footnoteLabel} = useContext(BlockContext);
    const forward = node?.properties.dataFootnoteRef === true;
    const back = node?.properties.dataFootnoteBackref !== undefined;
    if (!(forward || back) || !href?.startsWith('#')) {
      const opensTab = !!href && !href.startsWith('#');
      return <a {...props} href={href} target={opensTab ? '_blank' : undefined}
                rel={opensTab ? 'noopener noreferrer' : undefined}/>;
    }
    return <a {...props} href={href} aria-describedby={forward ? footnoteLabel : undefined}
              title={back ? '返回正文中的脚注标记' : '查看脚注'}
              onClick={event => {
                if (event.button !== 0 || event.metaKey || event.ctrlKey || event.shiftKey || event.altKey) return;
                const target = event.currentTarget.ownerDocument.getElementById(href.slice(1));
                if (!target) return;
                event.preventDefault();
                if (target.tabIndex < 0) target.tabIndex = -1;
                target.focus({preventScroll: true});
                target.scrollIntoView({block: 'nearest'});
              }}/>;
  },
  span: function Span({node, children, ...props}) {
    const citations = useContext(ChatCitations);
    const math = node?.properties['data-chat-math'];
    const latex = node?.properties['data-latex'];
    if (typeof latex === 'string' && (math === 'display' || math === 'inline')) {
      return <MathFormula latex={latex} display={math === 'display'} source={String(children)}/>;
    }
    const citation = node?.properties['data-chat-citation'];
    if (typeof citation === 'string' && citations?.numbers.has(citation)) {
      return <button type="button" className="ai-chat-citation"
                     aria-label={`查看来源 ${citations.numbers.get(citation)}`}
                     onClick={() => citations.open(citation)}>{children}</button>;
    }
    return <span {...props}>{children}</span>;
  },
};

const MarkdownBlock = memo(function MarkdownBlock({text, streaming}: { text: string; streaming: boolean }) {
  const citations = useContext(ChatCitations);
  const id = useId();
  const prefix = `arte-chat-${id.replace(/[^a-z0-9_-]/gi, '')}-`;
  const block = useMemo(() => ({
    source: text,
    streaming,
    footnoteLabel: `${prefix}footnote-label`
  }), [text, streaming, prefix]);
  return <BlockContext.Provider value={block}>
    <Markdown skipHtml remarkPlugins={remarkPlugins} components={components}
              remarkRehypeOptions={{
                clobberPrefix: prefix,
                footnoteLabel: '脚注',
                footnoteBackLabel: '返回正文中的脚注标记'
              }}
              rehypePlugins={citations ? [[rehypeChatCitations, citations.numbers]] : undefined}>{text}</Markdown>
  </BlockContext.Provider>;
});

// Consecutive single-line prose paragraphs and ATX headings are safe to reuse once
// a blank line closes them. Keep reference links, tables, lists and other syntax
// together in the remaining source so the Markdown parser can resolve them.
function MarkdownBody({text, streaming}: { text: string; streaming: boolean }) {
  const blocks: ReactNode[] = [];
  let start = 0;
  for (const separator of text.matchAll(/\r?\n[ \t]*\r?\n(?:[ \t]*\r?\n)*/g)) {
    const paragraph = text.slice(start, separator.index);
    if (!/^(?:#{1,6}[ \t]+)?\p{L}[^\r\n\[\]<|]*$/u.test(paragraph)) break;
    blocks.push(<MarkdownBlock key={start} text={paragraph} streaming={false}/>);
    start = separator.index + separator[0].length;
  }
  return <>{blocks}{start < text.length &&
    <MarkdownBlock key={start} text={text.slice(start)} streaming={streaming}/>}</>;
}

const MarkdownText = memo(function MarkdownText({text, invocationId, streaming = false, className = 'ai-markdown'}: {
  text: string;
  invocationId?: string;
  streaming?: boolean;
  className?: string;
}) {
  const hasText = text.length > 0;
  useLayoutEffect(() => {
    if (invocationId && hasText) return markChatDomCommit(invocationId);
    return undefined;
  }, [invocationId, hasText]);
  return <div className={className}><MarkdownBody text={text} streaming={streaming}/></div>;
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
  displayed?: RefObject<{ id: string; text: string } | null>;
}) {
  const previous = displayed?.current;
  const visible = useStreamText(text, mode, previous?.id === invocationId ? previous?.text : undefined);
  useLayoutEffect(() => {
    if (displayed && invocationId) displayed.current = {id: invocationId, text: visible};
  }, [displayed, invocationId, visible]);
  return <MarkdownText text={visible} invocationId={invocationId} streaming={mode !== 'complete'}/>;
});
