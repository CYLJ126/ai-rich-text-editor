import {_rs as notifySplitterResize} from '@rc-component/resize-observer/lib/utils/observerUtil';
import {act, cleanup, fireEvent, render, screen, waitFor, within} from '@testing-library/react';
import type {Editor} from '@tiptap/core';
import {afterEach, describe, expect, it, vi} from 'vitest';
import ArticleWritingPage from '@/pages/Writing/BasicWriting/ArticleWritingPage';
import {type ChatModelOption, discoverChatOptions} from '@/services/arte-ai';
import {AiApiError} from '@/services/arte-ai/request';
import {ARTICLE_SCHEMA} from '@/services/arte-article/contract';
import {type Anchor, collaborationWrite, digest, type Discussion} from '@/services/arte-article/collaboration';
import {
  getArticleTagBindings,
  getTagNode,
  listTagChildren,
  setArticleTagBindings
} from '@/services/platform/resourceTags';
import {getTags, organizationWrite} from '@/services/arte-article/organization';
import {
  type ArticleDetail,
  articlePost,
  getWritingArticle,
  locateWritingArticle,
  submitArticleWrite
} from '@/services/arte-article/writing';
import {LayoutMenuContextProvider} from '@/contexts/LayoutMenuContext';
import {type ArticleNavigationRef, ArticleSidebarLayout} from './ArticleSidebarLayout';

vi.mock('@umijs/max', () => ({request: vi.fn(), history: {listen: vi.fn()}, useModel: () => ({})}));
vi.mock('@/services/arte-ai', async original => ({
  ...await original<typeof import('@/services/arte-ai')>(),
  discoverChatOptions: vi.fn(async () => ({body: {data: {modelOptions: []}}})),
}));
vi.mock('@/services/arte-article/writing', async importOriginal => ({
  ...await importOriginal<typeof import('@/services/arte-article/writing')>(),
  articlePost: vi.fn(async () => []),
  getWritingArticle: vi.fn(),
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
vi.mock('@/services/arte-article/collaboration', async importOriginal => ({
  ...await importOriginal<typeof import('@/services/arte-article/collaboration')>(),
  collaborationWrite: vi.fn(),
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

function articlePage(articleId: string, collaboration: boolean, setParams = vi.fn(), navigation?: ArticleNavigationRef,
                     organization = false, publicTags = false) {
  return <LayoutMenuContextProvider>
    <ArticleSidebarLayout viewingArticle navigation={navigation}>
      <ArticleWritingPage subjectId="owner" loginName="current-login" chatUserId="owner" organization={organization}
                          publicTags={publicTags}
                          collaboration={collaboration}
                          governance aiWriting automation keywordSearch={false} esProjection={false}
                          router={{
                            params: new URLSearchParams({articleId, workspaceId: 'from-list'}),
                            hash: '',
                            setParams
                          }}/>
    </ArticleSidebarLayout>
  </LayoutMenuContextProvider>;
}

function openArticle(overrides: Partial<ArticleDetail> = {}, collaboration = false, organization = false) {
  vi.mocked(locateWritingArticle).mockResolvedValue({...detail, ...overrides});
  const setParams = vi.fn();
  render(articlePage('doc', collaboration, setParams, undefined, organization));
  return setParams;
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
  afterEach(() => {
    cleanup();
    vi.clearAllMocks();
    vi.mocked(articlePost).mockResolvedValue([]);
    vi.mocked(organizationWrite).mockReset().mockResolvedValue({} as never);
    vi.mocked(getTags).mockReset();
    vi.mocked(getWritingArticle).mockReset();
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

  it('属性将未准备预算的所选模型带入摘要任务，AI 页签仍禁用', async () => {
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
      expect(sidebar.getByRole('button', {name: 'AI'})).toBeDisabled();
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
      const host = body.closest('[data-show-scrollbar]');
      expect(body.closest('.tiptap-editor-content')).toBeInTheDocument();
      expect(host).toHaveAttribute('data-show-scrollbar', 'true');

      fireEvent.mouseEnter(screen.getByRole('button', {name: '文章快捷操作'}));
      fireEvent.click(screen.getByRole('menuitemcheckbox', {name: '内容滚动条', checked: true}));
      expect(host).toHaveAttribute('data-show-scrollbar', 'false');
      expect(localStorage.getItem(preference)).toBe('false');

      cleanup();
      openArticle();
      expect((await screen.findByText('原来的正文')).closest('[data-show-scrollbar]'))
        .toHaveAttribute('data-show-scrollbar', 'false');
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
      expect(aiTab).toBeDisabled();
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
