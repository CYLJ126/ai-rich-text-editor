import React from 'react';
import {act, cleanup, fireEvent, render, screen, waitFor} from '@testing-library/react';
import {afterEach, beforeEach, expect, it, vi} from 'vitest';
import {history} from '@umijs/max';
import ModelsPage from './index';
import ConnectionsPage from '@/pages/AI/Connections';
import ModelPlansPage from '@/pages/AI/ModelPlans';
import ModelSharingPage from '@/pages/AI/ModelSharing';
import * as coordination from '@/features/workspace/useWorkspace';
import * as api from '@/services/platform/workspace';
import {AiApiError} from '@/services/arte-ai/request';
import {getConfigurationCapabilities, listWorkspaceModelOptions, type ModelSelection} from '@/services/platform/ai';
import {getEgressPolicy, updateEgressPolicy, getWaitingDownloads, updateDownloadEgressPolicy} from '@/services/platform/modelEgress';
import {browseAccessibleTenants, getTenant, type TenantDetail} from '@/services/platform/tenant';
import {aiLocation, parseAiIntent} from '@/features/ai/aiNavigation';
import {workspaceStorageKey, writeValue} from '@/features/ai/storage';

vi.mock('@umijs/max', () => ({
  history: {
    push: vi.fn(), replace: vi.fn(), block: vi.fn(() => () => {
    })
  },
  useModel: () => ({initialState: {currentUser: user}}),
}));
vi.mock('@/features/workspace/useWorkspace', () => ({
  useWorkspaceManagement: () => directory,
  useCurrentWorkspace: () => directory.current,
  registerWorkspaceGuard: vi.fn(() => () => {
  }),
}));
vi.mock('@/services/platform/workspace', async original => ({
  ...await original<typeof import('@/services/platform/workspace')>(),
  getWorkspace: vi.fn(), browseAccessibleWorkspaces: vi.fn(), browseTenantWorkspaces: vi.fn(),
}));
vi.mock('@/services/platform/ai', async original => ({
  ...await original<typeof import('@/services/platform/ai')>(),
  getConfigurationCapabilities: vi.fn(),
  listWorkspaceModelOptions: vi.fn(),
}));
vi.mock('@/services/platform/modelEgress', async original => ({
  ...await original<typeof import('@/services/platform/modelEgress')>(),
  getEgressPolicy: vi.fn(),
  getDownloadEgressPolicy: vi.fn(async () => ({version: 2, origins: []})),
  updateDownloadEgressPolicy: vi.fn(),
  getWaitingDownloads: vi.fn(async () => []),
  getEgressHistory: vi.fn(async () => []),
  updateEgressPolicy: vi.fn(),
}));
vi.mock('@/services/platform/tenant', () => ({
  browseAccessibleTenants: vi.fn(), getTenant: vi.fn(),
}));
vi.mock('@/features/ai/ModelManager', async original => ({
  ...await original<typeof import('@/features/ai/ModelManager')>(),
  default: ({context, executionScope, initialModel, onConfigureWorkspace, onUnsafeChange, workspacePicker, onOpenPlans,
    renderCreationWorkspacePicker, initiallyCreating}: EditorProps) =>
    <>{workspacePicker}<Editor name="模型草稿" onUnsafeChange={onUnsafeChange}/>
      {renderCreationWorkspacePicker?.({id: 'draft-workspace', disabled: false})}
      {initiallyCreating && <span>新建草稿空间：{context?.scope.workspaceId}</span>}
      <span>管理：{context?.scope.workspaceId}</span>
      {executionScope && <span>使用：{executionScope.workspaceId}</span>}
      {initialModel && <span>定位：{initialModel.binding.version}</span>}
      {onOpenPlans && <button type="button" onClick={onOpenPlans}>前往模型方案与费率</button>}
      {onConfigureWorkspace &&
        <button type="button" onClick={() => onConfigureWorkspace(exact)}>选择执行空间</button>}</>,
}));
vi.mock('@/features/ai/ConnectionManager', () => ({
  default: ({tenantId, onUnsafeChange, toolbarStart}: EditorProps) =>
    <>{toolbarStart}<span>连接租户：{tenantId}</span><Editor key={tenantId} name="连接草稿" onUnsafeChange={onUnsafeChange}/></>,
}));
vi.mock('@/features/ai/ModelPlanManager', () => ({
  default: ({tenantId, onUnsafeChange, toolbarStart}: EditorProps) =>
    <>{toolbarStart}<span>方案租户：{tenantId}</span>
      <Editor key={tenantId} name="费率草稿" onUnsafeChange={onUnsafeChange}/></>,
}));

