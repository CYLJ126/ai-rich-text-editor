import React from 'react';
import {act, cleanup, fireEvent, render, screen, waitFor} from '@testing-library/react';
import {afterEach, beforeEach, expect, it, vi} from 'vitest';
import * as api from '@/services/platform/model';
import * as usage from '@/services/platform/modelUsage';
import {notifyAiConfiguration} from '@/features/workspace/aiConfigurationEvents';
import {checkWorkspaceAccess} from '@/services/platform/workspace';
import {AiApiError} from '@/services/arte-ai/request';
import ModelManager from './ModelManager';
import {storageKey} from './storage';
import ConfigurationBoundary, {useConfigurationNavigation} from '@/features/configuration/ConfigurationBoundary';

vi.mock('./ModelSharingManager', () => ({default: () => <p>模型授权详情</p>}));
vi.mock('@umijs/max', () => ({
  request: vi.fn(), history: {
    block: vi.fn(() => () => {
    })
  }
}));
vi.mock('@/services/platform/model', async original => ({
  ...(await original<typeof import('@/services/platform/model')>()),
  listManagedModels: vi.fn(),
  getModelCreationOptions: vi.fn(),
  getManagedModel: vi.fn(),
  getModelDraft: vi.fn(),
  checkModelActions: vi.fn(),
  listModelTemplates: vi.fn(),
  listModelVersions: vi.fn(),
  listPublicationOptions: vi.fn(),
  listModelCreationPlans: vi.fn(),
  getPublicationStatus: vi.fn(),
  getModelValidation: vi.fn(),
  executeModelCommand: vi.fn(),
}));
vi.mock('@/services/platform/workspace', async original => ({
  ...(await original<typeof import('@/services/platform/workspace')>()),
  checkWorkspaceAccess: vi.fn()
}));
const scope = {tenantId: 'tenant', workspaceId: 'space'};
const context = {userId: 'ordinary-user', scope};
const ref = (type: string, id: string, version = 'v1') => ({type, id, version});
const template = ref('connection', 'reviewed');
const model: api.ManagedModel = {
  resourceId: 'model',
  scope,
  name: '我的模型',
  createdBy: 'not-the-current-user',
  state: 'DRAFT',
  bindingId: null,
  version: 0,
  createdAt: 'now'
};
const draft: api.ModelDraft = {
  draft: {
    resource: {tenantId: scope.tenantId, type: 'model', resourceId: 'model'}, scope, name: '我的模型',
    settings: {
      planRef: ref('model-plan', 'reviewed-model'),
      contextWindowTokens: 8192,
      maxOutputTokens: 512
    },
    plan: {
      planRef: ref('model-plan', 'reviewed-model'),
      displayName: 'Reviewed',
      connection: template,
      remoteModel: 'reviewed-model',
      features: ['TEXT_INPUT', 'STREAMING'],
      contextWindowTokens: 8192,
      rate: ref('rate', 'reviewed-price'),
      publishedAt: 'now',
      publishedBy: 'admin',
      catalogRevision: 1
    },
    version: 4,
    updatedAt: 'now'
  },
  credential: {resourceId: 'model', state: 'CONFIGURED', version: 2, mayMaintain: true}
};
const validation: api.ModelValidation = {
  validationId: 'validation', resourceId: 'model', draftVersion: 4, credentialVersion: 2,
  state: 'SUCCEEDED', code: 'MODEL_FOUND', expiresAt: 'now', checkedAt: new Date().toISOString()
};
const release: api.ModelVersion = {
  resourceId: 'model',
  binding: ref('binding', 'personal-model'),
  capability: ref('capability', 'personal-cap'),
  connection: ref('connection', 'personal-conn'),
  providerId: 'test',
  remoteOperation: 'reviewed-model',
  contextWindowTokens: 8192,
  rate: ref('rate', 'reviewed-price'),
  source: 'RESOURCE',
  catalogRevision: null,
  releaseRef: 'release',
  linkedBy: 'user',
  linkedAt: 'now', planRef: ref('model-plan', 'reviewed-model'), credentialKind: 'PERSONAL'
};
const response = <T, >(data: T) => ({httpStatus: 200, body: {success: true as const, code: '200', desc: 'OK', data}});
const receipt = (value: unknown) => ({
  operationId: 'operation',
  status: 1 as const,
  delivery: 0 as const,
  value,
  resultVersion: 1,
  acceptedAt: 'now',
  completedAt: 'now'
});
const allActions = () => new Set(api.MODEL_ACTIONS);
const updated = vi.fn();
const unsafe = vi.fn();

function manager(value = context) {
  return render(<ModelManager context={value} onUpdated={updated} onUnsafeChange={unsafe}/>);
}

async function open() {
  fireEvent.click(await screen.findByRole('button', {name: '管理 我的模型'}));
  await screen.findByRole('button', {name: '保存模型草稿'});
}

