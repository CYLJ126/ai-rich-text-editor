import {afterEach, expect, it, vi} from 'vitest';
import {articlePost} from './writing';
import {ARTICLE_MAX_ATTACHMENT_BYTES, uploadAttachment} from './collaboration';
import {createHash} from 'node:crypto';

vi.mock('./writing', () => ({articlePost: vi.fn()}));
vi.mock('@/services/arte-ai/request', () => ({currentAiCredential: () => 'test-token'}));

afterEach(() => vi.unstubAllGlobals());

it('shows the article API description when the binary upload is rejected', async () => {
  const desc = '图片超过 1600 万像素，请缩小宽高后上传';
  vi.mocked(articlePost).mockResolvedValueOnce({operationId: 'receipt', value: {id: 'cover'}});
  vi.stubGlobal('fetch', vi.fn().mockResolvedValue(Response.json({
    success: false, code: 'ATTACHMENT_IMAGE_TOO_LARGE', desc,
  }, {status: 422})));

  const file = new File(['fixture'], 'cover.jpg', {type: 'image/jpeg'});
  await expect(uploadAttachment({tenantId: 'tenant', workspaceId: 'workspace'}, file)).rejects.toThrow(desc);
});

it('uploads an SVG as an image when the browser provides only its filename', async () => {
  const body = '<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 20 10"/>';
  const file = new File([body], 'Diagram.SVG');
  const scope = {tenantId: 'tenant', workspaceId: 'workspace'};
  const value = {id: 'diagram', mediaType: 'image/svg+xml'};
  vi.mocked(articlePost).mockResolvedValueOnce({operationId: 'receipt', value});
  vi.stubGlobal('fetch', vi.fn().mockResolvedValue(Response.json({success: true, data: {value}})));

  await expect(uploadAttachment(scope, file)).resolves.toEqual(value);
  expect(articlePost).toHaveBeenLastCalledWith('attachments/createUpload', {
    scope, name: file.name, mediaType: 'image/svg+xml', size: file.size,
    digest: createHash('sha256').update(body).digest('hex'),
  }, undefined, expect.any(String));
});

it('accepts exactly 512 MiB and calculates SHA-256 without loading the whole file', async () => {
  const step = 1024 * 1024;
  const data = new Uint8Array(step);
  const digest = createHash('sha256');
  for (let offset = 0; offset < ARTICLE_MAX_ATTACHMENT_BYTES; offset += step) digest.update(data);
  const expected = digest.digest('hex');
  const slice = vi.fn((from: number, to: number) => ({arrayBuffer: async () => data.buffer.slice(0, to - from)}));
  const file = {name: 'video.mp4', type: 'video/mp4', size: ARTICLE_MAX_ATTACHMENT_BYTES, slice} as unknown as File;
  const scope = {tenantId: 'tenant', workspaceId: 'workspace'};
  vi.mocked(articlePost).mockResolvedValueOnce({operationId: 'receipt', value: {id: 'video'}});
  const fetch = vi.fn().mockResolvedValue(Response.json({success: true, data: {value: {id: 'video'}}}));
  vi.stubGlobal('fetch', fetch);

  await expect(uploadAttachment(scope, file)).resolves.toEqual({id: 'video'});
  expect(slice).toHaveBeenCalledTimes(512);
  expect(articlePost).toHaveBeenCalledWith('attachments/createUpload', {
    scope, name: file.name, mediaType: 'video/mp4', size: file.size, digest: expected,
  }, undefined, expect.any(String));
  expect(fetch).toHaveBeenCalledWith(expect.stringContaining('attachments/completeUpload'), expect.objectContaining({body: file}));
}, 30000);

it.each([0, ARTICLE_MAX_ATTACHMENT_BYTES + 1])('rejects an attachment of %s bytes before requesting a ticket', async size => {
  vi.mocked(articlePost).mockClear();
  const file = {size} as File;
  await expect(uploadAttachment({tenantId: 'tenant', workspaceId: 'workspace'}, file))
    .rejects.toThrow('附件大小必须在 1 字节至 512 MiB 之间');
  expect(articlePost).not.toHaveBeenCalled();
});
