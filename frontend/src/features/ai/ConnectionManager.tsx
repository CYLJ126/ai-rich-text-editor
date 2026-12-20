import {useConfigurationDraft} from '@/features/configuration/ConfigurationBoundary';
import React, {useEffect, useId, useMemo, useRef, useState} from 'react';
import {DownOutlined, RightOutlined} from '@ant-design/icons';
import {
  Alert,
  Button,
  Card,
  Descriptions,
  Flex,
  Form,
  Input,
  InputNumber,
  Popconfirm,
  Select,
  Tag,
  Typography
} from 'antd';
import {AiApiError} from '@/services/arte-ai/request';
import {
  type ConnectionCommand,
  catalogVersionLabel,
  connectionRouteKey,
  type ConnectionSettings,
  connectionSettingsSchema,
  type ConnectionView,
  executeConnectionCommand,
  getConnections,
  type ManagedConnection,
} from '@/services/platform/connection';
import {type Operation, readOperation, saveOperation} from './storage';
import MasterDetailLayout from '@/components/MasterDetailLayout';
import './configurationStateToggle.css';

type Saved = { scope: { tenantId: string; workspaceId: string }; command: ConnectionCommand };
type Props = {
  userId: string; tenantId?: string; onUnsafeChange?: (unsafe: boolean) => void; egressRevision?: number;
  onCatalogChanged?: () => void;
};
type ConnectionForm = Omit<ConnectionSettings, 'providerId' | 'protocol'> & { route: string };

const defaults: Partial<ConnectionForm> = {
  id: '',
  endpoint: '',
  connectTimeoutSeconds: 5,
  responseTimeoutSeconds: 120,
  maxResponseBytes: 1048576,
};

/** 平台审核连接独立于空间 AI 准备；管理资格以服务端当前 RBAC 为准。 */
export default function ConnectionManager(props: Props) {
  return <Manager key={JSON.stringify([props.userId, props.tenantId])} {...props}/>;
}