beforeEach(() => {
  vi.resetAllMocks();
  sessionStorage.clear();
  localStorage.clear();
  vi.mocked(api.getModelCreationOptions).mockResolvedValue(response(['PERSONAL', 'TENANT']));
  vi.mocked(checkWorkspaceAccess).mockResolvedValue(response({allowed: true, reason: 'ALLOWED', checkedAt: 'now'}));
  vi.mocked(api.listManagedModels).mockResolvedValue(response({records: [model], nextCursor: null}));
  vi.mocked(api.getManagedModel).mockResolvedValue(response(model));
  vi.mocked(api.getModelDraft).mockResolvedValue(response(draft));
  vi.mocked(api.checkModelActions).mockResolvedValue(allActions());
  vi.mocked(api.listModelTemplates).mockResolvedValue(response([{
    reference: template,
    providerId: 'test',
    protocol: ref('protocol', 'chat-completions-sse')
  }]));
  vi.mocked(api.listModelVersions).mockResolvedValue(response({records: [], current: 1, size: 10, total: 0}));
  vi.mocked(api.listPublicationOptions).mockResolvedValue(response([{
    planRef: ref('model-plan', 'reviewed-model'),
    rate: ref('rate', 'reviewed-price'),
    catalogRevision: 7,
    contextWindowTokens: 8192,
    displayName: 'Reviewed',
    connection: template,
    remoteModel: 'reviewed-model',
    features: ['TEXT_INPUT', 'STREAMING']
  }]));
  vi.mocked(api.getModelValidation).mockResolvedValue(response(validation));
  vi.mocked(api.listModelCreationPlans).mockResolvedValue(response([draft.draft!.plan]));
  vi.mocked(api.getPublicationStatus).mockResolvedValue(response({
    binding: release.binding,
    valid: true,
    reason: 'VALID',
    maxOutputTokens: 512
  }));
  vi.mocked(api.executeModelCommand).mockImplementation(async command => {
    if (command.kind === 'create') return receipt(model) as never;
    if (command.kind === 'createDraft') {
      const created = {
        ...model, name: command.request.name, resourceId: 'new-model',
        ownershipType: command.request.modelKind === 'TENANT' ? 'TENANT' : 'WORKSPACE'
      };
      return receipt({
        model: {...created, allowedActions: [...api.MODEL_ACTIONS]}, draft: {
          ...draft.draft!,
          resource: {...draft.draft!.resource, resourceId: created.resourceId}, name: created.name,
          settings: command.request.settings, version: 1
        }
      }) as never;
    }
    if (command.kind === 'save') return receipt({...draft.draft!, version: 5}) as never;
    if (command.kind === 'credential' || command.kind === 'revoke') return receipt({
      ...draft.credential,
      version: 3
    }) as never;
    if (command.kind === 'validate') return {receipt: receipt(validation), current: validation} as never;
    if (command.kind === 'publish') return receipt(release) as never;
    return receipt({...model, state: 'DISABLED', version: 1}) as never;
  });
});
afterEach(cleanup);

function ChangeTarget({done}: { done: () => void }) {
  const navigation = useConfigurationNavigation();
  return <button type="button" onClick={() => navigation.request(done)}>更换模型管理目标</button>;
}

it('saves only an ordinary model draft before a guarded target change', async () => {
  const done = vi.fn();
  render(<ConfigurationBoundary userId={context.userId}>
    <ModelManager context={context} onUpdated={updated}/><ChangeTarget done={done}/>
  </ConfigurationBoundary>);
  await open();
  fireEvent.change(screen.getByLabelText('模型展示名称'), {target: {value: '保存的草稿'}});
  fireEvent.click(screen.getByText('更换模型管理目标'));
  fireEvent.click(screen.getByRole('button', {name: '保存并继续'}));
  await waitFor(() => expect(done).toHaveBeenCalledOnce());
  expect(api.executeModelCommand).toHaveBeenCalledOnce();
  expect(vi.mocked(api.executeModelCommand).mock.calls[0][0].kind).toBe('save');
});

it('clears temporary secret input only after explicit discard, without submitting credentials', async () => {
  const done = vi.fn();
  render(<ConfigurationBoundary userId={context.userId}>
    <ModelManager context={context} onUpdated={updated}/><ChangeTarget done={done}/>
  </ConfigurationBoundary>);
  await open();
  fireEvent.change(screen.getByLabelText('个人 API 密钥'), {target: {value: 'temporary-test-input'}});
  fireEvent.click(screen.getByText('更换模型管理目标'));
  expect(screen.getByRole('button', {name: '保存并继续'})).toBeDisabled();
  fireEvent.click(screen.getByRole('button', {name: '放弃修改并继续'}));
  await waitFor(() => expect(done).toHaveBeenCalledOnce());
  expect(api.executeModelCommand).not.toHaveBeenCalled();
  expect(screen.getByLabelText('个人 API 密钥')).toHaveValue('');
});

it('lists readable models without filtering by creator and shows an empty selection', async () => {
  manager();
  await screen.findByRole('button', {name: '管理 我的模型'});
  expect(screen.getByText(/选择左侧模型查看详情/)).toBeInTheDocument();
  expect(screen.queryByText('模型授权与使用范围')).not.toBeInTheDocument();
  expect(screen.queryByText('模型授权详情')).not.toBeInTheDocument();
});
it('keeps model read permission and personal credential responsibility separate', async () => {
  vi.mocked(api.getModelDraft).mockResolvedValue(response({
    ...draft,
    credential: {...draft.credential, mayMaintain: false}
  }));
  manager();
  await open();
  expect(screen.getByRole('button', {name: '保存模型草稿'})).toBeEnabled();
  expect(screen.getByLabelText('个人 API 密钥')).toBeDisabled();
  expect(screen.getByRole('button', {name: '验证当前连接'})).toBeDisabled();
  expect(screen.getByRole('button', {name: '撤销本人密钥'})).toBeDisabled();
});
it('disables each write when server action checks deny it', async () => {
  vi.mocked(api.checkModelActions).mockResolvedValue(new Set());
  manager();
  await open();
  for (const name of ['保存模型草稿', '验证当前连接', '停用模型全部版本']) expect(screen.getByRole('button', {name})).toBeDisabled();
  expect(screen.queryByRole('button', {name: '发布新的固定版本'})).not.toBeInTheDocument();
  expect(screen.getByText('当前没有发布权限，请联系模型发布负责人。')).toBeVisible();
  expect(api.executeModelCommand).not.toHaveBeenCalled();
});
it('saves against the draft version instead of the management or credential version', async () => {
  manager();
  await open();
  fireEvent.change(screen.getByRole('textbox', {name: '模型展示名称'}), {target: {value: '新草稿名称'}});
  fireEvent.click(screen.getByRole('button', {name: '保存模型草稿'}));
  await waitFor(() => expect(api.executeModelCommand).toHaveBeenCalledWith(expect.objectContaining({
    kind: 'save',
    request: expect.objectContaining({scope, resourceId: 'model', expectedVersion: 4, name: '新草稿名称'})
  }), undefined));
});

