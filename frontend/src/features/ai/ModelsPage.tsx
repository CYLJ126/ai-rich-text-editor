import React, {useCallback, useEffect, useMemo, useRef, useState} from 'react';
import {history, useModel} from '@umijs/max';
import {Alert, Button, Flex, message, Modal, Select, Tabs, Typography} from 'antd';
import MasterDetailLayout from '@/components/MasterDetailLayout';
import ViewportPage from '@/components/MasterDetailLayout/ViewportPage';
import ModelManager, {modelAddAction, ModelListControls} from '@/features/ai/ModelManager';
import ConnectionManager from '@/features/ai/ConnectionManager';
import ModelPlanManager from '@/features/ai/ModelPlanManager';
import {useCurrentWorkspace, useWorkspaceManagement} from '@/features/workspace/useWorkspace';
import {readWorkspaceSelection, rememberWorkspaceSelection, workspaceSelectionOrder} from '@/features/workspace/workspaceSelection';
import {useDefaultWorkspace} from '@/features/workspace/useDefaultWorkspace';
import {
  browseTenantWorkspaces,
  getWorkspace,
  type WorkspaceScope,
  type WorkspaceSummary,
  type WorkspacePreference,
  type WorkspaceView
} from '@/services/platform/workspace';
import {type ModelSelection} from '@/services/platform/ai';
import {browseAccessibleTenants, getTenant, type TenantDetail, type TenantSummary} from '@/services/platform/tenant';
import {notifyAiConfiguration} from '@/features/workspace/aiConfigurationEvents';
import {sameScope} from '@/features/ai/storage';
import {aiLocation, parseAiIntent, useAiRoute, useChatReturn, verifyAiModel} from '@/features/ai/aiNavigation';
import {AiApiError} from '@/services/arte-ai/request';
import '@/features/ai/personalModels.css';
import ConfigurationBoundary, {
  useConfigurationFallback,
  useConfigurationNavigation
} from '@/features/configuration/ConfigurationBoundary';
import {configurationReadError, useConfigurationDirectory} from '@/features/configuration/useConfigurationDirectory';

export type ModelConfigurationTab = 'models' | 'sharing' | 'connections' | 'plans';
const scopeKey = (scope: WorkspaceScope) => JSON.stringify([scope.tenantId, scope.workspaceId]);
const spaceKey = (space: WorkspaceSummary) => scopeKey(space.scope);
const tenantKey = (tenant: TenantSummary) => tenant.id;
const readTenants = async (cursor: string | null, signal: AbortSignal) =>
  (await browseAccessibleTenants({cursor}, {signal})).body.data;
const managementPurpose = 'model-management-scope';
const modelUpdated = () => {
};

export default function ModelsPage({initialTab = 'models'}: { initialTab?: ModelConfigurationTab }) {
  const {initialState} = useModel('@@initialState');
  const userId = String(initialState?.currentUser?.id ?? initialState?.currentUser?.userid ?? '');
  if (!userId) return <Alert type="info" title="请登录后管理模型。"/>;
  return <ConfigurationBoundary key={userId} userId={userId}>
    <ModelConfiguration userId={userId} initialTab={initialTab}
                        hasWorkspaceMenu={initialState?.currentUser?.menus?.includes('EnvironmentWorkspaces') === true}/>
  </ConfigurationBoundary>;
}

