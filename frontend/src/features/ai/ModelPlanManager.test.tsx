import React from 'react';
import {act, cleanup, fireEvent, render, screen, waitFor, within} from '@testing-library/react';
import {afterEach, beforeEach, expect, it, vi} from 'vitest';
import {AiApiError} from '@/services/arte-ai/request';
import * as api from '@/services/platform/modelPlan';
import * as links from '@/services/platform/connection';
import {managedPlan, planAudience, planCommand, planConnections, planTenantId} from '@root/tests/fixtures/modelPlan';
import {readOperation, saveOperation} from './storage';
import ModelPlanManager from './ModelPlanManager';

vi.mock('@umijs/max', () => ({request: vi.fn()}));
vi.mock('@/services/platform/modelPlan', async original => ({
  ...(await original<typeof import('@/services/platform/modelPlan')>()),
  getModelPlans: vi.fn(),
  listCatalogWorkspaces: vi.fn(),
  publishModelPlan: vi.fn(),
  setModelPlanAudience: vi.fn(),
  setModelPlanEnabled: vi.fn()
}));
vi.mock('@/services/platform/connection', async original => ({
  ...(await original<typeof import('@/services/platform/connection')>()),
  getConnections: vi.fn()
}));
let view: api.ModelPlanView;
let connections: links.ConnectionView;
const directory = (version: number, plans: api.ManagedModelPlan[]): api.ModelPlanView => ({
  version, initialized: true, plans, tenantId: planTenantId,
  audiences: plans.map(plan => ({planRef: plan.planRef, audience: planAudience}))
});
const context = (userId: string) => ({userId, scope: {tenantId: planTenantId, workspaceId: 'model-plans'}});
beforeEach(() => {
  vi.resetAllMocks();
  sessionStorage.clear();
  view = directory(1, []);
  connections = structuredClone(planConnections);
  vi.mocked(api.getModelPlans).mockImplementation(async () => structuredClone(view));
  vi.mocked(api.listCatalogWorkspaces).mockResolvedValue([]);
  vi.mocked(links.getConnections).mockImplementation(async () => structuredClone(connections));
  vi.mocked(api.setModelPlanEnabled).mockImplementation(async command => {
    view = {
      ...view, version: command.expectedVersion + 1, plans: view.plans.map(plan =>
        plan.planRef.id === command.planRef.id && plan.planRef.version === command.planRef.version
          ? {...plan, enabled: command.enabled} : plan)
    };
    connections.version = view.version;
  });
  vi.mocked(api.publishModelPlan).mockImplementation(async command => {
    view = directory(command.expectedVersion + 1, [structuredClone(managedPlan)]);
    connections.version = view.version;
  });
});
afterEach(cleanup);

it('updates a tenant plan audience with a tenant-scoped recovery request', async () => {
  const tenantId = 'arte-company';
  const audience = {allWorkspaces: true, workspaceIds: []};
  view = {...view, tenantId, plans: [managedPlan],
    audiences: [{planRef: managedPlan.planRef, audience}]};
  vi.mocked(api.listCatalogWorkspaces).mockResolvedValue([{id: 'research-space', name: '研发空间'}]);
  vi.mocked(api.setModelPlanAudience).mockResolvedValue();
  render(<ModelPlanManager userId="alice" tenantId={tenantId}/>);
  fireEvent.click(await screen.findByRole('button', {name: '适用空间'}));
  expect(screen.getByText('移出空间后，该空间基于此方案的已发布模型将停止接收新调用。')).toBeInTheDocument();
  fireEvent.click(screen.getByRole('button', {name: '保存适用空间'}));
  await waitFor(() => expect(api.setModelPlanAudience).toHaveBeenCalledWith(
    {expectedVersion: 1, planRef: managedPlan.planRef, audience}, expect.any(String), tenantId));
  expect(vi.mocked(api.getModelPlans)).toHaveBeenCalledWith(expect.objectContaining({signal: expect.any(AbortSignal)}), tenantId);
});