it('keeps edits made while saving an earlier draft and leaves the form mounted', async () => {
  let finish!: (value: Awaited<ReturnType<typeof api.executeModelCommand>>) => void;
  vi.mocked(api.executeModelCommand).mockImplementationOnce(() => new Promise(resolve => {
    finish = resolve;
  }));
  manager();
  await open();
  const name = screen.getByRole('textbox', {name: '模型展示名称'});
  fireEvent.change(name, {target: {value: '本次提交'}});
  fireEvent.click(screen.getByRole('button', {name: '保存模型草稿'}));
  await waitFor(() => expect(api.executeModelCommand).toHaveBeenCalledTimes(1));
  expect(name).toBeEnabled();
  fireEvent.change(name, {target: {value: '保存期间的新修改'}});
  await act(async () => finish(receipt({...draft.draft!, version: 5, name: '本次提交'}) as never));
  expect(screen.getByText('草稿已保存。')).toBeInTheDocument();
  expect(screen.getByRole('textbox', {name: '模型展示名称'})).toBe(name);
  expect(name).toHaveValue('保存期间的新修改');
  expect(screen.getByText(/配置有未保存修改/)).toBeInTheDocument();
  fireEvent.click(screen.getByRole('button', {name: '保存模型草稿'}));
  await waitFor(() => expect(api.executeModelCommand).toHaveBeenLastCalledWith(expect.objectContaining({
    kind: 'save',
    request: expect.objectContaining({name: '保存期间的新修改', expectedVersion: 5})
  }), undefined));
  expect(api.getManagedModel).toHaveBeenCalledTimes(1);
  expect(api.getModelDraft).toHaveBeenCalledTimes(1);
});

it('审核方案显示短版本，支持用完整引用搜索并按精确版本保存', async () => {
  const suffix = `-t-${'a'.repeat(64)}`;
  const options: api.PublicationOption[] = ['v1', 'v2'].map(version => ({
    planRef: ref('model-plan', 'reviewed-model', `${version}${suffix}`),
    rate: ref('rate', 'reviewed-price', version),
    catalogRevision: 7,
    contextWindowTokens: 8192,
    displayName: 'Reviewed',
    connection: ref('connection', 'reviewed', `db-${version}${suffix}`),
    remoteModel: 'reviewed-model',
    features: ['TEXT_INPUT', 'STREAMING'],
  }));
  vi.mocked(api.getModelDraft).mockResolvedValue(response({...draft, draft: {...draft.draft!,
    settings: {...draft.draft!.settings, planRef: options[0].planRef},
    plan: {...draft.draft!.plan, ...options[0]}
  }}));
  vi.mocked(api.listPublicationOptions).mockResolvedValue(response(options));
  manager();
  await open();
  const picker = screen.getByRole('combobox', {name: '审核模型方案'});
  const current = 'Reviewed · 方案 v1 · 连接 reviewed@db-v1';
  expect(picker.closest('.ant-select')).toHaveTextContent(current);
  expect(screen.getByRole('combobox', {name: '审核发布方案'}).closest('.ant-select')).toHaveTextContent(current);
  expect(screen.getByLabelText('上下文窗口')).toHaveValue('8192');
  expect(screen.getByLabelText('输出上限')).toHaveValue('512');
  fireEvent.mouseDown(picker);
  await screen.findByText(current, {selector: '.ant-select-item-option-content'});
  const exactPlan = `reviewed-model@v2${suffix}`;
  fireEvent.change(picker, {target: {value: exactPlan}});
  const choice = await screen.findByText('Reviewed · 方案 v2 · 连接 reviewed@db-v2', {selector: '.ant-select-item-option-content'});
  expect(choice.closest('[title]')).toHaveAttribute('title', `方案 ${exactPlan} · 连接 reviewed@db-v2${suffix}`);
  expect(screen.queryByText(current, {selector: '.ant-select-item-option-content'})).not.toBeInTheDocument();
  fireEvent.click(choice);
  fireEvent.click(screen.getByRole('button', {name: '保存模型草稿'}));
  await waitFor(() => expect(api.executeModelCommand).toHaveBeenCalledWith(expect.objectContaining({
    kind: 'save', request: expect.objectContaining({settings: expect.objectContaining({planRef: options[1].planRef})}),
  }), undefined));
  expect(vi.mocked(api.executeModelCommand).mock.calls.some(([command]) => command.kind === 'publish')).toBe(false);
});
it('停用后保留草稿引用和本地编辑，仅在下拉提供可采用版本', async () => {
  const page = render(<ModelManager context={context} onUpdated={updated} reviewedPlansRevision={0}/>);
  await open();
  const other = {
    ...draft.draft!.plan, displayName: 'Reviewed v2',
    planRef: {...draft.draft!.plan.planRef, version: 'v2'}, catalogRevision: 8
  };
  const name = screen.getByRole('textbox', {name: '模型展示名称'});
  fireEvent.change(name, {target: {value: '未保存的本地修改'}});
  vi.mocked(api.getModelDraft).mockResolvedValue(response({...draft, planDisabled: true}));
  vi.mocked(api.listPublicationOptions).mockResolvedValue(response([other]));
  page.rerender(<ModelManager context={context} onUpdated={updated} reviewedPlansRevision={1}/>);
  await screen.findByText('草稿所用的审核方案版本已停用，请选择可采用的方案并保存草稿。');
  expect(screen.getAllByText(/Reviewed · 方案 v1.*已停用/).length).toBeGreaterThan(0);
  const select = screen.getByRole('combobox', {name: '审核模型方案'});
  fireEvent.mouseDown(select);
  expect(screen.queryByText(/Reviewed · 方案 v1/, {selector: '.ant-select-item-option-content'})).not.toBeInTheDocument();
  fireEvent.click(await screen.findByText(/Reviewed v2 · 方案 v2/, {selector: '.ant-select-item-option-content'}));
  expect(name).toHaveValue('未保存的本地修改');
  fireEvent.click(screen.getByRole('button', {name: '保存模型草稿'}));
  await waitFor(() => expect(api.executeModelCommand).toHaveBeenCalledWith(expect.objectContaining({
    kind: 'save', key: expect.any(String), request: expect.objectContaining({
      name: '未保存的本地修改', settings: expect.objectContaining({planRef: other.planRef})
    })
  }), undefined));
});

