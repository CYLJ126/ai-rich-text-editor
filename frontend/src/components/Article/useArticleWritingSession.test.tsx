import {act, cleanup, renderHook, waitFor} from '@testing-library/react';
import {afterEach, beforeEach, describe, expect, it, vi} from 'vitest';
import {AiApiError} from '@/services/arte-ai/request';
import type {CommandReceipt} from '@/services/platform/workspaceTypes';
import {
  type ArticleDetail,
  getArticleWriteReceipt,
  type SaveReceipt,
  submitArticleWrite
} from '@/services/arte-article/writing';
import {articleRecoveryEntries, useArticleWritingSession} from './useArticleWritingSession';

vi.mock('@umijs/max', () => ({request: vi.fn()}));
vi.mock('@/services/arte-article/writing', () => ({
  getArticleWriteReceipt: vi.fn(),
  getWritingArticle: vi.fn(),
  submitArticleWrite: vi.fn(),
}));

const doc = (text?: string) => ({
  type: 'doc', content: [{
    type: 'paragraph', attrs: {nodeId: 'p1'}, content: text ? [{type: 'text', text}] : undefined,
  }]
});
const detail: ArticleDetail = {
  article: {
    scope: {tenantId: 'tenant', workspaceId: 'workspace'},
    articleId: 'article',
    title: '',
    author: 'alice',
    updatedBy: 'alice',
    articleVersion: 1,
    revisionNo: 1,
    updatedAt: '2026-11-11T00:00:00Z',
    cover: null
  },
  document: {schemaVersion: 'article-tiptap-v1', canonicalJson: JSON.stringify(doc())},
  metadata: {summary: '', cover: null, articleType: 'generic'}, editable: true, characterCount: 0,
};
const receipt = (version: number): CommandReceipt<SaveReceipt> => ({
  operationId: `operation-${version}`, status: 1, delivery: 0, resultVersion: version,
  acceptedAt: detail.article.updatedAt, completedAt: detail.article.updatedAt,
  value: {articleId: 'article', articleVersion: version, revisionNo: version, contentDigest: 'digest', noChange: false},
});
const send = vi.mocked(submitArticleWrite);
const lookup = vi.mocked(getArticleWriteReceipt);
const loadDocument = vi.fn();

describe('AC1 save and recovery', () => {
  beforeEach(() => {
    vi.resetAllMocks();
    const records = new Map<string, string>();
    vi.stubGlobal('localStorage', {
      get length() {
        return records.size;
      },
      key: (index: number) => [...records.keys()][index] ?? null,
      getItem: (key: string) => records.get(key) ?? null,
      setItem: (key: string, value: string) => records.set(key, value),
      removeItem: (key: string) => records.delete(key),
    });
  });
  afterEach(() => {
    cleanup();
    vi.unstubAllGlobals();
  });

  it('keeps typing after the in-flight snapshot and sends it using the returned version', async () => {
    let resolve!: (result: CommandReceipt<SaveReceipt>) => void;
    send.mockReturnValueOnce(new Promise<CommandReceipt<SaveReceipt>>(done => {
      resolve = done;
    }))
      .mockResolvedValueOnce(receipt(3));
    const {result} = renderHook(() => useArticleWritingSession('alice', detail, undefined, loadDocument));
    act(() => result.current.edit(doc('first')));
    act(() => {
      void result.current.save();
    });
    act(() => result.current.edit(doc('latest')));
    expect(send).toHaveBeenCalledTimes(1);
    await act(async () => {
      resolve(receipt(2));
    });
    expect(result.current.status).toBe('dirty');
    expect(result.current.model.json).toEqual(doc('latest'));
    await act(async () => {
      await result.current.save();
    });
    expect(send.mock.calls[1][0].body).toMatchObject({
      expectedVersion: 2, document: {json: doc('latest')},
    });
    expect(result.current.status).toBe('saved');
  });

  it.each([true, false])('reloads the frozen operation and resolves it using the original key (committed: %s)', async committed => {
    send.mockRejectedValueOnce(new TypeError('connection interrupted')).mockResolvedValueOnce(receipt(2));
    const initial = renderHook(() => useArticleWritingSession('alice', detail, undefined, loadDocument));
    act(() => initial.result.current.edit(doc('original')));
    await act(async () => {
      await initial.result.current.save();
    });
    act(() => initial.result.current.edit(doc('new input')));
    expect(initial.result.current.status).toBe('uncertain');
    const sent = send.mock.calls[0][0];
    initial.unmount();
    expect(articleRecoveryEntries('bob', detail.article)).toHaveLength(0);
    const [recovered] = articleRecoveryEntries('alice', detail.article);
    if (committed) lookup.mockResolvedValueOnce(receipt(2));
    else lookup.mockRejectedValueOnce(new AiApiError(404, {}));
    const {result} = renderHook(() => useArticleWritingSession('alice', detail, recovered, loadDocument));
    await waitFor(() => expect(result.current.status).toBe('dirty'));
    expect(lookup).toHaveBeenCalledWith(detail.article.scope, sent);
    expect(send).toHaveBeenCalledTimes(committed ? 1 : 2);
    if (!committed) expect(send.mock.calls[1][0]).toEqual(sent);
    expect(result.current.model.json).toEqual(doc('new input'));
    expect(result.current.model.articleVersion).toBe(2);
  });

  it('keeps unapplied Markdown as a local record without changing the formal document', () => {
    const {result, unmount} = renderHook(() => useArticleWritingSession('alice', detail, undefined, loadDocument));
    const markdown = {text: '# 待应用', base: detail.document.canonicalJson};
    act(() => result.current.setMarkdownRecovery(markdown));
    expect(result.current.model.dirty).toBe(false);
    unmount();
    expect(articleRecoveryEntries('alice', detail.article)[0].value.markdown).toEqual(markdown);
    expect(send).not.toHaveBeenCalled();
  });
});
