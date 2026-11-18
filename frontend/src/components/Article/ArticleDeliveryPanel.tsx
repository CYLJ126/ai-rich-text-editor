import {articleRandomId} from '@/services/arte-article/browserCrypto';
import {Alert, Button, Checkbox, DatePicker, Drawer, Input, message, Modal, Select, Space, Tag, Typography} from 'antd';
import type {Dayjs} from 'dayjs';
import {useCallback, useEffect, useState} from 'react';
import {
  type Channel,
  type DeliveredArticle,
  type Delivery,
  type DeliveryMode,
  deliveryRequest,
  readAddress,
} from '@/services/arte-article/collaboration';
import type {Container} from '@/services/arte-article/organization';
import {articlePost} from '@/services/arte-article/writing';
import ClipboardUtil from '@/utils/ClipboardUtil';
import {i18nText} from '@/utils/i18n';
import {ArticleSnapshot} from './ArticleSnapshot';
import {errorText} from './ArticleDiscussionPanel';

type Item = { articleId: string; revisionNo: number; relationGeneration?: number };
type Options = { articleId: string; revisionNo: number; relationGeneration: number; title: string; eligible: boolean };
const modeOptions = [{label: '固定版本', value: 'FIXED'}, {label: '始终锚定最新内容', value: 'FOLLOW'}];
const states: Record<string, string> = {
  PENDING: '待更新',
  NEEDS_CONFIRMATION: '待确认',
  FAILED: '更新失败',
  READY: '已就绪',
  EXPIRED: '已到期',
  ACTIVE: '生效中'
};

type DeliveryPanelProps = { source: Container; channel: Channel; revisionNo?: number } & (
  { open: boolean; close: () => void; inline?: undefined } |
  {
    inline: { records: Delivery[]; refreshing: boolean; refresh: () => Promise<void> };
    open?: undefined;
    close?: undefined
  }
  );
const publicationText = (key: string) => i18nText(`app.article.drafts.${key}`);

