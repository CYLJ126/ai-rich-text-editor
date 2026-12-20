import React, {useState} from 'react';
import {cleanup, fireEvent, render, screen, waitFor, within} from '@testing-library/react';
import {afterEach, beforeEach, expect, it, vi} from 'vitest';
import {AiApiError} from '@/services/arte-ai/request';
import * as api from '@/services/platform/modelSharing';
import * as modelApi from '@/services/platform/model';
import * as spaces from '@/services/platform/workspace';
import {sharingAccess, sharingContext, sharingModel, sharingView} from '@root/tests/fixtures/modelSharing';
import ConfigurationBoundary, {useConfigurationNavigation} from '@/features/configuration/ConfigurationBoundary';
import {readSharingOperation, saveSharingOperation} from './modelSharingRecovery';
import ModelSharingManager from './ModelSharingManager';

vi.mock('@umijs/max', async () => {
  const {createMemoryHistory} = await import('@umijs/history');
  return {history: createMemoryHistory(), request: vi.fn()};
});
vi.mock('@/services/platform/modelSharing', async original => ({
  ...await original<typeof import('@/services/platform/modelSharing')>(),
  getModelSharing: vi.fn(),
  getModelAccess: vi.fn(),
  listModelGrants: vi.fn(),
  listTenantModelMembers: vi.fn(),
  executeSharingCommand: vi.fn()
}));
vi.mock('@/services/platform/model', async original => ({
  ...await original<typeof import('@/services/platform/model')>(),
  listManagedModels: vi.fn()
}));
vi.mock('@/services/platform/workspace', async original => ({
  ...await original<typeof import('@/services/platform/workspace')>(),
  browseAccessibleWorkspaces: vi.fn()
}));
const reply = <T, >(data: T) => ({httpStatus: 200, body: {success: true as const, code: '200', desc: 'OK', data}});
let view: api.SharingView;
beforeEach(() => {
  vi.resetAllMocks();
  sessionStorage.clear();
  view = structuredClone(sharingView);
  vi.mocked(modelApi.listManagedModels).mockResolvedValue(reply({records: [sharingModel], nextCursor: null}));
  vi.mocked(spaces.browseAccessibleWorkspaces).mockResolvedValue(reply({
    records: [
      {scope: sharingContext.scope, name: 'Home', state: 0, currentRole: 0, version: 1, defaultWorkspace: true},
      {
        scope: {tenantId: 'tenant', workspaceId: 'target'},
        name: 'Target',
        state: 0,
        currentRole: 0,
        version: 1,
        defaultWorkspace: false
      }], nextCursor: null, exhausted: true
  }));
  vi.mocked(api.getModelSharing).mockImplementation(async () => structuredClone(view));
  vi.mocked(api.getModelAccess).mockResolvedValue(sharingAccess);
  vi.mocked(api.listModelGrants).mockResolvedValue({current: 1, size: 20, total: 0, records: []});
  vi.mocked(api.listTenantModelMembers).mockResolvedValue({
    current: 1,
    size: 100,
    total: 2,
    records: [
      {subjectId: 'bob', displayName: 'Bob Chen', role: 'MEMBER', state: 'ACTIVE'},
      {subjectId: 'legacy-subject', role: 'MEMBER', state: 'ACTIVE'}
    ]
  });
  vi.mocked(api.executeSharingCommand).mockImplementation(async command => {
    if (command.kind === 'create') return {...sharingModel, version: 0, name: command.request.name};
    if (command.kind === 'scopes') view.policy = {
      ...view.policy,
      version: command.request.expectedVersion + 1,
      workspaceIds: command.request.workspaceIds
    };
    if (command.kind === 'consumers') view.policy = {
      ...view.policy,
      version: command.request.expectedVersion + 1,
      credentialVersion: command.request.credentialVersion,
      subjectIds: command.request.subjectIds
    };
    return null;
  });
});
afterEach(cleanup);

async function selectModel() {
  fireEvent.mouseDown(screen.getByRole('combobox', {name: '选择授权模型'}));
  fireEvent.click(await screen.findByText('Tenant model · 租户模型'));
  await screen.findByText(/策略版本 0/);
}

async function selectTarget() {
  fireEvent.mouseDown(screen.getByRole('combobox', {name: '允许使用的空间'}));
  fireEvent.click(await screen.findByText('Target'));
}

