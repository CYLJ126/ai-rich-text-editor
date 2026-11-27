import {Button, Flex, Popover, Tooltip, Typography} from 'antd';
import {useState} from 'react';

export const COMMON_CHAT_EXAMPLES = [
  '给我推荐一份健康的早餐食谱',
  '中国书法历史上有过哪些名家名作',
  '分析一下当前 AI 发展趋势',
  '如何制作一杯橙C美式',
  '用简洁的语言解释量子计算',
] as const;

export default function ChatExamples({assistantExamples, disabled, onSelect}: {
  assistantExamples?: string[];
  disabled: boolean;
  onSelect: (value: string) => void;
}) {
  const [open, setOpen] = useState(false);
  const examples = assistantExamples?.filter(value => value.trim()) ?? [];
  const renderExample = (value: string, index: number) => <Tooltip key={`${index}:${value}`} title={value}
                                                                   trigger={['hover', 'focus']}>
    <Button className="ainew-example-item" type="text" disabled={disabled} aria-label={value}
            onClick={() => {
              setOpen(false);
              onSelect(value);
            }}><span>{value}</span></Button>
  </Tooltip>;
  return <Popover open={open} onOpenChange={setOpen} trigger="click" placement="topLeft" destroyOnHidden content={
    <Flex vertical gap={6} role="dialog" className="ainew-examples tiny-scrollbar" aria-label="示例问题列表">
      <Typography.Text type="secondary">常用示例</Typography.Text>
      {COMMON_CHAT_EXAMPLES.map(renderExample)}
      {examples.length > 0 && <><Typography.Text
        type="secondary">助手示例</Typography.Text>{examples.map(renderExample)}</>}
    </Flex>}>
    <Button className="ainew-composer-control" size="small" color="default" variant="outlined" aria-haspopup="dialog"
            aria-expanded={open}>示例问题</Button>
  </Popover>;
}
