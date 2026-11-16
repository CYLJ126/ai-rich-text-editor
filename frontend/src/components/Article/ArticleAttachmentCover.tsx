import {DeleteOutlined, UploadOutlined} from '@ant-design/icons';
import {Alert, Button, Modal, Space, Upload} from 'antd';
import {useEffect, useRef, useState} from 'react';
import {readAttachment, uploadAttachment} from '@/services/arte-article/collaboration';
import type {ArticleMetadata, ArticleSummary, ArticleTarget} from '@/services/arte-article/writing';
import {i18nText} from '@/utils/i18n';
import {renderCover} from './components/article/ArticleCard';

const label = (key: string) => i18nText('app.article.article.articlecovermodal.' + key);
const coverMedia = ['image/png', 'image/jpeg', 'image/gif'];

function useCoverUrl(target: ArticleTarget, revision: number, attachmentId?: string | null) {
  const {tenantId, workspaceId} = target.scope;
  const {articleId} = target;
  const [loaded, setLoaded] = useState<{ id: string; url: string }>();
  useEffect(() => {
    setLoaded(undefined);
    if (!attachmentId) return;
    const controller = new AbortController();
    let url: string | undefined;
    void readAttachment({
      scope: {tenantId, workspaceId},
      articleId
    }, attachmentId, revision, undefined, controller.signal)
      .then(bytes => {
        if (controller.signal.aborted) return;
        url = URL.createObjectURL(bytes);
        setLoaded({id: attachmentId, url});
      }).catch(() => {
        // The cover can become unavailable when access to the article changes.
      });
    return () => {
      controller.abort();
      if (url) URL.revokeObjectURL(url);
    };
  }, [tenantId, workspaceId, articleId, revision, attachmentId]);
  return loaded?.id === attachmentId ? loaded?.url : undefined;
}

export function ArticleAttachmentCover({article}: { article: ArticleSummary }) {
  const url = useCoverUrl(article, article.revisionNo, article.coverAttachmentId);
  return renderCover(url ?? article.cover ?? undefined, article.title);
}

export function ArticleAttachmentCoverModal({article, metadata, disabled, uploadEnabled, onClose, onSave}: {
  article: ArticleSummary;
  metadata: ArticleMetadata;
  disabled: boolean;
  uploadEnabled: boolean;
  onClose: () => void;
  onSave: (attachmentId: string | null) => Promise<void>;
}) {
  // undefined keeps the current cover, null clears it, and a file replaces it.
  const [file, setFile] = useState<File | null>();
  const [preview, setPreview] = useState<string>();
  const [busy, setBusy] = useState(false);
  const saving = useRef(false);
  const uploaded = useRef<{ file: File; id: string }>(null);
  const [error, setError] = useState('');
  const currentUrl = useCoverUrl(article, article.revisionNo, metadata.coverAttachmentId);
  useEffect(() => {
    if (!file) {
      setPreview(undefined);
      return;
    }
    const url = URL.createObjectURL(file);
    setPreview(url);
    return () => URL.revokeObjectURL(url);
  }, [file]);

  async function save() {
    if (saving.current || disabled || file === undefined || (file && !uploadEnabled)) return;
    saving.current = true;
    setBusy(true);
    setError('');
    try {
      if (file && uploaded.current?.file !== file) {
        const attachment = await uploadAttachment(article.scope, file);
        uploaded.current = {file, id: attachment.id};
      }
      await onSave(file ? uploaded.current!.id : null);
      onClose();
    } catch (failure) {
      setError(failure instanceof Error ? failure.message : label('15c989b4'));
    } finally {
      saving.current = false;
      setBusy(false);
    }
  }

  return <Modal open title={label('3480ee81')} okText={label('f29e631f')} cancelText={label('6907f718')}
                confirmLoading={busy} okButtonProps={{disabled: disabled || file === undefined}}
                closable={!busy} mask={{closable: !busy}} keyboard={!busy}
                onCancel={() => !busy && onClose()} onOk={() => void save()}>
    {renderCover(file ? preview : file === undefined ? currentUrl ?? metadata.cover ?? undefined : undefined,
      label('799b2c41'))}
    {error && <Alert className="mt-3" showIcon type="error" title={error}/>}
    {!uploadEnabled && <Alert className="mt-3" showIcon type="info" title="当前未启用文章附件上传。"/>}
    <Space className="mt-3">
      <Button icon={<DeleteOutlined aria-hidden/>} disabled={busy || file === null || (file === undefined &&
        !metadata.cover && !metadata.coverAttachmentId)} onClick={() => {
        setError('');
        setFile(null);
      }}>{label('404e21e3')}</Button>
      <Upload accept={coverMedia.join(',')} showUploadList={false} disabled={busy || disabled || !uploadEnabled}
              beforeUpload={selected => {
                if (!coverMedia.includes(selected.type) || !selected.size || selected.size > 8 * 1024 * 1024) {
                  setError('请选择 8 MiB 以内的 PNG、JPEG 或 GIF 图片。');
                } else {
                  setError('');
                  setFile(selected);
                }
                return false;
              }}>
        <Button icon={<UploadOutlined aria-hidden/>}
                disabled={busy || disabled || !uploadEnabled}>{label('707ea8b9')}</Button>
      </Upload>
    </Space>
  </Modal>;
}
