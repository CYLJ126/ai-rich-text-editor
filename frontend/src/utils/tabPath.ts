/** 刷新后路径可能带尾斜杠，标签和页面缓存应使用同一路径。 */
export function normalizeTabPath(pathname: string): string {
  return pathname.replace(/\/+$/, '') || '/';
}
