import {Tooltip, type TooltipProps} from 'antd';
import {cloneElement, isValidElement, type CSSProperties} from 'react';

type TriggerProps = {
  'aria-label'?: string;
  disabled?: boolean;
  style?: CSSProperties;
};

type ArticleTooltipProps = TooltipProps & {
  label?: string;
  /** 给可能被禁用的按钮提供稳定的悬浮目标。 */
  wrapTrigger?: boolean;
};

export default function ArticleTooltip({
                                         children,
                                         label,
                                         title = label,
                                         wrapTrigger = false,
                                         placement = 'bottom',
                                         trigger = ['hover', 'focus'],
                                         ...props
                                       }: ArticleTooltipProps) {
  const element = isValidElement<TriggerProps>(children) ? children : undefined;
  const disabled = wrapTrigger && element?.props.disabled === true;
  const control = element && (label || disabled) ? cloneElement(element, {
    'aria-label': element.props['aria-label'] ?? label,
    ...(disabled ? {style: {...element.props.style, pointerEvents: 'none'}} : {}),
  }) : children;

  return <Tooltip {...props} title={title} placement={placement} trigger={trigger}>
    {wrapTrigger ? <span style={{display: 'inline-flex', minWidth: 0}}>{control}</span> : control}
  </Tooltip>;
}