it('removes legacy expansion options when the tenant has started cutover', async () => {
  view.mayExpand = false;
  render(<ModelSharingManager context={sharingContext}/>);
  await selectModel();
  expect(screen.getByText('旧租户模型已冻结扩围，可以撤回已有授权。')).toBeInTheDocument();
  fireEvent.mouseDown(screen.getByRole('combobox', {name: '允许使用的空间'}));
  expect(screen.queryByText('Target')).not.toBeInTheDocument();
  expect(screen.getByRole('button', {name: '保存允许使用的空间'})).toBeDisabled();
});

it('keeps creation in the unified manager and recovers an old create with its original key', async () => {
  saveSharingOperation(sharingContext, {
    key: 'original-create', scope: sharingContext.scope, command: {
      kind: 'create', request: {scope: sharingContext.scope, name: 'New tenant model'}
    }
  });
  const created = vi.fn();
  render(<ModelSharingManager context={sharingContext} embedded onCreated={created}/>);
  expect(screen.queryByRole('button', {name: '创建租户私有模型'})).not.toBeInTheDocument();
  expect(api.executeSharingCommand).not.toHaveBeenCalled();
  fireEvent.click(screen.getByRole('button', {name: '重试确认原授权操作'}));
  await waitFor(() => expect(created).toHaveBeenCalledWith(sharingModel.resourceId));
  expect(api.executeSharingCommand).toHaveBeenCalledWith({
    kind: 'create',
    request: {scope: sharingContext.scope, name: 'New tenant model'}
  }, 'original-create');
});
it('saves allowed spaces without implicitly approving model actions or credential consumers', async () => {
  render(<ModelSharingManager context={sharingContext}/>);
  await selectModel();
  await selectTarget();
  fireEvent.click(screen.getByRole('button', {name: '保存允许使用的空间'}));
  await screen.findByText('操作已确认保存，已读取当前权限和版本。');
  expect(api.executeSharingCommand).toHaveBeenCalledWith({
    kind: 'scopes',
    request: {
      scope: sharingContext.scope,
      resourceId: sharingModel.resourceId,
      expectedVersion: 0,
      workspaceIds: ['home', 'target']
    }
  }, expect.any(String));
  expect(api.executeSharingCommand).toHaveBeenCalledTimes(1);
});
it('approves consumers only against the displayed current tenant credential version', async () => {
  render(<ModelSharingManager context={sharingContext}/>);
  await selectModel();
  fireEvent.mouseDown(screen.getByRole('combobox', {name: '允许使用租户凭据的成员'}));
  fireEvent.click(await screen.findByText('MEMBER · bob'));
  fireEvent.click(screen.getByRole('button', {name: '保存租户凭据用途'}));
  await waitFor(() => expect(api.executeSharingCommand).toHaveBeenCalled());
  expect(api.executeSharingCommand).toHaveBeenCalledWith({
    kind: 'consumers',
    request: {
      scope: sharingContext.scope,
      resourceId: sharingModel.resourceId,
      expectedVersion: 0,
      credentialVersion: 1,
      subjectIds: ['bob']
    }
  }, expect.any(String));
});
it('keeps a conflicted scope draft and requires an explicit fresh read before another save', async () => {
  vi.mocked(api.executeSharingCommand).mockRejectedValueOnce(new AiApiError(409, {code: 'PLATFORM_VERSION_CONFLICT'}));
  render(<ModelSharingManager context={sharingContext}/>);
  await selectModel();
  await selectTarget();
  fireEvent.click(screen.getByRole('button', {name: '保存允许使用的空间'}));
  await screen.findByText('版本已变化，草稿已保留。请重新读取并核对后再明确提交。');
  expect(screen.getByRole('button', {name: '保存允许使用的空间'})).toBeDisabled();
  view.policy.version = 5;
  fireEvent.click(screen.getByRole('button', {name: '重新读取并保留草稿'}));
  await screen.findByText(/策略版本 5/);
  fireEvent.click(screen.getByRole('button', {name: '保存允许使用的空间'}));
  await waitFor(() => expect(api.executeSharingCommand).toHaveBeenCalledTimes(2));
  expect(vi.mocked(api.executeSharingCommand).mock.calls[1][0]).toMatchObject({
    request: {
      expectedVersion: 5,
      workspaceIds: ['home', 'target']
    }
  });
});
it('restores exact original requests and keys without submitting on mount', async () => {
  const command: api.SharingCommand = {
    kind: 'scopes',
    request: {
      scope: sharingContext.scope,
      resourceId: sharingModel.resourceId,
      expectedVersion: 0,
      workspaceIds: ['target']
    }
  };
  saveSharingOperation(sharingContext, {scope: sharingContext.scope, key: 'original', command});
  render(<ModelSharingManager context={sharingContext}/>);
  await screen.findByText(/策略版本 0/);
  expect(api.executeSharingCommand).not.toHaveBeenCalled();
  fireEvent.click(screen.getByRole('button', {name: '重试确认原授权操作'}));
  await waitFor(() => expect(api.executeSharingCommand).toHaveBeenCalledWith(command, 'original'));
});