function ModelConfiguration({userId, initialTab, hasWorkspaceMenu}: {
  userId: string; initialTab: ModelConfigurationTab; hasWorkspaceMenu: boolean;
}) {
  const directory = useWorkspaceManagement(userId);
  const [messageApi, messageContext] = message.useMessage();
  const chat = useCurrentWorkspace(userId);
  const navigation = useConfigurationNavigation();
  const search = useAiRoute();
  const requestedTab = new URLSearchParams(search).get('tab');
  const oldSpaceLink = requestedTab === 'workspace-ai';
  const platformEgressLink = requestedTab === 'egress';
  const route = useMemo(() => {
    try {
      const intent = parseAiIntent(search, userId);
      if (!oldSpaceLink && requestedTab !== null && !['models', 'connections', 'plans', 'sharing', 'egress'].includes(requestedTab))
        throw new Error('模型配置页签无效。');
      if (intent.returnTo === 'chat' && !intent.chat) throw new Error('返回聊天定位缺少原聊天空间。');
      if (intent.model && !intent.scope) throw new Error('缺少模型所属管理空间。');
      if (!oldSpaceLink && intent.management && !sameScope(intent.scope, intent.management))
        throw new Error('管理空间定位不一致。');
      if (!oldSpaceLink && intent.execution && (!intent.scope || !intent.model))
        throw new Error('执行空间定位缺少精确模型版本。');
      return {intent, error: ''};
    } catch (failure) {
      return {intent: null, error: failure instanceof Error ? failure.message : '模型定位无效。'};
    }
  }, [search, userId, oldSpaceLink, requestedTab]);
  const intent = route.intent;
  const chatReturn = useChatReturn(userId, chat?.scope, intent?.chat);
  const [workspace, setWorkspace] = useState<WorkspaceView | null>(null);
  const [localIntent, setLocalIntent] = useState(true);
  const [closed, setClosed] = useState(false);
  const [scopeError, setScopeError] = useState('');
  const [loadingScope, setLoadingScope] = useState<WorkspaceScope>();
  const scopeRead = useRef<AbortController | null>(null);
  const initializedIntent = useRef<typeof intent>(null);
  const [tab, setTab] = useState<ModelConfigurationTab>(initialTab === 'sharing' ? 'models' : initialTab);
  const [tenantSelection, setTenantSelection] = useState<string>();
  const selectedScope = workspace?.scope ?? loadingScope;
  const tenantId = selectedScope?.tenantId ?? tenantSelection;
  const [tenantRead, setTenantRead] = useState<{tenantId: string; detail?: TenantDetail; error?: string}>();
  const [tenantRevision, setTenantRevision] = useState(0);
  const tenantDirectory = useConfigurationDirectory(readTenants, tenantKey);
  const readTenantSpaces = useCallback(async (cursor: string | null, signal: AbortSignal) => tenantId && !closed
    ? (await browseTenantWorkspaces(tenantId, cursor, '', {signal})).body.data
    : {records: [], nextCursor: null, exhausted: true}, [tenantId, closed]);
  const tenantSpaces = useConfigurationDirectory(readTenantSpaces, spaceKey);
  const [modelUnsafe, setModelUnsafe] = useState(false);
  const [connectionUnsafe, setConnectionUnsafe] = useState(false);
  const [connectionRevision, setConnectionRevision] = useState(0);
  const [planRevision, setPlanRevision] = useState(0);
  const [planUnsafe, setPlanUnsafe] = useState(false);
  const [targetModel, setTargetModel] = useState<{ model: ModelSelection; management: WorkspaceScope } | null>(null);
  const unsafe = modelUnsafe || connectionUnsafe || planUnsafe;
  useConfigurationFallback(modelUnsafe, 'models', '模型配置');
  useConfigurationFallback(connectionUnsafe, 'connections', '供应商连接');
  useConfigurationFallback(planUnsafe, 'plans', '模型方案与费率');

  useEffect(() => {
    const logout = (event: Event) => {
      if ((event as CustomEvent<string>).detail !== userId) return;
      scopeRead.current?.abort();
      setWorkspace(null);
      setClosed(true);
    };
    window.addEventListener('arte-account-session-cleared', logout);
    return () => {
      scopeRead.current?.abort();
      window.removeEventListener('arte-account-session-cleared', logout);
    };
  }, [userId]);

  useEffect(() => {
    if (closed || !tenantId || oldSpaceLink || platformEgressLink) return;
    const read = new AbortController();
    setTenantRead(undefined);
    void getTenant(tenantId, {signal: read.signal}).then(({body}) => {
      if (!read.signal.aborted) setTenantRead({tenantId, detail: body.data});
    }).catch(failure => {
      if (read.signal.aborted) return;
      setTenantRead({tenantId, error: configurationReadError(failure, '租户目录权限暂不可核验，请重试。')});
    });
    return () => read.abort();
  }, [tenantId, tenantRevision, closed, oldSpaceLink, platformEgressLink]);

  useEffect(() => {
    if (requestedTab === 'connections' || requestedTab === 'plans' || requestedTab === 'models')
      setTab(requestedTab);
    else if (requestedTab === 'sharing') setTab('models');
  }, [requestedTab]);

  useEffect(() => {
    if (oldSpaceLink && intent && !unsafe && hasWorkspaceMenu)
      history.replace(aiLocation('workspaces', userId, intent));
  }, [oldSpaceLink, intent, unsafe, hasWorkspaceMenu, userId]);

  useEffect(() => {
    if (platformEgressLink && intent && !unsafe) history.replace('/Environment/PlatformAi');
  }, [platformEgressLink, intent, unsafe]);

  const readScopes = useCallback((candidates: WorkspaceScope[], model?: ModelSelection, execution?: WorkspaceScope) => {
    scopeRead.current?.abort();
    const read = new AbortController();
    scopeRead.current = read;
    setWorkspace(null);
    setScopeError('');
    void (async () => {
      for (const scope of candidates) {
        if (read.signal.aborted) return;
        setLoadingScope(scope);
        try {
          const {body} = await getWorkspace(scope, {signal: read.signal});
          if (read.signal.aborted) return;
          if (!sameScope(body.data.scope, scope)) throw new Error('管理空间响应不一致。');
          if (model && execution) await verifyAiModel(execution, model, read.signal);
          if (read.signal.aborted) return;
          setWorkspace(body.data);
          rememberWorkspaceSelection(userId, managementPurpose, body.data.scope);
          return;
        } catch (failure) {
          if (read.signal.aborted) return;
          if (!(failure instanceof AiApiError) || ![403, 404].includes(failure.httpStatus)) throw failure;
        }
      }
      throw new Error('管理空间不可访问。');
    })().catch(() => {
      if (!read.signal.aborted) setScopeError(model
        ? '管理空间、执行空间或指定模型版本不可读或已失效，请重新选择。'
        : '指定管理空间不可读或已失效，请重新选择。');
    }).finally(() => {
      if (!read.signal.aborted) setLoadingScope(undefined);
    });
  }, [userId]);

  useEffect(() => () => {
    scopeRead.current?.abort();
    initializedIntent.current = null;
  }, [intent, oldSpaceLink, platformEgressLink, closed]);

  useEffect(() => {
    if (closed || oldSpaceLink || platformEgressLink || !intent || initializedIntent.current === intent) return;
    if (!intent.scope && (!directory.loaded || (directory.loading && !directory.preference))) return;
    const scopes = intent.scope ? [intent.scope]
      : workspaceSelectionOrder([readWorkspaceSelection(userId, managementPurpose)], directory.preference);
    if (!scopes.length && directory.error) return;
    initializedIntent.current = intent;
    setTenantSelection(undefined);
    setLocalIntent(true);
    setTargetModel(null);
    if (scopes.length) readScopes(scopes, intent.model, intent.execution);
    else {
      scopeRead.current?.abort();
      setWorkspace(null);
      setScopeError('');
      setLoadingScope(undefined);
    }
  }, [intent, oldSpaceLink, platformEgressLink, closed, userId, directory.loaded, directory.loading, directory.preference, directory.error, readScopes]);

  const context = useMemo(() => workspace ? {userId, scope: workspace.scope} : null,
    [userId, workspace?.scope.tenantId, workspace?.scope.workspaceId]);
  const choices = new Map<string, WorkspaceView | WorkspaceSummary>(directory.records
    .filter(item => !tenantId || item.scope.tenantId === tenantId).map(item => [scopeKey(item.scope), item]));
  for (const item of tenantSpaces.records) {
    if (item.scope.tenantId === tenantId) choices.set(scopeKey(item.scope), item);
  }
  if (workspace) choices.set(scopeKey(workspace.scope), workspace);
  const tenantResult = tenantRead?.tenantId === tenantId ? tenantRead : undefined;
  const tenantChoices = new Map(tenantDirectory.records.map(item => [item.id, item.name]));
  if (tenantResult?.detail) tenantChoices.set(tenantResult.detail.id, tenantResult.detail.name);
  if (tenantId && !tenantChoices.has(tenantId)) tenantChoices.set(tenantId, '当前租户');
  const matchesIntent = localIntent && sameScope(workspace?.scope, intent?.scope);
  const exact = matchesIntent ? intent?.model : undefined;
  const execution = matchesIntent ? intent?.execution : undefined;
  const loadingText = loadingScope ? '正在核验管理空间，请稍候。'
    : !tenantId && !intent?.scope && (!directory.loaded || directory.loading) ? '正在读取管理空间偏好…' : '';
  const spaces = tenantId ? tenantSpaces : {
    nextCursor: directory.nextCursor, expired: directory.cursorExpired, error: directory.error,
    more: directory.loadMore, reload: () => directory.load(''), loading: directory.loading,
  };
  const canManageCatalog = !!tenantId && tenantResult?.detail?.actions.includes('tenant:ai-catalog:manage') === true;
  const catalogTab = tab === 'connections' || tab === 'plans';
  const active = catalogTab && canManageCatalog ? tab : 'models';

  if (closed) return <Alert type="warning" title="账号会话已结束，请重新登录后打开模型配置。"/>;
  if (route.error) return <Alert type="warning" title={route.error}
                                 action={<Button
                                   onClick={() => history.replace('/Environment/Models')}>打开模型目录</Button>}/>;
  if (oldSpaceLink) return <Alert type="info" title={hasWorkspaceMenu
    ? '正在打开工作空间 AI 配置。' : '当前账号未分配工作空间配置菜单。'}/>;
  if (platformEgressLink && !unsafe) return <Alert type="info" title="正在打开 AI 出口与策略。"/>;

  function selectTenant(nextTenantId: string) {
    if (nextTenantId === tenantId) return;
    navigation.request(() => {
      scopeRead.current?.abort();
      initializedIntent.current = intent;
      setLocalIntent(false);
      setTargetModel(null);
      setWorkspace(null);
      setLoadingScope(undefined);
      setScopeError('');
      setTenantSelection(nextTenantId);
    });
  }

  function selectWorkspace(key: string) {
    const next = choices.get(key);
    if (!next || sameScope(selectedScope, next.scope)) return;
    navigation.request(() => {
      initializedIntent.current = intent;
      setLocalIntent(false);
      setTargetModel(null);
      setTenantSelection(next.scope.tenantId);
      readScopes([next.scope]);
    }, tenantId === next.scope.tenantId ? ['models'] : undefined);
  }

  function catalogChanged() {
    setPlanRevision(value => value + 1);
    if (tenantId) notifyAiConfiguration(userId, {tenantId}, true);
  }

  function openExecutionSpace(scope: WorkspaceScope, model: ModelSelection, management: WorkspaceScope, focus?: 'budget') {
    navigation.request(() => {
      setTargetModel(null);
      history.push(aiLocation('workspaces', userId, {
        scope, execution: scope, model, management, chat: intent?.chat ?? chatReturn.scope, returnTo: 'models', focus,
      }));
    });
  }

  return <ViewportPage className="personal-models-page model-configuration-page" label="模型配置">
    {messageContext}
    {chatReturn.changed && <Alert type="info" title="原聊天空间已变化，请重新确认当前使用空间。"/>}
    {chatReturn.error && <Alert type="warning" title={chatReturn.error}/>}
    <div className="model-configuration-scope" role="group" aria-label="模型配置范围">
      <div className="model-configuration-scope-field">
        <label htmlFor="model-configuration-tenant">当前租户</label>
        <Select id="model-configuration-tenant" aria-label="选择租户" placeholder="选择租户" value={tenantId}
                showSearch optionFilterProp="label" loading={tenantDirectory.loading}
                options={[...tenantChoices].map(([value, label]) => ({value, label}))} onChange={selectTenant}
                popupRender={menu => <>{menu}{tenantDirectory.nextCursor && !tenantDirectory.expired &&
                  <Button loading={tenantDirectory.loading} onClick={tenantDirectory.more}>加载更多租户</Button>}
                  {tenantDirectory.error && <Button onClick={tenantDirectory.reload}>重新加载租户</Button>}</>}/>
      </div>
      <div className="model-configuration-scope-field">
        <label htmlFor="model-configuration-workspace">管理空间</label>
        <Select id="model-configuration-workspace" aria-label="选择管理空间" placeholder="选择管理空间"
                value={selectedScope && choices.has(scopeKey(selectedScope)) ? scopeKey(selectedScope) : undefined}
                loading={!!loadingText || spaces.loading} showSearch optionFilterProp="label" onChange={selectWorkspace}
                options={[...choices].map(([value, item]) => ({value, label: item.name}))}
                popupRender={menu => <>{menu}{spaces.nextCursor && !spaces.expired &&
                  <Button loading={spaces.loading} onClick={() => void spaces.more()}>加载更多工作空间</Button>}
                  {spaces.error != null && spaces.error !== '' &&
                    <Button onClick={() => void spaces.reload()}>重新加载工作空间</Button>}</>}/>
      </div>
    </div>
    {tenantResult?.error && <Alert type="warning" title={tenantResult.error}
      action={<Button onClick={() => setTenantRevision(value => value + 1)}>重新核验租户权限</Button>}/>}
    {catalogTab && !canManageCatalog && !tenantResult?.error && <Alert type="info" title={!tenantId
      ? '请选择要管理的租户。' : tenantResult?.detail ? '当前账号没有此租户的 AI 目录管理权限。' : '正在核验租户目录权限。'}/>}
    {unsafe && <Alert type="info" title="当前有未保存内容、临时密钥或待确认操作。切换页签保留内容，离开前请先处理。"/>}
    <Tabs tabBarExtraContent={<Button disabled={chatReturn.changed} loading={chatReturn.loading}
                                      onClick={chatReturn.back}>返回聊天</Button>}
          activeKey={active} onChange={value => setTab(value as ModelConfigurationTab)} destroyOnHidden={false} items={[
      {
        key: 'models', label: '模型管理', children: context ? <ModelManager context={context} onUpdated={modelUpdated}
                                                                            reviewedPlansRevision={planRevision}
                                                                            onOpenPlans={canManageCatalog ? () => setTab('plans') : undefined}
                                                                            showListFilters
                                                                            managementName={workspace?.name}
                                                                            initialModel={exact}
                                                                            executionScope={execution}
                                                                            authorization={initialTab === 'sharing' || (matchesIntent && intent?.view === 'authorization')}
                                                                            onUnsafeChange={setModelUnsafe}
                                                                            useInChatDisabled={unsafe}
                                                                            onUseInChat={sameScope(execution ?? context.scope, chatReturn.scope) && !chatReturn.changed ? chatReturn.back : undefined}
                                                                            onConfigureWorkspace={hasWorkspaceMenu ? (model, scope, focus) => {
                                                                              if (scope) openExecutionSpace(scope, model, context.scope, focus);
                                                                              else setTargetModel({
                                                                                model,
                                                                                management: context.scope
                                                                              });
                                                                            } : undefined}/>
          : <MasterDetailLayout label="模型管理" actions={[{
            ...modelAddAction, onClick: () => void messageApi.warning({
              key: 'model-management-scope', content: loadingText || '请先选择管理空间。'
            })
          }]} items={[]} onSelect={() => {
          }} listHeader={<ModelListControls/>}
                                emptyText={loadingText || '请选择管理空间'}>
            <Alert type={scopeError ? 'warning' : 'info'}
                   title={scopeError || '请选择管理空间，以创建空间模型或维护已有模型。'}/>
          </MasterDetailLayout>,
      },
      ...(canManageCatalog && tenantId ? [{
        key: 'connections',
        label: '供应商连接',
        children: <ConnectionManager userId={userId} tenantId={tenantId} onUnsafeChange={setConnectionUnsafe}
          onCatalogChanged={() => {
            setConnectionRevision(value => value + 1);
            catalogChanged();
          }}/>,
      }, {
        key: 'plans', label: '模型方案与费率', children: <ModelPlanManager userId={userId} tenantId={tenantId}
          workspaceId={workspace?.scope.workspaceId} onUnsafeChange={setPlanUnsafe}
          connectionRevision={connectionRevision} onCatalogChanged={catalogChanged}/>,
      }] : []),
    ]}/>
    {targetModel &&
      <ExecutionSpaceDialog userId={userId} preference={directory.preference} tenantId={targetModel.management.tenantId} onClose={() => setTargetModel(null)}
                            onSelect={scope => openExecutionSpace(scope, targetModel.model, targetModel.management)}/>}
  </ViewportPage>;
}