it('重新打开审核方案下拉时发现新发布的方案并保留正在输入的草稿', async () => {
  manager();
  await open();
  const qwen: api.PublicationOption = {
    planRef: ref('model-plan', 'reviewed-Qwen'), displayName: 'qwen4-max',
    connection: ref('connection', 'qwen', 'db-v7'), remoteModel: 'qwen4-max',
    features: ['TEXT_INPUT', 'STREAMING', 'THINKING'], rate: ref('rate', 'reviewed-Qwen'),
    contextWindowTokens: 1_000_000, catalogRevision: 10
  };
  const name = screen.getByRole('textbox', {name: '模型展示名称'});
  fireEvent.change(name, {target: {value: '我的千问草稿'}});
  vi.mocked(api.listPublicationOptions).mockResolvedValue(response([{
    ...draft.draft!.plan,
    catalogRevision: 10
  }, qwen]));
  fireEvent.mouseDown(screen.getByRole('combobox', {name: '审核模型方案'}));
  fireEvent.click(await screen.findByText('qwen4-max · 方案 v1 · 连接 qwen@db-v7',
    {selector: '.ant-select-item-option-content'}));
  expect(name).toHaveValue('我的千问草稿');
  expect(api.getModelDraft).toHaveBeenCalledTimes(1);
  expect(api.listPublicationOptions).toHaveBeenCalledTimes(2);
  expect(api.executeModelCommand).not.toHaveBeenCalled();

  fireEvent.click(screen.getByRole('button', {name: '保存模型草稿'}));
  await waitFor(() => expect(api.executeModelCommand).toHaveBeenCalledWith(expect.objectContaining({
    kind: 'save', request: expect.objectContaining({
      name: '我的千问草稿', settings: expect.objectContaining({planRef: qwen.planRef})
    }),
  }), undefined));
});

it('服务端撤销可用方案后按新列表阻止保存草稿', async () => {
  manager();
  await open();
  vi.mocked(api.listPublicationOptions).mockResolvedValue(response([]));
  fireEvent.mouseDown(screen.getByRole('combobox', {name: '审核模型方案'}));
  await screen.findByText('当前没有可采用审核方案，请核对租户与空间的连接政策、平台出口和审核方案。');
  expect(screen.getByText('草稿所用方案或连接版本当前不可采用，请检查连接状态和政策，或选择其他方案。')).toBeInTheDocument();
  expect(screen.getByRole('button', {name: '验证当前连接'})).toBeDisabled();
  expect(screen.getByRole('button', {name: '保存模型草稿'})).toBeDisabled();
  expect(api.executeModelCommand).not.toHaveBeenCalled();
});

it('does not overwrite after a draft CAS conflict and requires an explicit reread', async () => {
  vi.mocked(api.executeModelCommand).mockRejectedValueOnce(new AiApiError(409, {code: 'PLATFORM_VERSION_CONFLICT'}));
  manager();
  await open();
  fireEvent.change(screen.getByRole('textbox', {name: '模型展示名称'}), {target: {value: '本地修改'}});
  fireEvent.click(screen.getByRole('button', {name: '保存模型草稿'}));
  await screen.findByText('版本或验证依据已变化。请重新读取当前内容，再检查配置、密钥和验证结果；不会自动覆盖或重新发布。');
  expect(api.executeModelCommand).toHaveBeenCalledTimes(1);
  expect(screen.getByRole('textbox', {name: '模型展示名称'})).toHaveValue('本地修改');
  expect(screen.queryByRole('button', {name: '重试确认原操作'})).not.toBeInTheDocument();
  fireEvent.click(screen.getByRole('button', {name: '放弃修改并读取当前内容'}));
  await waitFor(() => expect(screen.getByRole('textbox', {name: '模型展示名称'})).toHaveValue('我的模型'));
});
it('requires confirmation before disabling all versions and submits the management version', async () => {
  vi.mocked(api.getManagedModel).mockResolvedValue(response({...model, state: 'PUBLISHED', version: 7}));
  manager();
  await open();
  fireEvent.click(screen.getByRole('button', {name: '停用模型全部版本'}));
  await screen.findByText('停用此模型的全部版本？将阻止新调用，保留历史记录。');
  expect(api.executeModelCommand).not.toHaveBeenCalled();
  fireEvent.click(screen.getByRole('button', {name: '确认停用'}));
  await waitFor(() => expect(api.executeModelCommand).toHaveBeenCalledWith(expect.objectContaining({
    kind: 'disable',
    request: {scope, resourceId: 'model', expectedVersion: 7}
  }), undefined));
});
it('confirms disabling one version, leaves its sibling enabled and can re-enable it', async () => {
  const published = {...model, state: 'PUBLISHED' as const, version: 7};
  const second = {...release, binding: {...release.binding, version: 'v2'}, enabled: true};
  const versions = (enabled: boolean) => response({
    records: [{...release, enabled}, second],
    current: 1,
    size: 10,
    total: 2
  });
  vi.mocked(api.getManagedModel).mockResolvedValue(response(published));
  vi.mocked(api.listModelVersions).mockResolvedValue(versions(true));
  vi.mocked(api.executeModelCommand).mockImplementation(async command => {
    if (command.kind !== 'versionState') throw new Error('Unexpected command');
    const current = {...published, version: command.request.expectedVersion + 1};
    vi.mocked(api.getManagedModel).mockResolvedValue(response(current));
    vi.mocked(api.listModelVersions).mockResolvedValue(versions(command.request.enabled));
    return receipt(current) as never;
  });
  manager();
  await open();
  fireEvent.click(screen.getByRole('switch', {name: '启用 reviewed-model v1'}));
  await screen.findByText('停用 reviewed-model v1？');
  expect(api.executeModelCommand).not.toHaveBeenCalled();
  fireEvent.click(screen.getByRole('button', {name: '确认停用'}));
  await waitFor(() => expect(screen.getByRole('switch', {name: '启用 reviewed-model v1'})).not.toBeChecked());
  expect(screen.getByRole('switch', {name: '启用 reviewed-model v2'})).toBeChecked();
  expect(api.executeModelCommand).toHaveBeenCalledWith(expect.objectContaining({
    kind: 'versionState',
    request: {scope, resourceId: 'model', binding: release.binding, expectedVersion: 7, enabled: false}
  }), undefined);
  fireEvent.click(screen.getByRole('switch', {name: '启用 reviewed-model v1'}));
  await waitFor(() => expect(screen.getByRole('switch', {name: '启用 reviewed-model v1'})).toBeChecked());
  expect(api.getManagedModel).toHaveBeenCalledTimes(1);
  expect(api.listModelVersions).toHaveBeenCalledTimes(1);
});
it('validates once then publishes exact dependencies and never applies a chat selection', async () => {
  manager();
  await open();
  const name = screen.getByRole('textbox', {name: '模型展示名称'});
  const details = screen.getByText('审核方案技术详情').closest('details')!;
  details.open = true;
  expect(screen.getByRole('button', {name: '发布新的固定版本'})).toBeDisabled();
  fireEvent.click(screen.getByRole('button', {name: '验证当前连接'}));
  await screen.findByText('认证成功且发现目标模型，可检查审核方案后发布。');
  fireEvent.click(screen.getByRole('button', {name: '发布新的固定版本'}));
  await waitFor(() => expect(api.executeModelCommand).toHaveBeenCalledWith(expect.objectContaining({
    kind: 'publish', request: {
      scope, resourceId: 'model', expectedVersion: 0, draftVersion: 4, credentialVersion: 2, validationId: 'validation',
      planRef: ref('model-plan', 'reviewed-model'), catalogRevision: 7,
    }
  }), undefined));
  expect(await screen.findByText('v1 已发布。')).toBeInTheDocument();
  expect(screen.getByRole('button', {name: /reviewed-model\s*·\s*查看版本 v1/})).toBeInTheDocument();
  expect(screen.getByRole('textbox', {name: '模型展示名称'})).toBe(name);
  expect(details).toHaveAttribute('open');
  expect(api.getManagedModel).toHaveBeenCalledTimes(1);
  expect(api.getModelDraft).toHaveBeenCalledTimes(1);
  expect(localStorage.setItem).not.toHaveBeenCalled();
});
it('stops publication if the original validation has become stale since the detail loaded', async () => {
  manager();
  await open();
  fireEvent.click(screen.getByRole('button', {name: '验证当前连接'}));
  await screen.findByText('验证通过，等待发布');
  vi.mocked(api.getModelValidation).mockResolvedValue(response({
    ...validation,
    state: 'STALE',
    code: 'VALIDATION_EXPIRED'
  }));
  fireEvent.click(screen.getByRole('button', {name: '发布新的固定版本'}));
  expect(await screen.findByText('成功验证已过期，请重新验证后再发布。')).toBeVisible();
  expect(screen.getByRole('button', {name: '发布新的固定版本'})).toBeDisabled();
  expect(vi.mocked(api.executeModelCommand).mock.calls.map(([command]) => command.kind)).toEqual(['validate']);
});