type EditorProps = {
  executionScope?: api.WorkspaceScope; context?: { scope: api.WorkspaceScope }; initialModel?: ModelSelection;
  tenantId?: string; onConfigureWorkspace?: (model: ModelSelection) => void;
  onUnsafeChange?: (value: boolean) => void;
  workspacePicker?: React.ReactNode; toolbarStart?: React.ReactNode; onOpenPlans?: () => void;
  renderCreationWorkspacePicker?: (props: {id: string; disabled: boolean}) => React.ReactNode;
  initiallyCreating?: boolean;
};

function Editor({name, onUnsafeChange}: { name: string; onUnsafeChange?: (value: boolean) => void }) {
  const [value, setValue] = React.useState('');
  React.useEffect(() => {
    onUnsafeChange?.(!!value);
  }, [value, onUnsafeChange]);
  return <input aria-label={name} value={value} onChange={event => setValue(event.target.value)}/>;
}

const exact = {resourceId: 'model', binding: {type: 'binding', id: 'binding', version: 'v1'}};
const spaces: api.WorkspaceView[] = ['A', 'B', 'C'].map(id => ({
  scope: {tenantId: 'tenant', workspaceId: id}, name: `空间 ${id}`, state: 0, currentRole: 0, version: 0,
}));
const [a, b, c] = spaces;
const otherSpace: api.WorkspaceView = {...a, scope: {tenantId: 'other', workspaceId: 'D'}, name: '空间 D'};
const org: TenantDetail = {
  id: 'tenant', name: '公司一', type: 1, state: 0, currentRole: 0, version: 0, isPersonal: false,
  viewLevel: 'GOVERNANCE', actions: ['tenant:read', 'tenant:policy:write', 'tenant:ai-catalog:manage'],
};
const otherOrg: TenantDetail = {...org, id: 'other', name: '公司二'};
const preference = {defaultScope: a.scope, startupScope: c.scope, lastScope: b.scope, favorites: [], version: 0};
const platformCapabilities = {
  available: true, manageConnections: false, managePlans: false, manageDefaultTemplate: false,
  manageEgress: false, viewEgress: false,
};
let user: { id: string; menus?: string[] } | null;
let directory: Pick<ReturnType<typeof coordination.useWorkspaceDirectory>, 'current' | 'records' | 'loading' | 'exhausted'
  | 'cursorExpired' | 'nextCursor' | 'error' | 'select' | 'load' | 'loadMore' | 'loaded' | 'preference'>;
