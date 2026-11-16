const invalidUrlCharacters = /[\s\\<>"{}|^`]|%(?![\da-f]{2})/i;

export function isAbsoluteHttpUrl(value: string): boolean {
  // URL 会把 https:///path 里的 path 当作主机名，先检查原地址的主机部分。
  const authority = /^https?:\/\/([^/?#]+)/i.exec(value)?.[1];
  if (!authority || authority.includes('@') || invalidUrlCharacters.test(value)) return false;
  try {
    return Boolean(new URL(value).hostname);
  } catch {
    return false;
  }
}

export function isArticleLinkUrl(value: string): boolean {
  if (value.startsWith('#') || value.startsWith('/') && !value.startsWith('//') && !value.startsWith('/arte/')) {
    return !invalidUrlCharacters.test(value);
  }
  return isAbsoluteHttpUrl(value);
}
