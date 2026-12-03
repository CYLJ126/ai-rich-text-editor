import React, {useState} from 'react';
import {ConfigProvider} from 'antd';
import {cleanup, fireEvent, render, screen, waitFor} from '@testing-library/react';
import {afterEach, expect, it, vi} from 'vitest';
import ChatArticlePicker from './ChatArticlePicker';
import {ChatAttachmentMenu} from './ChatImageUploads';
import type {ComposerMaterial} from './chatComposerDraft';
import {listWritingArticles} from '@/services/arte-article/writing';

vi.mock('@/services/arte-article/writing', () => ({listWritingArticles: vi.fn()}));
const scope = {tenantId: 'tenant', workspaceId: 'workspace'};
afterEach(() => {
  cleanup();
  vi.resetAllMocks();
});

it('adds a fixed revision from the current workspace and rejects duplicates', async () => {
  vi.mocked(listWritingArticles).mockResolvedValue({
    items: [{
      scope,
      articleId: 'a1',
      title: '文章一',
      revisionNo: 7
    } as never], nextCursor: null
  });
  const changed = vi.fn();

  function Example() {
    const [materials, setMaterials] = useState<ComposerMaterial[]>([]);
    return <ChatAttachmentMenu unavailable={{}} onFiles={vi.fn()}
      renderMaterials={onClose => <ChatArticlePicker scope={scope} materials={materials} disabled={false} onClose={onClose} onChange={items => {
      setMaterials(items);
      changed(items);
    }}/>}/>;
  }

  render(<ConfigProvider theme={{token: {motion: false}}}><Example/></ConfigProvider>);
  const add = screen.getByRole('button', {name: '添加附件或资料'});
  fireEvent.click(add);
  expect(listWritingArticles).not.toHaveBeenCalled();
  fireEvent.click(await screen.findByRole('button', {name: '引用资料'}));
  await waitFor(() => expect(listWritingArticles).toHaveBeenCalledWith({
    workspaceFilters: [scope],
    limit: 30,
    cursor: undefined
  }, expect.any(AbortSignal)));
  fireEvent.mouseDown(screen.getByRole('combobox', {name: '选择参考文章'}));
  fireEvent.click(await screen.findByText('文章一 · 修订 7'));
  fireEvent.click(screen.getByRole('button', {name: '添加文章'}));
  expect(changed).toHaveBeenCalledWith([{
    label: '文章一',
    selection: {resourceType: 'article', resourceId: 'a1', version: '7'}
  }]);
  expect(add).toHaveAttribute('aria-expanded', 'false');
  fireEvent.click(add);
  fireEvent.click(await screen.findByRole('button', {name: '引用资料'}));
  await waitFor(() => expect(listWritingArticles).toHaveBeenCalledTimes(2));
  fireEvent.mouseDown(screen.getByRole('combobox', {name: '选择参考文章'}));
  fireEvent.click(await screen.findByText('文章一 · 修订 7'));
  fireEvent.click(screen.getByRole('button', {name: '添加文章'}));
  expect(await screen.findByText('这篇文章的当前版本已添加。')).toBeInTheDocument();
  expect(changed).toHaveBeenCalledTimes(1);
});