beforeEach(() => {
  vi.resetAllMocks();
  sessionStorage.clear();
  localStorage.clear();
  window.history.replaceState(null, '', '/Environment/Models');
  user = {id: 'operator', menus: ['EnvironmentWorkspaces']};
  directory = {
    current: a, records: [...spaces, otherSpace].map(space => ({...space, defaultWorkspace: false})),
    loading: false, exhausted: true, cursorExpired: false, nextCursor: null, error: null,
    loaded: true, preference: null,
    select: vi.fn(), load: vi.fn(), loadMore: vi.fn()
  };
  vi.mocked(browseAccessibleTenants).mockResolvedValue({body: {data: {
    records: [org, otherOrg], nextCursor: null, exhausted: true,
  }}} as never);
  vi.mocked(getTenant).mockImplementation(async id => ({body: {data: id === 'other' ? otherOrg : org}}) as never);
  vi.mocked(api.getWorkspace).mockImplementation(async scope =>
    ({body: {data: [...spaces, otherSpace].find(space => space.scope.workspaceId === scope.workspaceId
      && space.scope.tenantId === scope.tenantId)}}) as never);
  vi.mocked(api.browseAccessibleWorkspaces).mockImplementation(async () => ({body: {data: {
    records: [...spaces, otherSpace].map(space => ({...space, defaultWorkspace: false})),
    nextCursor: null, exhausted: true,
  }}}) as never);
  vi.mocked(api.browseTenantWorkspaces).mockImplementation(async id => ({body: {data: {
    records: (id === 'other' ? [otherSpace] : [c]).map(space => ({...space, defaultWorkspace: false})),
    nextCursor: null, exhausted: true,
  }}}) as never);
  vi.mocked(listWorkspaceModelOptions).mockResolvedValue({body: {data: {items: [exact], nextCursor: null}}} as never);
  vi.mocked(getConfigurationCapabilities).mockResolvedValue(platformCapabilities);
  vi.mocked(coordination.registerWorkspaceGuard).mockImplementation(() => () => {
  });
});
afterEach(cleanup);
const tab = async (name: string) => fireEvent.click(await screen.findByRole('tab', {name}));

async function choose(label: string, option: string) {
  fireEvent.mouseDown(screen.getByRole('combobox', {name: label}));
  fireEvent.click(await screen.findByText(option, {selector: '.ant-select-item-option-content'}));
}

it('keeps the three tab scopes independent and retains hidden drafts', async () => {
  render(<ModelsPage/>);
  expect(screen.queryByLabelText('模型草稿')).not.toBeInTheDocument();
  const addModel = screen.getByRole('button', {name: '添加模型'});
  fireEvent.click(addModel);
  expect(await screen.findByText('请先选择管理空间。')).toBeInTheDocument();
  expect(screen.getByRole('searchbox', {name: '搜索模型名称'})).toBeDisabled();
  expect(api.getWorkspace).not.toHaveBeenCalled();
  await choose('选择管理空间', '空间 B');
  await screen.findByText('管理：B');
  await tab('供应商连接');
  expect(screen.getAllByRole('tab').map(item => item.textContent)).toEqual(['模型管理', '供应商连接', '模型方案与费率']);
  await screen.findByText('连接租户：tenant');
  expect(screen.queryByRole('combobox', {name: '选择管理空间'})).not.toBeInTheDocument();
  await choose('选择租户', '公司二');
  await screen.findByText('连接租户：other');
  fireEvent.change(screen.getByLabelText('连接草稿'), {target: {value: '连接未保存'}});
  await tab('模型管理');
  expect(screen.queryByRole('combobox', {name: '选择租户'})).not.toBeInTheDocument();
  await choose('选择管理空间', '空间 C');
  await waitFor(() => expect(api.getWorkspace).toHaveBeenCalledWith(c.scope, {signal: expect.any(AbortSignal)}));
  expect(screen.queryByText('处理当前配置后继续')).not.toBeInTheDocument();
  await tab('供应商连接');
  expect(screen.getByText('连接租户：other')).toBeVisible();
  expect(screen.getByLabelText('连接草稿')).toHaveValue('连接未保存');
  await tab('模型方案与费率');
  expect(await screen.findByText('方案租户：tenant')).toBeVisible();
  await tab('模型管理');
  expect(screen.getByText('管理：C')).toBeInTheDocument();
  expect(directory.select).not.toHaveBeenCalled();
});

it('continues creating in the verified workspace selected from the draft', async () => {
  directory.preference = preference;
  render(<ModelsPage/>);
  await screen.findByText('管理：C');
  await choose('选择模型所属空间', '空间 D');
  expect(await screen.findByText('新建草稿空间：D')).toBeVisible();
  expect(api.getWorkspace).toHaveBeenCalledWith(otherSpace.scope, {signal: expect.any(AbortSignal)});
  expect(screen.getByText('管理：D')).toBeVisible();
  expect(directory.select).not.toHaveBeenCalled();
});

