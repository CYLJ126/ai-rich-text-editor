import {createContext, type ReactNode, useCallback, useEffect, useId, useMemo, useRef, useState} from 'react';
import type {ElementContent, Root, RootContent} from 'hast';
import {type ChatResultCandidate, getChatResultEvidence} from '@/services/arte-ai/chatCommands';
import {currentAiCredential} from '@/services/arte-ai/request';
import type {AiScope, ResourceRef} from '@/services/arte-ai/types';
import {type ArticleSourceExcerpt, readArticleSource} from '@/services/arte-article/ai';

type Source = { citationId: string; resource: ResourceRef };

export const ChatCitations = createContext<{
  numbers: ReadonlyMap<string, number>;
  open: (id: string) => void;
} | null>(null);

const marker = /\[([^\[\]\r\n]{1,256})\]|【([^【】\r\n]{1,256})】/g;
const potentialCitation = /\[[\w.:-]{1,256}\](?![(:])|【[^【】\r\n]{1,256}】/;

export function rehypeChatCitations(numbers: ReadonlyMap<string, number>) {
  return (tree: Root, file: { toString(): string }) => {
    const source = file.toString();

    function visit<N extends RootContent>(children: N[]): N[] {
      return children.flatMap(child => {
        if (child.type === 'element' && !['a', 'code', 'pre', 'button'].includes(child.tagName) &&
          !child.properties['data-chat-math']) {
          child.children = visit<ElementContent>(child.children);
        }
        if (child.type !== 'text' || (!child.value.includes('[') && !child.value.includes('【'))) return [child];
        const replacements: ElementContent[] = [];
        const raw = source.slice(child.position?.start.offset, child.position?.end.offset);
        let rawOffset = 0;
        let start = 0;
        for (const match of child.value.matchAll(marker)) {
          const id = match[1] ?? match[2];
          const rawIndex = raw.indexOf(match[0], rawOffset);
          if (rawIndex === -1) continue;
          rawOffset = rawIndex + match[0].length;
          let escapeStart = rawIndex;
          while (raw[escapeStart - 1] === '\\') escapeStart--;
          if ((rawIndex - escapeStart) % 2 !== 0) continue;
          const number = numbers.get(id);
          if (number === undefined) continue;
          if (match.index > start) replacements.push({type: 'text', value: child.value.slice(start, match.index)});
          replacements.push({
            type: 'element', tagName: 'span', properties: {'data-chat-citation': id},
            children: [{type: 'text', value: `[${number}]`}],
          });
          start = match.index + match[0].length;
        }
        if (!start) return [child];
        if (start < child.value.length) replacements.push({type: 'text', value: child.value.slice(start)});
        return replacements as N[];
      });
    }

    tree.children = visit(tree.children);
  };
}

export default function ChatMarkdownCitations({scope, sources, candidate, text = '', children}: {
  scope: AiScope;
  sources?: readonly Source[];
  candidate?: ChatResultCandidate;
  text?: string;
  children: ReactNode;
}) {
  const {tenantId, workspaceId} = scope;
  const conversationId = candidate?.conversationId;
  const turnId = candidate?.turnId;
  const executionId = candidate?.candidate.executionId;
  const kind = candidate?.candidate.kind;
  const shouldRead = !sources?.length && potentialCitation.test(text);
  const credential = currentAiCredential();
  const evidenceKey = JSON.stringify([tenantId, workspaceId, conversationId, turnId, executionId, kind]);
  const [evidence, setEvidence] = useState<{
    key: string;
    credential: typeof credential;
    sources: readonly Source[]
  }>();
  const [selection, setSelection] = useState<{
    source: Source;
    number: number;
    key: string;
    credential: typeof credential
  }>();
  const [excerpt, setExcerpt] = useState<{ selection: typeof selection; value?: ArticleSourceExcerpt }>();
  const titleId = useId();
  const detail = useRef<HTMLElement>(null);

  useEffect(() => {
    if (!shouldRead || !conversationId || !turnId || !executionId || !kind) return;
    const controller = new AbortController();
    const query = {conversationId, turnId, candidate: {executionId, kind}};
    void getChatResultEvidence({tenantId, workspaceId}, query, {signal: controller.signal}).then(value => {
      if (controller.signal.aborted || credential !== currentAiCredential()) return;
      const result = value.query;
      if (result.conversationId === conversationId && result.turnId === turnId &&
        result.candidate.executionId === executionId && result.candidate.kind === kind) {
        setEvidence({
          key: evidenceKey, credential, sources: value.sources.map(({citationId, resource}) => ({
            citationId, resource: {...resource, draftId: resource.draftId ?? null, rangeRef: resource.rangeRef ?? null},
          }))
        });
      }
    }).catch(() => {
    });
    return () => controller.abort();
  }, [tenantId, workspaceId, conversationId, turnId, executionId, kind, shouldRead, credential, evidenceKey]);

  const available = sources?.length ? sources :
    shouldRead && evidence?.key === evidenceKey && evidence.credential === credential ? evidence.sources : undefined;
  const numbers = useMemo(() => new Map(available?.map((source, index) => [source.citationId, index + 1])), [available]);
  const open = useCallback((id: string) => {
    const number = numbers.get(id);
    const source = number && available?.[number - 1];
    if (source && number) setSelection({source, number, key: evidenceKey, credential});
  }, [available, numbers, evidenceKey, credential]);
  const citations = useMemo(() => numbers.size ? {numbers, open} : null, [numbers, open]);
  const selected = selection?.key === evidenceKey && selection.credential === credential &&
  available?.includes(selection.source) ? selection : undefined;

  useEffect(() => {
    if (!selected) return;
    detail.current?.focus();
    if (selected.source.resource.resourceType !== 'article') return;
    const controller = new AbortController();
    const current = () => !controller.signal.aborted && credential === currentAiCredential();
    void readArticleSource({tenantId, workspaceId}, selected.source.resource, {signal: controller.signal})
      .then(({body}) => {
        if (current()) setExcerpt({selection: selected, value: body.data});
      })
      .catch(() => {
        if (current()) setExcerpt({selection: selected});
      });
    return () => controller.abort();
  }, [selected, tenantId, workspaceId, credential]);

  return <ChatCitations.Provider value={citations}>
    {children}
    {selected && <section aria-labelledby={titleId} className="ai-chat-citation-detail" ref={detail} tabIndex={-1}>
      <strong id={titleId}>来源 {selected.number}</strong>
      {selected.source.resource.resourceType === 'article' ? (
        excerpt?.selection !== selected ? <div role="status">正在读取固定来源…</div> :
          excerpt.value ? <>
            <div>{excerpt.value.title} · 固定原文{excerpt.value.truncated ? '节选' : ''}</div>
            <blockquote>{excerpt.value.text}</blockquote>
          </> : <div role="status">当前无法读取固定来源。</div>
      ) : <div>{selected.source.resource.resourceId} · {selected.source.resource.version}</div>}
      <button type="button" className="ai-chat-citation" onClick={() => setSelection(undefined)}>关闭来源</button>
    </section>}
  </ChatCitations.Provider>;
}
