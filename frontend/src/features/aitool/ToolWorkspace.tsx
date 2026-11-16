import React, {useCallback, useEffect, useMemo, useState} from 'react';
import ToolApprovalInbox from './ToolApprovalInbox';
import ToolReconciliationInbox from './ToolReconciliationInbox';
import ToolObservationPanel from './ToolObservationPanel';
import {
  Alert,
  Button,
  Card,
  Drawer,
  Empty,
  Flex,
  Form,
  Input,
  Modal,
  Select,
  Space,
  Tabs,
  Tag,
  Typography,
} from 'antd';
import {ReloadOutlined, ToolOutlined} from '@ant-design/icons';
import MasterDetailLayout from '@/components/MasterDetailLayout';
import ViewportPage from '@/components/MasterDetailLayout/ViewportPage';
import type {WorkspaceView} from '@/services/platform/workspace';
import {
  defaultBindingRequest,
  activateToolBinding,
  listActiveToolBindings,
  listToolBindings,
  listTools,
  type ToolBinding,
  type ActiveToolBinding,
  type ToolFilters,
  toolRefKey,
  type ToolSummary,
} from '@/services/arte-ai/tool';
import type {DefinitionRef} from '@/services/arte-ai';
import {registerWorkspaceGuard} from '@/features/workspace/useWorkspace';
import {useToolPage} from './useToolPage';
import {toolFailure, useToolCommand} from './useToolCommand';
import ToolDetailPanel, {releaseName} from './ToolDetailPanel';
import BindingEditor from './BindingEditor';
import ToolRunPanel from './ToolRunPanel';
import ActionConfigurationPanel from './ActionConfigurationPanel';
import './tools.css';