it('groups same-named spaces by tenant without using the workspace management list filter', async () => {
  directory.records = [];
  vi.mocked(api.browseAccessibleWorkspaces).mockResolvedValue({body: {data: {
    records: [{...a, defaultWorkspace: false}, {...otherSpace, name: a.name, defaultWorkspace: false}],
    nextCursor: null, exhausted: true,
  }}} as never);
  render(<ModelsPage/>);
  fireEvent.mouseDown(screen.getByRole('combobox', {name: '选择管理空间'}));
  expect(await screen.findByText('公司一', {selector: '.ant-select-item-group'})).toBeInTheDocument();
  expect(screen.getByText('公司二', {selector: '.ant-select-item-group'})).toBeInTheDocument();
  const duplicateOptions = screen.getAllByText(a.name, {selector: '.ant-select-item-option-content'});
  expect(duplicateOptions).toHaveLength(2);
  fireEvent.click(duplicateOptions[1]);
  expect(await screen.findByText('管理：D')).toBeVisible();
  expect(api.getWorkspace).toHaveBeenCalledWith(otherSpace.scope, {signal: expect.any(AbortSignal)});
});

it('withholds the next tenant editor while authorizing it without clearing the model workspace', async () => {
  directory.preference = preference;
  let finish!: (result: Awaited<ReturnType<typeof getTenant>>) => void;
  const pendingTenant = new Promise<Awaited<ReturnType<typeof getTenant>>>(resolve => {finish = resolve;});
  vi.mocked(getTenant).mockImplementation(async id => id === 'tenant' ? ({body: {data: org}}) as never
    : pendingTenant);
  render(<ModelsPage/>);
  await tab('供应商连接');
  await screen.findByText('连接租户：tenant');
  await choose('选择租户', '公司二');
  expect(screen.queryByText('连接租户：tenant')).not.toBeInTheDocument();
  expect(screen.getByText('正在核验租户目录权限。')).toBeVisible();
  await tab('模型管理');
  expect(await screen.findByText('管理：C')).toBeVisible();
  await act(async () => finish({body: {data: otherOrg}} as never));
  await tab('供应商连接');
  await screen.findByText('连接租户：other');
  await tab('模型管理');
  await choose('选择管理空间', '空间 D');
  expect(await screen.findByText('管理：D')).toBeVisible();
  await tab('模型方案与费率');
  expect(await screen.findByText('方案租户：other')).toBeVisible();
  expect(api.browseTenantWorkspaces).not.toHaveBeenCalled();
  expect(directory.current).toBe(a);
});

it('opens the model draft tenant from the plans shortcut but restores the last catalog on ordinary tab clicks', async () => {
  directory.preference = preference;
  render(<ModelsPage/>);
  await tab('模型方案与费率');
  await screen.findByText('方案租户：tenant');
  await choose('选择租户', '公司二');
  await screen.findByText('方案租户：other');
  await tab('模型管理');
  await tab('模型方案与费率');
  expect(screen.getByText('方案租户：other')).toBeVisible();
  await tab('模型管理');
  fireEvent.click(await screen.findByRole('button', {name: '前往模型方案与费率'}));
  expect(await screen.findByText('方案租户：tenant')).toBeVisible();
});

it('restores each catalog tenant independently after reopening', async () => {
  const page = render(<ModelsPage/>);
  await tab('供应商连接');
  await screen.findByText('连接租户：tenant');
  await choose('选择租户', '公司二');
  await screen.findByText('连接租户：other');
  await tab('模型方案与费率');
  await screen.findByText('方案租户：tenant');
  page.unmount();
  render(<ModelsPage/>);
  await tab('供应商连接');
  expect(await screen.findByText('连接租户：other')).toBeVisible();
  await tab('模型方案与费率');
  expect(await screen.findByText('方案租户：tenant')).toBeVisible();
});