it.each(['MISSING', 'REVOKED'] as const)('keeps the input hint for a credential in state %s', async state => {
  vi.mocked(api.getModelDraft).mockResolvedValue(response({
    ...draft,
    credential: {...draft.credential, state, version: state === 'MISSING' ? 0 : draft.credential.version}
  }));
  manager();
  await open();
  expect(screen.getByLabelText('个人 API 密钥')).toHaveAttribute('placeholder', '仅输入本人提供的密钥');
  const next = screen.getByRole('button', {name: '前往维护密钥'});
  fireEvent.click(next);
  expect(screen.getByRole('region', {name: '密钥'})).toHaveFocus();
  expect(screen.getByRole('button', {name: '验证当前连接'})).toBeDisabled();
});

it.each([
  {ownershipType: 'WORKSPACE', inputName: '个人 API 密钥', saveName: '保存或替换本人密钥'},
  {ownershipType: 'TENANT', inputName: '租户 API 密钥', saveName: '保存或替换租户密钥'}
] as const)('shows a placeholder for a configured $ownershipType credential', async ({ownershipType, inputName, saveName}) => {
  vi.mocked(api.getManagedModel).mockResolvedValue(response({...model, ownershipType}));
  manager();
  await open();
  const input = screen.getByLabelText(inputName);
  const save = screen.getByRole('button', {name: saveName});
  expect(input).toHaveAttribute('placeholder', '••••••••');
  expect(input).toHaveValue('');
  expect(save).toBeDisabled();
  fireEvent.change(input, {target: {value: 'replacement-key'}});
  expect(input).toHaveValue('replacement-key');
  expect(save).toBeEnabled();
  fireEvent.change(input, {target: {value: ''}});
  expect(save).toBeDisabled();
  expect(api.executeModelCommand).not.toHaveBeenCalled();
});

