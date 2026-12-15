import {Alert, Button, Space} from 'antd';
import {useEffect, useState} from 'react';
import {
  type AutomationRun, automationPost, type ChapterReviewFees, type ChapterReviewSource,
} from '@/services/arte-article/automation';
import type {ArticleTarget} from '@/services/arte-article/writing';

export default function ArticleChapterReviewCoverage({run, target}: {run: AutomationRun; target: ArticleTarget}) {
  const [fees, setFees] = useState<ChapterReviewFees>();
  const [feesError, setFeesError] = useState(false);
  const [open, setOpen] = useState<number>();
  const [source, setSource] = useState<ChapterReviewSource>();
  const [sourceError, setSourceError] = useState(false);
  const {id, revision} = run;
  const {articleId, scope: {tenantId, workspaceId}} = target;

  useEffect(() => {
    const request = new AbortController();
    setFees(undefined);
    setFeesError(false);
    void automationPost<ChapterReviewFees>('runs/chapter-review-fees',
      {target: {articleId, scope: {tenantId, workspaceId}}, id}, request.signal).then(value => {
      if (!request.signal.aborted) setFees(value);
    }).catch(() => {
      if (!request.signal.aborted) setFeesError(true);
    });
    return () => request.abort();
  }, [id, revision, articleId, tenantId, workspaceId]);

  useEffect(() => {
    setSource(undefined);
    setSourceError(false);
    if (open === undefined) return;
    const request = new AbortController();
    void automationPost<ChapterReviewSource>('runs/chapter-review-source',
      {target: {articleId, scope: {tenantId, workspaceId}}, id, step: open}, request.signal).then(value => {
      if (!request.signal.aborted) setSource(value);
    }).catch(() => {
      if (!request.signal.aborted) setSourceError(true);
    });
    return () => request.abort();
  }, [open, id, articleId, tenantId, workspaceId]);

  const ranges = run.intent.sources ?? [];
  const completed = ranges.filter((_, index) => !!run.steps[index]?.outputDigest).length;
  const pendingFees = fees?.steps.filter(step => !step.charge && step.state !== 'RELEASED').length ?? 0;
  return <section className="space-y-2" aria-label="逐章审阅覆盖">
    <div>已审阅 {completed} / {ranges.length} 个原文区间 · 另有 1 次汇总</div>
    {fees && <div>已确认费用 {fees.confirmedTotal.amount} {fees.confirmedTotal.currency}
      {pendingFees > 0 && <> · {pendingFees} 步费用待核对</>}</div>}
    {feesError && <Alert type="warning" title="暂时无法读取费用，可核对任务状态后重试。"/>}
    <ol className="space-y-1">
      {ranges.map((ref, index) => <li key={ref.rangeRef}>
        <Space wrap>
          <span>区间 {index + 1} · {run.steps[index]?.outputDigest ? '已审阅' : run.steps[index] ? '待完成' : '未开始'}</span>
          <Button size="small" aria-expanded={open === index} onClick={() => setOpen(open === index ? undefined : index)}>
            {open === index ? '收起原文' : '查看固定原文'}
          </Button>
        </Space>
        {open === index && (sourceError ? <Alert type="warning" title="该修订的原文暂不可读取。"/>
          : source ? <pre className="max-h-64 overflow-auto whitespace-pre-wrap break-words">{source.markdown}</pre>
            : <div role="status">正在读取固定原文…</div>)}
      </li>)}
    </ol>
  </section>;
}
