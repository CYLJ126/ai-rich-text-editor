import {_rs as notifySplitterResize} from '@rc-component/resize-observer/lib/utils/observerUtil';
import {act, cleanup, fireEvent, render, screen, waitFor, within} from '@testing-library/react';
import {Editor, type JSONContent} from '@tiptap/core';
import {request} from '@umijs/max';
import {App, ConfigProvider} from 'antd';
import {afterEach, beforeEach, describe, expect, it, vi} from 'vitest';
import {readValue, storageKey, writeValue} from '@/features/ai/storage';
import ArticleWritingPage from '@/pages/Writing/BasicWriting/ArticleWritingPage';
import {type ChatModelOption, discoverChatOptions, getInvocationSnapshot} from '@/services/arte-ai';
import {AiApiError} from '@/services/arte-ai/request';
import {transferArticleImage} from '@/services/arte-article/ai';
import {ARTICLE_SCHEMA, articleRecoveryKey} from '@/services/arte-article/contract';
import {
  type Anchor,
  collaborationWrite,
  copyAttachmentsForPaste,
  deliveryRequest,
  digest,
  type Discussion,
  readAttachment,
  readIndependentAttachment,
  uploadAttachment,
} from '@/services/arte-article/collaboration';
import {
  getArticleTagBindings,
  getTagNode,
  listTagChildren,
  setArticleTagBindings
} from '@/services/platform/resourceTags';
import {getTags, organizationWrite} from '@/services/arte-article/organization';
import {
  getModelUsageChecks,
  getModelUsagePreparation,
  type ModelUsagePreparation,
  prepareModelUsage
} from '@/services/platform/modelUsage';
import {
  type ArticleDetail,
  type ArticleDraft,
  articlePost,
  type DraftReceipt,
  getArticleWriteReceipt,
  getWritingArticle,
  getWritingDraft,
  getWritingDrafts,
  getWritingHistory,
  getWritingRevision,
  locateWritingArticle,
  type RevisionSummary,
  type SaveReceipt,
  submitArticleWrite
} from '@/services/arte-article/writing';
import {LayoutMenuContextProvider} from '@/contexts/LayoutMenuContext';
import {QueryClient, QueryClientProvider} from '@tanstack/react-query';
import type {CommandReceipt} from '@/services/platform/workspaceTypes';
import ClipboardUtil from '@/utils/ClipboardUtil';
import {type ArticleNavigationRef, ArticleSidebarLayout, useCatalogTitle} from './ArticleSidebarLayout';
import {ArticleWritingEditor} from './ArticleWritingEditor';
import {ArticleAttachmentClipboard} from './extension/articleAttachmentClipboard';
import {articleV1Extensions} from './extension/articleV1Extensions';
import {toggleLink} from './extension/MyLink';
import {slashCommandPluginKey} from './extension/slash-command';
import {articleRecoveryEntries} from './useArticleWritingSession';

const diff = vi.hoisted(() => ({
  failToLoad: false,
  revealOriginal: vi.fn(),
  revealModified: vi.fn(),
}));
vi.mock('@monaco-editor/react', async () => {
  const {useEffect} = await import('react');
  return {
    loader: {init: () => Object.assign(diff.failToLoad ? Promise.reject(new Error('CDN unavailable')) : Promise.resolve(), {cancel: vi.fn()})},
    DiffEditor: ({original, modified, onMount, options}: import('@monaco-editor/react').DiffEditorProps) => {
      useEffect(() => {
        if (diff.failToLoad || !onMount) return;
        onMount({
          getLineChanges: () => original === modified ? [] : [
            {originalStartLineNumber: 0, modifiedStartLineNumber: 1},
            {originalStartLineNumber: 4, modifiedStartLineNumber: 6},
          ],
          onDidUpdateDiff: () => ({dispose: vi.fn()}),
          getModel: () => null,
          setModel: vi.fn(),
          getOriginalEditor: () => ({revealLineInCenter: diff.revealOriginal}),
          getModifiedEditor: () => ({revealLineInCenter: diff.revealModified}),
        } as unknown as Parameters<typeof onMount>[0], {} as Parameters<typeof onMount>[1]);
      }, [original, modified, onMount]);
      return <div data-testid="monaco-diff" data-inline={options?.useInlineViewWhenSpaceIsLimited}>
        <pre>{original}</pre>
        <pre>{modified}</pre>
      </div>;
    },
  };
});

vi.mock('@umijs/max', () => ({request: vi.fn(), history: {listen: vi.fn()}, useModel: () => ({})}));
vi.mock('./extension/canvas/ArticleWhiteboardPrototype', () => ({
  ArticleWhiteboardPrototype: ({onClose}: { onClose: () => void }) =>
    <div role="dialog" aria-label="手绘白板原型"><p>本机白板工作区</p>
      <button onClick={onClose}>返回文章</button>
    </div>,
}));
vi.mock('@/services/arte-ai', async original => ({
  ...await original<typeof import('@/services/arte-ai')>(),
  discoverChatOptions: vi.fn(async () => ({body: {data: {modelOptions: []}}})),
  getInvocationSnapshot: vi.fn(), watchInvocation: vi.fn().mockResolvedValue(undefined),
}));
vi.mock('@/services/arte-article/ai', async original => ({
  ...await original<typeof import('@/services/arte-article/ai')>(), transferArticleImage: vi.fn(),
}));
vi.mock('@/features/article/ai/ArticleImageGeneration', () => ({
  default: ({canInsert, onInsert}: React.ComponentProps<typeof import('@/features/article/ai/ArticleImageGeneration').default>) =>
    <button disabled={!canInsert} onClick={() => void onInsert({conversationId: 'image-work', invocationId: 'image-task', artifact: {
      artifactId: 'image-node', mediaType: 'image/png', version: '1', byteSize: 465,
    }})}>插入测试插图</button>,
}));
vi.mock('@/services/arte-article/writing', async importOriginal => ({
  ...await importOriginal<typeof import('@/services/arte-article/writing')>(),
  articlePost: vi.fn(async () => []),
  getArticleWriteReceipt: vi.fn(),
  getWritingArticle: vi.fn(),
  getWritingDraft: vi.fn(),
  getWritingDrafts: vi.fn(async () => []),
  getWritingHistory: vi.fn(),
  getWritingRevision: vi.fn(),
  locateWritingArticle: vi.fn(),
  submitArticleWrite: vi.fn(),
}));
vi.mock('@/services/arte-article/organization', async importOriginal => ({
  ...await importOriginal<typeof import('@/services/arte-article/organization')>(),
  getTags: vi.fn(), organizationWrite: vi.fn(async () => ({})),
}));
vi.mock('@/services/platform/resourceTags', async original => ({
  ...await original<typeof import('@/services/platform/resourceTags')>(),
  getArticleTagBindings: vi.fn(), setArticleTagBindings: vi.fn(), listTagChildren: vi.fn(), getTagNode: vi.fn(),
}));
vi.mock('@/services/platform/modelUsage', async original => ({
  ...await original<typeof import('@/services/platform/modelUsage')>(),
  getModelUsageChecks: vi.fn(), getModelUsagePreparation: vi.fn(), prepareModelUsage: vi.fn(),
}));
vi.mock('@/services/arte-article/collaboration', async importOriginal => ({
  ...await importOriginal<typeof import('@/services/arte-article/collaboration')>(),
  collaborationWrite: vi.fn(),
  copyAttachmentsForPaste: vi.fn(),
  deliveryRequest: vi.fn(),
  readAttachment: vi.fn(),
  readIndependentAttachment: vi.fn(),
  uploadAttachment: vi.fn(),
}));
vi.mock('@/services/arte-article/governance', async original => ({
  ...await original<typeof import('@/services/arte-article/governance')>(),
  writingSettings: vi.fn().mockRejectedValue(new Error('fixture without writing settings')),
}));

const detail: ArticleDetail = {
  article: {
    scope: {tenantId: 'team', workspaceId: 'writing'},
    articleId: 'doc',
    title: '原版文章',
    author: 'owner',
    updatedBy: 'owner',
    articleVersion: 5,
    revisionNo: 3,
    updatedAt: '2026-11-13T00:00:00Z',
    cover: null
  },
  metadata: {summary: '', cover: null, articleType: 'generic'},
  document: {
    schemaVersion: ARTICLE_SCHEMA.schemaVersion, canonicalJson: JSON.stringify({
      type: 'doc', content: [
        {type: 'paragraph', attrs: {nodeId: 'p1'}, content: [{type: 'text', text: '原来的正文'}]},
      ]
    })
  },
  characterCount: 5, editable: true, commentable: false, shareable: false, exportable: false,
};

const privateMedia = [
  {type: 'image', attrs: {nodeId: 'image-block', attachmentId: 'private-img', src: '', alt: '原始图像', width: 300}},
  {type: 'audio', attrs: {nodeId: 'audio-block', attachmentId: 'private-audio', controls: false}},
  {type: 'video', attrs: {nodeId: 'video-block', attachmentId: 'private-video', title: '测试视频', widthPercent: 65}},
  {type: 'fileAttachment', attrs: {nodeId: 'file-block', attachmentId: 'private-doc', name: '资料 {甲}.pdf'}},
];

const attachmentTable = {
  type: 'table', attrs: {nodeId: 'attached-table'}, content: [{
    type: 'tableRow', attrs: {nodeId: 'attached-row'}, content: [{
      type: 'tableCell', attrs: {nodeId: 'attached-cell'}, content: [
        {type: 'paragraph', attrs: {nodeId: 'attached-text'}, content: [{type: 'text', text: '图像说明'}]},
        {type: 'image', attrs: {nodeId: 'attached-image', attachmentId: 'private-img', alt: '表格内图片'}},
      ],
    }],
  }],
};

function articlePage(articleId: string, collaboration: boolean, setParams = vi.fn(), navigation?: ArticleNavigationRef,
                     organization = false, publicTags = false, queryClient = new QueryClient(), aiSharedChat = false,
                     keywordSearch = false, canvasWriting = false, catalog?: () => React.ReactNode) {
  return <QueryClientProvider client={queryClient}><LayoutMenuContextProvider>
    <ArticleSidebarLayout viewingArticle navigation={navigation} catalog={catalog}>
      <ArticleWritingPage subjectId="owner" loginName="current-login" chatUserId="owner" organization={organization}
                          publicTags={publicTags}
                          collaboration={collaboration}
                          governance aiWriting aiSharedChat={aiSharedChat} automation keywordSearch={keywordSearch}
                          esProjection={false}
                          canvasWriting={canvasWriting}
                          router={{
                            params: new URLSearchParams({articleId, workspaceId: 'from-list'}),
                            hash: '',
                            setParams
                          }}/>
    </ArticleSidebarLayout>
  </LayoutMenuContextProvider></QueryClientProvider>;
}

function openArticle(overrides: Partial<ArticleDetail> = {}, collaboration = false, organization = false, canvasWriting = false) {
  vi.mocked(locateWritingArticle).mockResolvedValue({...detail, ...overrides});
  const setParams = vi.fn();
  render(articlePage('doc', collaboration, setParams, undefined, organization, false, undefined, false, false, canvasWriting));
  return setParams;
}

async function runSlashCommand(area: HTMLElement & { editor: Editor }, query: string, label: string) {
  act(() => {
    area.editor.commands.insertContentAt(4, `/${query}`);
  });
  await screen.findByText(label);
  fireEvent.keyDown(area, {key: 'Enter'});
}

async function openTags() {
  await screen.findByRole('textbox', {name: '文章标题'});
  fireEvent.click(within(screen.getByRole('complementary')).getByRole('button', {name: '标签'}));
  return within(await screen.findByRole('region', {name: '文章标签'}));
}

function addTag(input: HTMLElement, name: string) {
  act(() => {
    input.focus();
  });
  fireEvent.change(input, {target: {value: name}});
  fireEvent.keyDown(input, {key: 'Enter', code: 'Enter', keyCode: 13, which: 13});
  fireEvent.keyUp(input, {key: 'Enter', code: 'Enter', keyCode: 13, which: 13});
}