it('recovers an uncertain save with its original request and key after remount without auto-submit', async () => {
  vi.mocked(api.executeModelCommand).mockRejectedValueOnce(new TypeError('network'));
  manager();
  await open();
  fireEvent.click(screen.getByRole('button', {name: '保存模型草稿'}));
  await screen.findByRole('button', {name: '重试确认原操作'});
  const original = vi.mocked(api.executeModelCommand).mock.calls[0];
  cleanup();
  manager();
  await screen.findByRole('button', {name: '重试确认原操作'});
  expect(api.executeModelCommand).toHaveBeenCalledTimes(1);
  await waitFor(() => expect(unsafe).toHaveBeenLastCalledWith(true));
  fireEvent.click(screen.getByRole('button', {name: '重试确认原操作'}));
  await waitFor(() => expect(api.executeModelCommand).toHaveBeenCalledTimes(2));
  expect(vi.mocked(api.executeModelCommand).mock.calls[1]).toEqual(original);
});
it('never persists or replays a credential from storage; asks for the same input after remount', async () => {
  vi.mocked(api.executeModelCommand).mockRejectedValueOnce(new TypeError('network'));
  manager();
  await open();
  fireEvent.change(screen.getByLabelText('个人 API 密钥'), {target: {value: 'only-memory-key'}});
  fireEvent.click(screen.getByRole('button', {name: '保存或替换本人密钥'}));
  await screen.findByRole('button', {name: '重试确认原操作'});
  const original = vi.mocked(api.executeModelCommand).mock.calls[0];
  expect((screen.getByLabelText('个人 API 密钥') as HTMLInputElement).value).toBe('');
  for (let i = 0; i < sessionStorage.length; i++) expect(sessionStorage.getItem(sessionStorage.key(i)!)).not.toContain('only-memory-key');
  expect(localStorage.setItem).not.toHaveBeenCalled();
  cleanup();
  manager();
  expect(await screen.findByRole('button', {name: '重试确认原操作'})).toBeDisabled();
  fireEvent.change(screen.getByLabelText('原操作密钥'), {target: {value: 'only-memory-key'}});
  fireEvent.click(screen.getByRole('button', {name: '重试确认原操作'}));
  await waitFor(() => expect(api.executeModelCommand).toHaveBeenCalledTimes(2));
  expect(vi.mocked(api.executeModelCommand).mock.calls[1]).toEqual(original);
});
it('retains the credential recovery record on idempotency mismatch', async () => {
  vi.mocked(api.executeModelCommand).mockRejectedValue(new AiApiError(409, {code: 'PLATFORM_IDEMPOTENCY_CONFLICT'}));
  manager();
  await open();
  fireEvent.change(screen.getByLabelText('个人 API 密钥'), {target: {value: 'wrong-original-key'}});
  fireEvent.click(screen.getByRole('button', {name: '保存或替换本人密钥'}));
  await screen.findByRole('button', {name: '重试确认原操作'});
  await waitFor(() => expect(screen.getByRole('button', {name: '重试确认原操作'})).toBeEnabled());
  expect(sessionStorage.getItem(storageKey(context, 'model-management'))).toContain('credential');
  expect(screen.getByRole('button', {name: '添加模型'})).toBeDisabled();
});
it('retains the temporary credential when the same account and scope receive a new context object', async () => {
  vi.mocked(api.executeModelCommand).mockRejectedValueOnce(new TypeError('network'));
  const page = manager();
  await open();
  fireEvent.change(screen.getByLabelText('个人 API 密钥'), {target: {value: 'same-scope-memory-key'}});
  fireEvent.click(screen.getByRole('button', {name: '保存或替换本人密钥'}));
  await screen.findByRole('button', {name: '重试确认原操作'});
  const original = vi.mocked(api.executeModelCommand).mock.calls[0];
  page.rerender(<ModelManager context={{...context, scope: {...scope}}} onUpdated={updated}/>);
  await waitFor(() => expect(screen.getByRole('button', {name: '重试确认原操作'})).toBeEnabled());
  fireEvent.click(screen.getByRole('button', {name: '重试确认原操作'}));
  await waitFor(() => expect(api.executeModelCommand).toHaveBeenCalledTimes(2));
  expect(vi.mocked(api.executeModelCommand).mock.calls[1]).toEqual(original);
});
it('separates valid publication dependencies from workspace enablement and personal budget', async () => {
  vi.mocked(api.listModelVersions).mockResolvedValue(response({records: [release], current: 1, size: 10, total: 1}));
  manager();
  await open();
  fireEvent.click(screen.getByRole('button', {name: /reviewed-model\s*·\s*查看版本 v1/}));
  await screen.findByText('发布依赖有效；聊天还需目标空间启用和本人预算。');
  expect(api.executeModelCommand).not.toHaveBeenCalled();
});
it('supports empty filtered pages with a continuation cursor', async () => {
  vi.mocked(api.listManagedModels).mockResolvedValueOnce(response({
    records: [],
    nextCursor: 'next'
  })).mockResolvedValueOnce(response({records: [model], nextCursor: null}));
  manager();
  fireEvent.click(await screen.findByRole('button', {name: '继续查找可读模型'}));
  await screen.findByRole('button', {name: '管理 我的模型'});
  expect(api.listManagedModels).toHaveBeenLastCalledWith(scope, 'next', expect.anything(), {});
});
it('resets pagination when search changes without losing an open model draft', async () => {
  vi.mocked(api.listManagedModels).mockResolvedValueOnce(response({records: [model], nextCursor: 'old'}))
    .mockResolvedValueOnce(response({records: [], nextCursor: 'filtered'}))
    .mockResolvedValueOnce(response({records: [], nextCursor: null}));
  render(<ModelManager context={context} showListFilters onUpdated={updated}/>);
  await open();
  fireEvent.change(screen.getByRole('textbox', {name: '模型展示名称'}), {target: {value: '保留的草稿'}});
  const search = screen.getByRole('searchbox', {name: '搜索模型名称'});
  const requests = vi.mocked(api.listManagedModels).mock.calls.length;
  expect(screen.getByRole('button', {name: '重新读取模型'})).toBeDisabled();
  expect(screen.queryByRole('button', {name: 'search'})).not.toBeInTheDocument();
  fireEvent.change(search, {target: {value: '目'}});
  fireEvent.change(search, {target: {value: '目标'}});
  expect(api.listManagedModels).toHaveBeenCalledTimes(requests);
  await waitFor(() => expect(api.listManagedModels).toHaveBeenLastCalledWith(scope, null, expect.anything(), {search: '目标'}));
  expect(api.listManagedModels).toHaveBeenCalledTimes(requests + 1);
  expect(screen.getByRole('textbox', {name: '模型展示名称'})).toHaveValue('保留的草稿');
  fireEvent.click(await screen.findByRole('button', {name: '继续查找可读模型'}));
  await waitFor(() => expect(api.listManagedModels).toHaveBeenLastCalledWith(scope, 'filtered', expect.anything(), {search: '目标'}));
});
it('applies ownership and status filters immediately after selection', async () => {
  render(<ModelManager context={context} showListFilters onUpdated={updated}/>);
  await screen.findByRole('button', {name: '管理 我的模型'});

  async function selectFilter(label: string, option: string) {
    const control = screen.getByRole('combobox', {name: label});
    const requests = vi.mocked(api.listManagedModels).mock.calls.length;
    fireEvent.mouseDown(control);
    fireEvent.click(await screen.findByText(option, {selector: '.ant-select-item-option-content'}));
    expect(api.listManagedModels).toHaveBeenCalledTimes(requests + 1);
  }

  await selectFilter('筛选模型归属', '空间模型');
  expect(api.listManagedModels).toHaveBeenLastCalledWith(scope, null, expect.anything(), {modelKind: 'PERSONAL'});
  await selectFilter('筛选模型状态', '已发布');
  expect(api.listManagedModels).toHaveBeenLastCalledWith(scope, null, expect.anything(), {
    modelKind: 'PERSONAL',
    state: 'PUBLISHED'
  });
  const refresh = screen.getByRole('button', {name: '重新读取模型'});
  await waitFor(() => expect(refresh).toBeEnabled());
  const requests = vi.mocked(api.listManagedModels).mock.calls.length;
  fireEvent.click(refresh);
  expect(api.listManagedModels).toHaveBeenCalledTimes(requests + 1);
  expect(api.listManagedModels).toHaveBeenLastCalledWith(scope, null, expect.anything(), {
    modelKind: 'PERSONAL',
    state: 'PUBLISHED'
  });
});
it('restores all filters in the first list request after a remount, including a pending search', async () => {
  const component = <ModelManager context={context} showListFilters
                                  onUpdated={updated}/>;
  const page = render(component);
  fireEvent.mouseDown(screen.getByRole('combobox', {name: '筛选模型归属'}));
  fireEvent.click(await screen.findByText('空间模型', {selector: '.ant-select-item-option-content'}));
  fireEvent.mouseDown(screen.getByRole('combobox', {name: '筛选模型状态'}));
  fireEvent.click(await screen.findByText('已发布', {selector: '.ant-select-item-option-content'}));
  fireEvent.change(screen.getByRole('searchbox', {name: '搜索模型名称'}), {target: {value: '目标'}});
  page.unmount();
  vi.mocked(api.listManagedModels).mockClear();

  const restored = render(component);
  expect(screen.getByRole('searchbox', {name: '搜索模型名称'})).toHaveValue('目标');
  expect(screen.getByTitle('空间模型')).toBeVisible();
  expect(screen.getByTitle('已发布')).toBeVisible();
  expect(api.listManagedModels).toHaveBeenNthCalledWith(1, scope, null, expect.anything(), {
    search: '目标', modelKind: 'PERSONAL', state: 'PUBLISHED'
  });
  const other = {...context, scope: {...scope, workspaceId: 'other'}};
  restored.rerender(<ModelManager context={other} showListFilters
                                  onUpdated={updated}/>);
  expect(screen.getByRole('searchbox', {name: '搜索模型名称'})).toHaveValue('');
  expect(api.listManagedModels).toHaveBeenLastCalledWith(other.scope, null, expect.anything(), {});
});
it('discards late reads after scope changes and never shows another scope response', async () => {
  let finish!: (value: ReturnType<typeof response<api.ModelDraft>>) => void;
  vi.mocked(api.getModelDraft).mockImplementationOnce(() => new Promise(resolve => {
    finish = resolve;
  }));
  const page = manager();
  fireEvent.click(await screen.findByRole('button', {name: '管理 我的模型'}));
  const other = {...context, scope: {...scope, workspaceId: 'other'}};
  vi.mocked(api.listManagedModels).mockResolvedValue(response({records: [], nextCursor: null}));
  page.rerender(<ModelManager context={other} onUpdated={updated}/>);
  await screen.findByText('没有匹配的可读模型。');
  await act(async () => finish(response(draft)));
  expect(screen.queryByLabelText('模型展示名称')).not.toBeInTheDocument();
  expect(api.listManagedModels).toHaveBeenLastCalledWith(other.scope, null, expect.anything(), {});
});
it('reports disabled deployment without granting optimistic creation', async () => {
  vi.mocked(api.listManagedModels).mockRejectedValue(new AiApiError(404, {code: 'NOT_FOUND'}));
  manager();
  await screen.findByText('当前部署尚未开放模型管理，请联系管理员确认功能开关与部署。');
  expect(screen.getByRole('button', {name: '添加模型'})).toBeDisabled();
});
it('guards unsaved fields and clears secret input and detail on logout', async () => {
  manager();
  await open();
  fireEvent.change(screen.getByRole('textbox', {name: '模型展示名称'}), {target: {value: '未保存'}});
  await waitFor(() => expect(unsafe).toHaveBeenLastCalledWith(true));
  fireEvent.change(screen.getByLabelText('个人 API 密钥'), {target: {value: 'temporary-only'}});
  act(() => window.dispatchEvent(new CustomEvent('arte-account-session-cleared', {detail: context.userId})));
  await screen.findByText('账号会话已结束，请重新登录后打开模型管理。');
  expect(screen.queryByLabelText('个人 API 密钥')).not.toBeInTheDocument();
  expect(screen.queryByDisplayValue('temporary-only')).not.toBeInTheDocument();
});
it('never sends a write when recovery storage fails', async () => {
  manager();
  await open();
  const storage = vi.spyOn(sessionStorage, 'setItem').mockImplementation(() => {
    throw new Error('quota');
  });
  fireEvent.click(screen.getByRole('button', {name: '保存模型草稿'}));
  await screen.findByText('无法保存恢复记录，本次未提交。恢复浏览器存储后，请重试原操作。');
  expect(api.executeModelCommand).not.toHaveBeenCalled();
  storage.mockRestore();
  fireEvent.click(screen.getByRole('button', {name: '重试确认原操作'}));
  await waitFor(() => expect(api.executeModelCommand).toHaveBeenCalledTimes(1));
});

