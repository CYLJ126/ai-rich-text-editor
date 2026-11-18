import {cleanup, fireEvent, render, screen, waitFor} from '@testing-library/react';
import type {ReactNode} from 'react';
import {afterEach, beforeEach, expect, it, vi} from 'vitest';
import {currentAiCredential} from '@/services/arte-ai/request';
import {getWritingCapabilities, getWritingSession} from '@/services/arte-article/writing';
import ArticleWritingEntry from './ArticleWritingEntry';

vi.mock('@/services/arte-ai/request', () => ({currentAiCredential: vi.fn()}));
vi.mock('@/services/arte-article/writing', () => ({
  getWritingCapabilities: vi.fn(),
  getWritingSession: vi.fn(),
}));
vi.mock('./ArticleWritingPage', () => ({
  default: ({subjectId, aiWriting}: { subjectId: string; aiWriting: boolean }) =>
    <div data-testid="writing-page">{subjectId}:{String(aiWriting)}</div>,
}));
vi.mock('@/components/Article/ArticleSidebarLayout', () => ({
  ArticleSidebarLayout: ({children}: { children: ReactNode }) => children,
}));

beforeEach(() => {
  vi.resetAllMocks();
  vi.mocked(currentAiCredential).mockReturnValue('credential');
});
afterEach(cleanup);

it.each(['123', '9007199254740993', 'article-uuid'])('shows a disabled workbench for article %s and preserves home filters', async articleId => {
  vi.mocked(getWritingCapabilities).mockResolvedValue({success: true, data: {capabilities: {writing: false}}});
  const setParams = vi.fn();
  const params = new URLSearchParams({articleId, aiConversation: 'conversation', node: 'node', tagId: 'tag'});
  render(<ArticleWritingEntry identity="owner" router={{params, setParams, hash: '#section'}}/>);

  expect(await screen.findByText('文章工作台未启用')).toBeInTheDocument();
  expect(getWritingSession).not.toHaveBeenCalled();
  expect(screen.queryByTestId('writing-page')).not.toBeInTheDocument();
  fireEvent.click(screen.getByRole('button', {name: '返回主页'}));
  expect(setParams).toHaveBeenCalledOnce();
  expect(setParams.mock.calls[0][0].toString()).toBe('tagId=tag');
  expect(setParams.mock.calls[0][1]).toEqual({replace: true});
  expect(params.get('articleId')).toBe(articleId);
});

it('shows the disabled state on the workbench home without a redundant back action', async () => {
  vi.mocked(getWritingCapabilities).mockResolvedValue({success: true, data: {capabilities: {writing: false}}});
  render(<ArticleWritingEntry router={{params: new URLSearchParams(), setParams: vi.fn(), hash: ''}}/>);
  expect(await screen.findByText('文章工作台未启用')).toBeInTheDocument();
  expect(screen.queryByRole('button', {name: '返回主页'})).not.toBeInTheDocument();
  expect(getWritingSession).not.toHaveBeenCalled();
});

it('opens the current writing page using the authenticated session and capabilities', async () => {
  vi.mocked(getWritingCapabilities).mockResolvedValue({
    success: true,
    data: {capabilities: {writing: true, aiWriting: true}}
  });
  vi.mocked(getWritingSession).mockResolvedValue({success: true, data: {subjectId: 'subject', loginName: 'writer'}});
  render(<ArticleWritingEntry
    router={{params: new URLSearchParams({articleId: 'article'}), setParams: vi.fn(), hash: ''}}/>);
  expect(await screen.findByTestId('writing-page')).toHaveTextContent('subject:true');
  expect(screen.queryByText('文章工作台未启用')).not.toBeInTheDocument();
});

it('distinguishes a failed capability lookup from a disabled workbench and allows retry', async () => {
  vi.mocked(getWritingCapabilities)
    .mockRejectedValueOnce(new Error('Network unavailable'))
    .mockResolvedValueOnce({success: true, data: {capabilities: {writing: true}}});
  vi.mocked(getWritingSession).mockResolvedValue({success: true, data: {subjectId: 'subject'}});
  render(<ArticleWritingEntry router={{params: new URLSearchParams(), setParams: vi.fn(), hash: ''}}/>);
  expect(await screen.findByText('无法读取文章工作台状态')).toBeInTheDocument();
  expect(screen.queryByText('文章工作台未启用')).not.toBeInTheDocument();
  fireEvent.click(screen.getByRole('button', {name: /重\s*试/}));
  await waitFor(() => expect(screen.getByTestId('writing-page')).toHaveTextContent('subject:false'));
});
