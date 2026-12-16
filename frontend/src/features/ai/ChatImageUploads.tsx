import React, {useCallback, useEffect, useId, useRef, useState} from 'react';
import {FileOutlined, LeftOutlined, LinkOutlined, PictureOutlined, PlusOutlined} from '@ant-design/icons';
import {Button, ConfigProvider, Flex, Popover, theme, Typography} from 'antd';
import {AiApiError} from '@/services/arte-ai/request';
import {
  CHAT_FILE_FORMAT_NOTICE,
  type ChatDocumentLink,
  type ChatImageDraft,
  type ChatImageTarget,
  DOCUMENT_FORMATS,
  downloadChatDocument,
  IMAGE_FORMATS,
  isChatDocument,
  previewChatImage,
  readChatDocuments,
  readChatImage,
  readImageContent,
  registerChatImage,
  removeChatImage,
  uploadChatImage,
} from '@/services/arte-ai/images';
import {type BrowserContext, readValue, storageKey, writeValue} from './storage';
import './chatImageUploads.css';

const MIME_BY_EXTENSION: Record<string, string> = {
  ...IMAGE_FORMATS,
  ...DOCUMENT_FORMATS,
};
const ACCEPTED_TYPES = new Set(Object.values(MIME_BY_EXTENSION));
const fileAccept = (formats: Readonly<Record<string, string>>) =>
  [...new Set(Object.values(formats)), ...Object.keys(formats).map(extension => `.${extension}`)].join(',');
const ACCEPT = fileAccept(MIME_BY_EXTENSION);
const ATTACHMENT_ACCEPT = {image: fileAccept(IMAGE_FORMATS), document: fileAccept(DOCUMENT_FORMATS)};
const LIMIT = 8 * 1024 * 1024;
const SVG_LIMIT = 1024 * 1024;
const MAX_FILES = 4;
const MAX_DOCUMENTS = 2;
const FILENAME_LIMIT = 200;

type AttachmentKind = keyof typeof ATTACHMENT_ACCEPT;
type AttachmentRestrictions = Partial<Record<AttachmentKind, string>>;

function mediaType(file: File) {
  if (file.type === 'image/x-ms-bmp') {
    return IMAGE_FORMATS.bmp;
  }
  if (file.type === 'image/x-tiff') {
    return IMAGE_FORMATS.tiff;
  }
  if (file.type && file.type !== 'application/octet-stream') {
    return file.type;
  }
  return MIME_BY_EXTENSION[file.name.split('.').at(-1)?.toLowerCase() ?? ''];
}

export function filterChatImageFiles(files: File[]) {
  const accepted = files.filter(file => {
    const type = mediaType(file);
    const limit = type === IMAGE_FORMATS.svg ? SVG_LIMIT : LIMIT;
    return ACCEPTED_TYPES.has(type) && file.size > 0 && file.size <= limit;
  });
  return {accepted, rejected: accepted.length !== files.length};
}

export function ChatImagePicker({onFiles, disabled, text = '添加附件', outlined = false}: {
  onFiles: (files: File[]) => void; disabled?: boolean; text?: string; outlined?: boolean;
}) {
  const input = useRef<HTMLInputElement>(null);
  const openPicker = () => input.current?.click();
  return <>
    <ChatFileInput input={input} accept={ACCEPT} onFiles={onFiles} disabled={disabled}/>
    {outlined ? <Button color="default" variant="outlined" onClick={openPicker} disabled={disabled}>{text}</Button>
      : <button type="button" className="ai-image-button" onClick={openPicker} disabled={disabled}>{text}</button>}
  </>;
}

function ChatFileInput({input, accept, onFiles, disabled}: {
  input: React.Ref<HTMLInputElement>; accept: string; onFiles: (files: File[]) => void; disabled?: boolean;
}) {
  return <input ref={input} type="file" accept={accept} multiple hidden disabled={disabled} onChange={event => {
    const files = Array.from(event.currentTarget.files ?? []);
    event.currentTarget.value = '';
    if (files.length) {
      onFiles(files);
    }
  }}/>;
}

