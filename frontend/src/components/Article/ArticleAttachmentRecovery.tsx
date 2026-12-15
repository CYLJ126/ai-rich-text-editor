import {ARTICLE_MAX_ATTACHMENT_REFERENCES} from '@/services/arte-article/contract';
import type {Node} from '@tiptap/pm/model';
import {Button, Checkbox, Drawer, Modal, Space, Typography} from 'antd';
import {useMemo, useState} from 'react';
import {editorDialogShortcut} from './components/editor/editorDialogShortcut';
import {articleAttachmentName, isAttachmentId} from './extension/articleAttachmentReference';

interface AttachmentReference {
  position: number;
  node: Node;
  order: number;
  recent: boolean;
}

function referencesIn(doc: Node, recentNodeIds: ReadonlySet<string>) {
  const references: AttachmentReference[] = [];
  doc.descendants((node, position) => {
    if (isAttachmentId(node.attrs.attachmentId)) {
      references.push({position, node, order: references.length + 1, recent: recentNodeIds.has(node.attrs.nodeId)});
    }
  });
  return references.sort((left, right) => Number(right.recent) - Number(left.recent) || left.order - right.order);
}

export function ArticleAttachmentManager({doc, recentNodeIds, onClose, onLocate, onRemove}: {
  doc: Node;
  recentNodeIds: ReadonlySet<string>;
  onClose: () => void;
  onLocate: (position: number) => void;
  onRemove: (references: AttachmentReference[]) => void;
}) {
  const references = useMemo(() => referencesIn(doc, recentNodeIds), [doc, recentNodeIds]);
  const [selected, setSelected] = useState<number[]>([]);
  const [error, setError] = useState('');
  const remaining = references.length - selected.length;
  return <Drawer open title="管理正文附件" onClose={onClose} width={480}
                 footer={<Space wrap>
                   <Button onClick={onClose}>关闭</Button>
                   <Button type="primary" disabled={!selected.length} onClick={() => {
                     try {
                       onRemove(references.filter(reference => selected.includes(reference.position)));
                     } catch (failure) {
                       setError(failure instanceof Error ? failure.message : '无法移除所选附件引用。');
                     }
                   }}>移除所选引用</Button>
                 </Space>}>
    <p>当前引用 {references.length} 个，选中 {selected.length} 个，移除后 {remaining} / {ARTICLE_MAX_ATTACHMENT_REFERENCES}。</p>
    {remaining > ARTICLE_MAX_ATTACHMENT_REFERENCES &&
      <p>还需移除至少 {remaining - ARTICLE_MAX_ATTACHMENT_REFERENCES} 个。</p>}
    {error && <Typography.Text type="danger" role="alert">{error}</Typography.Text>}
    <ul className="m-0 list-none space-y-2 p-0">
      {references.map(({position, node, order, recent}) => <li key={position}
                                                               className="flex items-start justify-between gap-2">
        <Checkbox value={position} checked={selected.includes(position)} onChange={event => {
          setSelected(values => event.target.checked ? [...values, position] : values.filter(value => value !== position));
        }}>
          <span className="break-all">{articleAttachmentName(node.type.name, node.attrs)}</span>
          <Typography.Text type="secondary"> · 正文第 {order} 处{recent ? ' · 本次新增' : ''}</Typography.Text>
        </Checkbox>
        <Button size="small" type="link" aria-label={`定位正文第 ${order} 处附件`}
                onClick={() => onLocate(position)}>定位</Button>
      </li>)}
    </ul>
  </Drawer>;
}

export function ArticleAttachmentSelection({names, slots, onClose, onInsert}: {
  names: readonly string[];
  slots: number;
  onClose: () => void;
  onInsert: (selected: ReadonlySet<number>) => Promise<void>;
}) {
  const [selected, setSelected] = useState<number[]>([]);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState('');
  return <Modal {...editorDialogShortcut} open title="选择要插入的附件" okText="插入所选附件" cancelText="取消"
                onCancel={onClose} closable={!busy} keyboard={!busy} mask={{closable: !busy}} confirmLoading={busy}
                cancelButtonProps={{...editorDialogShortcut.cancelButtonProps, disabled: busy}}
                okButtonProps={{
                  ...editorDialogShortcut.okButtonProps,
                  disabled: !selected.length || selected.length > slots
                }}
                onOk={async () => {
                  setBusy(true);
                  setError('');
                  try {
                    await onInsert(new Set(selected));
                  } catch (failure) {
                    setError(failure instanceof Error ? failure.message : '无法插入所选附件。');
                  } finally {
                    setBusy(false);
                  }
                }}>
    <p>本次共有 {names.length} 个附件，还能插入 {slots} 个，已选择 {selected.length} 个。</p>
    {error && <Typography.Text type="danger" role="alert">{error}</Typography.Text>}
    <ul className="m-0 max-h-[48vh] list-none space-y-2 overflow-auto p-0">
      {names.map((name, index) => <li key={index}>
        <Checkbox checked={selected.includes(index)}
                  disabled={busy || selected.length >= slots && !selected.includes(index)}
                  onChange={event => setSelected(values => event.target.checked ? [...values, index]
                    : values.filter(value => value !== index))}>
          <span className="break-all">{name}</span>
        </Checkbox>
      </li>)}
    </ul>
  </Modal>;
}
