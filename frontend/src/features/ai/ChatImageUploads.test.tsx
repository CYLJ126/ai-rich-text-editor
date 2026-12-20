import React from 'react';
import {ConfigProvider} from 'antd';
import {act, cleanup, fireEvent, render, renderHook, screen, waitFor} from '@testing-library/react';
import {afterEach, beforeEach, expect, it, vi} from 'vitest';
import {AiApiError} from '@/services/arte-ai/request';
import * as api from '@/services/arte-ai/images';
import {ChatAttachmentMenu, filterChatImageFiles, HistoricalChatImage, useChatImages} from './ChatImageUploads';
import {ChatComposerAttachments} from './ChatComposerAttachments';
import {createChatImageCache} from './chatImageCache';

vi.mock('@umijs/max', () => ({request: vi.fn()}));
vi.mock('@/services/arte-ai/images', async original => ({
  ...await original<typeof import('@/services/arte-ai/images')>(),
  registerChatImage: vi.fn(), readChatImage: vi.fn(), uploadChatImage: vi.fn(),
  previewChatImage: vi.fn(), readImageContent: vi.fn(), removeChatImage: vi.fn(),
}));

const context = {userId: 'image-test-user', scope: {tenantId: 'tenant', workspaceId: 'workspace'}};
const file = () => new File([new Uint8Array([1, 2, 3])], 'a.png', {type: 'image/png'});
const expiry = new Date(Date.now() + 100_000).toISOString();
const draft: api.ChatImageDraft = {
  draftId: 'draft-1', name: 'a.png', state: 'UPLOADING', phase: 'WAITING_FOR_FILE', version: 1,
  size: 3, mediaType: 'image/png', uploadTicket: 'one-ticket', expiresAt: expiry, canUpload: true,
};
const ready: api.ChatImageDraft = {
  ...draft, state: 'READY', phase: null, version: 4, contentVersion: 1, canUpload: false, uploadTicket: undefined,
};

beforeEach(() => {
  sessionStorage.clear();
  vi.resetAllMocks();
  vi.stubGlobal('URL', class extends URL {
    static createObjectURL = vi.fn(() => 'blob:preview');
    static revokeObjectURL = vi.fn();
  });
  vi.mocked(api.registerChatImage).mockResolvedValue(draft);
  vi.mocked(api.uploadChatImage).mockResolvedValue(ready);
  vi.mocked(api.readChatImage).mockResolvedValue(ready);
  vi.mocked(api.previewChatImage).mockResolvedValue(new Blob([new Uint8Array([1, 2, 3])], {type: 'image/png'}));
});

afterEach(() => {
  cleanup();
  vi.unstubAllGlobals();
  vi.useRealTimers();
});

it('opens on hover, preserves input focus and closes after leaving both trigger and menu', async () => {
  render(<ConfigProvider theme={{token: {motion: false}}}>
    <input aria-label="草稿"/>
    <ChatAttachmentMenu unavailable={{}} onFiles={vi.fn()}/>
  </ConfigProvider>);
  const draftInput = screen.getByRole('textbox', {name: '草稿'});
  const add = screen.getByRole('button', {name: '添加附件或资料'});
  draftInput.focus();
  fireEvent.mouseEnter(add);
  const menu = await screen.findByRole('group', {name: '添加到消息'});
  expect(draftInput).toHaveFocus();
  expect(add).toHaveAttribute('aria-expanded', 'true');

  vi.useFakeTimers({toFake: ['setTimeout', 'clearTimeout']});
  fireEvent.mouseLeave(add);
  fireEvent.mouseEnter(menu);
  act(() => { vi.advanceTimersByTime(200); });
  expect(add).toHaveAttribute('aria-expanded', 'true');

  fireEvent.mouseLeave(menu);
  act(() => { vi.advanceTimersByTime(200); });
  expect(add).toHaveAttribute('aria-expanded', 'false');
});