it.each([false, true])('can leave and restore an uncertain role grant with unsent draft = %s', async withDraft => {
  vi.mocked(api.executeSharingCommand).mockRejectedValueOnce(new TypeError('network'));

  function Pages() {
    const [onModel, setOnModel] = useState(true);
    const navigation = useConfigurationNavigation();
    return <>
      {(onModel || withDraft) && <section hidden={!onModel}>
        <button type="button" onClick={() => navigation.request(() => setOnModel(false))}>去其他页面</button>
        <ModelSharingManager context={sharingContext} model={sharingModel} embedded/>
      </section>}
      {!onModel && <button type="button" onClick={() => setOnModel(true)}>返回模型配置</button>}
    </>;
  }

  render(<ConfigurationBoundary userId={sharingContext.userId}><Pages/></ConfigurationBoundary>);
  const open = await screen.findByRole('button', {name: '配置空间共享'});
  await waitFor(() => expect(open).toBeEnabled());
  const selectedTarget = () => screen.queryByText('Target', {selector: '.ant-select-selection-item-content'});
  if (withDraft) {
    await selectTarget();
    expect(selectedTarget()).toBeInTheDocument();
  }
  fireEvent.click(open);
  fireEvent.click(screen.getByRole('button', {name: '添加规则'}));
  fireEvent.click(within(screen.getByLabelText('共享规则 1 的动作')).getByRole('checkbox', {name: '使用'}));
  fireEvent.click(screen.getByRole('button', {name: '核对变更'}));
  fireEvent.click(screen.getByRole('button', {name: '确认保存'}));
  await screen.findByText('请求结果暂时无法确认，请保留原操作并使用原键重试确认。');
  const original = readSharingOperation(sharingContext).operation;
  expect(original?.command).toMatchObject({
    kind: 'visibility', request: {
      sharedGrants: [{recipient: {kind: 'SPACE_ROLE', role: 'MEMBER'}, actions: ['model:use']}]
    }
  });

  fireEvent.click(screen.getByRole('button', {name: '去其他页面'}));
  fireEvent.click(screen.getByRole('button', {
    name: withDraft ? '放弃修改并继续' : '保留待确认记录并继续'
  }));
  fireEvent.click(await screen.findByRole('button', {name: '返回模型配置'}));
  expect(readSharingOperation(sharingContext).operation).toEqual(original);
  expect(api.executeSharingCommand).toHaveBeenCalledTimes(1);
  await screen.findByText(/策略版本 0/);
  expect(screen.getByRole('button', {name: '保存允许使用的空间'})).toBeDisabled();
  expect(selectedTarget()).not.toBeInTheDocument();
  fireEvent.click(screen.getByRole('button', {name: '重试确认原授权操作'}));
  await screen.findByText('操作已确认保存，已读取当前权限和版本。');
  expect(api.executeSharingCommand).toHaveBeenCalledTimes(2);
  expect(api.executeSharingCommand).toHaveBeenLastCalledWith(original?.command, original?.key);
  expect(readSharingOperation(sharingContext).operation).toBeNull();
});

it('blocks writes before transport when recovery storage fails', async () => {
  render(<ModelSharingManager context={sharingContext}/>);
  await selectModel();
  await selectTarget();
  const write = vi.spyOn(sessionStorage, 'setItem').mockImplementation(() => {
    throw new Error('unavailable');
  });
  try {
    fireEvent.click(screen.getByRole('button', {name: '保存允许使用的空间'}));
    await screen.findByText('恢复记录不可用，已阻止新操作；请保留本页并检查浏览器存储。');
    expect(api.executeSharingCommand).not.toHaveBeenCalled();
  } finally {
    write.mockRestore();
  }
});
it('does not treat personal credential ownership as permission to share its use', async () => {
  view.credential.kind = 'PERSONAL';
  render(<ModelSharingManager context={sharingContext}/>);
  await selectModel();
  expect(screen.getByRole('button', {name: '保存租户凭据用途'})).toBeDisabled();
});
it('keeps responsible-subject credential controls separate from denied ACL management', async () => {
  vi.mocked(api.getModelAccess).mockRejectedValue(new AiApiError(403, {}));
  render(<ModelSharingManager context={sharingContext}/>);
  await selectModel();
  expect(screen.getByRole('combobox', {name: '允许使用租户凭据的成员'})).not.toBeDisabled();
  expect(screen.getByRole('button', {name: '保存允许使用的空间'})).toBeDisabled();
  expect(screen.queryByRole('button', {name: '配置空间共享'})).not.toBeInTheDocument();
});
it('does not reapply an acknowledged operation when only the post-save read failed', async () => {
  vi.mocked(api.getModelSharing).mockResolvedValueOnce(view).mockRejectedValueOnce(new TypeError('network'));
  render(<ModelSharingManager context={sharingContext}/>);
  await selectModel();
  await selectTarget();
  fireEvent.click(screen.getByRole('button', {name: '保存允许使用的空间'}));
  await screen.findByText('操作已确认保存，但最新内容读取失败；只需重新读取，不要重复提交。');
  expect(api.executeSharingCommand).toHaveBeenCalledTimes(1);
  expect(screen.queryByRole('button', {name: '重试确认原授权操作'})).not.toBeInTheDocument();
});