export function ChatAttachmentMenu({unavailable, onFiles, renderMaterials, materialsUnavailable, currentArticle}: {
  unavailable: AttachmentRestrictions;
  onFiles: (files: File[], kind: AttachmentKind) => void;
  renderMaterials?: (onClose: () => void) => React.ReactNode;
  materialsUnavailable?: string;
  currentArticle?: { selected: boolean; unavailable?: string; onAdd: () => void };
}) {
  const {token: {colorText, colorFillTertiary}} = theme.useToken();
  const [page, setPage] = useState<'actions' | 'materials'>();
  const trigger = useRef<React.ComponentRef<typeof Button>>(null);
  const imageInput = useRef<HTMLInputElement>(null);
  const documentInput = useRef<HTMLInputElement>(null);
  const popup = useRef<HTMLDivElement>(null);
  const focusOnOpen = useRef(false);
  const id = useId();
  const focusPopup = useCallback((node: HTMLDivElement | null) => {
    popup.current = node;
    if (node && focusOnOpen.current) {
      focusOnOpen.current = false;
      if (!node.contains(node.ownerDocument.activeElement)) node.focus();
    }
  }, []);

  function showPage(next: 'actions' | 'materials') {
    if (page === next) {
      popup.current?.focus();
    } else {
      focusOnOpen.current = true;
      setPage(next);
    }
  }

  function close() {
    focusOnOpen.current = false;
    setPage(undefined);
    trigger.current?.focus();
  }

  function pick(kind: AttachmentKind) {
    close();
    const input = kind === 'image' ? imageInput : documentInput;
    input.current?.click();
  }

  function action(key: string, label: string, icon: React.ReactNode, reason: string | undefined, onClick: () => void) {
    const description = `${id}-${key}`;
    return <div>
      <Button type="text" block icon={icon} aria-disabled={!!reason} aria-describedby={reason ? description : undefined}
              onClick={() => {
                if (!reason) {
                  onClick();
                }
              }}>{label}</Button>
      {reason && <Typography.Text type="secondary" id={description} className="ai-attachment-reason">{reason}</Typography.Text>}
    </div>;
  }

  return <>
    <ChatFileInput input={imageInput} accept={ATTACHMENT_ACCEPT.image} onFiles={files => onFiles(files, 'image')}/>
    <ChatFileInput input={documentInput} accept={ATTACHMENT_ACCEPT.document} onFiles={files => onFiles(files, 'document')}/>
    <Popover trigger={page === 'materials' ? 'click' : 'hover'} placement="topLeft"
             mouseEnterDelay={0.05} mouseLeaveDelay={0.15} open={!!page}
      onOpenChange={open => {
        if (!open) {
          focusOnOpen.current = false;
        }
        setPage(current => open ? current ?? 'actions' : undefined);
      }}
      content={<>{page && <div key={page} id={id} ref={focusPopup} tabIndex={-1} role="group"
        aria-label={page === 'materials' ? '引用资料' : '添加到消息'} className="ai-attachment-menu"
        onKeyDown={event => {
          if (event.key === 'Escape' && !event.defaultPrevented) {
            close();
          }
        }}>
        {page === 'actions' ? <ConfigProvider theme={{
          components: {
            Button: {
              textTextColor: colorText,
              textTextHoverColor: colorText,
              textTextActiveColor: colorText,
              textHoverBg: colorFillTertiary,
            }
          }
        }}>
          <Flex vertical gap={2}>
            {action('image', '上传图片', <PictureOutlined aria-hidden/>, unavailable.image, () => pick('image'))}
            {action('document', '上传文档', <FileOutlined aria-hidden/>, unavailable.document, () => pick('document'))}
            {currentArticle && action('current-article', '引用当前文章', <LinkOutlined aria-hidden/>,
              currentArticle.selected ? '已引用' : currentArticle.unavailable, () => {
                currentArticle.onAdd();
                close();
              })}
            {renderMaterials && action('materials', '引用资料', <LinkOutlined
              aria-hidden/>, materialsUnavailable, () => showPage('materials'))}
          </Flex>
        </ConfigProvider> : <Flex vertical gap={8}>
          <Button type="text" size="small" icon={<LeftOutlined aria-hidden/>} onClick={() => showPage('actions')}>返回添加选项</Button>
          {renderMaterials?.(close)}
        </Flex>}
      </div>}</>}>
      <Button ref={trigger} type="text" shape="circle" className="ai-attachment-add" icon={<PlusOutlined/>}
              aria-label="添加附件或资料" aria-expanded={!!page} aria-controls={page ? id : undefined}
              onClick={event => {
                if (page !== 'materials' && event.detail === 0) {
                  showPage('actions');
                }
              }} onKeyDown={event => {
                if (event.key === 'Escape' && page) {
                  close();
                }
              }}/>
    </Popover>
  </>;
}

