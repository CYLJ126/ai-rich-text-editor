import React from 'react';
import {cleanup, fireEvent, render, screen, waitFor, within} from '@testing-library/react';
import {afterEach, beforeEach, expect, it, vi} from 'vitest';
import * as api from '@/services/platform/ai';
import WorkspaceAiGovernanceEditor from './WorkspaceAiGovernanceEditor';
import ConfigurationBoundary, {useConfigurationNavigation} from '@/features/configuration/ConfigurationBoundary';
import {AiApiError} from '@/services/arte-ai';

vi.mock('@umijs/max', () => ({
  request: vi.fn(), history: {
    block: vi.fn(() => () => {
    })
  }
}));
vi.mock('@/services/platform/ai', async (original) => ({
  ...(await original<typeof import('@/services/platform/ai')>()),
  getWorkspaceAi: vi.fn(),
  getWorkspaceBudgetRules: vi.fn(),
  getTenantBudgetCaps: vi.fn(), updateTenantBudgetCaps: vi.fn(),
  listWorkspaceBudgetRateOptions: vi.fn(),
  prepareWorkspaceAi: vi.fn(),
  updateWorkspaceBudgetRules: vi.fn(),
  updateWorkspaceAi: vi.fn(),
}));
const scope = {tenantId: 'tenant', workspaceId: 'space'};
const context = {userId: 'user', scope};
const binding = {type: 'binding', id: 'model', version: 'v1'};
const rate = {type: 'rate', id: 'price', version: 'v1'};
const preset = {enabled: true, bindings: [binding], budgets: [{rate, limit: {amount: '100', currency: 'CNY'}}]};
const view: api.WorkspaceAiView = {
  mode: 'DATABASE',
  configuration: {scope, enabled: true, models: [{resourceId: 'resource', binding}], templateVersion: 1, version: 0},
  workspaceVersion: 2,
  canManage: true,
  needsImport: false,
  templateVersion: 1,
  defaults: preset,
  models: [{
    resourceId: 'resource',
    kind: 'PERSONAL',
    enabled: true,
    binding,
    name: 'Model',
    connection: {type: 'connection', id: 'connection', version: 'v1'},
    rate
  }]
};
const rateOption: api.BudgetRateOption = {
  rate,
  kind: 'MODEL',
  currency: 'CNY',
  configured: true,
  inputPerMillion: '0.001',
  outputPerMillion: '0.004',
  toolPerCall: null
};
const ratePage: api.BudgetRatePage = {
  scope, workspaceVersion: 2, ruleVersion: 0, catalogVersion: 1, items: [rateOption], nextCursor: null
};
const response = <T, >(data: T) => ({httpStatus: 200, body: {success: true as const, code: '200', desc: 'OK', data}});
beforeEach(() => {
  vi.resetAllMocks();
  sessionStorage.clear();
  vi.mocked(api.getWorkspaceAi).mockResolvedValue(response(view));
  vi.mocked(api.getTenantBudgetCaps).mockRejectedValue(new AiApiError(403, {}));
  vi.mocked(api.getWorkspaceBudgetRules).mockResolvedValue(response({
    scope, configuration: {scope, rules: preset.budgets, version: 0}, workspaceVersion: 2,
    canManage: true, canRaiseBudget: false, approvedCaps: preset.budgets
  }));
  vi.mocked(api.listWorkspaceBudgetRateOptions).mockResolvedValue(response(ratePage));
  vi.mocked(api.getWorkspaceAi).mockResolvedValue(response(view));
  vi.mocked(api.updateWorkspaceAi).mockResolvedValue(response({
    operationId: 'operation',
    status: 1,
    delivery: 0,
    value: {...view, workspaceVersion: 3, configuration: {...view.configuration!, version: 1}},
    resultVersion: 1,
    acceptedAt: 'now',
    completedAt: 'now'
  }));
});
afterEach(cleanup);