it('shows usernames in the action grant picker and submits the stable subject ID', async () => {
  render(<ModelSharingManager context={sharingContext}/>);
  await selectModel();
  fireEvent.click(screen.getByRole('button', {name: '授权指定成员'}));
  fireEvent.mouseDown(screen.getByRole('combobox', {name: '从租户成员选择接收方'}));
  const member = await screen.findByText('Bob Chen');
  expect(screen.getByRole('option', {name: 'legacy-subject'})).toBeInTheDocument();
  fireEvent.click(member);
  expect(screen.getByTitle('Bob Chen')).toBeInTheDocument();
  expect(screen.getByRole('textbox', {name: '接收成员稳定主体 ID'})).toHaveValue('bob');

  fireEvent.click(screen.getByRole('button', {name: '核对授权'}));
  expect(api.executeSharingCommand).not.toHaveBeenCalled();
  fireEvent.click(await screen.findByRole('button', {name: '确认授权'}));
  await waitFor(() => expect(api.executeSharingCommand).toHaveBeenCalledWith({
    kind: 'grant',
    request: {
      target: {scope: sharingContext.scope, resourceType: 'model', resourceId: sharingModel.resourceId},
      expectedAclVersion: sharingAccess.aclVersion,
      recipient: {kind: 'SUBJECT', subjectId: 'bob'},
      actions: ['model:read', 'model:use']
    }
  }, expect.any(String)));
});

it('loads tenant scope and consumer settings immediately from the embedded selected resource', async () => {
  render(<ModelSharingManager context={sharingContext} model={sharingModel} embedded/>);
  expect(await screen.findByRole('combobox', {name: '允许使用的空间'})).toBeInTheDocument();
  expect(api.getModelSharing).toHaveBeenCalledWith(sharingContext.scope, sharingModel.resourceId, expect.anything());
  expect(modelApi.listManagedModels).not.toHaveBeenCalled();
  expect(screen.queryByRole('combobox', {name: '选择授权模型'})).not.toBeInTheDocument();
});

