import {useEffect, useState} from 'react';

const STREAM_WAIT_MS = 4000;

const messages = {
  generating: '正在生成…',
  waiting: '暂未收到新内容，仍在等待模型返回…',
  reconnecting: '连接中断，正在恢复接收…',
  polling: '实时连接已中断，正在查询结果…',
  reading: '正在读取完整回复…',
  resultUnavailable: '完整回复暂未读取，当前显示已接收的内容。',
  stopping: '正在确认停止…',
  paused: '状态更新已暂停，可刷新状态。',
  stopped: '已停止生成',
  interrupted: '生成中断 · 已保留部分回复',
  previewInterrupted: '生成中断 · 当前显示已接收的内容',
} as const;

export type ReplyStreamPhase = Exclude<keyof typeof messages, 'waiting'>;

export function ReplyStreamStatus({phase, text, receivedAt}: {
  phase?: ReplyStreamPhase;
  text: string;
  receivedAt?: number
}) {
  const [waitingFor, setWaitingFor] = useState<string>();
  const receiving = phase === 'generating' || phase === 'reconnecting' || phase === 'polling';
  useEffect(() => {
    if (!receiving) {
      setWaitingFor(undefined);
      return;
    }
    const delay = receivedAt === undefined ? STREAM_WAIT_MS : Math.max(0, receivedAt + STREAM_WAIT_MS - Date.now());
    const timer = window.setTimeout(() => setWaitingFor(text), delay);
    return () => window.clearTimeout(timer);
  }, [receiving, text, receivedAt]);

  if (!phase) return null;
  const busy = receiving || phase === 'stopping' || phase === 'reading';
  const label = phase === 'generating' && waitingFor === text ? messages.waiting : messages[phase];
  return <div role="status" className="ai-reply-stream-status">
    {busy && <span className="ai-reply-stream-spinner" aria-hidden="true"/>}
    <span>{label}</span>
  </div>;
}
