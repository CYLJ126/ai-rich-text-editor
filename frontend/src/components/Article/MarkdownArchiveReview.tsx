import type {BatchImportPreview, MarkdownFileReview, MarkdownImportIssue} from '@/services/arte-article/collaboration';
import type {ImportTaskPreview} from '@/services/arte-article/importTasks';
import {Alert, Button, Collapse, Space, Typography} from 'antd';

const kindLabel = {
  BLOCKING: '需要处理',
  COMPATIBLE: '兼容处理',
  REPAIRED: '已修复',
};

const kindOrder = {BLOCKING: 0, COMPATIBLE: 1, REPAIRED: 2};

function issueLocation(issue: MarkdownImportIssue) {
  if (issue.line == null) return undefined;
  return issue.endLine != null && issue.endLine !== issue.line
    ? `第 ${issue.line}–${issue.endLine} 行` : `第 ${issue.line} 行`;
}

function fileSummary(review: MarkdownFileReview) {
  return [
    review.blockingCount ? `${review.blockingCount} 处需要处理` : '',
    review.compatibilityCount ? `${review.compatibilityCount} 处兼容处理` : '',
    review.repairedCount ? `${review.repairedCount} 处已修复` : '',
    review.attachmentReferences != null ? `${review.attachmentReferences} 处附件引用` : '',
  ].filter(Boolean).join(' · ');
}

export function MarkdownArchiveReview({preview, summary, busy, onConfirm}: {
  preview: BatchImportPreview;
  summary?: ImportTaskPreview;
  busy: boolean;
  onConfirm: (compatible: boolean) => void;
}) {
  const reviews = preview.reviews ?? [];
  const blocked = summary ? summary.blockingIssueCount > 0 : reviews.some(review => review.blockingCount > 0);
  const compatible = summary?.compatibleArticleCount ?? reviews.filter(review => review.compatibilityCount > 0).length;
  const repaired = summary?.repairedIssueCount ?? reviews.reduce((sum, review) => sum + review.repairedCount, 0);
  const visible = [...reviews].sort((a, b) =>
    Number(b.blockingCount > 0) - Number(a.blockingCount > 0)
    || Number(b.compatibilityCount > 0) - Number(a.compatibilityCount > 0)
    || Number(b.repairedCount > 0) - Number(a.repairedCount > 0));
  const firstIssue = visible.find(review => review.blockingCount > 0 || review.compatibilityCount > 0);
  const files = summary?.articleCount ?? (reviews.length || preview.paths.length);

  return <Space vertical className="w-full">
    <Typography.Text>已检查 {files} 篇文章 · {preview.attachmentCount} 个附件
      {repaired > 0 && ` · 已修复 ${repaired} 处`}</Typography.Text>
    {blocked ? <Alert showIcon type="error" title="请处理需要调整的文件并替换 ZIP"/>
      : compatible > 0 && <Alert showIcon type="warning"
        title={`${compatible} 篇文章需要兼容处理`}
        description="确认后会应用下列处理。无法转换的片段将保留为可编辑原文。"/>}
    {reviews.length > 0 ? <Collapse size="small" defaultActiveKey={firstIssue ? [firstIssue.path] : []}
      items={visible.map(review => ({
        key: review.path,
        label: <div className="min-w-0">
          <div className="break-all">{review.path}</div>
          <Typography.Text type="secondary" className="text-xs">{fileSummary(review)}</Typography.Text>
        </div>,
        collapsible: review.issues.length === 0 ? 'disabled' : undefined,
        children: <div className="max-h-80 space-y-3 overflow-y-auto">
          {[...review.issues].sort((a, b) => kindOrder[a.kind] - kindOrder[b.kind]).map((issue, index) => (
            <div key={`${issue.code}-${index}`} className="space-y-1">
              <Typography.Text strong>{kindLabel[issue.kind]}{issueLocation(issue) && ` · ${issueLocation(issue)}`}</Typography.Text>
              <div className="break-words">{issue.message}</div>
              {issue.resource && <Typography.Text type="secondary" className="break-all">{issue.resource}</Typography.Text>}
              {issue.source && <pre className="m-0 whitespace-pre-wrap break-all text-xs">{issue.source}</pre>}
            </div>
          ))}
          {review.repairedCount + review.compatibilityCount + review.blockingCount > review.issues.length &&
            <Typography.Text type="secondary">仅列出部分明细。以上汇总包含全部检查结果。</Typography.Text>}
        </div>,
      }))}/>
      : <>
        {preview.warnings.map(warning => <Alert key={warning} type="info" title={warning}/>)}
        <ul className="max-h-64 overflow-auto">{preview.paths.map(path => <li key={path}>{path}</li>)}</ul>
      </>}
    {!blocked && files > 0 && <Button type="primary" loading={busy}
      onClick={() => onConfirm(compatible > 0)}>
      {compatible > 0 ? `按兼容方式导入 ${files} 篇` : '确认批量导入'}
    </Button>}
  </Space>;
}
