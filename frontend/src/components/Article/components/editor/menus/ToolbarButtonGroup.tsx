import React from 'react';
import {ToolbarButtonItem} from "@/types/rt.type";
import {Button, Space} from "antd";
import ArticleTooltip from '@/components/Article/components/ArticleTooltip';

/** 将一组按钮渲染为 Space.Compact，避免在 TSX 中重复逻辑 */
export default function ToolbarButtonGroup({
                                             buttons = [],
                                             justify = 'flex-start',
                                             buttonBarType = 'fix',
                                           }: {
  buttons: ToolbarButtonItem[];
  /** 按钮组的水平对齐方式，默认左对齐 */
  justify?: React.CSSProperties['justifyContent'];
  buttonBarType?: 'fix' | 'float'; // 按钮栏类型，固定栏 fix 或 浮动栏 float
}) {
  return (
    <div
      style={{
        display: 'flex',
        width: '100%',
        justifyContent: justify,
        overflowX: buttonBarType === 'fix' ? 'auto' : 'hidden',
        scrollbarWidth: 'none',
      }}
    >
      <Space.Compact>
        {buttons.map((button) => {
          if (button.renderCustom) {
            return <React.Fragment key={button.key}>{button.renderCustom(buttonBarType)}</React.Fragment>;
          }
          const control = <Button
            size="small"
            aria-label={button.label}
            icon={button.icon}
            disabled={button.disabled}
            loading={button.loading}
            onClick={button.onClick}
          >
            {button.children ?? null}
          </Button>;
          return (
            <ArticleTooltip key={button.key} title={button.tooltip ?? button.label} autoAdjustOverflow={false}
                            wrapTrigger={button.disabled}
                            placement={buttonBarType === 'fix' ? 'bottom' : 'top'}>
              {control}
            </ArticleTooltip>
          );
        })}
      </Space.Compact>
    </div>
  );
}
