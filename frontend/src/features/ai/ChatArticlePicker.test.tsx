import React from 'react';
import {ConfigProvider} from 'antd';
import {cleanup, fireEvent, render, screen, waitFor} from '@testing-library/react';
import {afterEach, expect, it, vi} from 'vitest';
import ArticleChatMaterials from '@/features/article/ai/ArticleChatMaterials';
import ChatArticlePicker from './ChatArticlePicker';
import {ChatComposerAttachments} from './ChatComposerAttachments';
import {ChatAttachmentMenu} from './ChatImageUploads';
import {useChatComposerDraft} from './chatComposerDraft';
import {listWritingArticles} from '@/services/arte-article/writing';

vi.mock('@/services/arte-article/writing', () => ({listWritingArticles: vi.fn()}));
const scope = {tenantId: 'tenant', workspaceId: 'workspace'};
afterEach(() => {
  cleanup();
  sessionStorage.clear();
  vi.resetAllMocks();
});

it.each(['chat', 'article'])('choosing a reference adds its fixed revision immediately in %s', async workArea => {
  vi.mocked(listWritingArticles).mockResolvedValue({
    items: [{
      scope,
      articleId: 'a1',
      title: '文章一',
      revisionNo: 7
    } as never], nextCursor: null
  });
  function Example() {
    const state = useChatComposerDraft({userId: 'picker', scope}, 'conversation', workArea, []);
    return <>
      <ChatComposerAttachments state={state}/>
      <ChatAttachmentMenu unavailable={{}} onFiles={vi.fn()} renderMaterials={onClose => {
        const props = {
          materials: state.draft.materials, disabled: false, onClose,
          onChange: (materials: typeof state.draft.materials) => state.patch({materials})
        };
        return workArea === 'chat' ? <ChatArticlePicker scope={scope} {...props}/> :
          <ArticleChatMaterials active target={{scope, articleId: 'current'}} base={{articleVersion: 1, revisionNo: 1}}
                                clean chapters={[]} capture={vi.fn()} {...props}/>;
      }}/>
    </>;
  }

  render(<ConfigProvider theme={{token: {motion: false}}}><Example/></ConfigProvider>);
  const add = screen.getByRole('button', {name: '添加附件或资料'});

  async function chooseArticle() {
    fireEvent.click(add);
    fireEvent.click(await screen.findByRole('button', {name: '引用资料'}));
    if (workArea === 'article') {
      fireEvent.mouseDown(screen.getByRole('combobox', {name: '选择资料类型'}));
      fireEvent.click(await screen.findByText('同空间参考文章'));
    }
    const picker = await screen.findByRole('combobox', {name: '选择参考文章'});
    await waitFor(() => expect(picker).not.toBeDisabled());
    fireEvent.mouseDown(picker);
    fireEvent.click(await screen.findByText('文章一 · 修订 7'));
  }

  expect(screen.queryByRole('list', {name: '本轮添加内容'})).not.toBeInTheDocument();
  await chooseArticle();
  await waitFor(() => expect(listWritingArticles).toHaveBeenCalledWith({
    workspaceFilters: [scope],
    limit: 30,
    cursor: undefined
  }, expect.any(AbortSignal)));
  expect(screen.getByRole('list', {name: '本轮添加内容'})).toBeVisible();
  fireEvent.click(screen.getByRole('button', {name: '查看文章 · 文章一'}));
  await waitFor(() => expect(screen.getByText('版本 7')).toBeVisible());
  expect(add).toHaveAttribute('aria-expanded', 'false');
  await chooseArticle();
  expect(await screen.findByText('这篇文章的当前版本已添加。')).toBeInTheDocument();
  expect(screen.getAllByRole('button', {name: '查看文章 · 文章一'})).toHaveLength(1);
});
