import {createHash, webcrypto} from 'node:crypto';
import {afterEach, describe, expect, it, vi} from 'vitest';
import {articleRandomId, articleSha256} from './browserCrypto';

const insecureCrypto = {getRandomValues: webcrypto.getRandomValues.bind(webcrypto)};

afterEach(() => vi.unstubAllGlobals());

describe('局域网 HTTP 的文章加密 API 兼容', () => {
  it('缺少 randomUUID 和 subtle 时使用安全随机源生成完整 UUID', () => {
    vi.stubGlobal('crypto', insecureCrypto);
    const ids = Array.from({length: 100}, articleRandomId);
    expect(new Set(ids).size).toBe(ids.length);
    for (const id of ids) expect(id).toMatch(/^[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$/);
  });

  it('有原生 randomUUID 时继续使用原生实现', () => {
    const randomUUID = vi.fn(() => 'caad248a-c02b-4e83-9c4f-f6414e3f1025');
    vi.stubGlobal('crypto', {...insecureCrypto, randomUUID});
    expect(articleRandomId()).toBe('caad248a-c02b-4e83-9c4f-f6414e3f1025');
    expect(randomUUID).toHaveBeenCalledOnce();
  });

  it.each(['', 'abc', '文章与画布 🌿'])('无 subtle 时 %j 的摘要与标准 SHA-256 一致', async text => {
    vi.stubGlobal('crypto', insecureCrypto);
    const bytes = new TextEncoder().encode(text);
    expect(await articleSha256(bytes)).toBe(createHash('sha256').update(bytes).digest('hex'));
  });

  it('仅计算输入视图的字节，并与安全环境的摘要保持一致', async () => {
    const bytes = new Uint8Array([0, 1, 2, 3, 4]).subarray(1, 4);
    const expected = createHash('sha256').update(bytes).digest('hex');
    vi.stubGlobal('crypto', insecureCrypto);
    expect(await articleSha256(bytes)).toBe(expected);
    vi.stubGlobal('crypto', webcrypto);
    expect(await articleSha256(bytes)).toBe(expected);
  });
});
