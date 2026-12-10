import {DeleteOutlined, UploadOutlined} from '@ant-design/icons';
import {Alert, Button, Form, Input, Modal, Space, Upload} from 'antd';
import {useEffect, useRef, useState} from 'react';
import {
  ARTICLE_IMAGE_ACCEPT,
  ARTICLE_MAX_SVG_BYTES,
  articleAttachmentMediaType,
  isArticleImageFile,
  readAttachment,
  uploadAttachment,
} from '@/services/arte-article/collaboration';
import type {ArticleMetadata, ArticleSummary, ArticleTarget} from '@/services/arte-article/writing';
import {i18nText} from '@/utils/i18n';
import {renderCover} from './components/article/ArticleCard';
import {isAbsoluteHttpUrl} from './extension/MyLink/linkUrl';

const label = (key: string) => i18nText('app.article.article.articlecovermodal.' + key);

type CoverSource = { kind: 'file'; file: File } | { kind: 'link'; address: string } | { kind: 'clear' };

function validCoverAddress(value: string) {
  if (value.length > 2048) return false;
  if (/^https:\/\//i.test(value)) return isAbsoluteHttpUrl(value);
  if (!value.startsWith('/') || value.startsWith('//') || /[\s\\<>"{}|^`]|%(?![\da-f]{2})/i.test(value)) return false;
  if (/^\/(?:[a-z\d_-]+\/)*richText\/file\/local\/image\/\d{4}\/\d{2}\/[a-f\d]{32}\.(?:png|jpe?g|gif)$/i.test(value)) return true;
  try {
    const path = decodeURIComponent(value.split(/[?#]/, 1)[0]);
    return path.length > 1 && !/\/\/|\\|[\u0000-\u001f\u007f-\u009f]/.test(path)
      && !/^\/arte(?:\/|$)/i.test(path) && !path.split('/').some(part => part === '.' || part === '..');
  } catch {
    return false;
  }
}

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
  onSave: (cover: Pick<ArticleMetadata, 'cover' | 'coverAttachmentId'>) => Promise<void>;
}) {
  const [source, setSource] = useState<CoverSource>();
  const [filePreview, setFilePreview] = useState<string>();
  const [linkPreview, setLinkPreview] = useState<string>();
  const [linkLoad, setLinkLoad] = useState<{ address: string; loaded: boolean }>();
  const [busy, setBusy] = useState(false);
  const saving = useRef(false);
  const uploaded = useRef<{ file: File; id: string }>(null);
  const [error, setError] = useState('');
  const currentUrl = useCoverUrl(article, article.revisionNo, metadata.coverAttachmentId);
  const file = source?.kind === 'file' ? source.file : undefined;
  const address = source?.kind === 'link' ? source.address : source ? '' : metadata.cover ?? '';
  const link = source?.kind === 'link' ? source.address.trim() : '';
  const validLink = link && validCoverAddress(link) ? link : undefined;
  const previewAddress = linkPreview === validLink ? linkPreview : undefined;
  const loadResult = linkLoad?.address === previewAddress ? linkLoad?.loaded : undefined;
  const loaded = loadResult === true;
  const linkError = link && !validLink ? label('invalidAddress')
    : loadResult === false ? label('previewFailed') : '';
  const existingCover = !!(metadata.cover || metadata.coverAttachmentId);
  const changed = !!source && (source.kind === 'file' || (link ? link !== metadata.cover : existingCover));
  const canSave = changed && !disabled && (!file || uploadEnabled) && (!link || loaded);
  const canClear = !!(file || address || (!source && existingCover));

  useEffect(() => {
    setFilePreview(undefined);
    if (!file) return;
    const url = URL.createObjectURL(file);
    setFilePreview(url);
    return () => URL.revokeObjectURL(url);
  }, [file]);

  useEffect(() => {
    setLinkLoad(undefined);
    if (!validLink) return;
    const timer = window.setTimeout(() => setLinkPreview(validLink), 250);
    return () => window.clearTimeout(timer);
  }, [validLink]);

  async function save() {
    if (saving.current || !canSave) return;
    saving.current = true;
    setBusy(true);
    setError('');
    try {
      if (file && uploaded.current?.file !== file) {
        const attachment = await uploadAttachment(article.scope, file);
        uploaded.current = {file, id: attachment.id};
      }
      await onSave({cover: link || null, coverAttachmentId: file ? uploaded.current!.id : null});
      onClose();
    } catch (failure) {
      setError(failure instanceof Error ? failure.message : label('15c989b4'));
    } finally {
      saving.current = false;
      setBusy(false);
    }
  }

  return <Modal open title={label('3480ee81')} okText={label('f29e631f')} cancelText={label('6907f718')}
                confirmLoading={busy} okButtonProps={{disabled: !canSave}}
                closable={!busy} mask={{closable: !busy}} keyboard={!busy}
                onCancel={() => !busy && onClose()} onOk={() => void save()}>
    {renderCover(file ? filePreview : source ? (loadResult === false ? undefined : previewAddress)
        : currentUrl ?? metadata.cover ?? undefined,
      label('799b2c41'), previewAddress ? {
        onLoad: () => setLinkLoad({address: previewAddress, loaded: true}),
        onError: () => setLinkLoad({address: previewAddress, loaded: false}),
      } : undefined)}
    {error && <Alert className="mt-3" showIcon type="error" title={error}/>}
    {!uploadEnabled && <Alert className="mt-3" showIcon type="info" title="当前未启用文章附件上传。"/>}
    <Space className="mt-3">
      <Button icon={<DeleteOutlined aria-hidden/>}
              disabled={busy || disabled || !canClear} onClick={() => {
        setError('');
        setSource({kind: 'clear'});
      }}>{label('404e21e3')}</Button>
      <Upload accept={ARTICLE_IMAGE_ACCEPT} showUploadList={false} disabled={busy || disabled || !uploadEnabled}
              beforeUpload={selected => {
                if (!isArticleImageFile(selected) || !selected.size || selected.size > 8 * 1024 * 1024) {
                  setError(label('invalidFile'));
                } else if (articleAttachmentMediaType(selected) === 'image/svg+xml' && selected.size > ARTICLE_MAX_SVG_BYTES) {
                  setError(label('svgTooLarge'));
                } else {
                  setError('');
                  setSource({kind: 'file', file: selected});
                }
                return false;
              }}>
        <Button icon={<UploadOutlined aria-hidden/>}
                disabled={busy || disabled || !uploadEnabled}>{label('707ea8b9')}</Button>
      </Upload>
    </Space>
    <Form layout="vertical" className="mt-4">
      <Form.Item label={label('address')} htmlFor="article-cover-address" className="!mb-0"
                 validateStatus={linkError ? 'error' : undefined}
                 help={linkError ? <span role="alert">{linkError}</span> : validLink && !loaded
                   ? <span role="status">{label('previewLoading')}</span> : undefined}>
        <Input id="article-cover-address" value={address} placeholder={label('addressPlaceholder')}
               maxLength={2048} disabled={disabled || busy} onChange={event => {
          setError('');
          setSource({kind: 'link', address: event.target.value});
        }}/>
      </Form.Item>
    </Form>
  </Modal>;
}