it('still lets touch users toggle the attachment menu', async () => {
  render(<ConfigProvider theme={{token: {motion: false}}}>
    <ChatAttachmentMenu unavailable={{}} onFiles={vi.fn()}/>
  </ConfigProvider>);
  const add = screen.getByRole('button', {name: '添加附件或资料'});
  fireEvent.touchStart(add);
  await waitFor(() => expect(screen.getByRole('button', {name: '上传图片'})).toBeVisible());
  fireEvent.touchStart(add);
  expect(add).toHaveAttribute('aria-expanded', 'false');
});

it('reopens a bound image by its fixed version and asks the server again after reopening', async () => {
  vi.stubGlobal('IntersectionObserver', undefined);
  vi.mocked(api.readImageContent).mockResolvedValueOnce(new Blob([], {type: 'image/png'}))
    .mockRejectedValueOnce(new AiApiError(404, null));
  const target = {scope: context.scope, conversationId: 'chat'};
  const element = <HistoricalChatImage target={target} id="original" version="1" mediaType="image/png"/>;
  const first = render(element);
  expect(await screen.findByRole('img', {name: '聊天图片'})).toHaveAttribute('src', 'blob:preview');
  first.unmount();
  expect(URL.revokeObjectURL).toHaveBeenCalledWith('blob:preview');
  render(element);
  expect(await screen.findByRole('button', {name: '图片不可用，重试'})).toBeVisible();
  expect(screen.queryByRole('img')).not.toBeInTheDocument();
  expect(api.readImageContent).toHaveBeenNthCalledWith(2, target, 'original', 1, 'image/png', expect.any(AbortSignal));
});

it('shares pending reads and cached bytes within a conversation and isolates the next conversation', async () => {
  const target = {scope: context.scope, conversationId: 'first'};
  const picture = {artifactId: 'same-artifact', version: '1', mediaType: 'image/png'};
  const blob = new Blob([], {type: 'image/png'});
  vi.mocked(api.readImageContent).mockResolvedValue(blob);
  const first = createChatImageCache(target);
  const thumbnail = first.acquire(picture);
  const preview = first.acquire(picture);
  await expect(preview.promise).resolves.toBe(await thumbnail.promise);
  expect(api.readImageContent).toHaveBeenCalledOnce();
  thumbnail.release();
  preview.release();
  const reopened = first.acquire(picture);
  expect((await reopened.promise).blob).toBe(blob);
  expect(api.readImageContent).toHaveBeenCalledOnce();
  reopened.release();
  first.clear();
  expect(URL.revokeObjectURL).toHaveBeenCalledOnce();
  expect(first.peek(picture)).toBeUndefined();

  const next = createChatImageCache({...target, conversationId: 'second'});
  const nextImage = next.acquire(picture);
  await nextImage.promise;
  expect(api.readImageContent).toHaveBeenNthCalledWith(2, {...target, conversationId: 'second'},
    'same-artifact', 1, 'image/png', expect.any(AbortSignal));
  nextImage.release();
  next.clear();
});

it('reconciles a lost content reply under the same draft and reloads its authorized preview', async () => {
  vi.mocked(api.uploadChatImage).mockRejectedValueOnce(new TypeError('disconnected'));
  const first = renderHook(() => useChatImages(context, 'chat'));
  act(() => first.result.current.add([file()]));
  await waitFor(() => expect(first.result.current.items[0]?.preview).toBe('blob:preview'));
  expect(api.registerChatImage).toHaveBeenCalledTimes(1);
  expect(api.uploadChatImage).toHaveBeenCalledTimes(1);
  expect(api.readChatImage).toHaveBeenCalledWith(expect.objectContaining({conversationId: 'chat'}), draft.draftId,
    expect.any(AbortSignal));
  first.unmount();
  expect(URL.revokeObjectURL).toHaveBeenCalledWith('blob:preview');
  const reopened = renderHook(() => useChatImages(context, 'chat'));
  await waitFor(() => expect(reopened.result.current.items[0]?.preview).toBe('blob:preview'));
  expect(api.registerChatImage).toHaveBeenCalledTimes(1);
  expect(api.uploadChatImage).toHaveBeenCalledTimes(1);
  expect(api.previewChatImage).toHaveBeenCalledTimes(2);
});

