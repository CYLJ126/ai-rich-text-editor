import React, {useCallback, useEffect, useMemo, useRef, useState} from 'react';
import {history, useModel} from '@umijs/max';
import {Alert, Button, Flex, message, Modal, Select, Tabs, Typography} from 'antd';
import MasterDetailLayout from '@/components/MasterDetailLayout';
import ViewportPage from '@/components/MasterDetailLayout/ViewportPage';
import ModelManager, {modelAddAction, ModelListControls, modelRefreshAction} from '@/features/ai/ModelManager';
import ConnectionManager from '@/features/ai/ConnectionManager';
import ModelPlanManager from '@/features/ai/ModelPlanManager';
import ModelEgressPolicyEditor from '@/features/ai/ModelEgressPolicyEditor';
import DefaultAiTemplateEditor from '@/features/ai/DefaultAiTemplateEditor';
import {useCurrentWorkspace, useWorkspaceManagement} from '@/features/workspace/useWorkspace';
import {
  readWorkspaceSelection,
  rememberWorkspaceSelection,
  workspaceSelectionOrder
} from '@/features/workspace/workspaceSelection';
import {useDefaultWorkspace} from '@/features/workspace/useDefaultWorkspace';
import {
  browseAccessibleWorkspaces,
  browseTenantWorkspaces,
  getWorkspace,
  type WorkspacePreference,
  type WorkspaceScope,
  type WorkspaceSummary,
  type WorkspaceView
} from '@/services/platform/workspace';
import {
  type ConfigurationCapabilities,
  getConfigurationCapabilities,
  type ModelSelection
} from '@/services/platform/ai';
import {browseAccessibleTenants, getTenant, type TenantDetail, type TenantSummary} from '@/services/platform/tenant';
import {notifyAiConfiguration} from '@/features/workspace/aiConfigurationEvents';
import {readValue, sameScope, workspaceStorageKey, writeValue} from '@/features/ai/storage';
import {aiLocation, parseAiIntent, useAiRoute, useChatReturn, verifyAiModel} from '@/features/ai/aiNavigation';
import {AiApiError} from '@/services/arte-ai/request';
import '@/features/ai/personalModels.css';
import ConfigurationBoundary, {
  useConfigurationFallback,
  useConfigurationNavigation
} from '@/features/configuration/ConfigurationBoundary';
import {configurationReadError, useConfigurationDirectory} from '@/features/configuration/useConfigurationDirectory';

export type ModelConfigurationTab = 'models' | 'sharing' | 'connections' | 'plans' | 'egress';
type CatalogTab = 'connections' | 'plans';
const catalogLabels = {connections: '供应商连接', plans: '模型方案与费率'};
const scopeKey = (scope: WorkspaceScope) => JSON.stringify([scope.tenantId, scope.workspaceId]);
const spaceKey = (space: WorkspaceSummary) => scopeKey(space.scope);
const tenantKey = (tenant: TenantSummary) => tenant.id;
const readTenants = async (cursor: string | null, signal: AbortSignal) =>
  (await browseAccessibleTenants({cursor}, {signal})).body.data;
const readPickerWorkspaces = async (cursor: string | null, signal: AbortSignal) =>
  (await browseAccessibleWorkspaces(cursor, '', {signal})).body.data;
const managementPurpose = 'model-management-scope';
const modelUpdated = () => {
};

function catalogTenantKey(userId: string, tab: CatalogTab) {
  return workspaceStorageKey(userId, `model-catalog-tenant:${tab}`);
}

function readCatalogTenant(userId: string, tab: CatalogTab) {
  const {value} = readValue<unknown>(catalogTenantKey(userId, tab), true);
  return typeof value === 'string' && value.length > 0 && value.length <= 256 ? value : undefined;
}