it('guards a tenant switch while its connection editor has an unsaved draft', async () => {
  directory.preference = preference;
  render(<ModelsPage/>);
  await tab('供应商连接');
  await screen.findByText('连接租户：tenant');
  fireEvent.change(screen.getByLabelText('连接草稿'), {target: {value: '连接未保存'}});
  await choose('选择租户', '公司二');
  expect(screen.getByText('处理当前配置后继续')).toBeInTheDocument();
  expect(screen.getByText('连接租户：tenant')).toBeInTheDocument();
  expect(getTenant).not.toHaveBeenCalledWith('other', expect.anything());
});

it('does not mount tenant editors when the tenant permission is denied or unavailable', async () => {
  directory.preference = preference;
  vi.mocked(getTenant).mockResolvedValue({body: {data: {...org, actions: ['tenant:read', 'tenant:policy:write']}}} as never);
  const first = render(<ConnectionsPage/>);
  await screen.findByText('当前账号没有此租户的 AI 目录管理权限。');
  expect(screen.getByRole('combobox', {name: '选择租户'})).toBeVisible();
  expect(screen.queryByLabelText('连接草稿')).not.toBeInTheDocument();
  first.unmount();
  vi.mocked(getTenant).mockRejectedValue(new Error('offline'));
  render(<ModelPlansPage/>);
  await screen.findByRole('button', {name: '重新核验租户权限'});
  expect(screen.queryByLabelText('费率草稿')).not.toBeInTheDocument();
});

it('revalidates and prefers the last management space over the startup preference after reopening', async () => {
  const page = render(<ModelsPage/>);
  await choose('选择管理空间', '空间 B');
  await screen.findByText('管理：B');
  page.unmount();
  sessionStorage.clear();
  directory.preference = preference;
  vi.mocked(api.getWorkspace).mockClear();

  render(<ModelsPage/>);
  await screen.findByText('管理：B');
  expect(api.getWorkspace).toHaveBeenCalledWith(b.scope, {signal: expect.any(AbortSignal)});
  expect(api.getWorkspace).toHaveBeenCalledTimes(1);
  expect(directory.select).not.toHaveBeenCalled();
});

it.each([[c.scope, c], [null, a]] as const)('uses startup space or personal default %j only after preferences load', async (startupScope, expected) => {
  directory.loaded = false;
  directory.loading = true;
  const page = render(<ModelsPage/>);
  expect(screen.getByText('正在读取管理空间偏好…')).toBeInTheDocument();
  expect(api.getWorkspace).not.toHaveBeenCalled();
  directory = {...directory, loaded: true, loading: false, preference: {...preference, startupScope}};
  page.rerender(<ModelsPage/>);
  await screen.findByText(`管理：${expected.scope.workspaceId}`);
  expect(api.getWorkspace).toHaveBeenCalledExactlyOnceWith(expected.scope, {signal: expect.any(AbortSignal)});
  expect(directory.select).not.toHaveBeenCalled();
});

it('skips inaccessible remembered and startup spaces and verifies the personal default', async () => {
  const key = workspaceStorageKey('operator', 'model-management-scope');
  writeValue(key, b.scope);
  directory.preference = preference;
  vi.mocked(api.getWorkspace).mockRejectedValueOnce(new AiApiError(403, {}))
    .mockRejectedValueOnce(new AiApiError(404, {}));
  render(<ModelsPage/>);
  await screen.findByText('管理：A');
  expect(vi.mocked(api.getWorkspace).mock.calls.map(([scope]) => scope)).toEqual([b.scope, c.scope, a.scope]);
  expect(directory.select).not.toHaveBeenCalled();
});

it('keeps a manual space selection made while the preferences are loading', async () => {
  directory = {...directory, loaded: false, loading: true};
  const page = render(<ModelsPage/>);
  await choose('选择管理空间', '空间 B');
  await screen.findByText('管理：B');
  directory = {...directory, loaded: true, loading: false, preference};
  page.rerender(<ModelsPage/>);
  expect(screen.getByText('管理：B')).toBeVisible();
  expect(api.getWorkspace).toHaveBeenCalledExactlyOnceWith(b.scope, {signal: expect.any(AbortSignal)});
});