function ExecutionSpaceDialog({userId, preference, tenantId, onSelect, onClose}: {
  userId: string; preference: WorkspacePreference | null; tenantId: string;
  onSelect: (scope: WorkspaceScope) => void; onClose: () => void;
}) {
  const readPage = useCallback(async (cursor: string | null, signal: AbortSignal) =>
    (await browseTenantWorkspaces(tenantId, cursor, '', {signal})).body.data, [tenantId]);
  const directory = useConfigurationDirectory(readPage, spaceKey);
  const purpose = `model-execution-scope:${tenantId}`;
  const [selected, setSelected] = useState<string>();
  const preferred = useDefaultWorkspace({userId, available: directory.records, recent: [readWorkspaceSelection(userId, purpose)],
    preference, tenantId, readOutsideDirectory: !directory.loading || directory.records.length > 0});
  const options = preferred && !directory.records.some(item => sameScope(item.scope, preferred.scope))
    ? [...directory.records, preferred] : directory.records;
  const target = selected ? options.find(item => scopeKey(item.scope) === selected) : preferred;
  return <Modal title="选择执行空间" open okText="打开空间配置" cancelText="取消" onCancel={onClose}
                okButtonProps={{disabled: !target}} onOk={() => {
                  if (!target) return;
                  rememberWorkspaceSelection(userId, purpose, target.scope);
                  onSelect(target.scope);
                }}>
    <Flex vertical gap={8}>
      <Typography.Paragraph>选择同租户的执行空间，在工作空间页核验此版本，并按需启用模型和维护预算规则。</Typography.Paragraph>
      <Select aria-label="配置目标空间" placeholder="请选择执行空间"
              value={target && scopeKey(target.scope)} onChange={setSelected}
              loading={directory.loading} options={options.map(item => ({
                value: scopeKey(item.scope), label: `${item.name} · ${item.scope.workspaceId}`,
              }))}/>
      {directory.error && <Alert type="warning" title={directory.error}
                                 action={<Button onClick={directory.reload}>重新读取</Button>}/>}
      {directory.nextCursor && !directory.expired && <Button onClick={directory.more}>继续查找目标空间</Button>}
    </Flex>
  </Modal>;
}
