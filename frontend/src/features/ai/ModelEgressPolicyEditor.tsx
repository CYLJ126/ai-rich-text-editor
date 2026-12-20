import React, {useCallback, useEffect, useRef, useState} from 'react';
import {HistoryOutlined, PlusOutlined, ReloadOutlined} from '@ant-design/icons';
import {Alert, Button, Card, Flex, Input, Modal, Table, Tag, Typography} from 'antd';
import {useConfigurationDraft} from '@/features/configuration/ConfigurationBoundary';
import {AiApiError} from '@/services/arte-ai/request';
import {
  type EgressChange, type EgressPolicy, type EgressPolicyUpdate, type WaitingOrigin,
  getDownloadEgressPolicy, getEgressHistory, getEgressPolicy, getWaitingDownloads,
  updateDownloadEgressPolicy, updateEgressPolicy,
} from '@/services/platform/modelEgress';
import {type BrowserContext, type Operation, readOperation, saveOperation} from './storage';

type Saved = {scope: BrowserContext['scope']; command: EgressPolicyUpdate};
type Purpose = 'api' | 'download';
type Change = {purpose: Purpose; action: 'add' | 'remove' | 'review'; origin: string; tasks?: number};
const titles = {api: '模型 API ', download: '结果下载'};
const kind = 'model-egress-policy';
const contextFor = (userId: string, purpose: Purpose) => ({
  userId, scope: {tenantId: 'control-admin', workspaceId: purpose === 'api' ? 'model-egress' : 'download-egress'},
});

function originFor(value: string, purpose: Purpose) {
  const raw = value.trim();
  if (!/^https:\/\/[a-z\d.-]+(:\d+)?\/?$/i.test(raw) || raw.length > 2048) return '';
  try {
    const url = new URL(raw);
    if (purpose === 'download' && (url.port || !/^dashscope-(a717\.oss-accelerate|result(-[a-z0-9]+)?\.oss-[a-z0-9-]+)\.aliyuncs\.com$/.test(url.hostname))) return '';
    return url.origin;
  } catch {
    return '';
  }
}

function History({close}: {close: () => void}) {
  const [items, setItems] = useState<EgressChange[]>();
  const [failed, setFailed] = useState(false);
  useEffect(() => {
    const reader = new AbortController();
    void getEgressHistory({signal: reader.signal}).then(setItems).catch(() => setFailed(true));
    return () => reader.abort();
  }, []);
  return <Modal open title="策略变更记录" width={760} onCancel={close} footer={null}>
    {failed ? <Alert type="error" title="变更记录读取失败，请重新打开。"/> :
      <Table loading={!items} size="small" dataSource={items} rowKey={row => row.purpose + row.policy.version}
        pagination={false} scroll={{y: 420}} columns={[
          {title: '保存时间', render: (_, row) => new Date(row.timestamp).toLocaleString()},
          {title: '白名单', render: (_, row) => row.purpose === 'API' ? '模型 API' : '结果下载 · DashScope'},
          {title: '版本', render: (_, row) => row.policy.version},
          {title: '操作人 ID', dataIndex: 'actorId', ellipsis: true},
        ]} expandable={{expandedRowRender: row => <div className="break-all">{row.policy.origins.join(' ｜ ') || '空名单'}</div>}}/>}
  </Modal>;
}

