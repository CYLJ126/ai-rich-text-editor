import {Tooltip} from 'antd';
import {createStyles} from 'antd-style';
import React, {useEffect, useRef, useState} from 'react';
import {useSidebarTabIcons} from '@/hooks/useSidebarTabIcons';

// ─── 侧边栏面板类型 ───
export interface SidePanel {
  /** 唯一标识 */
  id: string;
  /** 显示名称 */
  name: string;
  /** 面板内容组件 */
  component: React.ReactNode;
  /** 面板图标（可选） */
  icon?: React.ReactNode;
  disabled?: boolean;
  /** 是否禁用内容区域的内边距，默认 false。
   *  传入已自带内边距的组件（如 CatalogTreeSidebar）时设为 true */
  noPadding?: boolean;
}

// ─── 侧边栏组件属性 ───
export interface RightSidebarProps {
  /** 面板数组方式传入 */
  panels?: SidePanel[];
  /** children 方式传入（单个面板，无 Tab） */
  children?: React.ReactNode;
  /** 默认激活的面板 id */
  defaultActiveId?: string;
  /** 外部控制的激活面板 id */
  activeId?: string;
  /** 激活面板变化回调 */
  onActiveIdChange?: (activeId: string) => void;
}

const tabBarPadding = 7;

const useStyles = createStyles(({ token, css }) => ({
  container: css`
    display: flex;
    flex-direction: column;
    /* 撑满父容器宽高 */
    width: 100%;
    height: 100%;
    overflow: hidden;
    background: ${token.colorBgContainer};
  `,

  tabBar: css`
    width: 100%;
    box-sizing: border-box;
    height: 33px;
    padding-inline: ${tabBarPadding}px;
    position: relative;
    display: flex;
    align-items: center;
    border-bottom: 1px solid ${token.colorBorderSecondary};
    background: ${token.colorBgContainer};
    flex-shrink: 0;
    overflow-x: auto;
    overflow-y: hidden;

    /* 滚动条细化 */
    &::-webkit-scrollbar {
      height: 5px;
    }
    &::-webkit-scrollbar-thumb {
      background: ${token.colorFill};
      border-radius: 3px;
    }
  `,

  tabItem: css`
    height: 26px;
    display: flex;
    flex: 1 1 0;
    min-width: 0;
    align-items: center;
    justify-content: center;
    padding: 0;
    border: 0;
    background: transparent;
    font-family: inherit;
    font-size: 13px;
    cursor: pointer;
    color: ${token.colorTextSecondary};
    white-space: nowrap;
    transition: color 0.2s, background-color 0.2s;
    user-select: none;
    position: relative;
    bottom: -1px;

    &:hover:not(:disabled) {
      color: ${token.colorText};
      background: ${token.colorFillTertiary};
    }

    &:disabled {
      color: ${token.colorTextDisabled};
      cursor: default;
    }
  `,

  tabLabel: css`
    display: flex;
    align-items: center;
    gap: 4px;
    white-space: nowrap;
    padding-inline: 3px;
  `,

  tabLabelIconOnly: css`
    max-width: 100%;
    padding: 0;

    span, svg {
      min-width: 0;
      max-width: 100%;
    }
  `,

  tabMeasure: css`
    position: absolute;
    width: 0;
    height: 0;
    overflow: hidden;
    visibility: hidden;
    pointer-events: none;
    font-size: 13px;
    font-weight: 500;

    > span {
      width: max-content;
    }
  `,

  tabItemActive: css`
    color: ${token.colorPrimary};
    background: ${token.colorBgContainer};
    border-color: ${token.colorBorderSecondary};
    border-bottom-color: ${token.colorBgContainer};
    font-weight: 500;

    &:hover {
      color: ${token.colorPrimary};
      background: ${token.colorBgContainer};
    }
  `,

  // 内容区：撑满剩余高度，宽度100%，默认无 padding
  tabContent: css`
    flex: 1;
    width: 100%;
    min-width: 0;
    overflow: auto;
    box-sizing: border-box;
  `,

  // 有 padding 的内容区变体
  tabContentPadded: css`
    padding: 8px;
  `,
}));

const RightSidebar: React.FC<RightSidebarProps> = ({
                                    panels,
                                    children,
                                    defaultActiveId,
                                    activeId,
                                    onActiveIdChange,
                                  }) => {
  const { styles, cx } = useStyles();
  const tabBar = useRef<HTMLDivElement>(null);
  const tabMeasure = useRef<HTMLDivElement>(null);
  const iconsOnly = useSidebarTabIcons(tabBar, tabMeasure, panels?.length ?? 0, tabBarPadding * 2);

  const [innerActiveId, setInnerActiveId] = useState<string>(
    () => activeId ?? defaultActiveId ?? panels?.[0]?.id ?? '',
  );

  useEffect(() => {
    if (activeId) {
      setInnerActiveId(activeId);
    }
  }, [activeId]);

  const handleTabClick = (nextActiveId: string) => {
    setInnerActiveId(nextActiveId);
    onActiveIdChange?.(nextActiveId);
  };

  // ── children 模式：无 Tab，直接渲染 ──
  if (!panels || panels.length === 0) {
    return (
      <div className={styles.container}>
        <div className={cx(styles.tabContent, styles.tabContentPadded)}>
          {children}
        </div>
      </div>
    );
  }

  // ── panels 模式：渲染 Tab 栏 + 内容 ──
  const activePanel = panels.find((p) => p.id === innerActiveId && !p.disabled)
    ?? panels.find((panel) => !panel.disabled);

  return (
    <div className={styles.container}>
      {/* Tab 栏（多于 1 个面板才显示） */}
      {panels.length > 1 && (
        <div ref={tabBar} className={styles.tabBar}>
          <div ref={tabMeasure} className={styles.tabMeasure} aria-hidden="true">
            {panels.map(panel => <span key={panel.id} className={styles.tabLabel}>
              {panel.icon}<span>{panel.name}</span>
            </span>)}
          </div>
          {panels.map((panel) => (
            <Tooltip key={panel.id} title={iconsOnly && panel.icon ? panel.name : undefined}
                     trigger={['hover', 'focus']}>
              <button
                type="button"
                disabled={panel.disabled}
                aria-label={panel.name}
                aria-pressed={panel.id === activePanel?.id}
                className={cx(styles.tabItem, panel.id === activePanel?.id && styles.tabItemActive)}
                onClick={() => handleTabClick(panel.id)}
              >
                <span className={cx(styles.tabLabel, iconsOnly && !!panel.icon && styles.tabLabelIconOnly)}>
                  {panel.icon && <span aria-hidden="true">{panel.icon}</span>}
                  {(!iconsOnly || !panel.icon) && <span>{panel.name}</span>}
                </span>
              </button>
            </Tooltip>
          ))}
        </div>
      )}

      {/* 全部面板挂载，display 切换避免状态丢失。用 React.memo 包裹内容容器防止不必要重渲染。 */}
      {panels.map((panel) => (
        <div
          key={panel.id} // key 稳定（panel.id 不变），div 不会卸载重建
          className={cx(
            styles.tabContent,
            // noPadding=true（如 CatalogTreeSidebar）不加内边距
            !panel.noPadding && styles.tabContentPadded,
          )}
          style={{
            display: panel.id === activePanel?.id ? 'flex' : 'none',
            flexDirection: 'column',
          }}
        >
          {panel.component}
        </div>
      ))}
    </div>
  );
}

export default RightSidebar;