it('shows a saved unreadable binding version and lets the operator remove it from the draft', async () => {
  vi.mocked(api.getWorkspaceAi).mockResolvedValue(response({...view, models: []}));
  render(<WorkspaceAiGovernanceEditor scope={scope} context={context} onUpdated={vi.fn()}/>);
  const row = await screen.findByRole('row', {name: /当前不可读的已配置模型.*v1 · 当前不可读/});
  fireEvent.click(within(row).getByRole('button', {name: '从草稿移除'}));
  expect(screen.queryByText('v1 · 当前不可读')).not.toBeInTheDocument();
  expect(api.updateWorkspaceAi).not.toHaveBeenCalled();
});

function ChangeTarget({done}: { done: () => void }) {
  const navigation = useConfigurationNavigation();
  return <button type="button" onClick={() => navigation.request(done)}>更换 AI 目标</button>;
}

it('requires explicit budget approval and only discards the draft when leaving', async () => {
  const done = vi.fn();
  render(<ConfigurationBoundary userId={context.userId}>
    <WorkspaceAiGovernanceEditor scope={scope} context={context} onUpdated={vi.fn()}/><ChangeTarget done={done}/>
  </ConfigurationBoundary>);
  fireEvent.change(await screen.findByLabelText('预算额度 price · v1 · CNY'), {target: {value: '40'}});
  fireEvent.click(screen.getByText('更换 AI 目标'));
  expect(screen.getByRole('button', {name: '保存并继续'})).toBeDisabled();
  expect(api.updateWorkspaceBudgetRules).not.toHaveBeenCalled();
  fireEvent.click(screen.getByRole('button', {name: '放弃修改并继续'}));
  await waitFor(() => expect(done).toHaveBeenCalledOnce());
  expect(api.updateWorkspaceBudgetRules).not.toHaveBeenCalled();
  expect(api.updateWorkspaceAi).not.toHaveBeenCalled();
});

it('shows the precise route model and only adds it to the draft on explicit request', async () => {
  const focused = view.models[0];
  const configuration = view.configuration;
  if (!configuration) throw new Error('Missing configuration fixture');
  vi.mocked(api.getWorkspaceAi).mockResolvedValue(response({
    ...view,
    configuration: {...configuration, enabled: false, models: []}
  }));
  render(<WorkspaceAiGovernanceEditor scope={scope} context={context} focusedModel={focused} onUpdated={vi.fn()}/>);
  await screen.findByText('空间 AI 尚未启用。此版本尚未配置在空间中。');
  expect(screen.getByRole('switch', {name: '启用此空间 AI'})).not.toBeChecked();
  expect(api.updateWorkspaceAi).not.toHaveBeenCalled();
  fireEvent.click(screen.getByRole('button', {name: '加入模型草稿'}));
  expect(screen.queryByRole('button', {name: '加入模型草稿'})).not.toBeInTheDocument();
  expect(screen.getByRole('switch', {name: '启用此空间 AI'})).not.toBeChecked();
  expect(api.updateWorkspaceAi).not.toHaveBeenCalled();
  expect(api.updateWorkspaceBudgetRules).not.toHaveBeenCalled();
});
it('keeps a configured stopped version visible and removable but leaves it out of the picker', async () => {
  const stopped = {...view.models[0], versionDisabled: true};
  const next = {...view.models[0], enabled: false, binding: {...binding, version: 'v2'}};
  vi.mocked(api.getWorkspaceAi).mockResolvedValue(response({...view, models: [stopped, next]}));
  render(<WorkspaceAiGovernanceEditor scope={scope} context={context} onUpdated={vi.fn()}/>);
  await screen.findByText('已停用的模型版本无法发起新调用。请移除或选择其他版本。');
  expect(screen.getByText('Model · v1 · 已停用')).toBeInTheDocument();
  fireEvent.mouseDown(screen.getByRole('combobox', {name: '空间可用模型'}));
  await screen.findByText('Model · v2', {selector: '.ant-select-item-option-content'});
  expect(screen.queryByText(/Model · v1/, {selector: '.ant-select-item-option-content'})).not.toBeInTheDocument();
  fireEvent.click(screen.getByRole('button', {name: '从草稿移除'}));
  fireEvent.click(screen.getByRole('button', {name: '保存空间 AI 配置'}));
  await waitFor(() => expect(api.updateWorkspaceAi).toHaveBeenCalledWith(expect.objectContaining({models: []}), expect.any(String)));
});
it('preserves the original operation and CAS fields after network uncertainty and remount', async () => {
  vi.mocked(api.updateWorkspaceAi).mockRejectedValueOnce(new TypeError('network'));
  render(<WorkspaceAiGovernanceEditor scope={scope} context={context} onUpdated={vi.fn()}/>);
  fireEvent.click(await screen.findByRole('button', {name: '保存空间 AI 配置'}));
  await screen.findByText('保存结果待确认，请保留本页并按原操作重试。');
  const original = vi.mocked(api.updateWorkspaceAi).mock.calls[0];
  expect(original[0]).toMatchObject({
    scope,
    expectedWorkspaceVersion: 2,
    expectedVersion: 0,
    enabled: true,
    models: [{resourceId: 'resource', binding}]
  });
  cleanup();
  render(<WorkspaceAiGovernanceEditor scope={scope} context={context} onUpdated={vi.fn()}/>);
  fireEvent.click(await screen.findByRole('button', {name: '重试确认原配置操作'}));
  await waitFor(() => expect(api.updateWorkspaceAi).toHaveBeenCalledTimes(2));
  expect(vi.mocked(api.updateWorkspaceAi).mock.calls[1]).toEqual(original);
});

