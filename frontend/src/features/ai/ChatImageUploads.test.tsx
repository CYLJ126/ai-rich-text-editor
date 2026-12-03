import React from 'react';
import {act, cleanup, render, renderHook, screen, waitFor} from '@testing-library/react';
import {afterEach, beforeEach, expect, it, vi} from 'vitest';
import {AiApiError} from '@/services/arte-ai/request';
import * as api from '@/services/arte-ai/images';
import {ChatImageDrafts, filterChatImageFiles, HistoricalChatImage, useChatImages} from './ChatImageUploads';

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
  act(() => view.result.current.add([pdf]));
  await waitFor(() => expect(view.result.current.items[0]?.draft?.state).toBe('READY'));
  expect(api.registerChatImage).toHaveBeenCalledWith(expect.objectContaining({conversationId: 'chat'}),
    {name: pdf.name, size: pdf.size, mediaType: api.DOCUMENT_FORMATS.pdf}, expect.any(String), expect.any(AbortSignal));
  expect(api.previewChatImage).not.toHaveBeenCalled();
});

it('recognizes the extended image formats from picker MIME types and file extensions', () => {
  const fileNames = ['chart.svg', 'scan.tiff', 'photo.heic', 'old.bmp'];
  const supported = fileNames.map(name => new File(['sample'], name));
  const rejected = new File(['sample'], 'site.html', {type: 'text/html'});
  expect(filterChatImageFiles([...supported, rejected])).toEqual({accepted: supported, rejected: true});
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
  const visible = render(<ChatImageDrafts images={view.result.current} disabled/>);
  expect(screen.getByText('已就绪 · 模型按顺序分析 4 / 12 帧')).toBeVisible();
  vi.mocked(api.readChatImage).mockResolvedValue({...normalized, visionFrames: 1});
  act(() => view.result.current.refreshSent());
  await waitFor(() => expect(view.result.current.items[0]?.draft?.visionFrames).toBe(1));
  visible.rerender(<ChatImageDrafts images={view.result.current} disabled/>);
  expect(screen.getByText('已就绪 · 识图时仅使用首帧')).toBeVisible();
});