function Manager({userId, tenantId, onUnsafeChange, egressRevision, onCatalogChanged}: Props) {
  const context = useMemo(() => ({userId, scope: {tenantId: tenantId ?? 'control-admin', workspaceId: 'connections'}}), [userId, tenantId]);
  const [restored] = useState(() => readOperation<Saved>(context, 'connection-configuration', ''));
  const pendingRef = useRef<Operation<Saved> | null>(restored.value);
  const [pending, setPending] = useState(pendingRef.current);
  const [blocked, setBlocked] = useState(!!restored.warning);
  const [view, setView] = useState<ConnectionView>();
  const [loading, setLoading] = useState(false);
  const [saving, setSaving] = useState(false);
  const writing = useRef(false);
  const [dirty, setDirty] = useState(false);
  const [editing, setEditing] = useState(!!restored.value);
  const [selected, setSelected] = useState<string>();
  const [collapsedGroups, setCollapsedGroups] = useState<string[]>([]);
  const [egressExpanded, setEgressExpanded] = useState(true);
  const egressDetailsId = useId();
  const [error, setError] = useState('');
  const [notice, setNotice] = useState('');
  const [form] = Form.useForm<ConnectionForm>();
  const live = useRef(true);
  const reader = useRef<AbortController | null>(null);
  const unsafe = dirty || !!pending || blocked || saving;
  const disabled = !view || loading || saving || !!pending || blocked;
  useConfigurationDraft({
    group: 'connections', label: tenantId ? '租户连接修改' : '平台连接修改',
    status: blocked ? 'blocked' : saving ? 'submitting' : pending ? 'pending' : dirty ? 'dirty' : 'clean',
    discard: () => {
      setDirty(false);
      form.resetFields();
      setEditing(false);
      setSelected(undefined);
      return true;
    }
  });


  useEffect(() => {
    onUnsafeChange?.(unsafe);
  }, [unsafe, onUnsafeChange]);
  useEffect(() => () => onUnsafeChange?.(false), [onUnsafeChange]);
  useEffect(() => {
    const protect = (event: BeforeUnloadEvent) => {
      if (unsafe) {
        event.preventDefault();
        event.returnValue = '';
      }
    };
    window.addEventListener('beforeunload', protect);
    return () => window.removeEventListener('beforeunload', protect);
  }, [unsafe]);

  function failure(error: unknown) {
    if (error instanceof AiApiError) {
      if (error.httpStatus === 401) return '登录已失效，请重新登录后确认原操作。';
      if (error.httpStatus === 403) return tenantId ? '当前账号没有此租户的 AI 目录管理权限。' : '只有平台配置管理员可以管理审核连接；租户或空间角色不会自动获得此权限。';
      if (error.httpStatus === 409) return '目录版本已变化或原操作参数不一致，请确认原操作或重新读取目录后修改。';
      if (error.httpStatus === 400) return '连接未保存，请检查字段、受支持供应商及平台出口策略允许的 origin。';
      if (error.httpStatus === 404) return '当前部署尚未开放数据库连接管理，请确认后端版本与 DATABASE 模式。';
    }
    return '请求结果暂时无法确认；若有待确认操作，请按原参数和原操作键重试。';
  }

  async function load() {
    reader.current?.abort();
    const controller = new AbortController();
    reader.current = controller;
    setLoading(true);
    setError('');
    try {
      const value = await (tenantId ? getConnections({signal: controller.signal}, tenantId) : getConnections({signal: controller.signal}));
      if (live.current && !controller.signal.aborted)
        setView(previous => previous && previous.version > value.version ? previous : value);
    } catch (error) {
      if (live.current && !controller.signal.aborted) {
        setError(failure(error));
        setView(undefined);
      }
    } finally {
      if (live.current && !controller.signal.aborted) setLoading(false);
    }
  }

  useEffect(() => {
    live.current = true;
    const command = pendingRef.current?.request.command;
    if (command?.kind === 'publish') {
      const {providerId, protocol, ...fields} = command.request.settings;
      form.setFieldsValue({...fields, route: connectionRouteKey({providerId, protocol})});
    }
    return () => {
      live.current = false;
      reader.current?.abort();
    };
  }, []);
  useEffect(() => {
    void load();
  }, [egressRevision]);

  async function run(command?: ConnectionCommand) {
    if (writing.current || blocked || !live.current) return;
    if (pendingRef.current && command) return;
    const operation = pendingRef.current ?? (command ? {
      key: crypto.randomUUID(),
      request: {scope: context.scope, command}
    } : null);
    if (!operation) return;
    if (!saveOperation(context, 'connection-configuration', '', operation)) {
      setBlocked(true);
      return;
    }
    pendingRef.current = operation;
    setPending(operation);
    writing.current = true;
    setSaving(true);
    setError('');
    setNotice('');
    try {
      const value = await (tenantId ? executeConnectionCommand(operation.request.command, operation.key, tenantId)
        : executeConnectionCommand(operation.request.command, operation.key));
      if (!live.current) return;
      setView(previous => previous && previous.version > value.version ? previous : value);
      pendingRef.current = null;
      setPending(null);
      setBlocked(!saveOperation(context, 'connection-configuration', '', null));
      setDirty(false);
      form.resetFields();
      setEditing(false);
      setSelected(undefined);
      setNotice(operation.request.command.kind === 'publish'
        ? '连接版本已发布。'
        : '连接状态已更新。');
      onCatalogChanged?.();
    } catch (error) {
      if (!live.current) return;
      const uncertain = !(error instanceof AiApiError) || error.httpStatus >= 500 || error.httpStatus < 300
        || [401, 403, 408].includes(error.httpStatus) || error.code === 'PLATFORM_IDEMPOTENCY_CONFLICT';
      if (!uncertain) {
        pendingRef.current = null;
        setPending(null);
        setBlocked(!saveOperation(context, 'connection-configuration', '', null));
      }
      setError(failure(error));
    } finally {
      writing.current = false;
      if (live.current) setSaving(false);
    }
  }

  function edit(connection: ManagedConnection) {
    if (disabled || dirty) return;
    setEditing(false);
    setSelected(JSON.stringify(connection.reference));
    form.setFieldsValue({
      id: connection.reference.id,
      route: connectionRouteKey(connection),
      endpoint: connection.endpoint,
      connectTimeoutSeconds: connection.connectTimeoutSeconds,
      responseTimeoutSeconds: connection.responseTimeoutSeconds,
      maxResponseBytes: connection.maxResponseBytes
    });
    setDirty(false);
    setNotice('');
  }

  const groups = [...new Set((view?.connections ?? []).map(connection => connection.reference.id))].reverse();
  const groupedConnections = <Flex vertical gap={10}>
    {!groups.length && <Typography.Text type="secondary">尚无审核连接。</Typography.Text>}
    {groups.map(id => {
      const connections = [...(view?.connections ?? [])].filter(connection => connection.reference.id === id).reverse();
      const connectionEnabled = connections[0].connectionEnabled ?? connections[0].state === 'ENABLED';
      const collapsed = collapsedGroups.includes(id);
      return <Card key={id} size="small" className="connection-group">
        <Flex align="center" justify="space-between" gap={8} wrap className="connection-group-heading">
          <Flex align="center" gap={8} wrap>
            <Button type="text" size="small" aria-label={`${collapsed ? '展开' : '收起'}连接 ${id}`}
                    icon={collapsed ? <RightOutlined/> : <DownOutlined/>}
                    aria-expanded={!collapsed} onClick={() => setCollapsedGroups(previous => collapsed
              ? previous.filter(value => value !== id) : [...previous, id])}/>
            <Typography.Text strong>{id}</Typography.Text>
            <Tag color={connectionEnabled ? 'green' : 'default'}
                 style={{marginInlineEnd: 0}}>{connectionEnabled ? '连接已启用' : '连接已停用'}</Tag>
          </Flex>
          <Popconfirm title={connectionEnabled ? `停用连接 ${id} 的全部版本？` : `启用连接 ${id}？`}
                      description={connectionEnabled ? '所有版本将不可用，引用该连接的模型可能无法调用。' : '仅恢复连接；各版本仍保持各自的启停状态。'}
                      okText={connectionEnabled ? '确认停用' : '确认启用'} cancelText="取消"
                      disabled={disabled || dirty}
                      onConfirm={() => void run({
                        kind: 'state',
                        request: {expectedVersion: view!.version, id, enabled: !connectionEnabled}
                      })}>
            <Button size="small" disabled={disabled || dirty}>{connectionEnabled ? '停用全部版本' : '启用连接'}</Button>
          </Popconfirm>
        </Flex>
        {!collapsed && <Flex vertical gap={10}>
          {connections.map(connection => {
            const key = JSON.stringify(connection.reference);
            const versionEnabled = connection.versionEnabled ?? connection.state === 'ENABLED';
            return <Card key={key} size="small" data-disabled={disabled || dirty || undefined}
                         className={`master-detail-card${selected === key ? ' master-detail-card-selected' : ''}`}
                         onClick={() => edit(connection)}>
              <div className="master-detail-card-select" role="button"
                   aria-label={`以此版本编辑 ${id}@${catalogVersionLabel(connection.reference.version)}`}
                   aria-pressed={selected === key} aria-disabled={disabled || dirty || undefined}
                   tabIndex={disabled || dirty ? -1 : 0}
                   onKeyDown={event => {
                     if ((event.key === 'Enter' || event.key === ' ') && event.target === event.currentTarget) {
                       event.preventDefault();
                       edit(connection);
                     }
                   }}>
                <Flex vertical gap={8}>
                  <Typography.Text
                    strong>{connection.providerId} · {id}@{catalogVersionLabel(connection.reference.version)}</Typography.Text>
                  <Typography.Text>{connection.endpoint}</Typography.Text>
                  <Typography.Text type="secondary">{connection.protocol.id}@{connection.protocol.version} ·
                    连接 {connection.connectTimeoutSeconds}s ·
                    响应 {connection.responseTimeoutSeconds}s</Typography.Text>
                </Flex>
              </div>
              <Flex justify="end" className="master-detail-card-actions" onClick={event => event.stopPropagation()}>
                <Popconfirm title={`${versionEnabled ? '停用' : '启用'}连接版本 ${id}@${catalogVersionLabel(connection.reference.version)}？`}
                            description={versionEnabled ? '此版本将不可选，引用它的模型可能无法调用；其他版本不受影响。' : '启用后此版本可供符合条件的方案选择。'}
                            okText={versionEnabled ? '确认停用版本' : '确认启用版本'} cancelText="取消"
                            disabled={disabled || dirty || !connectionEnabled}
                            onConfirm={() => void run({
                              kind: 'versionState', request: {
                                expectedVersion: view!.version,
                                reference: connection.reference, enabled: !versionEnabled
                              }
                            })}>
                  <Button size="small"
                          className={`configuration-state-toggle${versionEnabled && connectionEnabled ? ' is-enabled' : ''}`}
                          aria-label={`${versionEnabled ? '停用' : '启用'}连接版本 ${id}@${catalogVersionLabel(connection.reference.version)}`}
                          aria-pressed={versionEnabled} disabled={disabled || dirty || !connectionEnabled}>
                    {versionEnabled ? '已启用' : '已停用'}{!connectionEnabled && ' · 连接已停用'}
                  </Button>
                </Popconfirm>
              </Flex>
            </Card>;
          })}
        </Flex>}
      </Card>;
    })}
  </Flex>;

  return <MasterDetailLayout
    label="数据库连接管理"
    actions={[
      {
        key: 'refresh',
        label: '重新读取连接目录',
        icon: 'ReloadOutlined',
        loading,
        disabled: saving || !!pending || blocked,
        onClick: () => void load()
      },
      {
        key: 'add',
        label: '创建连接新版本',
        icon: 'PlusOutlined',
        disabled: disabled || dirty || !view?.routes.length,
        onClick: () => {
          setSelected(undefined);
          setEditing(true);
          form.resetFields();
          if (view?.routes.length === 1) form.setFieldValue('route', connectionRouteKey(view.routes[0]));
          setDirty(false);
          setNotice('');
        }
      },
    ]}
    selectedKey={selected} onSelect={key => {
    const connection = view?.connections.find(c => JSON.stringify(c.reference) === key);
    if (connection) edit(connection);
  }}
    emptyText="尚无审核连接。"
    listHeader={view && <Flex vertical gap={4} style={{marginBlockEnd: 12}}>
      <Flex align="center" justify="space-between" gap={8}>
        <Typography.Text type="secondary" ellipsis style={{minWidth: 0}}>
          目录版本 {view.version}{!tenantId && ` · 平台出口策略（${view.allowedOrigins.length} 个地址）`}
        </Typography.Text>
        {!tenantId && <Button type="text" size="small" style={{flexShrink: 0}}
                icon={egressExpanded ? <DownOutlined/> : <RightOutlined/>}
                aria-expanded={egressExpanded} aria-controls={egressDetailsId}
                aria-label={egressExpanded ? '收起平台出口策略' : '展开平台出口策略'}
                onClick={() => setEgressExpanded(expanded => !expanded)}>
          {egressExpanded ? '收起' : '展开'}
        </Button>}
      </Flex>
      {!tenantId && <div id={egressDetailsId} hidden={!egressExpanded}>
        <Typography.Text type="secondary" style={{overflowWrap: 'anywhere'}}>
          {view.allowedOrigins.join('、') || '未配置，当前不能发布连接'}
        </Typography.Text>
      </div>}
    </Flex>}
    items={[]} listContent={groupedConnections}>
    <Typography.Paragraph>{tenantId ? '填写本租户的供应商地址。发布时会校验平台出口策略。' : '审核连接由平台配置管理员发布。模型草稿单独配置并验证凭据。'}</Typography.Paragraph>
    {view && !view.routes.length && <Alert type="info" title="当前没有已登记的模型协议。"/>}
    {blocked &&
      <Alert type="warning" showIcon title="恢复记录无法可靠保存或读取，已阻止新操作；请保留本页并检查浏览器存储。"/>}
    {error && <Alert type="warning" showIcon title={error}/>}
    {notice && <Alert type="success" showIcon title={notice}/>}
    {pending && <Card title="待确认连接操作" size="small">
      <Typography.Paragraph>按原参数和原操作键重试；不会重新生成连接版本。刷新页面后也应先确认这项操作。</Typography.Paragraph>
      <Button loading={saving} disabled={blocked} onClick={() => void run()}>重试确认原连接操作</Button>
    </Card>}
    {view && !view.initialized && <Alert type="info" title="数据库目录为空，可以直接创建第一个审核连接。"/>}
    {view && !editing && !selected &&
      <Typography.Paragraph>选择连接版本查看，点击添加图标创建新版本。</Typography.Paragraph>}
    {view && !editing && selected && view.connections.filter(c => JSON.stringify(c.reference) === selected).map(connection =>
      <Card key={selected} size="small" title={`${connection.reference.id} · ${catalogVersionLabel(connection.reference.version)}`}
            extra={<Button type="primary" disabled={disabled || dirty}
                           onClick={() => setEditing(true)}>以此版本创建新版本</Button>}>
        <Alert type="info" showIcon title="新版本默认启用，连接整体启用后可供方案选择。"/>
        <Descriptions column={1} size="small" items={[
          {
            key: 'route',
            label: '供应商与协议',
            children: `${connection.providerId} · ${connection.protocol.id}@${connection.protocol.version}`
          },
          {key: 'endpoint', label: 'API 基础地址', children: connection.endpoint},
          {key: 'connect', label: '连接超时（秒）', children: connection.connectTimeoutSeconds},
          {key: 'response', label: '响应超时（秒）', children: connection.responseTimeoutSeconds},
          {key: 'limit', label: '响应字节上限', children: connection.maxResponseBytes},
        ]}/>
      </Card>)}
    {view && editing && <>
      <Card title="创建连接／发布连接新版本" size="small">
        <Typography.Paragraph
          type="secondary">相同连接标识会保存为默认启用的新版本。发布此版本仅登记连接。</Typography.Paragraph>
        <Form form={form} name="ai-connection-management" initialValues={defaults} layout="vertical"
              disabled={disabled || !view.routes.length}
              onValuesChange={() => setDirty(true)} onFinish={values => {
          const {route: key, ...fields} = values;
          const route = view.routes.find(candidate => connectionRouteKey(candidate) === key);
          if (!route) {
            setError('所选供应商与协议当前不可用，请重新选择。');
            return;
          }
          const result = connectionSettingsSchema.safeParse({
            ...fields,
            providerId: route.providerId,
            protocol: route.protocol
          });
          if (!result.success) {
            setError('请填写有效的连接标识、基础地址和范围内的连接参数。');
            return;
          }
          void run({kind: 'publish', request: {expectedVersion: view.version, settings: result.data}});
        }}>
          <Form.Item name="id" label="连接标识" rules={[{required: true, whitespace: true, max: 256}]}><Input
            aria-label="连接标识"/></Form.Item>
          <Form.Item name="route" label="供应商与协议" rules={[{required: true}]}><Select aria-label="供应商与协议"
                                                                                          options={view.routes.map(route => ({
                                                                                            value: connectionRouteKey(route),
                                                                                            label: `${route.providerId} · ${route.protocol.id}@${route.protocol.version}`
                                                                                          }))}/></Form.Item>
          <Form.Item name="endpoint" label="API 基础地址" rules={[{required: true, type: 'url'}]}><Input
            aria-label="API 基础地址" placeholder="https://api.example.com/v1" maxLength={2048}/></Form.Item>
          <Flex gap={12} wrap>
            <Form.Item name="connectTimeoutSeconds" label="连接超时（秒）" rules={[{required: true}]}><InputNumber
              aria-label="连接超时（秒）" min={1} max={60} precision={0}/></Form.Item>
            <Form.Item name="responseTimeoutSeconds" label="响应超时（秒）" rules={[{required: true}]}><InputNumber
              aria-label="响应超时（秒）" min={1} max={900} precision={0}/></Form.Item>
            <Form.Item name="maxResponseBytes" label="响应字节上限" rules={[{required: true}]}><InputNumber
              aria-label="响应字节上限" min={1} max={33554432} precision={0}/></Form.Item>
          </Flex>
          <Flex gap={8} wrap><Button htmlType="submit" type="primary" loading={saving}>发布连接版本</Button>
            <Button onClick={() => {
              form.resetFields();
              setDirty(false);
              setEditing(false);
              setSelected(undefined);
            }}>放弃连接修改</Button></Flex>
        </Form>
      </Card>
    </>}
  </MasterDetailLayout>;
}
