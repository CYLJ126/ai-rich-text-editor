import {afterEach, expect, it, vi} from 'vitest';
import {articlePost} from './writing';
import {uploadAttachment} from './collaboration';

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
