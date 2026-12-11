/**
 * 根据系统不同（Mac | Windows），做快捷键翻译，如使用 Command 键还是 Control 键。
 */
export function formatModShortcut(...keys: string[]): string {
  const apple = /Mac|iPhone|iPad|iPod/.test(globalThis.navigator?.platform ?? '');
  const labels = keys.map(key => apple && key === 'Backspace' ? '⌫' : key);
  return [apple ? '⌘' : 'Ctrl', ...labels].join(' + ');
}
