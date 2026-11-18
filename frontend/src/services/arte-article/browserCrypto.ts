/** 使用浏览器随机源生成完整 UUID，兼容局域网 HTTP 访问。 */
export function articleRandomId(): string {
  if (typeof globalThis.crypto.randomUUID === 'function') return globalThis.crypto.randomUUID();
  const bytes = globalThis.crypto.getRandomValues(new Uint8Array(16));
  bytes[6] = (bytes[6] & 0x0f) | 0x40;
  bytes[8] = (bytes[8] & 0x3f) | 0x80;
  const hex = Array.from(bytes, value => value.toString(16).padStart(2, '0')).join('');
  return `${hex.slice(0, 8)}-${hex.slice(8, 12)}-${hex.slice(12, 16)}-${hex.slice(16, 20)}-${hex.slice(20)}`;
}

/** 复用附件链已有的 SHA-256 实现，兼容未提供 SubtleCrypto 的浏览器环境。 */
export async function articleSha256(bytes: ArrayBuffer | Uint8Array): Promise<string> {
  const data = bytes instanceof Uint8Array ? bytes : new Uint8Array(bytes);
  if (globalThis.crypto.subtle) {
    const digest = await globalThis.crypto.subtle.digest('SHA-256', Uint8Array.from(data).buffer);
    return Array.from(new Uint8Array(digest), value => value.toString(16).padStart(2, '0')).join('');
  }
  const {default: sha} = await import('sha.js');
  const checksum = sha('sha256');
  checksum.update(data);
  return checksum.digest('hex');
}
