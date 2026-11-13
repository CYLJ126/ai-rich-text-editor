import {QueryClient, QueryClientProvider} from '@tanstack/react-query';
import {act, cleanup, fireEvent, render, screen, waitFor} from '@testing-library/react';
import {afterEach, beforeEach, describe, expect, it, vi} from 'vitest';
import LegacyArticleRedirect from '@/pages/Writing/BasicWriting';
import {listOrganizedArticles} from '@/services/arte-article/organization';
import {searchArticles} from '@/services/arte-article/search';
import {type ArticleSummary, getWritingCapabilities, listWritingArticles} from '@/services/arte-article/writing';
import ArticleHome from './ArticleHome';

vi.mock('@umijs/max', () => ({
  request: vi.fn(),
  useLocation: () => ({search: '?articleId=article-01', hash: '#node-3'}),
  Navigate: ({to, replace}: {to: {pathname: string; search: string; hash: string}; replace: boolean}) =>
    <output data-replace={replace}>{to.pathname}{to.search}{to.hash}</output>,
}));
vi.mock('@/services/arte-article/organization', () => ({listOrganizedArticles: vi.fn()}));
vi.mock('@/services/arte-article/search', () => ({searchArticles: vi.fn()}));
vi.mock('@/services/arte-article/writing', () => ({
  getWritingCapabilities: vi.fn(),
  listWritingArticles: vi.fn(),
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
const capability = vi.mocked(getWritingCapabilities);
const list = vi.mocked(listWritingArticles);
const organized = vi.mocked(listOrganizedArticles);
const search = vi.mocked(searchArticles);

function mount() {
  const select = vi.fn();
  const client = new QueryClient();
  render(<QueryClientProvider client={client}><ArticleHome userId="owner" onArticleSelect={select}/></QueryClientProvider>);
  return select;
}

function submit(input: HTMLElement, value: string) {
  fireEvent.change(input, {target: {value}});
  fireEvent.keyDown(input, {key: 'Enter', code: 'Enter', keyCode: 13});
}

it('passes legacy bookmark parameters to the new route and replaces the old location', () => {
  const view = render(<LegacyArticleRedirect/>);
  expect(view.getByText('/Article?articleId=article-01#node-3')).toHaveAttribute('data-replace', 'true');
});

describe('Article home', () => {
  let visible: (() => void) | undefined;
  beforeEach(() => {
    vi.resetAllMocks();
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
      data: {capabilities: {writing: true, keywordSearch: true, organization: true}},
    });
  });
  afterEach(() => {
    cleanup();
    vi.unstubAllGlobals();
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
    list.mockResolvedValue({items: [article], nextCursor: null});
    organized.mockResolvedValue({items: [otherArticle], nextCursor: null});
    search.mockResolvedValue({items: [{article, excerpt: 'Result a+b here', nodeId: 'node-3'}],
      nextCursor: null, scanLimited: false, mode: 'SQL'});
    const select = mount();
    await screen.findByText('Alpha');
    const keyword = screen.getByRole('searchbox');
    submit(keyword, ' a+b ');
    await waitFor(() => expect(search).toHaveBeenCalledWith(expect.objectContaining({keyword: 'a+b', tag: undefined}), expect.any(AbortSignal)));
    expect((await screen.findByText('a+b')).tagName).toBe('MARK');
    fireEvent.click(screen.getByText('Alpha'));
    expect(select).toHaveBeenCalledWith({scope: article.scope, articleId: article.articleId, nodeId: 'node-3'});

    fireEvent.click(screen.getByRole('button', {name: /展开/}));
    submit(screen.getByPlaceholderText('输入标签名称'), ' research ');
    await waitFor(() => expect(search).toHaveBeenCalledWith(expect.objectContaining({keyword: 'a+b', tag: 'research'}), expect.any(AbortSignal)));
    fireEvent.change(keyword, {target: {value: ''}});
    await screen.findByText('Beta');
    expect(organized).toHaveBeenCalledWith(expect.objectContaining({workspaceFilters: [], limit: 10}), 'ALL', 'research', expect.any(AbortSignal));
    fireEvent.click(screen.getByRole('button', {name: /收起/}));
    await screen.findByText('Alpha');
  });
});