export default function ModelEgressPolicyEditor({userId, onSaved, canEdit = true}: {userId: string; onSaved?: () => void; canEdit?: boolean}) {
  const [restored] = useState(() => canEdit ? (['api', 'download'] as const).map(purpose =>
    ({purpose, ...readOperation<Saved>(contextFor(userId, purpose), kind, '')})) : []);
  const [pending, setPending] = useState(restored.flatMap(({purpose, value}) => value ? [{purpose, operation: value}] : []));
  const [blocked, setBlocked] = useState(restored.some(item => item.warning));
  const [policies, setPolicies] = useState<Record<Purpose, EgressPolicy>>();
  const [waiting, setWaiting] = useState<WaitingOrigin[]>([]);
  const [change, setChange] = useState<Change>();
  const [history, setHistory] = useState(false);
  const [loading, setLoading] = useState(true);
  const [saving, setSaving] = useState(false);
  const [error, setError] = useState('');
  const [notice, setNotice] = useState('');
  const reader = useRef<AbortController | null>(null);
  const writing = useRef(false);
  const live = useRef(false);
  const disabled = loading || saving || pending.length > 0 || blocked || !policies;

  useConfigurationDraft({
    group: 'egress', label: '平台出口策略',
    status: blocked ? 'blocked' : saving ? 'submitting' : pending.length ? 'pending' : change ? 'dirty' : 'clean',
    discard: () => { setChange(undefined); return true; },
  });

  const load = useCallback(async () => {
    reader.current?.abort();
    const read = new AbortController();
    reader.current = read;
    setLoading(true);
    setError('');
    const options = {signal: read.signal};
    try {
      const [api, download, tasks] = await Promise.all([
        getEgressPolicy(options), getDownloadEgressPolicy(options), getWaitingDownloads(options),
      ]);
      if (read.signal.aborted) return;
      setPolicies({api, download});
      setWaiting(tasks);
    } catch (failure) {
      if (read.signal.aborted) return;
      setPolicies(undefined);
      setWaiting([]);
      setError(failure instanceof AiApiError && failure.httpStatus === 403
        ? '当前账号没有平台出口策略权限。' : '平台出口策略读取失败，请重试。');
    } finally {
      if (!read.signal.aborted) setLoading(false);
    }
  }, []);

  useEffect(() => {
    live.current = true;
    void load();
    return () => { live.current = false; reader.current?.abort(); };
  }, [load]);

  async function save(purpose: Purpose, operation: Operation<Saved>) {
    if (!canEdit || writing.current || blocked) return;
    const context = contextFor(userId, purpose);
    setChange(undefined);
    if (!saveOperation(context, kind, '', operation)) {
      setBlocked(true);
      return;
    }
    const clear = () => {
      setPending(previous => previous.filter(item => item.purpose !== purpose));
      setBlocked(!saveOperation(context, kind, '', null));
    };
    writing.current = true;
    setPending(previous => [{purpose, operation}, ...previous.filter(item => item.purpose !== purpose)]);
    setSaving(true);
    setError('');
    setNotice('');
    try {
      const update = purpose === 'api' ? updateEgressPolicy : updateDownloadEgressPolicy;
      const result = await update(operation.request.command, operation.key);
      if (!live.current) return;
      clear();
      if (purpose === 'api') onSaved?.();
      setNotice(`${titles[purpose]}白名单版本 ${result.version} 已保存。${change?.action === 'review' ? '符合条件的原任务将自动重试保存。' : ''}`);
      await load();
    } catch (failure) {
      if (!live.current) return;
      if (failure instanceof AiApiError && (failure.httpStatus === 400
        || failure.httpStatus === 409 && failure.code !== 'PLATFORM_IDEMPOTENCY_CONFLICT')) {
        clear();
        if (failure.httpStatus === 409) setPolicies(undefined);
        setError(failure.httpStatus === 409 ? '策略版本已变更，请刷新后重新操作。' : '保存失败，请核对地址格式和供应商限制。');
      } else {
        setError('保存结果暂未确认，请使用原操作重试。');
      }
    } finally {
      writing.current = false;
      if (live.current) setSaving(false);
    }
  }

  const current = change && policies?.[change.purpose];
  const removing = change?.action === 'remove';
  const reviewing = change?.action === 'review';
  const origin = change && (removing ? change.origin : originFor(change.origin, change.purpose));
  const problem = !origin ? change?.purpose === 'download' ? '请填写符合 DashScope 规则的 HTTPS 来源，仅允许 443 端口。' : '请填写完整 HTTPS 来源。'
    : !removing && current?.origins.includes(origin) ? '该地址已在白名单中。'
    : !removing && current && current.origins.length >= 64 ? '白名单最多允许 64 个地址。' : '';

  function confirm() {
    if (!change || !current || !origin || problem || disabled) return;
    const origins = removing ? current.origins.filter(item => item !== origin) : [...current.origins, origin];
    void save(change.purpose, {key: crypto.randomUUID(), request: {
      scope: contextFor(userId, change.purpose).scope, command: {expectedVersion: current.version, origins},
    }});
  }

  function card(purpose: Purpose) {
    const policy = policies?.[purpose];
    const api = purpose === 'api';
    const full = policy && policy.origins.length >= 64;
    return <Card size="small" className="min-w-0" title={<Flex align="center" gap={8} wrap>
      {titles[purpose]}白名单 {policy && <Tag>版本 {policy.version}</Tag>}
    </Flex>} extra={canEdit && <Button type="primary" icon={<PlusOutlined/>} disabled={disabled || full}
      aria-label={`添加${titles[purpose]}地址`} onClick={() => setChange({purpose, action: 'add', origin: ''})}>添加地址</Button>}>
      <Flex vertical gap={12}>
        <Typography.Text type="secondary">{api ? '用于连接验证、模型调用和查询供应商任务状态。'
          : '按供应商限制图片下载来源。下载时不携带模型 API 密钥。'}</Typography.Text>
        {!api && waiting.map(item => <Alert key={item.origin} showIcon type="warning"
          title={`有 ${item.tasks} 个任务等待下载授权`}
          description={<Flex align="center" justify="space-between" gap={8} wrap>
            <div className="min-w-0 break-all">DashScope · {item.origin}<br/>
              最早于 {new Date(item.earliestDeadline).toLocaleString()} 到期，放行后自动重试保存。</div>
            {canEdit && <Button disabled={disabled || full} onClick={() =>
              setChange({purpose, action: 'review', origin: item.origin, tasks: item.tasks})}>审核并加入</Button>}
          </Flex>}/>)}
        <Table size="small" rowKey="origin" loading={loading} pagination={false}
          dataSource={policy?.origins.map(value => ({origin: value}))}
          locale={{emptyText: policy ? '暂无地址，默认拒绝访问' : '暂无数据'}}
          columns={[
            ...(!api ? [{title: '供应商', width: 110, render: () => 'DashScope'}] : []),
            {title: api ? '允许访问的 API 地址' : '允许下载的地址', dataIndex: 'origin', className: 'break-all'},
            ...(canEdit ? [{title: '操作', width: 72, render: (_: unknown, row: {origin: string}) =>
              <Button danger type="link" size="small" disabled={disabled}
                onClick={() => setChange({purpose, action: 'remove', origin: row.origin})}>移除</Button>}] : []),
          ]}/>
        {policy && <Typography.Text type="secondary">已配置 {policy.origins.length} / 64 个地址</Typography.Text>}
      </Flex>
    </Card>;
  }

  return <Flex vertical gap={12} className="h-full overflow-y-auto p-4">
    <Flex justify="space-between" align="center" gap={8} wrap>
      <Typography.Text type="secondary">适用于所有租户和工作空间 ｜ 两份白名单独立生效</Typography.Text>
      <Flex gap={8}>
        <Button icon={<HistoryOutlined/>} onClick={() => setHistory(true)}>变更记录</Button>
        <Button aria-label="刷新出口策略" icon={<ReloadOutlined/>} loading={loading} disabled={saving}
          onClick={() => { setNotice(''); void load(); }}/>
      </Flex>
    </Flex>
    {error && <Alert type="error" title={error}/>}
    {notice && <Alert type="success" title={notice}/>}
    {blocked && <Alert type="warning" title="本地操作记录不可用，请检查浏览器存储后重新打开页面。"/>}
    {canEdit && !saving && pending.map(({purpose, operation}) =>
      <Alert key={purpose} type="warning" title={`${titles[purpose]}白名单的保存结果待确认`}
        action={<Button disabled={blocked || loading} onClick={() => void save(purpose, operation)}>重试确认原操作</Button>}/>)}
    <div className="grid items-start gap-4 xl:grid-cols-[44fr_56fr]">{card('api')}{card('download')}</div>
    {history && <History close={() => setHistory(false)}/>}
    {change && <Modal open title={reviewing ? '加入结果下载白名单？' : removing ? `从${titles[change.purpose]}白名单移除？` : `添加${titles[change.purpose]}地址`}
      onCancel={() => setChange(undefined)} onOk={confirm} cancelText="取消"
      okText={reviewing ? '确认加入' : removing ? '确认移除' : '确认添加'} okButtonProps={{danger: removing, disabled: disabled || !!problem}}>
      <Flex vertical gap={12}>
        {change.purpose === 'download' && <Typography.Text>供应商　DashScope</Typography.Text>}
        {change.action === 'add' ? <>
          <Input aria-label="HTTPS 地址" value={change.origin} placeholder="https://example.com" maxLength={2048}
            onChange={event => setChange({...change, origin: event.target.value})} onPressEnter={confirm}/>
          <Typography.Text type="secondary">请省略路径、查询参数和通配符。保存后立即对所有租户生效。</Typography.Text>
        </> : <Typography.Text strong className="break-all">{change.origin}</Typography.Text>}
        {reviewing && <Alert type="info" title="允许所有租户通过 DashScope 从该来源下载图片。"
          description={`系统将尝试取回 ${change.tasks} 个未过期原任务的图片。仅重试下载和保存，不重新生成，不重复扣费。`}/>}
        {removing && <Alert type="warning" title={change.purpose === 'api' ? '所有租户发往该地址的新模型请求将被阻止。' : '所有租户从该来源发起的后续下载将被阻止。'}/>}
        {problem && !!change.origin && <Typography.Text type="danger">{problem}</Typography.Text>}
      </Flex>
    </Modal>}
  </Flex>;
}