it('hides the egress tab and does not read the whitelist without platform permission', async () => {
  window.history.replaceState(null, '', '/Environment/Models?tab=egress');
  render(<ModelsPage/>);
  await screen.findByText('当前账号没有平台出口策略权限。');
  expect(screen.queryByRole('tab', {name: '平台出口策略'})).not.toBeInTheDocument();
  expect(getEgressPolicy).not.toHaveBeenCalled();
});

it('opens the whitelist as a read-only tab without a selected management workspace', async () => {
  window.history.replaceState(null, '', '/Environment/Models?tab=egress');
  vi.mocked(getConfigurationCapabilities).mockResolvedValue({...platformCapabilities, viewEgress: true});
  vi.mocked(getEgressPolicy).mockResolvedValue({version: 3, origins: ['https://fixture.example']});
  render(<ModelsPage/>);
  expect(await screen.findByText('版本 3')).toBeVisible();
  expect(screen.getByRole('tab', {name: '平台出口策略', selected: true})).toBeVisible();
  expect(screen.getByText('https://fixture.example')).toBeVisible();
  expect(screen.getByText('结果下载白名单')).toBeVisible();
  expect(screen.queryByRole('button', {name: /添加.*地址/})).not.toBeInTheDocument();
  expect(screen.queryByRole('button', {name: '移除'})).not.toBeInTheDocument();
  expect(api.getWorkspace).not.toHaveBeenCalled();
  expect(history.replace).not.toHaveBeenCalled();
});

it('saves one API origin with the current API revision', async () => {
  directory.preference = preference;
  vi.mocked(getConfigurationCapabilities).mockResolvedValue({...platformCapabilities, manageEgress: true});
  const origins = ['https://fixture.example'];
  vi.mocked(getEgressPolicy).mockResolvedValueOnce({version: 0, origins: []}).mockResolvedValue({version: 1, origins});
  vi.mocked(updateEgressPolicy).mockResolvedValue({version: 1, origins});
  render(<ModelsPage/>);
  await screen.findByRole('tab', {name: '模型方案与费率'});
  expect(screen.getAllByRole('tab').map(item => item.textContent))
    .toEqual(['模型管理', '供应商连接', '模型方案与费率', '平台出口策略']);
  await tab('平台出口策略');
  const add = await screen.findByRole('button', {name: '添加模型 API 地址'});
  await waitFor(() => expect(add).toBeEnabled());
  fireEvent.click(add);
  const editor = await screen.findByRole('textbox', {name: 'HTTPS 地址'});
  fireEvent.change(editor, {target: {value: origins[0]}});
  fireEvent.click(await screen.findByRole('button', {name: '确认添加'}));
  expect(await screen.findByText('模型 API 白名单版本 1 已保存。')).toBeInTheDocument();
  expect(updateEgressPolicy).toHaveBeenCalledWith({expectedVersion: 0, origins}, expect.any(String));
});

it('reviews a blocked download and retries the same uncertain operation without changing the API policy', async () => {
  window.history.replaceState(null, '', '/Environment/Models?tab=egress');
  vi.mocked(getConfigurationCapabilities).mockResolvedValue({...platformCapabilities, manageEgress: true});
  vi.mocked(getEgressPolicy).mockResolvedValue({version: 3, origins: []});
  const origin = 'https://dashscope-a717.oss-accelerate.aliyuncs.com';
  vi.mocked(getWaitingDownloads).mockResolvedValueOnce([{origin, tasks: 2, earliestDeadline: Date.now() + 60000}]);
  vi.mocked(updateDownloadEgressPolicy).mockRejectedValueOnce(new Error('lost')).mockResolvedValue({version: 3, origins: [origin]});
  render(<ModelsPage/>);
  fireEvent.click(await screen.findByRole('button', {name: '审核并加入'}));
  expect(await screen.findByText(/仅重试下载和保存/)).toBeInTheDocument();
  fireEvent.click(screen.getByRole('button', {name: '确认加入'}));
  fireEvent.click(await screen.findByRole('button', {name: '重试确认原操作'}));
  await waitFor(() => expect(updateDownloadEgressPolicy).toHaveBeenCalledTimes(2));
  const calls = vi.mocked(updateDownloadEgressPolicy).mock.calls;
  expect(calls[0][0]).toEqual({expectedVersion: 2, origins: [origin]});
  expect(calls[1]).toEqual(calls[0]);
  expect(updateEgressPolicy).not.toHaveBeenCalled();
  expect(await screen.findByText('结果下载白名单版本 3 已保存。')).toBeVisible();
});

