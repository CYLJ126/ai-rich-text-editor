import type {ConfigProviderProps} from 'antd';

// Portalled controls need their own scope outside the scrolling panel.
export const tinyScrollbarPopups = {
  select: {classNames: {popup: {root: 'tiny-scrollbar-scope'}}},
  dropdown: {classNames: {root: 'tiny-scrollbar-scope'}},
  popover: {classNames: {root: 'tiny-scrollbar-scope'}},
  drawer: {classNames: {body: 'tiny-scrollbar-scope'}},
  modal: {classNames: {wrapper: 'tiny-scrollbar-scope'}},
} satisfies Pick<ConfigProviderProps, 'select' | 'dropdown' | 'popover' | 'drawer' | 'modal'>;
