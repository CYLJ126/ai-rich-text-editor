import {BulbOutlined, DownOutlined} from '@ant-design/icons';
import {useEffect, useId, useLayoutEffect, useRef, useState} from 'react';
import {AiApiError, currentAiCredential} from '@/services/arte-ai/request';
import {getInvocationThinking, type ThinkingView, watchInvocationThinking} from '@/services/arte-ai/thinking';
import type {AiScope} from '@/services/arte-ai/types';

interface Observation {
  view?: ThinkingView;
  issue?: 'recovering' | 'failed' | 'denied';
}

const retryDelays = [400, 1000, 2500];

export function ThinkingPanel({
                                scope,
                                id,
                                active,
                                answerStarted,
                                opened,
                                onToggle,
                                roundIndex,
                                onVisibility,
                                onContent
                              }: {
  scope: AiScope;
  id: string;
  active: boolean;
  answerStarted: boolean;
  opened?: boolean;
  onToggle?: (open: boolean) => void;
  roundIndex?: number;
  onVisibility?: (id: string, visible: boolean) => void;
  onContent?: () => void;
}) {
  const {tenantId, workspaceId} = scope;
  const [credential, setCredential] = useState(currentAiCredential);
  const [observation, setObservation] = useState<Observation>({});
  const [reload, setReload] = useState(0);
  const [checkingHistory, setCheckingHistory] = useState(false);
  const [waiting, setWaiting] = useState(false);
  const detailsId = useId();
  const content = useRef<HTMLDivElement>(null);
  const follows = useRef(true);
  const view = observation.view;
  const expanded = opened ?? (!!view && !view.terminal);
  const grouped = roundIndex !== undefined;

  useEffect(() => {
    if (!active || answerStarted || view?.state !== 'WAITING') {
      setWaiting(false);
      return;
    }
    const timer = setTimeout(() => setWaiting(true), 900);
    return () => clearTimeout(timer);
  }, [active, answerStarted, view?.state]);

  useEffect(() => {
    const checkAccount = () => {
      if (currentAiCredential() !== credential) {
        setObservation({});
        setCheckingHistory(false);
        setCredential(currentAiCredential());
      }
    };
    window.addEventListener('storage', checkAccount);
    window.addEventListener('focus', checkAccount);
    return () => {
      window.removeEventListener('storage', checkAccount);
      window.removeEventListener('focus', checkAccount);
    };
  }, [credential]);

  useEffect(() => {
    const controller = new AbortController();
    const request = {scope: {tenantId, workspaceId}, invocationId: id};
    const current = () => !controller.signal.aborted && currentAiCredential() === credential;
    let retry: ReturnType<typeof setTimeout> | undefined;
    let paint: number | undefined;
    let received: ThinkingView | undefined;

    function receive(value: ThinkingView) {
      if (!current()) return;
      received = value;
      if (paint !== undefined) cancelAnimationFrame(paint);
      const render = () => {
        if (!current()) return;
        setObservation({view: value});
        setCheckingHistory(false);
      };
      if (value.terminal || value.state === 'DISABLED') render();
      else paint = requestAnimationFrame(render);
    }

    async function observe(failures = 0) {
      if (!current()) return;
      try {
        if (!active || failures > 0) {
          const latest = await getInvocationThinking(request, controller.signal);
          receive(latest);
          if (latest.terminal || latest.state === 'DISABLED' || !current()) return;
        }
        await watchInvocationThinking(request, receive, controller.signal);
      } catch (error) {
        if (!current()) return;
        if (paint !== undefined) cancelAnimationFrame(paint);
        if (error instanceof AiApiError && [401, 403, 404].includes(error.httpStatus)) {
          setObservation({issue: 'denied'});
          setCheckingHistory(false);
          return;
        }
        if (failures < retryDelays.length) {
          setObservation(previous => ({view: received ?? previous.view, issue: 'recovering'}));
          retry = setTimeout(() => void observe(failures + 1), retryDelays[failures]);
        } else {
          setObservation(previous => ({view: received ?? previous.view, issue: 'failed'}));
        }
      }
    }

    void observe();
    return () => {
      controller.abort();
      clearTimeout(retry);
      if (paint !== undefined) cancelAnimationFrame(paint);
    };
  }, [active, credential, id, reload, tenantId, workspaceId]);

  useEffect(() => {
    if (observation.issue !== 'denied' && (active || !expanded)) return;
    const recheck = () => {
      setCheckingHistory(true);
      setReload(value => value + 1);
    };
    window.addEventListener('focus', recheck);
    return () => window.removeEventListener('focus', recheck);
  }, [active, expanded, observation.issue]);

  const previousExpanded = useRef(expanded);
  useLayoutEffect(() => {
    if (grouped && expanded && !previousExpanded.current && !active) {
      setCheckingHistory(true);
      setReload(value => value + 1);
    }
    previousExpanded.current = expanded;
  }, [active, expanded, grouped]);

  useEffect(() => {
    if (!grouped || !expanded || active || observation.issue === 'denied') return;
    const timer = setInterval(() => setReload(value => value + 1), 10_000);
    return () => clearInterval(timer);
  }, [grouped, expanded, active, observation.issue]);

  useLayoutEffect(() => {
    if (expanded && active && follows.current && content.current) content.current.scrollTop = content.current.scrollHeight;
  }, [expanded, active, view]);

  const allowed = currentAiCredential() === credential && observation.issue !== 'denied' && view?.state !== 'DISABLED';
  const blocks = view?.blocks.filter(block => !!block.text) ?? [];
  const issue = observation.issue;
  const emptyStatus = issue === 'failed' ? '思考内容读取失败' : issue === 'recovering' ? '正在恢复思考内容…'
    : view?.state === 'UNAVAILABLE' ? '思考内容无法恢复' : waiting && active && !answerStarted ? '正在等待模型输出…' : '';
  const visible = allowed && (!!blocks.length || !!emptyStatus);
  useEffect(() => {
    onVisibility?.(id, visible);
  }, [id, onVisibility, visible]);
  const contentUpdated = useRef(onContent);
  contentUpdated.current = onContent;
  useEffect(() => {
    if (visible && expanded) contentUpdated.current?.();
  }, [visible, expanded, view, emptyStatus]);

  if (!allowed) return null;
  if (!blocks.length) {
    return emptyStatus ?
      <div className="ainew-thinking-notice" role="status">{grouped && `第 ${roundIndex + 1} 轮 · `}{emptyStatus}
      {issue === 'failed' && <button type="button" onClick={() => setReload(value => value + 1)}>重试</button>}
    </div> : null;
  }

  const label = blocks.every(block => block.kind === 'SUMMARY') ? '思考摘要' : '思考过程';
  const status = issue === 'failed' ? '读取失败' : issue === 'recovering' ? '正在恢复'
    : view?.state === 'TRUNCATED' ? '已截断' : view?.state === 'INCOMPLETE' ? '未完成'
      : view?.state === 'STREAMING' && active && !answerStarted ? '思考中'
        : view?.state === 'UNAVAILABLE' ? '部分内容无法恢复' : '';

  function toggle() {
    follows.current = true;
    if (!expanded && !active) {
      setCheckingHistory(true);
      setReload(value => value + 1);
    }
    onToggle?.(!expanded);
  }

  const paragraphs = checkingHistory
    ? <div role="status">{issue === 'failed' ? '思考内容读取失败' : '正在读取思考内容…'}</div>
    : blocks.map(block => <div className="ainew-thinking-text" key={block.blockId}>{block.text}</div>);
  const retry = issue === 'failed' && <button type="button" onClick={() => setReload(value => value + 1)}>重试</button>;
  if (grouped) return <section className="ainew-thinking-step" aria-label={`第 ${roundIndex + 1} 轮${label}`}>
    <div className="ainew-thinking-status">第 {roundIndex + 1} 轮 · {label}{status && ` · ${status}`}</div>
    {paragraphs}{retry}
  </section>;

  return <section className="ainew-thinking">
    <button type="button" className="ainew-thinking-toggle" aria-expanded={expanded} aria-controls={detailsId}
            onClick={toggle}>
      <BulbOutlined aria-hidden/>
      <span>{label}</span>
      {status && <span className="ainew-thinking-status">{status}</span>}
      <DownOutlined className="ainew-thinking-chevron" aria-hidden/>
    </button>
    <div className="ainew-thinking-body" id={detailsId} hidden={!expanded} ref={content}
         tabIndex={expanded ? 0 : undefined} role="region" aria-label={label}
         onScroll={event => {
           const box = event.currentTarget;
           follows.current = box.scrollHeight - box.scrollTop - box.clientHeight < 24;
         }}>
      {paragraphs}{retry}
    </div>
  </section>;
}