export default function ToolWorkspace({
                                        userId,
                                        workspace,
                                        tabBarExtraContent,
                                        initialAction,
                                        trialSourceId,
                                      }: {
  userId: string;
  workspace: WorkspaceView;
  tabBarExtraContent?: React.ReactNode;
  initialAction?: string;
  trialSourceId?: string;
}) {
  const {tenantId, workspaceId} = workspace.scope;
  // 同空间元数据刷新不重置编辑器；真正切换由页面的账号／Scope key 隔离。
  const scope = useMemo(
    () => ({tenantId, workspaceId}),
    [tenantId, workspaceId],
  );
  const [filters, setFilters] = useState<ToolFilters>({});
  const [tab, setTab] = useState(initialAction ? 'actions' : 'catalog');
  const [selectedTool, setSelectedTool] = useState<ToolSummary | null>(null);
  const [selectedBinding, setSelectedBinding] = useState<ToolBinding | null>(
    null,
  );
  const [bindingDirty, setDirty] = useState(false);
  const [runDirty, setRunDirty] = useState(false);
  const [actionDirty, setActionDirty] = useState(false);
  const [runTool, setRunTool] = useState<string>();
  const [activeBindings, setActiveBindings] = useState<ActiveToolBinding[]>([]);
  const [activeError, setActiveError] = useState('');
  const [activeRefresh, setActiveRefresh] = useState(0);
  const [activating, setActivating] = useState(false);
  const [activeLoading, setActiveLoading] = useState(true);
  const dirty = bindingDirty || runDirty;
  const [bindingRevision, setBindingRevision] = useState(0);
  const [sessionCleared, setSessionCleared] = useState(false);
  const [modal, modalContext] = Modal.useModal();
  const catalogLoad = useCallback(
    (cursor: string | null, signal: AbortSignal) =>
      listTools(scope, cursor, {signal}, filters),
    [scope, filters],
  );
  const bindingsLoad = useCallback(
    (cursor: string | null, signal: AbortSignal) =>
      listToolBindings(scope, cursor, {signal}),
    [scope, bindingRevision],
  );
  const catalog = useToolPage(catalogLoad);
  const bindings = useToolPage(bindingsLoad);
  useEffect(() => {
    if (bindings.loading) return;
    const toolIds = [...new Set(bindings.records.map(item => item.toolId))];
    const controller = new AbortController();
    setActiveLoading(true);
    const pages = Array.from({length: Math.ceil(toolIds.length / 100)}, (_, index) =>
      listActiveToolBindings(scope, toolIds.slice(index * 100, (index + 1) * 100), {signal: controller.signal}));
    void Promise.all(pages).then(results => {
      if (controller.signal.aborted) return;
      setActiveBindings(results.flatMap(response => response.body.data));
      setActiveError('');
    }).catch(error => {
      if (controller.signal.aborted) return;
      setActiveBindings([]);
      setActiveError(toolFailure(error));
    }).finally(() => {
      if (!controller.signal.aborted) setActiveLoading(false);
    });
    return () => controller.abort();
  }, [scope, bindings.records, bindings.loading, activeRefresh]);

  const activate = async (binding: ToolBinding, revision: DefinitionRef) => {
    if (activating || activeLoading) return;
    setActivating(true);
    setActiveError('');
    const version = activeBindings.find(item => item.tool.id === binding.toolId)?.version ?? '0';
    try {
      const {body} = await activateToolBinding(scope, binding.toolId, revision, version, crypto.randomUUID());
      setActiveBindings(previous => [...previous.filter(item => item.tool.id !== binding.toolId), body.data]);
    } catch (error) {
      setActiveError(toolFailure(error));
      setActiveRefresh(value => value + 1);
    } finally {
      setActivating(false);
    }
  };
  useEffect(() => {
    const firstTool = catalog.records[0];
    if (tab === 'catalog' && firstTool) setSelectedTool(current => current ?? firstTool);
  }, [tab, catalog.records]);
  const command = useToolCommand({userId, scope}, (receipt) => {
    setSelectedTool(null);
    setSelectedBinding(receipt.binding);
    setTab('bindings');
    setDirty(false);
    setBindingRevision((value) => value + 1);
  });
  const protect = useCallback(
    (next: () => void, leavingWorkspace = false) => {
      if (!dirty && !(leavingWorkspace && actionDirty)) {
        next();
        return;
      }
      modal.confirm({
        title: '有尚未保存的配置',
        content: '切换后将放弃当前输入。已发送的操作仍可在原空间确认。',
        okText: '放弃输入并切换',
        cancelText: '继续编辑',
        onOk: () => {
          setDirty(false);
          setRunDirty(false);
          if (leavingWorkspace) setActionDirty(false);
          next();
        },
      });
    },
    [dirty, actionDirty, modal],
  );
  useEffect(
    () =>
      registerWorkspaceGuard(userId, (_nextScope, proceed) => protect(proceed, true)),
    [userId, protect],
  );
  useEffect(() => {
    const beforeUnload = (event: BeforeUnloadEvent) => {
      if (dirty || actionDirty) {
        event.preventDefault();
        event.returnValue = '';
      }
    };
    const clear = (event: Event) => {
      if ((event as CustomEvent<string>).detail === userId)
        setSessionCleared(true);
    };
    window.addEventListener('beforeunload', beforeUnload);
    window.addEventListener('arte-account-session-cleared', clear);
    return () => {
      window.removeEventListener('beforeunload', beforeUnload);
      window.removeEventListener('arte-account-session-cleared', clear);
    };
  }, [dirty, actionDirty, userId]);
  const disabled = command.busy || !!command.pending || command.blocked;
  if (sessionCleared)
    return <Alert type="info" title="账号会话已变化，请重新登录或刷新页面。"/>;
  const selectedToolKey = selectedTool ? toolRefKey(selectedTool.tool) : undefined;
  const commandFeedback = <>
    {command.error && <Alert type="warning" showIcon title={command.error}/>}
    {command.pending && (
      <Alert
        type="info"
        showIcon
        title="原配置操作尚待确认"
        description="请确认原操作；重复确认会复用原输入和原命令键。切换空间不会撤销服务器操作，回到原空间可继续确认。"
        action={
          <Button
            loading={command.busy}
            disabled={command.blocked}
            onClick={command.retry}
          >
            确认原操作
          </Button>
        }
      />
    )}
  </>;
  return (
    <section className="tool-workspace" aria-label="当前空间工具">
      {modalContext}
      {tab !== 'catalog' && commandFeedback}
      <Tabs
        activeKey={tab}
        onChange={next => {
          if (tab === 'catalog' && bindingDirty) {
            protect(() => {
              setSelectedTool(null);
              setTab(next);
            });
          } else {
            setTab(next);
          }
        }}
        tabBarExtraContent={{right: tabBarExtraContent}}
        items={[
          {
            key: 'actions',
            label: 'AI 任务配置',
            children: <ActionConfigurationPanel userId={userId} scope={scope} initialEntry={initialAction}
                                                trialSourceId={trialSourceId} onDirty={setActionDirty}/>
          },
          {key: 'observation', label: '执行记录与统计', children: <ToolObservationPanel context={{userId, scope}}/>},
          {key: 'reconciliations', label: '结果核对', children: <ToolReconciliationInbox context={{userId, scope}}/>},
          {key: 'approvals', label: '确认与审批', children: <ToolApprovalInbox context={{userId, scope}}/>},
          {
            key: 'run', label: '工具调用', forceRender: true,
            children: <>
              {activeError && <Alert type="warning" title={activeError}
              />}
              <Button size="small" loading={activeLoading} onClick={() => setActiveRefresh(value => value + 1)}>更新使用版本</Button>
              <ToolRunPanel context={{userId, scope}} bindings={bindings.records} activeBindings={activeBindings}
                            selectedToolId={runTool} onDirty={setRunDirty}/>
              {!bindings.exhausted && <Button loading={bindings.loading} onClick={bindings.more}>加载更多工具</Button>}
            </>,
          },
          {
            key: 'catalog',
            label: '工具目录',
            children: (
              <ViewportPage as="section" className="tool-catalog" label="工具目录">
                <MasterDetailLayout
                  label="工具目录" actions={[]} selectedKey={selectedToolKey}
                  onSelect={key => {
                    if (key === selectedToolKey) return;
                    const tool = catalog.records.find(item => toolRefKey(item.tool) === key);
                    if (tool) protect(() => setSelectedTool(tool));
                  }}
                  emptyText={catalog.loading ? '正在读取工具目录…' : catalog.error ? '无法读取工具目录'
                    : catalog.exhausted ? '当前筛选条件下暂无可见工具' : '本页暂无匹配项，可继续加载目录'}
                  listHeader={
                    <Form
                      className="tool-catalog-filters"
                      layout="vertical"
                      onFinish={(values) =>
                        setFilters(
                          Object.fromEntries(
                            Object.entries(values)
                              .filter(([, value]) => typeof value === 'string' && value.trim())
                              .map(([key, value]) => [key, String(value).trim()]),
                          ),
                        )
                      }
                    >
                      <Form.Item name="query">
                        <Input aria-label="搜索工具" placeholder="名称或用途" allowClear maxLength={200}/>
                      </Form.Item>
                      <Form.Item name="tag">
                        <Input aria-label="工具标签" placeholder="标签" allowClear maxLength={100}/>
                      </Form.Item>
                      <Form.Item name="providerId">
                        <Input aria-label="提供者" placeholder="提供者标识" allowClear maxLength={256}/>
                      </Form.Item>
                      <Form.Item name="state">
                        <Select
                          aria-label="发布状态" placeholder="发布状态" allowClear
                          options={['PUBLISHED', 'DEPRECATED', 'DISABLED'].map(value => ({value, label: releaseName[value]}))}
                        />
                      </Form.Item>
                      <Flex gap={8} wrap className="tool-catalog-filter-actions">
                        <Button type="primary" htmlType="submit" aria-label="筛选">筛选</Button>
                        <Button icon={<ReloadOutlined/>} onClick={catalog.refresh} loading={catalog.loading}
                                aria-label="刷新">刷新</Button>
                      </Flex>
                    </Form>
                  }
                  items={catalog.records.map(tool => ({
                    key: toolRefKey(tool.tool),
                    label: `查看 ${tool.title}，版本 ${tool.tool.version}`,
                    content: <Flex vertical gap={8}>
                      <Flex justify="space-between" align="center" gap={8} wrap>
                        <Space><ToolOutlined/><Typography.Text strong>{tool.title}</Typography.Text></Space>
                        <Tag>{releaseName[tool.release.state] ?? tool.release.state}</Tag>
                      </Flex>
                      <Typography.Paragraph ellipsis={{rows: 3}} style={{margin: 0}}>
                        {tool.description}
                      </Typography.Paragraph>
                      <Flex gap={4} wrap>
                        {tool.tags.map(tag => <Tag key={tag}>{tag}</Tag>)}
                        <Tag color={tool.risk.sideEffect === 'READ_ONLY' ? 'green' : 'orange'}>
                          {tool.risk.sideEffect === 'READ_ONLY' ? '只读' : '有业务副作用'}
                        </Tag>
                      </Flex>
                      <Typography.Text type="secondary">{tool.provider.id} · {tool.tool.version}</Typography.Text>
                    </Flex>,
                  }))}
                  listFooter={<Flex vertical gap={8} className="tool-catalog-footer">
                    {catalog.error && <Alert type="warning" title={catalog.error}
                                             action={<Button onClick={catalog.refresh}>重新读取</Button>}/>}
                    <Button loading={catalog.loading} disabled={catalog.exhausted || !!catalog.error} onClick={catalog.more}>
                      {catalog.exhausted ? '目录已加载完毕' : '继续加载目录'}
                    </Button>
                  </Flex>}
                >
                  <Flex vertical gap={16}>
                    {tab === 'catalog' && commandFeedback}
                    {selectedTool ? <ToolDetailPanel
                      key={selectedToolKey}
                      scope={scope}
                      tool={selectedTool}
                      disabled={disabled}
                      configurationError={command.error?.startsWith('配置不符合')}
                      onDirty={setDirty}
                      onPrepare={configuration => command.start(
                        'prepareDefaultBinding',
                        defaultBindingRequest(scope, selectedTool.tool, configuration),
                      )}
                    /> : !catalog.loading && <Empty description="请从左侧选择工具"/>}
                  </Flex>
                </MasterDetailLayout>
              </ViewportPage>
            ),
          },
          {
            key: 'bindings',
            label: '我的工具配置',
            children: (
              <Flex vertical gap={12}>
                <Flex justify="space-between" wrap gap={8}>
                  <Typography.Text type="secondary">
                    仅显示本人在 {workspace.name}{' '}
                    的配置。设为使用版本后，在工具调用中只需选择工具。
                  </Typography.Text>
                  <Button loading={bindings.loading} onClick={bindings.refresh}>
                    刷新配置
                  </Button>
                </Flex>
                {bindings.error && (
                  <Alert
                    type="warning"
                    title={bindings.error}
                    action={
                      <Button onClick={bindings.refresh}>重新读取</Button>
                    }
                  />
                )}
                {!bindings.records.length &&
                  !bindings.loading &&
                  !bindings.error && (
                    <Empty description="尚未准备工具配置，请从工具目录开始"/>
                  )}
                {activeError && <Alert type="warning" title={activeError}/>}
                {bindings.records.map((binding) => (
                  <Card size="small" key={binding.bindingId}>
                    <Flex justify="space-between" align="center" gap={12} wrap>
                      <Flex vertical gap={4}>
                        <Typography.Text strong>{binding.name}</Typography.Text>
                        <Typography.Text type="secondary">
                          {binding.toolId}
                        </Typography.Text>
                        <Flex gap={4}>
                          <Tag>{binding.enabled ? '已启用' : '已停用'}</Tag>
                          {activeBindings.find(item => item.binding.id === binding.bindingId) && (
                            <Tag color="green">使用版本 {activeBindings.find(item => item.binding.id === binding.bindingId)?.revision.version}</Tag>
                          )}
                          {binding.bindingId.startsWith('default-tool-') && (
                            <Tag color="blue">默认配置</Tag>
                          )}
                        </Flex>
                      </Flex>
                      <Space wrap>
                        {binding.enabled && activeBindings.some(item => item.binding.id === binding.bindingId)
                          ? <Button type="primary" onClick={() => protect(() => {
                            setRunTool(binding.toolId);
                            setTab('run');
                          })}>调用工具</Button>
                          : <Button disabled={!binding.enabled || activating || activeLoading} onClick={() => void activate(binding,
                            {type: 'binding', id: binding.bindingId, version: `r${binding.version}`})}>设为使用版本</Button>}
                      <Button
                        onClick={() =>
                          protect(() => {
                            setSelectedTool(null);
                            setSelectedBinding(binding);
                          })
                        }
                      >
                        管理配置
                      </Button> </Space>
                    </Flex>
                  </Card>
                ))}
                <Button
                  loading={bindings.loading}
                  disabled={bindings.exhausted || !!bindings.error}
                  onClick={bindings.more}
                >
                  {bindings.exhausted ? '配置已加载完毕' : '继续加载配置'}
                </Button>
              </Flex>
            ),
          },
        ]}
      />
      <Drawer
        open={!!selectedBinding}
        title="我的工具配置"
        onClose={() => protect(() => setSelectedBinding(null))}
        size="large"
        destroyOnHidden
        extra={
          command.pending && (
            <Button loading={command.busy} onClick={command.retry}>
              确认原操作
            </Button>
          )
        }
      >
        {command.error && (
          <Alert
            type="warning"
            title={command.error}
            className="tool-drawer-alert"
          />
        )}
        {activeError && <Alert type="warning" title={activeError}/>}
        {command.pending && (
          <Alert type="info" title="原配置操作尚待确认；请勿新建另一条操作。"/>
        )}
        {selectedBinding && (
          <BindingEditor
            key={`${selectedBinding.bindingId}:${bindingRevision}`}
            scope={scope}
            binding={selectedBinding}
            tools={catalog.records}
            disabled={disabled || activeLoading}
            onDirty={setDirty}
            onWrite={command.start}
            onActivate={revision => void activate(selectedBinding, revision)}
            activating={activating}
            activeRevision={activeBindings.find(item => item.binding.id === selectedBinding.bindingId)?.revision.version}
          />
        )}
      </Drawer>
    </section>
  );
}