it('creates tenant resources in the same detail flow without a second tab or refresh', async () => {
  manager();
  await screen.findByRole('button', {name: '管理 我的模型'});
  fireEvent.click(screen.getByRole('button', {name: '添加模型'}));
  fireEvent.mouseDown(screen.getByRole('combobox', {name: '模型归属'}));
  fireEvent.click(await screen.findByText('租户模型', {selector: '.ant-select-item-option-content'}));
  fireEvent.change(screen.getByRole('textbox', {name: '模型展示名称'}), {target: {value: '租户模型'}});
  await waitFor(() => expect(screen.getByRole('button', {name: '保存模型草稿'})).toBeEnabled());
  fireEvent.mouseDown(screen.getByRole('combobox', {name: '审核模型方案'}));
  fireEvent.click(await screen.findByText(/Reviewed · 方案 v1/, {selector: '.ant-select-item-option-content'}));
  fireEvent.change(screen.getByLabelText('上下文窗口'), {target: {value: '8192'}});
  fireEvent.change(screen.getByLabelText('输出上限'), {target: {value: '512'}});
  fireEvent.click(screen.getByRole('button', {name: '保存模型草稿'}));
  await waitFor(() => expect(api.executeModelCommand).toHaveBeenCalledWith(expect.objectContaining({
    kind: 'createDraft', request: {scope, name: '租户模型', modelKind: 'TENANT', settings: draft.draft!.settings}
  }), undefined));
  expect(await screen.findByLabelText('租户 API 密钥')).toBeEnabled();
  expect(updated).toHaveBeenCalledWith({kind: 'createDraft', resourceId: 'new-model'});
});

