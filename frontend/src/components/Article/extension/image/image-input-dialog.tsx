import {i18nText} from '@/utils/i18n';
import {CloudDownloadOutlined, UploadOutlined} from '@ant-design/icons';
import {Button, Input, InputNumber, Modal, theme, Typography, Upload} from 'antd';
import ArticleTooltip from '@/components/Article/components/ArticleTooltip';
import {ARTICLE_IMAGE_ACCEPT, isArticleImageFile} from '@/services/arte-article/collaboration';
import {useEffect, useRef, useState} from 'react';
import {isAbsoluteHttpUrl} from '../MyLink/linkUrl';
import {useEditorDialogShortcut} from '../../components/editor/editorDialogShortcut';

export interface ImageAttributes {
  src: string;
  alt: string | null;
  title: string | null;
  width: number | null;
  height: number | null;
}

export interface ImportedImage {
  id: string;
  address: string;
  file: Blob;
}

export const DEFAULT_IMAGE_ATTRIBUTES: ImageAttributes = {
  src: '',
  alt: null,
  title: null,
  width: null,
  height: null,
};

function isValidImageSource(src: string) {
  try {
    const baseUrl =
      typeof window === 'undefined' ? 'http://localhost' : window.location.href;
    const url = new URL(src, baseUrl);
    return url.protocol === 'http:' || url.protocol === 'https:';
  } catch {
    return false;
  }
}