it('keeps the default template action available with its own permission', async () => {
  vi.mocked(getConfigurationCapabilities).mockResolvedValue({...platformCapabilities, manageDefaultTemplate: true});
  render(<ModelsPage/>);
  expect(await screen.findByRole('button', {name: '平台默认 AI 模板'})).toBeVisible();
  expect(screen.queryByRole('tab', {name: '平台出口策略'})).not.toBeInTheDocument();
});

it('guards leaving a dirty model when returning to the original chat', async () => {
  window.history.replaceState(null, '', aiLocation('models', 'operator', {
    scope: b.scope,
    chat: a.scope,
    returnTo: 'chat'
  }));
  render(<ModelsPage/>);
  fireEvent.change(await screen.findByLabelText('模型草稿'), {target: {value: '未保存'}});
  fireEvent.click(screen.getByRole('button', {name: '返回聊天'}));
  expect(screen.getByText('处理当前配置后继续')).toBeInTheDocument();
  expect(history.push).not.toHaveBeenCalled();
  expect(api.getWorkspace).not.toHaveBeenCalledWith(a.scope, expect.anything());
});

it('opens the confirmed execution space AI tab with the exact model version', async () => {
  window.history.replaceState(null, '', aiLocation('models', 'operator', {
    scope: b.scope,
    chat: a.scope,
    returnTo: 'chat'
  }));
  render(<ModelsPage/>);
  fireEvent.click(await screen.findByRole('button', {name: '选择执行空间'}));
  expect(history.push).not.toHaveBeenCalled();
  await choose('配置目标空间', '空间 C · C');
  expect(history.push).not.toHaveBeenCalled();
  fireEvent.click(screen.getByRole('button', {name: '打开空间配置'}));
  expect(history.push).toHaveBeenCalledOnce();
  const path = vi.mocked(history.push).mock.calls[0][0] as string;
  expect(path).toContain('/Environment/Workspaces?');
  const search = path.split('?')[1];
  expect(new URLSearchParams(search).get('tab')).toBe('ai');
  expect(parseAiIntent(search, 'operator')).toMatchObject({
    scope: c.scope, execution: c.scope, management: b.scope, chat: a.scope, model: exact, returnTo: 'models',
  });
  expect(api.browseTenantWorkspaces).toHaveBeenCalledWith('tenant', null, '', expect.anything());
  expect(directory.current).toBe(a);
  expect(directory.select).not.toHaveBeenCalled();
  expect(screen.queryByRole('dialog', {name: '选择执行空间'})).not.toBeInTheDocument();
});

it('prefills an accessible execution space outside the first page without opening it until confirmed', async () => {
  directory.preference = preference;
  window.history.replaceState(null, '', aiLocation('models', 'operator', {scope: b.scope}));
  vi.mocked(api.browseTenantWorkspaces).mockResolvedValue({body: {data: {
    records: [{...b, defaultWorkspace: false}], nextCursor: 'page-2', exhausted: false,
  }}} as never);
  render(<ModelsPage/>);
  fireEvent.click(await screen.findByRole('button', {name: '选择执行空间'}));
  expect(await screen.findByTitle('空间 C · C')).toBeInTheDocument();
  expect(history.push).not.toHaveBeenCalled();
  expect(api.getWorkspace).toHaveBeenCalledWith(c.scope, {signal: expect.any(AbortSignal)});
  const confirm = await screen.findByRole('button', {name: '打开空间配置'});
  await waitFor(() => expect(confirm).toBeEnabled());
  fireEvent.click(confirm);
  expect(history.push).toHaveBeenCalledWith(expect.stringContaining('execution-workspaceId=C'));
});

