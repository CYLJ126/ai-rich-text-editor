import {cleanup, fireEvent, render, screen, waitFor} from '@testing-library/react';
import {afterEach, expect, it, vi} from 'vitest';
import type {ImportTask} from '@/services/arte-article/importTasks';
import {
  cancelImportTask,
  confirmImportTask,
  getImportTask,
  listImportTasks,
  reviewImportTask,
} from '@/services/arte-article/importTasks';
import {DistributedMarkdownImport} from './DistributedMarkdownImport';

vi.mock('@/services/arte-article/importTasks', () => ({
  listImportTasks: vi.fn(),
  getImportTask: vi.fn(),
  reviewImportTask: vi.fn(),
  confirmImportTask: vi.fn(),
  cancelImportTask: vi.fn(),
}));
vi.mock('./ArticleDiscussionPanel', () => ({errorText: (error: Error) => error.message}));

afterEach(() => {
  cleanup();
  vi.clearAllMocks();
});

it('recovers a preview, confirms it after reopening, and restores the finished result without cancelling', async () => {
  const scope = {tenantId: 'tenant', workspaceId: 'space'};
  const preview: ImportTask = {
    id: 'import-task',
    state: 'PREVIEW_READY',
    actions: ['VIEW_REVIEW', 'CONFIRM', 'CANCEL'],
    createdAt: '2026-12-16T08:00:00Z',
    fileName: 'example.zip',
    size: 20,
    preview: {
      planVersion: 1,
      planSha256: 'a'.repeat(64),
      articleCount: 1,
      attachmentCount: 0,
      compatibleArticleCount: 1,
      repairedIssueCount: 0,
      blockingIssueCount: 0,
      allowedModes: ['COMPATIBLE'],
    },
  };
  vi.mocked(listImportTasks).mockResolvedValue({items: [preview], accepting: true});
  vi.mocked(getImportTask).mockResolvedValue(preview);
  vi.mocked(reviewImportTask).mockResolvedValue({reviews: [], warnings: []});
  const onOpen = vi.fn();

  const first = render(<DistributedMarkdownImport scope={scope} startInHistory onOpen={onOpen}/>);
  fireEvent.click(await screen.findByRole('button', {name: /example.zip/}));
  await waitFor(() => expect(screen.getByRole('button', {name: /按兼容方式导入 1 篇/})).not.toHaveClass('ant-btn-loading'));
  first.unmount();
  expect(cancelImportTask).not.toHaveBeenCalled();

  const pending: ImportTask = {...preview, state: 'IMPORT_PENDING', actions: ['CANCEL']};
  vi.mocked(confirmImportTask).mockResolvedValue(pending);
  const second = render(<DistributedMarkdownImport scope={scope} startInHistory onOpen={onOpen}/>);
  fireEvent.click(await screen.findByRole('button', {name: /example.zip/}));
  await waitFor(() => expect(screen.getByRole('button', {name: /按兼容方式导入 1 篇/})).not.toHaveClass('ant-btn-loading'));
  fireEvent.click(screen.getByRole('button', {name: /按兼容方式导入 1 篇/}));
  await screen.findByText('等待导入');
  expect(confirmImportTask).toHaveBeenCalledWith(preview, 'COMPATIBLE');
  second.unmount();

  const result: ImportTask = {...preview, state: 'SUCCEEDED', actions: [], result: {
    articles: [{path: 'note.md', articleId: 'article-01'}],
  }};
  vi.mocked(listImportTasks).mockResolvedValue({items: [result], accepting: true});
  vi.mocked(getImportTask).mockResolvedValue(result);
  render(<DistributedMarkdownImport scope={scope} startInHistory onOpen={onOpen}/>);
  fireEvent.click(await screen.findByRole('button', {name: /example.zip/}));
  fireEvent.click(await screen.findByRole('button', {name: 'note.md'}));
  expect(onOpen).toHaveBeenCalledWith('article-01');
  expect(cancelImportTask).not.toHaveBeenCalled();
});
