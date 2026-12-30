import {act, cleanup, fireEvent, render, screen, waitFor, within} from '@testing-library/react';
import {Editor} from '@tiptap/core';
import Image from '@tiptap/extension-image';
import StarterKit from '@tiptap/starter-kit';
import {afterEach, expect, it, vi} from 'vitest';
import {ArticleAttachmentContext, createArticleImageSources} from '../articleAttachmentMedia';
import {ImagePreview} from './image-preview';

let editor: Editor | undefined;

afterEach(() => {
  cleanup();
  editor?.destroy();
  vi.restoreAllMocks();
});

async function openPreview() {
  editor = new Editor({
    extensions: [StarterKit, Image],
    content: {
      type: 'doc',
      content: [1, 2, 3, 4, 5].map(number => ({
        type: 'image', attrs: {src: `https://images.example.test/${number}.png`, alt: `图 ${number}`},
      })),
    },
  });
  const close = vi.fn();
  render(<ImagePreview editor={editor} open initialPosition={0} onClose={close}/>);
  const preview = within(await screen.findByRole('dialog'));
  await preview.findByRole('img', {name: '图 1'});
  return preview;
}

it('仅预加载前后相邻图，连续翻页时迟到的图片不会替换当前图', async () => {
  const slow = Promise.withResolvers<void>();
  const decoded: string[] = [];
  vi.spyOn(HTMLImageElement.prototype, 'decode').mockImplementation(function (this: HTMLImageElement) {
    decoded.push(this.alt);
    return this.alt === '图 2' ? slow.promise : Promise.resolve();
  });
  const preview = await openPreview();
  const original = preview.getByRole('img', {name: '图 1'});
  await waitFor(() => expect(new Set(decoded)).toEqual(new Set(['图 1', '图 2', '图 5'])));

  fireEvent.keyDown(window, {key: 'ArrowRight'});
  expect(preview.getByRole('img', {name: '图 1'})).toBe(original);
  expect(preview.getByText('1 / 5')).toBeInTheDocument();
  expect(await preview.findByRole('status')).toHaveTextContent('正在打开第 2 张图');
  fireEvent.keyDown(window, {key: 'ArrowRight'});
  await preview.findByRole('img', {name: '图 3'});
  expect(preview.getByText('3 / 5')).toBeInTheDocument();
  await act(async () => slow.resolve());
  expect(preview.getByRole('img', {name: '图 3'})).toBeInTheDocument();
  expect(preview.queryByRole('img', {name: '图 2'})).not.toBeInTheDocument();
  expect(preview.queryByRole('status')).not.toBeInTheDocument();
});

it('目标图片打不开时保留上一张，重试成功后同时更新图片和页码', async () => {
  const firstAttempt = Promise.withResolvers<void>();
  let attempts = 0;
  vi.spyOn(HTMLImageElement.prototype, 'decode').mockImplementation(function (this: HTMLImageElement) {
    if (this.alt === '图 2' && ++attempts === 1) return firstAttempt.promise;
    return Promise.resolve();
  });
  const preview = await openPreview();
  const original = preview.getByRole('img', {name: '图 1'});
  fireEvent.click(preview.getByRole('button', {name: '下一张'}));
  await waitFor(() => expect(attempts).toBe(1));
  await act(async () => firstAttempt.reject(new Error('Image unavailable')));
  expect(await preview.findByRole('status')).toHaveTextContent('第 2 张图未能打开');
  expect(preview.getByRole('img', {name: '图 1'})).toBe(original);
  expect(preview.getByText('1 / 5')).toBeInTheDocument();
  expect(preview.getByRole('button', {name: '下一张'})).toBeEnabled();

  fireEvent.click(preview.getByRole('button', {name: '重试'}));
  await preview.findByRole('img', {name: '图 2'});
  expect(preview.getByText('2 / 5')).toBeInTheDocument();
  expect(preview.queryByRole('status')).not.toBeInTheDocument();
  expect(attempts).toBe(2);
});

it('私有图片下载成功但解码失败，点击重试会重新下载', async () => {
  const privateImage = Image.extend({
    addAttributes() {
      return {...this.parent?.(), attachmentId: {default: null}};
    },
  });
  editor = new Editor({
    extensions: [StarterKit, privateImage],
    content: {type: 'doc', content: [{type: 'image', attrs: {attachmentId: 'test', alt: '附件图'}}]},
  });
  let sequence = 0;
  vi.spyOn(URL, 'createObjectURL').mockImplementation(() => `blob:attempt-${++sequence}`);
  vi.spyOn(URL, 'revokeObjectURL').mockImplementation(() => {});
  vi.spyOn(HTMLImageElement.prototype, 'decode').mockRejectedValueOnce(new Error('bad image')).mockResolvedValue(undefined);
  const load = vi.fn(async () => new Blob());
  const imageSources = createArticleImageSources(load, 'private');
  const {unmount} = render(<ArticleAttachmentContext.Provider value={{load, imageSources}}>
    <ImagePreview editor={editor} open initialPosition={0} onClose={vi.fn()}/>
  </ArticleAttachmentContext.Provider>);
  try {
    fireEvent.click(await screen.findByRole('button', {name: /重试/}));
    expect(await screen.findByRole('img', {name: '附件图'})).toHaveAttribute('src', 'blob:attempt-2');
    expect(load).toHaveBeenCalledTimes(2);
    expect(URL.revokeObjectURL).toHaveBeenCalledWith('blob:attempt-1');
  } finally {
    unmount();
    imageSources.clear();
  }
});