describe('原版文章内容页', () => {
  it('标题编辑即时同步到目录，保存后刷新目录和主页缓存', async () => {
    function CatalogTitle() {
      const current = useCatalogTitle();
      return <output aria-label="目录中的当前标题">{current?.title}</output>;
    }

    vi.mocked(locateWritingArticle).mockResolvedValue(detail);
    vi.mocked(submitArticleWrite).mockResolvedValue({
      operationId: 'op', status: 1, delivery: 0, resultVersion: 6,
      acceptedAt: detail.article.updatedAt, completedAt: detail.article.updatedAt,
      value: {articleId: 'doc', articleVersion: 6, revisionNo: 4, contentDigest: 'digest', noChange: false},
    });
    const client = new QueryClient();
    const invalidate = vi.spyOn(client, 'invalidateQueries');
    render(articlePage('doc', false, vi.fn(), undefined, false, false, client, false, false, false,
      () => <CatalogTitle/>));
    const title = await screen.findByRole('textbox', {name: '文章标题'});
    fireEvent.click(within(screen.getByRole('complementary')).getByRole('button', {name: '目录'}));
    fireEvent.change(title, {target: {value: 'RAG 基础'}});
    expect(await screen.findByLabelText('目录中的当前标题')).toHaveTextContent('RAG 基础');
    fireEvent.click(screen.getByRole('button', {name: '保存文章内容'}));
    await waitFor(() => expect(invalidate).toHaveBeenCalledWith({queryKey: ['article-catalog', 'owner']}));
    expect(invalidate).toHaveBeenCalledWith({queryKey: ['article-home', 'owner']});
  });
  it.each([false, true])('刷新时直接打开内容一致的已保存文章（本地保留操作记录=%s）', async pending => {
    const json: JSONContent = JSON.parse(detail.document.canonicalJson);
    const local = {
      instance: 'old-saved-session', json, title: detail.article.title,
      articleVersion: 120, revisionNo: 120, generation: 2, dirty: true,
      pending: pending ? {
        kind: 'save', path: 'articles/save', type: 'article:save', key: 'already-saved', generation: 2,
        body: {...detail.article, expectedVersion: 120, document: {json}},
      } : undefined,
    };
    const key = articleRecoveryKey('owner', detail.article.scope, detail.article.articleId, local.instance);
    localStorage.setItem(key, JSON.stringify(local));
    openArticle({
      article: {...detail.article, articleVersion: 121, revisionNo: 121},
      document: {...detail.document, canonicalJson: JSON.stringify({content: json.content, type: 'doc'})},
    });

    expect(await screen.findByText('原来的正文', {selector: '.tiptap p'})).toBeInTheDocument();
    expect(screen.queryByText('发现本地写作记录')).not.toBeInTheDocument();
    expect(localStorage.getItem(key)).toBeNull();
    expect(getArticleWriteReceipt).not.toHaveBeenCalled();
    expect(submitArticleWrite).not.toHaveBeenCalled();
  });

  it('选择服务端版本并保存后，刷新直接进入新正文，不再提示旧本地分支', async () => {
    const local = {
      instance: 'old-local-branch', json: {
        type: 'doc', content: [
          {type: 'paragraph', attrs: {nodeId: 'old-p'}, content: [{type: 'text', text: '已跳过的本地正文'}]},
        ]
      },
      title: '旧本地标题', articleVersion: 120, revisionNo: 120, generation: 2, dirty: true,
    };
    const key = articleRecoveryKey('owner', detail.article.scope, detail.article.articleId, local.instance);
    localStorage.setItem(key, JSON.stringify(local));
    const fresh = {...detail, article: {...detail.article, articleVersion: 121, revisionNo: 121}};
    let acknowledge!: (receipt: CommandReceipt<SaveReceipt>) => void;
    vi.mocked(submitArticleWrite).mockReturnValueOnce(new Promise(resolve => {
      acknowledge = resolve;
    }));
    openArticle(fresh);
    expect(await screen.findByRole('button', {name: '恢复本地正文 · 基准 v120'})).toBeInTheDocument();
    fireEvent.click(screen.getByRole('button', {name: '打开服务端版本'}));
    const paragraph = await screen.findByText('原来的正文', {selector: '.tiptap p'});
    const area = paragraph.closest('.tiptap') as HTMLElement & { editor: Editor };
    act(() => {
      area.editor.commands.insertContentAt(1, '在正式版上继续：');
    });
    const savedJson = area.editor.getJSON();
    fireEvent.click(screen.getByRole('button', {name: '保存文章内容'}));
    await waitFor(() => expect(submitArticleWrite).toHaveBeenCalledWith(expect.objectContaining({
      path: 'articles/save',
      body: expect.objectContaining({expectedVersion: 121, document: expect.objectContaining({json: savedJson})}),
    })));
    expect(articleRecoveryEntries('owner', detail.article).some(entry => entry.key === key)).toBe(true);

    await act(async () => acknowledge({
      operationId: 'save-server-branch', status: 1, delivery: 0,
      acceptedAt: detail.article.updatedAt, completedAt: detail.article.updatedAt, resultVersion: 122,
      value: {
        articleId: detail.article.articleId,
        articleVersion: 122,
        revisionNo: 122,
        contentDigest: 'saved',
        noChange: false
      },
    }));
    expect(await screen.findByText(/保存成功/)).toBeInTheDocument();
    cleanup();
    openArticle({
      ...fresh, article: {...fresh.article, articleVersion: 122, revisionNo: 122},
      document: {...fresh.document, canonicalJson: JSON.stringify(savedJson)},
    });
    expect(await screen.findByText('在正式版上继续：原来的正文', {selector: '.tiptap p'})).toBeInTheDocument();
    expect(screen.queryByText('发现本地写作记录')).not.toBeInTheDocument();
    expect(submitArticleWrite).toHaveBeenCalledTimes(1);
  });

  it.each([
    {entry: '保存文章内容', cancel: false}, {entry: '按当前内容保存', cancel: false}, {
      entry: '按当前内容保存',
      cancel: true
    },
  ])('恢复本地基准后可从「$entry」保存编辑器当前内容（取消=$cancel）', async ({entry, cancel}) => {
    const local = {
      instance: 'recover-local', json: {
        type: 'doc', content: [{
          type: 'paragraph', attrs: {nodeId: 'local-p'},
          content: [{type: 'text', text: '恢复的本地内容'}]
        }]
      }, title: '恢复的本地标题',
      articleVersion: 95, revisionNo: 90, generation: 1, dirty: true,
    };
    localStorage.setItem(articleRecoveryKey('owner', detail.article.scope, detail.article.articleId, local.instance), JSON.stringify(local));
    const fresh = {...detail, article: {...detail.article, articleVersion: 96, revisionNo: 91}};
    vi.mocked(getWritingArticle).mockResolvedValue(fresh);
    vi.mocked(submitArticleWrite).mockResolvedValue({
      operationId: 'save-restored', status: 1, delivery: 0, resultVersion: 97,
      acceptedAt: detail.article.updatedAt, completedAt: detail.article.updatedAt,
      value: {
        articleId: detail.article.articleId,
        articleVersion: 97,
        revisionNo: 92,
        contentDigest: 'saved',
        noChange: false
      },
    } as never);
    openArticle(fresh);
    fireEvent.click(await screen.findByRole('button', {name: '恢复本地正文 · 基准 v95'}));
    const paragraph = await screen.findByText('恢复的本地内容');
    const area = paragraph.closest('.tiptap') as HTMLElement & { editor: Editor };
    fireEvent.click(await screen.findByRole('button', {name: entry}));
    const confirmation = within(await screen.findByRole('dialog', {name: '按当前内容保存'}));
    expect(confirmation.getByText(/服务端版本 v96/)).toBeInTheDocument();
    expect(submitArticleWrite).not.toHaveBeenCalled();
    if (cancel) {
      fireEvent.click(confirmation.getByRole('button', {name: '继续编辑'}));
      expect(submitArticleWrite).not.toHaveBeenCalled();
      expect(articleRecoveryEntries('owner', detail.article)[0].value.articleVersion).toBe(95);
      expect(area.editor.getText()).toBe('恢复的本地内容');
      return;
    }
    act(() => {
      area.editor.commands.insertContentAt(1, '确认前继续编辑：');
    });
    fireEvent.click(confirmation.getByRole('button', {name: '保存当前内容'}));
    await waitFor(() => expect(submitArticleWrite).toHaveBeenCalledWith(expect.objectContaining({
      path: 'articles/save', body: expect.objectContaining({
        expectedVersion: 96, title: local.title, document: expect.objectContaining({json: area.editor.getJSON()}),
      }),
    })));
    expect(area.editor.getText()).toContain('确认前继续编辑：恢复的本地内容');
  });

  it('正文工具栏去掉两个插入按钮，仍提供封面设置', async () => {
    openArticle();
    await screen.findByRole('textbox', {name: '文章标题'});
    expect(screen.queryByRole('button', {name: /^插\s*入$/})).not.toBeInTheDocument();
    expect(screen.queryByRole('button', {name: '插入图片'})).not.toBeInTheDocument();
    expect(screen.getByRole('button', {name: '设置封面'})).toBeVisible();
  });

  it.each([
    [undefined, '#d9d9d9'], ['#FFFFFF', '#d9d9d9'], ['#fff', '#d9d9d9'], ['#F2F1E8', '#F2F1E8'],
  ])('背景颜色为 %s 时，工具栏色块边框使用 %s', async (backgroundColor, borderColor) => {
    const preference = 'richText-editor-style';
    const previous = localStorage.getItem(preference);
    try {
      if (backgroundColor === undefined) localStorage.removeItem(preference);
      else localStorage.setItem(preference, JSON.stringify({backgroundColor}));
      openArticle();
      const picker = await screen.findByRole('button', {name: '背景颜色'});
      const swatch = picker.querySelector('#innerColorBlock')?.parentElement;
      expect(swatch).toHaveStyle({border: `1px solid ${borderColor}`});
    } finally {
      if (previous === null) localStorage.removeItem(preference);
      else localStorage.setItem(preference, previous);
    }
  });

  it('从斜杠菜单导入画布、打开草稿并粘贴画布副本', async () => {
    const online = vi.spyOn(navigator, 'onLine', 'get').mockReturnValue(false);
    try {
      openArticle({}, false, false, true);
      const area = (await screen.findByText('原来的正文')).closest('.tiptap') as HTMLElement & { editor: Editor };
      const input = document.querySelector<HTMLInputElement>('input[accept*=".drawio"]')!;
      const selectFile = vi.spyOn(input, 'click');
      await runSlashCommand(area, 'import', '导入画布或恢复副本');
      expect(selectFile).toHaveBeenCalledOnce();

      await runSlashCommand(area, 'drafts', '画布草稿');
      const library = await screen.findByRole('dialog', {name: '画布草稿'});
      fireEvent.click(within(library).getByRole('button', {name: 'Close'}));
      await waitFor(() => expect(library).not.toBeInTheDocument());

      await runSlashCommand(area, 'paste', '粘贴画布副本');
      expect(await screen.findByText('请先复制一张画布。')).toBeInTheDocument();
      expect(area.editor.getText()).toBe('原来的正文');
    } finally {
      online.mockRestore();
    }
  });

  it.each([false, true])('斜杠搜索手绘打开本机白板而不插入占位块（后端画布=%s）', async canvasWriting => {
    openArticle({}, false, false, canvasWriting);
    const paragraph = await screen.findByText('原来的正文');
    const area = paragraph.closest('.tiptap') as HTMLElement & { editor: Editor };
    act(() => {
      area.editor.commands.insertContentAt(4, '/手绘');
    });
    await screen.findByText('手绘白板原型');
    fireEvent.keyDown(area, {key: 'Enter'});
    expect(await screen.findByText('本机白板工作区')).toBeVisible();
    expect(area.editor.getText({blockSeparator: ''})).toBe('原来的正文');
    expect(JSON.stringify(area.editor.getJSON())).not.toContain('canvasBlock');
  });

  it('只读文章不提供白板原型插入入口', async () => {
    openArticle({editable: false});
    await screen.findByRole('textbox', {name: '文章标题'});
    expect(screen.queryByRole('button', {name: /^插入$/})).not.toBeInTheDocument();
    expect(screen.queryByRole('dialog', {name: '手绘白板原型'})).not.toBeInTheDocument();
  });

  it('局域网 HTTP 缺少安全上下文 API 时仍能打开文章和编辑器', async () => {
    const getRandomValues = globalThis.crypto.getRandomValues.bind(globalThis.crypto);
    vi.stubGlobal('crypto', {getRandomValues});
    openArticle();
    expect(await screen.findByRole('textbox', {name: '文章标题'})).toBeVisible();
    expect(await screen.findByText('原来的正文')).toBeVisible();
    expect(screen.getByRole('button', {name: '保存文章内容'})).toBeInTheDocument();
  });

  beforeEach(() => {
    // happy-dom 不计算布局，默认触发可见事件。离屏和取消场景由专门用例控制。
    vi.stubGlobal('IntersectionObserver', class {
      constructor(private callback: IntersectionObserverCallback) {}
      observe(target: Element) {
        queueMicrotask(() => this.callback([{target, isIntersecting: true} as IntersectionObserverEntry],
          this as unknown as IntersectionObserver));
      }
      unobserve() {}
      disconnect() {}
    });
    const records = new Map<string, string>();
    vi.stubGlobal('localStorage', {
      get length() {
        return records.size;
      },
      getItem: (key: string) => records.get(key) ?? null,
      setItem: (key: string, value: string) => records.set(key, value),
      removeItem: (key: string) => records.delete(key),
      key: (index: number) => [...records.keys()][index] ?? null,
    });
  });
  afterEach(() => {
    cleanup();
    vi.unstubAllGlobals();
    vi.clearAllMocks();
    vi.mocked(articlePost).mockResolvedValue([]);
    vi.mocked(organizationWrite).mockReset().mockResolvedValue({} as never);
    vi.mocked(getTags).mockReset();
    vi.mocked(getWritingArticle).mockReset();
    vi.mocked(getWritingDraft).mockReset();
    vi.mocked(getWritingDrafts).mockReset().mockResolvedValue([]);
    vi.mocked(getWritingHistory).mockReset();
    vi.mocked(getWritingRevision).mockReset();
    vi.mocked(getArticleWriteReceipt).mockReset();
    vi.mocked(submitArticleWrite).mockReset();
    vi.mocked(deliveryRequest).mockReset();
    vi.mocked(collaborationWrite).mockReset();
    vi.mocked(copyAttachmentsForPaste).mockReset();
    vi.mocked(readAttachment).mockReset();
    vi.mocked(readIndependentAttachment).mockReset();
    vi.mocked(uploadAttachment).mockReset();
    diff.failToLoad = false;
  });

  const revision = (revisionNo: number, overrides: Partial<RevisionSummary> = {}): RevisionSummary => ({
    revisionNo, title: `版本标题 ${revisionNo}`, origin: 'AUTO_SAVE', createdBy: 'owner',
    createdAt: '2026-11-12T00:00:00Z', checkpointNames: [], ...overrides,
  });
  const version = (number: number) => ({
    summary: revision(number), metadata: {...detail.metadata, summary: `摘要 ${number}`},
    document: {
      ...detail.document, canonicalJson: JSON.stringify({
        type: 'doc', content: [{
          type: 'paragraph',
          content: [{type: 'text', text: `快照正文 ${number}`}]
        }]
      })
    },
  });

  async function openVersions() {
    await screen.findByRole('textbox', {name: '文章标题'});
    fireEvent.click(within(screen.getByRole('complementary')).getByRole('button', {name: '版本'}));
    return within(await screen.findByRole('region', {name: '版本'}));
  }

  const savedVersion = (number: number, resourceVersion: number, content = number): ArticleDetail => ({
    ...detail,
    article: {
      ...detail.article,
      title: version(content).summary.title,
      revisionNo: number,
      articleVersion: resourceVersion
    },
    metadata: version(content).metadata,
    document: version(content).document,
  });

  const versionWriteReceipt = <T, >(value: T): CommandReceipt<T> => ({
    operationId: 'version-op', status: 1, delivery: 0, resultVersion: 0,
    acceptedAt: detail.article.updatedAt, completedAt: detail.article.updatedAt, value,
  });

  const privateDraft = (revision = 0, state: DraftReceipt['state'] = 'EDITING'): DraftReceipt => ({
    articleId: 'doc',
    draftId: 'private-draft-1',
    draftRevision: revision,
    baseRevision: 3,
    baseArticleVersion: 5,
    state,
  });

  it('预览后提交同步草稿，刷新正式版和草稿列表，固定公开版仍显示原修订', async () => {
    const draft = privateDraft(1);
    const source = {scope: detail.article.scope, resource: {tenantId: 'team', resourceId: 'doc', type: 'article'}};
    vi.mocked(articlePost).mockImplementation(async path => path === 'publication/list' ? [{
      id: 'publication',
      source,
      mode: 'FIXED',
      state: 'ACTIVE',
      updateState: 'READY',
      version: 1,
      hasUnpublishedChanges: false,
      updatedAt: detail.article.updatedAt,
      label: '',
      items: [{articleId: 'doc', revisionNo: 3, title: '公开正文', deliverable: true}]
    }] as never : [] as never);
    vi.mocked(getWritingHistory).mockResolvedValue([revision(3)]);
    vi.mocked(getWritingRevision).mockImplementation(async (_target, number) => version(number));
    vi.mocked(getWritingArticle).mockResolvedValueOnce(detail).mockResolvedValueOnce(savedVersion(4, 6, 2));
    vi.mocked(getWritingDrafts).mockResolvedValue([{draft, updatedAt: detail.article.updatedAt}]);
    vi.mocked(getWritingDraft).mockResolvedValue({
      draft,
      editorInstance: 'private-editor',
      document: version(2).document
    });
    vi.mocked(submitArticleWrite).mockImplementationOnce(async () => {
      vi.mocked(getWritingDrafts).mockResolvedValue([]);
      vi.mocked(getWritingHistory).mockResolvedValue([revision(4, {origin: 'DRAFT_COMMIT'}), revision(3)]);
      return versionWriteReceipt({
        articleId: 'doc',
        revisionNo: 4,
        articleVersion: 6,
        noChange: false,
        contentDigest: 'digest'
      });
    });
    openArticle({}, true);
    const panel = await openVersions();
    const drafts = within(panel.getByRole('region', {name: '我的私有草稿'}));
    expect(await panel.findByText('当前公开版 R3')).toBeInTheDocument();
    fireEvent.click(await drafts.findByRole('button', {name: '继续编辑'}));
    fireEvent.click(await drafts.findByRole('button', {name: '预览提交'}));
    const comparison = within(await screen.findByRole('region', {name: '草稿对比'}));
    expect(await comparison.findByText('快照正文 3')).toBeInTheDocument();
    expect(comparison.getByText('快照正文 2')).toBeInTheDocument();
    expect(submitArticleWrite).not.toHaveBeenCalled();
    const confirmSubmission = comparison.getByRole('button', {name: '确认提交…'});
    await waitFor(() => expect(confirmSubmission).toBeEnabled());
    fireEvent.click(confirmSubmission);
    const dialog = within(await screen.findByRole('dialog', {name: '提交私有草稿为正式版？'}));
    fireEvent.keyDown(dialog.getByRole('button', {name: '提交为正式版'}), {key: 'Enter', ctrlKey: true});
    await panel.findByText('草稿已提交为正式版 R4');
    await drafts.findByText('没有已同步的私有草稿');
    expect(panel.getByText('当前公开版 R3')).toBeInTheDocument();
    expect(await panel.findByText('有未发布修改')).toBeInTheDocument();
    expect(screen.getByText('快照正文 2', {selector: '.tiptap p'})).toBeInTheDocument();
    expect(submitArticleWrite).toHaveBeenCalledWith(expect.objectContaining({
      path: 'drafts/commit', body: expect.objectContaining({
        draftId: draft.draftId, expectedDraftRevision: 1, expectedArticleVersion: 5,
      })
    }));
    const manage = panel.getByRole('button', {name: '发布管理'});
    expect(manage).toHaveAttribute('aria-expanded', 'false');
    fireEvent.click(manage);
    const publication = within(panel.getByRole('region', {name: '发布管理'}));
    expect(publication.getByRole('combobox', {name: '发布版本选择'})).toBeInTheDocument();
    expect(publication.getByRole('button', {name: '预览并发布'})).toBeInTheDocument();
    expect(publication.getByRole('button', {name: '刷新状态'})).toBeInTheDocument();
    expect(screen.queryByRole('dialog', {name: '公开发布'})).not.toBeInTheDocument();
    fireEvent.click(panel.getByRole('button', {name: '收起'}));
    expect(panel.queryByRole('region', {name: '发布管理'})).not.toBeInTheDocument();
  });

  it('在弹窗中确认发布，复制地址并仅刷新公开链接卡片', async () => {
    const copy = vi.spyOn(ClipboardUtil, 'writeText').mockResolvedValue(true);
    const source = {
      scope: detail.article.scope,
      resource: {tenantId: 'team', resourceId: 'doc', type: 'article'}
    } as const;
    const record = {
      id: 'public-doc', source, mode: 'FIXED', state: 'ACTIVE', updateState: 'READY', version: 1,
      hasUnpublishedChanges: false, updatedAt: detail.article.updatedAt, label: '',
      items: [{articleId: 'doc', revisionNo: 3, title: '公开预览', deliverable: true}]
    } as const;
    let published = false;
    const list = vi.fn(() => published ? [record] : []);
    vi.mocked(articlePost).mockImplementation(async path => {
      if (path === 'publication/list') return list() as never;
      if (path === 'publication/preview') return {
        items: [{
          articleId: 'doc', revisionNo: 3,
          title: '公开预览', canonicalJson: version(3).document.canonicalJson, attachments: []
        }]
      } as never;
      return [] as never;
    });
    vi.mocked(deliveryRequest).mockImplementationOnce(async () => {
      published = true;
      return {receipt: versionWriteReceipt({...record, items: [...record.items]})};
    });
    vi.mocked(getWritingHistory).mockResolvedValue([revision(3)]);
    vi.mocked(locateWritingArticle).mockResolvedValue(detail);
    render(<ConfigProvider theme={{token: {motion: false}}}>{articlePage('doc', true)}</ConfigProvider>);
    const panel = await openVersions();
    fireEvent.click(await panel.findByRole('button', {name: '发布管理'}));
    const inline = within(panel.getByRole('region', {name: '发布管理'}));
    const initialQueries = list.mock.calls.length;
    fireEvent.click(inline.getByRole('button', {name: '刷新状态'}));
    await waitFor(() => expect(list.mock.calls.length).toBeGreaterThan(initialQueries));
    await waitFor(() => expect(inline.getByRole('button', {name: '预览并发布'})).toBeEnabled());
    fireEvent.click(inline.getByRole('button', {name: '预览并发布'}));
    const modalTitle = await screen.findByText('发布预览');
    const modal = modalTitle.closest<HTMLElement>('[role="dialog"]');
    if (!modal) throw new Error('发布预览弹窗缺失');
    const preview = within(modal);
    expect(preview.getByText('快照正文 3').closest('.tiny-scrollbar')).toBeInTheDocument();
    expect(inline.queryByText('快照正文 3')).not.toBeInTheDocument();
    expect(deliveryRequest).not.toHaveBeenCalled();
    expect(copy).not.toHaveBeenCalled();
    const payload = {source, mode: 'FIXED', items: [{articleId: 'doc', revisionNo: 3}], allowCopy: false};
    expect(articlePost).toHaveBeenCalledWith('publication/preview', expect.objectContaining(payload));
    const historyQueries = vi.mocked(getWritingHistory).mock.calls.length;
    const draftQueries = vi.mocked(getWritingDrafts).mock.calls.length;
    const publicationQueries = list.mock.calls.length;
    fireEvent.click(preview.getByRole('button', {name: '确认交付'}));
    expect(await screen.findByText('发布成功，文章地址已复制到粘贴板')).toBeInTheDocument();
    expect(await panel.findByText('当前公开版 R3')).toBeInTheDocument();
    const address = `${location.origin}/article-read/index.html?channel=publications&id=public-doc`;
    expect(copy).toHaveBeenCalledExactlyOnceWith(address);
    expect(inline.getByRole('link', {name: '打开公开页面'})).toHaveAttribute('href', address);
    expect(panel.queryByText('公开地址已生成')).not.toBeInTheDocument();
    await waitFor(() => expect(modal).not.toBeVisible());
    expect(list).toHaveBeenCalledTimes(publicationQueries + 1);
    expect(getWritingHistory).toHaveBeenCalledTimes(historyQueries);
    expect(getWritingDrafts).toHaveBeenCalledTimes(draftQueries);
    expect(deliveryRequest).toHaveBeenCalledWith('publication', 'publish', expect.objectContaining(payload), expect.any(String));
    copy.mockRestore();
  });

  it('提交遇到并发正式更新时保护原草稿，支持查看原基准并从最新版另建草稿', async () => {
    const draft = privateDraft(1);
    const old = {draft, editorInstance: 'private-editor', document: version(2).document};
    const current = savedVersion(4, 6);
    vi.mocked(getWritingHistory).mockResolvedValue([revision(3)]);
    vi.mocked(getWritingRevision).mockImplementation(async (_target, number) => version(number));
    vi.mocked(getWritingArticle).mockResolvedValueOnce(detail).mockResolvedValue(current);
    vi.mocked(getWritingDrafts).mockResolvedValue([{draft, updatedAt: detail.article.updatedAt}]);
    vi.mocked(getWritingDraft).mockResolvedValue(old);
    vi.mocked(submitArticleWrite).mockImplementationOnce(async () => {
      vi.mocked(getWritingHistory).mockResolvedValue([revision(4), revision(3)]);
      throw new AiApiError(409, {code: 'VERSION_CONFLICT'});
    }).mockImplementationOnce(async () => {
      const next = {...draft, draftId: 'draft-for-r4', draftRevision: 0, baseRevision: 4, baseArticleVersion: 6};
      vi.mocked(getWritingDrafts).mockResolvedValue([{draft: next, updatedAt: detail.article.updatedAt}, {
        draft,
        updatedAt: detail.article.updatedAt
      }]);
      return versionWriteReceipt(next);
    });
    openArticle();
    const panel = await openVersions();
    const drafts = within(panel.getByRole('region', {name: '我的私有草稿'}));
    fireEvent.click(await drafts.findByRole('button', {name: '继续编辑'}));
    fireEvent.click(await drafts.findByRole('button', {name: '预览提交'}));
    const comparison = within(await screen.findByRole('region', {name: '草稿对比'}));
    fireEvent.click(await comparison.findByRole('button', {name: '确认提交…'}));
    fireEvent.click(within(await screen.findByRole('dialog', {name: '提交私有草稿为正式版？'}))
      .getByRole('button', {name: '提交为正式版'}));
    expect(await comparison.findByRole('alert')).toHaveTextContent('当前草稿已保留');
    expect(comparison.queryByRole('button', {name: '确认提交…'})).not.toBeInTheDocument();
    fireEvent.click(comparison.getByRole('button', {name: '刷新对比'}));
    expect(await comparison.findByText('快照正文 4')).toBeInTheDocument();
    fireEvent.change(comparison.getByRole('combobox', {name: '草稿对比基准'}), {target: {value: 'base'}});
    expect(await comparison.findByText('快照正文 3')).toBeInTheDocument();
    expect(comparison.getByText('快照正文 2')).toBeInTheDocument();
    fireEvent.click(comparison.getByRole('button', {name: '基于最新正式版新建草稿'}));
    await drafts.findByText('正在编辑草稿 · D0');
    expect(drafts.getByText('草稿 D1')).toBeInTheDocument();
    expect(submitArticleWrite).toHaveBeenCalledTimes(2);
    expect(submitArticleWrite).toHaveBeenLastCalledWith(expect.objectContaining({
      path: 'drafts/create', body: expect.objectContaining({
        baseRevision: 4, baseArticleVersion: 6,
      })
    }));
  });

  it('从正式版创建并同步私有草稿，保留返回后可重开、查看基准差异及确认丢弃', async () => {
    vi.mocked(getWritingArticle).mockResolvedValue(detail);
    vi.mocked(getWritingHistory).mockResolvedValue([revision(3), revision(2)]);
    vi.mocked(getWritingRevision).mockImplementation(async (_target, number) => version(number));
    let branch: ArticleDraft | undefined;
    vi.mocked(getWritingDrafts).mockImplementation(async () => branch?.draft.state === 'EDITING'
      ? [{draft: branch.draft, updatedAt: detail.article.updatedAt}] : []);
    vi.mocked(getWritingDraft).mockImplementation(async () => branch!);
    vi.mocked(submitArticleWrite).mockImplementation(async pending => {
      if (pending.path === 'drafts/create') {
        const body = pending.body as { editorInstance: string };
        branch = {draft: privateDraft(), editorInstance: body.editorInstance, document: detail.document};
      } else if (pending.path === 'drafts/save') {
        const body = pending.body as { document: { json: object } };
        branch = {
          ...branch!,
          draft: privateDraft(1),
          document: {...detail.document, canonicalJson: JSON.stringify(body.document.json)}
        };
      } else if (pending.path === 'drafts/discard') {
        branch = {...branch!, draft: privateDraft(2, 'DISCARDED')};
      } else throw new Error(`Unexpected write ${pending.path}`);
      return versionWriteReceipt(branch.draft);
    });
    openArticle();
    expect(getWritingDrafts).not.toHaveBeenCalled();
    const panel = await openVersions();
    const drafts = within(panel.getByRole('region', {name: '我的私有草稿'}));
    fireEvent.click(await drafts.findByRole('button', {name: '创建私有草稿'}));
    await drafts.findByText('正在编辑草稿 · D0');
    expect(await screen.findByText('私有草稿 · 仅本人可见 · 基于 R3')).toBeInTheDocument();
    expect(screen.getByRole('textbox', {name: '文章标题'})).toHaveAttribute('readonly');
    fireEvent.click(screen.getByRole('button', {name: '转换为 Markdown 纯文本'}));
    fireEvent.change(screen.getByRole('textbox', {name: 'Markdown 正文'}), {target: {value: '草稿中已同步的内容'}});
    fireEvent.click(screen.getByRole('button', {name: '应用 Markdown'}));
    const conversion = screen.queryByRole('dialog', {name: '确认使用 Markdown 修改'});
    if (conversion) fireEvent.click(within(conversion).getByRole('button', {name: /OK|确\s*定/}));
    await screen.findByText('草稿中已同步的内容', {selector: '.tiptap p'});
    fireEvent.click(await drafts.findByRole('button', {name: '保留草稿并返回正式版'}));
    expect(await drafts.findByRole('button', {name: '继续编辑'})).toBeInTheDocument();
    expect(await drafts.findByText('草稿 D1')).toBeInTheDocument();
    const lastSync = drafts.getByText(new Date(detail.article.updatedAt).toLocaleString('zh-CN'));
    expect(lastSync).toHaveAttribute('datetime', detail.article.updatedAt);
    fireEvent.mouseEnter(lastSync);
    expect(await screen.findByRole('tooltip')).toHaveTextContent('最近同步时间');
    fireEvent.mouseLeave(lastSync);
    expect(screen.getByText('原来的正文', {selector: '.tiptap p'})).toBeInTheDocument();
    expect(submitArticleWrite).toHaveBeenNthCalledWith(1, expect.objectContaining({
      path: 'drafts/create',
      body: expect.objectContaining({baseRevision: 3, baseArticleVersion: 5})
    }));
    expect(submitArticleWrite).toHaveBeenNthCalledWith(2, expect.objectContaining({
      path: 'drafts/save',
      body: expect.objectContaining({draftId: 'private-draft-1', expectedDraftRevision: 0})
    }));

    fireEvent.click(drafts.getByRole('button', {name: '与基准对比'}));
    const diffView = within(await screen.findByRole('region', {name: '草稿对比'}));
    expect(await diffView.findByText('草稿中已同步的内容')).toBeInTheDocument();
    expect(diffView.getByText('快照正文 3')).toBeInTheDocument();
    fireEvent.click(diffView.getByRole('button', {name: '返回文章'}));
    fireEvent.click(drafts.getByRole('button', {name: '继续编辑'}));
    await drafts.findByText('正在编辑草稿 · D1');
    fireEvent.click(drafts.getByRole('button', {name: '丢弃草稿'}));
    expect(submitArticleWrite).toHaveBeenCalledTimes(2);
    const confirm = within(await screen.findByRole('dialog', {name: '丢弃这份私有草稿？'}));
    fireEvent.click(confirm.getByRole('button', {name: '丢弃草稿'}));
    await drafts.findByText('没有已同步的私有草稿');
    expect(screen.getByText('原来的正文', {selector: '.tiptap p'})).toBeInTheDocument();
    expect(submitArticleWrite).toHaveBeenNthCalledWith(3, expect.objectContaining({
      path: 'drafts/discard',
      body: expect.objectContaining({draftId: 'private-draft-1', expectedDraftRevision: 1})
    }));
    expect(panel.getByRole('heading', {name: '当前正式版'}).parentElement).toHaveTextContent('R3');
  });

  it('未应用的 Markdown 留在本机，重新打开文章后可恢复草稿', async () => {
    const draft = privateDraft();
    vi.mocked(getWritingArticle).mockResolvedValue(detail);
    vi.mocked(getWritingHistory).mockResolvedValue([revision(3)]);
    vi.mocked(getWritingDrafts).mockResolvedValue([{draft, updatedAt: detail.article.updatedAt}]);
    vi.mocked(getWritingDraft).mockResolvedValue({draft, editorInstance: 'private-editor', document: detail.document});
    vi.mocked(locateWritingArticle).mockResolvedValue(detail);
    const initial = render(articlePage('doc', false));
    const panel = await openVersions();
    const drafts = within(panel.getByRole('region', {name: '我的私有草稿'}));
    fireEvent.click(await drafts.findByRole('button', {name: '继续编辑'}));
    await drafts.findByText('正在编辑草稿 · D0');
    fireEvent.click(screen.getByRole('button', {name: '转换为 Markdown 纯文本'}));
    const markdown = screen.getByRole('textbox', {name: 'Markdown 正文'});
    fireEvent.change(markdown, {target: {value: '本机尚未应用的草稿'}});
    fireEvent.click(drafts.getByRole('button', {name: '保留本地修改并返回正式版'}));
    await drafts.findByRole('button', {name: '恢复本地修改'});
    expect(articleRecoveryEntries('owner', detail.article).find(entry => entry.value.draft?.draftId === draft.draftId)?.value.markdown?.text)
      .toBe('本机尚未应用的草稿');
    expect(screen.getByText('原来的正文', {selector: '.tiptap p'})).toBeInTheDocument();
    initial.unmount();
    render(articlePage('doc', false));
    fireEvent.click(await screen.findByRole('button', {name: '恢复私有草稿 · 基于 R3'}));
    expect(await screen.findByRole('textbox', {name: 'Markdown 正文'})).toHaveValue('本机尚未应用的草稿');
    expect(submitArticleWrite).not.toHaveBeenCalled();
  });

  it('命名固定修订，原请求结果待确认时用同一键核对，列表显示名称并保留原修订号', async () => {
    vi.mocked(getWritingHistory).mockResolvedValue([revision(3), revision(2)]);
    vi.mocked(submitArticleWrite).mockRejectedValueOnce(new TypeError('响应丢失'));
    vi.mocked(getArticleWriteReceipt).mockImplementationOnce(async () => {
      vi.mocked(getWritingHistory).mockResolvedValue([revision(3, {checkpointNames: ['交付初稿']}), revision(2)]);
      return versionWriteReceipt({articleId: 'doc', revisionNo: 3, checkpointId: 'checkpoint-a', name: '交付初稿'});
    });
    openArticle();
    const panel = await openVersions();
    fireEvent.click(await panel.findByRole('button', {name: '命名当前修订'}));
    const modal = within(await screen.findByRole('dialog', {name: '命名当前修订'}));
    expect(modal.getByText(/已保存的 R3/)).toBeInTheDocument();
    const name = modal.getByRole('textbox', {name: '修订名称'});
    expect(name).toHaveAttribute('maxlength', '100');
    expect(modal.getByRole('button', {name: '保存名称'})).toBeDisabled();
    fireEvent.change(name, {target: {value: '  交付初稿  '}});
    fireEvent.click(modal.getByRole('button', {name: '保存名称'}));
    expect(await modal.findByRole('alert')).toHaveTextContent('写入结果待确认');
    expect(submitArticleWrite).toHaveBeenCalledWith(expect.objectContaining({
      path: 'revisions/checkpoint',
      body: {target: {articleId: 'doc', scope: detail.article.scope}, revisionNo: 3, name: '交付初稿'},
    }));
    const pending = vi.mocked(submitArticleWrite).mock.calls[0][0];
    const checkReceipt = modal.getByRole('button', {name: '核对原操作回执'});
    expect(checkReceipt).toBeEnabled();
    fireEvent.click(checkReceipt);
    expect(await panel.findByText('交付初稿')).toBeInTheDocument();
    expect(getArticleWriteReceipt).toHaveBeenCalledWith(detail.article.scope, pending);
    expect(submitArticleWrite).toHaveBeenCalledTimes(1);
    expect(panel.getByRole('heading', {name: '当前正式版'}).parentElement).toHaveTextContent('R3');
    expect(panel.getByText('已为 R3 添加名称')).toBeInTheDocument();
  });

  it('恢复先预览正文和属性，冲突后须重新对比确认，成功后保留已有修订并显示恢复结果', async () => {
    vi.mocked(getWritingHistory).mockResolvedValue([revision(3), revision(2, {origin: 'MANUAL_SAVE'}), revision(1, {origin: 'CREATE'})]);
    vi.mocked(getWritingRevision).mockImplementation(async (_target, number) => version(number));
    vi.mocked(getWritingArticle).mockResolvedValueOnce(savedVersion(3, 5))
      .mockResolvedValueOnce(savedVersion(4, 6)).mockResolvedValueOnce(savedVersion(5, 7, 2));
    vi.mocked(submitArticleWrite).mockImplementationOnce(async () => {
      vi.mocked(getWritingHistory).mockResolvedValue([revision(4), revision(3), revision(2), revision(1)]);
      throw new AiApiError(409, {code: 'VERSION_CONFLICT'});
    }).mockImplementationOnce(async () => {
      vi.mocked(getWritingHistory).mockResolvedValue([revision(5, {origin: 'RESTORE'}), revision(4), revision(3), revision(2), revision(1)]);
      return versionWriteReceipt({
        articleId: 'doc',
        revisionNo: 5,
        articleVersion: 7,
        noChange: false,
        contentDigest: 'digest'
      });
    });
    openArticle();
    const panel = await openVersions();
    fireEvent.click(await panel.findByRole('button', {name: '恢复 R2'}));
    const preview = within(await screen.findByRole('region', {name: '恢复预览'}));
    expect(await preview.findByText('快照正文 2')).toBeInTheDocument();
    expect(preview.getByText('快照正文 3')).toBeInTheDocument();
    expect(preview.getByText('文章属性变更 · 2 项')).toBeInTheDocument();
    expect(submitArticleWrite).not.toHaveBeenCalled();
    fireEvent.click(preview.getByRole('button', {name: '确认恢复…'}));
    const modal = within(await screen.findByRole('dialog', {name: '确认将历史内容恢复为新版本'}));
    expect(modal.getByText('恢复范围包括正文、标题、摘要、封面和文章类型。')).toBeInTheDocument();
    fireEvent.click(modal.getByRole('button', {name: '恢复为新版本'}));
    expect(await modal.findByRole('alert')).toHaveTextContent('请重新对比后再确认恢复');
    expect(modal.getByRole('button', {name: '恢复为新版本'})).toBeDisabled();
    expect(submitArticleWrite).toHaveBeenCalledTimes(1);
    fireEvent.click(modal.getByRole('button', {name: '与最新正式版重新对比'}));
    await preview.findByText('当前 R4 → 恢复自 R2');
    expect(await preview.findByText('快照正文 4')).toBeInTheDocument();
    expect(submitArticleWrite).toHaveBeenCalledTimes(1);
    fireEvent.click(preview.getByRole('button', {name: '确认恢复…'}));
    fireEvent.click(within(await screen.findByRole('dialog', {name: '确认将历史内容恢复为新版本'}))
      .getByRole('button', {name: '恢复为新版本'}));
    await waitFor(() => expect(panel.getByRole('heading', {name: '当前正式版'}).parentElement).toHaveTextContent('R5'));
    expect(screen.queryByRole('region', {name: '恢复预览'})).not.toBeInTheDocument();
    expect(screen.getByRole('textbox', {name: '文章标题'})).toHaveValue('版本标题 2');
    expect(panel.getByText('已恢复并生成正式版 R5')).toBeInTheDocument();
    expect(panel.getByText('恢复历史版本')).toBeInTheDocument();
    expect(submitArticleWrite).toHaveBeenNthCalledWith(1, expect.objectContaining({
      path: 'revisions/restore',
      body: {target: {articleId: 'doc', scope: detail.article.scope}, revisionNo: 2, expectedVersion: 5}
    }));
    expect(submitArticleWrite).toHaveBeenNthCalledWith(2, expect.objectContaining({
      path: 'revisions/restore',
      body: {target: {articleId: 'doc', scope: detail.article.scope}, revisionNo: 2, expectedVersion: 6}
    }));
    expect(vi.mocked(submitArticleWrite).mock.calls[0][0].key).not.toBe(vi.mocked(submitArticleWrite).mock.calls[1][0].key);
  });

  it('只读预览历史快照，退出后保留未应用的 Markdown、选区和滚动位置', async () => {
    vi.mocked(getWritingHistory).mockResolvedValue([revision(3), revision(2), revision(1, {origin: 'CREATE'})]);
    vi.mocked(getWritingRevision).mockResolvedValue(version(1));
    openArticle();
    await screen.findByText('原来的正文');
    fireEvent.click(screen.getByRole('button', {name: '转换为 Markdown 纯文本'}));
    const source = screen.getByRole<HTMLTextAreaElement>('textbox', {name: 'Markdown 正文'});
    fireEvent.change(source, {target: {value: '一段未应用到正文的 Markdown 草稿'}});
    source.setSelectionRange(2, 5);
    const scroll = screen.getByText('原来的正文').closest<HTMLElement>('.tiptap-editor-content')!;
    scroll.scrollTop = 90;
    const panel = await openVersions();
    expect(await panel.findByRole('button', {name: '命名当前修订'})).toBeDisabled();
    expect(panel.getByRole('button', {name: '恢复 R1'})).toBeDisabled();
    expect(getWritingRevision).not.toHaveBeenCalled();
    fireEvent.click(await panel.findByRole('button', {name: '预览 R1'}));
    const preview = within(screen.getByRole('region', {name: '版本预览'}));
    expect(await preview.findByText('快照正文 1')).toBeInTheDocument();
    expect(preview.queryByRole('textbox')).not.toBeInTheDocument();
    expect(screen.queryByRole('textbox', {name: 'Markdown 正文'})).not.toBeInTheDocument();
    expect(getWritingRevision).toHaveBeenCalledWith({
      scope: detail.article.scope,
      articleId: 'doc'
    }, 1, expect.any(AbortSignal));
    fireEvent.click(preview.getByRole('button', {name: '返回文章'}));
    expect(screen.getByRole('textbox', {name: 'Markdown 正文'})).toBe(source);
    expect(source).toHaveValue('一段未应用到正文的 Markdown 草稿');
    expect(source.selectionStart).toBe(2);
    expect(source.selectionEnd).toBe(5);
    expect(scroll.scrollTop).toBe(90);
    expect(submitArticleWrite).not.toHaveBeenCalled();
  });

  it('发现新版时保留已选快照，用户确认后才切换，Monaco 加载失败仍能核对正文', async () => {
    vi.mocked(getWritingHistory).mockResolvedValue([revision(3), revision(2)]);
    vi.mocked(getWritingRevision).mockImplementation(async (_target, number) => version(number));
    const queryClient = new QueryClient();
    vi.mocked(locateWritingArticle).mockResolvedValue({...detail, editable: false});
    render(articlePage('doc', false, vi.fn(), undefined, false, false, queryClient));
    const panel = await openVersions();
    diff.failToLoad = true;
    fireEvent.click(await panel.findByRole('button', {name: '对比 R2'}));
    const compare = within(screen.getByRole('region', {name: '版本对比'}));
    expect(await compare.findByRole('alert')).toHaveTextContent('差异编辑器暂不可用');
    expect(compare.getByText('快照正文 3')).toBeInTheDocument();
    await act(async () => {
      queryClient.setQueryData(['article-revisions', 'owner', {scope: detail.article.scope, articleId: 'doc'}], {
        pages: [[revision(4), revision(3), revision(2)]], pageParams: [undefined],
      });
    });
    expect(await compare.findByText('已有正式版 R4')).toBeInTheDocument();
    expect(compare.getByRole('combobox', {name: '右侧文章版本'})).toHaveValue('3');
    expect(getWritingRevision).not.toHaveBeenCalledWith(expect.anything(), 4, expect.anything());
    fireEvent.click(compare.getByRole('button', {name: '右侧切换到最新版'}));
    await waitFor(() => expect(compare.getByText('快照正文 4')).toBeInTheDocument());
    expect(compare.getByText('快照正文 2')).toBeInTheDocument();
  });

  it('允许读者固定并切换对比快照，翻页选更早修订并跳转差异', async () => {
    const firstPage = Array.from({length: 50}, (_, index) => revision(52 - index, {origin: 'MANUAL_SAVE'}));
    vi.mocked(getWritingHistory).mockResolvedValueOnce(firstPage).mockResolvedValueOnce([revision(2), revision(1)]);
    vi.mocked(getWritingRevision).mockImplementation(async (_target, number) => version(number));
    openArticle({editable: false});
    const panel = await openVersions();
    fireEvent.click(await panel.findByRole('button', {name: '对比 R51'}));
    expect(panel.queryByRole('button', {name: '命名当前修订'})).not.toBeInTheDocument();
    expect(panel.queryByRole('button', {name: '恢复 R51'})).not.toBeInTheDocument();
    const compare = within(screen.getByRole('region', {name: '版本对比'}));
    const left = compare.getByRole('combobox', {name: '左侧文章版本'});
    const right = compare.getByRole('combobox', {name: '右侧文章版本'});
    expect(left).toHaveValue('51');
    expect(right).toHaveValue('52');
    expect(await compare.findByTestId('monaco-diff')).toHaveAttribute('data-inline', 'true');
    fireEvent.click(compare.getByRole('button', {name: '下一个差异'}));
    expect(diff.revealOriginal).toHaveBeenLastCalledWith(1);
    expect(compare.getByText('1/2')).toBeInTheDocument();
    fireEvent.click(compare.getByRole('button', {name: '上一个差异'}));
    expect(diff.revealModified).toHaveBeenLastCalledWith(6);
    expect(compare.getByText('2/2')).toBeInTheDocument();
    fireEvent.click(compare.getByRole('button', {name: '加载更早的对比版本'}));
    await compare.findAllByRole('option', {name: 'R1'});
    fireEvent.change(right, {target: {value: '1'}});
    expect(await compare.findByText('快照正文 1')).toBeInTheDocument();
    expect(compare.getByText('快照正文 51')).toBeInTheDocument();
    expect(compare.queryByText('快照正文 52')).not.toBeInTheDocument();
    expect(compare.getByText('文章属性变更 · 2 项')).toBeInTheDocument();
    fireEvent.change(compare.getByRole('combobox', {name: '显示方式'}), {target: {value: 'structure'}});
    expect(compare.getByTestId('monaco-diff')).toHaveTextContent('"type": "doc"');
    fireEvent.change(compare.getByRole('combobox', {name: '显示方式'}), {target: {value: 'preview'}});
    expect(compare.queryByTestId('monaco-diff')).not.toBeInTheDocument();
    expect(compare.getByText('快照正文 1')).toBeInTheDocument();
    fireEvent.keyDown(compare.getByRole('button', {name: '返回文章'}), {key: 'Escape'});
    expect(screen.queryByRole('region', {name: '版本对比'})).not.toBeInTheDocument();
  });

  it.each([{editable: false, commentable: false}, {editable: false, commentable: true}, {
    editable: true,
    commentable: true
  }])(
    '打开版本 Tab 后，按文章实际空间读取正式修订 $editable/$commentable', async permissions => {
      vi.mocked(getWritingHistory).mockResolvedValueOnce([
        revision(5, {origin: 'MANUAL_SAVE', createdByLoginName: 'revision-author'}),
        revision(4), revision(3),
        revision(2, {checkpointNames: ['初稿完成']}), revision(1, {origin: 'CREATE'}),
      ]);
      openArticle(permissions, true);
      await screen.findByRole('textbox', {name: '文章标题'});
      expect(getWritingHistory).not.toHaveBeenCalled();
      fireEvent.click(within(screen.getByRole('complementary')).getByRole('button', {name: '版本'}));
      const panel = within(await screen.findByRole('region', {name: '版本'}));
      const current = (await panel.findByRole('heading', {name: '当前正式版'})).parentElement!;
      expect(current).toHaveTextContent('R5');
      expect(current).toHaveTextContent('revision-author');
      expect(current.querySelector('time')).toHaveAttribute('datetime', '2026-11-12T00:00:00Z');
      expect(getWritingHistory).toHaveBeenCalledWith({scope: detail.article.scope, articleId: 'doc'}, undefined,
        expect.any(AbortSignal));
      const autosaves = panel.getByText('连续自动保存 · 2 条').closest('details')!;
      expect(autosaves).not.toHaveAttribute('open');
      fireEvent.click(autosaves.querySelector('summary')!);
      expect(autosaves).toHaveAttribute('open');
      expect(within(autosaves).getByText('R4')).toBeInTheDocument();
      expect(within(autosaves).getByText('R3')).toBeInTheDocument();
      expect(panel.getByText('初稿完成')).toBeInTheDocument();
      expect(panel.getByText('手动保存')).toBeInTheDocument();
      expect(panel.getByText('创建文章')).toBeInTheDocument();
      expect(screen.getByText('原来的正文')).toBeInTheDocument();
    },
  );

  it('按最后一个修订游标翻页，切换文章时取消旧请求并清空历史面板', async () => {
    vi.mocked(locateWritingArticle).mockImplementation(async articleId => ({
      ...detail, article: {...detail.article, articleId}, editable: false,
    }));
    let oldPageSignal: AbortSignal | undefined;
    let finishOldPage: ((value: RevisionSummary[]) => void) | undefined;
    vi.mocked(getWritingHistory)
      .mockResolvedValueOnce(Array.from({length: 50}, (_, index) => revision(100 - index)))
      .mockImplementationOnce((_target, _before, signal) => {
        oldPageSignal = signal;
        return new Promise(resolve => {
          finishOldPage = resolve;
        });
      })
      .mockResolvedValueOnce([revision(1, {title: '另一篇的新建版本'})]);
    const queryClient = new QueryClient();
    const view = render(articlePage('doc', false, vi.fn(), undefined, false, false, queryClient));
    await screen.findByRole('textbox', {name: '文章标题'});
    fireEvent.click(within(screen.getByRole('complementary')).getByRole('button', {name: '版本'}));
    fireEvent.click(await screen.findByRole('button', {name: '加载更早版本'}));
    await waitFor(() => expect(getWritingHistory).toHaveBeenLastCalledWith({
        scope: detail.article.scope,
        articleId: 'doc'
      }, 51,
      expect.any(AbortSignal)));
    view.rerender(articlePage('other-doc', false, vi.fn(), undefined, false, false, queryClient));
    await screen.findByText('另一篇的新建版本');
    expect(oldPageSignal?.aborted).toBe(true);
    await act(async () => finishOldPage?.([revision(50, {title: '上一篇的迟到结果'})]));
    const panel = within(screen.getByRole('region', {name: '版本'}));
    expect(panel.queryByText('上一篇的迟到结果')).not.toBeInTheDocument();
    expect(panel.queryByText('R100')).not.toBeInTheDocument();
    expect(panel.queryByRole('button', {name: '加载更早版本'})).not.toBeInTheDocument();
    expect(panel.getByText('暂无历史版本')).toBeInTheDocument();
  });

  it('加载更早版本失败时保留历史，保存正文后刷新当前正式版', async () => {
    const firstPage = Array.from({length: 50}, (_, index) => revision(52 - index));
    const older = [revision(2), revision(1, {origin: 'CREATE'})];
    vi.mocked(getWritingHistory)
      .mockResolvedValueOnce(firstPage)
      .mockRejectedValueOnce(new Error('暂时不可用'))
      .mockResolvedValueOnce(older)
      .mockResolvedValueOnce([revision(53, {origin: 'MANUAL_SAVE'}), ...firstPage.slice(0, 49)])
      .mockResolvedValueOnce([firstPage[49], ...older]);
    vi.mocked(submitArticleWrite).mockResolvedValueOnce({
      operationId: 'op', status: 1, delivery: 0, resultVersion: 6,
      acceptedAt: detail.article.updatedAt, completedAt: detail.article.updatedAt,
      value: {articleId: 'doc', articleVersion: 6, revisionNo: 53, contentDigest: 'digest', noChange: false},
    });
    openArticle({article: {...detail.article, revisionNo: 52}});
    const title = await screen.findByRole('textbox', {name: '文章标题'});
    fireEvent.click(within(screen.getByRole('complementary')).getByRole('button', {name: '版本'}));
    const panel = within(await screen.findByRole('region', {name: '版本'}));
    fireEvent.click(await panel.findByRole('button', {name: '加载更早版本'}));
    await panel.findByText('无法读取更早版本');
    expect(panel.getByText('R52')).toBeInTheDocument();
    fireEvent.click(panel.getByRole('button', {name: '加载更早版本'}));
    await panel.findByText('创建文章');
    expect(panel.queryByRole('button', {name: '加载更早版本'})).not.toBeInTheDocument();
    fireEvent.change(title, {target: {value: '新的标题'}});
    fireEvent.click(screen.getByRole('button', {name: '保存文章内容'}));
    await panel.findByText('R53');
    expect(panel.getByRole('heading', {name: '当前正式版'}).parentElement).toHaveTextContent('R53');
    expect(panel.getByText('创建文章')).toBeInTheDocument();
  });

  it('显式插入生成图，重复操作保留同一个正文节点和附件', async () => {
    const scope = detail.article.scope;
    vi.mocked(locateWritingArticle).mockResolvedValue(detail);
    vi.mocked(request).mockImplementation(async url => url === '/arte/workspace/getWorkspace'
      ? {status: 200, data: {success: true, code: '200', data: {scope, name: '写作空间', state: 0, currentRole: 0, version: 1}}}
      : {status: 404});
    vi.mocked(transferArticleImage).mockResolvedValue({httpStatus: 200, body: {success: true, code: '200', desc: 'OK', data: {
      id: 'generated-attachment', name: 'generated.png', mediaType: 'image/png', version: 1,
    }}});
    vi.mocked(readIndependentAttachment).mockResolvedValue(new Blob(['image'], {type: 'image/png'}));
    try {
      render(articlePage('doc', true, undefined, undefined, false, false, undefined, true));
      const paragraph = await screen.findByText('原来的正文');
      const {editor} = paragraph.closest('.tiptap') as HTMLElement & { editor: Editor };
      const sidebar = within(screen.getByRole('complementary'));
      fireEvent.click(sidebar.getByRole('button', {name: 'AI'}));
      fireEvent.click(await sidebar.findByRole('tab', {name: '文章生图'}));
      const insert = await sidebar.findByRole('button', {name: '插入测试插图'});
      expect(transferArticleImage).not.toHaveBeenCalled();
      expect(editor.getJSON().content?.some(node => node.type === 'image')).toBe(false);
      fireEvent.click(insert);
      await waitFor(() => expect(editor.getJSON().content?.filter(node => node.type === 'image')).toEqual([
        expect.objectContaining({attrs: expect.objectContaining({nodeId: 'image-node', attachmentId: 'generated-attachment'})}),
      ]));
      fireEvent.click(insert);
      expect(transferArticleImage).toHaveBeenCalledExactlyOnceWith({scope, articleId: 'doc'}, 'image-work', 'image-task');
      expect(editor.getJSON().content?.filter(node => node.type === 'image')).toHaveLength(1);
    } finally {
      vi.mocked(request).mockReset();
      vi.mocked(transferArticleImage).mockReset();
    }
  });

  it('在插入图片弹窗导入附件，保留图片属性等到确认后再写入正文', async () => {
    const url = 'https://images.example.test/figure.png';
    const replacement = 'https://images.example.test/replacement.png';
    vi.stubGlobal('URL', class extends URL {
      static createObjectURL() {
        return 'blob:article-image-preview';
      }

      static revokeObjectURL() {
      }
    });
    vi.mocked(collaborationWrite)
      .mockRejectedValueOnce(new Error('来源未获授权'))
      .mockResolvedValueOnce({value: {id: 'remote-image-1', name: 'figure.png'}} as never)
      .mockResolvedValueOnce({value: {id: 'remote-image-2', name: 'replacement.png'}} as never);
    let finishRead!: (blob: Blob) => void;
    vi.mocked(readIndependentAttachment).mockReturnValue(new Promise(resolve => {
      finishRead = resolve;
    }));
    vi.mocked(submitArticleWrite).mockResolvedValue({
      operationId: 'op', status: 1, delivery: 0, resultVersion: 6,
      acceptedAt: detail.article.updatedAt, completedAt: detail.article.updatedAt,
      value: {articleId: 'doc', articleVersion: 6, revisionNo: 4, contentDigest: 'digest', noChange: false},
    });
    openArticle({}, true);
    const area = (await screen.findByText('原来的正文')).closest('.tiptap') as HTMLElement & { editor: Editor };
    const {editor} = area;
    expect(screen.queryByRole('button', {name: '导入远程图片'})).not.toBeInTheDocument();
    await runSlashCommand(area, 'image', '通过链接插入图片。');
    const dialog = within(await screen.findByRole('dialog', {name: '插入图片'}));
    const before = editor.getJSON();
    expect(dialog.queryByText(/正文附件剩余名额/)).not.toBeInTheDocument();
    const address = dialog.getByRole('textbox', {name: '图片地址'});
    const run = dialog.getByRole('button', {name: '导入为文章附件'});
    fireEvent.mouseEnter(run);
    expect(await screen.findByRole('tooltip')).toHaveTextContent('导入为文章附件');
    fireEvent.mouseLeave(run);
    fireEvent.click(run);
    expect(await dialog.findByText('请输入图片地址')).toBeInTheDocument();
    expect(vi.mocked(collaborationWrite).mock.calls.some(([path]) => path === 'attachments/importRemoteImage')).toBe(false);
    fireEvent.change(address, {target: {value: url}});
    fireEvent.change(dialog.getByRole('textbox', {name: 'Alt 文本'}), {target: {value: '图像说明'}});
    fireEvent.change(dialog.getByRole('textbox', {name: '图片标题'}), {target: {value: '图像标题'}});
    fireEvent.change(dialog.getByRole('spinbutton', {name: '图片宽度'}), {target: {value: '320'}});
    fireEvent.change(dialog.getByRole('spinbutton', {name: '图片高度'}), {target: {value: '240'}});
    fireEvent.click(run);
    await dialog.findByText('来源未获授权');
    expect(address).toHaveValue(url);
    expect(editor.getJSON()).toEqual(before);
    fireEvent.click(run);
    await waitFor(() => expect(dialog.getByRole('button', {name: /^插\s*入$/})).toBeDisabled());
    fireEvent.keyDown(address, {key: 'Escape'});
    fireEvent.keyDown(dialog.getByRole('textbox', {name: 'Alt 文本'}), {key: 'Enter', ctrlKey: true});
    expect(dialog.getByRole('textbox', {name: 'Alt 文本'})).toBeInTheDocument();
    expect(editor.getJSON()).toEqual(before);
    finishRead(new Blob(['image'], {type: 'image/png'}));
    expect(await dialog.findByRole('status')).toHaveTextContent('已导入图片，链接地址已更新');
    expect(dialog.getByRole('textbox', {name: '图片地址'})).toBe(address);
    const systemAddress = new URL((address as HTMLInputElement).value);
    expect(systemAddress.origin).toBe(window.location.origin);
    expect(systemAddress.pathname).toBe('/arte/article/attachments/read');
    expect(Object.fromEntries(systemAddress.searchParams)).toEqual({
      ...detail.article.scope, id: 'remote-image-1',
    });
    expect(editor.getJSON()).toEqual(before);
    expect(collaborationWrite).toHaveBeenLastCalledWith('attachments/importRemoteImage', {
      scope: detail.article.scope,
      url
    });
    expect(readIndependentAttachment).toHaveBeenCalledWith(detail.article.scope, 'remote-image-1');
    expect(dialog.getByRole('button', {name: '导入为文章附件'})).toBe(run);
    fireEvent.change(address, {target: {value: replacement}});
    expect(dialog.queryByText('已导入图片，链接地址已更新')).not.toBeInTheDocument();
    fireEvent.click(run);
    await dialog.findByText('已导入图片，链接地址已更新');
    expect(new URL((address as HTMLInputElement).value).searchParams.get('id')).toBe('remote-image-2');
    expect(collaborationWrite).toHaveBeenLastCalledWith('attachments/importRemoteImage', {
      scope: detail.article.scope, url: replacement,
    });
    expect(readIndependentAttachment).toHaveBeenLastCalledWith(detail.article.scope, 'remote-image-2');
    const description = dialog.getByRole('textbox', {name: 'Alt 文本'});
    expect(dialog.getByText('(Esc)')).toBeInTheDocument();
    expect(dialog.getByText(/\((Ctrl|⌘) \+ Enter\)/)).toBeInTheDocument();
    fireEvent.keyDown(description, {key: 'Enter', ctrlKey: true, isComposing: true});
    fireEvent.keyDown(description, {key: 'Enter', ctrlKey: true, repeat: true});
    expect(editor.getJSON()).toEqual(before);
    fireEvent.keyDown(description, {key: 'Enter', ctrlKey: true});
    await waitFor(() => expect(screen.queryByRole('dialog', {name: '插入图片'})).not.toBeInTheDocument());
    const picture = await screen.findByRole('img', {name: '图像说明'});
    expect(picture).not.toHaveAttribute('title');
    fireEvent.mouseEnter(picture);
    expect(await screen.findByRole('tooltip')).toHaveTextContent('图像标题');
    fireEvent.mouseLeave(picture);
    expect(picture).toHaveAttribute('width', '320');
    expect(picture).toHaveAttribute('height', '240');
    fireEvent.click(screen.getByRole('button', {name: '保存文章内容'}));
    await waitFor(() => expect(submitArticleWrite).toHaveBeenCalled());
    const saved = vi.mocked(submitArticleWrite).mock.lastCall?.[0].body as { document: { json: object } };
    const json = JSON.stringify(saved.document.json);
    expect(json).toContain('"attachmentId":"remote-image-2"');
    expect(json).not.toContain('remote-image-1');
    expect(json).not.toContain(replacement);
    expect(json).not.toContain(systemAddress.href);
  });

  it('斜杠图片命令打开同一个弹窗，重新填写地址后可以直接插入外链', async () => {
    const url = 'https://images.example.test/first.png';
    const external = 'https://images.example.test/second.png';
    vi.mocked(collaborationWrite).mockResolvedValueOnce({value: {id: 'abandoned', name: 'first.png'}} as never);
    vi.mocked(readIndependentAttachment).mockResolvedValue(new Blob(['image'], {type: 'image/png'}));
    openArticle({}, true);
    const paragraph = await screen.findByText('原来的正文');
    const area = paragraph.closest('.tiptap') as HTMLElement & { editor: Editor };
    const {editor} = area;
    await runSlashCommand(area, 'image', '通过链接插入图片。');
    const dialog = within(await screen.findByRole('dialog', {name: '插入图片'}));
    fireEvent.change(dialog.getByRole('textbox', {name: '图片地址'}), {target: {value: url}});
    fireEvent.click(dialog.getByRole('button', {name: '导入为文章附件'}));
    await dialog.findByText('已导入图片，链接地址已更新');
    expect(dialog.queryByRole('button', {name: '更换来源'})).not.toBeInTheDocument();
    fireEvent.change(dialog.getByRole('textbox', {name: '图片地址'}), {target: {value: external}});
    fireEvent.click(dialog.getByRole('button', {name: /^插\s*入$/}));
    await waitFor(() => expect(screen.queryByRole('dialog', {name: '插入图片'})).not.toBeInTheDocument());
    expect(editor.getText({blockSeparator: ''})).toBe('原来的正文');
    expect(editor.getJSON().content).toContainEqual(expect.objectContaining({
      type: 'image', attrs: expect.objectContaining({src: external, attachmentId: null}),
    }));
  });

  it('保存未通过正文校验时显示原因并定位到出错的图片', async () => {
    const reason = '图片地址无效，请使用 HTTPS 地址或重新插入附件。';
    const desc = `文章正文无效：第 2 个正文块，${reason}`;
    vi.mocked(submitArticleWrite).mockRejectedValue(new AiApiError(422, {
      code: 'INVALID_DOCUMENT', desc, data: {path: [2], reason},
    }));
    openArticle({}, true);
    const area = (await screen.findByText('原来的正文')).closest('.tiptap') as HTMLElement & { editor: Editor };
    const {editor} = area;
    const position = editor.state.doc.content.size;
    act(() => {
      editor.commands.insertContentAt(position, {
        type: 'image', attrs: {
          src: 'http://pasted.example/image.png', alt: '待修正图片',
        }
      });
    });
    await screen.findByRole('img', {name: '待修正图片'});
    const imageNode = editor.view.nodeDOM(position) as HTMLElement;
    const scroll = vi.spyOn(imageNode, 'scrollIntoView').mockImplementation(() => undefined);
    try {
      fireEvent.click(screen.getByRole('button', {name: '保存文章内容'}));
      expect(await screen.findByText(desc)).toBeInTheDocument();
      fireEvent.click(screen.getByRole('button', {name: '定位问题内容'}));
      expect(scroll).toHaveBeenCalledWith({behavior: 'smooth', block: 'center'});
      expect(screen.getByRole('img', {name: '待修正图片'})).toBeInTheDocument();
      act(() => {
        editor.commands.insertContentAt(1, '继续编辑。');
      });
      expect(screen.queryByRole('button', {name: '定位问题内容'})).not.toBeInTheDocument();
    } finally {
      scroll.mockRestore();
    }
  });

  it('拖入本地文件后上传并插入附件，工具栏不再提供上传按钮', async () => {
    const file = new File(['local document'], '资料.pdf', {type: 'application/pdf'});
    vi.mocked(uploadAttachment).mockResolvedValue({
      id: 'local-file', name: file.name, mediaType: 'application/octet-stream', version: 1,
    });
    openArticle({}, true);
    const area = (await screen.findByText('原来的正文')).closest('.tiptap') as HTMLElement & { editor: Editor };
    expect(screen.queryByRole('button', {name: '上传附件'})).not.toBeInTheDocument();
    const dropPosition = vi.spyOn(area.editor.view, 'posAtCoords').mockReturnValue({pos: 1, inside: 0});
    try {
      fireEvent.drop(area, {dataTransfer: {files: [file]}});
      await screen.findByRole('button', {name: '下载 资料.pdf'});
      expect(uploadAttachment).toHaveBeenCalledWith(detail.article.scope, file);
      expect(area.editor.getJSON().content).toContainEqual(expect.objectContaining({
        type: 'fileAttachment', attrs: expect.objectContaining({attachmentId: 'local-file', name: '资料.pdf'}),
      }));
    } finally {
      dropPosition.mockRestore();
    }
  });

  it('只在上传超限时显示附件名额提示，选定可插入文件后关闭提示', async () => {
    const document = JSON.parse(detail.document.canonicalJson);
    document.content.push(...Array.from({length: 511}, (_, index) => ({
      type: 'fileAttachment',
      attrs: {nodeId: `file-block-${index}`, attachmentId: 'existing-file', name: '已有资料.pdf'},
    })));
    const file = new File(['document'], '新资料.pdf', {type: 'application/pdf'});
    vi.mocked(uploadAttachment).mockResolvedValue({
      id: 'last-file', name: file.name, mediaType: 'application/octet-stream', version: 1,
    });
    openArticle({document: {...detail.document, canonicalJson: JSON.stringify(document)}}, true);
    const area = (await screen.findByText('原来的正文')).closest('.tiptap')!;
    expect(screen.queryByText(/正文附件剩余名额|本次插入超过附件名额/)).not.toBeInTheDocument();

    const skipped = new File(['other document'], '不插入.pdf', {type: 'application/pdf'});
    fireEvent.paste(area, {clipboardData: {files: [file, skipped], getData: () => ''}});
    expect(await screen.findByText(/本次要插入 2 个，还能插入 1 个/)).toBeVisible();
    expect(uploadAttachment).not.toHaveBeenCalled();

    fireEvent.click(screen.getByRole('button', {name: '选择要插入的附件'}));
    const attachmentDialog = await screen.findByRole('dialog', {name: '选择要插入的附件'});
    const chooser = within(attachmentDialog);
    const selection = chooser.getByRole('checkbox', {name: file.name});
    fireEvent.keyDown(selection, {key: 'Enter', ctrlKey: true});
    expect(uploadAttachment).not.toHaveBeenCalled();
    fireEvent.click(selection);
    expect(chooser.getByRole('checkbox', {name: skipped.name})).toBeDisabled();
    expect(chooser.getByText(/\((Ctrl|⌘) \+ Enter\)/)).toBeInTheDocument();
    fireEvent.keyDown(selection, {key: 'Enter', ctrlKey: true});
    expect(await screen.findByRole('button', {name: '下载 新资料.pdf'})).toBeVisible();
    await waitFor(() => expect(screen.queryByText(/正文附件剩余名额|正文附件超限|本次插入超过附件名额/)).not.toBeInTheDocument());
    expect(uploadAttachment).toHaveBeenCalledExactlyOnceWith(detail.article.scope, file);
  });

  it('正文附件超限时从管理侧栏移除指定引用，保留重复引用和其他编辑', async () => {
    openArticle({}, true);
    const area = (await screen.findByText('原来的正文')).closest('.tiptap') as HTMLElement & { editor: Editor };
    act(() => {
      area.editor.commands.insertContentAt(1, '需要保留的修改。');
      area.editor.commands.insertContentAt(area.editor.state.doc.content.size, Array.from({length: 513}, (_, index) => ({
        type: 'fileAttachment', attrs: {nodeId: `overflow-${index}`, attachmentId: 'same-file', name: '同一份资料.pdf'},
      })));
    });
    expect(await screen.findByText('正文附件超限')).toBeVisible();
    expect(screen.queryByRole('button', {name: '撤销本次插入'})).not.toBeInTheDocument();
    fireEvent.click(screen.getByRole('button', {name: '保存文章内容'}));
    expect(submitArticleWrite).not.toHaveBeenCalled();
    fireEvent.click(screen.getByRole('button', {name: '管理正文附件'}));
    const manager = within(await screen.findByRole('dialog', {name: '管理正文附件'}));
    const lastReference = manager.getByText(/正文第 513 处/).closest('label')!;
    fireEvent.click(within(lastReference).getByRole('checkbox'));
    expect(manager.getByText(/移除后 512 \/ 512/)).toBeVisible();
    fireEvent.click(manager.getByRole('button', {name: '移除所选引用'}));
    await waitFor(() => expect(screen.queryByText('正文附件超限')).not.toBeInTheDocument());
    expect(area.editor.getText()).toContain('需要保留的修改。');
    expect(area.editor.getJSON().content?.some(node => node.attrs?.nodeId === 'overflow-512')).toBe(false);
    expect(area.editor.getJSON().content?.filter(node => node.attrs?.attachmentId === 'same-file')).toHaveLength(512);
    fireEvent.click(screen.getByRole('button', {name: '保存文章内容'}));
    await waitFor(() => expect(submitArticleWrite).toHaveBeenCalledTimes(1));
  });

  it('保存因附件超限被拒后，撤销本次插入会恢复被替换的正文', async () => {
    const file = new File(['document'], '刚上传的资料.pdf', {type: 'application/pdf'});
    vi.mocked(uploadAttachment).mockResolvedValue({
      id: 'new-file', name: file.name, mediaType: 'application/octet-stream', version: 1,
    });
    vi.mocked(submitArticleWrite).mockRejectedValueOnce(new AiApiError(422, {
      code: 'ATTACHMENT_REFERENCE_LIMIT', desc: '每版正文最多引用 512 个附件',
    }));
    openArticle({}, true);
    const area = (await screen.findByText('原来的正文')).closest('.tiptap') as HTMLElement & { editor: Editor };
    act(() => {
      area.editor.commands.insertContentAt(1, '此前未保存的修改。');
      area.editor.commands.selectAll();
    });
    const before = area.editor.getJSON();
    fireEvent.paste(area, {clipboardData: {files: [file], getData: () => ''}});
    await screen.findByRole('button', {name: `下载 ${file.name}`});
    fireEvent.click(screen.getByRole('button', {name: '保存文章内容'}));
    fireEvent.click(await screen.findByRole('button', {name: '撤销本次插入'}));
    expect(area.editor.getJSON()).toEqual(before);
    await waitFor(() => expect(screen.queryByText('正文附件超限')).not.toBeInTheDocument());
  });

  it.each([false, true])('拖放期间重映射插入位置，放弃已删除的目标段落（删除=%s）', async deleted => {
    let finish!: (attachment: Awaited<ReturnType<typeof uploadAttachment>>) => void;
    vi.mocked(uploadAttachment).mockImplementationOnce(() => new Promise(resolve => {
      finish = resolve;
    }))
      .mockResolvedValueOnce({id: 'drop-2', name: '第二个.pdf', mediaType: 'application/octet-stream', version: 1});
    const doc = JSON.parse(detail.document.canonicalJson);
    doc.content.push({type: 'paragraph', attrs: {nodeId: 'drop'}, content: [{type: 'text', text: '目标段落'}]});
    openArticle({document: {...detail.document, canonicalJson: JSON.stringify(doc)}}, true);
    const area = (await screen.findByText('原来的正文')).closest('.tiptap') as HTMLElement & { editor: Editor };
    const editor = area.editor;
    const from = editor.state.doc.child(0).nodeSize;
    vi.spyOn(editor.view, 'posAtCoords').mockReturnValue({pos: from + 1, inside: from});
    fireEvent.drop(area, {dataTransfer: {files: [new File(['a'], '第一个.pdf'), new File(['b'], '第二个.pdf')]}});
    act(() => {
      if (deleted) editor.commands.deleteRange({from, to: from + editor.state.doc.child(1).nodeSize});
      else editor.commands.insertContentAt(1, '前面新增');
      editor.commands.setTextSelection(1);
      finish({id: 'drop-1', name: '第一个.pdf', mediaType: 'application/octet-stream', version: 1});
    });
    if (deleted) {
      expect(await screen.findByText(/附件插入位置已删除/)).toBeVisible();
      expect(editor.getJSON().content?.some(node => node.type === 'fileAttachment')).toBe(false);
    } else {
      await screen.findByRole('button', {name: '下载 第二个.pdf'});
      expect(editor.getJSON().content?.map(node => node.type)).toEqual(['paragraph', 'fileAttachment', 'fileAttachment', 'paragraph']);
      expect(editor.getJSON().content?.slice(1, 3).map(node => node.attrs?.attachmentId)).toEqual(['drop-1', 'drop-2']);
      expect(editor.state.selection.from).toBe(1);
    }
  });

  it('私有音视频可编辑，切到阅读模式时关闭弹窗并隐藏编辑控件', async () => {
    vi.stubGlobal('URL', class extends URL {
      static createObjectURL() {
        return 'blob:private-media';
      }

      static revokeObjectURL() {
      }
    });
    vi.mocked(readAttachment).mockResolvedValue(new File(['media'], '本地媒体', {type: 'audio/mpeg'}));
    const doc = JSON.parse(detail.document.canonicalJson);
    doc.content.push(...privateMedia.slice(1, 3));
    vi.mocked(locateWritingArticle).mockResolvedValue({
      ...detail, document: {...detail.document, canonicalJson: JSON.stringify(doc)}, commentable: true,
    });
    render(<ConfigProvider theme={{token: {motion: false}}}>{articlePage('doc', true)}</ConfigProvider>);
    const area = (await screen.findByText('原来的正文')).closest('.tiptap') as HTMLElement & { editor: Editor };
    await waitFor(() => expect(area.querySelector('audio')).toHaveAttribute('src', 'blob:private-media'));
    fireEvent.doubleClick(area.querySelector('audio')!);
    const audio = within(await screen.findByRole('dialog', {name: '修改音频'}));
    expect(audio.getByRole('textbox', {name: '音频地址'})).toHaveAttribute('readonly');
    const loop = audio.getByRole('checkbox', {name: '循环播放'});
    fireEvent.click(loop);
    expect(audio.getByText(/\((Ctrl|⌘) \+ Enter\)/)).toBeInTheDocument();
    fireEvent.keyDown(loop, {key: 'Enter', ctrlKey: true});
    expect(area.editor.getJSON().content?.find(node => node.type === 'audio')?.attrs)
      .toMatchObject({attachmentId: 'private-audio', src: '', loop: true});
    await waitFor(() => expect(screen.queryByRole('dialog', {name: '修改音频'})).not.toBeInTheDocument());
    expect(area.querySelectorAll('[data-video-resize-handle]')).toHaveLength(4);
    fireEvent.doubleClick(area.querySelector('video')!);
    const video = within(await screen.findByRole('dialog', {name: '修改视频'}));
    const playerTitle = video.getByRole('textbox', {name: '播放器标题'});
    fireEvent.change(playerTitle, {target: {value: '私有视频标题'}});
    expect(video.getByText('(Esc)')).toBeInTheDocument();
    fireEvent.keyDown(playerTitle, {key: 'Enter', metaKey: true});
    expect(area.editor.getJSON().content?.find(node => node.type === 'video')?.attrs)
      .toMatchObject({attachmentId: 'private-video', src: '', title: '私有视频标题'});
    await waitFor(() => expect(screen.queryByRole('dialog', {name: '修改视频'})).not.toBeInTheDocument());
    fireEvent.doubleClick(area.querySelector('video')!);
    await waitFor(() => expect(screen.getByRole('dialog', {name: '修改视频'})).toBeVisible());
    fireEvent.click(screen.getByRole('button', {name: '编辑模式'}));
    fireEvent.click(await screen.findByText('阅读模式'));
    await waitFor(() => expect(screen.queryByRole('dialog', {name: '修改视频'})).not.toBeInTheDocument());
    expect(area.querySelectorAll('[data-video-resize-handle]')).toHaveLength(0);
    fireEvent.doubleClick(area.querySelector('audio')!);
    expect(screen.queryByRole('dialog', {name: '修改音频'})).not.toBeInTheDocument();
    fireEvent.click(screen.getByRole('button', {name: '阅读模式'}));
    fireEvent.click(await screen.findByText('编辑模式'));
    expect(area.querySelectorAll('[data-video-resize-handle]')).toHaveLength(4);
    const editAudio = within(area).getByRole('button', {name: '修改音频'});
    expect(editAudio).not.toHaveAttribute('title');
    fireEvent.focus(editAudio);
    expect(await screen.findByRole('tooltip')).toHaveTextContent('修改音频');
    fireEvent.blur(editAudio);
    fireEvent.click(screen.getByRole('button', {name: '编辑模式'}));
    // Popover 会保留已隐藏的旧菜单；只操作当前可见实例。
    let revise: HTMLElement | undefined;
    await waitFor(() => {
      const options = screen.getAllByText('修订模式').filter(element => !element.closest('.ant-popover-hidden'));
      expect(options).toHaveLength(1);
      revise = options[0];
    });
    fireEvent.click(revise!);
    expect(area.querySelectorAll('[data-video-resize-handle]')).toHaveLength(0);
  });

  it('编辑器图片离屏不读取，解码失败后可重试，滚动返回复用新图片', async () => {
    const updates = new Map<Element, (visible: boolean) => void>();
    vi.stubGlobal('IntersectionObserver', class {
      constructor(private callback: IntersectionObserverCallback) {}
      observe(target: Element) {
        updates.set(target, isIntersecting => this.callback([{target, isIntersecting} as IntersectionObserverEntry],
          this as unknown as IntersectionObserver));
      }
      unobserve(target: Element) { updates.delete(target); }
      disconnect() {}
    });
    let step = 0;
    const revoke = vi.fn();
    vi.stubGlobal('URL', class extends URL {
      static createObjectURL() { return `blob:body-${++step}`; }
      static revokeObjectURL = revoke;
    });
    vi.mocked(readAttachment).mockResolvedValue(new Blob(['image']));
    const doc = JSON.parse(detail.document.canonicalJson);
    doc.content.push(privateMedia[0]);
    openArticle({document: {...detail.document, canonicalJson: JSON.stringify(doc)}}, true);
    const observed = () => [...updates.keys()].find(el => el.closest('[data-article-attachment="private-img"]'));
    await waitFor(() => expect(observed()).toBeDefined());
    const element = observed();
    const show = element && updates.get(element);
    if (!show) throw new Error('未观察到正文图片');
    expect(readAttachment).not.toHaveBeenCalled();
    act(() => show(true));
    fireEvent.error(await screen.findByAltText('原始图像'));
    expect(revoke).toHaveBeenCalledWith('blob:body-1');
    fireEvent.click(await screen.findByRole('button', {name: /重试/}));
    expect(await screen.findByAltText('原始图像')).toHaveAttribute('src', 'blob:body-2');
    await act(async () => show(false));
    expect(screen.queryByAltText('原始图像')).toBeNull();
    await act(async () => show(true));
    expect(await screen.findByAltText('原始图像')).toHaveAttribute('src', 'blob:body-2');
    expect(readAttachment).toHaveBeenCalledTimes(2);
  });

  it.each(['通知', '历史'])('%s确认撤权后清除正文图片，重新验证成功前不恢复', async source => {
    const revoke = vi.fn();
    let step = 0;
    vi.stubGlobal('URL', class extends URL {
      static createObjectURL() { return `blob:permission-${++step}`; }
      static revokeObjectURL = revoke;
    });
    const doc = JSON.parse(detail.document.canonicalJson);
    doc.content.push(privateMedia[0]);
    const article = {...detail, document: {...detail.document, canonicalJson: JSON.stringify(doc)}};
    vi.mocked(locateWritingArticle).mockResolvedValue(article);
    vi.mocked(getWritingArticle).mockResolvedValue(article);
    vi.mocked(readAttachment).mockResolvedValue(new Blob(['image']));
    const denied = Promise.withResolvers<{status: number; data: {success: boolean}}>();
    const allowed = Promise.withResolvers<void>();
    let polls = 0;
    vi.mocked(request).mockImplementation(async path => {
      if (path !== '/arte/article/events') return {status: 200, data: {success: true, data: []}};
      if (++polls === 1) return denied.promise;
      await allowed.promise;
      return {status: 200, data: {success: true, data: {items: [], next: 1}}};
    });
    vi.mocked(getWritingHistory).mockRejectedValueOnce(new AiApiError(403, {})).mockImplementationOnce(async () => {
      await allowed.promise;
      return [revision(3)];
    });
    try {
      render(articlePage('doc', true, undefined, undefined, false, false, undefined, false, source === '通知'));
      expect(await screen.findByAltText('原始图像')).toHaveAttribute('src', 'blob:permission-1');
      if (source === '通知') denied.resolve({status: 403, data: {success: false}});
      else await openVersions();
      await waitFor(() => expect(revoke).toHaveBeenCalledWith('blob:permission-1'));
      expect(screen.queryByAltText('原始图像')).toBeNull();
      fireEvent.click(await screen.findByRole('button', {name: /重\s*试/}));
      await waitFor(() => expect(source === '通知' ? polls : vi.mocked(getWritingHistory).mock.calls.length).toBe(2));
      expect(readAttachment).toHaveBeenCalledOnce();
      allowed.resolve();
      expect(await screen.findByAltText('原始图像')).toHaveAttribute('src', 'blob:permission-2');
      expect(readAttachment).toHaveBeenCalledTimes(2);
    } finally {
      vi.mocked(request).mockReset();
    }
  });

  it('保存正文后保持已加载的图片和音视频节点', async () => {
    vi.stubGlobal('URL', class extends URL {
      static createObjectURL() {
        return 'blob:private-media';
      }

      static revokeObjectURL() {
      }
    });
    vi.mocked(readAttachment).mockResolvedValue(new Blob(['media']));
    vi.mocked(submitArticleWrite).mockResolvedValue({
      operationId: 'op', status: 1, delivery: 0, resultVersion: 6,
      acceptedAt: detail.article.updatedAt, completedAt: detail.article.updatedAt,
      value: {articleId: 'doc', articleVersion: 6, revisionNo: 4, contentDigest: 'digest', noChange: false},
    });
    const doc = JSON.parse(detail.document.canonicalJson);
    doc.content.push(...privateMedia.slice(0, 3));
    openArticle({document: {...detail.document, canonicalJson: JSON.stringify(doc)}}, true);
    const image = await screen.findByAltText('原始图像');
    expect(image).toHaveRole('img');
    const area = image.closest('.tiptap')!;
    await waitFor(() => expect(area.querySelector('audio')).toHaveAttribute('src', 'blob:private-media'));
    await waitFor(() => expect(area.querySelector('video')).toHaveAttribute('src', 'blob:private-media'));
    const audio = area.querySelector('audio');
    const video = area.querySelector('video');
    const reads = vi.mocked(readAttachment).mock.calls.length;
    fireEvent.change(screen.getByRole('textbox', {name: '文章标题'}), {target: {value: '保存后的标题'}});
    fireEvent.click(screen.getByRole('button', {name: '保存文章内容'}));
    await waitFor(() => expect(screen.getByText(/保存成功/)).toBeInTheDocument());
    expect(vi.mocked(readAttachment)).toHaveBeenCalledTimes(reads);
    expect(screen.getByRole('img', {name: '原始图像'})).toBe(image);
    expect(area.querySelector('audio')).toBe(audio);
    expect(area.querySelector('video')).toBe(video);
  });

  it.each(['阅读模式', '修订模式'])('%s可以复制表格、下载音视频附件和打开原视频', async mode => {
    vi.stubGlobal('URL', class extends URL {
      static createObjectURL(file: File) {
        return `blob:${file.name}`;
      }

      static revokeObjectURL() {
      }
    });
    vi.mocked(readAttachment).mockImplementation(async (_target, id) =>
      new File(['media'], id === 'private-audio' ? 'sound.mp3' : 'clip.mp4'));
    const doc = JSON.parse(detail.document.canonicalJson);
    const table = structuredClone(attachmentTable);
    table.content[0].content[0].content.pop();
    doc.content.push(table, ...privateMedia.slice(1, 3));
    vi.mocked(locateWritingArticle).mockResolvedValue({
      ...detail, document: {...detail.document, canonicalJson: JSON.stringify(doc)}, commentable: true,
    });
    const write = vi.spyOn(navigator.clipboard, 'write').mockResolvedValue(undefined);
    const writeText = vi.spyOn(ClipboardUtil, 'writeText').mockResolvedValue(true);
    const open = vi.spyOn(window, 'open').mockReturnValue(null);
    const downloaded: string[][] = [];
    const click = vi.spyOn(HTMLAnchorElement.prototype, 'click').mockImplementation(function (this: HTMLAnchorElement) {
      downloaded.push([this.href, this.download]);
    });
    try {
      render(<App>{articlePage('doc', true)}</App>);
      fireEvent.click(await screen.findByRole('button', {name: '编辑模式'}));
      fireEvent.click(await screen.findByText(mode));
      const area = (await screen.findByText('原来的正文')).closest('.tiptap') as HTMLElement & { editor: Editor };
      const content = within(area);
      expect(area.editor.isEditable).toBe(false);
      const before = area.editor.getJSON();

      fireEvent.mouseMove(content.getByText('图像说明'));
      fireEvent.click(content.getByRole('button', {name: '复制表格'}));
      expect(write).toHaveBeenCalledOnce();
      const [item] = write.mock.calls[0][0];
      expect(await (await item.getType('text/html')).text()).toContain('<table');
      fireEvent.click(content.getByRole('button', {name: '复制为 Markdown'}));
      expect(writeText).toHaveBeenCalledWith(expect.stringMatching(/\|\s*图像说明\s*\|/));
      expect(content.queryByRole('button', {name: /剪切表格|表格样式|删除表格/})).not.toBeInTheDocument();

      await waitFor(() => expect(content.getByRole('button', {name: '下载音频'})).toBeEnabled());
      fireEvent.click(content.getByRole('button', {name: '下载音频'}));
      fireEvent.click(content.getByRole('button', {name: '下载视频附件'}));
      expect(downloaded).toEqual([['blob:sound.mp3', 'sound.mp3'], ['blob:clip.mp4', 'clip.mp4']]);
      fireEvent.click(content.getByRole('button', {name: '在新标签页打开原视频'}));
      expect(open).toHaveBeenCalledWith('blob:clip.mp4', '_blank', 'noopener,noreferrer');
      expect(content.queryByRole('button', {name: /修改音频|删除音频|修改视频|删除视频|调整视频大小/})).not.toBeInTheDocument();
      expect(area.editor.getJSON()).toEqual(before);
    } finally {
      click.mockRestore();
      open.mockRestore();
      write.mockRestore();
      writeText.mockRestore();
    }
  });

  it('恢复正文 Tab 和表格快捷键，表格内 Tab 保留单元格导航', async () => {
    openArticle();
    const area = (await screen.findByText('原来的正文')).closest('.tiptap') as HTMLElement & { editor: Editor };
    const editor = area.editor;
    const mod = /Mac|iP(hone|ad|od)/.test(navigator.platform) ? {metaKey: true} : {ctrlKey: true};
    act(() => {
      editor.commands.setTextSelection(2);
    });
    fireEvent.keyDown(area, {key: 'Tab'});
    expect(editor.getText()).toContain('原\t来的正文');
    fireEvent.keyDown(area, {key: 't', code: 'KeyT', keyCode: 84, altKey: true, shiftKey: true, ...mod});
    expect(area.querySelectorAll('table tr')).toHaveLength(3);
    const tableStyle = within(area).getByRole('button', {name: '表格样式'});
    expect(tableStyle).not.toHaveAttribute('title');
    fireEvent.mouseOver(tableStyle);
    expect(await screen.findByRole('tooltip', {name: '表格样式'})).toBeInTheDocument();
    expect(await screen.findByRole('checkbox', {name: '表头着色'})).toBeInTheDocument();
    fireEvent.mouseOut(tableStyle);
    const before = editor.state.selection.from;
    fireEvent.keyDown(area, {key: 'Tab'});
    expect(editor.state.selection.from).toBeGreaterThan(before);
    fireEvent.keyDown(area, {key: 'Enter', ...mod});
    expect(area.querySelectorAll('table tr')).toHaveLength(4);
    fireEvent.keyDown(area, {key: 'Backspace', ...mod});
    expect(area.querySelectorAll('table tr')).toHaveLength(3);
  });

  it('在插入表格弹窗显示 Mac 键位，Esc 取消，Command + Enter 插入', async () => {
    const platform = vi.spyOn(navigator, 'platform', 'get').mockReturnValue('MacIntel');
    try {
      vi.mocked(locateWritingArticle).mockResolvedValue(detail);
      render(<ConfigProvider theme={{token: {motion: false}}}>{articlePage('doc', false)}</ConfigProvider>);
      const area = (await screen.findByText('原来的正文')).closest('.tiptap')!;
      const insertTable = screen.getByRole('button', {name: '插入表格'});
      fireEvent.click(insertTable);
      const dialog = await screen.findByRole('dialog', {name: '插入表格'});
      const rows = within(dialog).getByRole('spinbutton', {name: '行数'});
      expect(within(dialog).getByText('(Esc)')).toBeInTheDocument();
      expect(within(dialog).getByText('(⌘ + Enter)')).toBeInTheDocument();
      fireEvent.keyDown(rows, {key: 'Escape'});
      await waitFor(() => expect(dialog).not.toBeInTheDocument());
      expect(area.querySelector('table')).toBeNull();

      fireEvent.click(insertTable);
      const reopened = within(await screen.findByRole('dialog', {name: '插入表格'}));
      const columns = reopened.getByRole('spinbutton', {name: '列数'});
      fireEvent.change(columns, {target: {value: '2'}});
      fireEvent.keyDown(columns, {key: 'Enter', metaKey: true});
      await waitFor(() => expect(area.querySelectorAll('table tr')).toHaveLength(3));
      expect(area.querySelector('table tr')?.children).toHaveLength(2);
    } finally {
      platform.mockRestore();
    }
  });

  it('块级公式支持原位和弹窗编辑、删除，修订和阅读模式只允许复制与收起', async () => {
    const document = JSON.parse(detail.document.canonicalJson);
    document.content.push(
      {type: 'blockMath', attrs: {nodeId: 'block-formula', latex: 'x^2'}},
      {
        type: 'codeBlock', attrs: {nodeId: 'fenced-formula', language: 'latex'},
        content: [{type: 'text', text: 'x^2\ny^2\nz^2\nw^2'}]
      },
    );
    vi.mocked(locateWritingArticle).mockResolvedValue({
      ...detail, document: {...detail.document, canonicalJson: JSON.stringify(document)}, commentable: true,
    });
    const copy = vi.spyOn(ClipboardUtil, 'writeText').mockResolvedValue(true);
    try {
      render(<ConfigProvider theme={{token: {motion: false}}}>{articlePage('doc', true)}</ConfigProvider>);
      const area = (await screen.findByText('原来的正文')).closest('.tiptap') as HTMLElement & { editor: Editor };
      const formulaElement = area.querySelector<HTMLElement>('[data-type="block-math"]')!;
      const formula = within(formulaElement);
      const fenced = within(area.querySelector<HTMLElement>('.node-codeBlock')!);
      const savedLatex = () => area.editor.getJSON().content?.find(node => node.type === 'blockMath')?.attrs?.latex;
      const editInPlace = () => {
        fireEvent.click(formula.getByRole('button', {name: '原位编辑公式'}));
        return formula.getByRole('textbox', {name: '公式 LaTeX 文本'});
      };
      const input = editInPlace();
      expect(screen.queryByRole('dialog')).not.toBeInTheDocument();
      fireEvent.change(input, {target: {value: 'x^{'}});
      fireEvent.blur(input);
      expect(formula.getByRole('alert')).toHaveTextContent('LaTeX 格式有误');
      expect(input).toHaveValue('x^{');
      expect(savedLatex()).toBe('x^2');
      const restore = formula.getByRole('button', {name: '恢复原公式'});
      act(() => restore.focus());
      fireEvent.click(restore);
      expect(formula.getByRole('textbox')).toBe(input);
      expect(input).toHaveValue('x^2');
      expect(input).toHaveFocus();
      expect(formula.queryByRole('alert')).not.toBeInTheDocument();
      expect(savedLatex()).toBe('x^2');

      fireEvent.change(input, {target: {value: 'x^{'}});
      fireEvent.blur(input);
      fireEvent.change(input, {target: {value: 'x^{3}'}});
      fireEvent.blur(input);
      expect(formula.queryByRole('textbox')).not.toBeInTheDocument();
      expect(savedLatex()).toBe('x^{3}');

      fireEvent.click(formula.getByRole('button', {name: '编辑数学公式'}));
      const dialog = within(await screen.findByRole('dialog', {name: '编辑数学公式'}));
      const modalInput = dialog.getByRole('textbox');
      const save = dialog.getByRole('button', {name: /^保\s*存$/});
      expect(modalInput).toHaveValue('x^{3}');
      fireEvent.change(modalInput, {target: {value: 'x^{'}});
      expect(save).toBeDisabled();
      fireEvent.keyDown(modalInput, {key: 'Enter', ctrlKey: true});
      expect(savedLatex()).toBe('x^{3}');
      fireEvent.change(modalInput, {target: {value: 'x^4'}});
      expect(within(save).getByText(/\((Ctrl|⌘) \+ Enter\)/)).toBeInTheDocument();
      fireEvent.keyDown(modalInput, {key: 'Enter', metaKey: true});
      expect(savedLatex()).toBe('x^4');
      await waitFor(() => expect(screen.queryByRole('dialog')).not.toBeInTheDocument());

      fireEvent.click(formula.getByRole('button', {name: '复制 LaTeX'}));
      expect(fenced.getByRole('button', {name: '删除代码块'})).toBeInTheDocument();
      const savedDocument = area.editor.getJSON();
      let currentMode = '编辑模式';
      for (const nextMode of ['修订模式', '阅读模式']) {
        fireEvent.click(screen.getByRole('button', {name: currentMode}));
        fireEvent.click(await screen.findByText(nextMode));
        const collapse = formula.getByRole('button', {name: '收起公式'});
        expect(formula.getAllByRole('button')).toHaveLength(2);
        expect(formula.queryByRole('button', {name: '删除公式'})).not.toBeInTheDocument();
        expect(fenced.getAllByRole('button')).toHaveLength(3);
        expect(fenced.getByRole('button', {name: '复制代码'})).toBeInTheDocument();
        expect(fenced.getByRole('button', {name: '自动折行'})).toBeInTheDocument();
        expect(fenced.getByRole('button', {name: '折叠代码块'})).toBeInTheDocument();
        act(() => {
          area.editor.commands.setNodeSelection(area.editor.state.doc.firstChild!.nodeSize);
        });
        fireEvent.keyDown(area, {key: 'Backspace'});
        fireEvent.keyDown(area, {key: 'Delete'});
        fireEvent.click(collapse);
        expect(formulaElement.querySelector('.block-math-inner')).not.toBeInTheDocument();
        const expand = formula.getByRole('button', {name: '展开公式'});
        expect(expand).toHaveAttribute('aria-expanded', 'false');
        fireEvent.click(formula.getByRole('button', {name: '复制 LaTeX'}));
        fireEvent.click(expand);
        expect(formulaElement.querySelector('.block-math-inner')).toBeInTheDocument();
        expect(area.editor.getJSON()).toEqual(savedDocument);
        currentMode = nextMode;
      }
      expect(copy.mock.calls).toEqual([['x^4'], ['x^4'], ['x^4']]);
      fireEvent.click(screen.getByRole('button', {name: currentMode}));
      fireEvent.click(await screen.findByText('编辑模式'));
      fireEvent.click(formula.getByRole('button', {name: '删除公式'}));
      expect(formulaElement).not.toBeInTheDocument();
      expect(area.editor.getJSON()).toEqual({
        ...savedDocument,
        content: savedDocument.content?.filter(node => node.attrs?.nodeId !== 'block-formula'),
      });
    } finally {
      copy.mockRestore();
    }
  });

  it('代码块和 Mermaid 的图标使用顶部按钮同款提示，并保留原有操作', async () => {
    vi.mocked(locateWritingArticle).mockResolvedValue(detail);
    render(<ConfigProvider theme={{token: {motion: false}}}>{articlePage('doc', false)}</ConfigProvider>);
    const area = (await screen.findByText('原来的正文')).closest('.tiptap') as HTMLElement & { editor: Editor };
    act(() => {
      area.editor.commands.insertContent([
        {type: 'codeBlock', content: [{type: 'text', text: 'const value = 1;'}]},
        {type: 'mermaid', content: [{type: 'text', text: 'graph TD; A --> B'}]},
      ]);
    });
    const deleteCode = await within(area).findByRole('button', {name: '删除代码块'});
    const editDiagram = await within(area).findByRole('button', {name: '编辑 Mermaid 图表'});
    for (const [button, label] of [[deleteCode, '删除代码块'], [editDiagram, '编辑 Mermaid 图表']] as const) {
      expect(button).not.toHaveAttribute('title');
      fireEvent.mouseEnter(button);
      await waitFor(() => expect(screen.getAllByRole('tooltip').some(tip => tip.textContent === label)).toBe(true));
      fireEvent.mouseLeave(button);
    }
    fireEvent.click(deleteCode);
    expect(area.editor.getJSON().content?.some(node => node.type === 'codeBlock')).toBe(false);
    fireEvent.click(editDiagram);
    const diagram = within(await screen.findByRole('dialog'));
    const source = await diagram.findByDisplayValue('graph TD; A --> B');
    expect(diagram.getByText('(Esc)')).toBeInTheDocument();
    expect(diagram.getByText(/\((Ctrl|⌘) \+ Enter\)/)).toBeInTheDocument();
    fireEvent.change(source, {target: {value: 'graph TD; Cancel --> Old'}});
    fireEvent.keyDown(source, {key: 'Escape'});
    await waitFor(() => expect(source).not.toBeInTheDocument());
    fireEvent.click(editDiagram);
    const reopened = within(await screen.findByRole('dialog'));
    const reopenedSource = await reopened.findByDisplayValue('graph TD; A --> B');
    const changed = 'graph TD; Updated --> Diagram';
    fireEvent.change(reopenedSource, {target: {value: changed}});
    fireEvent.keyDown(reopenedSource, {key: 'Enter', ctrlKey: true});
    await waitFor(() => expect(reopenedSource).not.toBeInTheDocument());
    expect(area.editor.getJSON().content).toContainEqual(expect.objectContaining({
      type: 'mermaid', content: [{type: 'text', text: changed}],
    }));
  });

  it('自动折行只切换当前代码块的显示，阅读模式和原始代码复制仍可用', async () => {
    const document: JSONContent = JSON.parse(detail.document.canonicalJson);
    const source = `const longValue = "${'x'.repeat(180)}";\n\n\treturn longValue;\n`;
    document.content?.push(
      {
        type: 'codeBlock',
        attrs: {nodeId: 'wrap-target', language: 'javascript'},
        content: [{type: 'text', text: source}]
      },
      {
        type: 'codeBlock',
        attrs: {nodeId: 'wrap-other', language: 'plaintext'},
        content: [{type: 'text', text: 'other'}]
      },
    );
    const copy = vi.spyOn(navigator.clipboard, 'writeText').mockResolvedValue(undefined);
    try {
      openArticle({document: {...detail.document, canonicalJson: JSON.stringify(document)}});
      const area = (await screen.findByText('原来的正文')).closest('.tiptap') as HTMLElement & { editor: Editor };
      const before = area.editor.getJSON();
      const [first, second] = area.querySelectorAll<HTMLElement>('.node-codeBlock');
      const target = within(first);
      const wrap = target.getByRole('button', {name: '自动折行'});
      expect(wrap).toHaveAttribute('aria-pressed', 'false');
      fireEvent.click(wrap);
      expect(wrap).toHaveAttribute('aria-pressed', 'true');
      expect(within(second).getByRole('button', {name: '自动折行'})).toHaveAttribute('aria-pressed', 'false');
      fireEvent.click(target.getByRole('button', {name: '复制代码'}));
      expect(copy).toHaveBeenCalledWith(source);
      expect(area.editor.getJSON()).toEqual(before);

      fireEvent.click(screen.getByRole('button', {name: '编辑模式'}));
      fireEvent.click(await screen.findByText('阅读模式'));
      expect(target.queryByRole('button', {name: '删除代码块'})).not.toBeInTheDocument();
      fireEvent.click(wrap);
      expect(wrap).toHaveAttribute('aria-pressed', 'false');
      fireEvent.click(wrap);
      expect(wrap).toHaveAttribute('aria-pressed', 'true');
      expect(area.editor.getJSON()).toEqual(before);
    } finally {
      copy.mockRestore();
    }
  });

  it.each(['正文段落', '另一代码块'] as const)('光标在%s时切换语言，只更新操作的代码块', async (cursorBlock) => {
    const document: JSONContent = JSON.parse(detail.document.canonicalJson);
    document.content?.push(
      {
        type: 'codeBlock', attrs: {nodeId: 'other-code', language: 'javascript'}, content: [
          {type: 'text', text: 'const value = 1;'},
        ]
      },
      {
        type: 'codeBlock', attrs: {nodeId: 'target-code', language: 'python'}, content: [
          {type: 'text', text: 'def greet():\n    return 1'},
        ]
      },
    );
    openArticle({document: {...detail.document, canonicalJson: JSON.stringify(document)}});
    const area = (await screen.findByText('原来的正文')).closest('.tiptap') as HTMLElement & { editor: Editor };
    const {editor} = area;
    const cursor = cursorBlock === '正文段落' ? 2 : editor.state.doc.child(0).nodeSize + 2;
    act(() => {
      editor.commands.setTextSelection(cursor);
    });
    const before = editor.getJSON();

    const languageButton = await within(area).findByRole('button', {name: /^python/});
    const targetBlock = languageButton.closest('.node-codeBlock');
    expect(targetBlock?.querySelector('.language-python .hljs-title')).toHaveTextContent('greet');
    fireEvent.click(languageButton);
    const search = await screen.findByPlaceholderText('搜索...');
    fireEvent.change(search, {target: {value: 'bash'}});
    fireEvent.click(await screen.findByText('bash', {exact: true}));

    expect(editor.getJSON()).toEqual({
      ...before,
      content: before.content?.map(node => node.attrs?.nodeId === 'target-code'
        ? {...node, attrs: {...node.attrs, language: 'bash'}}
        : node),
    });
    expect(editor.state.selection.from).toBe(cursor);
    expect(editor.state.selection.to).toBe(cursor);
    expect(await within(area).findByRole('button', {name: /^bash/})).toBeInTheDocument();
    expect(targetBlock?.querySelector('.language-bash .hljs-built_in')).toHaveTextContent('return');
  });

  it.each([
    {label: '默认设置', preference: null, expectedColors: ['#dd2233', '#0066cc']},
    {label: '关闭包含颜色', preference: '[]', expectedColors: []},
  ])('富文本粘贴按$label处理字体颜色', async ({preference, expectedColors}) => {
    const key = 'paste-style-on-paste';
    const previous = localStorage.getItem(key);
    if (preference === null) localStorage.removeItem(key);
    else localStorage.setItem(key, preference);

    const source = new Editor({
      extensions: articleV1Extensions(true),
      content: {
        type: 'doc', content: [{
          type: 'paragraph', content: [
            {type: 'text', text: '红色文字', marks: [{type: 'textStyle', attrs: {color: '#dd2233', fontSize: '24px'}}]},
            {type: 'text', text: '蓝色文字', marks: [{type: 'textStyle', attrs: {color: '#0066cc'}}]},
          ]
        }]
      },
    });
    try {
      source.commands.selectAll();
      const {dom, text} = source.view.serializeForClipboard(source.state.selection.content());
      const clipboard: Record<string, string> = {'text/html': dom.innerHTML, 'text/plain': text};
      openArticle();
      const area = (await screen.findByText('原来的正文')).closest('.tiptap') as HTMLElement;
      fireEvent.paste(area, {
        clipboardData: {
          files: [],
          getData: (format: string) => clipboard[format] ?? '',
        }
      });
      expect(area).toHaveTextContent('红色文字蓝色文字');
      const colors = [...area.querySelectorAll<HTMLElement>('span[style]')]
        .map(span => span.style.color).filter(Boolean);
      expect(colors).toEqual(expectedColors);
      expect(area.querySelector('span[style*="font-size"]')).toBeNull();
    } finally {
      source.destroy();
      if (previous === null) localStorage.removeItem(key);
      else localStorage.setItem(key, previous);
    }
  });

  it.each(['同工作空间', '跨工作空间', '跨工作空间被拒绝'] as const)('%s时复制粘贴私有媒体和附件', async outcome => {
    const source = {tenantId: 'team', workspaceId: outcome === '同工作空间' ? 'writing' : 'source-space'};
    const from = new Editor({
      extensions: [...articleV1Extensions(true), ArticleAttachmentClipboard.configure({source})],
      content: {
        type: 'doc', content: [
          {type: 'paragraph', content: [{type: 'text', text: '随附件复制的文字', marks: [{type: 'bold'}]}]},
          ...privateMedia,
          attachmentTable,
        ]
      },
    });
    from.commands.selectAll();
    const {dom, text} = from.view.serializeForClipboard(from.state.selection.content());
    from.destroy();
    const ids = privateMedia.map(node => node.attrs.attachmentId);
    const targets = ids.map(id => outcome === '同工作空间' ? id : `copied-${id}`);
    const media = ['image/png', 'audio/wav', 'video/mp4', 'application/octet-stream'];
    if (outcome === '跨工作空间被拒绝') {
      vi.mocked(copyAttachmentsForPaste).mockRejectedValue(new Error('权限不足'));
    } else {
      vi.mocked(copyAttachmentsForPaste).mockResolvedValue(Object.fromEntries(ids.map((id, i) => [id, {
        id: targets[i], mediaType: media[i],
      }])));
    }
    vi.mocked(readAttachment).mockRejectedValue(new Error('正文引用尚未保存'));
    vi.mocked(readIndependentAttachment).mockResolvedValue(new Blob(['pasted attachment']));
    openArticle({}, true);
    const area = (await screen.findByText('原来的正文')).closest('.tiptap') as HTMLElement & { editor: Editor };
    fireEvent.paste(area, {
      clipboardData: {
        files: [],
        getData: (format: string) => format === 'text/html' ? dom.innerHTML : text
      }
    });
    expect(copyAttachmentsForPaste).toHaveBeenCalledWith(source, {scope: detail.article.scope, articleId: 'doc'}, ids);
    if (outcome === '跨工作空间被拒绝') {
      await screen.findByText(/无法粘贴文章附件.*权限不足/);
      expect(area.editor.getText()).toBe('原来的正文');
      expect(readIndependentAttachment).not.toHaveBeenCalled();
      return;
    }
    await screen.findByRole('button', {name: '下载 资料 {甲}.pdf'});
    expect(area.querySelector('strong')).toHaveTextContent('随附件复制的文字');
    const pasted = area.editor.getJSON().content!.filter(node => node.attrs?.attachmentId);
    expect(pasted).toHaveLength(4);
    for (const [i, node] of pasted.entries()) {
      expect(node.type).toBe(privateMedia[i].type);
      expect(node.attrs).toMatchObject({
        ...privateMedia[i].attrs,
        attachmentId: targets[i],
        nodeId: expect.any(String)
      });
      expect(node.attrs?.nodeId).not.toBe(privateMedia[i].attrs.nodeId);
    }
    const table = area.editor.getJSON().content!.find(node => node.type === 'table');
    expect(table).toMatchObject({
      content: [{
        content: [{
          content: [{type: 'paragraph'}, {
            type: 'image', attrs: {attachmentId: targets[0], alt: '表格内图片'},
          }]
        }]
      }],
    });
    await waitFor(() => expect(readIndependentAttachment).toHaveBeenCalledWith(detail.article.scope, targets[0], expect.any(AbortSignal)));
    fireEvent.click(screen.getByRole('button', {name: '保存文章内容'}));
    await waitFor(() => expect(submitArticleWrite).toHaveBeenCalledWith(expect.objectContaining({
      path: 'articles/save', body: expect.objectContaining({
        document: expect.objectContaining({
          json: expect.objectContaining({content: expect.arrayContaining([...pasted, table])}),
        })
      }),
    })));
  });

  it('允许一次粘贴 512 个正文附件，超限时不请求复制附件', async () => {
    const source = detail.article.scope;
    const ids = Array.from({length: 512}, (_, index) => `pasted-file-${index}`);
    const from = new Editor({
      extensions: [...articleV1Extensions(true), ArticleAttachmentClipboard.configure({source})],
      content: {
        type: 'doc', content: ids.map(id => ({
          type: 'fileAttachment', attrs: {nodeId: `${id}-block`, attachmentId: id, name: `${id}.pdf`},
        }))
      },
    });
    from.commands.selectAll();
    const {dom, text} = from.view.serializeForClipboard(from.state.selection.content());
    from.destroy();
    const clipboardData = {files: [], getData: (format: string) => format === 'text/html' ? dom.innerHTML : text};
    vi.mocked(copyAttachmentsForPaste).mockResolvedValue(Object.fromEntries(
      ids.map(id => [id, {id, mediaType: 'application/octet-stream'}]),
    ));
    openArticle({}, true);
    const area = (await screen.findByText('原来的正文')).closest('.tiptap') as HTMLElement & { editor: Editor };

    fireEvent.paste(area, {clipboardData});
    expect(await screen.findByRole('button', {name: '下载 pasted-file-511.pdf'})).toBeVisible();
    expect(screen.queryByText(/正文附件剩余名额|正文附件超限/)).not.toBeInTheDocument();
    expect(copyAttachmentsForPaste).toHaveBeenCalledExactlyOnceWith(source, {scope: source, articleId: 'doc'}, ids);

    fireEvent.paste(area, {clipboardData});
    expect(await screen.findByText(/本次要插入 512 个，还能插入 0 个/)).toBeVisible();
    expect(copyAttachmentsForPaste).toHaveBeenCalledTimes(1);
  });

  it('粘贴超限时只复制所选附件，并保留剪贴板中的普通文字', async () => {
    const source = {tenantId: 'team', workspaceId: 'source-space'};
    const from = new Editor({
      extensions: [...articleV1Extensions(true), ArticleAttachmentClipboard.configure({source})],
      content: {
        type: 'doc', content: [
          {type: 'fileAttachment', attrs: {nodeId: 'one-block', attachmentId: 'one', name: '甲.pdf'}},
          {type: 'paragraph', content: [{type: 'text', text: '和附件一起粘贴的说明'}]},
          {type: 'fileAttachment', attrs: {nodeId: 'two-block', attachmentId: 'two', name: '乙.pdf'}},
        ]
      },
    });
    from.commands.selectAll();
    const {dom, text} = from.view.serializeForClipboard(from.state.selection.content());
    from.destroy();
    vi.mocked(copyAttachmentsForPaste).mockResolvedValue({
      two: {
        id: 'target-two',
        mediaType: 'application/octet-stream'
      }
    });
    const document = JSON.parse(detail.document.canonicalJson);
    document.content.push(...Array.from({length: 511}, (_, index) => ({
      type: 'fileAttachment', attrs: {nodeId: `before-${index}`, attachmentId: 'existing', name: '已有.pdf'},
    })));
    openArticle({document: {...detail.document, canonicalJson: JSON.stringify(document)}}, true);
    const area = (await screen.findByText('原来的正文')).closest<HTMLElement>('.tiptap')!;
    fireEvent.paste(area, {
      clipboardData: {
        files: [],
        getData: (type: string) => type === 'text/html' ? dom.innerHTML : text
      }
    });
    expect(copyAttachmentsForPaste).not.toHaveBeenCalled();
    fireEvent.click(await screen.findByRole('button', {name: '选择要插入的附件'}));
    const chooser = within(await screen.findByRole('dialog', {name: '选择要插入的附件'}));
    fireEvent.click(chooser.getByRole('checkbox', {name: '乙.pdf'}));
    fireEvent.click(chooser.getByRole('button', {name: '插入所选附件'}));
    // 只查正文中的下载按钮，避免为 511 个已有附件反复计算可访问名称。
    expect(await within(area).findByLabelText('下载 乙.pdf', {selector: 'button'})).toBeVisible();
    expect(screen.getByText('和附件一起粘贴的说明')).toBeVisible();
    expect(within(area).queryByLabelText('下载 甲.pdf', {selector: 'button'})).not.toBeInTheDocument();
    expect(copyAttachmentsForPaste).toHaveBeenCalledExactlyOnceWith(source, {
      scope: detail.article.scope,
      articleId: 'doc'
    }, ['two']);
  });

  it('应用 Markdown 正文修改并保存时保留四种私有附件及媒体参数', async () => {
    const raw = JSON.parse(detail.document.canonicalJson);
    raw.content.push(...privateMedia, attachmentTable);
    vi.mocked(readAttachment).mockResolvedValue(new Blob(['saved attachment']));
    openArticle({document: {...detail.document, canonicalJson: JSON.stringify(raw)}}, true);
    const area = (await screen.findByText('原来的正文')).closest('.tiptap') as HTMLElement & { editor: Editor };
    fireEvent.click(screen.getByRole('button', {name: '转换为 Markdown 纯文本'}));
    const source = screen.getByRole<HTMLTextAreaElement>('textbox', {name: 'Markdown 正文'});
    expect(source.value).toContain(':::article-media {type="image" id="private-img"');
    expect(source.value).toContain(':::attachment {id="private-doc"');
    expect(source.value).toContain(':::article-block {index="6" type="table"}');
    fireEvent.change(source, {target: {value: source.value.replace('原来的正文', 'Markdown 更新正文')}});
    fireEvent.click(screen.getByRole('button', {name: '应用 Markdown'}));
    await screen.findByText('Markdown 更新正文', {selector: '.tiptap p'});
    expect(screen.queryByRole('dialog', {name: '确认使用 Markdown 修改'})).not.toBeInTheDocument();
    const updated = area.editor.getJSON().content!.filter(node => node.attrs?.attachmentId);
    expect(updated).toHaveLength(4);
    for (const [i, node] of updated.entries()) expect(node).toMatchObject(privateMedia[i]);
    const table = area.editor.getJSON().content!.find(node => node.type === 'table');
    expect(table).toMatchObject(attachmentTable);
    fireEvent.click(screen.getByRole('button', {name: '保存文章内容'}));
    await waitFor(() => expect(submitArticleWrite).toHaveBeenCalledWith(expect.objectContaining({
      path: 'articles/save', body: expect.objectContaining({
        document: expect.objectContaining({
          json: expect.objectContaining({content: expect.arrayContaining([...updated, table])}),
        })
      }),
    })));
  });

  it('粘贴和拖入图片后自动上传，附件图片可缩放和双击编辑', async () => {
    vi.stubGlobal('URL', class extends URL {
      static createObjectURL() {
        return 'blob:local-image';
      }

      static revokeObjectURL() {
      }
    });
    const pasted = new File(['image'], '粘贴.png', {type: 'image/png'});
    const dropped = new File(['<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 20 10"/>'],
      '拖入.svg', {type: 'image/svg+xml'});
    vi.mocked(uploadAttachment)
      .mockResolvedValueOnce({id: 'pasted-image', name: pasted.name, mediaType: pasted.type, version: 1})
      .mockResolvedValueOnce({id: 'dropped-image', name: dropped.name, mediaType: dropped.type, version: 1});
    openArticle({}, true);
    const area = (await screen.findByText('原来的正文')).closest('.tiptap') as HTMLElement & { editor: Editor };
    fireEvent.paste(area, {clipboardData: {files: [pasted], getData: () => ''}});
    const image = await within(area).findByAltText(pasted.name);
    expect(image).toHaveRole('img');
    const dropPosition = vi.spyOn(area.editor.view, 'posAtCoords').mockReturnValue({pos: 1, inside: 0});
    try {
      fireEvent.drop(area, {dataTransfer: {files: [dropped]}});
      expect(await within(area).findByAltText(dropped.name)).toHaveRole('img');
    } finally {
      dropPosition.mockRestore();
    }
    expect(uploadAttachment).toHaveBeenNthCalledWith(1, detail.article.scope, pasted);
    expect(uploadAttachment).toHaveBeenNthCalledWith(2, detail.article.scope, dropped);

    const wrapper = image.closest<HTMLElement>('[data-article-attachment]')!;
    expect(wrapper).toHaveAttribute('data-article-attachment', 'pasted-image');
    expect(image).toHaveClass('rounded-md');
    expect(wrapper.querySelectorAll('[data-image-resize-handle]')).toHaveLength(4);
    const handle = within(wrapper).getByRole('button', {name: '拖动右下角调整图片大小'});
    handle.setPointerCapture = vi.fn();
    const imageBounds = vi.spyOn(image, 'getBoundingClientRect').mockReturnValue(new DOMRect(0, 0, 200, 100));
    const parentBounds = vi.spyOn(wrapper.parentElement!, 'getBoundingClientRect').mockReturnValue(new DOMRect(0, 0, 600, 400));
    try {
      fireEvent.pointerDown(handle, {pointerId: 1, clientX: 200});
      fireEvent.pointerMove(handle, {pointerId: 1, clientX: 300});
      fireEvent.pointerUp(handle, {pointerId: 1, clientX: 300});
      await waitFor(() => expect(image).toHaveAttribute('width', '300'));
      expect(image).toHaveAttribute('height', '150');
    } finally {
      imageBounds.mockRestore();
      parentBounds.mockRestore();
    }

    fireEvent.doubleClick(image);
    const dialog = within(await screen.findByRole('dialog', {name: '修改图片'}));
    const address = dialog.getByRole('textbox', {name: '图片地址'}) as HTMLInputElement;
    expect(new URL(address.value).searchParams.get('id')).toBe('pasted-image');
    fireEvent.change(dialog.getByRole('textbox', {name: 'Alt 文本'}), {target: {value: '修改后的描述'}});
    fireEvent.click(dialog.getByRole('button', {name: /^更\s*新$/}));
    await screen.findByRole('img', {name: '修改后的描述'});
    expect(area.editor.getJSON().content).toContainEqual(expect.objectContaining({
      type: 'image', attrs: expect.objectContaining({attachmentId: 'pasted-image', src: '', width: 300, height: 150}),
    }));
  });

  it('图片右上角设置的对齐在保存校验失败后可重试，重新打开仍按所选位置显示', async () => {
    const json = JSON.parse(detail.document.canonicalJson) as JSONContent;
    json.content!.push(
      {
        type: 'image',
        attrs: {nodeId: 'first-image', src: 'https://images.example.test/first.png', alt: '第一张图', width: 200}
      },
      {
        type: 'image',
        attrs: {nodeId: 'second-image', src: 'https://images.example.test/second.png', alt: '第二张图', width: 120}
      },
    );
    const reason = '图片带有不支持的属性，请清除格式或重新插入。';
    const error = `文章正文无效：第 3 个正文块，${reason}`;
    vi.mocked(submitArticleWrite).mockRejectedValueOnce(new AiApiError(422, {
      code: 'INVALID_DOCUMENT', desc: error, data: {path: [3], reason},
    })).mockResolvedValueOnce({
      operationId: 'save-image-alignment', status: 1, delivery: 0, resultVersion: 97,
      acceptedAt: detail.article.updatedAt, completedAt: detail.article.updatedAt,
      value: {
        articleId: detail.article.articleId,
        articleVersion: 97,
        revisionNo: 92,
        contentDigest: 'saved',
        noChange: false
      },
    } as never);
    vi.mocked(locateWritingArticle).mockResolvedValue({
      ...detail,
      document: {...detail.document, canonicalJson: JSON.stringify(json)}
    });
    render(<ConfigProvider theme={{token: {motion: false}}}>{articlePage('doc', false)}</ConfigProvider>);
    const image = await screen.findByRole('img', {name: '第二张图'});
    const first = screen.getByRole('img', {name: '第一张图'}).closest<HTMLElement>('[data-node-view-wrapper]')!;
    const second = image.closest<HTMLElement>('[data-node-view-wrapper]')!;
    const area = image.closest('.tiptap') as HTMLElement & { editor: Editor };
    act(() => area.editor.commands.setTextSelection(2));
    const trigger = within(second).getByRole('button', {name: '图片对齐'});
    expect(second.style.marginLeft).toBe('0px');

    fireEvent.mouseEnter(trigger);
    await waitFor(() => expect(screen.getByRole('menuitem', {name: '居左'})).toBeVisible());
    fireEvent.click(screen.getByRole('menuitem', {name: '居中'}));
    await waitFor(() => expect(second.style.marginLeft).toBe('auto'));
    expect(second.style.marginRight).toBe('auto');
    expect(area.editor.state.selection.from).toBe(2);
    await waitFor(() => expect(screen.queryByRole('menuitem', {name: '居中'})).not.toBeInTheDocument());

    fireEvent.click(trigger);
    fireEvent.click(await screen.findByRole('menuitem', {name: '居右'}));
    await waitFor(() => expect(second.style.marginRight).toBe('0px'));
    expect(second.style.marginLeft).toBe('auto');
    expect(first.style.marginLeft).toBe('0px');
    expect(first.style.marginRight).toBe('auto');
    expect(image).toHaveAttribute('width', '120');

    fireEvent.click(screen.getByRole('button', {name: '保存文章内容'}));
    const warning = (await screen.findByText(error)).closest('[role="alert"]') as HTMLElement;
    fireEvent.click(within(warning).getByRole('button', {name: '关闭提示'}));
    await waitFor(() => expect(screen.queryByText(error)).not.toBeInTheDocument());
    fireEvent.click(screen.getByRole('button', {name: '重试或核对原操作'}));
    await waitFor(() => expect(submitArticleWrite).toHaveBeenCalledTimes(2));
    expect(vi.mocked(submitArticleWrite).mock.calls[1][0].body).toEqual(vi.mocked(submitArticleWrite).mock.calls[0][0].body);
    const {document: saved} = vi.mocked(submitArticleWrite).mock.lastCall![0].body as {
      document: { json: JSONContent }
    };
    expect(saved.json.content?.filter(node => node.type === 'image').map(node => node.attrs?.alignment)).toEqual([null, 'right']);
    expect(await screen.findByText(/保存成功/)).toBeInTheDocument();
    cleanup();
    openArticle({
      article: {...detail.article, articleVersion: 97, revisionNo: 92},
      document: {...detail.document, canonicalJson: JSON.stringify(saved.json)}
    });
    await screen.findByRole('img', {name: '第二张图'});
    fireEvent.click(screen.getByRole('button', {name: '编辑模式'}));
    fireEvent.click(await screen.findByText('阅读模式'));
    const reopened = screen.getByRole('img', {name: '第二张图'}).closest<HTMLElement>('[data-node-view-wrapper]')!;
    expect(reopened.style.marginLeft).toBe('auto');
    expect(reopened.style.marginRight).toBe('0px');
    expect(screen.queryByRole('button', {name: '图片对齐'})).not.toBeInTheDocument();
  });

  it('图片操作栏可复制、编辑、删除和全屏预览对应的图片', async () => {
    const json = JSON.parse(detail.document.canonicalJson) as JSONContent;
    const src = 'https://images.example.test/current.png';
    json.content!.push(
      {type: 'image', attrs: {nodeId: 'target-image', src, alt: '当前图片', alignment: 'right'}},
      {type: 'image', attrs: {nodeId: 'other-image', src, alt: '另一张图片'}},
    );
    const png = new Blob(['PNG bytes'], {type: 'image/png'});
    const fetchImage = vi.spyOn(globalThis, 'fetch').mockResolvedValueOnce(new Response(png));
    const write = vi.spyOn(navigator.clipboard, 'write').mockResolvedValue(undefined);
    try {
      vi.mocked(locateWritingArticle).mockResolvedValue({
        ...detail,
        document: {...detail.document, canonicalJson: JSON.stringify(json)}
      });
      render(<App>{articlePage('doc', false)}</App>);
      const image = await screen.findByRole('img', {name: '当前图片'});
      const wrapper = image.closest<HTMLElement>('[data-node-view-wrapper]')!;
      const toolbar = within(within(wrapper).getByRole('toolbar', {name: '图片操作'}));
      fireEvent.click(toolbar.getByRole('button', {name: '复制图片'}));
      await waitFor(() => expect(write).toHaveBeenCalledOnce());
      expect(fetchImage).toHaveBeenCalledWith(src);
      expect(await (await write.mock.calls[0][0][0].getType('image/png')).text()).toBe('PNG bytes');

      fireEvent.click(toolbar.getByRole('button', {name: '修改图片'}));
      const dialog = within(await screen.findByRole('dialog', {name: '修改图片'}));
      fireEvent.change(dialog.getByRole('textbox', {name: 'Alt 文本'}), {target: {value: '编辑后的图片'}});
      fireEvent.click(dialog.getByRole('button', {name: /^更\s*新$/}));
      await screen.findByRole('img', {name: '编辑后的图片'});
      expect(wrapper.style.marginRight).toBe('0px');
      fireEvent.click(toolbar.getByRole('button', {name: '删除图片'}));
      await waitFor(() => expect(screen.queryByRole('img', {name: '编辑后的图片'})).not.toBeInTheDocument());
      const other = screen.getByRole('img', {name: '另一张图片'}).closest<HTMLElement>('[data-node-view-wrapper]')!;
      fireEvent.click(within(other).getByRole('button', {name: '全屏预览图片'}));
      const preview = within(await screen.findByRole('dialog'));
      expect(await preview.findByRole('img', {name: '另一张图片'})).toHaveAttribute('src', src);
    } finally {
      write.mockRestore();
      fetchImage.mockRestore();
    }
  });

  it('单击附件图片可预览，与外链图片前后切换并定位到正文', async () => {
    vi.stubGlobal('URL', class extends URL {
      static createObjectURL(file: File) {
        return `blob:${file.name}`;
      }

      static revokeObjectURL() {
      }
    });
    const second = Promise.withResolvers<Blob>();
    vi.mocked(readAttachment).mockImplementation(async (_target, id) => id === 'pending-image' ? second.promise
      : new File(['image'], id, {type: 'image/png'}));
    const external = 'https://images.example.test/other.png';
    openArticle({
      document: {
        ...detail.document, canonicalJson: JSON.stringify({
          type: 'doc', content: [
            {type: 'image', attrs: {nodeId: 'private-img', attachmentId: 'saved-image', alt: '私有图片'}},
            {type: 'image', attrs: {nodeId: 'pending-img', attachmentId: 'pending-image', alt: '加载中的私有图片'}},
            {type: 'image', attrs: {nodeId: 'external-img', src: external, alt: '外链图片'}},
          ]
        })
      }
    }, true);
    const first = await screen.findByAltText('私有图片');
    expect(first).toHaveRole('img');
    const area = first.closest('.tiptap') as HTMLElement & { editor: Editor };
    const imageDom = area.editor.view.nodeDOM(0) as HTMLElement;
    const scroll = vi.spyOn(imageDom, 'scrollIntoView').mockImplementation(() => undefined);
    try {
      fireEvent.click(first);
      const preview = within(await screen.findByRole('dialog'));
      const shown = await preview.findByRole('img', {name: '私有图片'});
      expect(shown).toHaveAttribute('src', 'blob:saved-image');
      expect(readAttachment).toHaveBeenCalledTimes(2);
      fireEvent.click(preview.getByRole('button', {name: '下一张'}));
      expect(preview.getByRole('img', {name: '私有图片'})).toBe(shown);
      expect(preview.getByText('1 / 3')).toBeInTheDocument();
      expect(readAttachment).toHaveBeenCalledTimes(2);
      await act(async () => second.resolve(new File(['image'], 'pending-image', {type: 'image/png'})));
      expect(await preview.findByRole('img', {name: '加载中的私有图片'})).toHaveAttribute('src', 'blob:pending-image');
      fireEvent.click(preview.getByRole('button', {name: '下一张'}));
      expect(await preview.findByRole('img', {name: '外链图片'})).toHaveAttribute('src', external);
      fireEvent.click(preview.getByRole('button', {name: '上一张'}));
      await preview.findByRole('img', {name: '加载中的私有图片'});
      fireEvent.click(preview.getByRole('button', {name: '上一张'}));
      await preview.findByRole('img', {name: '私有图片'});
      expect(readAttachment).toHaveBeenCalledTimes(2);
      fireEvent.click(preview.getByRole('button', {name: '定位到正文'}));
      await waitFor(() => expect(scroll).toHaveBeenCalledWith({behavior: 'smooth', block: 'center'}));
    } finally {
      scroll.mockRestore();
    }
  });

  it.each([
    ['封面.png', 'image/png'],
    ['封面.svg', 'image/svg+xml'],
    ['封面.webp', 'image/webp'],
  ])('上传 %s 为私有封面，重新打开可预览并能清除', async (name, mediaType) => {
    vi.stubGlobal('URL', class extends URL {
      static createObjectURL() {
        return 'blob:article-cover-preview';
      }

      static revokeObjectURL() {
      }
    });
    const id = 'cover-attachment-1';
    const file = new File([mediaType === 'image/svg+xml'
      ? '<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 16 9"/>' : 'PNG'], name, {type: mediaType});
    vi.mocked(uploadAttachment).mockResolvedValue({id, name: file.name, mediaType: file.type, version: 1});
    vi.mocked(readAttachment).mockResolvedValue(file);
    vi.mocked(getWritingArticle).mockResolvedValueOnce({
      ...detail, metadata: {...detail.metadata, coverAttachmentId: id},
      article: {...detail.article, articleVersion: 6, revisionNo: 4, coverAttachmentId: id},
    }).mockResolvedValueOnce({...detail, article: {...detail.article, articleVersion: 7, revisionNo: 5}});
    vi.mocked(submitArticleWrite).mockImplementation(async () => ({
      operationId: 'op', status: 1, delivery: 0, resultVersion: 6,
      acceptedAt: detail.article.updatedAt, completedAt: detail.article.updatedAt,
      value: {articleId: 'doc', articleVersion: 6, revisionNo: 4, contentDigest: 'digest', noChange: false},
    }));
    openArticle({}, true);
    fireEvent.click(await screen.findByRole('button', {name: '设置封面'}));
    const modal = await screen.findByRole('dialog', {name: '设置文章封面'});
    const input = modal.querySelector('input[type=file]')!;
    fireEvent.change(input, {target: {files: [file]}});
    fireEvent.click(within(modal).getByRole('button', {name: '保存封面'}));
    await waitFor(() => expect(modal).not.toBeInTheDocument());
    expect(uploadAttachment).toHaveBeenCalledWith(detail.article.scope, file);
    expect(submitArticleWrite).toHaveBeenLastCalledWith(expect.objectContaining({
      path: 'articles/updateMetadata', body: {
        target: expect.objectContaining({scope: detail.article.scope, articleId: 'doc'}), title: detail.article.title,
        metadata: {...detail.metadata, coverAttachmentId: id}, expectedVersion: 5,
      }
    }));
    fireEvent.click(screen.getByRole('button', {name: '修改封面'}));
    const reopened = await screen.findByRole('dialog', {name: '设置文章封面'});
    await within(reopened).findByRole('img', {name: '文章封面'});
    expect(readAttachment).toHaveBeenCalledWith({scope: detail.article.scope, articleId: 'doc'}, id, 4,
      undefined, expect.any(AbortSignal));
    fireEvent.click(within(reopened).getByRole('button', {name: '清除封面'}));
    fireEvent.click(within(reopened).getByRole('button', {name: '保存封面'}));
    await waitFor(() => expect(reopened).not.toBeInTheDocument());
    expect(uploadAttachment).toHaveBeenCalledTimes(1);
    expect(submitArticleWrite).toHaveBeenLastCalledWith(expect.objectContaining({
      path: 'articles/updateMetadata', body: {
        target: expect.objectContaining({scope: detail.article.scope, articleId: 'doc'}), title: detail.article.title,
        metadata: {...detail.metadata, coverAttachmentId: null}, expectedVersion: 6,
      }
    }));
  });

  it.each(['/img/cover/diagram.svg', 'https://images.example.test/diagram.svg'])(
    '预览并保存封面链接 %s', async address => {
      const id = 'previous-cover';
      const starting = {
        ...detail, metadata: {...detail.metadata, coverAttachmentId: id},
        article: {...detail.article, coverAttachmentId: id},
      };
      vi.mocked(readAttachment).mockResolvedValue(new Blob(['PNG'], {type: 'image/png'}));
      vi.mocked(getWritingArticle).mockResolvedValueOnce({
        ...starting, metadata: {...detail.metadata, cover: address, coverAttachmentId: null},
        article: {...detail.article, articleVersion: 6, revisionNo: 4, cover: address, coverAttachmentId: null},
      });
      vi.mocked(submitArticleWrite).mockResolvedValue({
        operationId: 'op', status: 1, delivery: 0, resultVersion: 6, acceptedAt: detail.article.updatedAt,
        completedAt: detail.article.updatedAt,
        value: {articleId: 'doc', articleVersion: 6, revisionNo: 4, contentDigest: 'digest', noChange: false},
      });
      openArticle(starting, true);
      fireEvent.click(await screen.findByRole('button', {name: '修改封面'}));
      const modal = within(await screen.findByRole('dialog', {name: '设置文章封面'}));
      const input = modal.getByRole('textbox', {name: '封面链接地址'});
      const save = modal.getByRole('button', {name: '保存封面'});
      fireEvent.change(input, {target: {value: '//images.example.test/cover.svg'}});
      expect(modal.getByRole('alert')).toHaveTextContent('请输入有效的 HTTPS 图片直链');
      expect(save).toBeDisabled();

      fireEvent.change(input, {target: {value: '/img/cover/missing.svg'}});
      fireEvent.error(await modal.findByRole('img', {name: '文章封面'}));
      expect(modal.getByRole('alert')).toHaveTextContent('无法加载此图片');
      expect(save).toBeDisabled();
      fireEvent.change(input, {target: {value: address}});
      const image = await modal.findByRole('img', {name: '文章封面'});
      expect(image).toHaveAttribute('src', address);
      expect(save).toBeDisabled();
      fireEvent.load(image);
      fireEvent.click(save);
      await waitFor(() => expect(submitArticleWrite).toHaveBeenCalledWith(expect.objectContaining({
        path: 'articles/updateMetadata',
        body: expect.objectContaining({metadata: {...detail.metadata, cover: address, coverAttachmentId: null}}),
      })));
      expect(uploadAttachment).not.toHaveBeenCalled();
      await waitFor(() => expect(screen.queryByRole('dialog', {name: '设置文章封面'})).not.toBeInTheDocument());
      fireEvent.click(screen.getByRole('button', {name: '修改封面'}));
      const reopened = within(await screen.findByRole('dialog', {name: '设置文章封面'}));
      expect(reopened.getByRole('textbox', {name: '封面链接地址'})).toHaveValue(address);
    },
  );

  it('从插入图片弹窗上传 SVG，在正文中显示为图片', async () => {
    vi.stubGlobal('URL', class extends URL {
      static createObjectURL() {
        return 'blob:article-svg-preview';
      }

      static revokeObjectURL() {
      }
    });
    const file = new File(['<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 20 10"/>'], '图示.svg');
    const attachmentId = 'uploaded-svg';
    vi.mocked(uploadAttachment).mockResolvedValue({
      id: attachmentId,
      name: file.name,
      mediaType: 'image/svg+xml',
      version: 1
    });
    openArticle({}, true);
    const area = (await screen.findByText('原来的正文')).closest('.tiptap') as HTMLElement & { editor: Editor };
    const {editor} = area;
    await runSlashCommand(area, 'image', '通过链接插入图片。');
    const modal = await screen.findByRole('dialog', {name: '插入图片'});
    const input = modal.querySelector('input[type=file]')!;
    expect(input).toHaveAttribute('accept', expect.stringContaining('image/svg+xml'));
    fireEvent.change(input, {target: {files: [file]}});
    expect(await screen.findByRole('img', {name: '图示.svg'})).toHaveAttribute('src', 'blob:article-svg-preview');
    expect(editor.getText({blockSeparator: ''})).toBe('原来的正文');
    expect(editor.getJSON().content).toEqual(expect.arrayContaining([
      expect.objectContaining({type: 'image', attrs: expect.objectContaining({attachmentId})}),
    ]));
    expect(uploadAttachment).toHaveBeenCalledWith(detail.article.scope, file);
  });

  it('从文章路由打开，使用原版工具栏和后端文章范围保存标题及 Markdown 修改', async () => {
    vi.mocked(submitArticleWrite).mockResolvedValue({
      operationId: 'op', status: 1, delivery: 0, resultVersion: 6,
      acceptedAt: detail.article.updatedAt, completedAt: detail.article.updatedAt,
      value: {articleId: 'doc', articleVersion: 6, revisionNo: 4, contentDigest: 'digest', noChange: false}
    });
    const setParams = openArticle({
      authorLoginName: 'author-login',
      updatedByLoginName: 'previous-login',
      fullControl: true
    });
    const title = await screen.findByRole('textbox', {name: '文章标题'});
    await screen.findByText('原来的正文');
    expect(title).not.toHaveAttribute('readonly');
    expect(screen.queryByText('历史版本')).not.toBeInTheDocument();
    expect(screen.queryByText('文章 AI')).not.toBeInTheDocument();
    expect(screen.queryByText('创建私有草稿')).not.toBeInTheDocument();
    expect(screen.getByText(/未变化/)).toHaveClass('ant-tag-cyan');
    expect(screen.getByText(/完全控制/)).toHaveClass('ant-tag-cyan');
    expect(screen.getByText(/author-login/)).toBeInTheDocument();
    expect(screen.getByText(/previous-login/)).toBeInTheDocument();
    expect(screen.getByRole('button', {name: '编辑模式'})).toBeInTheDocument();
    fireEvent.change(title, {target: {value: '修改后的标题'}});
    fireEvent.click(screen.getByRole('button', {name: '转换为 Markdown 纯文本'}));
    const source = screen.getByRole('textbox', {name: 'Markdown 正文'});
    expect(source).toHaveValue('原来的正文');
    fireEvent.change(source, {target: {value: '修改后的正文'}});
    expect(screen.getByText(/未保存/)).toHaveClass('ant-tag-gold');
    expect(screen.getByRole('button', {name: '保存文章内容'})).toBeDisabled();
    fireEvent.click(screen.getByRole('button', {name: '应用 Markdown'}));
    fireEvent.click(screen.getByRole('button', {name: '保存文章内容'}));
    await waitFor(() => expect(submitArticleWrite).toHaveBeenCalledWith(expect.objectContaining({
      path: 'articles/save', body: expect.objectContaining({
        articleId: 'doc', scope: detail.article.scope,
        expectedVersion: 5, title: '修改后的标题', document: expect.objectContaining({
          schemaVersion: ARTICLE_SCHEMA.schemaVersion, json: expect.objectContaining({
            type: 'doc', content: [
              expect.objectContaining({type: 'paragraph', content: [{type: 'text', text: '修改后的正文'}]}),
            ]
          }),
        })
      }),
    })));
    await waitFor(() => expect(screen.getByText(/保存成功/)).toHaveClass('ant-tag-green'));
    expect(screen.getByText(/current-login/)).toBeInTheDocument();
    fireEvent.click(screen.getByRole('button', {name: '返回主页'}));
    expect(setParams.mock.calls[0]?.[0].has('articleId')).toBe(false);
  });

  it('扳手菜单列出当前 AI 任务，续写缺少模型时就地提示配置', async () => {
    openArticle();
    const area = (await screen.findByText('原来的正文')).closest('.tiptap') as HTMLElement & { editor: Editor };
    const title = await screen.findByRole('textbox', {name: '文章标题'});
    fireEvent.change(title, {target: {value: '待同步的标题'}});
    act(() => {
      area.focus();
      area.editor.commands.setTextSelection({from: 1, to: 6});
    });
    expect(screen.queryByRole('button', {name: 'AI 续写'})).not.toBeInTheDocument();
    await waitFor(() => expect(screen.getAllByRole('button', {name: '选区 AI 任务'})).toHaveLength(2));
    fireEvent.mouseEnter(screen.getAllByRole('button', {name: '选区 AI 任务'})[1]);
    const menu = within(await screen.findByRole('menu', {name: '选区 AI 任务'}));
    expect(menu.getAllByRole('menuitem').map(item => item.textContent)).toEqual([
      '解读', '翻译', '续写', '改写', '润色', '纠错', '扩写', '缩写',
    ]);
    fireEvent.click(menu.getByRole('menuitem', {name: '续写'}));
    const hint = within(area);
    expect(await hint.findByRole('alert')).toHaveTextContent('请先配置 AI');
    expect(screen.queryByRole('dialog', {name: '续写'})).not.toBeInTheDocument();
    fireEvent.click(hint.getByRole('button', {name: '去配置'}));
    expect(await screen.findByRole('combobox', {name: '固定模型'})).toBeVisible();
    expect(hint.queryByText('请先配置 AI')).not.toBeInTheDocument();
    expect(submitArticleWrite).not.toHaveBeenCalledWith(expect.objectContaining({
      body: expect.objectContaining({reason: 'MANUAL_SAVE'}),
    }));
    expect(prepareModelUsage).not.toHaveBeenCalled();
    expect(request).not.toHaveBeenCalledWith(
      expect.stringMatching(/\/article\/ai\/(prepare|submit)$/), expect.anything(),
    );
  });

  it.each([
    ['翻译选中内容', 2], ['翻译并替换选中内容', 2], ['翻译并插入选中内容', 2],
    ['翻译本段', 5], ['翻译并替换本段', 5], ['翻译并插入引用', 5],
  ])('快捷翻译菜单恢复%s，直接沿用右侧模型与目标语言', async (label, to) => {
    const scope = detail.article.scope;
    const configKey = storageKey({userId: 'owner', scope}, 'article-ai-config', 'doc');
    const languageKey = storageKey({userId: 'owner', scope}, 'article-quick-ai-language', scope.workspaceId);
    const config = {
      ...scope, capabilityId: 'text', capabilityVersion: 'v1', bindingId: 'translation-model',
      bindingVersion: 'v2', budgetRef: 'translation-budget', maxInputTokens: 2048, maxOutputTokens: 128,
      timeoutSeconds: 30, temperature: null, topP: null
    };
    writeValue(configKey, config);
    writeValue(languageKey, '日文');
    const writesTranslation = label === '翻译并替换选中内容';
    const base = {articleVersion: detail.article.articleVersion, revisionNo: detail.article.revisionNo};
    const article = {...detail.article, articleVersion: base.articleVersion + 1, revisionNo: base.revisionNo + 1};
    const reply = (data: unknown) => ({status: 200, data: {success: true, code: '200', desc: '', data}});
    let finishTranslation!: (snapshot: Awaited<ReturnType<typeof getInvocationSnapshot>>) => void;
    if (writesTranslation) {
      vi.mocked(getInvocationSnapshot).mockReturnValueOnce(new Promise(resolve => {
        finishTranslation = resolve;
      }));
      vi.mocked(getWritingArticle).mockResolvedValueOnce({
        ...detail, article, document: {
          ...detail.document, canonicalJson: detail.document.canonicalJson.replace('原来', '翻訳'),
        }
      });
    }
    vi.mocked(discoverChatOptions).mockResolvedValue({
      httpStatus: 200, body: {
        success: true, code: 'OK', desc: '', data: {
          modelOptions: [{
            displayName: '翻译模型', resourceId: 'translation-model',
            binding: {type: 'binding', id: 'translation-model', version: 'v2'},
            capability: {type: 'capability', id: 'text', version: 'v1'}, contextWindowTokens: 4096,
            defaults: {maxInputTokens: 2048, maxOutputTokens: 128, timeoutSeconds: 30},
            limits: {
              maxInputTokens: 2048,
              maxOutputTokens: 512,
              maxInputBytes: 4096,
              maxOutputBytes: 4096,
              maxTimeoutSeconds: 60
            },
            budgetRefs: ['translation-budget'],
          }]
        }
      }
    });
    vi.mocked(request).mockImplementation(async url => {
      if (url === '/arte/article/ai/tasks') return reply([{task: 'TRANSLATE', available: true}]);
      if (writesTranslation) {
        if (url === '/arte/article/ai/prepare') return reply({preparation: {prepareId: 'prepared'}});
        if (url === '/arte/article/ai/submit') return reply({invocationId: 'invocation'});
        if (url === '/arte/article/ai/proposal') return reply({
          invocationId: 'invocation', resultDigest: 'result', resultStatus: 'VALID', text: '翻訳',
          selection: {material: 'RANGE', base, range: {nodeId: 'p1', from: 0, to}},
        });
        if (url === '/arte/article/ai/adopt') return reply({
          value: {
            target: {scope, articleId: 'doc'}, destination: 'EDITOR', articleVersion: article.articleVersion,
            revisionNo: article.revisionNo, draftId: null, draftRevision: null,
          }
        });
      }
      throw new Error('测试在任务准备处停止');
    });
    try {
      openArticle();
      const area = (await screen.findByText('原来的正文')).closest('.tiptap') as HTMLElement & { editor: Editor };
      act(() => {
        area.focus();
        area.editor.commands.setTextSelection({from: 1, to: 3});
      });
      fireEvent.mouseEnter(screen.getAllByRole('button', {name: '快捷翻译'})[0]);
      fireEvent.click(await screen.findByText(label, {selector: 'span'}));
      const preview = label === '翻译选中内容' || label === '翻译本段';
      const translation = within(preview ? await screen.findByRole('dialog', {name: '翻译'}) : area);
      if (writesTranslation) {
        expect(await translation.findByText('正在翻译…')).toBeVisible();
        expect(translation.getByRole('button', {name: '停止'})).toBeVisible();
        expect(area.editor.getText()).toBe('原来的正文');
        await act(async () => finishTranslation({
          status: {state: 'SUCCEEDED'}, result: {kind: 'GENERATION'},
        } as Awaited<ReturnType<typeof getInvocationSnapshot>>));
        await waitFor(() => expect(area.editor.getText()).toBe('翻訳的正文'));
        expect(translation.queryByRole('button', {name: '停止'})).not.toBeInTheDocument();
        act(() => {
          expect(area.editor.commands.undo()).toBe(true);
        });
        expect(area.editor.getText()).toBe('原来的正文');
      } else {
        expect(await translation.findByRole('alert')).toHaveTextContent('测试在任务准备处停止');
      }
      if (!preview) {
        expect(screen.queryByRole('dialog', {name: '翻译'})).not.toBeInTheDocument();
        if (!writesTranslation) expect(translation.getByRole('button', {name: '重试'})).toBeVisible();
        expect(area.editor.getText()).toBe('原来的正文');
      }
      await waitFor(() => expect(request).toHaveBeenCalledWith('/arte/article/ai/prepare', expect.objectContaining({
        data: expect.objectContaining({
          task: 'TRANSLATE', text: '目标语言：日文', binding: {type: 'binding', id: 'translation-model', version: 'v2'},
          budgetRef: 'translation-budget', selection: expect.objectContaining({range: {nodeId: 'p1', from: 0, to}}),
        }),
      })));
      expect(screen.queryByRole('button', {name: '确认提交'})).not.toBeInTheDocument();
    } finally {
      sessionStorage.removeItem(configKey);
      sessionStorage.removeItem(languageKey);
      vi.mocked(request).mockReset();
      vi.mocked(discoverChatOptions).mockResolvedValue({
        httpStatus: 200,
        body: {success: true, code: 'OK', desc: '', data: {modelOptions: []}}
      });
    }
  });

  it.each<[string, JSONContent]>([
    ['图片', {type: 'image', attrs: {src: 'https://example.test/article.png'}}],
    ['块级公式', {type: 'blockMath', attrs: {latex: 'x^2'}}],
    ['Mermaid', {type: 'mermaid'}],
    ['代码块', {type: 'codeBlock', content: [{type: 'text', text: 'const total = 1'}]}],
    ['音频', {type: 'audio', attrs: {src: 'https://example.test/article.mp3'}}],
    ['视频', {type: 'video', attrs: {src: 'https://example.test/article.mp4'}}],
  ])('斜杠 AI 卡片放在%s后面的输入段落下方', async (_label, mediaNode) => {
    openArticle();
    const area = (await screen.findByText('原来的正文')).closest('.tiptap') as HTMLElement & { editor: Editor };
    const editor = area.editor;
    let from = 0;
    act(() => {
      editor.commands.setContent({
        type: 'doc', content: [
          mediaNode,
          {type: 'paragraph', attrs: {nodeId: 'slash-target'}, content: [{type: 'text', text: '/'}]},
          {type: 'paragraph', attrs: {nodeId: 'after-slash'}, content: [{type: 'text', text: '下面正文'}]},
        ]
      });
      from = editor.state.doc.firstChild!.nodeSize + 1;
      editor.commands.setTextSelection(from + 1);
    });
    const slash = editor.extensionManager.extensions.find(extension => extension.name === 'slashCommand')!;
    const choices = await slash.options.suggestion.items({query: '', editor});
    expect(choices[0].title).toBe('AI 任务');
    act(() => choices[0].command({editor, range: {from, to: from + 1}}));
    const card = await screen.findByRole('dialog', {name: 'AI 任务'});
    const dialog = within(card);
    const paragraph = editor.view.nodeDOM(from - 1) as HTMLElement;
    expect(paragraph.previousElementSibling).toBe(editor.view.nodeDOM(0));
    expect(card.parentElement).toBe(paragraph.nextElementSibling);
    expect(card.parentElement?.nextElementSibling).toHaveTextContent('下面正文');
    expect(card).not.toHaveClass('fixed');
    expect(card).toHaveClass('w-full');
    expect(dialog.getByRole('button', {name: '打开 AI 侧栏'}).closest('header')).toBeInTheDocument();
    expect(dialog.getByRole('textbox', {name: '本次要求'})).toBeVisible();
    expect(dialog.getByRole('button', {name: /^生成 \((?:Ctrl|⌘) \+ Enter\)$/})).toBeDisabled();
    expect(editor.state.doc.child(1).textContent).toBe('');
    fireEvent.change(dialog.getByRole('textbox', {name: '本次要求'}), {target: {value: '写一段总结'}});
    expect(editor.state.doc.textContent).not.toContain('写一段总结');
    fireEvent.click(dialog.getByRole('button', {name: '关闭正文 AI'}));
    expect(screen.queryByRole('dialog', {name: 'AI 任务'})).not.toBeInTheDocument();
    expect(paragraph.nextElementSibling).toHaveTextContent('下面正文');
  });

  it('斜杠 AI 卡片切换生成与提问，使用 Mod + Enter 提交表单', async () => {
    vi.mocked(locateWritingArticle).mockResolvedValue(detail);
    render(articlePage('doc', false, undefined, undefined, false, false, undefined, true));
    const area = (await screen.findByText('原来的正文')).closest('.tiptap') as HTMLElement & { editor: Editor };
    const editor = area.editor;
    act(() => {
      editor.commands.setTextSelection(6);
      editor.commands.insertContent('/');
    });
    const slash = editor.extensionManager.extensions.find(extension => extension.name === 'slashCommand')!;
    const choices = await slash.options.suggestion.items({query: '', editor});
    act(() => choices[0].command({editor, range: {from: 6, to: 7}}));

    const dialog = within(await screen.findByRole('dialog', {name: 'AI 任务'}));
    const modes = within(dialog.getByRole('radiogroup', {name: 'AI 任务模式'}));
    expect(modes.getByRole('radio', {name: '生成正文'})).toBeChecked();
    const input = dialog.getByRole('textbox', {name: '本次要求'});
    fireEvent.keyDown(input, {key: 'Enter', ctrlKey: true});
    expect(dialog.queryByRole('alert')).not.toBeInTheDocument();
    fireEvent.click(modes.getByRole('radio', {name: '提问'}));
    expect(dialog.getByRole('button', {name: /^提交问题 \((?:Ctrl|⌘) \+ Enter\)$/})).toBeDisabled();
    fireEvent.change(input, {target: {value: '解释这段'}});
    expect(fireEvent.keyDown(input, {key: 'Enter'})).toBe(true);
    expect(fireEvent.keyDown(input, {key: 'Enter', metaKey: true, isComposing: true})).toBe(true);
    expect(dialog.queryByRole('alert')).not.toBeInTheDocument();
    expect(fireEvent.keyDown(input, {key: 'Enter', metaKey: true})).toBe(false);
    expect(await dialog.findByRole('alert')).toHaveTextContent('请先配置 AI');
    expect(fireEvent.keyDown(input, {key: 'Escape', metaKey: true})).toBe(false);
    await waitFor(() => expect(area).toHaveFocus());
    expect(screen.queryByRole('dialog', {name: 'AI 任务'})).not.toBeInTheDocument();
    expect(editor.getText()).toBe('原来的正文');
  });

  it.each<[string, string, number?]>([['段尾', ''], ['尾随半角空格', ' '], ['尾随全角空格', '\u3000'], ['段中', '', 2]])(
    '在已有正文的%s输入斜杠打开命令列表，点击退出后回到原文', async (_label, whitespace, position) => {
      openArticle();
      const text = '原来的正文';
      const area = (await screen.findByText(text)).closest('.tiptap') as HTMLElement & { editor: Editor };
      const {editor} = area;
      const slashFrom = position ?? text.length + 1;
      act(() => {
        if (whitespace) editor.commands.insertContentAt(slashFrom, whitespace, {parseOptions: {preserveWhitespace: 'full'}});
        editor.commands.setTextSelection(slashFrom);
        editor.commands.insertContent('/');
      });
      await screen.findByText('在正文中提问或生成内容');
      act(() => {
        editor.commands.insertContent('ai');
      });
      expect(slashCommandPluginKey.getState(editor.state)?.range).toEqual({from: slashFrom, to: slashFrom + 3});
      fireEvent.keyDown(area, {key: 'Enter'});
      const dialog = within(await screen.findByRole('dialog', {name: 'AI 任务'}));
      expect(dialog.getByText('生成内容将插入到本段之后')).toBeVisible();
      fireEvent.change(dialog.getByRole('textbox', {name: '本次要求'}), {target: {value: '临时生成要求'}});
      fireEvent.click(dialog.getByRole('button', {name: /^退出 \((?:Ctrl|⌘) \+ Esc\)$/}));
      await waitFor(() => expect(area).toHaveFocus());
      expect(screen.queryByRole('dialog', {name: 'AI 任务'})).not.toBeInTheDocument();
      expect(editor.getText()).toBe(text + whitespace);
      expect(editor.state.selection.from).toBe(slashFrom);
    });

  it('斜杠无匹配时隐藏列表，退格后恢复过滤结果和完整列表', async () => {
    openArticle();
    const area = (await screen.findByText('原来的正文')).closest('.tiptap') as HTMLElement & { editor: Editor };
    const {editor} = area;
    act(() => {
      editor.chain().setTextSelection(6).insertContent('/').run();
    });
    const menuFor = async (title: string) => (await screen.findByText(title)).closest('.tiny-scrollbar')!;
    const fullMenu = await menuFor('在正文中提问或生成内容');
    const fullCount = fullMenu.childElementCount;
    act(() => {
      editor.commands.insertContent('ai');
    });
    await waitFor(() => expect(fullMenu.childElementCount).toBeLessThan(fullCount));
    const filteredCount = fullMenu.childElementCount;
    act(() => {
      editor.commands.insertContent('网关');
    });
    await waitFor(() => expect(fullMenu).not.toBeInTheDocument());
    expect(screen.queryByText('暂无结果')).not.toBeInTheDocument();
    expect(editor.getText()).toBe('原来的正文/ai网关');
    act(() => {
      const end = editor.state.selection.from;
      editor.commands.deleteRange({from: end - 2, to: end});
    });
    const restored = await menuFor('在正文中提问或生成内容');
    expect(restored.childElementCount).toBe(filteredCount);
    act(() => {
      const end = editor.state.selection.from;
      editor.commands.deleteRange({from: end - 2, to: end});
    });
    await waitFor(() => expect(restored.childElementCount).toBe(fullCount));
    expect(editor.getText()).toBe('原来的正文/');
  });

  it('在段中按 Esc 或移动到右侧原文可关闭斜杠菜单并保留斜杠', async () => {
    openArticle();
    const area = (await screen.findByText('原来的正文')).closest('.tiptap') as HTMLElement & { editor: Editor };
    const {editor} = area;
    act(() => {
      editor.commands.setTextSelection(4);
      editor.commands.insertContent('/');
    });
    await screen.findByText('在正文中提问或生成内容');
    fireEvent.keyDown(area, {key: 'Escape'});
    expect(screen.queryByText('在正文中提问或生成内容')).not.toBeInTheDocument();
    expect(editor.getText()).toBe('原来的/正文');

    act(() => {
      editor.commands.deleteRange({from: 4, to: 5});
      editor.commands.insertContent('/');
    });
    await screen.findByText('在正文中提问或生成内容');
    act(() => {
      editor.commands.setTextSelection(6);
    });
    expect(slashCommandPluginKey.getState(editor.state)?.active).toBe(false);
    expect(editor.getText()).toBe('原来的/正文');
  });

  it.each(['tableCell', 'tableHeader'])('在 %s 内将斜杠保留为正文', async cellType => {
    openArticle();
    const area = (await screen.findByText('原来的正文')).closest('.tiptap') as HTMLElement & { editor: Editor };
    const {editor} = area;
    act(() => {
      editor.commands.setContent({
        type: 'doc', content: [{
          type: 'table', content: [{
            type: 'tableRow', content: [{
              type: cellType, content: [{type: 'paragraph', content: [{type: 'text', text: '网关'}]}],
            }]
          }]
        }]
      });
      editor.commands.setTextSelection(6);
      editor.commands.insertContent('/');
    });
    expect(slashCommandPluginKey.getState(editor.state)?.active).toBe(false);
    expect(fireEvent.keyDown(area, {key: '/'})).toBe(true);
    act(() => {
      editor.commands.insertContent('/协议');
    });
    expect(editor.state.selection.$from.parent.textContent).toBe('网关//协议');
    expect(screen.queryByText('请在正文的普通段落中使用 AI 任务。')).not.toBeInTheDocument();
  });

  it.each(['code', 'link'])('在 %s 中输入斜杠保留普通输入行为', async kind => {
    openArticle();
    const area = (await screen.findByText('原来的正文')).closest('.tiptap') as HTMLElement & { editor: Editor };
    const {editor} = area;
    act(() => {
      editor.chain().setTextSelection({from: 1, to: 6}).setMark(kind, {href: 'https://example.test'}).run();
      editor.commands.setTextSelection(4);
      editor.commands.insertContent('/');
    });
    expect(editor.getText()).toBe('原来的/正文');
    expect(slashCommandPluginKey.getState(editor.state)?.active).toBe(false);
  });

  it('手动键入第二个斜杠触发补全，链接中的第二个斜杠保留普通按键行为', async () => {
    openArticle();
    const area = (await screen.findByText('原来的正文')).closest('.tiptap') as HTMLElement & { editor: Editor };
    const editor = area.editor;
    act(() => {
      editor.commands.setTextSelection(6);
      editor.commands.insertContent('/');
    });
    expect(editor.getText()).toBe('原来的正文/');
    const menu = (await screen.findByText('在正文中提问或生成内容')).closest('.tiny-scrollbar')?.parentElement;
    expect(menu).toHaveStyle({visibility: 'hidden'});
    expect(fireEvent.keyDown(area, {key: '/'})).toBe(false);
    expect(editor.getText()).toBe('原来的正文');
    const panel = within(area);
    expect(await panel.findByRole('alert')).toHaveTextContent('请先配置 AI');
    await new Promise(resolve => setTimeout(resolve, 250));
    expect(menu).not.toBeInTheDocument();
    fireEvent.keyDown(area, {key: 'Escape'});
    expect(panel.queryByText('请先配置 AI')).not.toBeInTheDocument();
    act(() => {
      editor.commands.insertContent(' https:/');
    });
    expect(slashCommandPluginKey.getState(editor.state)?.active).toBe(false);
    expect(fireEvent.keyDown(area, {key: '/'})).toBe(true);
    expect(editor.getText()).toContain('https:/');
  });

  const cookbookUrl = 'https://platform.claude.com/cookbook/capabilities-contextual-embeddings-guide';
  const oldLinkClass = '!text-foreground underline underline-offset-[3px] transition-colors cursor-pointer';

  function openCookbookArticle(href = cookbookUrl, bold = true) {
    openArticle({
      document: {
        ...detail.document, canonicalJson: JSON.stringify({
          type: 'doc', content: [{
            type: 'paragraph', attrs: {nodeId: 'p1'}, content: [{
              type: 'text', text: 'our cookbook', marks: [
                ...(bold ? [{type: 'bold'}] : []),
                {type: 'link', attrs: {href, target: '_self', title: 'Cookbook', class: oldLinkClass, rel: 'noopener'}},
              ],
            }]
          }],
        })
      }
    });
  }

  it('在链接浮层点击红色删除图标，只移除所指链接并保留加粗', async () => {
    const cookbook = {type: 'link', attrs: {href: cookbookUrl}};
    const nextUrl = 'https://example.test/next';
    openArticle({
      document: {
        ...detail.document, canonicalJson: JSON.stringify({
          type: 'doc', content: [{
            type: 'paragraph', attrs: {nodeId: 'p1'}, content: [
              {type: 'text', text: 'our ', marks: [cookbook]},
              {type: 'text', text: 'cookbook', marks: [{type: 'bold'}, cookbook]},
              {type: 'text', text: ' and '},
              {type: 'text', text: 'next', marks: [{type: 'link', attrs: {href: nextUrl}}]},
            ]
          }],
        })
      }
    });
    const label = await screen.findByText('cookbook');
    const area = label.closest('.tiptap') as HTMLElement & { editor: Editor };

    fireEvent.mouseOver(label);
    const remove = await screen.findByRole('button', {name: '移除链接'});
    expect(screen.getByRole('button', {name: '编辑链接'}).nextElementSibling).toBe(remove);
    expect(remove).toHaveClass('text-[color:var(--ant-color-error,#ff4d4f)]');
    fireEvent.click(remove);

    expect(area).toHaveTextContent('our cookbook and next');
    expect(area.querySelector('strong')).toHaveTextContent('cookbook');
    expect([...area.querySelectorAll('a')].map(link => link.getAttribute('href'))).toEqual([nextUrl]);
    expect(screen.queryByRole('button', {name: '移除链接'})).not.toBeInTheDocument();
    act(() => {
      area.editor.commands.undo();
    });
    expect(area.querySelector(`a[href="${cookbookUrl}"]`)).toBeInTheDocument();
  });

  it('只读文章的链接浮层没有移除入口', async () => {
    openArticle({
      editable: false, document: {
        ...detail.document, canonicalJson: JSON.stringify({
          type: 'doc', content: [{
            type: 'paragraph', attrs: {nodeId: 'p1'}, content: [{
              type: 'text', text: 'our cookbook', marks: [{type: 'link', attrs: {href: cookbookUrl}}],
            }]
          }],
        })
      }
    });
    fireEvent.mouseOver(await screen.findByRole('link', {name: 'our cookbook'}));
    expect(await screen.findByRole('button', {name: '复制链接'})).toBeInTheDocument();
    expect(screen.queryByRole('button', {name: '移除链接'})).not.toBeInTheDocument();
  });

  it('直接保存旧链接时修复样式和关系属性，保留正文格式、打开方式和选区', async () => {
    vi.mocked(submitArticleWrite).mockResolvedValueOnce({
      operationId: 'op', status: 1, delivery: 0, resultVersion: 6,
      acceptedAt: detail.article.updatedAt, completedAt: detail.article.updatedAt,
      value: {articleId: 'doc', articleVersion: 6, revisionNo: 4, contentDigest: 'digest', noChange: false},
    });
    openCookbookArticle();
    const link = await screen.findByRole('link', {name: 'our cookbook'});
    const area = link.closest('.tiptap') as HTMLElement & { editor: Editor };
    const {editor} = area;
    expect(link).toHaveClass('!text-foreground');
    act(() => {
      editor.commands.setTextSelection({from: 2, to: 6});
    });

    fireEvent.click(screen.getByRole('button', {name: '保存文章内容'}));
    await waitFor(() => expect(submitArticleWrite).toHaveBeenCalledWith(expect.objectContaining({
      path: 'articles/save',
      body: expect.objectContaining({document: expect.objectContaining({json: editor.getJSON()})}),
    })));
    const updated = area.querySelector('a')!;
    expect(updated.textContent).toBe('our cookbook');
    expect(updated).toHaveAttribute('href', cookbookUrl);
    expect(updated).toHaveAttribute('target', '_self');
    expect(updated).toHaveAttribute('title', 'Cookbook');
    expect(updated).toHaveAttribute('rel', ARTICLE_SCHEMA.marks.link.attrs.rel.default);
    expect(updated).toHaveAttribute('class', ARTICLE_SCHEMA.marks.link.attrs.class.default);
    expect(updated.closest('strong') ?? updated.querySelector('strong')).not.toBeNull();
    expect(editor.state.selection).toMatchObject({from: 2, to: 6});
  });

  it('保存仍会提交原始无效地址，正文校验可以定位到该链接', async () => {
    const href = 'https:///cookbook';
    const reason = '超链接地址无效，请修改或移除该链接。';
    const desc = `文章正文无效：第 1 个正文块（内部位置 1），${reason}`;
    vi.mocked(submitArticleWrite).mockRejectedValueOnce(new AiApiError(422, {
      code: 'INVALID_DOCUMENT', desc, data: {path: [1, 1], reason},
    }));
    openCookbookArticle(href, false);
    await screen.findByRole('link', {name: 'our cookbook'});
    fireEvent.click(screen.getByRole('button', {name: '保存文章内容'}));
    expect(await screen.findByText(desc)).toBeInTheDocument();
    const link = screen.getByRole('link', {name: 'our cookbook'});
    expect(link).toHaveAttribute('href', href);
    const scroll = vi.spyOn(link, 'scrollIntoView').mockImplementation(() => undefined);
    try {
      fireEvent.click(screen.getByRole('button', {name: '定位问题内容'}));
      expect(scroll).toHaveBeenCalledWith({behavior: 'smooth', block: 'center'});
    } finally {
      scroll.mockRestore();
    }
  });

  it.each(['our cookbook', 'Cookbook 指南'])('从编辑链接弹窗把显示文字保存为「%s」会修复旧属性', async text => {
    openCookbookArticle();
    const link = await screen.findByRole('link', {name: 'our cookbook'});
    const {editor} = link.closest('.tiptap') as HTMLElement & { editor: Editor };
    act(() => {
      editor.commands.setTextSelection(3);
      toggleLink(editor);
    });
    const linkDialog = await screen.findByRole('dialog', {name: '编辑链接'});
    const dialog = within(linkDialog);
    expect(dialog.getByRole('textbox', {name: '链接地址'})).toHaveValue(cookbookUrl);
    fireEvent.change(dialog.getByRole('textbox', {name: '显示文本'}), {target: {value: text}});
    fireEvent.click(dialog.getByRole('button', {name: /^保\s*存$/}));
    const updated = screen.getByRole('link', {name: text});
    expect(updated).toHaveAttribute('href', cookbookUrl);
    expect(updated).toHaveAttribute('target', '_self');
    expect(updated).toHaveAttribute('title', 'Cookbook');
    expect(updated).toHaveAttribute('rel', ARTICLE_SCHEMA.marks.link.attrs.rel.default);
    expect(updated).toHaveAttribute('class', ARTICLE_SCHEMA.marks.link.attrs.class.default);
    await waitFor(() => expect(linkDialog).toHaveClass('ant-zoom-leave-active'));
    fireEvent.animationEnd(linkDialog);
    await waitFor(() => expect(linkDialog).not.toBeInTheDocument());
  });

  it('拒绝缺少主机名的链接，并能原样保存站内文章路径', async () => {
    vi.mocked(submitArticleWrite).mockResolvedValue({
      operationId: 'op', status: 1, delivery: 0, resultVersion: 6,
      acceptedAt: detail.article.updatedAt, completedAt: detail.article.updatedAt,
      value: {articleId: 'doc', articleVersion: 6, revisionNo: 4, contentDigest: 'digest', noChange: false},
    });
    openArticle();
    const content = await screen.findByText('原来的正文');
    const {editor} = content.closest('.tiptap') as HTMLElement & { editor: Editor };
    act(() => {
      editor.commands.setTextSelection({from: 1, to: 6});
      toggleLink(editor);
    });
    const linkDialog = await screen.findByRole('dialog', {name: '编辑链接'});
    const dialog = within(linkDialog);
    const address = dialog.getByRole('textbox', {name: '链接地址'});
    const saveLink = dialog.getByRole('button', {name: /^保\s*存$/});
    const path = '/Writing/BasicWriting?articleId=69';
    fireEvent.change(address, {target: {value: `https://${path}`}});
    fireEvent.click(saveLink);
    expect(dialog.getByText('请输入有效的链接地址')).toBeInTheDocument();
    expect(content.querySelector('a')).toBeNull();

    fireEvent.change(address, {target: {value: path}});
    expect(within(saveLink).getByText(/\((Ctrl|⌘) \+ Enter\)/)).toBeInTheDocument();
    fireEvent.keyDown(dialog.getByRole('textbox', {name: '显示文本'}), {key: 'Enter', ctrlKey: true});
    expect(await screen.findByRole('link', {name: '原来的正文'})).toHaveAttribute('href', path);
    await waitFor(() => expect(linkDialog).toHaveClass('ant-zoom-leave-active'));
    fireEvent.animationEnd(linkDialog);
    await waitFor(() => expect(address).not.toBeInTheDocument());
    fireEvent.click(screen.getByRole('button', {name: '保存文章内容'}));
    await waitFor(() => expect(submitArticleWrite).toHaveBeenCalledWith(expect.objectContaining({
      path: 'articles/save', body: expect.objectContaining({
        document: expect.objectContaining({json: editor.getJSON()}),
      }),
    })));
  });

  it('在插入文字链接时提示主机名缺失，并接受中文锚点', async () => {
    render(<QueryClientProvider client={new QueryClient()}>
      <ArticleWritingEditor detail={detail} subjectId="owner" onBackHome={vi.fn()} onOpenCopy={vi.fn()}/>
    </QueryClientProvider>);
    fireEvent.click(await screen.findByRole('button', {name: /^插\s*入$/}));
    fireEvent.click(await screen.findByRole('menuitem', {name: '文字链接'}));
    const dialog = within(await screen.findByRole('dialog', {name: '插入链接'}));
    const address = dialog.getByRole('textbox', {name: '链接地址'});
    const confirm = dialog.getByRole('button', {name: /OK|确\s*定/});
    fireEvent.change(address, {target: {value: 'https:///Writing/BasicWriting?articleId=69'}});
    fireEvent.click(confirm);
    expect(dialog.getByRole('alert')).toHaveTextContent('请输入有效的 HTTP(S) 地址、站内路径或锚点。');

    fireEvent.change(address, {target: {value: '#然而'}});
    expect(within(confirm).getByText(/\((Ctrl|⌘) \+ Enter\)/)).toBeInTheDocument();
    fireEvent.keyDown(address, {key: 'Enter', ctrlKey: true});
    expect(await screen.findByRole('link', {name: '#然而'})).toHaveAttribute('href', '#然而');
  });

  it('属性按真实文章空间读取模型，手工摘要按当前版本保存且失败后保留输入', async () => {
    const fresh: ArticleDetail = {
      ...detail,
      article: {...detail.article, articleVersion: 6, revisionNo: 4},
      metadata: {...detail.metadata, summary: '新的文章摘要'},
    };
    vi.mocked(getWritingArticle).mockResolvedValue(fresh);
    vi.mocked(submitArticleWrite)
      .mockRejectedValueOnce(new AiApiError(400, {}, '第一次保存未完成'))
      .mockResolvedValueOnce({
        operationId: 'metadata', status: 1, delivery: 0, resultVersion: 6,
        acceptedAt: detail.article.updatedAt, completedAt: detail.article.updatedAt,
        value: {articleId: 'doc', articleVersion: 6, revisionNo: 4, contentDigest: 'digest', noChange: false}
      });
    openArticle();
    await screen.findByRole('textbox', {name: '文章标题'});
    const sidebar = within(screen.getByRole('complementary'));
    fireEvent.click(sidebar.getByRole('button', {name: '属性'}));
    const properties = within(screen.getByRole('region', {name: '文章属性'}));
    const summary = properties.getByRole('textbox', {name: '文章摘要'});
    expect(properties.getByText(/字数：5\/200000/)).toBeVisible();
    const countTrack = properties.getByRole('progressbar').querySelector<HTMLElement>('.ant-progress-track');
    expect(parseFloat(countTrack?.style.width ?? '')).toBeGreaterThan(0);
    expect(discoverChatOptions).toHaveBeenCalledWith(
      {scope: detail.article.scope, includeUnpreparedModels: true}, expect.any(Object));
    expect(properties.getByRole('button', {name: 'AI 生成摘要'})).toBeDisabled();
    fireEvent.change(summary, {target: {value: fresh.metadata.summary}});
    fireEvent.click(properties.getByRole('button', {name: '保存摘要'}));
    await properties.findByText(/摘要保存尚未完成/);
    expect(summary).toHaveValue(fresh.metadata.summary);
    fireEvent.click(properties.getByRole('button', {name: '保存摘要'}));
    await properties.findByText('摘要已保存');
    expect(submitArticleWrite).toHaveBeenLastCalledWith(expect.objectContaining({
      path: 'articles/updateMetadata',
      body: {
        target: {scope: detail.article.scope, articleId: 'doc'}, title: detail.article.title,
        expectedVersion: 5, metadata: fresh.metadata,
      },
    }));
    expect(summary).toHaveValue(fresh.metadata.summary);
    expect(properties.getByRole('button', {name: '保存摘要'})).toBeDisabled();
  });

  it('共享 AI 未开放时显示提示，属性仍将未准备预算的模型带入摘要任务', async () => {
    const model: ChatModelOption = {
      displayName: '空间写作模型',
      binding: {type: 'binding' as const, id: 'writer', version: 'v1'},
      capability: {type: 'capability' as const, id: 'text', version: 'v1'},
      contextWindowTokens: 4096,
      defaults: {maxInputTokens: 2048, maxOutputTokens: 128, timeoutSeconds: 30},
      limits: {
        maxInputTokens: 2048,
        maxOutputTokens: 512,
        maxInputBytes: 4096,
        maxOutputBytes: 4096,
        maxTimeoutSeconds: 60
      },
      budgetRefs: [],
    };
    vi.mocked(discoverChatOptions).mockImplementation(async () => ({
      httpStatus: 200, body: {success: true, code: 'OK', desc: '', data: {modelOptions: [model]}},
    }));
    try {
      openArticle();
      await screen.findByRole('textbox', {name: '文章标题'});
      const sidebar = within(screen.getByRole('complementary'));
      fireEvent.click(sidebar.getByRole('button', {name: 'AI'}));
      expect(sidebar.getByText('当前文章工作台未开放共享 AI 会话。')).toBeVisible();
      fireEvent.click(sidebar.getByRole('button', {name: '属性'}));
      const select = await screen.findByRole('combobox', {name: '文章 AI 模型'});
      await waitFor(() => expect(select).toBeEnabled());
      fireEvent.mouseDown(select);
      const option = await screen.findByText('空间写作模型 · v1 · 预算待准备', {selector: '.ant-select-item-option-content'});
      fireEvent.click(option);
      const generate = screen.getByRole('button', {name: 'AI 生成摘要'});
      await waitFor(() => expect(generate).toBeEnabled());
      fireEvent.click(generate);
      const task = within((await screen.findByText('确认资料并生成摘要')).closest('[role="dialog"]')!);
      expect(await task.findByText('空间写作模型')).toBeVisible();
      expect(await task.findByText('生成前需要准备此工作空间的兼容预算。')).toBeVisible();
      expect(task.getByRole('button', {name: '确认资料并生成摘要'})).toBeDisabled();
      expect(submitArticleWrite).not.toHaveBeenCalled();
    } finally {
      vi.mocked(discoverChatOptions).mockImplementation(async () => ({
        httpStatus: 200, body: {success: true, code: 'OK', desc: '', data: {modelOptions: []}},
      }));
    }
  });

  it.each([401, 403, 404])('文章通知返回 %s 时保留正文、提示原因并停止轮询', async status => {
    vi.mocked(locateWritingArticle).mockResolvedValue(detail);
    vi.mocked(request).mockResolvedValue({
      status, data: {success: false, code: 'PLATFORM_UNAUTHENTICATED', desc: '无权读取'}
    });
    try {
      render(articlePage('doc', false, undefined, undefined, false, false, undefined, false, true));
      await screen.findByText(status === 401
        ? '登录状态已失效，已暂停文章变更通知。请重新登录后重新打开文章。'
        : '无法继续读取文章变更通知，请确认文章仍存在且当前账号有读取权限。');
      expect(screen.getByText('原来的正文')).toBeVisible();
      const requests = () => vi.mocked(request).mock.calls.filter(([url]) => url === '/arte/article/events');
      expect(requests()).toHaveLength(1);
      vi.useFakeTimers();
      await act(async () => {
        await vi.advanceTimersByTimeAsync(15000);
      });
      expect(requests()).toHaveLength(1);
      expect(submitArticleWrite).not.toHaveBeenCalled();
    } finally {
      vi.useRealTimers();
      vi.mocked(request).mockReset();
    }
  });

  it.each([false, true])('对比后确认重新加载，远端再更新时保留本地内容（更新=%s）', async remoteChanged => {
    vi.mocked(submitArticleWrite).mockRejectedValueOnce(new AiApiError(422, {
      code: 'ATTACHMENT_REFERENCE_LIMIT', desc: '每版正文最多引用 512 个附件',
    }));
    const remote: ArticleDetail = {
      ...detail, article: {...detail.article, articleVersion: 6, revisionNo: 4, title: '对比看到的远端标题'},
      document: {...detail.document, canonicalJson: detail.document.canonicalJson.replace('原来的正文', '远端正文')},
    };
    vi.mocked(getWritingArticle).mockResolvedValueOnce(remote).mockResolvedValueOnce(remoteChanged
      ? {...remote, article: {...remote.article, articleVersion: 7, revisionNo: 5}}
      : remote);
    openArticle({}, true);
    fireEvent.change(await screen.findByRole('textbox', {name: '文章标题'}), {target: {value: '本地未保存标题'}});
    fireEvent.click(screen.getByRole('button', {name: '保存文章内容'}));
    fireEvent.click(await screen.findByRole('button', {name: '对比服务端版本'}));
    const compare = within(await screen.findByRole('dialog', {name: '服务端修订 4'}));
    expect(compare.getByText('远端正文')).toBeInTheDocument();
    const reload = compare.getByRole('button', {name: '重新加载服务端版本'});
    expect(reload).toBeEnabled();
    fireEvent.click(reload);
    expect(await compare.findByText('放弃本地修改并重新加载？')).toBeInTheDocument();
    expect(getWritingArticle).toHaveBeenCalledTimes(1);
    fireEvent.click(compare.getByRole('button', {name: '放弃修改并加载'}));
    if (remoteChanged) {
      expect(await compare.findByText(/服务端版本已变化/)).toBeInTheDocument();
      expect(compare.getByRole('button', {name: '重新对比'})).toBeEnabled();
      expect(screen.getByRole('textbox', {name: '文章标题'})).toHaveValue('本地未保存标题');
    } else {
      expect(await screen.findByText('远端正文', {selector: '.tiptap p'})).toBeVisible();
      expect(screen.getByRole('textbox', {name: '文章标题'})).toHaveValue('对比看到的远端标题');
      expect(screen.queryByText('正文附件超限')).not.toBeInTheDocument();
    }
  });

  it('从远端修订提示直接加载正文，读到旧修订时保留提示，成功后关闭', async () => {
    const original = {...detail, editable: false};
    const announced: ArticleDetail = {
      ...original, article: {...detail.article, articleVersion: 6, revisionNo: 4},
    };
    const latest: ArticleDetail = {
      ...original,
      article: {...detail.article, articleVersion: 7, revisionNo: 5, title: '远端新版标题'},
      document: {
        ...detail.document,
        canonicalJson: detail.document.canonicalJson.replace('原来的正文', '远端新版正文')
      },
    };
    let finishRead!: (value: ArticleDetail) => void;
    vi.mocked(locateWritingArticle).mockResolvedValue(original);
    vi.mocked(getWritingArticle).mockResolvedValueOnce(announced).mockResolvedValueOnce(original)
      .mockImplementationOnce(() => new Promise(resolve => {
        finishRead = resolve;
      }));
    vi.mocked(request).mockImplementation(async url => url === '/arte/article/events'
      ? {status: 200, data: {success: true, data: {items: [], next: 1}}}
      : {status: 404, data: {success: false}});
    try {
      render(articlePage('doc', false, undefined, undefined, false, false, undefined, false, true));
      const banner = await screen.findByText('服务端已有正式修订 4');
      expect(screen.getByRole('button', {name: '查看远端版本'})).toBeVisible();
      const load = screen.getByRole('button', {name: '直接加载'});
      fireEvent.click(load);
      await screen.findByText(/暂未读到最新文章版本/);
      expect(banner).toBeInTheDocument();
      expect(screen.getByText('原来的正文', {selector: '.tiptap p'})).toBeVisible();

      fireEvent.click(load);
      fireEvent.click(load);
      expect(getWritingArticle).toHaveBeenCalledTimes(3);
      expect(banner).toBeInTheDocument();
      await act(async () => finishRead(latest));

      expect(await screen.findByText('远端新版正文', {selector: '.tiptap p'})).toBeVisible();
      expect(screen.getByRole('textbox', {name: '文章标题'})).toHaveValue('远端新版标题');
      expect(banner).not.toBeInTheDocument();
      expect(screen.queryByText(/暂未读到最新文章版本/)).not.toBeInTheDocument();
      expect(submitArticleWrite).not.toHaveBeenCalled();
    } finally {
      vi.mocked(request).mockReset();
    }
  });

  it('采纳回执与修订通知交错到达时，原地同步正文且不显示远端修订横幅', async () => {
    const target = {scope: detail.article.scope, articleId: detail.article.articleId};
    const base = {articleVersion: 5, revisionNo: 3, draftId: null, draftRevision: null};
    const next: ArticleDetail = {
      ...detail, article: {...detail.article, articleVersion: 6, revisionNo: 4},
      document: {
        ...detail.document,
        canonicalJson: detail.document.canonicalJson.replace('原来的正文', '采纳后的正文')
      },
    };
    const key = storageKey({userId: 'owner', scope: target.scope}, 'article-ai-adopt', target.articleId);
    writeValue(key, {key: 'adopt-op', base, input: {target, destination: 'EDITOR', invocationId: 'invocation'}});
    let sendNotice!: (value: unknown) => void;
    let sendReceipt!: (value: unknown) => void;
    const notice = new Promise(resolve => {
      sendNotice = resolve;
    });
    const receipt = new Promise(resolve => {
      sendReceipt = resolve;
    });
    vi.mocked(locateWritingArticle).mockResolvedValue(detail);
    vi.mocked(getWritingArticle).mockResolvedValue(next);
    vi.mocked(request).mockImplementation(async url => {
      if (url === '/arte/article/events') return notice;
      if (url === '/arte/article/ai/adoptionReceipt') return receipt;
      return {status: 404, data: {success: false, code: '404', desc: '夹具未提供此接口'}};
    });
    try {
      const navigate = vi.fn();
      render(articlePage('doc', false, navigate, undefined, false, false, undefined, true, true));
      const editor = (await screen.findByText('原来的正文')).closest('.tiptap');
      const sidebar = within(screen.getByRole('complementary'));
      fireEvent.click(sidebar.getByRole('button', {name: 'AI'}));
      fireEvent.click(await sidebar.findByRole('button', {name: '核对原采纳操作'}));
      await waitFor(() => expect(request).toHaveBeenCalledWith('/arte/article/ai/adoptionReceipt', expect.anything()));
      await act(async () => sendNotice({status: 200, data: {success: true, data: {items: [], next: 1}}}));
      await waitFor(() => expect(getWritingArticle).toHaveBeenCalledTimes(1));
      expect(screen.queryByText(/服务端已有正式修订|采纳已保存/)).not.toBeInTheDocument();

      await act(async () => sendReceipt({
        status: 200, data: {
          success: true, code: '200', desc: '', data: {
            status: 1, value: {
              ...base, target, originalTarget: target, invocationId: 'invocation', destination: 'EDITOR',
              articleVersion: 6, revisionNo: 4
            },
          }
        }
      }));
      expect(await within(editor as HTMLElement).findByText('采纳后的正文')).toBeVisible();
      expect(await sidebar.findByText('已采纳并同步')).toBeVisible();
      expect(screen.queryByText(/服务端已有正式修订|采纳已保存/)).not.toBeInTheDocument();
      expect(navigate).not.toHaveBeenCalled();
    } finally {
      sessionStorage.removeItem(key);
      vi.mocked(request).mockReset();
    }
  });

  it('文章侧栏切换模型时直接生效，首次使用等待兼容预算准备完成', async () => {
    const model: ChatModelOption = {
      displayName: 'deepseek-flash', resourceId: 'flash',
      binding: {type: 'binding', id: 'flash', version: 'v1'},
      capability: {type: 'capability', id: 'text', version: 'v1'}, contextWindowTokens: 4096,
      defaults: {maxInputTokens: 2048, maxOutputTokens: 128, timeoutSeconds: 30},
      limits: {
        maxInputTokens: 2048,
        maxOutputTokens: 512,
        maxInputBytes: 4096,
        maxOutputBytes: 4096,
        maxTimeoutSeconds: 60
      },
      budgetRefs: [],
    };
    const pro: ChatModelOption = {
      ...model, displayName: 'deepseek-v4-pro', resourceId: 'pro',
      binding: {...model.binding, id: 'pro'}, budgetRefs: ['pro-budget']
    };
    const scope = detail.article.scope;
    const preparable: ModelUsagePreparation = {
      scope, resource: {tenantId: scope.tenantId, type: 'model', resourceId: 'flash'}, binding: model.binding,
      rate: {type: 'rate', id: 'flash-rate', version: 'v1'}, state: 'PREPARABLE', reason: 'BUDGET_NOT_PREPARED',
      budgetRefs: [], approvedLimit: {amount: '10', currency: 'CNY'}, allowedActions: ['PREPARE_OWN_BUDGET'],
    };
    const ready: ModelUsagePreparation = {...preparable, state: 'READY', reason: 'READY', budgetRefs: ['flash-budget']};
    let prepared = false;
    vi.mocked(discoverChatOptions).mockImplementation(async () => ({
      httpStatus: 200, body: {
        success: true, code: 'OK', desc: '', data: {
          modelOptions: [prepared ? {...model, budgetRefs: ready.budgetRefs} : model, pro],
        }
      },
    }));
    vi.mocked(getModelUsageChecks).mockRejectedValue(new Error('无使用条件检查数据'));
    vi.mocked(getModelUsagePreparation).mockImplementation(async () => prepared ? ready : preparable);
    vi.mocked(prepareModelUsage).mockImplementation(async () => {
      prepared = true;
      return {
        operationId: 'prepare', status: 1, delivery: 0, value: ready, resultVersion: 0,
        acceptedAt: detail.article.updatedAt, completedAt: detail.article.updatedAt
      };
    });
    vi.mocked(locateWritingArticle).mockResolvedValue(detail);
    vi.mocked(request).mockImplementation(async url => url === '/arte/workspace/getWorkspace'
      ? {
        status: 200,
        data: {
          success: true,
          code: '200',
          desc: '',
          data: {scope, name: '写作空间', state: 0, currentRole: 0, version: 1}
        }
      }
      : {status: 404, data: {success: false, code: '404', desc: '夹具未提供此接口'}});
    try {
      render(articlePage('doc', false, undefined, undefined, false, false, undefined, true));
      await screen.findByRole('textbox', {name: '文章标题'});
      const sidebar = within(screen.getByRole('complementary'));
      fireEvent.click(sidebar.getByRole('button', {name: 'AI'}));
      expect(sidebar.queryByRole('checkbox', {name: '正文 AI 快捷入口'})).not.toBeInTheDocument();
      expect(sidebar.queryByRole('textbox', {name: '快捷翻译目标语言'})).not.toBeInTheDocument();
      expect(await screen.findByRole('button', {name: '选区 AI 任务'})).toBeInTheDocument();
      const select = await sidebar.findByRole('combobox', {name: '文章 AI 可用模型'});
      const choose = async (name: string) => {
        await waitFor(() => expect(select).toBeEnabled());
        fireEvent.mouseDown(select);
        fireEvent.click(await screen.findByText(name, {selector: '.ant-select-item-option-content'}));
      };
      const writingConfig = storageKey({userId: 'owner', scope}, 'article-writing-model', detail.article.articleId);
      await choose('deepseek-v4-pro · v1');
      await waitFor(() => expect(readValue(writingConfig).value).toMatchObject({budgetRef: 'pro-budget'}));
      expect(select.closest('.article-ai-model')?.querySelector('[role="status"]')).toBeNull();
      expect(prepareModelUsage).not.toHaveBeenCalled();
      await choose('deepseek-flash · v1 · 预算待准备');
      await waitFor(() => expect(readValue(writingConfig).value).toMatchObject({budgetRef: 'flash-budget'}));
      expect(prepareModelUsage).toHaveBeenCalledExactlyOnceWith({
        scope,
        resourceId: 'flash',
        binding: model.binding
      }, expect.any(String));
      expect(sidebar.queryByRole('combobox', {name: '文章 AI 兼容预算'})).not.toBeInTheDocument();
      expect(sidebar.queryByRole('button', {name: /应用发送偏好|取消修改/})).not.toBeInTheDocument();
      await choose('deepseek-v4-pro · v1');
      await waitFor(() => expect(readValue(writingConfig).value).toMatchObject({budgetRef: 'pro-budget'}));
      await choose('deepseek-flash · v1');
      await waitFor(() => expect(readValue(writingConfig).value).toMatchObject({budgetRef: 'flash-budget'}));
      expect(prepareModelUsage).toHaveBeenCalledTimes(1);
      fireEvent.click(sidebar.getByRole('tab', {name: '会话配置'}));
      const settings = within(sidebar.getByRole('tabpanel', {name: '会话配置'}));
      expect(settings.getByRole('button', {name: '选择或创建会话'})).toBeVisible();
      expect(sidebar.queryByRole('combobox', {name: '会话模型'})).not.toBeInTheDocument();
    } finally {
      vi.mocked(request).mockReset();
      vi.mocked(discoverChatOptions).mockResolvedValue({
        httpStatus: 200, body: {success: true, code: 'OK', desc: '', data: {modelOptions: []}},
      });
    }
  });

  it('在会话配置中创建并按原请求核对，之后可再次进入同一会话的消息列表', async () => {
    const {scope, articleId, updatedAt} = detail.article;
    const target = {scope, articleId};
    const conversation = {
      conversationId: 'new-article-chat', title: '自定义会话名称', version: 0, chatProfile: null,
      resources: [], state: 'ACTIVE', createdAt: updatedAt, updatedAt, publicChatCommands: true,
    };
    const link = {target, conversationId: conversation.conversationId, title: conversation.title, chatProfile: null};
    const emptyPage = {records: [], hasMore: false, nextCursor: null, total: 0};
    const ok = (data: unknown) => ({status: 200, data: {success: true, code: '200', desc: '', data}});
    const writes: Array<{ key: unknown; data: unknown }> = [];
    vi.mocked(locateWritingArticle).mockResolvedValue(detail);
    vi.mocked(request).mockImplementation(async (url: string, options?: {
      headers?: Record<string, string>;
      data?: unknown
    }) => {
      switch (url) {
        case '/arte/workspace/getWorkspace':
          return ok({scope, name: '写作空间', version: 1, state: 0, currentRole: 0});
        case '/arte/article/ai/conversations/window':
          return ok({pinned: emptyPage, normal: emptyPage, anchorConversationId: null, anchorFallback: false});
        case '/arte/article/ai/conversations/public-create':
          writes.push({key: options?.headers?.['Idempotency-Key'], data: options?.data});
          if (writes.length === 1) throw new Error('创建响应丢失');
          return ok(link);
        case '/arte/article/ai/conversations/origin':
          return ok({link});
        case '/arte/ai/conversation/getConversation':
          return ok(conversation);
        default:
          return {status: 404, data: {success: false, code: '404', desc: '夹具未提供此接口'}};
      }
    });
    vi.setSystemTime(new Date('2026-11-16T06:07:00Z'));
    try {
      render(articlePage(articleId, false, undefined, undefined, false, false, undefined, true));
      await screen.findByRole('textbox', {name: '文章标题'});
      const sidebar = within(screen.getByRole('complementary'));
      fireEvent.click(sidebar.getByRole('button', {name: 'AI'}));
      fireEvent.click(await sidebar.findByRole('tab', {name: '会话列表'}));
      const create = await sidebar.findByRole('button', {name: '为本文新建会话'});
      await waitFor(() => expect(create).toBeEnabled());
      fireEvent.click(create);
      const settingsTab = sidebar.getByRole('tab', {name: '会话配置'});
      expect(settingsTab).toHaveAttribute('aria-selected', 'true');
      expect(screen.queryByRole('dialog')).not.toBeInTheDocument();
      const name = sidebar.getByRole('textbox', {name: '会话名称'});
      expect(name).toHaveValue(`${detail.article.title}202611161407`);
      expect(writes).toHaveLength(0);
      fireEvent.change(name, {target: {value: conversation.title}});
      fireEvent.click(sidebar.getByRole('button', {name: '进入聊天'}));
      await sidebar.findByText('创建响应丢失');
      expect(name).toHaveAttribute('readonly');
      expect(name).toHaveValue(conversation.title);
      fireEvent.click(await sidebar.findByRole('button', {name: /核对原创建/}));
      const messagesTab = sidebar.getByRole('tab', {name: '消息列表'});
      await waitFor(() => expect(messagesTab).toHaveAttribute('aria-selected', 'true'));
      expect(writes).toEqual([writes[0], writes[0]]);
      expect(writes[0]).toEqual({
        key: expect.any(String),
        data: {target, title: conversation.title, settings: {assistant: null, tools: []}}
      });

      fireEvent.click(settingsTab);
      const settings = within(sidebar.getByRole('tabpanel', {name: '会话配置'}));
      expect(await settings.findByText(`会话：${conversation.title}`)).toBeVisible();
      const enter = sidebar.getByRole('button', {name: '查看侧栏消息'});
      const chat = sidebar.getByRole('button', {name: '在完整聊天中打开'});
      expect(enter).toHaveClass('ant-btn-primary');
      expect(enter.compareDocumentPosition(chat) & Node.DOCUMENT_POSITION_FOLLOWING).toBeTruthy();
      fireEvent.click(enter);
      expect(messagesTab).toHaveAttribute('aria-selected', 'true');
      const editor = (await screen.findByText('原来的正文')).closest('.tiptap') as HTMLElement & { editor: Editor };
      act(() => {
        editor.focus();
        editor.editor.commands.setTextSelection({from: 1, to: 6});
      });
      const [translate] = await screen.findAllByRole('button', {name: '快捷翻译'});
      fireEvent.mouseEnter(translate);
      fireEvent.click(await screen.findByText('翻译并替换选中内容', {selector: 'span'}));
      const hint = within(editor);
      expect(await hint.findByRole('alert')).toHaveTextContent('请先配置 AI');
      fireEvent.click(hint.getByRole('button', {name: '去配置'}));
      expect(hint.queryByText('请先配置 AI')).not.toBeInTheDocument();
      expect(sidebar.getByLabelText('文章写作模型和预算')).toHaveFocus();
      expect(sidebar.getByRole('tab', {name: '写作任务'})).toHaveAttribute('aria-selected', 'true');
      expect(writes).toHaveLength(2);
    } finally {
      vi.useRealTimers();
      vi.mocked(request).mockReset();
    }
  });

  it('只读文章没有可执行的编辑和保存入口', async () => {
    openArticle({editable: false});
    const title = await screen.findByRole('textbox', {name: '文章标题'});
    expect(title).toHaveAttribute('readonly');
    fireEvent.click(screen.getByRole('button', {name: '阅读模式'}));
    fireEvent.click(await screen.findByText('编辑模式'));
    expect(title).toHaveAttribute('readonly');
    expect(screen.queryByRole('button', {name: '保存文章内容'})).not.toBeInTheDocument();
    const content = await screen.findByText('原来的正文');
    expect(content.closest('.tiptap')).toHaveAttribute('contenteditable', 'false');
    expect(within(screen.getByRole('button', {name: '阅读模式'})).getByText('阅读模式')).toBeInTheDocument();
    expect(submitArticleWrite).not.toHaveBeenCalled();
  });

  it('在标签 Tab 按实际文章范围添加和清空标签，后续正文保存使用标签回执版本', async () => {
    const target = {articleId: 'doc', scope: detail.article.scope};
    let value = {articleId: 'doc', names: [] as string[], articleVersion: 5};
    vi.mocked(getTags).mockImplementation(async () => value);
    vi.mocked(organizationWrite).mockImplementation(async (path, body) => {
      if (path === 'tags/set') {
        value = {...value, names: (body as { names: string[] }).names, articleVersion: value.articleVersion + 1};
      }
      return {value} as never;
    });
    vi.mocked(submitArticleWrite).mockResolvedValue({
      operationId: 'saved', status: 1, delivery: 0, resultVersion: 8, acceptedAt: detail.article.updatedAt,
      completedAt: detail.article.updatedAt,
      value: {articleId: 'doc', articleVersion: 8, revisionNo: 4, contentDigest: 'digest', noChange: false},
    });
    openArticle({}, false, true);
    const panel = await openTags();
    const input = await panel.findByRole('combobox', {name: '编辑文章标签'});
    expect(getTags).toHaveBeenCalledWith(target, expect.any(AbortSignal));
    addTag(input, '架构设计');
    fireEvent.click(panel.getByRole('button', {name: '保存标签'}));
    await waitFor(() => expect(organizationWrite).toHaveBeenCalledWith('tags/set', {
      target, expectedVersion: 5, names: ['架构设计'],
    }, expect.any(String)));
    await waitFor(() => expect(getTags).toHaveBeenCalledTimes(2));
    expect(panel.getByText('架构设计')).toBeVisible();

    fireEvent.click(await panel.findByRole('button', {name: '移除标签 架构设计'}));
    fireEvent.click(panel.getByRole('button', {name: '保存标签'}));
    await waitFor(() => expect(organizationWrite).toHaveBeenCalledWith('tags/set', {
      target, expectedVersion: 6, names: [],
    }, expect.any(String)));
    await waitFor(() => expect(panel.queryByText('架构设计')).not.toBeInTheDocument());
    await waitFor(() => expect(panel.getByRole('combobox')).not.toHaveAttribute('disabled'));
    fireEvent.change(screen.getByRole('textbox', {name: '文章标题'}), {target: {value: '改过标题'}});
    fireEvent.click(screen.getByRole('button', {name: '保存文章内容'}));
    await waitFor(() => expect(submitArticleWrite).toHaveBeenCalledWith(expect.objectContaining({
      path: 'articles/save', body: expect.objectContaining({expectedVersion: 7}),
    })));
  });

  it('只读用户可查看标签，切换文章时不沿用前一篇的标签', async () => {
    const next = {...detail, editable: false, article: {...detail.article, articleId: 'next', title: '下一篇'}};
    vi.mocked(locateWritingArticle).mockResolvedValueOnce({...detail, editable: false}).mockResolvedValueOnce(next);
    vi.mocked(getTags).mockImplementation(async target => ({
      articleId: target.articleId, names: [target.articleId === 'doc' ? '原文标签' : '下一篇标签'], articleVersion: 5,
    }));
    const page = render(articlePage('doc', false, undefined, undefined, true));
    const panel = await openTags();
    expect(await panel.findByText('原文标签')).toBeVisible();
    expect(panel.queryByRole('combobox')).not.toBeInTheDocument();
    expect(panel.queryByRole('button', {name: '保存标签'})).not.toBeInTheDocument();
    page.rerender(articlePage('next', false, undefined, undefined, true));
    expect(await screen.findByText('下一篇标签')).toBeVisible();
    expect(screen.queryByText('原文标签')).not.toBeInTheDocument();
    expect(vi.mocked(organizationWrite).mock.calls.some(([path]) => path === 'tags/set')).toBe(false);
  });

  it('只读标签为空时图标与说明占用可用区域并居中', async () => {
    vi.mocked(getTags).mockResolvedValue({articleId: 'doc', names: [], articleVersion: 5});
    openArticle({editable: false}, false, true);
    const panel = await openTags();
    const empty = await panel.findByText('暂无标签');
    expect(empty.closest('.ant-empty')?.parentElement).toHaveClass('flex-1', 'items-center', 'justify-center');
    expect(panel.queryByRole('button', {name: '保存标签'})).not.toBeInTheDocument();
  });

  it('标签版本冲突时回读现有标签，只在用户重新编辑后提交', async () => {
    const target = {articleId: 'doc', scope: detail.article.scope};
    let value = {articleId: 'doc', names: ['已有标签'], articleVersion: 5};
    vi.mocked(getTags).mockImplementation(async () => value);
    const writes: object[] = [];
    vi.mocked(organizationWrite).mockImplementation(async (path, body) => {
      if (path !== 'tags/set') return {} as never;
      writes.push(body);
      if (writes.length === 1) {
        value = {...value, names: ['他人标签'], articleVersion: 6};
        throw new AiApiError(409, {code: 'VERSION_CONFLICT'});
      }
      value = {...value, names: (body as { names: string[] }).names, articleVersion: 7};
      return {value} as never;
    });
    vi.mocked(getWritingArticle).mockResolvedValue({...detail, article: {...detail.article, articleVersion: 7}});
    vi.mocked(submitArticleWrite).mockResolvedValue({
      operationId: 'saved-after-tag-conflict', status: 1, delivery: 0, resultVersion: 8,
      acceptedAt: detail.article.updatedAt, completedAt: detail.article.updatedAt,
      value: {articleId: 'doc', articleVersion: 8, revisionNo: 4, contentDigest: 'digest', noChange: false},
    });
    openArticle({}, false, true);
    const panel = await openTags();
    addTag(await panel.findByRole('combobox'), '我的标签');
    fireEvent.click(panel.getByRole('button', {name: '保存标签'}));
    expect(await panel.findByText('他人标签')).toBeVisible();
    expect(panel.getByText('标签或文章版本已变化。请核对最新标签后重新编辑。')).toBeVisible();
    expect(panel.getByRole('button', {name: '保存标签'})).toBeDisabled();
    expect(writes).toHaveLength(1);
    await panel.findByRole('button', {name: '移除标签 他人标签'});
    addTag(panel.getByRole('combobox'), '我的标签');
    await panel.findByRole('button', {name: '移除标签 我的标签'});
    fireEvent.click(panel.getByRole('button', {name: '保存标签'}));
    await waitFor(() => expect(writes[1]).toEqual({target, expectedVersion: 6, names: ['他人标签', '我的标签']}));
    await waitFor(() => expect(getWritingArticle).toHaveBeenCalledWith(target));
    expect(screen.queryByText(/正文版本需核对/)).not.toBeInTheDocument();
    fireEvent.change(screen.getByRole('textbox', {name: '文章标题'}), {target: {value: '并发标签保存后的标题'}});
    fireEvent.click(screen.getByRole('button', {name: '保存文章内容'}));
    await waitFor(() => expect(submitArticleWrite).toHaveBeenCalledWith(expect.objectContaining({
      path: 'articles/save', body: expect.objectContaining({expectedVersion: 7}),
    })));
  });

  it('即时更新公共标签，并保留正文修改供之后保存', async () => {
    sessionStorage.clear();
    let version = 5;
    const scope = detail.article.scope;
    const tag = {
      id: 'technical', name: '技术', version: 0, rank: 0, hasChildren: false,
      path: [], parentId: null, archivedAt: null, state: 'ACTIVE' as const
    };
    const target = {scope, resource: {type: 'article' as const, tenantId: scope.tenantId, resourceId: 'doc'}};
    let tags: typeof tag[] = [];
    vi.mocked(locateWritingArticle).mockResolvedValue(detail);
    vi.mocked(listTagChildren).mockResolvedValue({records: [tag], current: 1, size: 20, total: 1});
    vi.mocked(getTagNode).mockResolvedValue(tag);
    vi.mocked(getArticleTagBindings).mockImplementation(async () => ({target, tags, resourceVersion: version}));
    vi.mocked(submitArticleWrite).mockImplementation(async () => {
      version = 7;
      return {
        operationId: 'body', status: 1, delivery: 0, resultVersion: 7, acceptedAt: 'now', completedAt: 'now',
        value: {articleId: 'doc', articleVersion: 7, revisionNo: 4, contentDigest: 'digest', noChange: false}
      };
    });
    vi.mocked(setArticleTagBindings).mockImplementation(async () => {
      expect(version).toBe(5);
      version = 6;
      tags = [tag];
      return {
        operationId: 'tags', status: 1, delivery: 0, resultVersion: 6, acceptedAt: 'now', completedAt: 'now',
        value: {target, resourceVersion: 6, tags}
      };
    });
    const navigate = vi.fn();
    const navigation: ArticleNavigationRef = {current: null};
    render(articlePage('doc', false, vi.fn(), navigation, true, true));
    const panel = await openTags();
    const checkbox = await panel.findByRole('checkbox', {name: '技术'});
    fireEvent.change(screen.getByRole('textbox', {name: '文章标题'}), {target: {value: '保留正文改动'}});
    fireEvent.click(checkbox);
    await waitFor(() => expect(checkbox).toBeChecked());
    expect(submitArticleWrite).not.toHaveBeenCalled();
    await waitFor(() => expect(checkbox).toBeEnabled());
    act(() => navigation.current?.(navigate));
    expect(navigate).not.toHaveBeenCalled();
    fireEvent.click(await screen.findByRole('button', {name: '保存并离开'}));
    await waitFor(() => expect(navigate).toHaveBeenCalledOnce());
    expect(submitArticleWrite).toHaveBeenCalledWith(expect.objectContaining({
      path: 'articles/save', body: expect.objectContaining({expectedVersion: 6, title: '保留正文改动'}),
    }));
    expect(setArticleTagBindings).toHaveBeenCalledWith(scope, 'doc', ['technical'], 5, expect.any(String));
  });

  it('切换文章时按目标文章权限从编辑降到修订，再降到阅读', async () => {
    vi.mocked(locateWritingArticle)
      .mockResolvedValueOnce({...detail, commentable: true})
      .mockResolvedValueOnce({
        ...detail,
        article: {...detail.article, articleId: 'comment'},
        editable: false,
        commentable: true
      })
      .mockResolvedValueOnce({...detail, article: {...detail.article, articleId: 'read'}, editable: false});

    const page = render(articlePage('doc', true));
    expect(await screen.findByRole('button', {name: '编辑模式'})).toBeInTheDocument();
    page.rerender(articlePage('comment', true));
    expect(await screen.findByRole('button', {name: '修订模式'})).toBeInTheDocument();
    expect(screen.getByRole('textbox', {name: '文章标题'})).toHaveAttribute('readonly');
    page.rerender(articlePage('read', true));
    expect(await screen.findByRole('button', {name: '阅读模式'})).toBeInTheDocument();
    expect(screen.queryByRole('button', {name: '添加批注'})).not.toBeInTheDocument();
  });

  it('底部栏沿用编辑器字符计数，关闭后通过快捷菜单恢复', async () => {
    openArticle({
      document: {
        ...detail.document, canonicalJson: JSON.stringify({
          type: 'doc', content: [
            {type: 'paragraph', attrs: {nodeId: 'p1'}, content: [{type: 'text', text: '甲 🙂乙'}]},
          ]
        })
      }
    });
    expect(await screen.findByText(/字数：5\/200000/)).toBeInTheDocument();
    fireEvent.click(screen.getByRole('img', {name: 'close'}));
    expect(screen.queryByText(/字数：/)).not.toBeInTheDocument();
    expect(screen.queryByRole('button', {name: '文章信息'})).not.toBeInTheDocument();

    fireEvent.mouseEnter(screen.getByRole('button', {name: '文章快捷操作'}));
    fireEvent.click(screen.getByRole('menuitem', {name: '文章元数据'}));
    expect(screen.getByText(/字数：5\/200000/)).toBeInTheDocument();

    fireEvent.click(screen.getByRole('button', {name: '转换为 Markdown 纯文本'}));
    fireEvent.change(screen.getByRole('textbox', {name: 'Markdown 正文'}), {target: {value: '甲 乙'}});
    fireEvent.click(screen.getByRole('button', {name: '应用 Markdown'}));
    expect(await screen.findByText(/字数：3\/200000/)).toBeInTheDocument();
  });

  it('将滚动条显示偏好应用到正文容器并在重开文章后恢复', async () => {
    const preference = 'edit-showArticleScrollbar';
    const previous = localStorage.getItem(preference);
    try {
      localStorage.removeItem(preference);
      openArticle();
      const body = await screen.findByText('原来的正文');
      const richContent = body.closest('.tiptap-editor-content');
      const markdown = screen.getByLabelText('Markdown 正文');
      expect(richContent).toHaveClass('tiny-scrollbar');
      expect(markdown).toHaveClass('tiny-scrollbar');

      fireEvent.mouseEnter(screen.getByRole('button', {name: '文章快捷操作'}));
      fireEvent.click(screen.getByRole('menuitemcheckbox', {name: '内容滚动条', checked: true}));
      expect(richContent).not.toHaveClass('tiny-scrollbar');
      expect(markdown).not.toHaveClass('tiny-scrollbar');
      expect(localStorage.getItem(preference)).toBe('false');

      cleanup();
      openArticle();
      expect((await screen.findByText('原来的正文')).closest('.tiptap-editor-content'))
        .not.toHaveClass('tiny-scrollbar');
      expect(screen.getByLabelText('Markdown 正文')).not.toHaveClass('tiny-scrollbar');
    } finally {
      if (previous === null) localStorage.removeItem(preference);
      else localStorage.setItem(preference, previous);
    }
  });

  it('悬浮时以统一样式提示封面和保存，并直接展开宽度和粘贴选项', async () => {
    openArticle({exportable: true});
    await screen.findByRole('button', {name: '编辑模式'});

    const cover = screen.getByRole('button', {name: '设置封面'});
    expect(cover).not.toHaveAttribute('title');
    fireEvent.mouseEnter(cover);
    expect(await screen.findByRole('tooltip')).toHaveTextContent('设置封面');
    fireEvent.mouseLeave(cover);

    const save = screen.getByRole('button', {name: '保存文章内容'});
    expect(save).not.toHaveAttribute('title');
    fireEvent.mouseEnter(save);
    await waitFor(() => expect(screen.getAllByRole('tooltip').some(tip => tip.textContent === '保存文章内容')).toBe(true));
    fireEvent.mouseLeave(save);

    const width = screen.getByRole('button', {name: '调整页宽'});
    fireEvent.mouseEnter(width);
    expect(await screen.findByRole('slider', {name: '调整页宽'})).toBeInTheDocument();
    fireEvent.mouseLeave(width);

    const paste = screen.getByRole('button', {name: '文本粘贴格式'});
    fireEvent.mouseEnter(paste);
    const font = await screen.findByRole('checkbox', {name: '包含字体'});
    const wasChecked = (font as HTMLInputElement).checked;
    fireEvent.click(font);
    expect((font as HTMLInputElement).checked).toBe(!wasChecked);
    fireEvent.click(font);
    fireEvent.mouseLeave(paste);

    const view = screen.getByRole('button', {name: '左右屏切换'});
    fireEvent.mouseEnter(view);
    expect(await screen.findByText('左右同显')).toBeInTheDocument();
    fireEvent.mouseLeave(view);

    const exportButton = screen.getByRole('button', {name: '导出'});
    fireEvent.mouseEnter(exportButton);
    expect(await screen.findByText('PDF')).toBeInTheDocument();
    fireEvent.mouseLeave(exportButton);

    const mode = screen.getByRole('button', {name: '编辑模式'});
    fireEvent.mouseEnter(mode);
    expect(await screen.findByText('阅读模式')).toBeInTheDocument();
    expect(screen.queryAllByRole('tooltip').some(tip => ['左右屏切换', '背景颜色', '导出', '编辑模式'].includes(tip.textContent ?? ''))).toBe(false);
  });

  it('点击 PDF 直接使用文章名和后缀打开打印预览', async () => {
    const exportable = {...detail, exportable: true};
    vi.mocked(getWritingArticle).mockResolvedValue(exportable);
    openArticle(exportable);
    const printed = vi.fn();
    vi.stubGlobal('print', () => {
      printed(document.title);
      window.dispatchEvent(new Event('afterprint'));
    });
    try {
      fireEvent.mouseEnter(await screen.findByRole('button', {name: '导出'}));
      fireEvent.click(await screen.findByText('PDF'));
      await waitFor(() => expect(printed).toHaveBeenCalledWith(`${detail.article.title}.pdf`));
      expect(screen.queryByRole('textbox', {name: '文件名'})).not.toBeInTheDocument();
    } finally {
      vi.unstubAllGlobals();
    }
  });

  it('在 2000 和满宽之间切换，并恢复已保存的页宽', async () => {
    const preference = 'richText-editor-width';
    const previous = localStorage.getItem(preference);
    try {
      localStorage.setItem(preference, '2000');
      openArticle();
      const body = await screen.findByText('原来的正文');
      const paper = body.closest('.tiptap-editor-content')?.parentElement?.parentElement;
      expect(paper).toHaveStyle({width: '2000px'});
      fireEvent.mouseEnter(screen.getByRole('button', {name: '调整页宽'}));
      const slider = await screen.findByRole('slider', {name: '调整页宽'});
      expect(slider.closest('.ant-popover-container')).toHaveStyle({width: '350px', height: '100px'});
      fireEvent.click(await screen.findByText('full'));
      expect(paper).toHaveStyle({width: '100%'});
      expect(localStorage.getItem(preference)).toBe('0');
      fireEvent.keyDown(slider, {key: 'ArrowLeft'});
      expect(paper).toHaveStyle({width: '2000px'});
      fireEvent.keyDown(slider, {key: 'ArrowRight'});
      expect(paper).toHaveStyle({width: '100%'});

      cleanup();
      openArticle();
      const restored = await screen.findByText('原来的正文');
      expect(restored.closest('.tiptap-editor-content')?.parentElement?.parentElement).toHaveStyle({width: '100%'});
    } finally {
      if (previous === null) localStorage.removeItem(preference);
      else localStorage.setItem(preference, previous);
    }
  });

  it('批注模式允许打开批注，但标题和正文保持只读', async () => {
    openArticle({editable: false, commentable: true}, true);
    expect(await screen.findByRole('button', {name: '修订模式'})).toBeInTheDocument();
    const comment = await screen.findByRole('button', {name: '添加批注'});
    fireEvent.click(comment);
    const sidebar = within(screen.getByRole('complementary'));
    expect(await sidebar.findByRole('region', {name: '文章批注'})).toBeVisible();
    expect(sidebar.getByRole('button', {name: '批注'})).toHaveAttribute('aria-pressed', 'true');
    expect(screen.getByRole('textbox', {name: '文章标题'})).toHaveAttribute('readonly');
    expect((await screen.findByText('原来的正文')).closest('.tiptap')).toHaveAttribute('contenteditable', 'false');
    expect(submitArticleWrite).not.toHaveBeenCalled();
  });

  it('从收起的侧栏创建选区批注，并从正文高亮打开同一线程', async () => {
    let items: Discussion[] = [];
    vi.mocked(articlePost).mockImplementation(async (_path, body) => {
      const {threadId} = body as { threadId?: string };
      return items.filter(item => item.thread.id === threadId) as never;
    });
    vi.mocked(collaborationWrite).mockImplementation(async (_path, fields) => {
      const {anchor, body} = fields as { anchor: Anchor; body: string };
      items = [{
        checkedRevisionNo: detail.article.revisionNo,
        thread: {id: 'thread', anchor, creator: 'owner', state: 'OPEN', version: 0, anchorNeedsConfirmation: false},
        comments: [{id: 'first', author: 'owner', body, state: 'ACTIVE', version: 0}],
      }];
      return {value: {id: 'thread'}} as never;
    });
    openArticle({editable: false, commentable: true}, true);
    const content = await screen.findByText('原来的正文');
    const dom = content.closest('.tiptap') as HTMLElement & { editor: Editor };
    const sidebar = screen.getByRole('complementary');
    const splitter = sidebar.parentElement!.parentElement!;
    Object.defineProperty(splitter, 'offsetWidth', {value: 1000});
    const boxSize = [{inlineSize: 1000, blockSize: 0}];
    await act(async () => notifySplitterResize([{
      target: splitter, contentRect: new DOMRect(0, 0, 1000, 0), borderBoxSize: boxSize, contentBoxSize: boxSize,
      devicePixelContentBoxSize: boxSize,
    }]));
    fireEvent.click(screen.getByRole('button', {name: 'Toggle end panel'}));
    expect(screen.queryByRole('complementary')).toBeNull();
    act(() => {
      dom.editor.commands.setTextSelection({from: 1, to: 3});
    });
    fireEvent.click(screen.getByRole('button', {name: '添加批注'}));
    const panel = within(await screen.findByRole('region', {name: '文章批注'}));
    const composer = await panel.findByRole('textbox', {name: '添加选区批注'});
    expect(composer).toHaveFocus();
    expect(panel.getByText('原来')).toBeVisible();
    fireEvent.change(composer, {target: {value: '请补充上下文'}});
    fireEvent.click(panel.getByRole('button', {name: /^提\s*交$/}));
    expect(await panel.findByText('请补充上下文', {selector: 'p'})).toBeVisible();
    expect(collaborationWrite).toHaveBeenCalledWith('comments/createThread', {
      target: {scope: detail.article.scope, articleId: 'doc'}, body: '请补充上下文', anchor: {
        revisionNo: 3, nodeId: 'p1', start: 0, end: 2,
        selectedTextDigest: await digest(new TextEncoder().encode('原来').buffer),
      },
    }, expect.any(String));
    expect(articlePost).toHaveBeenCalledWith('comments/listThreads', {
      target: {scope: detail.article.scope, articleId: 'doc'}, threadId: 'thread',
    }, expect.any(AbortSignal));
    expect(submitArticleWrite).not.toHaveBeenCalled();

    fireEvent.click(within(sidebar).getByRole('button', {name: '章节'}));
    act(() => {
      dom.editor.commands.setTextSelection(1);
    });
    const highlight = dom.querySelector('[data-comment-thread="thread"]')!;
    expect(highlight).toHaveTextContent('原来');
    fireEvent.click(highlight);
    expect(await panel.findByRole('button', {name: '收起线程'})).toBeVisible();
    fireEvent.click(panel.getByRole('button', {name: '删除评论'}));
    const confirmation = await screen.findByRole('dialog', {name: /删除这条评论/});
    vi.mocked(collaborationWrite).mockImplementationOnce(async () => {
      items = [];
      return {value: {id: 'first'}} as never;
    });
    fireEvent.keyDown(confirmation, {key: 'Enter', ctrlKey: true});
    await waitFor(() => expect(collaborationWrite).toHaveBeenCalledWith('comments/delete',
      expect.objectContaining({threadId: 'thread', commentId: 'first'}), expect.any(String)));
  });

  it.each([false, true])('跨段批注共用一个线程，并保留仍有效的高亮（部分失效=%s）', async partial => {
    let items: Discussion[] = [];
    vi.mocked(articlePost).mockImplementation(async path => path === 'comments/listThreads' ? items as never : [] as never);
    vi.mocked(collaborationWrite).mockImplementation(async (_path, fields) => {
      const {anchor, body} = fields as { anchor: Anchor; body: string };
      items = [{
        checkedRevisionNo: 4, validSegments: partial ? [0, 2] : [0, 1, 2],
        thread: {id: 'multi', anchor, creator: 'owner', state: 'OPEN', version: 0, anchorNeedsConfirmation: partial},
        comments: [{id: 'first', author: 'owner', body, state: 'ACTIVE', version: 0}],
      }];
      return {value: {id: 'multi'}} as never;
    });
    vi.mocked(submitArticleWrite).mockResolvedValue(versionWriteReceipt({
      articleId: 'doc', articleVersion: 6, revisionNo: 4, contentDigest: 'digest', noChange: false,
    }));
    const doc = JSON.parse(detail.document.canonicalJson);
    doc.content.push(...['中间整段', '结尾段落'].map((text, index) => ({
      type: 'paragraph', attrs: {nodeId: `p${index + 2}`}, content: [{type: 'text', text}],
    })));
    openArticle({commentable: true, document: {...detail.document, canonicalJson: JSON.stringify(doc)}}, true);
    const area = (await screen.findByText('原来的正文')).closest('.tiptap') as HTMLElement & { editor: Editor };
    const editor = area.editor;
    act(() => {
      editor.commands.insertContentAt(1, '新增');
      const from = 2;
      const third = editor.state.doc.child(0).nodeSize + editor.state.doc.child(1).nodeSize;
      editor.commands.setTextSelection({from, to: third + 3});
    });
    fireEvent.click(screen.getByRole('button', {name: '添加批注'}));
    const panel = within(await screen.findByRole('region', {name: '文章批注'}));
    const composer = await panel.findByRole('textbox', {name: '添加选区批注'});
    expect(submitArticleWrite).toHaveBeenCalledWith(expect.objectContaining({path: 'articles/save'}));
    fireEvent.change(composer, {target: {value: '同一条批注'}});
    fireEvent.click(panel.getByRole('button', {name: /^提\s*交$/}));
    expect(await panel.findByText('同一条批注', {selector: 'p'})).toBeVisible();
    expect(collaborationWrite).toHaveBeenCalledWith('comments/createThread', expect.objectContaining({
      anchor: expect.objectContaining({
        revisionNo: 4, nodeId: 'p1', start: 1,
        additionalSegments: [expect.objectContaining({nodeId: 'p2', start: 0, end: 4}),
          expect.objectContaining({nodeId: 'p3', start: 0, end: 2})],
      })
    }), expect.any(String));
    const highlighted = [...area.querySelectorAll('[data-comment-thread="multi"]')];
    expect(highlighted.map(node => node.textContent)).toEqual(partial ? ['增原来的正文', '结尾'] : ['增原来的正文', '中间整段', '结尾']);
    if (partial) expect(panel.getByText('1 处锚点需确认')).toBeInTheDocument();
    act(() => {
      editor.commands.setTextSelection(1);
    });
    for (const node of highlighted) {
      fireEvent.click(node);
      expect(panel.getByRole('button', {name: '收起线程'})).toBeVisible();
    }
  });

  it('跨段选区保存失败时保留已输入的批注，正文保存前禁止提交', async () => {
    const doc = JSON.parse(detail.document.canonicalJson);
    doc.content.push({type: 'paragraph', attrs: {nodeId: 'p2'}, content: [{type: 'text', text: '第二段'}]});
    openArticle({commentable: true, document: {...detail.document, canonicalJson: JSON.stringify(doc)}}, true);
    const area = (await screen.findByText('原来的正文')).closest('.tiptap') as HTMLElement & { editor: Editor };
    const editor = area.editor;
    act(() => {
      editor.commands.setTextSelection({from: 2, to: editor.state.doc.child(0).nodeSize + 2});
    });
    fireEvent.click(screen.getByRole('button', {name: '添加批注'}));
    const panel = within(await screen.findByRole('region', {name: '文章批注'}));
    const composer = await panel.findByRole('textbox', {name: '添加选区批注'});
    fireEvent.change(composer, {target: {value: '保留这段批注意见'}});

    vi.mocked(submitArticleWrite).mockRejectedValue(new Error('本次保存失败'));
    let selection: { from: number; to: number };
    act(() => {
      editor.commands.insertContentAt(1, '新增');
      selection = {from: 2, to: editor.state.doc.child(0).nodeSize + 2};
      editor.commands.setTextSelection(selection);
    });
    fireEvent.click(screen.getByRole('button', {name: '添加批注'}));
    await screen.findByText('正文尚未保存，请保留选中文字后重试。');
    expect(composer).toHaveValue('保留这段批注意见');
    expect(editor.state.selection).toMatchObject(selection!);
    expect(panel.getByRole('button', {name: /^提\s*交$/})).toBeDisabled();
    expect(collaborationWrite).not.toHaveBeenCalled();
  });

  it('允许只读用户筛选和查看线程，并禁止定位旧校验结果', async () => {
    const anchor = {revisionNo: 2, nodeId: 'p1', start: 0, end: 2, selectedTextDigest: 'digest'};
    const thread = {id: 'open', creator: 'owner', state: 'OPEN', version: 0, anchorNeedsConfirmation: false, anchor};
    vi.mocked(articlePost).mockResolvedValue([
      {checkedRevisionNo: 4, thread, comments: [{id: 'first', author: 'owner', body: '未解决的评论'}]},
      {
        checkedRevisionNo: 3, thread: {...thread, id: 'resolved', state: 'RESOLVED', anchorNeedsConfirmation: true},
        comments: [{id: 'second', author: 'owner', body: '已解决的评论'}]
      },
    ]);
    openArticle({editable: false}, true);
    const sidebar = within(await screen.findByRole('complementary'));
    fireEvent.click(sidebar.getByRole('button', {name: '批注'}));
    const panel = within(await sidebar.findByRole('region', {name: '文章批注'}));
    expect(await panel.findByText('未解决的评论')).toBeVisible();
    fireEvent.click(panel.getByRole('button', {name: '查看线程'}));
    expect(panel.queryByRole('button', {name: '定位选区'})).not.toBeInTheDocument();
    expect(panel.queryByRole('button', {name: '回复'})).not.toBeInTheDocument();
    expect(panel.queryByRole('button', {name: /删除|编辑|解决/})).not.toBeInTheDocument();
    fireEvent.click(panel.getByText('已解决', {exact: true}));
    expect(panel.getByText('已解决的评论')).toBeVisible();
    expect(panel.getByText('锚点需确认')).toBeVisible();
    expect(collaborationWrite).not.toHaveBeenCalled();
  });

  it('批注筛选结果为空时在列表区居中，切换到有内容时恢复列表', async () => {
    const anchor = {revisionNo: 4, nodeId: 'p1', start: 0, end: 2, selectedTextDigest: 'digest'};
    vi.mocked(articlePost).mockResolvedValue([{
      checkedRevisionNo: 4,
      thread: {id: 'resolved', creator: 'owner', state: 'RESOLVED', version: 0, anchorNeedsConfirmation: false, anchor},
      comments: [{id: 'comment', author: 'owner', body: '已解决批注正文'}],
    }]);
    openArticle({editable: false}, true);
    const sidebar = within(await screen.findByRole('complementary'));
    fireEvent.click(sidebar.getByRole('button', {name: '批注'}));
    const panel = within(await sidebar.findByRole('region', {name: '文章批注'}));
    const empty = await panel.findByText('暂无未解决的批注');
    const center = empty.closest('.ant-empty')?.parentElement;
    expect(center).toHaveClass('flex-1', 'items-center', 'justify-center');
    expect(center).not.toContainElement(panel.getByText('已解决', {exact: true}));
    fireEvent.click(panel.getByText('已解决', {exact: true}));
    expect(await panel.findByText('已解决批注正文')).toBeVisible();
    expect(panel.queryByText('暂无未解决的批注')).not.toBeInTheDocument();
  });

  it('当前页没有匹配批注时保留继续加载入口的原布局', async () => {
    const anchor = {revisionNo: 4, nodeId: 'p1', start: 0, end: 2, selectedTextDigest: 'digest'};
    vi.mocked(articlePost).mockResolvedValue(Array.from({length: 20}, (_, index) => ({
      checkedRevisionNo: 4,
      thread: {
        id: `resolved-${index}`,
        creator: 'owner',
        state: 'RESOLVED',
        version: 0,
        anchorNeedsConfirmation: false,
        anchor
      },
      comments: [],
    })));
    openArticle({editable: false}, true);
    const sidebar = within(await screen.findByRole('complementary'));
    fireEvent.click(sidebar.getByRole('button', {name: '批注'}));
    const panel = within(await sidebar.findByRole('region', {name: '文章批注'}));
    const empty = await panel.findByText('已加载的批注中没有此状态的线程');
    expect(empty.closest('.ant-empty')?.parentElement).toHaveClass('contents');
    expect(panel.getByRole('button', {name: '更多批注'})).toBeVisible();
  });

  it('切换目录文章前确认未保存的修改', async () => {
    vi.mocked(locateWritingArticle).mockResolvedValue(detail);
    const navigation: ArticleNavigationRef = {current: null};
    render(articlePage('doc', false, vi.fn(), navigation));
    const title = await screen.findByRole('textbox', {name: '文章标题'});
    fireEvent.change(title, {target: {value: '修改后尚未保存'}});
    const openNext = vi.fn();
    act(() => navigation.current?.(openNext));
    const dialog = await screen.findByRole('dialog');
    expect(dialog).toHaveTextContent('切换文章');
    expect(openNext).not.toHaveBeenCalled();
    fireEvent.click(within(dialog).getByRole('button', {name: '保留本地修改并离开'}));
    expect(openNext).toHaveBeenCalledOnce();
  });

  it('复用章节树并定位同名标题，其他辅助栏 Tab 保持空页', async () => {
    openArticle({
      document: {
        ...detail.document, canonicalJson: JSON.stringify({
          type: 'doc', content: [
            {type: 'heading', attrs: {nodeId: 'parent', level: 1}, content: [{type: 'text', text: '同名标题'}]},
            {type: 'heading', attrs: {nodeId: 'child', level: 2}, content: [{type: 'text', text: '同名标题'}]},
          ],
        }),
      },
    });
    const sidebar = within(await screen.findByRole('complementary'));
    expect(sidebar.getByRole('button', {name: '章节'})).toHaveAttribute('aria-pressed', 'true');
    await waitFor(() => expect(sidebar.getAllByText('同名标题')).toHaveLength(2));
    const parentRow = sidebar.getByText('同名标题', {selector: '[data-toc-id="parent"] span.toc-item-label'});
    const childRow = sidebar.getByText('同名标题', {selector: '[data-toc-id="child"] span.toc-item-label'});
    expect(childRow.closest('[data-toc-id]')).toHaveStyle({paddingLeft: '20px'});

    const headings = screen.getAllByRole('heading', {name: '同名标题'});
    const firstScroll = vi.spyOn(headings[0], 'scrollIntoView');
    const secondScroll = vi.spyOn(headings[1], 'scrollIntoView');
    const previousUrl = window.location.href;
    try {
      fireEvent.click(childRow);
      expect(secondScroll).toHaveBeenCalledWith({behavior: 'smooth', block: 'start'});
      expect(firstScroll).not.toHaveBeenCalled();
      expect(window.location.hash).toBe('#child');

      fireEvent.mouseEnter(screen.getByRole('button', {name: '左右屏切换'}));
      fireEvent.click(await screen.findByText('纯文本显示'));
      const source = screen.getByRole('textbox', {name: 'Markdown 正文'});
      const unsavedMarkdown = `${(source as HTMLTextAreaElement).value}\n\n待应用内容`;
      fireEvent.change(source, {target: {value: unsavedMarkdown}});
      fireEvent.click(parentRow);
      expect(firstScroll).toHaveBeenCalledWith({behavior: 'smooth', block: 'start'});
      expect(source).toHaveValue(unsavedMarkdown);
      expect(headings[0]).toBeVisible();

      const aiTab = sidebar.getByRole('button', {name: 'AI'});
      const propertiesTab = sidebar.getByRole('button', {name: '属性'});
      expect(aiTab).toBeEnabled();
      expect(propertiesTab.nextElementSibling).toBe(aiTab);
      for (const name of ['目录', '属性', '批注', '标签', '版本']) {
        const tab = sidebar.getByRole('button', {name});
        fireEvent.click(tab);
        expect(tab).toHaveAttribute('aria-pressed', 'true');
        expect(sidebar.getByText('章节列表')).not.toBeVisible();
      }
      fireEvent.click(sidebar.getByRole('button', {name: '章节'}));
      expect(parentRow).toBeVisible();
      expect(screen.getAllByRole('heading', {name: '同名标题'})).toHaveLength(2);
    } finally {
      window.history.replaceState(window.history.state, '', previousUrl);
    }
  });

  it('拖动辅助栏分隔线并恢复收起前的宽度和选中页', async () => {
    openArticle();
    const sidebar = await screen.findByRole('complementary');
    const panel = sidebar.parentElement!;
    const splitter = panel.parentElement!;
    Object.defineProperty(splitter, 'offsetWidth', {value: 1000});
    const boxSize = [{inlineSize: 1000, blockSize: 0}];
    await act(async () => notifySplitterResize([{
      target: splitter,
      contentRect: new DOMRect(0, 0, 1000, 0),
      borderBoxSize: boxSize,
      contentBoxSize: boxSize,
      devicePixelContentBoxSize: boxSize,
    }]));
    expect(panel).toHaveStyle({flexBasis: '200px'});

    const dragger = panel.previousElementSibling!.querySelector('[role="separator"]')!;
    const down = new MouseEvent('mousedown', {clientX: 800, bubbles: true});
    const move = new MouseEvent('mousemove', {clientX: 650});
    Object.defineProperty(down, 'pageX', {value: 800});
    Object.defineProperty(move, 'pageX', {value: 650});
    fireEvent(dragger, down);
    fireEvent(window, move);
    fireEvent.mouseUp(window);
    expect(Number.parseFloat(panel.style.flexBasis)).toBeCloseTo(350);

    fireEvent.click(within(sidebar).getByRole('button', {name: '目录'}));
    fireEvent.click(screen.getByRole('button', {name: 'Toggle end panel'}));
    expect(panel).toHaveStyle({flexBasis: '0px'});
    expect(screen.queryByRole('complementary')).toBeNull();
    expect(screen.getByText('原来的正文')).toBeVisible();

    fireEvent.click(screen.getByRole('button', {name: 'Toggle start panel'}));
    expect(Number.parseFloat(panel.style.flexBasis)).toBeCloseTo(350);
    expect(within(screen.getByRole('complementary')).getByRole('button', {name: '目录'}))
      .toHaveAttribute('aria-pressed', 'true');
  });

  it('在新版正文中挂载原画布编辑入口', async () => {
    openArticle({
      document: {
        ...detail.document, canonicalJson: JSON.stringify({
          type: 'doc', content: [
            {type: 'canvasBlock', attrs: {nodeId: 'canvas-1', canvasType: 'mindmap', title: '思维导图示例'}},
          ]
        })
      }
    });
    await screen.findByText('思维导图示例');
    fireEvent.click(screen.getByRole('button', {name: '编辑模式'}));
    fireEvent.click(await screen.findByText('阅读模式'));
    expect(screen.queryByRole('button', {name: '编辑'})).not.toBeInTheDocument();
    fireEvent.click(screen.getByRole('button', {name: '阅读模式'}));
    fireEvent.click(await screen.findByText('编辑模式'));
    expect(await screen.findByRole('button', {name: '编辑'})).toBeEnabled();
  });
});
