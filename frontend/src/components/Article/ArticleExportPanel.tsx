import {CheckOutlined} from '@ant-design/icons';
import {Alert, Button, Drawer, Modal, Select, Space, Tag, theme} from 'antd';
import {useEffect, useRef, useState} from 'react';
import {
  collaborationWrite,
  downloadExport,
  type ExportJob,
  type FileFormat,
  formats
} from '@/services/arte-article/collaboration';
import {articlePost, type ArticleTarget} from '@/services/arte-article/writing';
import {articleExportFileName} from '@/utils/fileUtil';
import {errorText} from './ArticleDiscussionPanel';

export function ArticleExportPanel({target, articleTitle, revisionNo, open, close, fixedFormat}:
                                   {
                                     target: ArticleTarget;
                                     articleTitle: string;
                                     revisionNo: number;
                                     open: boolean;
                                     close: () => void;
                                     fixedFormat?: FileFormat
                                   }) {
  const [format, setFormat] = useState<FileFormat>(fixedFormat ?? 'ZIP');
  const [job, setJob] = useState<ExportJob>();
  const [busy, setBusy] = useState(false);
  const submitting = useRef(false);
  const [pollAttempt, setPollAttempt] = useState(0);
  const {token} = theme.useToken();
  const [error, setError] = useState('');
  const {tenantId, workspaceId} = target.scope;
  useEffect(() => {
    if (job?.state !== 'PENDING' || !open) return;
    const controller = new AbortController();
    const timer = setTimeout(() => void articlePost<ExportJob>('exports/status', {
      scope: {tenantId, workspaceId}, id: job.id,
    }, controller.signal).then(result => {
      if (!controller.signal.aborted) setJob(result);
    }).catch(failure => {
      if (!controller.signal.aborted) setError(errorText(failure));
    }), 1500);
    return () => {
      clearTimeout(timer);
      controller.abort();
    };
  }, [job, open, tenantId, workspaceId, pollAttempt]);

  const markdownDialog = fixedFormat === 'MARKDOWN';
  const markdown = format === 'MARKDOWN';
  const fileName = markdown ? articleExportFileName(articleTitle, 'md') : undefined;
  const generating = busy || (job?.state === 'PENDING' && !error);
  const ready = job?.state === 'READY' && job.format === format && job.revisionNo === revisionNo;
  const complete = markdown && ready;
  const create = async () => {
    if (submitting.current || complete || generating) return;
    setError('');
    if (job?.state === 'PENDING') {
      setPollAttempt(attempt => attempt + 1);
      return;
    }
    if (!markdown) setJob(undefined);
    submitting.current = true;
    setBusy(true);
    try {
      // 服务端回执已按账号、空间和命令类型隔离。网络重试复用同一键。
      const key = markdown ? (job?.state === 'FAILED' || job?.state === 'DENIED'
        ? `markdown-retry-${job.id}` : `markdown-${target.articleId}-r${revisionNo}`) : undefined;
      setJob((await collaborationWrite<ExportJob>('exports/create', {target, revisionNo, format}, key)).value);
    } catch (failure) {
      setError(errorText(failure));
    } finally {
      submitting.current = false;
      setBusy(false);
    }
  };

  const generateButton = complete
    ? <Button disabled icon={<CheckOutlined/>} style={{
      color: token.colorSuccessText,
      backgroundColor: token.colorSuccessBg, borderColor: token.colorSuccessBorder
    }}>生成完成</Button>
    : <Button type="primary" loading={generating} disabled={generating} onClick={() => void create()}>
      {markdownDialog ? '生成' : `生成修订 ${revisionNo} 的文件`}
    </Button>;
  const downloadButton = <Button type={ready ? 'primary' : 'default'} disabled={!ready || generating}
                                 onClick={() => {
                                   if (ready) void downloadExport(target.scope, job, fileName)
                                     .catch(failure => setError(errorText(failure)));
                                 }}>下载</Button>;
  const status = job && <Tag>{({
    PENDING: '等待生成', READY: '可下载', FAILED: '生成失败', DENIED: '权限不足',
  } as Record<string, string>)[job.state] || job.state}</Tag>;
  const warning = error && <Alert type="warning" title={error} showIcon/>;

  if (markdownDialog) return <Modal open={open} centered title="导出 Markdown" onCancel={close}
                                    footer={<Space>{generateButton}{downloadButton}</Space>}>
    <Space orientation="vertical" className="w-full">
      <div>{fileName} · 修订 {revisionNo} {!complete && status}</div>
      <Alert type="info" title="富文本结构与附件可能转换为文字。"/>
      {warning}
    </Space>
  </Modal>;

  return <Drawer open={open} onClose={close} title="导出正式修订">
    <Space orientation="vertical" className="w-full">
      {warning}
      {!fixedFormat && <Select value={format} options={formats} disabled={busy} onChange={value => {
        setFormat(value);
        setJob(undefined);
        setError('');
      }} className="w-full"/>}
      {format !== 'ZIP' && <Alert type="info" title={format === 'JSON' ? '保留正文结构，含附件的文档请选择文章包。' :
        '富文本结构与附件可能降级为文字。请选择文章包以保留内容。'}/>}
      {generateButton}
      {job && <Space>{status}{ready && downloadButton}</Space>}
    </Space>
  </Drawer>;
}