export function ChatImageFileTarget({onFiles, children}: {
  onFiles?: (files: File[]) => void; children: React.ReactNode;
}) {
  return <div className="ai-image-file-target" onDragOver={event => {
    if (onFiles && event.dataTransfer.types.includes('Files')) {
      event.preventDefault();
    }
  }} onDrop={event => {
    if (!onFiles || !event.dataTransfer.files.length) {
      return;
    }
    event.preventDefault();
    onFiles(Array.from(event.dataTransfer.files));
  }} onPaste={event => {
    const files = Array.from(event.clipboardData.files);
    if (!onFiles || !files.some(file => file.type.startsWith('image/'))) {
      return;
    }
    if (!event.clipboardData.getData('text/plain')) {
      event.preventDefault();
    }
    onFiles(files);
  }}>{children}</div>;
}

type SavedDraft = {
  clientId: string;
  contentKey: string;
  name: string;
  mediaType: string;
  size: number;
  draftId?: string;
  ticket?: string;
  expiresAt?: string;
  removal?: {key: string; version: number};
};

type Item = SavedDraft & {
  file?: File;
  draft?: ChatImageDraft;
  preview?: string;
  notice?: string;
  busy?: boolean;
};

const restore = (key: string): Item[] => {
  const items = readValue<unknown>(key).value;
  if (!Array.isArray(items)) {
    return [];
  }
  return items.filter((item): item is SavedDraft => typeof item?.clientId === 'string'
    && typeof item.contentKey === 'string' && typeof item.name === 'string'
    && typeof item.mediaType === 'string' && typeof item.size === 'number'
    && (!item.expiresAt || Date.parse(item.expiresAt) > Date.now())).slice(0, MAX_FILES);
};

function pause(signal: AbortSignal) {
  return new Promise<void>((resolve, reject) => {
    const abort = () => {
      clearTimeout(timer);
      reject(new DOMException('Aborted', 'AbortError'));
    };
    const timer = setTimeout(() => {
      signal.removeEventListener('abort', abort);
      resolve();
    }, 1200);
    if (signal.aborted) {
      abort();
    } else {
      signal.addEventListener('abort', abort, {once: true});
    }
  });
}

function feedback(draft: ChatImageDraft) {
  if (draft.failureCode === 'DOCUMENT_INVALID') {
    return '文档损坏、加密、含宏或与声明格式不符。';
  }
  if (draft.failureCode === 'DOCUMENT_NO_TEXT') {
    return '此文档没有可提取的文字。请提供带文本层的文件。';
  }
  if (draft.failureCode === 'DOCUMENT_LIMIT_EXCEEDED') {
    return '文档页数、解包大小或提取文字超出上限。';
  }
  if (isChatDocument(draft.mediaType) && draft.state === 'PROCESSING') {
    return '正在提取文档文字…';
  }
  if (draft.failureCode === 'IMAGE_INVALID') {
    return draft.mediaType === IMAGE_FORMATS.svg
      ? '无法处理此 SVG。聊天仅支持不含脚本、样式表和外部引用的简单静态 SVG，请导出为 PNG 后重试。'
      : '图片内容损坏或与声明格式不符。';
  }
  if (draft.failureCode === 'IMAGE_LIMIT_EXCEEDED') {
    return '图片尺寸、帧数或转换结果超出上限。';
  }
  if (draft.failureCode === 'IMAGE_UPLOAD_INTERRUPTED') {
    return '原上传未完成，请重试。';
  }
  if (draft.failureCode === 'IMAGE_STORAGE_UNAVAILABLE') {
    return '图片存储暂不可用，请核对状态。';
  }
  if (draft.failureCode === 'IMAGE_CODEC_UNAVAILABLE') {
    return draft.mediaType === IMAGE_FORMATS.svg
      ? '当前服务暂无法转换 SVG，请导出为 PNG 后上传。'
      : '此格式的解码服务暂不可用。';
  }
  if (draft.state === 'READY') {
    if ((draft.frames ?? 0) <= 1) {
      return '已就绪';
    }
    return (draft.visionFrames ?? 1) > 1
      ? `已就绪 · 模型按顺序分析 ${draft.visionFrames} / ${draft.frames} 帧`
      : '已就绪 · 识图时仅使用首帧';
  }
  if (draft.state === 'FAILED') {
    return '图片处理失败。';
  }
  if (draft.state === 'EXPIRED' || draft.state === 'REMOVED') {
    return '图片草稿已失效。';
  }
  if (draft.state === 'PROCESSING') {
    return '正在验证和处理图片…';
  }
  if (draft.phase === 'STAGING') {
    return '正在暂存图片…';
  }
  return '等待上传图片…';
}

