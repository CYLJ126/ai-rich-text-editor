import {type ComponentProps, memo, useEffect, useId, useState} from 'react';
import type {ExtraProps} from 'react-markdown';
import ChatCopyButton from './ChatCopyButton';

const loadHighlighter = () => import('highlight.js');
const loadMermaid = () => import('mermaid/dist/mermaid.esm.min.mjs');
let diagramEngine: ReturnType<typeof loadMermaid> | undefined;

const CodePresentation = memo(function CodePresentation({code, language, codeClass, ready, ...props}: {
  code: string;
  language: string;
  codeClass?: string;
  ready: boolean;
} & Omit<ComponentProps<'pre'>, 'children'>) {
  const id = useId().replace(/[^a-z0-9-]/gi, '');
  const [enhanced, setEnhanced] = useState<{ code: string; language: string; html: string }>();
  useEffect(() => {
    // Never parse an ever-growing code block or run markup work in React's render.
    if (!ready || !language || !code.trim() || code.length > 50_000) return;
    let cancelled = false;

    async function enhance() {
      try {
        let html: string;
        if (language === 'mermaid') {
          // This bundle has its own config, separate from the article editor.
          diagramEngine ??= loadMermaid().then(module => {
            const mermaid = module.default;
            mermaid.initialize({
              startOnLoad: false, securityLevel: 'strict', htmlLabels: false, suppressErrorRendering: true,
              secure: [...(mermaid.mermaidAPI.defaultConfig.secure ?? []), 'htmlLabels', 'suppressErrorRendering'],
            });
            return module;
          }).catch(error => {
            diagramEngine = undefined;
            throw error;
          });
          const {default: mermaid} = await diagramEngine;
          if (cancelled) return;
          html = (await mermaid.render(`ai-diagram-${id}`, code)).svg;
        } else {
          const {default: hljs} = await loadHighlighter();
          if (cancelled || !hljs.getLanguage(language)) return;
          html = hljs.highlight(code, {language, ignoreIllegals: true}).value;
        }
        if (!cancelled) setEnhanced({code, language, html});
      } catch {
        // The original source remains readable and copyable.
      }
    }

    const idle = typeof window.requestIdleCallback === 'function';
    const handle = idle
      ? window.requestIdleCallback(() => void enhance(), {timeout: 600})
      : window.setTimeout(() => void enhance(), 0);
    return () => {
      cancelled = true;
      if (idle) window.cancelIdleCallback(handle);
      else window.clearTimeout(handle);
    };
  }, [code, language, id, ready]);

  const rendered = ready && enhanced?.code === code && enhanced.language === language ? enhanced.html : undefined;
  const diagram = language === 'mermaid' && rendered;
  const raw = <code className={codeClass}>{code}</code>;
  return <div className="ai-code">
    <ChatCopyButton text={code} label="复制代码"/>
    {diagram ? <>
      {/* SVG image mode prevents the chart from navigating or running active content. */}
      <div className="ai-code-diagram">
        <img alt="Mermaid 图表" src={`data:image/svg+xml;charset=utf-8,${encodeURIComponent(diagram)}`}/>
      </div>
      <details className="ai-code-source">
        <summary>查看源码</summary>
        <pre {...props}>{raw}</pre>
      </details>
    </> : <pre {...props} className={rendered ? 'ai-highlighted-code' : props.className}>
      {rendered ? <code className={`hljs ${codeClass ?? ''}`} dangerouslySetInnerHTML={{__html: rendered}}/> : raw}
    </pre>}
  </div>;
});

export default function ChatMarkdownCode({source, streaming, node, children, ...props}: {
  source: string;
  streaming: boolean;
} & ComponentProps<'pre'> & ExtraProps) {
  const element = node?.children[0];
  if (element?.type !== 'element' || element.tagName !== 'code') return <pre {...props}>{children}</pre>;
  const classes = Array.isArray(element.properties.className) ? element.properties.className : [];
  const language = String(classes.find(name => String(name).startsWith('language-')) ?? '').slice(9).toLowerCase();
  const code = element.children.map(child => child.type === 'text' ? child.value : '').join('');
  const start = node?.position?.start.offset;
  const end = node?.position?.end.offset;
  let ready = !streaming && language !== 'mermaid';
  if (!ready && language && start !== undefined && end !== undefined) {
    const opener = /(`{3,}|~{3,})[^\r\n]*[\r\n]/y;
    opener.lastIndex = start;
    const fence = opener.exec(source);
    if (fence && (!streaming || /[\r\n]/.test(source[end] ?? ''))) {
      const lineStart = Math.max(source.lastIndexOf('\n', end - 1), source.lastIndexOf('\r', end - 1)) + 1;
      const closing = lineStart >= opener.lastIndex ? /^[\t >]*(`+|~+)[\t ]*$/.exec(source.slice(lineStart, end))?.[1] : undefined;
      ready = !!closing && closing[0] === fence[1][0] && closing.length >= fence[1].length;
    }
  }
  return <CodePresentation code={code} language={language} codeClass={classes.length ? classes.join(' ') : undefined}
                           ready={ready} {...props}/>;
}
