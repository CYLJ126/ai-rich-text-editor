import {Alert, Button, Drawer, Select, Space, Tag} from 'antd';
import {useEffect, useState} from 'react';
import {
  collaborationWrite,
  downloadExport,
  type ExportJob,
  type FileFormat,
  formats
} from '@/services/arte-article/collaboration';
import {articlePost, type ArticleTarget} from '@/services/arte-article/writing';
import {errorText} from './ArticleDiscussionPanel';

export function ArticleExportPanel({target, revisionNo, open, close, fixedFormat}:
                                   {
                                     target: ArticleTarget; revisionNo: number; open: boolean; close: () => void;
                                     fixedFormat?: FileFormat
                                   }) {
  const [format, setFormat] = useState<FileFormat>(fixedFormat ?? 'ZIP');
  const [job, setJob] = useState<ExportJob>();
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState('');
  const {tenantId, workspaceId} = target.scope;
  useEffect(() => {
    if (job?.state !== 'PENDING' || !open) return;
    const controller = new AbortController();
    const timer = setTimeout(() => void articlePost<ExportJob>('exports/status', {
      scope: {tenantId, workspaceId}, id: job.id,
    }, controller.signal).then(setJob).catch(failure => {
      if (!controller.signal.aborted) setError(errorText(failure));
    }), 1500);
    return () => {
      clearTimeout(timer);
      controller.abort();
    };
  }, [job, open, tenantId, workspaceId]);

  const create = async () => {
    setBusy(true);
    setError('');
    try {
      setJob((await collaborationWrite<ExportJob>('exports/create', {target, revisionNo, format})).value);
    } catch (failure) {
      setError(errorText(failure));
    } finally {
      setBusy(false);
    }
  };

  return <Drawer open={open} onClose={close} title={fixedFormat === 'MARKDOWN' ? '导出 Markdown' : '导出正式修订'}>
    <Space direction="vertical" className="w-full">
      {error && <Alert type="warning" title={error} showIcon/>}
      {!fixedFormat && <Select value={format} options={formats} onChange={setFormat} className="w-full"/>}
      {format !== 'ZIP' && <Alert type="info" title={format === 'JSON' ? '保留正文结构，含附件的文档请选择文章包。' :
        fixedFormat ? '富文本结构与附件可能转换为文字。' : '富文本结构与附件可能降级为文字。请选择文章包以保留内容。'}/>}
      <Button type="primary" loading={busy} disabled={job?.state === 'PENDING' && !error}
              onClick={() => void create()}>生成修订 {revisionNo} 的文件</Button>
      {job && <Space>
        <Tag>{({
          PENDING: '等待生成',
          READY: '可下载',
          FAILED: '生成失败',
          DENIED: '权限不足'
        } as Record<string, string>)[job.state] || job.state}</Tag>
        {job.state === 'READY' && <Button
          onClick={() => void downloadExport(target.scope, job).catch(failure => setError(errorText(failure)))}>下载</Button>}
      </Space>}
    </Space>
  </Drawer>;
}