function useCatalogAccess(tenantId: string | undefined) {
  const [result, setResult] = useState<{ tenantId: string; detail?: TenantDetail; error?: string }>();
  const [attempt, setAttempt] = useState(0);
  useEffect(() => {
    if (!tenantId) return;
    const read = new AbortController();
    setResult(undefined);
    void getTenant(tenantId, {signal: read.signal}).then(({body}) => {
      if (!read.signal.aborted) setResult({tenantId, detail: body.data});
    }).catch(failure => {
      if (!read.signal.aborted) setResult({
        tenantId, error: configurationReadError(failure, '租户目录权限暂不可核验，请重试。'),
      });
    });
    return () => read.abort();
  }, [tenantId, attempt]);
  const current = result?.tenantId === tenantId ? result : undefined;
  return {
    ...current,
    canManage: current?.detail?.actions.includes('tenant:ai-catalog:manage') === true,
    retry: () => setAttempt(value => value + 1),
  };
}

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
  const selectedScope = workspace?.scope ?? loadingScope;
  const [catalogTenants, setCatalogTenants] = useState<Partial<Record<CatalogTab, string>>>(() => ({
    connections: readCatalogTenant(userId, 'connections'),
    plans: readCatalogTenant(userId, 'plans'),
  }));
  const tenantDirectory = useConfigurationDirectory(readTenants, tenantKey);
  const workspaceDirectory = useConfigurationDirectory(readPickerWorkspaces, spaceKey);
  const manageableTenants = tenantDirectory.records.filter(tenant => tenant.currentRole === 0 || tenant.currentRole === 1);
  const catalogTab = tab === 'connections' || tab === 'plans' ? tab : undefined;
  const modelAccess = useCatalogAccess(closed || oldSpaceLink ? undefined : workspace?.scope.tenantId);
  const connectionsAccess = useCatalogAccess(closed || oldSpaceLink ? undefined : catalogTenants.connections);
  const plansAccess = useCatalogAccess(closed || oldSpaceLink ? undefined : catalogTenants.plans);
  const showCatalogTabs = manageableTenants.length > 0 || !!tenantDirectory.nextCursor
    || !!tenantDirectory.error || modelAccess.canManage || !!catalogTenants.connections || !!catalogTenants.plans;
  const preferredCatalogTenant = selectedScope?.tenantId ?? intent?.scope?.tenantId ?? directory.preference?.startupScope?.tenantId
    ?? directory.preference?.defaultScope?.tenantId;
  const defaultCatalogTenant = manageableTenants.find(tenant => tenant.id === preferredCatalogTenant)?.id
    ?? (modelAccess.canManage ? workspace?.scope.tenantId : undefined) ?? manageableTenants[0]?.id;
  const [modelUnsafe, setModelUnsafe] = useState(false);
  const [connectionUnsafe, setConnectionUnsafe] = useState(false);
  const [egressRevision, setEgressRevision] = useState(0);
  const [catalogRevisions, setCatalogRevisions] = useState<Record<string, number>>({});
  const [planUnsafe, setPlanUnsafe] = useState(false);
  const [targetModel, setTargetModel] = useState<{ model: ModelSelection; management: WorkspaceScope } | null>(null);
  const [platformCapabilities, setPlatformCapabilities] = useState<ConfigurationCapabilities>();
  const [platformReadFailed, setPlatformReadFailed] = useState(false);
  const [platformReadAttempt, setPlatformReadAttempt] = useState(0);
  const [templateOpen, setTemplateOpen] = useState(false);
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
    if (closed || oldSpaceLink) return;
    const read = new AbortController();
    setPlatformReadFailed(false);
    void getConfigurationCapabilities({signal: read.signal}).then(capabilities => {
      if (!read.signal.aborted) setPlatformCapabilities(capabilities);
    }).catch(() => {
      if (read.signal.aborted) return;
      setPlatformCapabilities(undefined);
      setPlatformReadFailed(true);
    });
    return () => read.abort();
  }, [closed, oldSpaceLink, platformReadAttempt]);

  useEffect(() => {
    if (closed || !catalogTab || !defaultCatalogTenant || catalogTenants[catalogTab]) return;
    if (!preferredCatalogTenant && !directory.loaded) return;
    setCatalogTenants(current => current[catalogTab] ? current : {...current, [catalogTab]: defaultCatalogTenant});
    writeValue(catalogTenantKey(userId, catalogTab), defaultCatalogTenant, true);
  }, [closed, catalogTab, catalogTenants, defaultCatalogTenant, preferredCatalogTenant, directory.loaded, userId]);

  useEffect(() => {
    if (requestedTab === 'connections' || requestedTab === 'plans' || requestedTab === 'models' || requestedTab === 'egress')
      setTab(requestedTab);
    else if (requestedTab === 'sharing') setTab('models');
  }, [requestedTab]);

  useEffect(() => {
    if (oldSpaceLink && intent && !unsafe && hasWorkspaceMenu)
      history.replace(aiLocation('workspaces', userId, intent));
  }, [oldSpaceLink, intent, unsafe, hasWorkspaceMenu, userId]);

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
  }, [intent, oldSpaceLink, closed]);

  useEffect(() => {
    if (closed || oldSpaceLink || !intent || initializedIntent.current === intent) return;
    if (!intent.scope && (!directory.loaded || (directory.loading && !directory.preference))) return;
    const scopes = intent.scope ? [intent.scope]
      : workspaceSelectionOrder([readWorkspaceSelection(userId, managementPurpose)], directory.preference);
    if (!scopes.length && directory.error) return;
    initializedIntent.current = intent;
    setLocalIntent(true);
    setTargetModel(null);
    if (scopes.length) readScopes(scopes, intent.model, intent.execution);
    else {
      scopeRead.current?.abort();
      setWorkspace(null);
      setScopeError('');
      setLoadingScope(undefined);
    }
  }, [intent, oldSpaceLink, closed, userId, directory.loaded, directory.loading, directory.preference, directory.error, readScopes]);

  const context = useMemo(() => workspace ? {userId, scope: workspace.scope} : null,
    [userId, workspace?.scope.tenantId, workspace?.scope.workspaceId]);
  const choices = new Map<string, WorkspaceView | WorkspaceSummary>(workspaceDirectory.records.map(item => [scopeKey(item.scope), item]));
  if (workspace) choices.set(scopeKey(workspace.scope), workspace);
  const tenantNames = new Map(tenantDirectory.records.map(item => [item.id, item.name]));
  for (const result of [modelAccess, connectionsAccess, plansAccess]) {
    if (result.detail) tenantNames.set(result.detail.id, result.detail.name);
  }
  const workspaceGroups = new Map<string, {
    key: string;
    label: string;
    options: { value: string; label: string; searchLabel: string }[]
  }>();
  const workspaceNames = new Set<string>();
  const duplicateWorkspaceNames = new Set<string>();
  for (const [value, item] of choices) {
    const tenantId = item.scope.tenantId;
    const label = tenantNames.get(tenantId) ?? `租户 ${tenantId}`;
    const group = workspaceGroups.get(tenantId) ?? {key: tenantId, label, options: []};
    group.options.push({value, label: item.name, searchLabel: `${label} ${item.name}`});
    workspaceGroups.set(tenantId, group);
    if (workspaceNames.has(item.name)) duplicateWorkspaceNames.add(item.name);
    workspaceNames.add(item.name);
  }
  const matchesIntent = localIntent && sameScope(workspace?.scope, intent?.scope);
  const exact = matchesIntent ? intent?.model : undefined;
  const execution = matchesIntent ? intent?.execution : undefined;
  const loadingText = loadingScope ? '正在核验管理空间，请稍候。'
    : !selectedScope && !intent?.scope && (!directory.loaded || directory.loading) ? '正在读取管理空间偏好…' : '';
  const canManageEgress = platformCapabilities?.available === true && platformCapabilities.manageEgress;
  const canViewEgress = canManageEgress || (platformCapabilities?.available === true && platformCapabilities.viewEgress === true);
  const canManageTemplate = platformCapabilities?.available === true && platformCapabilities.manageDefaultTemplate;
  const active = (catalogTab && showCatalogTabs) || (tab === 'egress' && canViewEgress) ? tab : 'models';

  if (closed) return <Alert type="warning" title="账号会话已结束，请重新登录后打开模型配置。"/>;
  if (route.error) return <Alert type="warning" title={route.error}
                                 action={<Button
                                   onClick={() => history.replace('/Environment/Models')}>打开模型目录</Button>}/>;
  if (oldSpaceLink) return <Alert type="info" title={hasWorkspaceMenu
    ? '正在打开工作空间 AI 配置。' : '当前账号未分配工作空间配置菜单。'}/>;

  function selectCatalogTenant(target: CatalogTab, tenantId: string, openTab = false) {
    if (tenantId === catalogTenants[target]) {
      if (openTab) setTab(target);
      return;
    }
    navigation.request(() => {
      setCatalogTenants(current => ({...current, [target]: tenantId}));
      writeValue(catalogTenantKey(userId, target), tenantId, true);
      if (openTab) setTab(target);
    }, [target]);
  }

  function selectWorkspace(key: string) {
    const next = choices.get(key);
    if (!next || sameScope(selectedScope, next.scope)) return;
    navigation.request(() => {
      initializedIntent.current = intent;
      setLocalIntent(false);
      setTargetModel(null);
      readScopes([next.scope]);
    }, ['models']);
  }

  function catalogChanged(tenantId: string) {
    setCatalogRevisions(current => ({...current, [tenantId]: (current[tenantId] ?? 0) + 1}));
    notifyAiConfiguration(userId, {tenantId}, true);
  }

  function openExecutionSpace(scope: WorkspaceScope, model: ModelSelection, management: WorkspaceScope, focus?: 'budget') {
    navigation.request(() => {
      setTargetModel(null);
      history.push(aiLocation('workspaces', userId, {
        scope, execution: scope, model, management, chat: intent?.chat ?? chatReturn.scope, returnTo: 'models', focus,
      }));
    });
  }

  const workspacePicker = <Select className="model-list-workspace-picker" aria-label="选择管理空间"
                                  placeholder="选择空间"
                                  value={selectedScope && choices.has(scopeKey(selectedScope)) ? scopeKey(selectedScope) : undefined}
                                  loading={!!loadingText || workspaceDirectory.loading} showSearch
                                  optionFilterProp="searchLabel"
                                  popupMatchSelectWidth={false}
                                  options={[...workspaceGroups.values()]} onChange={selectWorkspace}
                                  labelRender={({value, label}) => {
                                    const item = choices.get(String(value));
                                    return item && duplicateWorkspaceNames.has(item.name)
                                      ? `${item.name} · ${workspaceGroups.get(item.scope.tenantId)?.label}` : label;
                                  }}
                                  popupRender={menu => <>{menu}{workspaceDirectory.nextCursor && !workspaceDirectory.expired &&
                                    <Button loading={workspaceDirectory.loading}
                                            onClick={workspaceDirectory.more}>加载更多工作空间</Button>}
                                    {workspaceDirectory.error &&
                                      <Button onClick={workspaceDirectory.reload}>重新加载工作空间</Button>}</>}/>;

  function renderCatalog(target: CatalogTab) {
    const tenantId = catalogTenants[target];
    const access = target === 'connections' ? connectionsAccess : plansAccess;
    const options = new Map(manageableTenants.map(tenant => [tenant.id, tenant.name]));
    if (modelAccess.canManage && modelAccess.detail) options.set(modelAccess.detail.id, modelAccess.detail.name);
    if (tenantId && !options.has(tenantId)) options.set(tenantId, access.detail?.name ?? '当前租户');
    const picker = <Select className="model-catalog-tenant-picker" aria-label="选择租户" placeholder="选择租户"
                           value={tenantId} loading={tenantDirectory.loading} showSearch optionFilterProp="label"
                           popupMatchSelectWidth={false}
                           labelRender={({label}) => `租户：${label}`}
                           options={[...options].map(([value, label]) => ({value, label}))}
                           onChange={value => selectCatalogTenant(target, value)}
                           popupRender={menu => <>{menu}{tenantDirectory.nextCursor && !tenantDirectory.expired &&
                             <Button loading={tenantDirectory.loading}
                                     onClick={tenantDirectory.more}>加载更多租户</Button>}
                             {tenantDirectory.error &&
                               <Button onClick={tenantDirectory.reload}>重新加载租户</Button>}</>}/>;
    if (tenantId && access.canManage) {
      const revision = (catalogRevisions[tenantId] ?? 0) + egressRevision;
      return target === 'connections' ?
        <ConnectionManager userId={userId} tenantId={tenantId} toolbarStart={picker}
                           onUnsafeChange={setConnectionUnsafe} egressRevision={revision}
                           onCatalogChanged={() => catalogChanged(tenantId)}/> :
        <ModelPlanManager userId={userId} tenantId={tenantId} toolbarStart={picker}
                          onUnsafeChange={setPlanUnsafe} connectionRevision={revision}
                          onCatalogChanged={() => catalogChanged(tenantId)}/>;
    }
    const status = access.error ?? (tenantId ? (access.detail
      ? '当前账号没有此租户的 AI 目录管理权限。' : '正在核验租户目录权限。') : '请选择要管理的租户。');
    return <MasterDetailLayout label={catalogLabels[target]} actions={[]} items={[]} onSelect={() => {
    }} toolbarStart={picker}
                               emptyText={status}>
      {access.error && <Alert type="warning" title={access.error}
                              action={<Button onClick={access.retry}>重新核验租户权限</Button>}/>}
    </MasterDetailLayout>;
  }

  return <ViewportPage className="personal-models-page model-configuration-page" label="模型配置">
    {messageContext}
    {chatReturn.changed && <Alert type="info" title="原聊天空间已变化，请重新确认当前使用空间。"/>}
    {chatReturn.error && <Alert type="warning" title={chatReturn.error}/>}
    {catalogTab && !showCatalogTabs && <Alert type="info" title={tenantDirectory.loading
      ? '正在读取可管理租户。' : '当前账号没有可管理的租户 AI 目录。'}/>}
    {platformReadFailed ? <Alert type="warning" title="平台 AI 配置权限读取失败。"
                                 action={<Button
                                   onClick={() => setPlatformReadAttempt(value => value + 1)}>重新核验平台权限</Button>}/>
      : tab === 'egress' && !canViewEgress && <Alert type="info" title={platformCapabilities
      ? '当前账号没有平台出口策略权限。' : '正在核验平台出口策略权限。'}/>}
    {unsafe && <Alert type="info" title="当前有未保存内容、临时密钥或待确认操作。切换页签保留内容，离开前请先处理。"/>}
    <Tabs tabBarExtraContent={<Flex gap={8}>
      {canManageTemplate && <Button onClick={() => setTemplateOpen(true)}>平台默认 AI 模板</Button>}
      <Button disabled={chatReturn.changed} loading={chatReturn.loading} onClick={chatReturn.back}>返回聊天</Button>
    </Flex>}
          activeKey={active} onChange={value => setTab(value as ModelConfigurationTab)} destroyOnHidden={false} items={[
      {
        key: 'models', label: '模型管理', children: context ? <ModelManager context={context} onUpdated={modelUpdated}
                                                                            reviewedPlansRevision={(catalogRevisions[context.scope.tenantId] ?? 0) + egressRevision}
                                                                            onOpenPlans={modelAccess.canManage
                                                                              ? () => selectCatalogTenant('plans', context.scope.tenantId, true) : undefined}
                                                                            showListFilters
                                                                            workspacePicker={workspacePicker}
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
          : <MasterDetailLayout label="模型管理" actions={[{...modelRefreshAction, disabled: true}, {
            ...modelAddAction, onClick: () => void messageApi.warning({
              key: 'model-management-scope', content: loadingText || '请先选择管理空间。'
            })
          }]} items={[]} onSelect={() => {
          }} listHeader={<ModelListControls workspacePicker={workspacePicker}/>}
                                emptyText={loadingText || '请选择管理空间'}>
            <Alert type={scopeError ? 'warning' : 'info'}
                   title={scopeError || '请选择管理空间，以创建空间模型或维护已有模型。'}/>
          </MasterDetailLayout>,
      },
      ...(showCatalogTabs ? (['connections', 'plans'] as const).map(key => ({
        key, label: catalogLabels[key], children: renderCatalog(key),
      })) : []),
      ...(canViewEgress ? [{
        key: 'egress', label: '平台出口策略',
        children: <ModelEgressPolicyEditor userId={userId} canEdit={canManageEgress}
                                           onSaved={() => setEgressRevision(value => value + 1)}/>,
      }] : []),
    ]}/>
    {canManageTemplate && templateOpen && <Modal title="平台默认 AI 模板" open footer={null}
                                                 onCancel={() => navigation.request(() => setTemplateOpen(false), ['template'])}
                                                 styles={{body: {maxHeight: '70dvh', overflowY: 'auto'}}}>
      <DefaultAiTemplateEditor context={{userId, scope: {tenantId: 'control-admin', workspaceId: 'default-template'}}}
                               onUpdated={modelUpdated}/>
    </Modal>}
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
