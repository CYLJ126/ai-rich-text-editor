import {BulbOutlined, DownOutlined} from '@ant-design/icons';
import {useCallback, useId, useRef, useState} from 'react';
import {runTerminal, type ToolChatStatus} from '@/services/arte-ai/toolChat';
import type {AiScope} from '@/services/arte-ai/types';
import {ThinkingPanel} from './ThinkingPanel';

export function RunThinkingPanel({scope, status, answerStarted, onContent}: {
  scope: AiScope;
  status: ToolChatStatus;
  answerStarted: boolean;
  onContent?: () => void;
}) {
  const terminal = runTerminal(status.state);
  const activeId = !terminal && status.checkpoint.phase === 'WAITING_MODEL' ? status.checkpoint.children[0] : undefined;
  const [choice, setChoice] = useState<{ terminal: boolean; open: boolean }>();
  const expanded = choice?.terminal === terminal ? choice.open : !terminal;
  const [visible, setVisible] = useState<Record<string, boolean>>({});
  const bodyId = useId();
  const body = useRef<HTMLDivElement>(null);
  const follows = useRef(true);
  const steps = status.thinkingSteps ?? [];
  const hasContent = steps.some(step => visible[step.invocationId]);
  const visibility = useCallback((id: string, value: boolean) => {
    setVisible(previous => !!previous[id] === value ? previous : {...previous, [id]: value});
  }, []);

  function updated() {
    if (expanded && activeId && follows.current && body.current) body.current.scrollTop = body.current.scrollHeight;
    onContent?.();
  }

  return <section className="ainew-thinking" hidden={!hasContent}>
    <button type="button" className="ainew-thinking-toggle" aria-expanded={expanded} aria-controls={bodyId}
            onClick={() => {
              follows.current = true;
              setChoice({terminal, open: !expanded});
              onContent?.();
            }}>
      <BulbOutlined aria-hidden/>
      <span>思考过程</span>
      <DownOutlined className="ainew-thinking-chevron" aria-hidden/>
    </button>
    <div id={bodyId} ref={body} className="ainew-thinking-body" hidden={!expanded}
         role="region" aria-label="各轮思考内容" tabIndex={expanded ? 0 : undefined}
         onScroll={event => {
           const box = event.currentTarget;
           follows.current = box.scrollHeight - box.scrollTop - box.clientHeight < 24;
         }}>
      {steps.map(step => <ThinkingPanel key={step.invocationId} id={step.invocationId} scope={scope}
                                        roundIndex={step.roundIndex} active={step.invocationId === activeId}
                                        answerStarted={answerStarted && step.invocationId === activeId}
                                        opened={expanded}
                                        onVisibility={visibility} onContent={updated}/>)}
    </div>
  </section>;
}