it('shows saved rules and submits the complete sharing draft when changing only one role', async () => {
  const scope = {...sharingContext.scope, workspaceId: 'target'};
  const expiry = '2040-01-01T00:00:00Z';
  const rule = (id: string, role: 'MEMBER' | 'GUEST', action: 'model:read' | 'model:use', expiresAt: string | null) => ({
    id, resource: sharingAccess.resource, recipient: {kind: 'SPACE_ROLE' as const, role, scope},
    action, expiresAt, state: 'ACTIVE' as const, source: 'SHARE' as const, version: 0
  });
  const read = rule('member-read', 'MEMBER', 'model:read', null);
  const use = rule('member-use', 'MEMBER', 'model:use', null);
  const guest = rule('guest-read', 'GUEST', 'model:read', expiry);
  const current = {...sharingAccess, visibility: 'SPACE_SHARED' as const, aclVersion: 4};
  vi.mocked(api.getModelAccess).mockResolvedValue({...current, sharedGrants: [read, use, guest]});
  vi.mocked(api.executeSharingCommand).mockImplementation(async () => {
    vi.mocked(api.getModelAccess).mockResolvedValue({...current, aclVersion: 5, sharedGrants: [read, guest]});
    return null;
  });
  const panel = () => <ModelSharingManager context={sharingContext} model={sharingModel} embedded/>;
  const {unmount} = render(panel());
  const summary = await screen.findByRole('region', {name: '空间共享'});
  expect(within(summary).getByText('读取、使用')).toBeVisible();
  expect(within(summary).getByText('空间角色 · 访客')).toBeVisible();
  const open = within(summary).getByRole('button', {name: '配置空间共享'});
  await waitFor(() => expect(open).not.toBeDisabled());
  fireEvent.click(open);
  expect(screen.getByTitle('Target')).toBeVisible();
  expect(screen.getByRole('button', {name: '核对变更'})).toBeDisabled();
  const memberActions = within(screen.getByLabelText('共享规则 1 的动作'));
  expect(memberActions.getByRole('checkbox', {name: '使用'})).toBeChecked();
  fireEvent.click(memberActions.getByRole('checkbox', {name: '使用'}));
  fireEvent.click(screen.getByRole('button', {name: '核对变更'}));
  const diff = screen.getByRole('list', {name: '共享规则变更'});
  expect(diff).toHaveTextContent(/撤销.*成员.*使用/);
  expect(diff).not.toHaveTextContent('访客');
  expect(api.executeSharingCommand).not.toHaveBeenCalled();
  fireEvent.click(screen.getByRole('button', {name: '确认保存'}));
  await screen.findByText('操作已确认保存，已读取当前权限和版本。');
  expect(api.executeSharingCommand).toHaveBeenCalledWith({kind: 'visibility', request: {
    target: {scope, resourceType: 'model', resourceId: sharingModel.resourceId}, expectedAclVersion: 4, visibility: 'SPACE_SHARED',
    sharedGrants: [
      {recipient: {kind: 'SPACE_ROLE', role: 'MEMBER'}, actions: ['model:read']},
      {recipient: {kind: 'SPACE_ROLE', role: 'GUEST'}, actions: ['model:read'], expiresAt: expiry}
    ]
  }}, expect.any(String));
  unmount();
  render(panel());
  const reopen = await screen.findByRole('button', {name: '配置空间共享'});
  await waitFor(() => expect(reopen).not.toBeDisabled());
  fireEvent.click(reopen);
  expect(within(screen.getByLabelText('共享规则 1 的动作')).getByRole('checkbox', {name: '使用'})).not.toBeChecked();
  expect(screen.getByRole('button', {name: '核对变更'})).toBeDisabled();
});

it('previews all revoked rules when replacing sharing with a new target workspace', async () => {
  vi.mocked(api.getModelAccess).mockResolvedValue({...sharingAccess, visibility: 'SPACE_SHARED', aclVersion: 2,
    sharedGrants: [{id: 'home-read', resource: sharingAccess.resource,
      recipient: {kind: 'SPACE_ROLE', role: 'MEMBER', scope: sharingContext.scope}, action: 'model:read',
      expiresAt: null, state: 'ACTIVE', source: 'SHARE', version: 0}]});
  render(<ModelSharingManager context={sharingContext} model={sharingModel} embedded/>);
  const open = await screen.findByRole('button', {name: '配置空间共享'});
  await waitFor(() => expect(open).not.toBeDisabled());
  fireEvent.click(open);
  fireEvent.mouseDown(screen.getByRole('combobox', {name: '授权空间'}));
  fireEvent.click(await screen.findByText('Target', {selector: '.ant-select-item-option-content'}));
  expect(screen.getByText('保存会撤下其他空间的共享规则。')).toBeVisible();
  fireEvent.click(screen.getByRole('button', {name: '添加规则'}));
  fireEvent.click(within(screen.getByLabelText('共享规则 1 的动作')).getByRole('checkbox', {name: '使用'}));
  fireEvent.click(screen.getByRole('button', {name: '核对变更'}));
  const diff = screen.getByRole('list', {name: '共享规则变更'});
  expect(diff).toHaveTextContent(/撤销.*Home.*读取/);
  expect(diff).toHaveTextContent(/新增.*Target.*使用/);
  expect(api.executeSharingCommand).not.toHaveBeenCalled();
});

it('keeps member grants available but disables replacing shared rules if the complete snapshot is missing', async () => {
  vi.mocked(api.getModelAccess).mockResolvedValue({...sharingAccess, visibility: 'SPACE_SHARED'});
  render(<ModelSharingManager context={sharingContext} model={sharingModel} embedded/>);
  await screen.findByText('未读取到完整共享规则，请更新服务端后重读。');
  expect(screen.getByRole('button', {name: '配置空间共享'})).toBeDisabled();
  await waitFor(() => expect(screen.getByRole('button', {name: '授权指定成员'})).toBeEnabled());
  expect(api.executeSharingCommand).not.toHaveBeenCalled();
});
