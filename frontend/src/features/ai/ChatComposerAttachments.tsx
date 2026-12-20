import {type ReactNode, useLayoutEffect, useRef, useState} from 'react';
import {ArrowRightOutlined, CloseOutlined, LoadingOutlined} from '@ant-design/icons';
import {Button, Popover, Typography} from 'antd';
import {isChatDocument} from '@/services/arte-ai/images';
import {ChatFileDraftDetail, chatFileState, type useChatImages} from './ChatImageUploads';
import {
  ARTICLE_MARKDOWN_RANGE,
  ARTICLE_MARKDOWN_WHOLE,
  type ComposerMaterial,
  type useChatComposerDraft
} from './chatComposerDraft';

type Attachment = {
  key: string;
  label: string;
  details?: ReactNode;
  thumbnail?: string;
  onPreview?: () => void;
  state?: ReturnType<typeof chatFileState>;
  openSources?: () => void;
  remove?: () => void;
  removing?: boolean;
};

function materialLabel({label, selection}: ComposerMaterial) {
  if (selection.resourceType !== 'article') return `资料 · ${label}`;
  if (!selection.rangeRef || selection.rangeRef === ARTICLE_MARKDOWN_WHOLE) return `文章 · ${label}`;
  if (selection.rangeRef === '@retrieve-v1') return `文章 · ${label}`;
  if (selection.rangeRef === '@retrieve-plus-v1') return `补充检索 · ${label}`;
  if (selection.rangeRef === '@retrieve-version-v1') {
    return selection.draftId ? `同步草稿 · 版本 ${selection.draftRevision}` : `历史修订 · ${selection.version}`;
  }
  if (selection.rangeRef === '@trial-fixed-v1') return `试检索选定片段 · ${label} · 修订 ${selection.version}`;
  if (selection.rangeRef === '@auto-classified-v1') return `自动选择 · ${label} · 修订 ${selection.version}`;
  if (selection.rangeRef.startsWith('chapter:') || selection.rangeRef.startsWith(`${ARTICLE_MARKDOWN_RANGE}chapter:`)) {
    return `章节 · ${label}`;
  }
  if (selection.rangeRef.startsWith(`${ARTICLE_MARKDOWN_RANGE}before:`) ||
      selection.rangeRef.startsWith(`${ARTICLE_MARKDOWN_RANGE}after:`) ||
      selection.rangeRef === `${ARTICLE_MARKDOWN_RANGE}summary`) return `文章 · ${label}`;
  return label === '正文选区' ? '选区 · 正文' : `选区 · ${label}`;
}

function reveal(row: HTMLUListElement | null, key: string | undefined, focus = false) {
  if (!row || !key) return false;
  const chip = Array.from(row.children).find(child => (child as HTMLElement).dataset.attachmentKey === key);
  if (!chip) return false;
  const viewport = row.getBoundingClientRect();
  const item = chip.getBoundingClientRect();
  if (item.left < viewport.left) row.scrollLeft += item.left - viewport.left - 2;
  else if (item.right > viewport.right) row.scrollLeft += item.right - viewport.right + 2;
  if (focus) chip.querySelector<HTMLButtonElement>('.ai-attachment-name')?.focus({preventScroll: true});
  return true;
}