it('resumes an uncertain removal with its original key and version', async () => {
  vi.mocked(api.removeChatImage).mockRejectedValueOnce(new AiApiError(503, null))
    .mockResolvedValueOnce({...ready, state: 'REMOVED', version: 5});
  const first = renderHook(() => useChatImages(context, 'chat'));
  act(() => first.result.current.add([file()]));
  await waitFor(() => expect(first.result.current.items[0]?.busy).toBe(false));
  act(() => first.result.current.remove(first.result.current.items[0]));
  await waitFor(() => expect(first.result.current.items[0]?.notice).toBeTruthy());
  const removal = first.result.current.items[0]?.removal;
  expect(removal?.version).toBe(4);
  first.unmount();
  const reopened = renderHook(() => useChatImages(context, 'chat'));
  await waitFor(() => expect(reopened.result.current.items).toHaveLength(0));
  expect(api.removeChatImage).toHaveBeenNthCalledWith(2, expect.objectContaining({conversationId: 'chat'}),
    {draftId: draft.draftId, version: 4}, removal?.key, expect.any(AbortSignal));
});

it('allocates a fresh content key only after the server closed the prior upload attempt', async () => {
  const interrupted: api.ChatImageDraft = {
    ...draft, state: 'FAILED', phase: null, version: 3, failureCode: 'IMAGE_UPLOAD_INTERRUPTED',
  };
  vi.mocked(api.readChatImage).mockResolvedValue(interrupted);
  vi.mocked(api.uploadChatImage).mockRejectedValueOnce(new TypeError('disconnected')).mockResolvedValueOnce(ready);
  const view = renderHook(() => useChatImages(context, 'chat'));
  act(() => view.result.current.add([file()]));
  await waitFor(() => expect(view.result.current.items[0]?.draft?.state).toBe('FAILED'));
  const firstKey = vi.mocked(api.uploadChatImage).mock.calls[0][4];
  act(() => view.result.current.retry(view.result.current.items[0], true));
  await waitFor(() => expect(view.result.current.items[0]?.preview).toBe('blob:preview'));
  expect(api.registerChatImage).toHaveBeenCalledTimes(1);
  expect(vi.mocked(api.uploadChatImage).mock.calls[1][1]).toBe(draft.draftId);
  expect(vi.mocked(api.uploadChatImage).mock.calls[1][4]).not.toBe(firstKey);
});

it('registers a PDF with the shared uploader and skips inline preview', async () => {
  const pdf = new File([new Uint8Array([1, 2, 3])], 'fixture.pdf', {type: 'application/octet-stream'});
  const document = {...draft, name: pdf.name, mediaType: api.DOCUMENT_FORMATS.pdf};
  vi.mocked(api.registerChatImage).mockResolvedValue(document);
  vi.mocked(api.uploadChatImage).mockResolvedValue({...document, state: 'READY', contentVersion: 1, canUpload: false});
  const view = renderHook(() => useChatImages(context, 'chat'));
  act(() => view.result.current.add([file(), pdf], {image: '请选择带「读图」标签的模型。'}));
  await waitFor(() => expect(view.result.current.items[0]?.draft?.state).toBe('READY'));
  expect(api.registerChatImage).toHaveBeenCalledWith(expect.objectContaining({conversationId: 'chat'}),
    {name: pdf.name, size: pdf.size, mediaType: api.DOCUMENT_FORMATS.pdf}, expect.any(String), expect.any(AbortSignal));
  expect(api.registerChatImage).toHaveBeenCalledOnce();
  expect(view.result.current.notice).toBe('请选择带「读图」标签的模型。');
  expect(api.previewChatImage).not.toHaveBeenCalled();
});