it('shows the tenant catalog by default and filters by a workspace selected within the plans tab', async () => {
  const tenantId = 'arte-company';
  const operationsPlan = {...managedPlan, remoteModel: 'operations-model', planRef: {...managedPlan.planRef, id: 'reviewed-operations'}};
  view = {...view, tenantId, plans: [managedPlan, operationsPlan], audiences: [
    {planRef: managedPlan.planRef, audience: {allWorkspaces: false, workspaceIds: ['research']}},
    {planRef: operationsPlan.planRef, audience: {allWorkspaces: false, workspaceIds: ['operations']}},
  ]};
  vi.mocked(api.listCatalogWorkspaces).mockResolvedValue([
    {id: 'research', name: '研发空间'}, {id: 'operations', name: '运营空间'},
  ]);
  render(<ModelPlanManager userId="alice" tenantId={tenantId}/>);
  await screen.findByText('适用空间 · 研发空间');
  expect(screen.getByText('适用空间 · 运营空间')).toBeInTheDocument();
  const filter = screen.getByRole('combobox', {name: '筛选适用空间'});
  fireEvent.mouseDown(filter);
  fireEvent.click(await screen.findByText('研发空间', {selector: '.ant-select-item-option-content'}));
  expect(screen.queryByText('适用空间 · 运营空间')).not.toBeInTheDocument();
  fireEvent.mouseDown(filter);
  fireEvent.click(await screen.findByText('运营空间', {selector: '.ant-select-item-option-content'}));
  expect(screen.queryByText('适用空间 · 研发空间')).not.toBeInTheDocument();
  expect(screen.getByText('适用空间 · 运营空间')).toBeInTheDocument();
  expect(api.getModelPlans).toHaveBeenCalledTimes(1);
});

async function fill() {
  await screen.findByText('尚无审核模型方案，可以从已有审核连接独立创建。');
  fireEvent.click(screen.getByRole('button', {name: '创建模型与费率新版本'}));
  fireEvent.mouseDown(screen.getByRole('combobox', {name: '方案适用范围'}));
  fireEvent.click(await screen.findByText('本租户全部符合条件的空间'));
  fireEvent.change(screen.getByRole('textbox', {name: '方案标识'}), {target: {value: planCommand.settings.id}});
  fireEvent.change(screen.getByRole('textbox', {name: '方案远端模型名'}), {target: {value: planCommand.settings.remoteModel}});
  fireEvent.mouseDown(screen.getByRole('combobox', {name: '精确审核连接'}));
  fireEvent.click(await screen.findByText('deepseek · reviewed@db-v1'));
  fireEvent.change(screen.getByRole('spinbutton', {name: '输入单价'}), {target: {value: planCommand.settings.inputPerMillion}});
  fireEvent.change(screen.getByRole('spinbutton', {name: '输出单价'}), {target: {value: planCommand.settings.outputPerMillion}});
}

async function create() {
  await fill();
  fireEvent.click(screen.getByRole('button', {name: '发布模型与费率版本'}));
}