export function ArticleDeliveryPanel({source, channel, revisionNo, open, close, inline}: DeliveryPanelProps) {
  const link = channel === 'sharing/links';
  const single = source.resource.type === 'article';
  const [mode, setMode] = useState<DeliveryMode>('FIXED');
  const [expires, setExpires] = useState<Dayjs | null>(null);
  const [label, setLabel] = useState('');
  const [allowCopy, setAllowCopy] = useState(false);
  const [choices, setChoices] = useState<Options[]>([]);
  const [chosen, setChosen] = useState<string[]>([]);
  const [loadedRecords, setRecords] = useState<Delivery[]>([]);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState('');
  const [issued, setIssued] = useState('');
  const [preview, setPreview] = useState<{ items: DeliveredArticle[]; action: string; payload: object; key: string }>();
  const [confirm, modalContext] = Modal.useModal();
  const [feedback, messageContext] = message.useMessage();
  const {scope: {tenantId, workspaceId}, resource: {resourceId, type}} = source;
  const records = inline?.records ?? loadedRecords;

  const reload = useCallback(async (signal?: AbortSignal) => {
    try {
      const currentSource = {scope: {tenantId, workspaceId}, resource: {tenantId, resourceId, type}};
      const [list, options] = await Promise.all([
        articlePost<Delivery[]>(`${channel}/list`, currentSource, signal),
        type === 'article' ? [] : articlePost<Options[]>(`${channel}/options`, currentSource, signal),
      ]);
      if (!signal?.aborted) {
        setRecords(list);
        setChoices(options);
      }
    } catch (failure) {
      if (!signal?.aborted) setError(errorText(failure));
    }
  }, [tenantId, workspaceId, resourceId, type, channel]);
  useEffect(() => {
    if (!open) return;
    const controller = new AbortController();
    void reload(controller.signal);
    return () => controller.abort();
  }, [open, reload]);

  const options = single ? modeOptions : modeOptions.slice(0, 1);
  const items: Item[] = single && revisionNo ? [{articleId: source.resource.resourceId, revisionNo}]
    : choices.filter(item => chosen.includes(item.articleId) && item.eligible)
      .map(({articleId, revisionNo, relationGeneration}) => ({articleId, revisionNo, relationGeneration}));
  const activePublication = !link ? records.find(record => record.state === 'ACTIVE') : undefined;
  const refresh = inline?.refresh ?? reload;

  const refreshStatus = async () => {
    setError('');
    try {
      await refresh();
    } catch (failure) {
      setError(errorText(failure));
    }
  };

  const run = async (operation: string, fields: object, key?: string) => {
    setBusy(true);
    setError('');
    try {
      const output = await deliveryRequest(channel, operation, fields, key);
      const id = output.receipt.value.id;
      setPreview(undefined);
      if (inline && !link && (operation === 'publish' || operation === 'update')) {
        const copied = await ClipboardUtil.writeText(readAddress(channel, id));
        if (copied) {
          void feedback.success(publicationText('publicationCopied'));
        } else {
          void feedback.warning(publicationText('publicationCopyFailed'));
        }
      } else if (output.secret || (!link && operation === 'publish')) {
        setIssued(readAddress(channel, id, output.secret));
      }
      await refresh();
    } catch (failure) {
      setError(errorText(failure));
    } finally {
      setBusy(false);
    }
  };

  const prepare = async (record?: Delivery) => {
    setBusy(true);
    setError('');
    try {
      const body = {
        source,
        mode: record?.mode ?? mode,
        expiresAt: record ? record.expiresAt : expires?.toISOString(),
        items,
        label,
        ...(!link && single && !record && allowCopy ? {allowCopy: true} : {})
      };
      const result = await articlePost<{ items: DeliveredArticle[] }>(`${channel}/preview`, body);
      setPreview({
        items: result.items,
        action: record ? 'update' : link ? 'create' : 'publish',
        payload: record ? {source, id: record.id, expectedVersion: record.version, items} : body,
        key: articleRandomId()
      });
    } catch (failure) {
      setError(errorText(failure));
    } finally {
      setBusy(false);
    }
  };

  const change = (record: Delivery, operation: string, text: string, fields?: object) => confirm.confirm({
    title: text,
    content: operation === 'setMode' ? '当前已交付的内容保持到下一次更新。开启跟随后，有相应资格的编辑者保存正式修订可触发更新。'
      : operation === 'setCopy' && fields && 'allowCopy' in fields && fields.allowCopy
        ? '登录读者可以从已发布内容创建独立的可编辑副本。' : undefined,
    onOk: () => run(operation, {source, id: record.id, expectedVersion: record.version, ...fields}),
  });

  const previewContent = preview && <>
    {!link && single && preview.action === 'publish' && allowCopy &&
      <Typography.Text>允许登录读者另存已发布的文章</Typography.Text>}
    {link && <Alert type="info" title="拿到此链接的人均可阅读，转发也会带来访问权限。"/>}
    {(activePublication?.mode ?? mode) === 'FOLLOW' &&
      <Alert type="info" title="有交付资格的编辑者保存正式修订可触发更新。"/>}
    {preview.items.map(item => <div key={item.articleId} className={inline ? undefined : 'max-h-72 overflow-auto'}>
      <Typography.Title level={5}>{item.title || '未命名文章'} · 修订 {item.revisionNo}</Typography.Title>
      <ArticleSnapshot canonical={item.canonicalJson}/>
      <Typography.Text type="secondary">附件 {item.attachments.length} 个</Typography.Text>
    </div>)}
  </>;
  const deliverPreview = () => {
    if (preview) void run(preview.action, preview.payload, preview.key);
  };

  const contents = <>
    {modalContext}
    {inline && <>
      {messageContext}
      <Modal open={!!preview} title={publicationText('publicationPreviewTitle')}
             width={1280} centered destroyOnHidden
             styles={{
               container: {
                 display: 'flex',
                 flexDirection: 'column',
                 maxHeight: 'min(90dvh, calc(100dvh - 32px))'
               }
             }}
             classNames={{
               header: 'shrink-0',
               body: 'tiny-scrollbar min-h-0 space-y-3 overflow-y-auto',
               footer: 'shrink-0'
             }}
             okText={publicationText('confirmDelivery')} cancelText={publicationText('cancelDelivery')}
             confirmLoading={busy} cancelButtonProps={{disabled: busy}} closable={!busy}
             onOk={deliverPreview} onCancel={() => {
        if (!busy) setPreview(undefined);
      }}>
        {error && <Alert type="warning" title={error} showIcon/>}
        {previewContent}
      </Modal>
    </>}
    <Space orientation="vertical" className="w-full" size={inline ? 'small' : 'large'}>
      {inline && <div className="flex flex-col gap-2 rounded-md border border-[var(--ant-color-border-secondary)] p-2">
        <Select size="small" className="w-full" aria-label={publicationText('selectPublicationMode')}
                value={activePublication?.mode ?? mode} options={options} onChange={setMode}
                disabled={busy || !!preview || !!activePublication}/>
        <div className="flex flex-wrap gap-x-2 gap-y-2">
          <Button size="small" type="primary" loading={busy} disabled={!items.length || !!preview || inline.refreshing}
                  onClick={() => void prepare(activePublication)}>{publicationText('previewPublication')}</Button>
          <Button size="small" loading={inline.refreshing} disabled={busy}
                  onClick={() => void refreshStatus()}>{publicationText('refreshPublication')}</Button>
        </div>
      </div>}
      {error && !(inline && preview) && <Alert type="warning" title={error} showIcon/>}
      {!inline && issued && <Alert type="success" showIcon title={link ? '请复制本次生成的完整链接' : '公开地址已生成'}
                        description={<Typography.Paragraph copyable={{text: issued}}
                                                           className="break-all">{issued}</Typography.Paragraph>}/>}
      {!single && <Select mode="multiple" className="w-full" placeholder="选择固定交付的文章"
                          value={chosen} onChange={setChosen} options={choices.map(item => ({
        label: `${item.title || '未命名文章'} · 修订 ${item.revisionNo}${item.eligible ? '' : ' · 不可交付'}`,
        value: item.articleId, disabled: !item.eligible,
      }))}/>}
      {!link && single && !records.length && <Checkbox checked={allowCopy} disabled={busy || !!preview}
                                                       onChange={event => setAllowCopy(event.target.checked)}>
        允许登录读者另存到自己的空间
      </Checkbox>}
      {!inline && <>
        <Space wrap>
          <Select value={mode} onChange={setMode} options={options} style={{width: 190}}/>
          {link && <DatePicker showTime value={expires} onChange={setExpires} placeholder="到期时间（可留空）"/>}
          {link && <Input value={label} onChange={event => setLabel(event.target.value)} maxLength={160}
                          placeholder="链接备注"/>}
        </Space>
        <Button type="primary" disabled={!items.length || !!activePublication}
                loading={busy} onClick={() => void prepare()}>预览并{link ? '创建链接' : '发布'}</Button>
        <Button onClick={() => void reload()}>刷新状态</Button>
      </>}
      {!inline && preview && <section className="space-y-3 rounded border p-3">
        {previewContent}
        <Space>
          <Button type="primary" loading={busy} onClick={deliverPreview}>确认交付</Button>
          <Button onClick={() => setPreview(undefined)}>取消</Button>
        </Space>
      </section>}
      {records.map(record => <section key={record.id}
                                      className={`space-y-2 rounded border p-3 ${link ? '' : 'border-[var(--ant-color-border)]'}`}>
        <Space wrap>
          <Typography.Text strong>{record.label || (link ? '免登录链接' : '公开链接')}</Typography.Text>
          <Tag>{record.mode === 'FOLLOW' ? '跟随最新' : '固定版本'}</Tag>
          {record.hasUnpublishedChanges && <Tag color="warning">有未交付修改</Tag>}
          <Tag>{record.state === 'ACTIVE' ? states[record.updateState] || states.ACTIVE : '已撤销'}</Tag>
        </Space>
        <div><Typography.Text type="secondary">更新于 {new Date(record.updatedAt).toLocaleString()}
          {record.expiresAt && ` · 到期 ${new Date(record.expiresAt).toLocaleString()}`}</Typography.Text></div>
        {!link && record.state === 'ACTIVE' && <Typography.Paragraph copyable={{text: readAddress(channel, record.id)}}>
          <a href={readAddress(channel, record.id)} target="_blank" rel="noreferrer">打开公开页面</a>
        </Typography.Paragraph>}
        {record.items.map(item => <div key={item.articleId} className="flex items-center justify-between gap-2">
          <Typography.Text>{item.title || '未命名文章'} ·
            修订 {item.revisionNo}{!item.deliverable && ' · 已停止交付'}</Typography.Text>
          {!single && item.deliverable && <Button size="small" danger onClick={() => change(record, 'revokeItem',
            '停止交付这篇文章？', {itemId: item.articleId})}>停止交付</Button>}
        </div>)}
        {record.state === 'ACTIVE' && <Space wrap>
          {!inline &&
            <Button size="small" disabled={busy || !items.length || record.updateState === 'EXPIRED'} onClick={() => {
            if (!link && single && record.updateState !== 'NEEDS_CONFIRMATION') {
              void run('update', {source, id: record.id, expectedVersion: record.version, items});
            } else {
              void prepare(record);
            }
            }}>更新{link ? '链接内容' : '公开版本'}</Button>}
          {single && <Button size="small" disabled={busy} onClick={() => change(record, 'setMode',
            record.mode === 'FOLLOW' ? '切换为固定版本？' : '开启跟随最新？',
            {mode: record.mode === 'FOLLOW' ? 'FIXED' : 'FOLLOW'})}>切换模式</Button>}
          {!link && single && <Button size="small" disabled={busy || !!preview}
                                      onClick={() => change(record, 'setCopy',
                                        record.allowCopy ? '关闭读者另存？' : '允许读者另存？', {allowCopy: !record.allowCopy})}>
            {record.allowCopy ? '关闭读者另存' : '允许读者另存'}
          </Button>}
          {link && <Button size="small" disabled={busy}
                           onClick={() => change(record, 'rotate', '重新生成链接并使旧链接失效？')}>重新生成</Button>}
          <Button danger size="small" disabled={busy} onClick={() => change(record, link ? 'revoke' : 'withdraw',
            link ? '撤销此链接？' : '撤回公开发布？')}>{link ? '撤销' : '撤回'}</Button>
        </Space>}
      </section>)}
    </Space>
  </>;

  if (inline) return contents;
  return <Drawer open={open} onClose={() => {
    setIssued('');
    setPreview(undefined);
    close?.();
  }} title={link ? '免登录阅读链接' : '公开发布'} width={580}>{contents}</Drawer>;
}