it('shows scope settings read-only when the server denies management eligibility', async () => {
  vi.mocked(api.getWorkspaceAi).mockResolvedValue(response({...view, canManage: false}));
  render(<WorkspaceAiGovernanceEditor scope={scope} context={context} onUpdated={vi.fn()}/>);
  expect(await screen.findByRole('button', {name: '保存空间 AI 配置'})).toBeDisabled();
  expect(api.updateWorkspaceAi).not.toHaveBeenCalled();
});

it('saves budget rules independently without changing model selections', async () => {
  vi.mocked(api.updateWorkspaceBudgetRules).mockResolvedValue(response({
    operationId: 'rules', status: 1, delivery: 0, acceptedAt: 'now', completedAt: 'now', resultVersion: 1,
    value: {
      scope,
      configuration: {scope, rules: preset.budgets, version: 1},
      workspaceVersion: 3,
      canManage: true,
      canRaiseBudget: false,
      approvedCaps: preset.budgets
    }
  }));
  render(<WorkspaceAiGovernanceEditor scope={scope} context={context} onUpdated={vi.fn()}/>);
  fireEvent.change(await screen.findByLabelText('预算额度 price · v1 · CNY'), {target: {value: '40'}});
  fireEvent.click(screen.getByRole('button', {name: '保存预算规则'}));
  await waitFor(() => expect(api.updateWorkspaceBudgetRules).toHaveBeenCalledTimes(1));
  expect(vi.mocked(api.updateWorkspaceBudgetRules).mock.calls[0][0]).toMatchObject({
    scope, expectedWorkspaceVersion: 2, expectedRuleVersion: 0,
    rules: [{rate, limit: {amount: '40', currency: 'CNY'}}]
  });
  expect(api.updateWorkspaceAi).not.toHaveBeenCalled();
});