it('publishes a new remote model and exact prices independently of existing models', async () => {
  render(<ModelPlanManager userId="alice" tenantId={planTenantId}/>);
  await create();
  await screen.findByText('模型与费率已发布到数据库，旧版本和预算保持原值。');
  expect(api.publishModelPlan).toHaveBeenCalledWith(planCommand, expect.any(String), planTenantId);
  expect(screen.getByText('new-remote-model · reviewed-new-model@v1')).toBeInTheDocument();
});
it('confirms only the affected versions and retries the original replacement if the response is uncertain', async () => {
  const enabledSibling = {...managedPlan, planRef: {...managedPlan.planRef, version: 'v2'}};
  const alreadyDisabled = {...managedPlan, enabled: false};
  const unrelated = {...managedPlan, planRef: {...managedPlan.planRef, id: 'reviewed-other'}};
  view = directory(3, [alreadyDisabled, enabledSibling, unrelated]);
  connections.version = view.version;
  vi.mocked(api.publishModelPlan).mockRejectedValueOnce(new TypeError('network'));
  render(<ModelPlanManager userId="alice" tenantId={planTenantId}/>);
  fireEvent.click(await screen.findByRole('button', {name: `参考此版本编辑方案 ${enabledSibling.planRef.id}@v2`}));
  const option = screen.getByRole('checkbox', {name: '发布后该方案仅保留新版本可用，停用其他版本'});
  expect(option).not.toBeChecked();
  fireEvent.click(option);
  const publish = screen.getByRole('button', {name: '发布模型与费率版本'});
  fireEvent.click(publish);
  const title = await screen.findByText('发布并停用同一方案的旧版本？');
  const dialog = title.closest<HTMLElement>('[role=dialog]');
  if (!dialog) throw new Error('Missing publish confirmation dialog');
  expect(within(dialog).getAllByRole('listitem').map(item => item.textContent)).toEqual([`${enabledSibling.planRef.id}@v2`]);
  fireEvent.click(within(dialog).getByRole('button', {name: /取\s*消/}));
  expect(api.publishModelPlan).not.toHaveBeenCalled();
  expect(option).toBeChecked();
  fireEvent.click(publish);
  fireEvent.click(await screen.findByRole('button', {name: '确认发布并停用'}));
  await screen.findByText(/请求结果暂时无法确认/);
  const original = vi.mocked(api.publishModelPlan).mock.calls[0];
  expect(original[0]).toMatchObject({
    expectedVersion: 3,
    retireOtherVersions: true,
    settings: {id: planCommand.settings.id}
  });
  cleanup();
  render(<ModelPlanManager userId="alice" tenantId={planTenantId}/>);
  await screen.findByText(/发布后仅保留新版本可采用 · 保留完整请求/);
  expect(api.publishModelPlan).toHaveBeenCalledTimes(1);
  fireEvent.click(screen.getByRole('button', {name: '重试确认原方案'}));
  await screen.findByText('模型与费率已发布，同一方案仅保留新版本可采用。');
  expect(vi.mocked(api.publishModelPlan).mock.calls[1]).toEqual(original);
});
it('refreshes published connections and the expected catalog version without discarding the plan draft', async () => {
  const page = render(<ModelPlanManager userId="alice" tenantId={planTenantId} connectionRevision={0}/>);
  await fill();
  const connectionRef = {type: 'connection', id: 'qwen', version: 'db-v2'} as const;
  const route = {...connections.routes[0], providerId: 'qwen'};
  view = {...view, version: 2};
  connections = {
    ...connections, version: 2, routes: [...connections.routes, route],
    connections: [...connections.connections, {
      ...connections.connections[0], reference: connectionRef, providerId: route.providerId,
      endpoint: 'https://dashscope.aliyuncs.com/compatible-mode/v1',
    }],
  };
  page.rerender(<ModelPlanManager userId="alice" tenantId={planTenantId} connectionRevision={1}/>);
  await screen.findByText(/目录版本 2/);
  expect(screen.getByRole('textbox', {name: '方案标识'})).toHaveValue(planCommand.settings.id);
  expect(screen.getByRole('textbox', {name: '方案远端模型名'})).toHaveValue(planCommand.settings.remoteModel);
  expect(screen.getByRole('spinbutton', {name: '输入单价'})).toHaveValue(planCommand.settings.inputPerMillion);
  expect(api.publishModelPlan).not.toHaveBeenCalled();
  fireEvent.mouseDown(screen.getByRole('combobox', {name: '精确审核连接'}));
  fireEvent.click(await screen.findByText('qwen · qwen@db-v2'));
  fireEvent.click(screen.getByRole('button', {name: '发布模型与费率版本'}));
  await waitFor(() => expect(api.publishModelPlan).toHaveBeenCalledWith({
    expectedVersion: 2, audience: planAudience, settings: {...planCommand.settings, connection: connectionRef},
  }, expect.any(String), planTenantId));
});
it('keeps a previously selected disabled version visible and blocks publishing until reselected', async () => {
  const page = render(<ModelPlanManager userId="alice" tenantId={planTenantId} connectionRevision={0}/>);
  await fill();
  view = {...view, version: 2};
  connections = {
    ...connections,
    version: 2,
    connections: connections.connections.map(connection => ({...connection, state: 'DISABLED' as const}))
  };
  page.rerender(<ModelPlanManager userId="alice" tenantId={planTenantId} connectionRevision={1}/>);
  await screen.findByText('连接 reviewed@db-v1 已停用，请重新选择或联系平台配置管理员。');
  expect(screen.getByText('deepseek · reviewed@db-v1（已停用或不可用）')).toBeInTheDocument();
  fireEvent.click(screen.getByRole('button', {name: '发布模型与费率版本'}));
  await waitFor(() => expect(api.publishModelPlan).not.toHaveBeenCalled());
  expect(screen.getByRole('textbox', {name: '方案远端模型名'})).toHaveValue(planCommand.settings.remoteModel);
});
it('restores and retries only the original command and key without automatic submission', async () => {
  vi.mocked(api.publishModelPlan).mockRejectedValueOnce(new TypeError('network'));
  render(<ModelPlanManager userId="alice" tenantId={planTenantId}/>);
  await create();
  await screen.findByRole('button', {name: '重试确认原方案'});
  const original = vi.mocked(api.publishModelPlan).mock.calls[0];
  cleanup();
  render(<ModelPlanManager userId="alice" tenantId={planTenantId}/>);
  fireEvent.click(await screen.findByRole('button', {name: '重试确认原方案'}));
  await screen.findByText('模型与费率已发布到数据库，旧版本和预算保持原值。');
  expect(vi.mocked(api.publishModelPlan).mock.calls[1]).toEqual(original);
});
it('requires an explicit fresh read after a version conflict and keeps all draft fields', async () => {
  vi.mocked(api.publishModelPlan).mockRejectedValueOnce(new AiApiError(409, {code: 'PLATFORM_VERSION_CONFLICT'}));
  render(<ModelPlanManager userId="alice" tenantId={planTenantId}/>);
  await create();
  await screen.findByText('目录已变化，草稿已保留。请重新读取并核对，再明确发布。');
  expect(screen.getByRole('button', {name: '发布模型与费率版本'})).toBeDisabled();
  view.version = 7;
  connections.version = 7;
  fireEvent.click(screen.getByRole('button', {name: '重新读取方案与连接'}));
  await screen.findByText(/目录版本 7/);
  expect(screen.getByRole('textbox', {name: '方案远端模型名'})).toHaveValue(planCommand.settings.remoteModel);
  fireEvent.click(screen.getByRole('button', {name: '发布模型与费率版本'}));
  await waitFor(() => expect(api.publishModelPlan).toHaveBeenCalledTimes(2));
  expect(vi.mocked(api.publishModelPlan).mock.calls[1][0]).toEqual({...planCommand, expectedVersion: 7});
});
it('blocks new writes before transport when recovery storage fails', async () => {
  render(<ModelPlanManager userId="alice" tenantId={planTenantId}/>);
  await fill();
  const storage = vi.spyOn(sessionStorage, 'setItem').mockImplementation(() => {
    throw new Error('unavailable');
  });
  try {
    fireEvent.click(screen.getByRole('button', {name: '发布模型与费率版本'}));
    await screen.findByText('恢复记录无法可靠保存或读取，已阻止新操作；请保留本页并检查浏览器存储。');
    expect(api.publishModelPlan).not.toHaveBeenCalled();
  } finally {
    storage.mockRestore();
  }
});
it('does not offer editing on permission denial or a mixed catalog snapshot', async () => {
  vi.mocked(api.getModelPlans).mockRejectedValueOnce(new AiApiError(403, {}));
  render(<ModelPlanManager userId="alice" tenantId={planTenantId}/>);
  await screen.findByText('当前账号没有此租户的 AI 目录管理权限。');
  expect(screen.queryByRole('button', {name: '发布模型与费率版本'})).not.toBeInTheDocument();
  cleanup();
  connections.version = 2;
  render(<ModelPlanManager userId="alice" tenantId={planTenantId}/>);
  await screen.findByText('目录已变化，草稿已保留。请重新读取并核对，再明确发布。');
  expect(screen.queryByRole('button', {name: '发布模型与费率版本'})).not.toBeInTheDocument();
});
it('does not allow publishing with an empty or disabled connection catalog', async () => {
  connections.connections[0].state = 'DISABLED';
  render(<ModelPlanManager userId="alice" tenantId={planTenantId}/>);
  await screen.findByText('请先在审核连接管理发布并启用一个受支持连接，然后重新读取。');
  fireEvent.click(screen.getByRole('button', {name: '创建模型与费率新版本'}));
  expect(screen.getByRole('button', {name: '发布模型与费率版本'})).toBeDisabled();
});
it('does not resubmit an acknowledged save when only the subsequent read fails', async () => {
  vi.mocked(api.getModelPlans).mockResolvedValueOnce(view).mockRejectedValueOnce(new TypeError('network'));
  render(<ModelPlanManager userId="alice" tenantId={planTenantId}/>);
  await create();
  await screen.findByText('模型与费率已确认发布，目录重读失败；请重新读取，不要重复发布。');
  expect(screen.queryByRole('button', {name: '重试确认原方案'})).not.toBeInTheDocument();
  expect(api.publishModelPlan).toHaveBeenCalledTimes(1);
});
it('isolates account recovery and blocks malformed records rather than dropping them', async () => {
  const original = {key: 'original', request: {scope: context('alice').scope, command: planCommand}};
  saveOperation(context('alice'), 'model-plan-configuration', '', original);
  expect(readOperation(context('bob'), 'model-plan-configuration', '').value).toBeNull();
  const key = sessionStorage.key(0);
  if (!key) throw new Error('Expected saved recovery operation');
  sessionStorage.setItem(key, '{broken');
  render(<ModelPlanManager userId="alice" tenantId={planTenantId}/>);
  await screen.findByText('恢复记录无法可靠保存或读取，已阻止新操作；请保留本页并检查浏览器存储。');
  expect(sessionStorage.getItem(key)).toBe('{broken');
  expect(api.publishModelPlan).not.toHaveBeenCalled();
});
it('ignores late read responses from an account that has been unmounted', async () => {
  let finish!: (value: api.ModelPlanView) => void;
  vi.mocked(api.getModelPlans).mockImplementationOnce(() => new Promise(resolve => {
    finish = resolve;
  }));
  const {rerender} = render(<ModelPlanManager userId="alice" tenantId={planTenantId}/>);
  rerender(<ModelPlanManager userId="bob" tenantId={planTenantId}/>);
  await screen.findByText('尚无审核模型方案，可以从已有审核连接独立创建。');
  await act(async () => finish(directory(99, [managedPlan])));
  expect(screen.queryByText(/目录版本 99/)).not.toBeInTheDocument();
});
it('keeps a restored operation as an unsafe draft after a definite version conflict', async () => {
  saveOperation(context('alice'), 'model-plan-configuration', '', {
    key: 'original',
    request: {scope: context('alice').scope, command: planCommand}
  });
  vi.mocked(api.publishModelPlan).mockRejectedValueOnce(new AiApiError(409, {code: 'PLATFORM_VERSION_CONFLICT'}));
  const unsafe = vi.fn();
  render(<ModelPlanManager userId="alice" tenantId={planTenantId} onUnsafeChange={unsafe}/>);
  await screen.findByRole('textbox', {name: '方案远端模型名'});
  fireEvent.click(screen.getByRole('button', {name: '重试确认原方案'}));
  await screen.findByText('目录已变化，草稿已保留。请重新读取并核对，再明确发布。');
  expect(screen.getByRole('textbox', {name: '方案远端模型名'})).toHaveValue(planCommand.settings.remoteModel);
  expect(screen.getByRole('button', {name: '发布模型与费率版本'})).toBeDisabled();
  expect(unsafe).toHaveBeenLastCalledWith(true);
});
it('edits a historical plan into a fresh revision without modifying its connection or other prices', async () => {
  view = directory(2, [managedPlan]);
  connections.version = 2;
  render(<ModelPlanManager userId="alice" tenantId={planTenantId}/>);
  fireEvent.click(await screen.findByRole('button', {name: /参考此版本编辑方案/}));
  fireEvent.change(screen.getByRole('spinbutton', {name: '输入单价'}), {target: {value: '3.2'}});
  expect(screen.getByRole('button', {name: '停用 reviewed-new-model@v1'})).toBeDisabled();
  fireEvent.click(screen.getByRole('button', {name: '发布模型与费率版本'}));
  await waitFor(() => expect(api.publishModelPlan).toHaveBeenCalled());
  expect(api.publishModelPlan).toHaveBeenCalledWith({
    expectedVersion: 2,
    audience: planAudience, settings: {...planCommand.settings, inputPerMillion: '3.2'}
  }, expect.any(String), planTenantId);
});