it('reads and refreshes returned execution B while preserving management M and making no budget write', async () => {
  const execution = {...scope, workspaceId: 'execution-B'};
  const readUsage = vi.spyOn(usage, 'getModelUsagePreparation').mockResolvedValue({
    scope: execution,
    resource: {tenantId: scope.tenantId, type: 'model', resourceId: 'model'},
    binding: {...release.binding, type: 'binding'},
    rate: {...release.rate, type: 'rate'},
    state: 'READY',
    reason: 'READY',
    allowedActions: [],
    budgetRefs: ['execution-B-budget'],
    approvedLimit: {amount: '10', currency: 'CNY'}
  });
  const writeUsage = vi.spyOn(usage, 'prepareModelUsage');
  vi.mocked(api.listModelVersions).mockResolvedValue(response({records: [release], current: 1, size: 10, total: 1}));
  vi.mocked(api.getManagedModel).mockResolvedValue(response({
    ...model,
    state: 'PUBLISHED',
    bindingId: release.binding.id
  }));
  render(<ModelManager context={context} executionScope={execution}
                       initialModel={{resourceId: release.resourceId, binding: release.binding}}
                       onUpdated={updated}/>);
  await waitFor(() => expect(readUsage).toHaveBeenCalledWith({
    scope: execution,
    resourceId: 'model',
    binding: release.binding
  }, expect.anything()));
  expect(api.getManagedModel).toHaveBeenCalledWith(scope, 'model', expect.anything());
  act(() => notifyAiConfiguration(context.userId, execution));
  await waitFor(() => expect(readUsage).toHaveBeenCalledTimes(2));
  expect(api.getManagedModel).toHaveBeenCalledTimes(1);
  expect(writeUsage).not.toHaveBeenCalled();
  readUsage.mockRestore();
  writeUsage.mockRestore();
});

it('does not expose executable tenant creation when the server only allows personal models', async () => {
  vi.mocked(api.getModelCreationOptions).mockResolvedValue(response(['PERSONAL']));
  manager();
  await screen.findByRole('button', {name: '管理 我的模型'});
  fireEvent.click(screen.getByRole('button', {name: '添加模型'}));
  expect(screen.queryByRole('combobox', {name: '模型归属'})).not.toBeInTheDocument();
  await waitFor(() => expect(api.listModelCreationPlans).toHaveBeenCalledWith(scope, 'PERSONAL', expect.anything()));
});

it('opens a new draft and cancels without creating a model or reloading the previous model', async () => {
  manager();
  await open();
  fireEvent.click(screen.getByRole('button', {name: '添加模型'}));
  expect(screen.getByRole('textbox', {name: '模型展示名称'})).toHaveValue('');
  expect(screen.queryByText(/选择左侧模型查看详情/)).not.toBeInTheDocument();
  expect(screen.queryByText('模型授权与使用范围')).not.toBeInTheDocument();
  expect(screen.queryByText('模型授权详情')).not.toBeInTheDocument();
  fireEvent.change(screen.getByRole('textbox', {name: '模型展示名称'}), {target: {value: '未保存的新模型'}});
  expect(screen.getByRole('button', {name: '管理 我的模型'})).toHaveAttribute('aria-disabled', 'true');
  fireEvent.click(screen.getByRole('button', {name: '取消添加模型'}));
  expect(screen.getByRole('textbox', {name: '模型展示名称'})).toHaveValue('我的模型');
  expect(screen.getByText('模型授权详情')).toBeInTheDocument();
  expect(api.executeModelCommand).not.toHaveBeenCalled();
  expect(api.getManagedModel).toHaveBeenCalledTimes(1);
  fireEvent.click(screen.getByRole('button', {name: '添加模型'}));
  expect(screen.getByRole('textbox', {name: '模型展示名称'})).toHaveValue('');
});

it('creates and saves the first draft with one command without replacing the form', async () => {
  manager();
  fireEvent.click(await screen.findByRole('button', {name: '添加模型'}));
  const name = screen.getByRole('textbox', {name: '模型展示名称'});
  fireEvent.change(name, {target: {value: '新增模型'}});
  const plan = screen.getByRole('combobox', {name: '审核模型方案'});
  await waitFor(() => expect(screen.getByRole('button', {name: '保存模型草稿'})).toBeEnabled());
  fireEvent.mouseDown(plan);
  fireEvent.click(await screen.findByText(/Reviewed · 方案 v1/, {selector: '.ant-select-item-option-content'}));
  const windowField = await screen.findByPlaceholderText('2–8192 Token');
  const outputField = screen.getByPlaceholderText('1–8191 Token，须小于上下文窗口');
  expect(windowField).toHaveValue('');
  expect(outputField).toHaveValue('');
  fireEvent.click(screen.getByRole('button', {name: '保存模型草稿'}));
  await waitFor(() => expect(windowField).toHaveAttribute('aria-invalid', 'true'));
  expect(api.executeModelCommand).not.toHaveBeenCalled();
  fireEvent.change(windowField, {target: {value: '4096'}});
  expect(outputField).toHaveValue('');
  await waitFor(() => expect(outputField).toHaveAttribute('placeholder', '1–4095 Token'));
  fireEvent.change(outputField, {target: {value: '512'}});
  const details = screen.getByRole('region', {name: '模型管理详情'});
  details.scrollTop = 180;
  fireEvent.click(screen.getByRole('button', {name: '保存模型草稿'}));
  expect(await screen.findByRole('button', {name: '管理 新增模型'})).toHaveAttribute('aria-pressed', 'true');
  expect(screen.getByText('草稿已保存。')).toBeInTheDocument();
  expect(screen.getByRole('textbox', {name: '模型展示名称'})).toBe(name);
  expect(details.scrollTop).toBe(180);
  expect(screen.getByLabelText('个人 API 密钥')).toBeEnabled();
  expect(api.executeModelCommand).toHaveBeenCalledExactlyOnceWith(expect.objectContaining({
    kind: 'createDraft',
    request: {
      scope, modelKind: 'PERSONAL', name: '新增模型', settings: {
        planRef: ref('model-plan', 'reviewed-model'), contextWindowTokens: 4096, maxOutputTokens: 512
      }
    }
  }), undefined);
  expect(api.getManagedModel).not.toHaveBeenCalled();
  expect(api.listManagedModels).toHaveBeenCalledTimes(1);
});
