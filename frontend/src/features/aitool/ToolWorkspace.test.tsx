import React from 'react';
import {act, cleanup, fireEvent, render, screen, waitFor, within,} from '@testing-library/react';
import {ConfigProvider} from 'antd';
import {afterEach, beforeEach, describe, expect, it, vi} from 'vitest';
import ToolWorkspace from './ToolWorkspace';
import {detail, scope, tool, toolDetail} from './fixtures.testdata';
import {
  activateToolBinding,
  getTool,
  getToolBinding,
  listActiveToolBindings,
  listToolBindings,
  listTools,
  writeToolBinding,
} from '@/services/arte-ai/tool';

vi.mock('@umijs/max', () => ({request: vi.fn()}));
vi.mock('@/services/arte-ai/tool', async (original) => ({
  ...(await original<typeof import('@/services/arte-ai/tool')>()),
  getTool: vi.fn(),
  activateToolBinding: vi.fn(),
  listActiveToolBindings: vi.fn(),
  getToolBinding: vi.fn(),
  listToolBindings: vi.fn(),
  listTools: vi.fn(),
  writeToolBinding: vi.fn(),
}));
const response = <T, >(data: T) => ({body: {data}}) as never;
const page = <T, >(records: T[]) =>
  response({
    records,
    nextCursor: null,
    scanned: records.length,
    exhausted: true,
  });