it('recognizes the extended image formats from picker MIME types and file extensions', () => {
  const fileNames = ['chart.svg', 'scan.tiff', 'photo.heic', 'old.bmp'];
  const supported = fileNames.map(name => new File(['sample'], name));
  const rejected = new File(['sample'], 'site.html', {type: 'text/html'});
  expect(filterChatImageFiles([...supported, rejected])).toEqual({accepted: supported, rejected: true});
});

it('rejects an oversized SVG before upload and preserves the normal raster limit', () => {
  const svg = new File([new Uint8Array(1024 * 1024)], 'limit.svg', {type: api.IMAGE_FORMATS.svg});
  const oversized = new File([svg, ' '], 'oversized.svg');
  const png = new File([oversized], 'photo.png', {type: api.IMAGE_FORMATS.png});
  expect(filterChatImageFiles([svg, oversized, png])).toEqual({accepted: [svg, png], rejected: true});
});

it.each([
  ['IMAGE_INVALID', '无法处理此 SVG。聊天仅支持不含脚本、样式表和外部引用的简单静态 SVG，请导出为 PNG 后重试。'],
  ['IMAGE_CODEC_UNAVAILABLE', '当前服务暂无法转换 SVG，请导出为 PNG 后上传。'],
])('explains a failed SVG upload (%s)', async (failureCode, message) => {
  const svg = new File(['<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 1 1"/>'], 'chart.svg', {type: api.IMAGE_FORMATS.svg});
  const incoming = {...draft, name: svg.name, mediaType: svg.type, size: svg.size};
  vi.mocked(api.registerChatImage).mockResolvedValue(incoming);
  vi.mocked(api.uploadChatImage).mockResolvedValue({...incoming, state: 'FAILED', failureCode, canUpload: false});
  const view = renderHook(() => useChatImages(context, 'chat'));
  act(() => view.result.current.add([svg]));
  await waitFor(() => expect(view.result.current.items[0]?.draft?.state).toBe('FAILED'));
  render(<ConfigProvider theme={{token: {motion: false}}}><ChatComposerAttachments
    images={view.result.current}/></ConfigProvider>);
  expect(screen.getByText('处理失败')).toBeVisible();
  fireEvent.click(screen.getByRole('button', {name: '查看图片 · chart.svg'}));
  await waitFor(() => expect(screen.getByText(message)).toBeVisible());
  expect(screen.getByRole('button', {name: '移除图片 · chart.svg'})).toBeVisible();
});

it('shows the server-selected frame count and preserves the first-frame label for old derivatives', async () => {
  const animated = new File(['sample'], 'animation.webp', {type: 'image/webp'});
  const incoming = {...draft, name: animated.name, mediaType: animated.type, size: animated.size};
  const normalized = {...incoming, state: 'READY' as const, contentVersion: 1, frames: 12, visionFrames: 4, canUpload: false};
  vi.mocked(api.registerChatImage).mockResolvedValue(incoming);
  vi.mocked(api.uploadChatImage).mockResolvedValue(normalized);
  vi.mocked(api.readChatImage).mockResolvedValue(normalized);
  const view = renderHook(() => useChatImages(context, 'chat'));
  act(() => view.result.current.add([animated]));
  await waitFor(() => expect(view.result.current.items[0]?.preview).toBe('blob:preview'));
  const attachments = () => <ConfigProvider theme={{token: {motion: false}}}>
    <ChatComposerAttachments images={view.result.current} filesDisabled/>
  </ConfigProvider>;
  const visible = render(attachments());
  fireEvent.click(screen.getByRole('button', {name: '查看图片 · animation.webp'}));
  await waitFor(() => expect(screen.getByText('已就绪 · 模型按顺序分析 4 / 12 帧')).toBeVisible());
  vi.mocked(api.readChatImage).mockResolvedValue({...normalized, visionFrames: 1});
  act(() => view.result.current.refreshSent());
  await waitFor(() => expect(view.result.current.items[0]?.draft?.visionFrames).toBe(1));
  visible.rerender(attachments());
  expect(screen.getByText('已就绪 · 识图时仅使用首帧')).toBeVisible();
});
