import {Collapse, type CollapseProps} from 'antd';
import './chatSettingsCollapse.css';

export default function ChatSettingsCollapse({
                                               compact,
                                               ...props
                                             }: Pick<CollapseProps, 'activeKey' | 'items' | 'onChange'> & {
  compact?: boolean;
}) {
  return <Collapse className={compact ? 'chat-settings-collapse-compact' : 'mb-3'} {...props}/>;
}
