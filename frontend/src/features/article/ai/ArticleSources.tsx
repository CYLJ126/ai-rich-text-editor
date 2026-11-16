import {useEffect, useRef, useState} from 'react';
import type {AiScope, ModelResult} from '@/services/arte-ai/types';
import {type ArticleSourceExcerpt, readArticleSource,} from '@/services/arte-article/ai';

export default function ArticleSources({
                                         scope,
                                         sources,
                                       }: {
  scope: AiScope;
  sources: ModelResult['sources'];
}) {
  const [excerpt, setExcerpt] = useState<ArticleSourceExcerpt>();
  const [error, setError] = useState(false);
  const request = useRef<AbortController | undefined>(undefined);
  const identity = sources.map((source) => source.citationId).join(',');
  useEffect(() => {
    setExcerpt(undefined);
    setError(false);
    return () => request.current?.abort();
  }, [scope.tenantId, scope.workspaceId, identity]);

  if (!sources.length) return null;

  function open(reference: ModelResult['sources'][number]['resource']) {
    request.current?.abort();
    const controller = new AbortController();
    request.current = controller;
    setExcerpt(undefined);
    setError(false);
    void readArticleSource(scope, reference, {signal: controller.signal})
      .then(({body}) => {
        if (!controller.signal.aborted) setExcerpt(body.data);
      })
      .catch(() => {
        if (!controller.signal.aborted) setError(true);
      });
  }

  return (
    <details>
      <summary>实际来源（{sources.length}）</summary>
      <ul>
        {sources.map(({resource, citationId, excerptDigest}, index) => (
          <li key={`${citationId}:${excerptDigest}`}>
            <button
              type="button"
              className="underline"
              disabled={resource.resourceType !== 'article'}
              onClick={() => open(resource)}
            >
              资料 {index + 1} ·{' '}
              {resource.draftId ? '私有草稿' : `正式修订 ${resource.version}`}
            </button>
            {resource.rangeRef?.startsWith('@collection:') && (
              <span> · 集合成员版本 {resource.rangeRef.split(':').at(-1)}</span>
            )}
          </li>
        ))}
      </ul>
      {error && <div role="status">当前无法读取固定来源。</div>}
      {excerpt && (
        <div>
          <div>
            {excerpt.title} · 固定原文{excerpt.truncated ? '节选' : ''}
          </div>
          <blockquote className="tiny-scrollbar max-h-44 overflow-auto whitespace-pre-wrap border-l-2 pl-3">
            {excerpt.text}
          </blockquote>
          <button
            type="button"
            className="underline"
            onClick={() => setExcerpt(undefined)}
          >
            关闭原文
          </button>
        </div>
      )}
    </details>
  );
}