it('rechecks execution and restores the exact model on return, leaving the original chat separate', async () => {
  window.history.replaceState(null, '', aiLocation('models', 'operator', {
    scope: b.scope, execution: c.scope, chat: a.scope, model: exact, returnTo: 'chat',
  }));
  render(<ModelsPage/>);
  await screen.findByText('管理：B');
  expect(screen.getByText('使用：C')).toBeInTheDocument();
  expect(screen.getByText('定位：v1')).toBeInTheDocument();
  expect(listWorkspaceModelOptions).toHaveBeenCalledWith(c.scope, undefined, expect.anything());
  fireEvent.click(screen.getByRole('button', {name: '返回聊天'}));
  await waitFor(() => expect(history.push).toHaveBeenCalledWith('/AI/Chat'));
  expect(api.getWorkspace).toHaveBeenCalledWith(a.scope, expect.anything());
  expect(directory.select).not.toHaveBeenCalled();
});

it('fails an obsolete execution version and does not restore a changed original chat', async () => {
  directory.current = c;
  directory.preference = preference;
  writeValue(workspaceStorageKey('operator', 'model-management-scope'), a.scope, true);
  vi.mocked(listWorkspaceModelOptions).mockResolvedValue({body: {data: {items: [], nextCursor: null}}} as never);
  window.history.replaceState(null, '', aiLocation('models', 'operator', {
    scope: b.scope,
    execution: c.scope,
    chat: a.scope,
    model: exact
  }));
  render(<ModelsPage/>);
  await screen.findByText(/指定模型版本不可读或已失效/);
  expect(screen.queryByLabelText('模型草稿')).not.toBeInTheDocument();
  expect(screen.getByRole('button', {name: '返回聊天'})).toBeDisabled();
  expect(api.getWorkspace).toHaveBeenCalledExactlyOnceWith(b.scope, {signal: expect.any(AbortSignal)});
  expect(directory.select).not.toHaveBeenCalled();
});

it('redirects the old workspace-ai deep link preserving full target', () => {
  window.history.replaceState(null, '', '/Environment/Models?tab=workspace-ai&tenantId=tenant&workspaceId=B');
  render(<ModelsPage/>);
  expect(history.replace).toHaveBeenCalledWith(expect.stringContaining('Workspaces?account=operator&tab=ai&tenantId=tenant&workspaceId=B'));
});

it.each([[ConnectionsPage, '供应商连接'], [ModelPlansPage, '模型方案与费率'], [ModelSharingPage, '模型管理']] as const)(
  'maps compatibility routes to the unified tab', async (Page, name) => {
    directory.preference = preference;
    render(<Page/>);
    expect(await screen.findByRole('tab', {name})).toHaveAttribute('aria-selected', 'true');
  });

it('ignores a late authorized response after logout', async () => {
  let finish!: (value: Awaited<ReturnType<typeof api.getWorkspace>>) => void;
  window.history.replaceState(null, '', aiLocation('models', 'operator', {scope: b.scope}));
  vi.mocked(api.getWorkspace).mockImplementationOnce(() => new Promise(resolve => {
    finish = resolve;
  }));
  render(<ModelsPage/>);
  act(() => window.dispatchEvent(new CustomEvent('arte-account-session-cleared', {detail: 'operator'})));
  await act(async () => finish({body: {data: b}} as never));
  expect(screen.getByText(/账号会话已结束/)).toBeInTheDocument();
  expect(screen.queryByLabelText('模型草稿')).not.toBeInTheDocument();
});
