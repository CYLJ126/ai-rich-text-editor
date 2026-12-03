import {Button, Tooltip} from 'antd';
import {type ReactNode, useRef} from 'react';
import {useActionNotice} from './useActionNotice';
import './chatPanels.css';

export default function ChatCopyButton({text, label, icon}: {
  text: string;
  label: string;
  icon?: ReactNode;
}) {
  const [notice, setNotice] = useActionNotice();
  const attempt = useRef(0);

  async function copy() {
    const current = ++attempt.current;
    try {
      await navigator.clipboard.writeText(text);
      if (attempt.current === current) {
        setNotice('已复制', 1_500);
      }
    } catch {
      if (attempt.current === current) {
        setNotice('复制失败，请选择文字后手动复制。');
      }
    }
  }

  return <span className="ai-copy-control">
    {icon ? <Tooltip title={notice ? null : label}>
      <Button type="text" size="small" aria-label={label} icon={icon} onClick={() => void copy()}/>
    </Tooltip> : <Button size="small" onClick={() => void copy()}>{label}</Button>}
    <span role="status" className="ai-copy-notice">{notice}</span>
  </span>;
}
