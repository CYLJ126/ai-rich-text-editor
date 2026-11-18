import {request} from '@umijs/max';
import {beforeEach, expect, it, vi} from 'vitest';
import {readArticleNotices} from './search';

vi.mock('@umijs/max', () => ({request: vi.fn()}));
const target = {scope: {tenantId: 'tenant', workspaceId: 'workspace'}, articleId: 'article'};
beforeEach(() => vi.mocked(request).mockReset());

it('通知读取保留游标、取消信号和统一认证拦截器', async () => {
  const page = {items: [], next: 154};
  vi.mocked(request).mockResolvedValue({status: 200, data: {success: true, data: page}});
  const signal = new AbortController().signal;
  await expect(readArticleNotices(target, 153, signal)).resolves.toEqual(page);
  expect(request).toHaveBeenCalledWith('/arte/article/events', expect.objectContaining({
    params: {...target.scope, articleId: target.articleId, after: 153},
    signal, getResponse: true, skipErrorHandler: true,
  }));
});

it.each([
  [401, {success: false, desc: '未认证'}, 401],
  [403, {success: false, desc: '权限不足'}, 403],
  [200, 'ARTE Authentication failed\n', 401],
  [503, '<html>Unavailable</html>', 503],
])('通知 HTTP %s 保留明确错误状态，不当作空通知页', async (status, body, expected) => {
  vi.mocked(request).mockResolvedValue({status, data: body});
  await expect(readArticleNotices(target, undefined, new AbortController().signal))
    .rejects.toMatchObject({name: 'AiApiError', httpStatus: expected, body});
});