it('停用一个精确版本，眼睛按钮显示隐藏版本并支持恢复采用', async () => {
  const v2 = {...managedPlan, planRef: {...managedPlan.planRef, version: 'v2'}, catalogRevision: 3};
  view = directory(3, [managedPlan, v2]);
  connections.version = view.version;
  const changed = vi.fn();
  render(<ModelPlanManager userId="alice" tenantId={planTenantId} onCatalogChanged={changed}/>);
  const toggle = await screen.findByRole('button', {name: '停用 reviewed-new-model@v1'});
  expect(toggle).toHaveTextContent('可采用');
  expect(toggle).toHaveAttribute('aria-pressed', 'true');
  fireEvent.click(toggle);
  expect(screen.getByRole('button', {name: '参考此版本编辑方案 reviewed-new-model@v1'})).toHaveAttribute('aria-pressed', 'false');
  expect(api.setModelPlanEnabled).not.toHaveBeenCalled();
  fireEvent.click(await screen.findByRole('button', {name: '确认停用'}));
  await screen.findByText('方案版本已停止新采用。');
  expect(api.setModelPlanEnabled).toHaveBeenCalledWith({
    expectedVersion: 3, planRef: managedPlan.planRef, enabled: false
  }, expect.any(String), planTenantId);
  expect(screen.queryByText('new-remote-model · reviewed-new-model@v1')).not.toBeInTheDocument();
  expect(screen.getByText('new-remote-model · reviewed-new-model@v2')).toBeInTheDocument();

  fireEvent.click(screen.getByRole('button', {name: '显示已停用版本'}));
  expect(screen.getByRole('button', {name: '隐藏已停用版本'})).toHaveAttribute('aria-pressed', 'true');
  expect(screen.getByText('已停用', {exact: true})).toBeInTheDocument();
  const restore = screen.getByRole('button', {name: '恢复采用 reviewed-new-model@v1'});
  expect(restore).toHaveTextContent('已停用');
  expect(restore).toHaveAttribute('aria-pressed', 'false');
  fireEvent.click(restore);
  expect(api.setModelPlanEnabled).toHaveBeenCalledTimes(1);
  fireEvent.click(await screen.findByRole('button', {name: '确认恢复'}));
  await screen.findByText('方案版本已恢复采用。');
  expect(api.setModelPlanEnabled).toHaveBeenLastCalledWith({
    expectedVersion: 4, planRef: managedPlan.planRef, enabled: true
  }, expect.any(String), planTenantId);
  fireEvent.click(screen.getByRole('button', {name: '隐藏已停用版本'}));
  expect(screen.getByText('new-remote-model · reviewed-new-model@v1')).toBeInTheDocument();
  expect(changed).toHaveBeenCalledTimes(2);
});

it('刷新后只用原方案状态请求和原操作键确认结果', async () => {
  const original = {
    key: 'retry-state', request: {
      scope: context('alice').scope, command: {
        expectedVersion: 2, planRef: managedPlan.planRef, enabled: false
      }
    }
  };
  saveOperation(context('alice'), 'model-plan-configuration', '', original);
  view = directory(2, [managedPlan]);
  connections.version = view.version;
  render(<ModelPlanManager userId="alice" tenantId={planTenantId}/>);
  await screen.findByText(/reviewed-new-model@v1 · 停止新采用 · 保留完整请求/);
  expect(api.setModelPlanEnabled).not.toHaveBeenCalled();
  fireEvent.click(screen.getByRole('button', {name: '重试确认原方案'}));
  await screen.findByText('方案版本已停止新采用。');
  expect(api.setModelPlanEnabled).toHaveBeenCalledWith(original.request.command, original.key, planTenantId);
  expect(api.publishModelPlan).not.toHaveBeenCalled();
});