const workspace = {
  scope,
  name: '空间',
  state: 0,
  currentRole: 0,
  version: 0,
} as const;
beforeEach(() => {
  sessionStorage.clear();
  vi.clearAllMocks();
  vi.mocked(listTools).mockResolvedValue(page([tool]));
  vi.mocked(listToolBindings).mockResolvedValue(page([detail.binding]));
  vi.mocked(listActiveToolBindings).mockResolvedValue(response([]));
  vi.mocked(getTool).mockResolvedValue(response(toolDetail));
  vi.mocked(getToolBinding).mockResolvedValue(response(detail));
});
afterEach(cleanup);
describe('工具工作区接线', () => {
  it('从润色配置链接进入时直接选中 AI 任务配置 Tab', () => {
    render(<ToolWorkspace userId="user" workspace={workspace} initialAction="polish"/>);
    expect(screen.getByRole('tab', {name: 'AI 任务配置'})).toHaveAttribute('aria-selected', 'true');
  });

  it('配置中启用一个修订，调用入口只选择工具', async () => {
    const revision = {type: 'binding', id: detail.binding.bindingId, version: `r${detail.binding.version}`};
    vi.mocked(activateToolBinding).mockResolvedValue(response({
      tool: tool.tool,
      revision,
      binding: {type: 'binding', id: detail.binding.bindingId, version: `p1-${'a'.repeat(64)}`},
      name: '文本统计',
      version: '1',
    }));
    render(<ToolWorkspace userId="user" workspace={workspace}/>);
    fireEvent.click(screen.getByRole('tab', {name: '我的工具配置'}));
    const activate = await screen.findByRole('button', {name: '设为使用版本'});
    await waitFor(() => expect(activate).toBeEnabled());
    fireEvent.click(activate);
    expect(activateToolBinding).toHaveBeenCalledWith(scope, detail.binding.toolId,
      revision, '0', expect.any(String));
    fireEvent.click(await screen.findByRole('button', {name: '调用工具'}));
    expect(screen.getByLabelText('选择调用工具')).toBeInTheDocument();
    expect(screen.queryByLabelText('调用工具配置')).not.toBeInTheDocument();
  });

  it('从目录准备默认配置后读取本人当前修订，不需要执行接口', async () => {
    vi.mocked(writeToolBinding).mockResolvedValue(
      response({
        delivery: 'APPLIED',
        outcome: 'APPLIED',
        rejection: 'NONE',
        bindingId: detail.binding.bindingId,
        binding: detail.binding,
      }),
    );
    render(<ToolWorkspace userId="user" workspace={workspace} tabBarExtraContent={<button>选择工作空间</button>}/>);
    expect(screen.getByRole('button', {name: '选择工作空间'}).closest('.ant-tabs-extra-content'))
      .toBeInTheDocument();
    const catalog = within(screen.getByRole('region', {name: '工具目录列表'}));
    const editor = within(screen.getByRole('region', {name: '工具目录详情'}));
    const prepare = await editor.findByRole('button', {name: '准备默认配置'});
    expect(catalog.getByRole('button', {name: '查看 文本统计，版本 v1'})).toHaveAttribute('aria-pressed', 'true');
    expect(screen.queryByRole('dialog')).not.toBeInTheDocument();
    fireEvent.click(prepare);
    expect(await screen.findByLabelText('配置名称')).toHaveValue(
      detail.binding.name,
    );
    expect(screen.getByRole('tab', {name: '我的工具配置'})).toHaveAttribute('aria-selected', 'true');
    expect(within(screen.getByRole('dialog')).getByLabelText('配置名称')).toHaveValue(detail.binding.name);
    expect(vi.mocked(writeToolBinding).mock.calls[0][0]).toBe(
      'prepareDefaultBinding',
    );
    expect(JSON.parse(vi.mocked(writeToolBinding).mock.calls[0][1])).toEqual({
      scope,
      tool: tool.tool,
      configuration: {},
    });
    expect(getToolBinding).toHaveBeenCalledWith(
      scope,
      detail.binding.bindingId,
      expect.anything(),
    );
  });
  it('筛选和刷新保留目录配置草稿，切换工具前提示确认', async () => {
    const alternate = {...tool, title: '文本预览', tool: {...tool.tool, id: 'text.preview'}};
    vi.mocked(listTools).mockImplementation(async (_scope, _cursor, _options, filters) =>
      page(filters?.query ? [alternate] : [tool, alternate]));
    render(<ConfigProvider theme={{token: {motion: false}}}>
      <ToolWorkspace userId="user" workspace={workspace}/>
    </ConfigProvider>);
    const catalog = within(screen.getByRole('region', {name: '工具目录列表'}));
    const editor = within(screen.getByRole('region', {name: '工具目录详情'}));
    fireEvent.click(await editor.findByRole('button', {name: '需要补充配置？'}));
    fireEvent.change(editor.getByLabelText('统计说明'), {target: {value: '待保存的说明'}});

    fireEvent.change(catalog.getByRole('textbox', {name: '搜索工具'}), {target: {value: '预览'}});
    fireEvent.click(catalog.getByRole('button', {name: '筛选'}));
    await waitFor(() => expect(catalog.queryByRole('button', {name: '查看 文本统计，版本 v1'})).not.toBeInTheDocument());
    await catalog.findByRole('button', {name: '查看 文本预览，版本 v1'});
    fireEvent.click(catalog.getByRole('button', {name: '刷新'}));
    const nextTool = await catalog.findByRole('button', {name: '查看 文本预览，版本 v1'});
    expect(editor.getByLabelText('统计说明')).toHaveValue('待保存的说明');

    fireEvent.click(nextTool);
    fireEvent.click(await screen.findByRole('button', {name: '继续编辑'}));
    await waitFor(() => expect(screen.queryByRole('button', {name: '继续编辑'})).not.toBeInTheDocument());
    expect(editor.getByLabelText('统计说明')).toHaveValue('待保存的说明');
    fireEvent.click(nextTool);
    fireEvent.click(await screen.findByRole('button', {name: '放弃输入并切换'}));
    expect(await editor.findByRole('heading', {name: '文本预览'})).toBeInTheDocument();
    expect(nextTool).toHaveAttribute('aria-pressed', 'true');
  });
  it('同空间元数据刷新不重置未保存输入，账号清除立即隐藏旧内容', async () => {
    const view = render(<ToolWorkspace userId="user" workspace={workspace}/>);
    fireEvent.click(screen.getByRole('tab', {name: '我的工具配置'}));
    fireEvent.click(await screen.findByRole('button', {name: '管理配置'}));
    const input = await screen.findByLabelText('配置名称');
    fireEvent.change(input, {target: {value: '未保存的草稿'}});
    await act(async () =>
      view.rerender(
        <ToolWorkspace
          userId="user"
          workspace={{
            ...workspace,
            scope: {...scope},
            name: '新名称',
            version: 1,
          }}
        />,
      ),
    );
    expect(input).toHaveValue('未保存的草稿');
    expect(getToolBinding).toHaveBeenCalledTimes(1);
    act(() =>
      window.dispatchEvent(
        new CustomEvent('arte-account-session-cleared', {detail: 'user'}),
      ),
    );
    await waitFor(() =>
      expect(screen.queryByLabelText('配置名称')).not.toBeInTheDocument(),
    );
    expect(screen.getByText(/账号会话已变化/)).toBeInTheDocument();
  });
});
