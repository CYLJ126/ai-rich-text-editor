import {MediumOutlined} from '@ant-design/icons';
import type {Editor} from '@tiptap/react';
import {App, Popover} from 'antd';
import {CopyIcon, PaletteIcon, ScissorsIcon, TrashIcon} from 'lucide-react';
import React, {useEffect, useMemo, useRef} from 'react';
import {createPortal} from 'react-dom';
import ArticleTooltip from '@/components/Article/components/ArticleTooltip';
import {
  articleBlockToolbarButtonClassName,
  articleBlockToolbarClassName,
  articleBlockToolbarIconClassName,
} from '@/components/Article/components/articleNodeActionStyles';
import {Button} from '@/components/ui/button';
import {i18nText} from '@/utils/i18n';
import {TableActionsPlugin, tableActionsPluginKey,} from './table-actions-plugin';
import {copyTable, copyTableAsMarkdown, cutTable, deleteTableAt,} from './table-clipboard';
import {TableStylePanel} from './table-style-panel';

export interface TableActionContext {
  editor: Editor;
  tablePos: number;
}

export interface TableActionItem {
  key: string;
  label: string;
  icon: React.ReactNode;
  onClick?: (context: TableActionContext) => boolean | Promise<boolean>;
  popoverContent?: React.ReactNode;
  destructive?: boolean;
  requiresEdit?: boolean;
}

export interface TableActionsProps {
  editor: Editor;
  actions: TableActionItem[];
  editable: boolean;
}

/** Generic table action bar. Add another icon by appending an action item. */
export const TableActions = ({editor, actions, editable}: TableActionsProps) => {
  const rootElementRef = useRef<HTMLDivElement | null>(null);
  if (!rootElementRef.current) {
    rootElementRef.current = document.createElement('div');
  }

  useEffect(() => {
    const rootElement = rootElementRef.current;
    if (!rootElement || editor.isDestroyed) {
      return;
    }

    rootElement.className = 'table-actions';
    rootElement.contentEditable = 'false';
    rootElement.style.visibility = 'hidden';

    editor.registerPlugin(TableActionsPlugin({editor, element: rootElement}));

    return () => {
      editor.unregisterPlugin(tableActionsPluginKey);
      window.requestAnimationFrame(() => rootElement.remove());
    };
  }, [editor]);

  const runAction = (action: TableActionItem) => {
    if (!action.onClick || action.requiresEdit && (!editable || !editor.isEditable)) {
      return;
    }

    const tablePos = tableActionsPluginKey.getState(editor.state)?.tablePos;
    if (tablePos === null || tablePos === undefined) {
      return;
    }

    void action.onClick({editor, tablePos});
  };

  return createPortal(
    <div className={articleBlockToolbarClassName} role="toolbar">
      {actions.filter(action => editable || !action.requiresEdit).map((action) => {
        const trigger = (
          <Button
            aria-label={action.label}
            className={articleBlockToolbarButtonClassName}
            data-table-action
            onClick={() => runAction(action)}
            onMouseDown={(event) => event.preventDefault()}
            size="icon"
            type="button"
            variant={action.destructive ? 'destructive' : 'secondary'}
          >
            {action.icon}
          </Button>
        );

        if (!action.popoverContent) {
          return <ArticleTooltip key={action.key} title={action.label}>{trigger}</ArticleTooltip>;
        }

        return (
          <Popover
            arrow={false}
            content={action.popoverContent}
            getPopupContainer={(triggerNode) =>
              triggerNode.closest<HTMLElement>('[data-content-type="table"]') ||
              document.body
            }
            key={action.key}
            mouseLeaveDelay={0.2}
            placement="bottomRight"
            trigger="hover"
          >
            <span className="inline-flex">
              <ArticleTooltip title={action.label} placement="top">{trigger}</ArticleTooltip>
            </span>
          </Popover>
        );
      })}
    </div>,
    rootElementRef.current,
  );
};

export const DefaultTableActions = ({editor, editable}: { editor: Editor; editable: boolean }) => {
  const {message} = App.useApp();
  const actions = useMemo<TableActionItem[]>(
    () => [
      {
        key: 'copy',
        label: i18nText('app.article.table.copyTable'),
        icon: <CopyIcon className={articleBlockToolbarIconClassName} strokeWidth={3}/>,
        onClick: async ({editor: currentEditor, tablePos}) => {
          const succeeded = await copyTable(currentEditor, tablePos);
          if (succeeded) {
            message.success(i18nText('app.article.table.copyTableSuccess'));
          } else {
            message.error(i18nText('app.article.table.clipboardError'));
          }
          return succeeded;
        },
      },
      {
        key: 'cut',
        label: i18nText('app.article.table.cutTable'),
        icon: <ScissorsIcon className={articleBlockToolbarIconClassName} strokeWidth={3}/>,
        requiresEdit: true,
        onClick: async ({editor: currentEditor, tablePos}) => {
          const succeeded = await cutTable(currentEditor, tablePos);
          if (!succeeded) {
            message.error(i18nText('app.article.table.clipboardError'));
          }
          return succeeded;
        },
      },
      {
        key: 'style',
        label: i18nText('app.article.table.tableStyle'),
        icon: <PaletteIcon className={articleBlockToolbarIconClassName} strokeWidth={3}/>,
        requiresEdit: true,
        popoverContent: <TableStylePanel editor={editor}/>,
      },
      {
        key: 'copy-markdown',
        label: i18nText('app.article.table.copyTableAsMarkdown'),
        icon: <MediumOutlined className={articleBlockToolbarIconClassName}/>,
        onClick: async ({editor: currentEditor, tablePos}) => {
          const succeeded = await copyTableAsMarkdown(currentEditor, tablePos);
          if (succeeded) {
            message.success(
              i18nText('app.article.table.copyTableAsMarkdownSuccess'),
            );
          } else {
            message.error(i18nText('app.article.table.clipboardError'));
          }
          return succeeded;
        },
      },
      {
        key: 'delete',
        label: i18nText('app.article.table.deleteTable'),
        icon: <TrashIcon className={articleBlockToolbarIconClassName} strokeWidth={3}/>,
        destructive: true,
        requiresEdit: true,
        onClick: ({editor: currentEditor, tablePos}) =>
          deleteTableAt(currentEditor, tablePos),
      },
    ],
    [editor, message],
  );

  return <TableActions actions={actions} editor={editor} editable={editable}/>;
};