function recoverable(error: unknown) {
  return !(error instanceof AiApiError) || error.httpStatus >= 500 || error.httpStatus === 409 || error.httpStatus === 429;
}

export function useChatImages(context: BrowserContext, conversationId: string) {
  const key = storageKey(context, 'image-uploads-v1', conversationId);
  const [items, setItems] = useState<Item[]>(() => restore(key));
  const itemsRef = useRef(items);
  const [notice, setNotice] = useState('');
  const clearNotice = useCallback(() => setNotice(''), []);
  const requests = useRef(new Map<string, AbortController>());
  const target: ChatImageTarget = {scope: context.scope, conversationId};

  function change(next: Item[]) {
    itemsRef.current = next;
    setItems(next);
    if (!writeValue(key, next.map(({clientId, contentKey, name, mediaType, size, draftId, ticket, expiresAt, removal}) => (
      {clientId, contentKey, name, mediaType, size, draftId, ticket, expiresAt, removal}
    )))) {
      setNotice('浏览器无法保存图片草稿记录，刷新后可能需要重新选择。');
    }
  }

  function patch(id: string, value: Partial<Item>) {
    change(itemsRef.current.map(item => item.clientId === id ? {...item, ...value} : item));
  }

  function forget(id: string) {
    const entry = itemsRef.current.find(item => item.clientId === id);
    if (entry?.preview) {
      URL.revokeObjectURL(entry.preview);
    }
    change(itemsRef.current.filter(item => item.clientId !== id));
  }

  function run(item: Item, operation: (signal: AbortSignal) => Promise<void>) {
    if (requests.current.has(item.clientId)) {
      return;
    }
    const controller = new AbortController();
    requests.current.set(item.clientId, controller);
    patch(item.clientId, {busy: true, notice: undefined});
    void operation(controller.signal).catch(error => {
      if (controller.signal.aborted) {
        return;
      }
      if (error instanceof AiApiError && [401, 403, 404, 410].includes(error.httpStatus)) {
        forget(item.clientId);
        setNotice('图片草稿已失效或当前账号无法访问。');
        return;
      }
      patch(item.clientId, {notice: error instanceof AiApiError && error.httpStatus === 413
        ? '图片大小或草稿数量超出上限。' : error instanceof AiApiError && error.httpStatus === 422
          ? '图片格式不受支持或文件不完整。' : '图片操作待确认，请重试。'});
    }).finally(() => {
      if (requests.current.get(item.clientId) !== controller) {
        return;
      }
      requests.current.delete(item.clientId);
      patch(item.clientId, {busy: false});
    });
  }

  function drive(item: Item, send: boolean) {
    run(item, async signal => {
      let ticket = item.ticket;
      let draft = item.draftId ? await readChatImage(target, item.draftId, signal) : undefined;
      if (!draft && send && item.file) {
        draft = await registerChatImage(target, {name: item.name, mediaType: item.mediaType, size: item.size}, item.clientId, signal);
        ticket = draft.uploadTicket;
        if (signal.aborted) {
          return;
        }
        patch(item.clientId, {draftId: draft.draftId, expiresAt: draft.expiresAt, ticket, draft});
      }
      if (!draft || signal.aborted) {
        return;
      }
      if (send && item.file && draft.canUpload && ticket) {
        const contentKey = draft.state === 'FAILED' ? crypto.randomUUID() : item.contentKey;
        if (contentKey !== item.contentKey) {
          patch(item.clientId, {contentKey});
        }
        try {
          draft = await uploadChatImage(target, draft.draftId, ticket, item.file, contentKey, signal);
        } catch (error) {
          if (signal.aborted || !recoverable(error)) {
            throw error;
          }
          draft = await readChatImage(target, draft.draftId, signal);
        }
      }
      for (let i = 0; i < 180; i++) {
        if (signal.aborted) {
          return;
        }
        patch(item.clientId, {draft, expiresAt: draft.expiresAt});
        if (draft.state !== 'PROCESSING' && draft.phase !== 'STAGING') {
          break;
        }
        await pause(signal);
        draft = await readChatImage(target, draft.draftId, signal);
      }
      if (signal.aborted) {
        return;
      }
      if (draft.state === 'PROCESSING' || draft.phase === 'STAGING') {
        patch(item.clientId, {draft, notice: '图片仍在处理，可重试查询状态。'});
        return;
      }
      if (draft.state === 'REMOVED' || draft.state === 'EXPIRED' || draft.state === 'BOUND') {
        forget(item.clientId);
      } else if (draft.state === 'READY' && isChatDocument(draft.mediaType)) {
        patch(item.clientId, {file: undefined});
      } else if (draft.state === 'READY' && !item.preview) {
        const blob = await previewChatImage(target, draft, signal);
        if (!signal.aborted) {
          patch(item.clientId, {preview: URL.createObjectURL(blob), file: undefined});
        }
      }
    });
  }

  useEffect(() => {
    for (const item of itemsRef.current) {
      if (item.removal) {
        remove(item);
      } else if (item.draftId) {
        drive(item, false);
      }
    }
    return () => {
      for (const controller of requests.current.values()) {
        controller.abort();
      }
      requests.current.clear();
      for (const item of itemsRef.current) {
        if (item.preview) {
          URL.revokeObjectURL(item.preview);
        }
      }
    };
  }, []);

  function add(files: File[], unavailable: AttachmentRestrictions = {}, expectedKind?: AttachmentKind) {
    const {accepted, rejected} = filterChatImageFiles(files);
    const remaining = MAX_FILES - itemsRef.current.length;
    let documentSlots = MAX_DOCUMENTS - itemsRef.current.filter(item => isChatDocument(item.mediaType)).length;
    const messages = new Set<string>();
    if (rejected) {
      messages.add(CHAT_FILE_FORMAT_NOTICE);
    }
    const allowed = accepted.filter(file => {
      const kind = isChatDocument(mediaType(file)) ? 'document' : 'image';
      const reason = expectedKind && expectedKind !== kind
        ? expectedKind === 'image' ? '请选择图片文件。' : '请选择 PDF 或 DOCX 文件。'
        : unavailable[kind];
      if (reason) {
        messages.add(reason);
        return false;
      }
      return true;
    });
    const eligible = allowed.filter(file => {
      if (!isChatDocument(mediaType(file))) {
        return true;
      }
      if (documentSlots <= 0) {
        return false;
      }
      documentSlots--;
      return true;
    });
    if (allowed.length > remaining || eligible.length !== allowed.length) {
      messages.add('本轮最多添加 4 个附件，其中最多 2 个文档。');
    }
    setNotice([...messages].join(' '));
    const additions = eligible.slice(0, remaining).map(file => ({
      clientId: crypto.randomUUID(), contentKey: crypto.randomUUID(), file,
      name: file.name.slice(0, FILENAME_LIMIT), mediaType: mediaType(file), size: file.size,
    }));
    if (!additions.length) {
      return;
    }
    change([...itemsRef.current, ...additions]);
    for (const item of additions) {
      drive(item, true);
    }
  }

  function remove(item: Item) {
    requests.current.get(item.clientId)?.abort();
    requests.current.delete(item.clientId);
    if (!item.draftId) {
      forget(item.clientId);
      return;
    }
    const draftId = item.draftId;
    run(item, async signal => {
      let removal = item.removal;
      for (let i = 0; i < 3; i++) {
        if (!removal) {
          const draft = await readChatImage(target, draftId, signal);
          removal = {key: crypto.randomUUID(), version: draft.version};
          if (signal.aborted) {
            return;
          }
          patch(item.clientId, {removal});
        }
        try {
          await removeChatImage(target, {draftId, version: removal.version}, removal.key, signal);
          if (!signal.aborted) {
            forget(item.clientId);
          }
          return;
        } catch (error) {
          if (!(error instanceof AiApiError) || error.code !== 'IMAGE_VERSION_CONFLICT' || i === 2) {
            throw error;
          }
          removal = undefined;
        }
      }
    });
  }

  function resumeFile(item: Item, files: File[]) {
    const file = files[0];
    if (!file || file.size !== item.size || mediaType(file) !== item.mediaType || file.name.slice(0, FILENAME_LIMIT) !== item.name) {
      patch(item.clientId, {notice: '请重新选择原文件，也可以移除草稿后添加另一张。'});
      return;
    }
    patch(item.clientId, {file});
    drive({...item, file}, true);
  }

  function refreshSent() {
    for (const item of itemsRef.current) {
      if (item.draft?.state === 'READY') {
        drive(item, false);
      }
    }
  }

  return {items, add, remove, retry: drive, resumeFile, refreshSent, notice, clearNotice,
    full: items.length >= MAX_FILES, documentsFull: items.filter(item => isChatDocument(item.mediaType)).length >= MAX_DOCUMENTS};
}