it('finds a compact rate label by exact reference and submits the unchanged reference', async () => {
  const tenantRate = {...rate, id: 'reviewed-price', version: `v1-t-${'a'.repeat(64)}`};
  const rulesView = {scope, configuration: {scope, rules: [], version: 0}, workspaceVersion: 2,
    canManage: true, canRaiseBudget: true, approvedCaps: []};
  const current = {...view, models: [{...view.models[0], rate: tenantRate}]};
  const option = {...rateOption, rate: tenantRate, configured: false};
  vi.mocked(api.getWorkspaceAi).mockResolvedValue(response(current));
  vi.mocked(api.getWorkspaceBudgetRules).mockResolvedValue(response(rulesView));
  vi.mocked(api.listWorkspaceBudgetRateOptions).mockResolvedValue(response({...ratePage, items: [option]}));
  vi.mocked(api.getTenantBudgetCaps).mockResolvedValue({approval: {scope, version: 4, rules: []}, rates: [option]});
  vi.mocked(api.updateWorkspaceBudgetRules).mockRejectedValueOnce(new TypeError('response interrupted')).mockResolvedValue(response({
    operationId: 'rules-and-approval', status: 1, delivery: 0, acceptedAt: 'now', completedAt: 'now', resultVersion: 1,
    value: {...rulesView, configuration: {...rulesView.configuration, version: 1}}
  }));
  render(<WorkspaceAiGovernanceEditor scope={scope} context={context} onUpdated={vi.fn()}/>);
  const label = 'price · v1 · CNY';
  const exact = `${tenantRate.id}@${tenantRate.version}`;
  const picker = await screen.findByRole('combobox', {name: '查找预算费率'});
  fireEvent.mouseDown(picker);
  fireEvent.change(picker, {target: {value: exact}});
  const choice = await screen.findByText(label, {selector: '.ant-select-item-option-content'});
  expect(choice.closest('[title]')).toHaveAttribute('title', exact);
  fireEvent.click(choice);
  fireEvent.click(await screen.findByRole('button', {name: '添加规则'}));
  fireEvent.change(screen.getByLabelText(`预算额度 ${label}`), {target: {value: '60'}});
  expect(screen.getByRole('button', {name: '保存预算规则'})).toBeDisabled();
  expect(screen.getByText('空间额度须在批准上限内。')).toBeVisible();
  fireEvent.change(screen.getByLabelText(`租户上限 ${label}`), {target: {value: '100'}});
  fireEvent.click(screen.getByRole('button', {name: '保存预算规则'}));
  await waitFor(() => expect(api.updateWorkspaceBudgetRules).toHaveBeenCalledWith({
    scope, expectedWorkspaceVersion: 2, expectedRuleVersion: 0,
    rules: [{rate: tenantRate, limit: {amount: '60', currency: 'CNY'}}],
    tenantApproval: {expectedVersion: 4, rules: [{rate: tenantRate, limit: {amount: '100', currency: 'CNY'}}]}
  }, expect.any(String)));
  const firstRequest = vi.mocked(api.updateWorkspaceBudgetRules).mock.calls[0];
  await screen.findByText('保存结果待确认，请保留本页并按原操作重试。');
  cleanup();
  render(<WorkspaceAiGovernanceEditor scope={scope} context={context} onUpdated={vi.fn()}/>);
  fireEvent.click(await screen.findByRole('button', {name: '重试确认原配置操作'}));
  await waitFor(() => expect(api.updateWorkspaceBudgetRules).toHaveBeenCalledTimes(2));
  expect(vi.mocked(api.updateWorkspaceBudgetRules).mock.calls[1]).toEqual(firstRequest);
  expect(api.updateTenantBudgetCaps).not.toHaveBeenCalled();
});

it('distinguishes colliding short rate labels and shows prices per image', async () => {
  const imageRate = {...rate, id: 'reviewed-image', version: 'v1'};
  const scopedRate = {...imageRate, version: `v1-t-${'b'.repeat(64)}`};
  const items = [imageRate, scopedRate].map((ref, index) => ({
    ...rateOption, rate: ref, inputPerMillion: null, outputPerMillion: null, perImage: index ? '0.25' : '0.20'
  }));
  vi.mocked(api.getTenantBudgetCaps).mockResolvedValue({approval: {scope, version: 1, rules: []}, rates: items});
  render(<WorkspaceAiGovernanceEditor scope={scope} context={context} approvalOnly onUpdated={vi.fn()}/>);
  const original = await screen.findByRole('row', {name: /image · v1 · CNY/});
  const scoped = screen.getByRole('row', {name: /image · v1 · bbbbbbbb · CNY/});
  expect(within(original).getByText('0.20 CNY / 张')).toBeVisible();
  expect(within(scoped).getByText('0.25 CNY / 张')).toBeVisible();
});

