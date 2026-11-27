import {BulbOutlined} from '@ant-design/icons';
import {Button, Dropdown, Tooltip} from 'antd';
import {useState} from 'react';
import type {ThinkingCapability} from '@/services/arte-ai/types';

export function ThinkingControl({capability, value, disabled, onChange}: {
  capability: ThinkingCapability;
  value: string;
  disabled: boolean;
  onChange: (value: string) => void;
}) {
  const [open, setOpen] = useState(false);
  const choice = capability.options.find(item => item.value === value);
  const label = '思考：' + (choice?.label ?? '请选择');
  const enabled = !!choice && value !== 'off';
  const className = `ainew-thinking-control${enabled ? ' is-enabled' : ''}`;
  return <div className="ainew-model-actions" role="group" aria-label="模型能力">
    {capability.configurable ? <Dropdown disabled={disabled} trigger={['click']} placement="topLeft"
                                         autoFocus open={open && !disabled} onOpenChange={setOpen} menu={{
      selectable: true, selectedKeys: [value],
      items: capability.options.map(option => ({key: option.value, label: option.label})),
      onClick: ({key}) => {
        onChange(key);
        setOpen(false);
      },
    }}>
      <Button color="default" variant="outlined" size="small" className={`ainew-composer-control ${className}`}
              disabled={disabled} icon={<BulbOutlined/>}
              aria-label={label} aria-haspopup="menu" aria-expanded={open && !disabled}
              title={`${label}。开启思考可能增加响应时间和输出用量。${capability.tools ? '' : '此模型仅支持无工具思考。'}`}
              onKeyDown={event => {
                if (event.key !== 'ArrowDown') return;
                event.preventDefault();
                setOpen(true);
              }}>
        {enabled ? choice.label : '思考'}
      </Button>
    </Dropdown> : <Tooltip title={label}>
      <span className={className} tabIndex={0} aria-label={label}><BulbOutlined aria-hidden/> {choice?.label ?? '思考'}</span>
    </Tooltip>}
  </div>;
}