export function chatFileState(item: Item) {
  if (!item.removal && item.draft?.state === 'READY' && !item.notice) return;
  if (item.busy) return {tone: 'busy', label: item.removal ? '移除中' : '处理中'} as const;
  if (item.removal) return {tone: 'error', label: '移除待确认'} as const;
  if (item.draft?.state === 'FAILED') return {tone: 'error', label: '处理失败'} as const;
  if (item.notice) return {tone: 'error', label: '待处理'} as const;
  if (!item.draft || item.draft.canUpload) return {tone: 'error', label: '待续传'} as const;
  if (item.draft.state !== 'READY') return {tone: 'busy', label: '处理中'} as const;
  return undefined;
}

export function ChatFileDraftDetail({item, images, disabled}: {
  item: Item; images: ReturnType<typeof useChatImages>; disabled?: boolean;
}) {
  const canRetry = !item.removal && !item.busy && (item.notice || !item.draft || item.draft.canUpload);
  return <Flex vertical align="start" gap={6}>
    {item.preview && <a href={item.preview} target="_blank" rel="noopener noreferrer" aria-label={`预览 ${item.name}`}>
      <img className="ai-attachment-preview" src={item.preview} alt={item.name}/>
    </a>}
    <small role="status">{item.removal ? item.busy ? '正在移除附件…' : '移除结果待确认。'
      : item.notice ?? (item.draft ? feedback(item.draft) : item.busy ? '正在准备上传…' : '请选择原文件继续上传。')}</small>
    {!disabled && <Flex gap={6} wrap>
      {canRetry && (item.file || item.draft && !item.draft.canUpload
        ?
        <button type="button" className="ai-image-button" onClick={() => images.retry(item, !!item.file)}>重试</button>
        : <ChatImagePicker text="重选文件" onFiles={files => images.resumeFile(item, files)}/>)}
      <button type="button" className="ai-image-button" onClick={() => images.remove(item)}
              aria-label={`在详情中移除 ${item.name}`} disabled={!!item.removal && !!item.busy}>
        {item.removal && !item.busy ? '核对移除' : '移除'}
      </button>
    </Flex>}
  </Flex>;
}

