// @vitest-environment-options {"settings":{"disableIframePageLoading":true}}
import {QueryClient, QueryClientProvider} from '@tanstack/react-query';
import {act, cleanup, fireEvent, render, screen, waitFor, within} from '@testing-library/react';
import {request} from '@umijs/max';
import {ConfigProvider} from 'antd';
import {useEffect, useImperativeHandle, useState, useSyncExternalStore} from 'react';
import {afterEach, beforeEach, describe, expect, it, onTestFinished, vi} from 'vitest';
import {toast} from 'sonner';
import LegacyArticleRedirect from '@/pages/Writing/BasicWriting';
import ArticlePage from '@/pages/Article';
import {AiApiError} from '@/services/arte-ai/request';
import {
  cancelMarkdownArchive,
  commitImport,
  importMarkdownArchive,
  previewImport,
  previewMarkdownArchive
} from '@/services/arte-article/collaboration';
import {
  getFolderPath,
  getJoinPreview,
  getPosition,
  listDetachedCatalog,
  listFolders,
  listOrganizedArticles,
  organizationWrite,
} from '@/services/arte-article/organization';
import {listArticleAuthors, searchArticles} from '@/services/arte-article/search';
import {
  articlePost,
  type ArticleSummary,
  type ArticleTarget,
  createWritingArticle,
  getWritingCapabilities,
  getWritingSession,
  listWritingArticles
} from '@/services/arte-article/writing';
import type {WorkspaceScope, WorkspaceSummary} from '@/services/platform/workspace';
import {checkWorkspaceAccess} from '@/services/platform/workspace';
import ArticleHome from './ArticleHome';
import {getTagNode} from '@/services/platform/resourceTags';
import {useArticleNavigation, useArticleTagsSlot, useSetCatalogTitle} from './ArticleSidebarLayout';
import {ArticleWorkspaceCollaboration} from './ArticleWorkspaceCollaboration';

vi.mock('@umijs/max', () => ({
  request: vi.fn(),
  useModel: () => ({initialState: {currentUser: {id: 'owner'}}}),
  useSearchParams: () => useState(() => new URLSearchParams()),
  useLocation: () => ({search: '?articleId=article-01', hash: '#node-3'}),
  Navigate: ({to, replace}: {to: {pathname: string; search: string; hash: string}; replace: boolean}) =>
    <output data-replace={replace}>{to.pathname}{to.search}{to.hash}</output>,
}));
const catalogEditor = vi.hoisted(() => ({version: undefined as number | undefined, moved: vi.fn()}));
vi.mock('@/pages/Writing/BasicWriting/ArticleWritingEntry', () => ({
  default: ({router: {params, setParams}, onArticleLoaded}: {
    router: { params: URLSearchParams; setParams: (value: URLSearchParams) => void };
    onArticleLoaded: (article: ArticleTarget) => void;
  }) => {
    const articleId = params.get('articleId');
    const tags = useArticleTagsSlot();
    const navigation = useArticleNavigation();
    const setCatalogTitle = useSetCatalogTitle();
    useImperativeHandle(navigation, () => Object.assign((proceed: () => void) => proceed(), {
      canChangeCatalog: () => true,
      catalogArticleVersion: () => catalogEditor.version ?? article.articleVersion,
      moved: catalogEditor.moved,
    }));
    useEffect(() => {
      const loaded = [article, otherArticle].find(item => item.articleId === articleId);
      if (loaded) onArticleLoaded(loaded);
    }, [articleId, onArticleLoaded]);
    return <section aria-label="文章详情">
      <p>{params.get('articleId')} / {params.get('tenantId')} / {params.get('workspaceId')}</p>
      <button type="button" onClick={() => setParams(new URLSearchParams())}>返回主页</button>
      <button type="button" onClick={() => tags?.onChanged?.()}>通知标签已保存</button>
      <button type="button" onClick={() => setCatalogTitle?.({target: article, title: '编辑中的新标题'})}>修改标题
      </button>
    </section>;
  },
}));
vi.mock('@/services/platform/resourceTags', async original => ({
  ...await original<typeof import('@/services/platform/resourceTags')>(), getTagNode: vi.fn(),
}));
vi.mock('@/services/arte-article/organization', async original => ({
  ...await original<typeof import('@/services/arte-article/organization')>(),
  articleFolderPageSize: 30, getFolderPath: vi.fn(), getPosition: vi.fn(), listDetachedCatalog: vi.fn(),
  listOrganizedArticles: vi.fn(), listFolders: vi.fn(),
  organizationWrite: vi.fn(), getJoinPreview: vi.fn(),
}));
vi.mock('@/services/arte-article/search', async importOriginal => ({
  ...await importOriginal<typeof import('@/services/arte-article/search')>(),
  searchArticles: vi.fn(), listArticleAuthors: vi.fn(),
}));
vi.mock('@/services/arte-article/collaboration', async importOriginal => ({
  ...await importOriginal<typeof import('@/services/arte-article/collaboration')>(),
  previewImport: vi.fn(),
  commitImport: vi.fn(),
  previewMarkdownArchive: vi.fn(),
  importMarkdownArchive: vi.fn(),
  cancelMarkdownArchive: vi.fn(async () => true),
}));
vi.mock('@/services/platform/workspace', async importOriginal => ({
  ...await importOriginal<typeof import('@/services/platform/workspace')>(),
  checkWorkspaceAccess: vi.fn(),
}));
vi.mock('./ArticleOrganizationPanel', () => ({
  ArticleOrganizationPanel: ({panelTitle, onOpen}: { panelTitle: string; onOpen: (id: string) => void }) =>
    <section aria-label={panelTitle}>
      <button type="button" onClick={() => onOpen('article-01')}>打开目录文章</button>
    </section>,
}));
vi.mock('./ArticleProjectionPanel', () => ({
  ArticleProjectionPanel: ({panelTitle}: { panelTitle: string }) => <section aria-label={panelTitle}/>,
}));
vi.mock('@/features/article/governance/ArticleInbox', () => ({
  ArticleInbox: ({subjectId, onOpenArticle}: { subjectId: string; onOpenArticle: (id: string) => void }) =>
    <button type="button" onClick={() => onOpenArticle('article-02')}>{subjectId} 的通知文章</button>,
}));
vi.mock('@/features/article/governance/ArticleTemplatePicker', () => ({
  default: ({scope, subjectId, onCreate}: {scope: WorkspaceScope; subjectId: string; onCreate: (id: string) => void}) =>
    <button type="button" onClick={() => onCreate('template-article')}>{subjectId} / {scope.workspaceId}</button>,
}));
vi.mock('@/services/arte-article/writing', async importOriginal => ({
  ...await importOriginal<typeof import('@/services/arte-article/writing')>(),
  articlePost: vi.fn(async () => []),
  listArticleCreationFolders: vi.fn(async () => ({items: [], nextCursor: null})),
  createWritingArticle: vi.fn(),
  getWritingCapabilities: vi.fn(),
  getWritingSession: vi.fn(),
  listWritingArticles: vi.fn(),
}));
vi.mock('sonner', () => ({toast: {success: vi.fn(), error: vi.fn()}}));
vi.mock('@/features/workspace/useWorkspace', () => ({
  useCurrentWorkspace: useSelectedWorkspace,
  useWorkspaceDirectory: () => ({current: useSelectedWorkspace(), records: directoryRecords, exhausted: true, select: selectWorkspace}),
  useWorkspaceManagement: () => ({records: directoryRecords, loaded: true, exhausted: true}),
  protectWorkspaceChange: (_userId: string, _scope: WorkspaceScope, proceed: () => void) => proceed(),
}));

const article: ArticleSummary = {
  scope: {tenantId: 'tenant', workspaceId: 'space-a'},
  articleId: 'article-01',
  title: 'Alpha',
  summary: 'Example article summary',
  cover: null,
  author: 'owner',
  updatedBy: 'owner',
  articleVersion: 1,
  revisionNo: 1,
  updatedAt: '2026-11-13T00:00:00Z',
};
const otherArticle = {...article, scope: {...article.scope, workspaceId: 'space-b'}, articleId: 'article-02', title: 'Beta'};
const workspaces: WorkspaceSummary[] = [
  {scope: article.scope, name: '空间 A', state: 0, currentRole: 0, version: 0, defaultWorkspace: false,
    identity: {tenantType: 0, tenantName: '个人', hostedByMe: true, createdByMe: true}},
  {scope: otherArticle.scope, name: '空间 B', state: 0, currentRole: 2, version: 0, defaultWorkspace: false},
];
let directoryRecords = workspaces;
let currentWorkspace: (typeof workspaces)[number] | null = null;
const selectWorkspace = vi.fn();
function subscribeWorkspace() { return () => {}; }
function useSelectedWorkspace() {
  return useSyncExternalStore(subscribeWorkspace, () => currentWorkspace);
}
const capability = vi.mocked(getWritingCapabilities);
const list = vi.mocked(listWritingArticles);
const organized = vi.mocked(listOrganizedArticles);
const search = vi.mocked(searchArticles);
const create = vi.mocked(createWritingArticle);
type CatalogCheck = {target: {scope: WorkspaceScope; resourceType: string; resourceId: string}; action: string};
function catalogChecks(allowed: (check: CatalogCheck) => boolean) {
  vi.mocked(request).mockImplementation(async (url: string, options?: {data?: unknown}) => {
    if (url !== '/arte/resource/access/batchCheckResourceAccess') throw new Error(`Unexpected request ${url}`);
    const {requests} = options?.data as {requests: CatalogCheck[]};
    return {status: 200, data: {success: true, code: '200', desc: 'OK',
      data: requests.map(check => ({...check, allowed: allowed(check)}))}};
  });
}
const creationReceipt = {
  operationId: 'create-operation', status: 1 as const, delivery: 0 as const, resultVersion: 1,
  acceptedAt: article.updatedAt, completedAt: article.updatedAt,
  value: {articleId: otherArticle.articleId, articleVersion: 1, revisionNo: 1, contentDigest: 'digest', noChange: false},
};

function mount(onArticleCreated?: (article: {scope: WorkspaceScope; articleId: string}) => void) {
  const select = vi.fn();
  const client = new QueryClient();
  render(<QueryClientProvider client={client}>
    <ArticleHome userId="owner" onArticleSelect={select} onArticleCreated={onArticleCreated}/>
  </QueryClientProvider>);
  return select;
}

function submit(input: HTMLElement, value: string) {
  fireEvent.change(input, {target: {value}});
  fireEvent.keyDown(input, {key: 'Enter', code: 'Enter', keyCode: 13});
  fireEvent.keyUp(input, {key: 'Enter', code: 'Enter', keyCode: 13});
}

it('passes legacy bookmark parameters to the new route and replaces the old location', () => {
  const view = render(<LegacyArticleRedirect/>);
  expect(view.getByText('/Article?articleId=article-01#node-3')).toHaveAttribute('data-replace', 'true');
});

