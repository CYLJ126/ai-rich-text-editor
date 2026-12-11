import {ConfigProvider} from 'antd';
import type {ReactNode} from 'react';
import {createPortal} from 'react-dom';

function ShortcutHint({confirm = false}: { confirm?: boolean }) {
  const modifier = /Mac|iPhone|iPad|iPod/.test(globalThis.navigator?.platform ?? '') ? '⌘' : 'Ctrl';
  return <kbd aria-hidden="true" className="font-sans text-xs font-normal whitespace-nowrap">
    ({confirm ? `${modifier} + Enter` : 'Esc'})
  </kbd>;
}

export const sidebarConfirmButton = {
  'data-article-sidebar-confirm': 'true',
  'aria-keyshortcuts': 'Control+Enter Meta+Enter',
  icon: <ShortcutHint confirm/>,
  iconPlacement: 'end' as const,
  style: {columnGap: '0.25em'},
};

export const sidebarCancelButton = {
  'aria-keyshortcuts': 'Escape',
  icon: <ShortcutHint/>,
  iconPlacement: 'end' as const,
  style: {columnGap: '0.25em'},
};

export const sidebarModalConfig = {okButtonProps: sidebarConfirmButton, cancelButtonProps: sidebarCancelButton};

// Portals inherit React context from their creator, not from the sidebar DOM host.
export function createArticleSidebarPortal(content: ReactNode, host: HTMLElement) {
  return createPortal(<ConfigProvider modal={sidebarModalConfig}>{content}</ConfigProvider>, host);
}

export function handleSidebarDialogShortcut(event: KeyboardEvent) {
  if (event.defaultPrevented || event.isComposing || event.keyCode === 229
    || event.key !== 'Enter' || !(event.ctrlKey || event.metaKey)
    || event.altKey || event.shiftKey || !(event.target instanceof Element)) return;
  const dialog = event.target.closest('[role="dialog"], [role="alertdialog"]');
  const confirm = dialog?.querySelector<HTMLButtonElement>('button[data-article-sidebar-confirm]');
  if (!confirm || confirm.closest('[role="dialog"], [role="alertdialog"]') !== dialog) return;
  event.preventDefault();
  event.stopPropagation();
  if (event.repeat || confirm.disabled ||
    confirm.getAttribute('aria-disabled') === 'true' || confirm.classList.contains('ant-btn-loading')) return;
  confirm.click();
}