export function useHistoryDocuments(context: BrowserContext, conversationId: string, enabled: boolean, turns: string[]) {
  const [data, setData] = useState<{key: string; links: ChatDocumentLink[]}>();
  const {tenantId, workspaceId} = context.scope;
  const ids = JSON.stringify(turns);
  const key = JSON.stringify([context.userId, tenantId, workspaceId, conversationId, enabled, ids]);
  useEffect(() => {
    const turnIds = JSON.parse(ids) as string[];
    if (!enabled || !turnIds.length) {
      return;
    }
    const controller = new AbortController();
    const target = {scope: {tenantId, workspaceId}, conversationId};
    async function load() {
      const links: ChatDocumentLink[] = [];
      for (let start = 0; start < turnIds.length; start += 100) {
        links.push(...await readChatDocuments(target, turnIds.slice(start, start + 100), controller.signal));
      }
      if (!controller.signal.aborted) {
        setData({key, links});
      }
    }
    void load().catch(() => {
      if (!controller.signal.aborted) {
        setData(undefined);
      }
    });
    return () => controller.abort();
  }, [key, ids, enabled, tenantId, workspaceId, conversationId]);
  return data?.key === key ? data.links : [];
}

export function DocumentDownload({context, conversationId, link}: {
  context: BrowserContext; conversationId: string; link: ChatDocumentLink;
}) {
  const active = useRef<AbortController | undefined>(undefined);
  const [status, setStatus] = useState('');
  useEffect(() => () => active.current?.abort(), []);

  async function download() {
    if (active.current) {
      return;
    }
    const controller = new AbortController();
    active.current = controller;
    setStatus('正在下载…');
    try {
      await downloadChatDocument({scope: context.scope, conversationId}, link, controller.signal);
      setStatus('');
    } catch {
      if (!controller.signal.aborted) {
        setStatus('无法下载此文档，请重新核对权限。');
      }
    } finally {
      active.current = undefined;
    }
  }

  return <span>
    <button type="button" className="ai-image-button" onClick={() => void download()}>下载 {link.name}</button>
    {status && <small role="status">{status}</small>}
  </span>;
}