export function ChatComposerAttachments({
                                          state,
                                          materials,
                                          images,
                                          materialsDisabled,
                                          filesDisabled,
                                          generated,
                                          reviewFile,
                                          onOpenDraftSources,
                                        }: {
  state?: ReturnType<typeof useChatComposerDraft>;
  materials?: { items: ComposerMaterial[]; onChange: (items: ComposerMaterial[]) => void };
  images?: ReturnType<typeof useChatImages>;
  materialsDisabled?: boolean;
  filesDisabled?: boolean;
  generated?: { id: string; version: number; thumbnail?: string; onPreview: () => void; remove: () => void };
  reviewFile?: { clientId: string };
  onOpenDraftSources?: () => void;
}) {
  const row = useRef<HTMLUListElement>(null);
  const [order, setOrder] = useState<string[]>([]);
  const [openKey, setOpenKey] = useState<string>();
  const attachments: Attachment[] = [];

  if (state) {
    const {draft, patch} = state;
    const items = materials?.items ?? draft.materials;
    for (const material of items) {
      attachments.push({
        key: `material:${JSON.stringify(material.selection)}`, label: materialLabel(material),
        details: <>
          <div>版本 {material.selection.version}</div>
          {material.preview && <div>{material.preview}</div>}</>,
        openSources: onOpenDraftSources,
        remove: materialsDisabled ? undefined : () => {
          const remaining = items.filter(item => item !== material);
          if (materials) materials.onChange(remaining);
          else patch({materials: remaining});
        }
      });
    }
    if (draft.rewriteSource) attachments.push({
      key: `answer:${JSON.stringify(draft.rewriteSource)}`, label: '来源 · 历史回答',
      details: '本次消息引用了会话中的历史回答。',
      remove: materialsDisabled ? undefined : () => patch({
        rewriteSource: undefined, historyMode: 'DEFAULT',
        tools: {mode: 'INHERIT', values: []}, assistant: {mode: 'INHERIT', values: []}
      })
    });
  }

  if (images) {
    for (const item of images.items) {
      attachments.push({
        key: `file:${item.clientId}`,
        label: `${isChatDocument(item.mediaType) ? '文档' : '图片'} · ${item.name}`,
        thumbnail: item.preview,
        state: chatFileState(item),
        details: <ChatFileDraftDetail item={item} images={images} disabled={filesDisabled}/>,
        remove: filesDisabled ? undefined : () => images.remove(item),
        removing: !!item.removal && !!item.busy
      });
    }
  }

  if (generated) attachments.push({
    key: `generated:${generated.id}:${generated.version}`, label: '图片 · 本会话生成图片',
    thumbnail: generated.thumbnail, onPreview: generated.onPreview, remove: generated.remove
  });

  const byKey = new Map(attachments.map(attachment => [attachment.key, attachment]));
  const additions = attachments.filter(attachment => !order.includes(attachment.key)).map(attachment => attachment.key);
  const nextOrder = [...order.filter(key => byKey.has(key)), ...additions];
  useLayoutEffect(() => {
    if (additions.length || nextOrder.length !== order.length) {
      setOrder(nextOrder);
      reveal(row.current, additions.at(-1));
    }
    if (openKey && !byKey.has(openKey)) setOpenKey(undefined);
  });

  useLayoutEffect(() => {
    if (!reviewFile) return;
    const key = `file:${reviewFile.clientId}`;
    if (reveal(row.current, key, true)) setOpenKey(key);
  }, [reviewFile]);

  return <>
    {nextOrder.length > 0 && <ul ref={row} className="ai-composer-attachments tiny-scrollbar" aria-label="本轮添加内容">
      {nextOrder.map(key => {
        const attachment = byKey.get(key)!;
        const name = <Button type="text" size="small" className="ai-attachment-name" title={attachment.label}
                             aria-label={`查看${attachment.label}`}
                             aria-expanded={attachment.onPreview ? undefined : openKey === key}
                             onClick={attachment.onPreview}>
          {attachment.thumbnail && <img className="ai-attachment-thumbnail" src={attachment.thumbnail} alt=""/>}
          <span className="ai-attachment-label">{attachment.label}</span>
        </Button>;
        return <li key={key} data-attachment-key={key} className="ai-attachment-chip">
          {attachment.onPreview ? name : <Popover trigger="click" placement="topLeft" open={openKey === key} destroyOnHidden
            onOpenChange={open => setOpenKey(current => open ? key : current === key ? undefined : current)}
            content={<div className="ai-attachment-detail">
              <Typography.Text strong>{attachment.label}</Typography.Text>
              {attachment.details}
            </div>}>{name}</Popover>}
          {attachment.state && <span className="ai-attachment-state" data-tone={attachment.state.tone} role="status">
            {attachment.state.tone === 'busy' && <LoadingOutlined aria-hidden/>}{attachment.state.label}
          </span>}
          {attachment.openSources &&
            <Button type="text" size="small" className="ai-attachment-open-sources" icon={<ArrowRightOutlined/>}
                    title="在资料引用查看" aria-label={`在资料引用查看${attachment.label}`} onClick={() => {
              setOpenKey(undefined);
              attachment.openSources?.();
            }}/>}
          {attachment.remove &&
            <Button type="text" size="small" className="ai-attachment-remove" icon={<CloseOutlined/>}
                    aria-label={`移除${attachment.label}`} onClick={attachment.remove} disabled={attachment.removing}/>}
        </li>;
      })}
    </ul>}
    {images?.notice && <small role="status">{images.notice}</small>}
  </>;
}