it('keeps a concurrent approval on another rate when explicitly rebasing a budget draft', async () => {
  const other = {...rate, id: 'other-rate'};
  const original = {approval: {scope, version: 0, rules: []}, rates: [rateOption, {...rateOption, rate: other}]};
  const otherApproval = {rate: other, limit: {amount: '50', currency: 'CNY'}};
  vi.mocked(api.getTenantBudgetCaps).mockResolvedValue(original);
  const onUpdated = vi.fn();
  const {rerender} = render(<WorkspaceAiGovernanceEditor scope={scope} context={context} refreshRevision={0} onUpdated={onUpdated}/>);
  fireEvent.change(await screen.findByLabelText('租户上限 price · v1 · CNY'), {target: {value: '100'}});

  vi.mocked(api.getTenantBudgetCaps).mockResolvedValue({...original, approval: {scope, version: 1, rules: [otherApproval]}});
  rerender(<WorkspaceAiGovernanceEditor scope={scope} context={context} refreshRevision={1} onUpdated={onUpdated}/>);
  expect(await screen.findByText('空间配置有更新，暂时无法读取最新版本状态。请重新读取。')).toBeVisible();
  fireEvent.click(screen.getByRole('button', {name: /读取最新版本并保留 AI/}));
  expect(await screen.findByLabelText('租户上限 other-rate · v1 · CNY')).toHaveValue('50');
  expect(screen.getByLabelText('租户上限 price · v1 · CNY')).toHaveValue('100');
  fireEvent.click(screen.getByRole('button', {name: '保存预算规则'}));
  await waitFor(() => expect(api.updateTenantBudgetCaps).toHaveBeenCalledWith({
    scope, expectedVersion: 1, rules: [otherApproval, {rate, limit: {amount: '100', currency: 'CNY'}}]
  }, expect.any(String)));
  expect(api.updateWorkspaceBudgetRules).not.toHaveBeenCalled();
});

it('first preparation is explicit and contains no model or account request', async () => {
  vi.mocked(api.getWorkspaceAi).mockResolvedValue(response({...view, configuration: null}));
  vi.mocked(api.getWorkspaceBudgetRules).mockResolvedValue(response({
    scope,
    configuration: null,
    workspaceVersion: 2,
    canManage: true,
    canRaiseBudget: false,
    approvedCaps: []
  }));
  render(<WorkspaceAiGovernanceEditor scope={scope} context={context} onUpdated={vi.fn()}/>);
  const button = await screen.findByRole('button', {name: '首次准备空间 AI 配置'});
  expect(api.prepareWorkspaceAi).not.toHaveBeenCalled();
  fireEvent.click(button);
  await waitFor(() => expect(api.prepareWorkspaceAi).toHaveBeenCalledTimes(1));
  expect(vi.mocked(api.prepareWorkspaceAi).mock.calls[0][0]).toEqual({
    scope,
    expectedWorkspaceVersion: 2,
    expectedTemplateVersion: 1
  });
  expect(api.updateWorkspaceAi).not.toHaveBeenCalled();
  expect(api.updateWorkspaceBudgetRules).not.toHaveBeenCalled();
});