export function HistoricalChatImage({target, id, version, mediaType, onPreview, enlarged = false}: {
  target: ChatImageTarget; id: string; version: string; mediaType: string;
  onPreview?: () => void;
  enlarged?: boolean;
}) {
  const anchor = useRef<HTMLSpanElement>(null);
  const [visible, setVisible] = useState(enlarged);
  const [retry, setRetry] = useState(0);
  const [preview, setPreview] = useState<string>();
  const [failed, setFailed] = useState(false);
  const {tenantId, workspaceId} = target.scope;
  const {conversationId} = target;
  useEffect(() => {
    if (enlarged || !anchor.current || typeof IntersectionObserver === 'undefined') {
      setVisible(true);
      return;
    }
    const observer = new IntersectionObserver(entries => {
      if (entries.some(entry => entry.isIntersecting)) {
        setVisible(true);
        observer.disconnect();
      }
    });
    observer.observe(anchor.current);
    return () => observer.disconnect();
  }, [enlarged]);
  useEffect(() => {
    if (!visible) {
      return;
    }
    const controller = new AbortController();
    let objectUrl: string | undefined;
    setPreview(undefined);
    setFailed(false);
    void readImageContent({
      scope: {tenantId, workspaceId},
      conversationId
    }, id, Number(version), mediaType, controller.signal)
      .then(blob => {
        if (!controller.signal.aborted) {
          objectUrl = URL.createObjectURL(blob);
          setPreview(objectUrl);
        }
      })
      .catch(() => {
        if (!controller.signal.aborted) {
          setFailed(true);
        }
      });
    return () => {
      controller.abort();
      if (objectUrl) {
        URL.revokeObjectURL(objectUrl);
      }
    };
  }, [tenantId, workspaceId, conversationId, id, version, mediaType, visible, retry]);
  if (preview) {
    const image = <img className={enlarged ? 'ai-enlarged-chat-image' : 'ai-history-image'} src={preview} alt="聊天图片"/>;
    if (enlarged) {
      return image;
    }
    return onPreview ? <button type="button" className="ai-history-image-trigger" aria-label="查看聊天图片大图"
                              onClick={onPreview}>{image}</button>
      : <a href={preview} target="_blank" rel="noopener noreferrer" aria-label="查看聊天图片">{image}</a>;
  }
  return <span ref={anchor}>
    {failed ? <button type="button" onClick={() => setRetry(value => value + 1)}>图片不可用，重试</button>
      : <span role="status">{visible ? '正在读取图片…' : '聊天图片'}</span>}
  </span>;
}
