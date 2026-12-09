import {cleanup, fireEvent, render, screen, waitFor, within} from '@testing-library/react';
import {afterEach, expect, it, vi} from 'vitest';
import {collaborationWrite, type ExportJob} from '@/services/arte-article/collaboration';
import {articlePost} from '@/services/arte-article/writing';
import {articleExportFileName, exportPdf} from '@/utils/fileUtil';
import {ArticleExportPanel} from './ArticleExportPanel';

vi.mock('@/services/arte-article/collaboration', async original => ({
  ...await original<typeof import('@/services/arte-article/collaboration')>(),
  collaborationWrite: vi.fn(),
}));
vi.mock('@/services/arte-article/writing', async original => ({
  ...await original<typeof import('@/services/arte-article/writing')>(), articlePost: vi.fn(),
}));
vi.mock('@/services/arte-ai/request', async original => ({
  ...await original<typeof import('@/services/arte-ai/request')>(), currentAiCredential: () => 'test',
}));

afterEach(() => {
  cleanup();
  vi.restoreAllMocks();
  vi.unstubAllGlobals();
});

it('downloads the named Markdown only after the current export is ready', async () => {
  const target = {scope: {tenantId: 't', workspaceId: 'w'}, articleId: 'article'};
  const pending: ExportJob = {id: 'job', revisionNo: 271, format: 'MARKDOWN', state: 'PENDING'};
  const submit = vi.mocked(collaborationWrite).mockReset().mockResolvedValueOnce({value: pending} as never);
  vi.mocked(articlePost).mockResolvedValueOnce({...pending, state: 'READY'});
  vi.stubGlobal('fetch', vi.fn().mockResolvedValue(new Response('# Markdown')));
  vi.spyOn(URL, 'createObjectURL').mockReturnValue('blob:export');
  let filename = '';
  vi.spyOn(HTMLAnchorElement.prototype, 'click').mockImplementation(function (this: HTMLAnchorElement) {
    filename = this.download;
  });
  render(<ArticleExportPanel open close={vi.fn()} fixedFormat="MARKDOWN" target={target}
                             revisionNo={271} articleTitle="简历-PingPong"/>);
  const dialog = within(await screen.findByRole('dialog', {name: '导出 Markdown'}));
  const download = dialog.getByRole('button', {name: /下\s*载/});
  const generate = dialog.getByRole('button', {name: /生\s*成/});
  expect(download).toBeDisabled();
  fireEvent.click(generate);
  fireEvent.click(generate);
  expect(await dialog.findByText('等待生成')).toBeInTheDocument();
  expect(download).toBeDisabled();
  await waitFor(() => expect(download).toBeEnabled(), {timeout: 4000});
  expect(submit).toHaveBeenCalledWith('exports/create', {target, revisionNo: 271, format: 'MARKDOWN'},
    'markdown-article-r271');
  fireEvent.click(download);
  await waitFor(() => expect(filename).toBe('简历-PingPong.md'));
  const complete = dialog.getByRole('button', {name: /生成完成/});
  expect(complete).toBeDisabled();
  fireEvent.click(complete);
  expect(submit).toHaveBeenCalledTimes(1);
  expect(download).toBeEnabled();
});

it('reuses the command key after a lost response, including after reopening the dialog', async () => {
  const target = {scope: {tenantId: 't', workspaceId: 'w'}, articleId: 'doc'};
  const submit = vi.mocked(collaborationWrite).mockReset().mockRejectedValueOnce(new Error('网络中断'))
    .mockResolvedValueOnce({value: {id: 'same-job', state: 'READY', revisionNo: 2, format: 'MARKDOWN'}} as never);
  const popup = <ArticleExportPanel open close={vi.fn()} fixedFormat="MARKDOWN" target={target}
                                    revisionNo={2} articleTitle="示例"/>;
  const first = render(popup);
  fireEvent.click(screen.getByRole('button', {name: /生\s*成/}));
  expect(await screen.findByText('网络中断')).toBeInTheDocument();
  first.unmount();
  render(popup);
  fireEvent.click(screen.getByRole('button', {name: /生\s*成/}));
  expect(await screen.findByRole('button', {name: /生成完成/})).toBeDisabled();
  expect(submit.mock.calls[1]).toEqual(submit.mock.calls[0]);
});

it.each(['简历-PingPong', '简历-PingPong.PDF'])('suggests one PDF extension when printing %s', async title => {
  const original = document.title;
  let suggested = '';
  vi.stubGlobal('print', () => {
    suggested = document.title;
    window.dispatchEvent(new Event('afterprint'));
  });
  await exportPdf(title, document.createElement('div'));
  expect(suggested).toBe('简历-PingPong.pdf');
  expect(document.title).toBe(original);
});

it('keeps the extension when sanitizing blank, unsafe or long titles', () => {
  expect(articleExportFileName('  ', 'md')).toBe('untitled.md');
  expect(articleExportFileName('A/B.MD', 'md')).toBe('A_B.md');
  const name = articleExportFileName('文'.repeat(200), 'pdf');
  expect(new TextEncoder().encode(name).length).toBeLessThanOrEqual(255);
  expect(name).toMatch(/^文+\.pdf$/);
});