export function ImageInputDialog({
  value,
  isOpen,
  onOpenChange,
  onSubmit,
                                   onImport,
                                   onUpload,
                                   httpsOnly = false,
                                   attachmentAddress,
}: {
  value?: Partial<ImageAttributes>;
  isOpen: boolean;
  onOpenChange: (open: boolean) => void;
  onSubmit: (attributes: ImageAttributes, imported?: ImportedImage) => void;
  onImport?: (url: string) => Promise<ImportedImage>;
  onUpload?: (file: File) => Promise<void>;
  httpsOnly?: boolean;
  attachmentAddress?: string;
}) {
  const {token} = theme.useToken();
  const [attributes, setAttributes] = useState<ImageAttributes>({
    ...DEFAULT_IMAGE_ATTRIBUTES,
    ...value,
  });
  const [error, setError] = useState<string>();
  const [imported, setImported] = useState<ImportedImage>();
  const [pendingAction, setPendingAction] = useState<'import' | 'upload'>();
  const actionPending = useRef(false);
  const busy = !!pendingAction;
  const shortcut = useEditorDialogShortcut();

  useEffect(() => {
    if (!isOpen) return;

    setAttributes({...DEFAULT_IMAGE_ATTRIBUTES, ...value});
    setError(undefined);
    setImported(undefined);
  }, [isOpen, value]);

  const updateAttribute = <Key extends keyof ImageAttributes>(
    key: Key,
    nextValue: ImageAttributes[Key],
  ) => {
    setAttributes((current) => ({...current, [key]: nextValue}));
    if (key === 'src') {
      setImported(undefined);
      setError(undefined);
    }
  };

  const validatedSource = (requireHttps: boolean) => {
    const src = attributes.src.trim();
    if (!src) {
      setError(i18nText("app.article.image.imageinputdialog.498e200a"));
      return;
    }
    if (requireHttps ? !/^https:\/\//i.test(src) || !isAbsoluteHttpUrl(src) : !isValidImageSource(src)) {
      setError(requireHttps ? '请输入有效的 HTTPS 图片地址' : i18nText("app.article.image.imageinputdialog.c7da297b"));
      return;
    }
    return src;
  };

  const runImageAction = async (kind: 'import' | 'upload', action: () => Promise<void>, fallbackError: string) => {
    if (actionPending.current) return;
    actionPending.current = true;
    setPendingAction(kind);
    setError(undefined);
    try {
      await action();
    } catch (failure) {
      setError(failure instanceof Error ? failure.message : fallbackError);
    } finally {
      actionPending.current = false;
      setPendingAction(undefined);
    }
  };

  const importImage = () => {
    if (!onImport || imported || actionPending.current) return;
    const src = validatedSource(true);
    if (src) void runImageAction('import', async () => setImported(await onImport(src)), '图片导入失败');
  };

  const handleSubmit = () => {
    if (actionPending.current) return;
    const src = imported || (attachmentAddress && attributes.src.trim() === attachmentAddress)
      ? '' : validatedSource(httpsOnly);
    if (src === undefined) return;
    try {
      onSubmit({
        src,
        alt: attributes.alt?.trim() || null,
        title: attributes.title?.trim() || null,
        width: attributes.width && attributes.width > 0 ? attributes.width : null,
        height: attributes.height && attributes.height > 0 ? attributes.height : null,
      }, imported);
    } catch (failure) {
      setError(failure instanceof Error ? failure.message : '无法插入图片');
    }
  };

  const fieldStyle = {
    display: 'flex',
    flexDirection: 'column' as const,
    gap: 6,
  };

  return (
    <Modal
      wrapProps={shortcut?.wrapProps}
      open={isOpen}
      title={value ? i18nText("app.article.image.imageinputdialog.aba31061") : i18nText("app.article.image.imageinputdialog.13ae2a60")}
      width={640}
      mask={{closable: false}}
      closable={!busy}
      keyboard={!busy}
      onCancel={() => !actionPending.current && onOpenChange(false)}
      destroyOnHidden
      footer={
        <div style={{display: 'flex', justifyContent: 'flex-end', gap: 8}}>
          <Button {...shortcut?.cancelButtonProps} disabled={busy}
                  onClick={() => onOpenChange(false)}>{i18nText("app.article.image.imageinputdialog.e1ce6692")}</Button>
          <Button {...shortcut?.okButtonProps} type="primary" disabled={busy} onClick={handleSubmit}>
            {value ? i18nText("app.article.image.imageinputdialog.7cf8b53a") : i18nText("app.article.image.imageinputdialog.7c01f1e5")}
          </Button>
        </div>
      }
    >
      <div style={{display: 'flex', flexDirection: 'column', gap: 16}}>
        {onUpload && <Upload accept={ARTICLE_IMAGE_ACCEPT} showUploadList={false} disabled={busy}
                             beforeUpload={file => {
                               if (isArticleImageFile(file)) {
                                 void runImageAction('upload', () => onUpload(file), '图片上传失败');
                               } else {
                                 setError(i18nText('app.article.image.imageinputdialog.uploadFormats'));
                               }
                               return false;
                             }}>
          <Button disabled={busy} loading={pendingAction === 'upload'} icon={<UploadOutlined/>}>
            {i18nText('app.article.image.imageinputdialog.uploadImage')}
          </Button>
        </Upload>}
        <div style={fieldStyle}>
          <label htmlFor="image-src">{i18nText("app.article.image.imageinputdialog.db65d8e7")}</label>
          <div className="flex items-center gap-2">
            <Input
              id="image-src"
              value={imported?.address ?? attributes.src}
              status={error ? 'error' : undefined}
              disabled={busy}
              placeholder="https://.../image.jpg"
              autoFocus
              onChange={(event) => updateAttribute('src', event.target.value)}
              onPressEnter={event => {
                if (!shortcut || !(event.ctrlKey || event.metaKey)) handleSubmit();
              }}
            />
            {onImport &&
              <ArticleTooltip title="导入为文章附件" autoAdjustOverflow={false} placement="bottom">
                <Button icon={<CloudDownloadOutlined/>} loading={pendingAction === 'import'} disabled={busy}
                        aria-label="导入为文章附件" onClick={() => void importImage()}/>
              </ArticleTooltip>}
          </div>
          {imported && <div role="status" className="rounded px-2 py-1"
                            style={{color: token.colorSuccessText, backgroundColor: token.colorSuccessBg}}>
            已导入图片，链接地址已更新
          </div>}
          {error && <Typography.Text type="danger" role="alert">{error}</Typography.Text>}
        </div>

        <div
          style={{
            display: 'grid',
            gridTemplateColumns: 'repeat(2, minmax(0, 1fr))',
            gap: 16,
          }}
        >
          <label htmlFor="image-alt" style={fieldStyle}>
            <span>{i18nText("app.article.image.imageinputdialog.412a3297")}</span>
            <Input
              id="image-alt"
              value={attributes.alt ?? ''}
              placeholder={i18nText("app.article.image.imageinputdialog.0dab141a")}
              onChange={(event) => updateAttribute('alt', event.target.value)}
            />
          </label>

          <label htmlFor="image-title" style={fieldStyle}>
            <span>{i18nText("app.article.image.imageinputdialog.9439d1cb")}</span>
            <Input
              id="image-title"
              value={attributes.title ?? ''}
              placeholder={i18nText("app.article.image.imageinputdialog.7a8a1f88")}
              onChange={(event) => updateAttribute('title', event.target.value)}
            />
          </label>

          <label htmlFor="image-width" style={fieldStyle}>
            <span>{i18nText("app.article.image.imageinputdialog.bee2c25e")}</span>
            <InputNumber
              id="image-width"
              aria-label={i18nText("app.article.image.imageinputdialog.dc49744e")}
              style={{width: '100%'}}
              min={1}
              precision={0}
              suffix="px"
              placeholder={i18nText("app.article.image.imageinputdialog.8674be98")}
              value={attributes.width}
              onChange={(nextValue) =>
                updateAttribute(
                  'width',
                  typeof nextValue === 'number' ? nextValue : null,
                )
              }
            />
          </label>

          <label htmlFor="image-height" style={fieldStyle}>
            <span>{i18nText("app.article.image.imageinputdialog.feab32c6")}</span>
            <InputNumber
              id="image-height"
              aria-label={i18nText("app.article.image.imageinputdialog.087fcf11")}
              style={{width: '100%'}}
              min={1}
              precision={0}
              suffix="px"
              placeholder={i18nText("app.article.image.imageinputdialog.e355fd16")}
              value={attributes.height}
              onChange={(nextValue) =>
                updateAttribute(
                  'height',
                  typeof nextValue === 'number' ? nextValue : null,
                )
              }
            />
          </label>
        </div>

        <Typography.Text type="secondary">
          {i18nText("app.article.image.imageinputdialog.7b6bd501")}
        </Typography.Text>
      </div>
    </Modal>
  );
}
