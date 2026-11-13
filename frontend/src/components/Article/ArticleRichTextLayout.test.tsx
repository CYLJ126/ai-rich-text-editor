import {_rs as notifySplitterResize} from '@rc-component/resize-observer/lib/utils/observerUtil';
import {act, cleanup, fireEvent, render, screen, waitFor, within} from '@testing-library/react';
import {afterEach, describe, expect, it, vi} from 'vitest';
import ArticleWritingPage from '@/pages/Writing/BasicWriting/ArticleWritingPage';
import {ARTICLE_SCHEMA} from '@/services/arte-article/contract';
import {type ArticleDetail, locateWritingArticle, submitArticleWrite} from '@/services/arte-article/writing';
import {LayoutMenuContextProvider} from '@/contexts/LayoutMenuContext';
import {type ArticleNavigationRef, ArticleSidebarLayout} from './ArticleSidebarLayout';

vi.mock('@umijs/max', () => ({request: vi.fn(), history: {listen: vi.fn()}, useModel: () => ({})}));
vi.mock('@/services/arte-article/writing', async importOriginal => ({
  ...await importOriginal<typeof import('@/services/arte-article/writing')>(),
  locateWritingArticle: vi.fn(),
  submitArticleWrite: vi.fn(),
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

function articlePage(articleId: string, collaboration: boolean, setParams = vi.fn(), navigation?: ArticleNavigationRef) {
  return <LayoutMenuContextProvider>
    <ArticleSidebarLayout viewingArticle navigation={navigation}>
      <ArticleWritingPage subjectId="owner" loginName="current-login" chatUserId="owner" organization={false}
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

function openArticle(overrides: Partial<ArticleDetail> = {}, collaboration = false) {
  vi.mocked(locateWritingArticle).mockResolvedValue({...detail, ...overrides});
  const setParams = vi.fn();
  render(articlePage('doc', collaboration, setParams));
  return setParams;
}

describe('原版文章内容页', () => {
  afterEach(() => {
    cleanup();
    vi.clearAllMocks();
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
    expect(await screen.findByText('文章批注')).toBeInTheDocument();
    expect(screen.getByRole('textbox', {name: '文章标题'})).toHaveAttribute('readonly');
    expect((await screen.findByText('原来的正文')).closest('.tiptap')).toHaveAttribute('contenteditable', 'false');
    expect(submitArticleWrite).not.toHaveBeenCalled();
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

      for (const name of ['目录', 'AI Chat', '批注', '管理', '标签', '版本']) {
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