it('uses one exact rule for two models and reads every rate page before showing associations', async () => {
  const second = {...view.models[0], resourceId: 'second', name: 'Second', binding: {...binding, id: 'second'}};
  const first = view.models[0];
  vi.mocked(api.getWorkspaceAi).mockResolvedValue(response({
    ...view,
    models: [first, second],
    configuration: {
      ...view.configuration!,
      models: [first, second].map(({resourceId, binding}) => ({resourceId, binding}))
    }
  }));
  vi.mocked(api.listWorkspaceBudgetRateOptions).mockResolvedValueOnce(response({
    ...ratePage, items: [{...rateOption, rate: {...rate, version: 'v2'}, configured: false}], nextCursor: 'page-two',
  })).mockResolvedValueOnce(response(ratePage));
  render(<WorkspaceAiGovernanceEditor scope={scope} context={context} onUpdated={vi.fn()}/>);
  const entries = await screen.findAllByRole('button', {name: '配置预算'});
  expect(entries).toHaveLength(2);
  for (const entry of entries) {
    fireEvent.click(entry);
    expect(screen.getByText('（当前定位）')).toHaveFocus();
    expect(screen.getAllByLabelText('预算额度 price · v1 · CNY')).toHaveLength(1);
  }
  expect(api.listWorkspaceBudgetRateOptions).toHaveBeenLastCalledWith(scope, 'page-two', expect.anything());
  const ruleRow = screen.getByLabelText('预算额度 price · v1 · CNY').closest('tr')!;
  expect(within(ruleRow).getByText('Model · v1')).toBeVisible();
  expect(within(ruleRow).getByText('Second · v1')).toBeVisible();
  fireEvent.change(screen.getByLabelText('预算额度 price · v1 · CNY'), {target: {value: '0'}});
  expect(screen.getByLabelText('预算规则变更预览')).toHaveTextContent('100 CNY → 0 CNY。规则额度为零');
  fireEvent.click(screen.getByRole('button', {name: '移除预算规则 price · v1 · CNY'}));
  expect(screen.getByLabelText('预算规则变更预览')).toHaveTextContent('100 CNY → 无规则');
  expect(api.updateWorkspaceAi).not.toHaveBeenCalled();
  expect(api.updateWorkspaceBudgetRules).not.toHaveBeenCalled();
});

it('opens the exact missing rule from a budget link without adding a rule or enabling a model', async () => {
  vi.mocked(api.getWorkspaceBudgetRules).mockResolvedValue(response({
    scope, configuration: {scope, rules: [], version: 0}, workspaceVersion: 2,
    canManage: true, canRaiseBudget: false, approvedCaps: preset.budgets
  }));
  vi.mocked(api.listWorkspaceBudgetRateOptions).mockResolvedValue(response({
    ...ratePage, items: [{...rateOption, configured: false}]
  }));
  render(<WorkspaceAiGovernanceEditor scope={scope} context={context} focusedModel={view.models[0]}
                                      focusBudget onUpdated={vi.fn()}/>);
  expect(await screen.findByText('（当前定位）')).toHaveFocus();
  expect(screen.getByText('缺少规则')).toBeVisible();
  expect(screen.queryByLabelText('预算额度 price · v1 · CNY')).not.toBeInTheDocument();
  expect(api.updateWorkspaceBudgetRules).not.toHaveBeenCalled();
  expect(api.updateWorkspaceAi).not.toHaveBeenCalled();
});

it('rejects a rate page from a different rule revision without showing incomplete budget links', async () => {
  vi.mocked(api.listWorkspaceBudgetRateOptions).mockResolvedValueOnce(response({
    ...ratePage, items: [], nextCursor: 'next',
  })).mockResolvedValueOnce(response({...ratePage, ruleVersion: 1}));
  render(<WorkspaceAiGovernanceEditor scope={scope} context={context} onUpdated={vi.fn()}/>);
  expect(await screen.findByText('空间 AI 配置读取失败，请重新读取。')).toBeVisible();
  expect(screen.queryByRole('button', {name: '保存预算规则'})).not.toBeInTheDocument();
  expect(screen.queryByText('当前无关联模型')).not.toBeInTheDocument();
});