describe('Article home', () => {
  let visible: (() => void) | undefined;
  beforeEach(() => {
    localStorage.clear();
    vi.resetAllMocks();
    catalogEditor.version = undefined;
    sessionStorage.clear();
    currentWorkspace = null;
    directoryRecords = workspaces;
    visible = undefined;
    vi.stubGlobal('IntersectionObserver', class {
      constructor(callback: (entries: {isIntersecting: boolean}[]) => void) {
        visible = () => callback([{isIntersecting: true}]);
      }
      observe() {}
      disconnect() { visible = undefined; }
    });
    capability.mockResolvedValue({
      success: true,
      data: {capabilities: {writing: true, keywordSearch: true, organization: true, governance: true}},
    });
    vi.mocked(getPosition).mockResolvedValue({articleId: article.articleId, folderId: null, rank: 0, version: 1});
    vi.mocked(getFolderPath).mockResolvedValue([]);
    vi.mocked(listFolders).mockResolvedValue({folders: [], articles: []});
    catalogChecks(() => true);
  });
  afterEach(() => {
    cleanup();
    vi.unstubAllGlobals();
  });

  it('does not fetch the hidden article feed on a direct article link, and resumes it on return', async () => {
    const client = new QueryClient();
    list.mockResolvedValue({items: [article], nextCursor: null});
    const view = (readingArticle: boolean) => <QueryClientProvider client={client}>
      <ArticleHome userId="owner" readingArticle={readingArticle}/>
    </QueryClientProvider>;
    const mounted = render(view(true));
    await waitFor(() => expect(client.getQueryCache().findAll({queryKey: ['article-home', 'owner']})
      .some(query => query.getObserversCount() > 0)).toBe(true));
    expect(list).not.toHaveBeenCalled();

    mounted.rerender(view(false));
    await waitFor(() => expect(list).toHaveBeenCalledOnce());
  });

  it('restores an archived filter by stable scoped ID and uses the latest visible path', async () => {
    capability.mockResolvedValue({
      success: true,
      data: {capabilities: {writing: true, organization: true, publicTags: true}}
    });
    const selection = {scope: article.scope, tagId: 'tag-archive'};
    vi.mocked(getTagNode).mockResolvedValue({
      id: selection.tagId, parentId: 'parent', name: '当前名称', rank: 0, version: 3, state: 'ARCHIVED',
      path: [{id: 'parent', name: '技术', state: 'ACTIVE'}], hasChildren: false, archivedAt: '2026-11-14T00:00:00Z',
    });
    organized.mockResolvedValue({items: [article], nextCursor: null});
    const clear = vi.fn();
    render(<QueryClientProvider client={new QueryClient()}>
      <ArticleHome userId="owner" tagSelection={selection} onTagSelection={clear}/>
    </QueryClientProvider>);
    expect(await screen.findByText('技术 / 当前名称 · 已归档')).toBeVisible();
    await waitFor(() => expect(organized).toHaveBeenCalledWith(expect.objectContaining({
      workspaceFilters: [article.scope],
    }), 'ALL', undefined, expect.any(AbortSignal), selection));
    fireEvent.click(screen.getByRole('button', {name: '清除标签筛选'}));
    expect(clear).toHaveBeenCalledWith(undefined);
  });


  it('loads the tenant defaults when switching between two unconfigured delivery policies', async () => {
    vi.mocked(articlePost).mockResolvedValueOnce({tenant: null, workspace: null});
    render(<ArticleWorkspaceCollaboration kind="policy" scope={article.scope} close={vi.fn()} onOpen={vi.fn()}/>);

    const publish = await screen.findByRole('switch', {name: '允许公开发布'});
    expect(publish).toHaveAttribute('aria-checked', 'false');
    fireEvent.click(publish);
    expect(publish).toHaveAttribute('aria-checked', 'true');

    fireEvent.mouseDown(screen.getByRole('combobox'));
    fireEvent.click(await screen.findByText('租户上限'));
    expect(publish).toHaveAttribute('aria-checked', 'false');
  });

  it('opens enabled management panels for the single workspace and hides denied actions', async () => {
    currentWorkspace = workspaces[0];
    capability.mockResolvedValue({
      success: true, data: {
        capabilities: {
          writing: true,
          keywordSearch: true,
          organization: true,
          governance: true,
          collaboration: true,
          esProjection: true,
        }
      }
    });
    list.mockResolvedValue({items: [article], nextCursor: null});
    vi.mocked(getWritingSession).mockResolvedValue({success: true, data: {subjectId: 'article-subject'}});
    vi.mocked(checkWorkspaceAccess).mockImplementation(async (_scope, _type, action) => ({
      body: {data: {allowed: action === 'workspace:resource:govern'}},
    }) as Awaited<ReturnType<typeof checkWorkspaceAccess>>);
    const select = mount();
    await screen.findByText('Alpha');
    const button = screen.getByRole('button', {name: '高级管理'});
    const conditions = screen.getByRole('button', {name: '展开更多条件'});
    expect(conditions.compareDocumentPosition(button) & Node.DOCUMENT_POSITION_FOLLOWING).toBeTruthy();
    fireEvent.mouseEnter(button);
    await screen.findByRole('button', {name: '索引管理'});
    expect(screen.queryByRole('button', {name: '交付政策'})).not.toBeInTheDocument();
    expect(checkWorkspaceAccess).toHaveBeenCalledWith(article.scope, 'workspace', 'workspace:policy:write',
      expect.objectContaining({signal: expect.any(AbortSignal)}));
    fireEvent.keyDown(button, {key: 'Escape'});
    expect(button).toHaveAttribute('aria-expanded', 'false');
    fireEvent.click(button);
    fireEvent.click(await screen.findByRole('button', {name: '文章通知'}));
    expect(await screen.findByText('文章通知 · 空间 A')).toBeInTheDocument();
    fireEvent.click(await screen.findByRole('button', {name: 'article-subject 的通知文章'}));
    expect(select).toHaveBeenCalledWith({scope: article.scope, articleId: 'article-02'});
  });

  it('asks for an explicit management workspace when searching all spaces', async () => {
    capability.mockResolvedValue({success: true, data: {capabilities: {writing: true, collaboration: true}}});
    list.mockResolvedValue({items: [article], nextCursor: null});
    mount();
    await screen.findByText('Alpha');
    fireEvent.click(screen.getByRole('button', {name: '高级管理'}));
    expect(screen.queryByRole('button', {name: '目录与集合'})).not.toBeInTheDocument();
    fireEvent.click(await screen.findByRole('button', {name: '文章回收站'}));
    const picker = await screen.findByRole('dialog');
    fireEvent.mouseDown(within(picker).getByRole('combobox', {name: '选择要管理的工作空间'}));
    fireEvent.click(await screen.findByText('空间 B'));
    fireEvent.click(within(picker).getByRole('button', {name: '确认选择'}));
    expect(await screen.findByText('文章回收站 · 空间 B')).toBeInTheDocument();
    expect(screen.getByRole('button', {name: '选择工作空间'})).toHaveTextContent('全部空间');
    expect(selectWorkspace).not.toHaveBeenCalled();
  });

  it('opens the writing route from directory management and keeps the sidebar across the round trip', async () => {
    currentWorkspace = workspaces[0];
    list.mockResolvedValue({items: [article], nextCursor: null});
    render(<QueryClientProvider client={new QueryClient()}>
      <ArticlePage/>
    </QueryClientProvider>);
    await screen.findByText('Alpha');
    const sidebar = screen.getByRole('complementary');
    expect(within(sidebar).getByText('请先选择一篇文章')).toBeVisible();
    const catalogTab = within(sidebar).getByRole('button', {name: '目录'});
    fireEvent.click(catalogTab);
    fireEvent.click(screen.getByRole('button', {name: '高级管理'}));
    fireEvent.click(await screen.findByRole('button', {name: '目录与集合'}));
    fireEvent.click(await screen.findByRole('button', {name: '打开目录文章'}));
    const editor = await screen.findByRole('region', {name: '文章详情'});
    expect(within(editor).getByText('article-01 / tenant / space-a')).toBeInTheDocument();
    expect(screen.getByRole('complementary')).toBe(sidebar);
    expect(catalogTab).toHaveAttribute('aria-pressed', 'true');
    expect(within(sidebar).queryByText('请先选择一篇文章')).not.toBeInTheDocument();
    fireEvent.click(within(editor).getByRole('button', {name: '返回主页'}));
    expect(screen.queryByRole('region', {name: '文章详情'})).not.toBeInTheDocument();
    expect(screen.getByRole('button', {name: '选择工作空间'})).toHaveTextContent('空间 A');
    expect(screen.getByRole('complementary')).toBe(sidebar);
    expect(catalogTab).toHaveAttribute('aria-pressed', 'true');
    fireEvent.click(within(sidebar).getByRole('button', {name: '章节'}));
    expect(within(sidebar).getByText('请先选择一篇文章')).toBeVisible();
  });

  it('shows the current editor title in the matching catalog row', async () => {
    currentWorkspace = workspaces[0];
    list.mockResolvedValue({items: [article], nextCursor: null});
    vi.mocked(listFolders).mockImplementation(async (scope, parent) => ({
      folders: [], articles: !parent && scope.workspaceId === article.scope.workspaceId ? [article] : [],
    }));
    render(<QueryClientProvider client={new QueryClient()}><ArticlePage/></QueryClientProvider>);
    await screen.findByText('Alpha');
    fireEvent.click(within(screen.getByRole('complementary')).getByRole('button', {name: '目录'}));
    const catalog = within(screen.getByRole('navigation', {name: '目录'}));
    fireEvent.click(catalog.getByRole('button', {name: '空间 A'}));
    fireEvent.click(await catalog.findByRole('button', {name: 'Alpha'}));
    fireEvent.click(await screen.findByRole('button', {name: '修改标题'}));
    expect(await catalog.findByRole('button', {name: '编辑中的新标题'})).toBeInTheDocument();
  });

  it('adjusts a folder rank and moves an article from the new directory sidebar', async () => {
    currentWorkspace = workspaces[0];
    list.mockResolvedValue({items: [article], nextCursor: null});
    const folder = {scope: article.scope, id: 'project', parentId: null, name: '项目文档', rank: 0, version: 1};
    let moved = false;
    const loadFolders = vi.mocked(listFolders);
    loadFolders.mockImplementation(async (scope, parent) => ({
      folders: !parent && scope.workspaceId === article.scope.workspaceId ? [folder] : [],
      articles: (moved ? !parent && scope.workspaceId === article.scope.workspaceId : parent === folder.id) ? [article] : [],
    }));
    vi.mocked(getPosition).mockResolvedValue({articleId: article.articleId, folderId: folder.id, rank: 2, version: 3});
    vi.mocked(articlePost).mockResolvedValue({items: [{id: folder.id, name: folder.name}], nextCursor: null});
    const write = vi.mocked(organizationWrite);
    write.mockImplementation(async path => {
      if (path === 'articles/move') moved = true;
      return {value: {folderId: null, version: 4}} as never;
    });

    render(<QueryClientProvider client={new QueryClient()}><ArticlePage/></QueryClientProvider>);
    await screen.findByText('Alpha');
    fireEvent.click(within(screen.getByRole('complementary')).getByRole('button', {name: '目录'}));
    const catalog = within(screen.getByRole('navigation', {name: '目录'}));
    fireEvent.click(catalog.getByRole('button', {name: '空间 A'}));
    fireEvent.click(await catalog.findByRole('button', {name: '操作 · 项目文档'}));
    fireEvent.click(await screen.findByRole('menuitem', {name: '调整排序'}));
    const reorder = await screen.findByRole('dialog', {name: '调整排序 · 项目文档'});
    const rank = within(reorder).getByRole('spinbutton', {name: '排序位置'});
    fireEvent.change(rank, {target: {value: '7'}});
    fireEvent.click(within(reorder).getByRole('button', {name: /^确\s*认$/}));
    await waitFor(() => expect(write).toHaveBeenCalledWith('folders/reorder', {
      scope: article.scope, id: folder.id, expectedVersion: 1, rank: 7,
    }, expect.any(String)));
    await waitFor(() => expect(reorder).not.toBeInTheDocument());

    const folderRow = catalog.getByRole('button', {name: folder.name});
    fireEvent.click(folderRow);
    fireEvent.click(await catalog.findByRole('button', {name: '操作 · Alpha'}));
    const actions = within(await screen.findByRole('menu', {name: '操作 · Alpha'}));
    fireEvent.click(actions.getByRole('menuitem', {name: '移动'}));
    const move = within(await screen.findByRole('dialog', {name: '移动 · Alpha'}));
    const destination = await move.findByRole('combobox', {name: '目标目录'});
    fireEvent.mouseDown(destination);
    fireEvent.click(await screen.findByText('根目录', {selector: '.ant-select-item-option-content'}));
    fireEvent.click(move.getByRole('button', {name: /^确\s*认$/}));
    await waitFor(() => expect(write).toHaveBeenCalledWith('articles/move', expect.objectContaining({
      target: {scope: article.scope, articleId: article.articleId}, expectedArticleVersion: article.articleVersion,
      expectedPositionVersion: 3, folderId: null, rank: 2,
    }), expect.any(String)));
    await waitFor(() => expect(within(folderRow.closest('li')!).queryByRole('button', {name: 'Alpha'})).not.toBeInTheDocument());
    expect(catalog.getByRole('button', {name: 'Alpha'})).toBeVisible();
  });

  it.each([
    {
      target: 'AI 评测', title: '新建目录 · AI 评测', hint: '将在目录「AI 评测」中新建目录。', parentId: 'evaluation',
      platform: 'MacIntel', shortcut: '(⌘ + Enter)'
    },
    {
      target: '空间 A', title: '新建目录', hint: '将在当前空间根目录中新建目录。', parentId: null,
      platform: 'Win32', shortcut: '(Ctrl + Enter)'
    },
  ])('focuses the folder name and creates a folder in $target', async ({
                                                                         target,
                                                                         title,
                                                                         hint,
                                                                         parentId,
                                                                         platform,
                                                                         shortcut
                                                                       }) => {
    const platformSpy = vi.spyOn(navigator, 'platform', 'get').mockReturnValue(platform);
    onTestFinished(() => platformSpy.mockRestore());
    currentWorkspace = workspaces[0];
    list.mockResolvedValue({items: [article], nextCursor: null});
    const folder = {scope: article.scope, id: 'evaluation', parentId: null, name: 'AI 评测', rank: 0, version: 1};
    vi.mocked(listFolders).mockImplementation(async (scope, parent) => ({
      folders: !parent && scope.workspaceId === article.scope.workspaceId ? [folder] : [], articles: [],
    }));
    const write = vi.mocked(organizationWrite);
    write.mockResolvedValue({value: {}} as never);
    render(<ConfigProvider theme={{token: {motion: false}}}>
      <QueryClientProvider client={new QueryClient()}><ArticlePage/></QueryClientProvider>
    </ConfigProvider>);
    await screen.findByText('Alpha');
    fireEvent.click(within(screen.getByRole('complementary')).getByRole('button', {name: '目录'}));
    const catalog = within(screen.getByRole('navigation', {name: '目录'}));
    fireEvent.click(catalog.getByRole('button', {name: '空间 A'}));
    fireEvent.click(await catalog.findByRole('button', {name: `操作 · ${target}`}));
    fireEvent.click(await screen.findByRole('menuitem', {name: '新建目录'}));

    const dialog = within(await screen.findByRole('dialog', {name: title}));
    const input = dialog.getByRole('textbox', {name: '目录名称'});
    await waitFor(() => expect(input).toHaveFocus());
    expect(dialog.getByText(hint)).toBeVisible();
    const confirm = dialog.getByRole('button', {name: /^确\s*认$/});
    expect(within(confirm).getByText(shortcut)).toBeVisible();
    expect(dialog.getByText('(Esc)').closest('button')).toHaveAttribute('aria-keyshortcuts', 'Escape');
    expect(confirm).toBeDisabled();
    fireEvent.keyDown(input, {key: 'Enter', ctrlKey: true});
    expect(write).not.toHaveBeenCalled();
    fireEvent.change(input, {target: {value: '回归测试'}});
    fireEvent.keyDown(input, {key: 'Enter', ctrlKey: true, isComposing: true, keyCode: 229});
    fireEvent.keyDown(input, {key: 'Enter', ctrlKey: true, repeat: true});
    expect(write).not.toHaveBeenCalled();
    fireEvent.keyDown(input, {key: 'Enter', ctrlKey: true});
    await waitFor(() => expect(write).toHaveBeenCalledWith('folders/create', {
      scope: article.scope, parentId, name: '回归测试',
    }, expect.any(String)));
  });

  it('creates an article directly in the selected sidebar folder', async () => {
    currentWorkspace = workspaces[0];
    list.mockResolvedValue({items: [article], nextCursor: null});
    const folder = {scope: article.scope, id: 'project', parentId: null, name: '项目文档', rank: 0, version: 1};
    vi.mocked(listFolders).mockImplementation(async (scope, parent) => ({
      folders: !parent && scope.workspaceId === article.scope.workspaceId ? [folder] : [], articles: [],
    }));
    vi.mocked(getJoinPreview).mockResolvedValue({recipients: [{kind: 'SPACE'}], confirmation: 'confirmation'});
    const write = vi.mocked(organizationWrite);
    write.mockResolvedValue(creationReceipt as never);
    render(<ConfigProvider theme={{token: {motion: false}}}>
      <QueryClientProvider client={new QueryClient()}><ArticlePage/></QueryClientProvider>
    </ConfigProvider>);
    await screen.findByText('Alpha');
    fireEvent.click(within(screen.getByRole('complementary')).getByRole('button', {name: '目录'}));
    const catalog = within(screen.getByRole('navigation', {name: '目录'}));
    fireEvent.click(catalog.getByRole('button', {name: '空间 A'}));
    fireEvent.click(await catalog.findByRole('button', {name: '操作 · 项目文档'}));
    fireEvent.click(await screen.findByRole('menuitem', {name: '新建文章'}));
    const dialog = within(await screen.findByRole('dialog', {name: '新建文章 · 项目文档'}));
    const input = dialog.getByRole('textbox', {name: '文章标题'});
    await waitFor(() => expect(input).toHaveFocus());
    fireEvent.change(input, {target: {value: '  项目计划  '}});
    fireEvent.keyDown(input, {key: 'Enter', ctrlKey: true});
    const share = await screen.findByRole('button', {name: '确认新建'});
    await waitFor(() => expect(within(share).getByText(/Enter\)$/)).toBeVisible());
    fireEvent.keyDown(share, {key: 'Enter', ctrlKey: true, repeat: true});
    expect(write).not.toHaveBeenCalled();
    fireEvent.keyDown(share, {key: 'Enter', metaKey: true});
    await waitFor(() => expect(write).toHaveBeenCalledWith('articles/create', expect.objectContaining({
      scope: article.scope,
      folderId: folder.id,
      title: '项目计划',
      document: expect.objectContaining({json: expect.any(Object)}),
    }), expect.any(String)));
    expect(await screen.findByText('article-02 / tenant / space-a')).toBeInTheDocument();
    expect(write).toHaveBeenCalledTimes(1);
  });

  it('distinguishes personal spaces, action permissions and unavailable versus empty contents', async () => {
    const theirs: WorkspaceSummary = {...workspaces[1], name: '个人空间', currentRole: 3,
      identity: {tenantType: 0, tenantName: '个人', hostedByMe: false, createdByMe: false,
        personalHostName: 'Alice', systemPersonalWorkspace: true}};
    const custom: WorkspaceSummary = {...theirs, name: '团队笔记', scope: {...theirs.scope, workspaceId: 'custom'}};
    const organization: WorkspaceSummary = {...workspaces[0], name: 'ARTE 公共空间',
      scope: {tenantId: 'org', workspaceId: 'public'},
      identity: {tenantType: 1, tenantName: 'ARTE', hostedByMe: false, createdByMe: true}};
    const mine: WorkspaceSummary = {...workspaces[0], name: '个人空间', defaultWorkspace: true};
    directoryRecords = [custom, theirs, organization, mine];
    currentWorkspace = mine;
    list.mockResolvedValue({items: [article], nextCursor: null});
    const personal = {scope: mine.scope, id: 'notes', parentId: null, name: '笔记', rank: 0, version: 1};
    let failCustom = true;
    vi.mocked(listFolders).mockImplementation(async (scope, parentId) => {
      if (scope.workspaceId === theirs.scope.workspaceId) throw new AiApiError(404, {code: 'NOT_FOUND'});
      if (scope.workspaceId === custom.scope.workspaceId && failCustom) {
        failCustom = false;
        throw new AiApiError(503, {code: 'AUTHORITY_UNAVAILABLE'});
      }
      if (scope.workspaceId === mine.scope.workspaceId && !parentId) return {folders: [personal], articles: [article]};
      return {folders: [], articles: []};
    });
    catalogChecks(check => check.action === 'article-folder:edit' && check.target.resourceId === personal.id);
    render(<QueryClientProvider client={new QueryClient()}><ArticlePage/></QueryClientProvider>);
    await screen.findByText('Alpha');
    fireEvent.click(within(screen.getByRole('complementary')).getByRole('button', {name: '目录'}));
    const catalog = within(screen.getByRole('navigation', {name: '目录'}));
    const personalSpace = catalog.getByRole('button', {name: '我的个人空间'});
    expect(personalSpace).toHaveAttribute('aria-expanded', 'true');
    expect(personalSpace).toHaveTextContent(/^我的个人空间$/);
    const collaborators = catalog.getByRole('button', {name: '协作空间'});
    expect(collaborators).toHaveAttribute('aria-expanded', 'false');
    const alpha = await catalog.findByRole('button', {name: 'Alpha'});
    expect(await within(alpha.closest('li')!).findByRole('img', {name: '只读'})).toBeVisible();
    expect(alpha.querySelector('[draggable="true"]')).toBeNull();
    expect(catalog.queryByRole('button', {name: '操作 · Alpha'})).not.toBeInTheDocument();
    expect(catalog.queryByRole('button', {name: '操作 · 我的个人空间'})).not.toBeInTheDocument();

    fireEvent.click(await catalog.findByRole('button', {name: '操作 · 笔记'}));
    const folderMenu = within(await screen.findByRole('menu', {name: '操作 · 笔记'}));
    expect(folderMenu.getByRole('menuitem', {name: '重命名'})).toBeInTheDocument();
    expect(folderMenu.queryByRole('menuitem', {name: '新建目录'})).not.toBeInTheDocument();
    expect(folderMenu.queryByRole('menuitem', {name: '新建文章'})).not.toBeInTheDocument();
    expect(folderMenu.queryByRole('menuitem', {name: '移入回收站'})).not.toBeInTheDocument();
    fireEvent.click(collaborators);
    const others = catalog.getByRole('button', {name: 'Alice 的个人空间'});
    expect(others).toHaveAccessibleDescription('访客');
    expect(within(others).getByText('访客', {selector: '.ant-tag'})).toHaveClass('ant-tag-green');
    const organizationSpace = catalog.getByRole('button', {name: 'ARTE 公共空间'});
    expect(organizationSpace).toHaveAccessibleDescription('ARTE · 负责人');
    const orgTag = within(organizationSpace).getByText('ARTE');
    const roleTag = within(organizationSpace).getByText('负责人');
    expect(orgTag).toHaveClass('ant-tag-blue');
    expect(roleTag).toHaveClass('ant-tag-green');
    expect(orgTag.compareDocumentPosition(roleTag) & Node.DOCUMENT_POSITION_FOLLOWING).toBeTruthy();
    fireEvent.click(others);
    await catalog.findByText('内容不可访问或已移除');
    expect(catalog.queryByText('此空间暂无你可访问的文章或目录')).not.toBeInTheDocument();

    const renamed = catalog.getByRole('button', {name: '团队笔记'});
    expect(renamed).toHaveAccessibleDescription('Alice 托管 · 访客');
    fireEvent.click(renamed);
    const renamedBranch = within(renamed.closest('li')!);
    fireEvent.click(await renamedBranch.findByRole('button', {name: '内容加载失败，点击重试'}));
    expect(await renamedBranch.findByText('此空间暂无你可访问的文章或目录')).toBeVisible();
  });

  it('drags within the workspace and rejects a foreign space or a descendant folder', async () => {
    currentWorkspace = workspaces[0];
    list.mockResolvedValue({items: [article], nextCursor: null});
    const parent = {scope: article.scope, id: 'parent', parentId: null, name: '父目录', rank: 0, version: 1};
    const child = {...parent, id: 'child', parentId: parent.id, name: '子目录'};
    const sibling = {...parent, id: 'sibling', name: '同级目录'};
    vi.mocked(listFolders).mockImplementation(async (scope, parentId) => {
      if (scope.workspaceId !== article.scope.workspaceId) return {folders: [], articles: []};
      if (!parentId) return {folders: [parent, sibling], articles: [article]};
      return {folders: parentId === parent.id ? [child] : [], articles: []};
    });
    vi.mocked(getPosition).mockResolvedValue({articleId: article.articleId, folderId: null, rank: 0, version: 3});
    vi.mocked(getJoinPreview).mockResolvedValue({recipients: [], confirmation: 'preview'});
    const write = vi.mocked(organizationWrite);
    write.mockResolvedValue({value: {folderId: parent.id, version: 4}} as never);

    render(<QueryClientProvider client={new QueryClient()}><ArticlePage/></QueryClientProvider>);
    await screen.findByText('Alpha');
    fireEvent.click(within(screen.getByRole('complementary')).getByRole('button', {name: '目录'}));
    const catalog = within(screen.getByRole('navigation', {name: '目录'}));
    fireEvent.click(catalog.getByRole('button', {name: '空间 A'}));
    const parentRow = await catalog.findByRole('button', {name: parent.name});
    const articleRow = catalog.getByRole('button', {name: article.title});
    fireEvent.click(parentRow);
    const childRow = await catalog.findByRole('button', {name: child.name});
    fireEvent.click(catalog.getByRole('button', {name: '协作空间'}));
    const dataTransfer = {effectAllowed: 'none', dropEffect: 'none', setData: vi.fn()};
    const foreign = catalog.getByRole('button', {name: '空间 B'});
    await waitFor(() => expect(childRow).toHaveAttribute('draggable', 'true'));
    for (const [source, target] of [[within(articleRow).getByText(article.title), foreign], [parentRow, childRow]]) {
      fireEvent.dragStart(source, {dataTransfer});
      fireEvent.dragOver(target, {dataTransfer});
      expect(target).not.toHaveAttribute('data-drop-side');
      expect(dataTransfer.dropEffect).toBe('none');
      fireEvent.drop(target, {dataTransfer});
    }
    expect(write).not.toHaveBeenCalled();

    fireEvent.dragStart(within(articleRow).getByText(article.title), {dataTransfer});
    fireEvent.dragOver(parentRow, {dataTransfer});
    expect(parentRow).toHaveAttribute('data-drop-side', 'INSIDE');
    fireEvent.drop(parentRow, {dataTransfer});
    await waitFor(() => expect(write).toHaveBeenCalledWith('articles/move', expect.objectContaining({
      target: {scope: article.scope, articleId: article.articleId}, folderId: parent.id,
      expectedPositionVersion: 3, placement: {scope: article.scope, side: 'INSIDE'}, sharingConfirmation: 'preview',
    }), expect.any(String)));
  });

  it.each([['BEFORE', 4], ['AFTER', 24]] as const)('drops a title %s a sibling in the same folder', async (side, offset) => {
    currentWorkspace = workspaces[0];
    list.mockResolvedValue({items: [article], nextCursor: null});
    const folder = {scope: article.scope, id: 'folder', parentId: null, name: '文章目录', rank: 0, version: 1};
    const anchor = {...otherArticle, scope: article.scope};
    const originalOrder = side === 'AFTER' ? [article, anchor] : [anchor, article];
    vi.mocked(listFolders).mockImplementation(async (_scope, parent) => parent === folder.id
      ? {folders: [], articles: originalOrder} : {folders: [folder], articles: []});
    vi.mocked(getPosition).mockResolvedValue({articleId: article.articleId, folderId: folder.id, rank: 0, version: 3});
    vi.mocked(organizationWrite).mockResolvedValue({value: {version: 4}} as never);
    render(<QueryClientProvider client={new QueryClient()}><ArticlePage/></QueryClientProvider>);
    await screen.findByText(article.title);
    fireEvent.click(within(screen.getByRole('complementary')).getByRole('button', {name: '目录'}));
    const catalog = within(screen.getByRole('navigation', {name: '目录'}));
    fireEvent.click(catalog.getByRole('button', {name: '空间 A'}));
    fireEvent.click(await catalog.findByRole('button', {name: folder.name}));
    const source = within(await catalog.findByRole('button', {name: article.title})).getByText(article.title);
    await waitFor(() => expect(source.closest('[draggable="true"]')).toBeInTheDocument());
    const target = catalog.getByRole('button', {name: anchor.title}).closest('li')!;
    vi.spyOn(target, 'getBoundingClientRect').mockReturnValue({top: 100, height: 28} as DOMRect);
    const dataTransfer = {setData: vi.fn(), effectAllowed: 'none', dropEffect: 'none'};
    fireEvent.dragStart(source, {dataTransfer});
    for (const type of ['dragover', 'drop']) {
      const event = new MouseEvent(type, {bubbles: true, cancelable: true, clientY: 100 + offset});
      Object.defineProperty(event, 'dataTransfer', {value: dataTransfer});
      fireEvent(target, event);
      if (type === 'dragover') expect(target).toHaveAttribute('data-drop-side', side);
    }
    await waitFor(() => expect(organizationWrite).toHaveBeenCalledWith('articles/reorder', expect.objectContaining({
      target: {scope: article.scope, articleId: article.articleId}, folderId: folder.id,
      expectedPositionVersion: 3, placement: {scope: article.scope, side, anchorId: anchor.articleId},
    }), expect.any(String)));
    const contents = within(catalog.getByRole('button', {name: folder.name}).closest('li')!);
    await waitFor(() => expect(contents.getAllByRole('button', {name: /^(Alpha|Beta)$/})
      .map(button => button.textContent)).toEqual([...originalOrder].reverse().map(item => item.title)));
  });

  it('moves the open article into the empty area of a nested folder using the saved editor version', async () => {
    currentWorkspace = workspaces[0];
    catalogEditor.version = article.articleVersion + 1;
    list.mockResolvedValue({items: [article], nextCursor: null});
    const literature = {scope: article.scope, id: 'literature', parentId: null, name: '文学', rank: 0, version: 1};
    const calligraphy = {...literature, id: 'calligraphy', parentId: literature.id, name: '书法'};
    let moved = false;
    vi.mocked(listFolders).mockImplementation(async (_scope, parentId) => {
      if (!parentId) return {folders: [literature], articles: moved ? [] : [article]};
      if (parentId === literature.id) return {folders: [calligraphy], articles: []};
      return {folders: [], articles: moved ? [article] : []};
    });
    vi.mocked(getPosition).mockImplementation(async () => ({
      articleId: article.articleId, folderId: moved ? calligraphy.id : null, rank: 0, version: moved ? 4 : 3,
    }));
    vi.mocked(getFolderPath).mockImplementation(async () => moved ? [literature, calligraphy] : []);
    vi.mocked(getJoinPreview).mockResolvedValue({recipients: [], confirmation: 'preview'});
    const write = vi.mocked(organizationWrite);
    write.mockImplementation(async () => {
      moved = true;
      return {value: {folderId: calligraphy.id, version: 4}} as never;
    });

    render(<QueryClientProvider client={new QueryClient()}><ArticlePage/></QueryClientProvider>);
    await screen.findByText(article.title);
    fireEvent.click(within(screen.getByRole('complementary')).getByRole('button', {name: '目录'}));
    const catalog = within(screen.getByRole('navigation', {name: '目录'}));
    fireEvent.click(catalog.getByRole('button', {name: '空间 A'}));
    const articleRow = await catalog.findByRole('button', {name: article.title});
    fireEvent.click(articleRow);
    await screen.findByRole('region', {name: '文章详情'});
    fireEvent.click(catalog.getByRole('button', {name: '文学'}));
    const folder = await catalog.findByRole('button', {name: '书法'});
    fireEvent.click(folder);
    const contents = within(folder.closest('li')!);
    const empty = await contents.findByText('此目录暂无你可访问的内容');
    await waitFor(() => expect(folder).toHaveAttribute('draggable', 'true'));
    const dataTransfer = {effectAllowed: 'none', dropEffect: 'none', setData: vi.fn()};
    fireEvent.dragStart(within(articleRow).getByText(article.title), {dataTransfer});
    fireEvent.dragOver(empty, {dataTransfer});
    expect(empty).toHaveAttribute('data-drop-side', 'INSIDE');
    fireEvent.drop(empty, {dataTransfer});
    await contents.findByRole('button', {name: article.title});
    expect(write).toHaveBeenCalledWith('articles/move', expect.objectContaining({
      expectedArticleVersion: catalogEditor.version, folderId: calligraphy.id,
    }), expect.any(String));
    expect(catalogEditor.moved).toHaveBeenCalledWith(catalogEditor.version);
  });

  it('browses a different workspace without filtering, then applies a folder search and keeps the tree when opening articles', async () => {
    currentWorkspace = workspaces[0];
    list.mockResolvedValue({items: [article], nextCursor: null});
    search.mockResolvedValue({items: [{article: otherArticle}], nextCursor: null, scanLimited: false, mode: 'SQL'});
    const folder = {scope: otherArticle.scope, id: 'project', parentId: null, name: '项目文档', rank: 0, version: 1};
    vi.mocked(listFolders).mockImplementation(async (_scope, parent) => parent
      ? {folders: [], articles: [otherArticle]}
      : {folders: [folder], articles: []});
    vi.mocked(getPosition).mockResolvedValue({
      articleId: otherArticle.articleId,
      folderId: folder.id,
      rank: 0,
      version: 1
    });
    vi.mocked(getFolderPath).mockResolvedValue([folder]);
    render(<QueryClientProvider client={new QueryClient()}><ArticlePage/></QueryClientProvider>);
    await screen.findByText('Alpha');
    fireEvent.click(within(screen.getByRole('complementary')).getByRole('button', {name: '目录'}));
    const catalog = within(screen.getByRole('navigation', {name: '目录'}));
    expect(listFolders).not.toHaveBeenCalled();
    fireEvent.click(catalog.getByRole('button', {name: '协作空间'}));
    fireEvent.click(catalog.getByRole('button', {name: '空间 B'}));
    const folderRow = await catalog.findByRole('button', {name: '项目文档'});
    fireEvent.click(folderRow);
    const articleRow = await catalog.findByRole('button', {name: 'Beta'});
    expect(search).not.toHaveBeenCalled();
    expect(screen.getByRole('button', {name: '选择工作空间'})).toHaveTextContent('空间 A');

    fireEvent.click(catalog.getByRole('button', {name: '在此目录中搜索 · 空间 B / 项目文档'}));
    expect(screen.getByText('搜索范围：空间 B / 项目文档（仅直属文章）')).toBeInTheDocument();
    await waitFor(() => expect(search).toHaveBeenLastCalledWith(expect.objectContaining({
      workspaceFilters: [otherArticle.scope], filters: {catalogId: folder.id},
    }), expect.any(AbortSignal)));
    expect(screen.getByRole('button', {name: '选择工作空间'})).toHaveTextContent('空间 B');
    fireEvent.click(articleRow);
    const editor = await screen.findByRole('region', {name: '文章详情'});
    expect(within(editor).getByText('article-02 / tenant / space-b')).toBeInTheDocument();
    await waitFor(() => expect(articleRow).toHaveAttribute('aria-current', 'page'));
    expect(catalog.queryByRole('button', {name: /在此目录中搜索/})).not.toBeInTheDocument();

    fireEvent.click(within(editor).getByRole('button', {name: '返回主页'}));
    expect(folderRow).toHaveAttribute('aria-expanded', 'true');
    expect(articleRow).not.toHaveAttribute('aria-current');
    expect(screen.getByText('搜索范围：空间 B / 项目文档（仅直属文章）')).toBeInTheDocument();
  });

  it('loads additional pages to reveal the current article and never assigns a hidden folder to the root', async () => {
    currentWorkspace = workspaces[0];
    list.mockResolvedValue({items: [article, otherArticle], nextCursor: null});
    const parent = {scope: article.scope, id: 'parent', parentId: null, name: '资料', rank: 0, version: 1};
    const child = {...parent, id: 'child', name: '设计', parentId: parent.id};
    vi.mocked(getPosition).mockImplementation(async target => ({
      articleId: target.articleId,
      folderId: target.articleId === article.articleId ? child.id : null,
      rank: 0,
      version: 1,
    }));
    vi.mocked(getFolderPath).mockImplementation(async target => target.articleId === article.articleId ? [parent, child] : []);
    let releaseRootPage!: () => void;
    const slowRootPage = new Promise<void>(resolve => { releaseRootPage = resolve; });
    vi.mocked(listFolders).mockImplementation(async (scope, id, page) => {
      if (scope.workspaceId === otherArticle.scope.workspaceId) return {folders: [], articles: []};
      if (id === child.id) return {folders: [], articles: [article]};
      if (id === parent.id) return {folders: [child], articles: []};
      if (page === 1) await slowRootPage;
      return {
        folders: page === 1 ? Array.from({length: 30}, (_, index) => ({...parent, id: `p${index}`})) : [parent],
        articles: []
      };
    });
    render(<QueryClientProvider client={new QueryClient()}><ArticlePage/></QueryClientProvider>);
    fireEvent.click((await screen.findByText('Alpha')).closest('.ant-card')!);
    await screen.findByRole('region', {name: '文章详情'});
    const sidebar = within(screen.getByRole('complementary'));
    fireEvent.click(sidebar.getByRole('button', {name: '目录'}));
    await waitFor(() => expect(listFolders).toHaveBeenCalledWith(article.scope, parent.id, 1, expect.any(AbortSignal)));
    await waitFor(() => expect(listFolders).toHaveBeenCalledWith(article.scope, child.id, 1, expect.any(AbortSignal)));
    expect(vi.mocked(getFolderPath)).toHaveBeenCalledOnce();
    await act(async () => releaseRootPage());
    await waitFor(() => expect(listFolders).toHaveBeenCalledWith(article.scope, null, 2, expect.any(AbortSignal)));
    expect(await sidebar.findByRole('button', {name: 'Alpha'})).toHaveAttribute('aria-current', 'page');
    expect(sidebar.getByRole('button', {name: '设计'})).toHaveAttribute('aria-expanded', 'true');

    fireEvent.click(screen.getByRole('button', {name: '返回主页'}));
    fireEvent.click((await screen.findByText('Beta')).closest('.ant-card')!);
    await waitFor(() => expect(listFolders).toHaveBeenCalledWith(otherArticle.scope, null, 1, expect.any(AbortSignal)));
    expect(sidebar.getByRole('button', {name: '空间 B'})).toHaveAttribute('aria-expanded', 'false');
    expect(sidebar.queryByRole('button', {name: 'Beta'})).not.toBeInTheDocument();
  });

  it('searches public publications in the shared sidebar and opens the public reader in a new tab', async () => {
    currentWorkspace = workspaces[0];
    list.mockResolvedValue({items: [article], nextCursor: null});
    const fetchPublic = vi.fn()
      .mockResolvedValueOnce(Response.json({
        items: [{publicationId: 'pub-1', title: '公开说明', excerpt: '匹配正文'}],
        nextCursor: 'next',
        scanLimited: false,
      }))
      .mockResolvedValueOnce(Response.json({
        items: [{publicationId: 'pub-2', title: '公开手册', excerpt: null}], nextCursor: null, scanLimited: false,
      }))
      .mockResolvedValueOnce(Response.json({items: [], nextCursor: null, scanLimited: false}));
    vi.stubGlobal('fetch', fetchPublic);
    render(<QueryClientProvider client={new QueryClient()}><ArticlePage/></QueryClientProvider>);
    await screen.findByText('Alpha');
    fireEvent.click(within(screen.getByRole('complementary')).getByRole('button', {name: '目录'}));
    const catalog = within(screen.getByRole('navigation', {name: '目录'}));
    const group = catalog.getByRole('button', {name: '公开文章'});
    expect(group).toHaveAttribute('aria-expanded', 'false');
    expect(group.parentElement?.previousElementSibling).toHaveTextContent('分享与独立条目');
    fireEvent.click(group);
    expect(fetchPublic).not.toHaveBeenCalled();
    const input = catalog.getByRole('searchbox', {name: '搜索公开文章'});
    submit(input, '  指南  ');
    const result = await catalog.findByRole('link', {name: /公开说明/});
    const href = new URL((result as HTMLAnchorElement).href);
    expect(href.pathname).toBe('/article-read/index.html');
    expect(Object.fromEntries(href.searchParams)).toEqual({channel: 'publications', id: 'pub-1'});
    expect(result).toHaveAttribute('target', '_blank');
    expect(result).toHaveTextContent('匹配正文');
    const [requestUrl, options] = fetchPublic.mock.calls[0];
    const request = new URL(requestUrl, window.location.origin);
    expect(request.pathname).toBe('/arte/article-public/search');
    expect(Object.fromEntries(request.searchParams)).toEqual({keyword: '指南'});
    expect(options).toMatchObject({credentials: 'omit', signal: expect.any(AbortSignal)});
    expect(search).not.toHaveBeenCalled();

    fireEvent.click(catalog.getByRole('button', {name: '继续查找'}));
    await catalog.findByRole('link', {name: '公开手册'});
    expect(fetchPublic.mock.calls[1][0]).toContain('cursor=next');
    fireEvent.click((await screen.findByText('Alpha')).closest('.ant-card')!);
    const editor = await screen.findByRole('region', {name: '文章详情'});
    expect(group).toHaveAttribute('aria-expanded', 'true');
    expect(input).toHaveValue('  指南  ');
    expect(result).toBeVisible();
    fireEvent.click(within(editor).getByRole('button', {name: '返回主页'}));
    expect(catalog.getByRole('link', {name: '公开手册'})).toBeVisible();

    fireEvent.change(input, {target: {value: '无结果'}});
    fireEvent.click(catalog.getByRole('button', {name: '搜索公开文章'}));
    expect(await catalog.findByText('没有匹配的公开文章')).toBeVisible();
    expect(catalog.queryByRole('link', {name: /公开说明/})).not.toBeInTheDocument();
  });

  it('shows recent public articles, isolates search filters and restores the list after reading', async () => {
    currentWorkspace = workspaces[0];
    list.mockResolvedValue({items: [article], nextCursor: null});
    search.mockResolvedValue({items: [{article}], nextCursor: null, scanLimited: false, mode: 'SQL'});
    const page = (id: string, title: string, nextCursor: string | null = null) => Response.json({
      items: [{publicationId: id, articleId: `item-${id}`, title, excerpt: '已发布正文'}],
      nextCursor,
      scanLimited: false,
    });
    const fetchPublic = vi.fn(async (url: string) => {
      const request = new URL(url, window.location.origin);
      if (request.pathname.endsWith('/recent')) return page('recent', '最近发布');
      if (request.searchParams.has('cursor')) return page('second', '第二页公开文章');
      return page('matched', '匹配的公开文章', 'next');
    });
    vi.stubGlobal('fetch', fetchPublic);
    render(<QueryClientProvider client={new QueryClient()}><ArticlePage/></QueryClientProvider>);
    await screen.findByText('Alpha');
    fireEvent.click(screen.getByRole('button', {name: '展开更多条件'}));
    const input = screen.getByPlaceholderText('搜索文章...');
    submit(input, '内部关键词');
    await waitFor(() => expect(search).toHaveBeenCalled());
    const priorSearches = search.mock.calls.length;
    fireEvent.click(screen.getByText('公开文章', {selector: '.ant-segmented-item-label'}));
    expect(await screen.findByText('最近发布')).toBeVisible();
    expect(screen.getByRole('button', {name: '选择工作空间'})).toBeDisabled();
    expect(screen.getByRole('checkbox', {name: '仅标题'})).toBeDisabled();
    expect(screen.getByRole('combobox', {name: '作者'})).toBeDisabled();
    const publicInput = screen.getByPlaceholderText('搜索文章...');
    expect(publicInput).toHaveValue('');
    submit(publicInput, '公开关键词');
    expect(publicInput).toHaveValue('公开关键词');
    await waitFor(() => expect(fetchPublic.mock.calls.map(([url]) => new URL(url, window.location.origin).searchParams.get('keyword')))
      .toContain('公开关键词'));
    const match = await screen.findByText('匹配的公开文章');
    fireEvent.click(screen.getByRole('button', {name: '继续查找'}));
    await screen.findByText('第二页公开文章');
    const request = new URL(fetchPublic.mock.calls[1][0], window.location.origin);
    expect(Object.fromEntries(request.searchParams)).toEqual({keyword: '公开关键词'});
    expect(search).toHaveBeenCalledTimes(priorSearches);

    const scroller = match.closest('.overflow-y-auto')!;
    scroller.scrollTop = 140;
    fireEvent.click(match);
    const reader = screen.getByTitle('公开文章阅读');
    const address = new URL(reader.getAttribute('src')!);
    expect(address.pathname).toBe('/article-read/index.html');
    expect(Object.fromEntries(address.searchParams)).toEqual({
      channel: 'publications',
      id: 'matched',
      article: 'item-matched'
    });
    expect(match).not.toBeVisible();
    scroller.scrollTop = 0;
    fireEvent.click(screen.getByRole('button', {name: '返回文章列表'}));
    expect(screen.getByPlaceholderText('搜索文章...')).toHaveValue('公开关键词');
    expect(screen.getByText('第二页公开文章')).toBeVisible();
    expect(scroller.scrollTop).toBe(140);

    fireEvent.change(screen.getByPlaceholderText('搜索文章...'), {target: {value: ''}});
    expect(await screen.findByText('最近发布')).toBeVisible();
    fireEvent.click(screen.getByText('全部', {selector: '.ant-segmented-item-label'}));
    expect(screen.getByPlaceholderText('搜索文章...')).toHaveValue('内部关键词');
    expect(screen.getByRole('button', {name: '选择工作空间'})).toBeEnabled();
    expect(screen.getByRole('checkbox', {name: '仅标题'})).toBeEnabled();
  });

  it('opens separately authorized folders and articles without rendering hidden ancestors', async () => {
    currentWorkspace = workspaces[0];
    list.mockResolvedValue({items: [article], nextCursor: null});
    const folder = {
      scope: otherArticle.scope,
      id: 'shared',
      parentId: null,
      name: '单独授权的目录',
      rank: 0,
      version: 1
    };
    const child = {...otherArticle, articleId: 'inside', title: '目录里的文章'};
    vi.mocked(listDetachedCatalog)
      .mockResolvedValueOnce({folders: [folder], articles: [], nextCursor: 'next'})
      .mockResolvedValueOnce({folders: [folder], articles: [otherArticle], nextCursor: null});
    vi.mocked(listFolders).mockImplementation(async (_scope, id) => ({
      folders: [],
      articles: id === folder.id ? [child] : []
    }));
    render(<QueryClientProvider client={new QueryClient()}><ArticlePage/></QueryClientProvider>);
    await screen.findByText('Alpha');
    fireEvent.click(within(screen.getByRole('complementary')).getByRole('button', {name: '目录'}));
    const catalog = within(screen.getByRole('navigation', {name: '目录'}));
    expect(listDetachedCatalog).not.toHaveBeenCalled();
    fireEvent.click(catalog.getByRole('button', {name: '分享与独立条目'}));
    const folderRow = await catalog.findByRole('button', {name: folder.name});
    fireEvent.mouseEnter(folderRow);
    expect(await screen.findByRole('tooltip')).toHaveTextContent(`分享与独立条目 / ${folder.name}`);
    fireEvent.mouseLeave(folderRow);
    fireEvent.click(folderRow);
    expect(await catalog.findByRole('button', {name: child.title})).toBeVisible();
    fireEvent.click(catalog.getByRole('button', {name: '下一页'}));
    const articleRow = await catalog.findByRole('button', {name: otherArticle.title});
    expect(listDetachedCatalog).toHaveBeenLastCalledWith('next', expect.any(AbortSignal));
    expect(catalog.getAllByRole('button', {name: folder.name})).toHaveLength(1);
    fireEvent.click(articleRow);
    const editor = await screen.findByRole('region', {name: '文章详情'});
    expect(within(editor).getByText('article-02 / tenant / space-b')).toBeInTheDocument();
    await waitFor(() => expect(articleRow).toHaveAttribute('aria-current', 'page'));
    fireEvent.click(within(editor).getByRole('button', {name: '返回主页'}));
    expect(folderRow).toHaveAttribute('aria-expanded', 'true');
  });

  it('follows the cursor across empty pages and passes the real scope and string ID on click', async () => {
    list.mockResolvedValueOnce({items: [], nextCursor: 'empty-page-cursor'})
      .mockResolvedValueOnce({items: [article, otherArticle], nextCursor: null});
    const select = mount();
    await waitFor(() => expect(visible).toBeDefined());
    expect(screen.queryByText('暂无文章')).not.toBeInTheDocument();
    act(() => visible?.());
    await screen.findByText('Beta');
    expect(screen.getAllByText('Example article summary')).toHaveLength(2);
    expect(list.mock.calls.map(([query]) => query)).toEqual([
      {workspaceFilters: [], limit: 40, cursor: undefined},
      {workspaceFilters: [], limit: 40, cursor: 'empty-page-cursor'},
    ]);
    fireEvent.click(screen.getByText('Beta'));
    expect(select).toHaveBeenCalledWith({scope: otherArticle.scope, articleId: otherArticle.articleId});
  });

  it('combines a submitted keyword and tag, renders a literal highlight and retains the matched node', async () => {
    currentWorkspace = workspaces[0];
    list.mockResolvedValue({items: [article], nextCursor: null});
    organized.mockResolvedValue({items: [otherArticle], nextCursor: null});
    search.mockResolvedValue({items: [{article, excerpt: 'Result a+b here', nodeId: 'node-3'}],
      nextCursor: null, scanLimited: false, mode: 'SQL'});
    const select = mount();
    await screen.findByText('Alpha');
    const keyword = screen.getByRole('searchbox');
    submit(keyword, ' a+b ');
    await waitFor(() => expect(search).toHaveBeenCalledWith(expect.objectContaining({
      workspaceFilters: [article.scope], keyword: 'a+b', tag: undefined,
    }), expect.any(AbortSignal)));
    expect((await screen.findByText('a+b')).tagName).toBe('MARK');
    fireEvent.click(screen.getByText('Alpha'));
    expect(select).toHaveBeenCalledWith({scope: article.scope, articleId: article.articleId, nodeId: 'node-3'});

    fireEvent.click(screen.getByRole('button', {name: '展开更多条件'}));
    expect(screen.getByRole('button', {name: '收起更多条件'})).toHaveAttribute('aria-expanded', 'true');
    const tag = screen.getByRole('textbox', {name: '输入标签名称'});
    submit(tag, ' research ');
    expect(screen.getAllByRole('searchbox')).toHaveLength(1);
    expect(search).toHaveBeenCalledTimes(1);
    fireEvent.click(screen.getByRole('button', {name: 'search'}));
    await waitFor(() => expect(search).toHaveBeenLastCalledWith(expect.objectContaining({
      keyword: 'a+b',
      tag: 'research'
    }), expect.any(AbortSignal)));
    fireEvent.change(screen.getByRole('searchbox'), {target: {value: ''}});
    await screen.findByText('Beta');
    expect(organized).toHaveBeenCalledWith(expect.objectContaining({workspaceFilters: [article.scope], limit: 10}), 'ALL', 'research', expect.any(AbortSignal));
    fireEvent.click(screen.getByRole('button', {name: '收起更多条件'}));
    expect(screen.queryByPlaceholderText('输入标签名称')).not.toBeInTheDocument();
    expect(await screen.findByText('Beta')).toBeInTheDocument();
    fireEvent.click(screen.getByRole('button', {name: '展开更多条件'}));
    expect(screen.getByPlaceholderText('输入标签名称')).toHaveValue('research');
  });

  it('submits and clears a tag with the main search when only organization is enabled', async () => {
    capability.mockResolvedValue({success: true, data: {capabilities: {writing: true, organization: true}}});
    list.mockResolvedValue({items: [article], nextCursor: null});
    organized.mockResolvedValue({items: [otherArticle], nextCursor: null});
    mount();
    await screen.findByText('Alpha');
    const mainSearch = screen.getByRole('searchbox');
    expect(mainSearch).toHaveAttribute('readonly');
    const searchButton = screen.getByRole('button', {name: 'search'});
    fireEvent.click(screen.getByRole('button', {name: '展开更多条件'}));
    const tag = screen.getByRole('textbox', {name: '输入标签名称'});
    fireEvent.change(tag, {target: {value: ' research '}});
    expect(organized).not.toHaveBeenCalled();
    fireEvent.click(searchButton);
    await screen.findByText('Beta');
    expect(organized).toHaveBeenLastCalledWith(expect.anything(), 'ALL', 'research', expect.any(AbortSignal));
    fireEvent.change(tag, {target: {value: ''}});
    expect(screen.getByText('Beta')).toBeInTheDocument();
    fireEvent.click(searchButton);
    await screen.findByText('Alpha');
  });

  it('refreshes the current tag filter after the article sidebar reports a save', async () => {
    currentWorkspace = workspaces[0];
    list.mockResolvedValue({items: [article], nextCursor: null});
    organized.mockResolvedValue({items: [article], nextCursor: null});
    render(<QueryClientProvider client={new QueryClient()}><ArticlePage/></QueryClientProvider>);
    await screen.findByText('Alpha');
    fireEvent.click(screen.getByRole('button', {name: '展开更多条件'}));
    fireEvent.change(screen.getByRole('textbox', {name: '输入标签名称'}), {target: {value: 'research'}});
    fireEvent.click(screen.getByRole('button', {name: 'search'}));
    await waitFor(() => expect(organized).toHaveBeenCalledTimes(1));
    fireEvent.click(await screen.findByText('Alpha'));
    const editor = within(await screen.findByRole('region', {name: '文章详情'}));
    organized.mockResolvedValue({items: [], nextCursor: null});
    fireEvent.click(editor.getByRole('button', {name: '通知标签已保存'}));
    await waitFor(() => expect(organized).toHaveBeenCalledTimes(2));
    expect(organized).toHaveBeenLastCalledWith(expect.anything(), 'ALL', 'research', expect.any(AbortSignal));
    fireEvent.click(editor.getByRole('button', {name: '返回主页'}));
    await waitFor(() => expect(screen.queryByText('Alpha')).not.toBeInTheDocument());
  });

  it('combines folder, author and an inclusive character range with both search modes', async () => {
    currentWorkspace = workspaces[0];
    capability.mockResolvedValue({
      success: true, data: {
        capabilities: {
          writing: true, keywordSearch: true, organization: true, esProjection: true, semanticSearch: true,
        }
      }
    });
    list.mockResolvedValue({items: [article], nextCursor: null});
    search.mockResolvedValue({items: [{article}], nextCursor: null, scanLimited: false, mode: 'INDEXED'});
    vi.mocked(listArticleAuthors).mockResolvedValue({
      items: [{value: 'stable-owner', label: '张三'}],
      nextCursor: null
    });
    const folder = {scope: article.scope, id: 'folder-01', parentId: null, name: '项目文档', rank: 0, version: 1};
    vi.mocked(listFolders).mockResolvedValueOnce({folders: [folder], articles: []})
      .mockResolvedValueOnce({folders: [], articles: []});
    mount();
    await screen.findByText('Alpha');
    const keyword = screen.getByRole('searchbox');
    fireEvent.click(screen.getByRole('button', {name: '展开更多条件'}));
    fireEvent.click(screen.getByRole('button', {name: '在此目录中搜索'}));
    fireEvent.click(await screen.findByRole('button', {name: '项目文档'}));
    fireEvent.click(within(screen.getByRole('dialog')).getByRole('button', {name: '在此目录中搜索'}));
    await waitFor(() => expect(search).toHaveBeenLastCalledWith(expect.objectContaining({
      workspaceFilters: [article.scope], keyword: '', mode: 'SQL', filters: {catalogId: folder.id},
    }), expect.any(AbortSignal)));

    fireEvent.mouseDown(screen.getByRole('combobox', {name: '作者'}));
    fireEvent.click(await screen.findByText('张三'));
    expect(listArticleAuthors).toHaveBeenCalledWith(expect.objectContaining({
      workspaceFilters: [article.scope], catalogId: folder.id,
    }), expect.any(AbortSignal));
    const minimum = screen.getByRole('spinbutton', {name: '最少字数'});
    const maximum = screen.getByRole('spinbutton', {name: '最多字数'});
    fireEvent.change(minimum, {target: {value: '0'}});
    fireEvent.blur(minimum);
    fireEvent.change(maximum, {target: {value: '1500'}});
    fireEvent.blur(maximum);
    const filters = {catalogId: folder.id, author: 'stable-owner', minCharacterCount: 0, maxCharacterCount: 1500};
    await waitFor(() => expect(search).toHaveBeenLastCalledWith(expect.objectContaining({filters}), expect.any(AbortSignal)));

    fireEvent.click(screen.getByRole('checkbox', {name: '相关性搜索'}));
    fireEvent.change(screen.getByRole('textbox', {name: '输入标签名称'}), {target: {value: '项目'}});
    submit(keyword, '计划');
    await waitFor(() => expect(search).toHaveBeenLastCalledWith(expect.objectContaining({
      keyword: '计划',
      tag: '项目',
      mode: 'HYBRID',
      filters
    }), expect.any(AbortSignal)));
    fireEvent.click(screen.getByRole('checkbox', {name: '仅标题'}));
    expect(screen.getByRole('checkbox', {name: '相关性搜索'})).toBeDisabled();
    await waitFor(() => expect(search).toHaveBeenLastCalledWith(expect.objectContaining({
      keyword: '计划', mode: 'INDEXED', titleOnly: true, filters,
    }), expect.any(AbortSignal)));
  });

  it('uses the folder path and revalidates the author before searching after a scope change', async () => {
    currentWorkspace = workspaces[0];
    list.mockResolvedValue({items: [article], nextCursor: null});
    search.mockResolvedValue({items: [{article}], nextCursor: null, scanLimited: false, mode: 'SQL'});
    const author = {value: 'stable-owner', label: '张三'};
    const authorPage = {items: [author], nextCursor: null};
    const oldValidation = Promise.withResolvers<typeof authorPage>();
    vi.mocked(listArticleAuthors).mockImplementation(query => {
      if (!query.author) return Promise.resolve(query.keyword ? authorPage : {...authorPage, items: []});
      if (query.catalogId) return Promise.resolve(authorPage);
      if (query.workspaceFilters.length === 2) return oldValidation.promise;
      return Promise.resolve({...authorPage, items: []});
    });
    const folder = {scope: article.scope, id: 'folder-01', parentId: null, name: '项目文档', rank: 0, version: 1};
    vi.mocked(listFolders).mockImplementation(async (_scope, parent) => ({
      folders: parent ? [] : [folder],
      articles: []
    }));
    mount();
    await screen.findByText('Alpha');
    fireEvent.click(screen.getByRole('button', {name: '展开更多条件'}));
    const input = screen.getByRole('combobox', {name: '作者'});
    fireEvent.mouseDown(input);
    fireEvent.change(input, {target: {value: '张'}});
    fireEvent.click(await screen.findByText('张三'));
    expect(listArticleAuthors).toHaveBeenCalledWith(expect.objectContaining({
      workspaceFilters: [article.scope], keyword: '张',
    }), expect.any(AbortSignal));

    fireEvent.click(screen.getByRole('button', {name: '在此目录中搜索'}));
    fireEvent.click(await screen.findByRole('button', {name: '项目文档'}));
    fireEvent.click(within(screen.getByRole('dialog')).getByRole('button', {name: '在此目录中搜索'}));
    expect(screen.getByText('搜索范围：空间 A / 项目文档（仅直属文章）')).toBeInTheDocument();
    await waitFor(() => expect(search).toHaveBeenLastCalledWith(expect.objectContaining({
      workspaceFilters: [article.scope], filters: {catalogId: folder.id, author: author.value},
    }), expect.any(AbortSignal)));

    fireEvent.click(screen.getByRole('button', {name: '选择工作空间'}));
    fireEvent.click(await screen.findByRole('menuitemcheckbox', {name: '空间 B'}));
    fireEvent.click(screen.getByRole('button', {name: '清除目录'}));
    await waitFor(() => expect(listArticleAuthors).toHaveBeenLastCalledWith(expect.objectContaining({
      workspaceFilters: [article.scope, otherArticle.scope], catalogId: undefined, author: author.value,
    }), expect.any(AbortSignal)));
    expect(search).not.toHaveBeenCalledWith(expect.objectContaining({
      workspaceFilters: [article.scope, otherArticle.scope],
    }), expect.any(AbortSignal));

    if (!screen.queryByRole('menuitemcheckbox', {name: '空间 A'})) {
      fireEvent.click(screen.getByRole('button', {name: '选择工作空间'}));
    }
    fireEvent.click(await screen.findByRole('menuitemcheckbox', {name: '空间 A'}));
    expect(await screen.findByText('原作者在当前范围内没有可读文章，已清除作者筛选。')).toBeInTheDocument();
    await act(async () => oldValidation.resolve(authorPage));
    expect(screen.getByText('作者', {selector: '.ant-select-placeholder'})).toBeInTheDocument();
    expect(list).toHaveBeenLastCalledWith(expect.objectContaining({
      workspaceFilters: [otherArticle.scope],
    }), expect.any(AbortSignal));
  });

  it('clears an out-of-scope directory and restores the remaining workspace selection', async () => {
    currentWorkspace = workspaces[0];
    list.mockResolvedValue({items: [article], nextCursor: null});
    search.mockResolvedValue({items: [{article}], nextCursor: null, scanLimited: false, mode: 'SQL'});
    const folder = {scope: article.scope, id: 'folder-01', parentId: null, name: '项目文档', rank: 0, version: 1};
    vi.mocked(listFolders).mockImplementation(async (_scope, parent) => ({
      folders: parent ? [] : [folder],
      articles: []
    }));
    mount();
    await screen.findByText('Alpha');
    fireEvent.click(screen.getByRole('button', {name: '展开更多条件'}));
    fireEvent.click(screen.getByRole('button', {name: '在此目录中搜索'}));
    fireEvent.click(await screen.findByRole('button', {name: '项目文档'}));
    fireEvent.click(within(screen.getByRole('dialog')).getByRole('button', {name: '在此目录中搜索'}));
    await waitFor(() => expect(search).toHaveBeenCalled());
    fireEvent.click(screen.getByRole('button', {name: '选择工作空间'}));
    fireEvent.click(await screen.findByRole('menuitemcheckbox', {name: '空间 B'}));
    fireEvent.click(screen.getByRole('menuitemcheckbox', {name: '空间 A'}));
    expect(await screen.findByText('原目录不在所选空间内，已清除目录筛选。')).toBeInTheDocument();
    expect(screen.queryByText('搜索范围：空间 A / 项目文档（仅直属文章）')).not.toBeInTheDocument();
    await waitFor(() => expect(list).toHaveBeenLastCalledWith(expect.objectContaining({
      workspaceFilters: [otherArticle.scope],
    }), expect.any(AbortSignal)));
  });

  it('filters list and search by multiple spaces and clears back to all readable articles', async () => {
    currentWorkspace = workspaces[0];
    list.mockResolvedValueOnce({items: [article], nextCursor: 'space-a-cursor'})
      .mockResolvedValueOnce({items: [article, otherArticle], nextCursor: null})
      .mockResolvedValueOnce({items: [otherArticle], nextCursor: null});
    search.mockResolvedValueOnce({items: [{article: otherArticle}], nextCursor: 'space-b-search', scanLimited: false, mode: 'SQL'})
      .mockResolvedValueOnce({items: [{article}, {article: otherArticle}], nextCursor: null, scanLimited: false, mode: 'SQL'});
    mount();
    const trigger = screen.getByRole('button', {name: '选择工作空间'});
    const createButton = screen.getByRole('button', {name: '新建文章'});
    const keyword = await screen.findByRole('searchbox');
    expect(trigger.compareDocumentPosition(keyword) & Node.DOCUMENT_POSITION_FOLLOWING).toBeTruthy();
    await screen.findByText('Alpha');
    fireEvent.click(trigger);
    fireEvent.click(await screen.findByRole('menuitemcheckbox', {name: '空间 B'}));
    await screen.findByText('Beta');
    expect(screen.getByText('Alpha')).toBeInTheDocument();
    expect(createButton).toBeDisabled();
    expect(list).toHaveBeenLastCalledWith({workspaceFilters: [article.scope, otherArticle.scope], limit: 40, cursor: undefined}, expect.any(AbortSignal));
    expect(screen.getByRole('menuitemcheckbox', {name: '空间 B'})).toHaveAttribute('aria-checked', 'true');
    fireEvent.click(screen.getByRole('menuitemcheckbox', {name: '空间 A'}));
    await screen.findByText('Beta');
    expect(screen.queryByText('Alpha')).not.toBeInTheDocument();
    expect(list).toHaveBeenLastCalledWith({workspaceFilters: [otherArticle.scope], limit: 40, cursor: undefined}, expect.any(AbortSignal));

    fireEvent.click(trigger);
    submit(keyword, 'match');
    await waitFor(() => expect(search).toHaveBeenCalledWith(expect.objectContaining({
      workspaceFilters: [otherArticle.scope], keyword: 'match', cursor: undefined,
    }), expect.any(AbortSignal)));
    await screen.findByText('Beta');
    fireEvent.click(trigger);
    await screen.findByRole('menuitemcheckbox', {name: '空间 B'});
    expect(screen.queryByRole('menuitem', {name: '清空工作空间筛选'})).not.toBeInTheDocument();
    fireEvent.click(screen.getByRole('button', {name: '清空工作空间筛选'}));
    await screen.findByText('Alpha');
    expect(keyword).toHaveValue('match');
    expect(screen.getByText('Beta')).toBeInTheDocument();
    expect(trigger).toHaveTextContent('全部空间');
    expect(trigger).toHaveAttribute('aria-expanded', 'false');
    expect(createButton).toBeDisabled();
    expect(selectWorkspace).not.toHaveBeenCalled();
    expect(search).toHaveBeenLastCalledWith(expect.objectContaining({
      workspaceFilters: [], keyword: 'match', cursor: undefined,
    }), expect.any(AbortSignal));
  });

  it('creates a blank article in the selected workspace, calls the success hook and refreshes the list', async () => {
    list.mockResolvedValue({items: [], nextCursor: null});
    let complete!: (receipt: typeof creationReceipt) => void;
    create.mockImplementationOnce(() => new Promise(resolve => { complete = resolve; }));
    const onCreated = vi.fn();
    mount(onCreated);
    const button = screen.getByRole('button', {name: '新建文章'});
    expect(button).toBeDisabled();
    await screen.findByText('暂无文章');
    expect(button.compareDocumentPosition(screen.getByRole('searchbox')) & Node.DOCUMENT_POSITION_FOLLOWING).toBeTruthy();
    fireEvent.click(screen.getByRole('button', {name: '选择工作空间'}));
    fireEvent.click(await screen.findByRole('menuitemcheckbox', {name: '空间 B'}));
    await waitFor(() => expect(button).toBeEnabled());
    await waitFor(() => expect(list).toHaveBeenLastCalledWith(expect.objectContaining({workspaceFilters: [otherArticle.scope]}), expect.any(AbortSignal)));
    fireEvent.click(button);
    fireEvent.click(button);
    expect(create).toHaveBeenCalledExactlyOnceWith(otherArticle.scope, '', {
      schemaVersion: 'article-tiptap-v1',
      json: {type: 'doc', content: [{type: 'paragraph', attrs: {nodeId: expect.any(String)}}]},
    }, expect.any(String));
    list.mockResolvedValue({items: [otherArticle], nextCursor: null});
    await act(async () => complete(creationReceipt));
    expect(onCreated).toHaveBeenCalledExactlyOnceWith({scope: otherArticle.scope, articleId: otherArticle.articleId});
    await screen.findByText('Beta');
  });

  it('retries an unconfirmed creation with the original request after remounting', async () => {
    currentWorkspace = workspaces[1];
    list.mockResolvedValue({items: [], nextCursor: null});
    create.mockRejectedValueOnce(new TypeError('connection lost')).mockResolvedValueOnce(creationReceipt);
    mount();
    await screen.findByText('暂无文章');
    fireEvent.click(screen.getByRole('button', {name: '新建文章'}));
    await waitFor(() => expect(toast.error).toHaveBeenCalledWith(expect.stringContaining('重试原请求')));
    cleanup();

    const onCreated = vi.fn();
    mount(onCreated);
    await screen.findByText('暂无文章');
    fireEvent.click(screen.getByRole('button', {name: '新建文章'}));
    await waitFor(() => expect(onCreated).toHaveBeenCalledTimes(1));
    expect(create.mock.calls).toEqual([create.mock.calls[0], create.mock.calls[0]]);
  });

  it('places the five article views before the search row and scopes list and keyword requests by view', async () => {
    currentWorkspace = workspaces[0];
    list.mockResolvedValue({items: [article], nextCursor: null});
    organized.mockResolvedValue({items: [article], nextCursor: null});
    search.mockResolvedValue({items: [{article}], nextCursor: null, scanLimited: false, mode: 'SQL'});
    mount();
    await screen.findByText('Alpha');
    const views = ['全部', '我的创建', '与我共享', '最近阅读', '收藏'].map(name => screen.getByRole('radio', {name}));
    const keyword = screen.getByRole('searchbox');
    const controls = [screen.getByRole('button', {name: '选择工作空间'}), ...views,
      screen.getByRole('button', {name: '展开更多条件'}), screen.getByRole('button', {name: '从模板创建'}),
      screen.getByRole('button', {name: '新建文章'}), keyword];
    controls.slice(1).forEach((item, index) => {
      expect(controls[index].compareDocumentPosition(item) & Node.DOCUMENT_POSITION_FOLLOWING).toBeTruthy();
    });
    expect(views[0]).toBeChecked();
    fireEvent.click(views[1]);
    await waitFor(() => expect(organized).toHaveBeenCalledWith({workspaceFilters: [article.scope], limit: 40, cursor: undefined},
      'CREATED', undefined, expect.any(AbortSignal)));
    submit(keyword, 'match');
    await waitFor(() => expect(search).toHaveBeenLastCalledWith(expect.objectContaining({
      workspaceFilters: [article.scope], keyword: 'match', view: 'CREATED', cursor: undefined,
    }), expect.any(AbortSignal)));
    fireEvent.click(views[4]);
    await waitFor(() => expect(search).toHaveBeenLastCalledWith(expect.objectContaining({
      workspaceFilters: [article.scope], keyword: 'match', view: 'FAVORITES', cursor: undefined,
    }), expect.any(AbortSignal)));
    expect(keyword).toHaveValue('match');
  });

  it('opens templates for the selected workspace and forwards the created article', async () => {
    currentWorkspace = workspaces[1];
    list.mockResolvedValue({items: [], nextCursor: null});
    vi.mocked(getWritingSession).mockResolvedValue({success: true, data: {subjectId: 'article-subject'}});
    const onCreated = vi.fn();
    mount(onCreated);
    await screen.findByText('暂无文章');
    expect(getWritingSession).not.toHaveBeenCalled();
    fireEvent.click(screen.getByRole('button', {name: '从模板创建'}));
    fireEvent.click(await screen.findByRole('button', {name: 'article-subject / space-b'}));
    expect(onCreated).toHaveBeenCalledExactlyOnceWith({scope: otherArticle.scope, articleId: 'template-article'});
    expect(screen.queryByRole('button', {name: 'article-subject / space-b'})).not.toBeInTheDocument();
    await waitFor(() => expect(list).toHaveBeenCalledTimes(2));
  });

  it('reuses the import preview and commit flow before template creation', async () => {
    currentWorkspace = workspaces[1];
    capability.mockResolvedValue({
      success: true, data: {
        capabilities: {
          writing: true, governance: true, collaboration: true,
        }
      }
    });
    list.mockResolvedValue({items: [], nextCursor: null});
    vi.mocked(previewImport).mockResolvedValue({
      digest: 'preview-digest',
      title: '导入文章',
      canonicalJson: JSON.stringify({
        type: 'doc',
        content: [{type: 'paragraph', content: [{type: 'text', text: '预览正文'}]}]
      }),
      warnings: [],
      attachmentCount: 0,
    });
    vi.mocked(commitImport).mockResolvedValue(creationReceipt);
    const onCreated = vi.fn();
    mount(onCreated);
    await screen.findByText('暂无文章');
    const importButton = screen.getByRole('button', {name: '导入'});
    const templateButton = screen.getByRole('button', {name: '从模板创建'});
    expect(importButton.compareDocumentPosition(templateButton) & Node.DOCUMENT_POSITION_FOLLOWING).toBeTruthy();
    fireEvent.click(importButton);
    expect(await screen.findByText('导入文章 · 空间 B')).toBeInTheDocument();
    const fileInput = screen.getByLabelText('选择导入文件');
    const openPicker = vi.spyOn(fileInput, 'click');
    expect(screen.getByText('未选择任何文件')).toBeInTheDocument();
    fireEvent.click(screen.getByRole('button', {name: '选择文件'}));
    expect(openPicker).toHaveBeenCalledOnce();
    const file = new File(['article package'], 'notes.zip', {type: 'application/zip'});
    fireEvent.change(fileInput, {target: {files: [file]}});
    expect(screen.getByText('notes.zip')).toBeInTheDocument();
    fireEvent.click(screen.getByRole('button', {name: '校验并预览'}));
    expect(await screen.findByText('预览正文')).toBeInTheDocument();
    expect(previewImport).toHaveBeenCalledWith(otherArticle.scope, file, 'ZIP');
    expect(commitImport).not.toHaveBeenCalled();
    fireEvent.change(screen.getByRole('textbox', {name: '导入文章标题'}), {target: {value: '导入笔记'}});
    fireEvent.click(screen.getByRole('button', {name: '确认导入'}));
    await waitFor(() => expect(onCreated).toHaveBeenCalledExactlyOnceWith({
      scope: otherArticle.scope, articleId: otherArticle.articleId,
    }));
    expect(commitImport).toHaveBeenCalledWith(otherArticle.scope, file, 'ZIP', 'preview-digest', '导入笔记', expect.any(String));
    await waitFor(() => expect(list).toHaveBeenCalledTimes(2));
  });

  it('uploads a Markdown ZIP for preview and confirms it using the staging ID', async () => {
    const scope = article.scope;
    const close = vi.fn();
    const onOpen = vi.fn();
    vi.mocked(previewMarkdownArchive).mockResolvedValue({
      uploadId: 'staged-archive', digest: 'zip-digest', paths: ['folder/article.md'], warnings: [], attachmentCount: 1, reviews: [],
    });
    vi.mocked(importMarkdownArchive).mockResolvedValue({
      ...creationReceipt, value: {articles: [{path: 'folder/article.md', articleId: 'imported-article'}]},
    });
    render(<ArticleWorkspaceCollaboration kind="import" scope={scope} close={close} onOpen={onOpen}/>);
    fireEvent.mouseDown(screen.getByRole('combobox'));
    fireEvent.click(await screen.findByText('批量 Markdown（ZIP）'));
    const file = new File(['archive'], 'notes.zip', {type: 'application/zip'});
    fireEvent.change(screen.getByLabelText('选择导入文件'), {target: {files: [file]}});
    fireEvent.click(screen.getByRole('button', {name: '校验并预览'}));
    const confirm = await screen.findByRole('button', {name: '确认批量导入'});
    expect(previewMarkdownArchive).toHaveBeenCalledExactlyOnceWith(scope, file, expect.any(AbortSignal));
    expect(importMarkdownArchive).not.toHaveBeenCalled();
    fireEvent.click(confirm);
    fireEvent.click(await screen.findByRole('button', {name: 'folder/article.md'}));
    expect(importMarkdownArchive).toHaveBeenCalledExactlyOnceWith(scope, 'staged-archive', 'zip-digest', expect.any(String), false);
    expect(onOpen).toHaveBeenCalledExactlyOnceWith('imported-article');
    expect(cancelMarkdownArchive).not.toHaveBeenCalled();
  });

  it('discards the staged ZIP when the import panel closes before confirmation', async () => {
    const scope = article.scope;
    vi.mocked(previewMarkdownArchive).mockResolvedValue({
      uploadId: 'cancelled-archive', digest: 'zip-digest', paths: ['article.md'], warnings: [], attachmentCount: 0, reviews: [],
    });
    const {unmount} = render(<ArticleWorkspaceCollaboration kind="import" scope={scope} close={vi.fn()}
                                                            onOpen={vi.fn()}/>);
    fireEvent.mouseDown(screen.getByRole('combobox'));
    fireEvent.click(await screen.findByText('批量 Markdown（ZIP）'));
    fireEvent.change(screen.getByLabelText('选择导入文件'), {
      target: {files: [new File(['archive'], 'notes.zip', {type: 'application/zip'})]},
    });
    fireEvent.click(screen.getByRole('button', {name: '校验并预览'}));
    await screen.findByRole('button', {name: '确认批量导入'});
    unmount();
    expect(cancelMarkdownArchive).toHaveBeenCalledExactlyOnceWith(scope, 'cancelled-archive');
  });

  it.each([false, true])('shows located ZIP review issues and only submits explicit compatibility (blocked=%s)', async blocked => {
    const scope = article.scope;
    vi.mocked(previewMarkdownArchive).mockResolvedValue({
      uploadId: 'reviewed-archive', digest: 'review-digest', paths: blocked ? [] : ['folder/article.md'],
      warnings: [], attachmentCount: 0,
      reviews: [{
        path: 'folder/article.md', repairedCount: 0, compatibilityCount: blocked ? 0 : 1, blockingCount: blocked ? 1 : 0,
        issues: [{
          kind: blocked ? 'BLOCKING' : 'COMPATIBLE', code: 'SOURCE_ISSUE', line: 12, endLine: 12,
          message: '需要检查原始图片', source: '![图](img/missing.png)', resource: 'img/missing.png',
        }],
      }],
    });
    vi.mocked(importMarkdownArchive).mockResolvedValue({
      ...creationReceipt, value: {articles: [{path: 'folder/article.md', articleId: 'imported-article'}]},
    });
    render(<ArticleWorkspaceCollaboration kind="import" scope={scope} close={vi.fn()} onOpen={vi.fn()}/>);
    fireEvent.mouseDown(screen.getByRole('combobox'));
    fireEvent.click(await screen.findByText('批量 Markdown（ZIP）'));
    fireEvent.change(screen.getByLabelText('选择导入文件'), {
      target: {files: [new File(['archive'], 'notes.zip', {type: 'application/zip'})]},
    });
    fireEvent.click(screen.getByRole('button', {name: '校验并预览'}));
    expect(await screen.findByText('需要检查原始图片')).toBeVisible();
    expect(screen.getByText(/第 12 行/)).toBeVisible();
    expect(screen.getByText('![图](img/missing.png)')).toBeVisible();
    expect(importMarkdownArchive).not.toHaveBeenCalled();
    if (blocked) {
      expect(screen.getByText('请处理需要调整的文件并替换 ZIP')).toBeVisible();
      expect(screen.queryByRole('button', {name: /确认批量导入|按兼容方式导入/})).not.toBeInTheDocument();
    } else {
      fireEvent.click(screen.getByRole('button', {name: '按兼容方式导入 1 篇'}));
      expect(await screen.findByText('已导入 1 篇文章')).toBeVisible();
      expect(importMarkdownArchive).toHaveBeenCalledExactlyOnceWith(scope, 'reviewed-archive', 'review-digest',
        expect.any(String), true);
    }
  });

  it('asks for an import destination when the list is searching all workspaces', async () => {
    capability.mockResolvedValue({success: true, data: {capabilities: {writing: true, collaboration: true}}});
    list.mockResolvedValue({items: [], nextCursor: null});
    mount();
    await screen.findByText('暂无文章');
    fireEvent.click(screen.getByRole('button', {name: '导入'}));
    const chooser = await screen.findByRole('combobox', {name: '选择导入目标工作空间'});
    fireEvent.mouseDown(chooser);
    fireEvent.click(await screen.findByText('空间 B'));
    fireEvent.click(screen.getByRole('button', {name: '确认选择'}));
    expect(await screen.findByText('导入文章 · 空间 B')).toBeInTheDocument();
    expect(screen.getByRole('button', {name: '选择工作空间'})).toHaveTextContent('全部空间');
  });
});
