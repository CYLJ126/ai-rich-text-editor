import React from 'react';
import {act, cleanup, fireEvent, render, screen} from '@testing-library/react';
import {afterEach, expect, it, vi} from 'vitest';
import {ChatComposer, TurnSelectors} from './ChatComposer';

afterEach(() => {
  cleanup();
  vi.unstubAllGlobals();
});

it('limits the whole composer to 40% of the chat height as the panel resizes', () => {
  const observers: { callback: ResizeObserverCallback; targets: Element[] }[] = [];
  vi.stubGlobal('ResizeObserver', class {
    entry: { callback: ResizeObserverCallback; targets: Element[] };

    constructor(callback: ResizeObserverCallback) {
      this.entry = {callback, targets: []};
      observers.push(this.entry);
    }

    observe(target: Element) {
      this.entry.targets.push(target);
    }

    unobserve() {
    }

    disconnect() {
    }
  });
  const {container} = render(<div className="ainew-chat"><ChatComposer inputRef={null} value="test"
                                                                       onChange={() => undefined} blocked={false}
                                                                       busy={false} reason="" onSend={() => undefined}/>
  </div>);
  const chat = container.querySelector('.ainew-chat') as HTMLElement;
  const composer = container.querySelector('.ainew-composer') as HTMLElement;
  const textAreaContainer = container.querySelector('.ainew-composer-text') as HTMLElement;
  let height = 1000;
  Object.defineProperty(chat, 'clientHeight', {configurable: true, get: () => height});
  Object.defineProperty(composer, 'offsetHeight', {configurable: true, value: 200});
  Object.defineProperty(textAreaContainer, 'offsetHeight', {configurable: true, value: 120});
  const observer = observers.find(item => item.targets.includes(chat));
  expect(observer).toBeDefined();
  const notify = () => observer!.callback([], {} as ResizeObserver);
  act(notify);
  expect(screen.getByLabelText('输入问题')).toHaveStyle({maxHeight: '320px'});
  height = 600;
  act(notify);
  expect(screen.getByLabelText('输入问题')).toHaveStyle({maxHeight: '160px'});
  expect(screen.getByLabelText('输入问题')).toHaveClass('tiny-scrollbar');
});

it('highlights only assistant and tool selections that actually resolve to a value', () => {
  const props = {
    state: {draft: {assistant: {mode: 'INHERIT', values: []}, tools: {mode: 'INHERIT', values: []}}, patch: vi.fn()},
    defaults: {assistant: null, tools: []},
    disabled: false,
    directory: {
      assistants: [], tools: [], loading: false, issue: '', open: vi.fn(), retry: vi.fn(),
      assistantName: () => '助手', toolName: () => '工具'
    },
    onToolsSettings: vi.fn(),
  } as unknown as React.ComponentProps<typeof TurnSelectors>;
  const view = render(<TurnSelectors {...props}/>);
  const assistant = () => screen.getByRole('combobox', {name: '助手使用方式'}).closest('.ant-select');
  const tools = () => screen.getByRole('button', {name: '工具使用方式'});
  expect(assistant()).not.toHaveClass('ainew-composer-choice');
  expect(tools()).not.toHaveClass('ainew-tool-selector-active');
  expect(assistant()).toHaveClass('ainew-composer-empty');
  expect(assistant()?.querySelector('.ant-select-suffix')).toBeNull();
  expect(tools().querySelector('.anticon-down')).toBeNull();
  view.rerender(<TurnSelectors {...props} defaults={{
    assistant: {type: 'chat-profile', id: 'a', version: 'r1'},
    tools: [{type: 'binding', id: 't', version: 'r1'}]
  }}/>);
  expect(assistant()).toHaveClass('ainew-composer-choice');
  expect(tools()).toHaveClass('ainew-tool-selector-active');
  expect(assistant()).not.toHaveClass('ainew-composer-empty');
  view.rerender(<TurnSelectors {...props} state={{
    ...props.state,
    draft: {...props.state.draft, assistant: {mode: 'NONE', values: []}, tools: {mode: 'NONE', values: []}}
  }}/>);
  expect(assistant()).not.toHaveClass('ainew-composer-choice');
  expect(tools()).not.toHaveClass('ainew-tool-selector-active');
});

it('selects an assistant and multiple tools through one control per type', async () => {
  const assistant = {type: 'chat-profile' as const, id: 'writer', version: 'r1'};
  const inheritedTool = {type: 'binding' as const, id: 'tool-a', version: 'r1'};
  const otherTool = {type: 'binding' as const, id: 'tool-b', version: 'r1'};
  const updated = vi.fn();
  const settings = vi.fn();

  function Example() {
    const [draft, setDraft] = React.useState({
      assistant: {mode: 'INHERIT' as 'INHERIT' | 'NONE' | 'OVERRIDE', values: [] as typeof assistant[]},
      tools: {mode: 'INHERIT' as 'INHERIT' | 'NONE' | 'OVERRIDE', values: [] as typeof inheritedTool[]},
    });
    const state = {
      draft, patch: (change: Partial<typeof draft>) => {
        updated(change);
        setDraft(value => ({...value, ...change}));
      }
    };
    const directory = {
      assistants: [{chatProfile: assistant}],
      tools: [{bindingId: 'tool-a', version: 1}, {bindingId: 'tool-b', version: 1}],
      loading: false,
      issue: '',
      open: vi.fn(),
      retry: vi.fn(),
      assistantName: () => '文章改写助手',
      toolName: (ref: typeof inheritedTool) => ref.id === 'tool-a' ? '工具甲' : '工具乙',
    } as unknown as React.ComponentProps<typeof TurnSelectors>['directory'];
    return <TurnSelectors state={state as unknown as React.ComponentProps<typeof TurnSelectors>['state']}
                          defaults={{assistant: null, tools: [inheritedTool]}} directory={directory} disabled={false}
                          onToolsSettings={settings}/>;
  }

  render(<Example/>);
  fireEvent.mouseDown(screen.getByRole('combobox', {name: '助手使用方式'}));
  fireEvent.click(await screen.findByText('文章改写助手'));
  expect(updated).toHaveBeenLastCalledWith({assistant: {mode: 'OVERRIDE', values: [assistant]}});
  expect(screen.getByText('助手 · 文章改写助手')).toBeVisible();
  expect(screen.queryByRole('combobox', {name: '本轮助手'})).not.toBeInTheDocument();

  fireEvent.click(screen.getByRole('button', {name: '工具使用方式'}));
  expect(screen.getByRole('checkbox', {name: '工具甲'})).toBeChecked();
  fireEvent.click(screen.getByRole('checkbox', {name: '工具乙'}));
  expect(updated).toHaveBeenLastCalledWith({
    tools: {mode: 'OVERRIDE', values: [inheritedTool, otherTool]},
    toolSettings: undefined
  });
  expect(screen.getByRole('checkbox', {name: '工具甲'})).toBeChecked();
  expect(screen.getByRole('checkbox', {name: '工具乙'})).toBeChecked();
  fireEvent.click(screen.getByRole('button', {name: '工具费用与限制'}));
  expect(settings).toHaveBeenCalledOnce();
  fireEvent.click(screen.getByRole('button', {name: '工具使用方式'}));
  fireEvent.click(screen.getByRole('checkbox', {name: '工具甲'}));
  expect(updated).toHaveBeenLastCalledWith({tools: {mode: 'OVERRIDE', values: [otherTool]}, toolSettings: undefined});
  fireEvent.click(screen.getByRole('checkbox', {name: '工具乙'}));
  expect(updated).toHaveBeenLastCalledWith({tools: {mode: 'NONE', values: []}, toolSettings: undefined});
  fireEvent.click(screen.getByRole('button', {name: '沿用会话配置'}));
  expect(updated).toHaveBeenLastCalledWith({tools: {mode: 'INHERIT', values: []}, toolSettings: undefined});
});

it.each([false, true])('keeps status outside the composer flow and retains recovery actions in compact=%s', compact => {
  const props = {
    inputRef: null,
    value: '问题',
    onChange: vi.fn(),
    blocked: true,
    busy: false,
    onSend: vi.fn(),
    scrollActions: compact
  };
  const recover = vi.fn();
  const view = render(<ChatComposer {...props} reason=""/>);
  const input = screen.getByLabelText('输入问题');
  const parent = input.parentElement;
  expect(view.container.querySelector('.ainew-composer-status')).toBeNull();
  view.rerender(<ChatComposer {...props} reason="原消息待确认。" statusItems={['历史读取失败。']}
                              statusDetails={<button onClick={recover}>继续原发送</button>}/>);
  expect(screen.getByLabelText('输入问题').parentElement).toBe(parent);
  const status = view.container.querySelector('.ainew-composer-status');
  expect(status?.parentElement).toHaveClass('ainew-composer');
  expect(screen.queryByRole('button', {name: '继续原发送'})).not.toBeInTheDocument();
  fireEvent.click(screen.getByRole('button', {name: '还有 1 项'}));
  fireEvent.click(screen.getByRole('button', {name: '继续原发送'}));
  expect(recover).toHaveBeenCalledOnce();
  view.rerender(<ChatComposer {...props} reason=""/>);
  expect(view.container.querySelector('.ainew-composer-status')).toBeNull();
  expect(screen.getByLabelText('输入问题').parentElement).toBe(parent);
});

it.each([false, true])('closes details on outside clicks and typing without dismissing the status in compact=%s', compact => {
  const props = {
    inputRef: null,
    value: '问题',
    onChange: vi.fn(),
    blocked: true,
    busy: false,
    onSend: vi.fn(),
    scrollActions: compact
  };
  const recover = vi.fn();
  const details = <button onClick={recover}>继续原发送</button>;
  const view = render(<ChatComposer {...props} reason="原消息待确认。" hasStatusDetails statusDetails={details}/>);
  fireEvent.click(screen.getByRole('button', {name: '查看详情'}));
  fireEvent.click(screen.getByRole('button', {name: '继续原发送'}));
  expect(recover).toHaveBeenCalledOnce();
  expect(screen.getByRole('button', {name: '继续原发送'})).toBeVisible();
  fireEvent.click(document.body);
  expect(screen.queryByRole('button', {name: '继续原发送'})).not.toBeInTheDocument();
  expect(screen.getByText('原消息待确认。')).toBeVisible();
  fireEvent.click(screen.getByRole('button', {name: '查看详情'}));
  fireEvent.change(screen.getByLabelText('输入问题'), {target: {value: '新的输入'}});
  expect(props.onChange).toHaveBeenCalledWith('新的输入');
  expect(screen.queryByRole('button', {name: '继续原发送'})).not.toBeInTheDocument();
  expect(screen.getByText('原消息待确认。')).toBeVisible();
  fireEvent.click(screen.getByRole('button', {name: '查看详情'}));
  view.rerender(<ChatComposer {...props} reason=""/>);
  expect(view.container.querySelector('.ainew-composer-status')).toBeNull();
});

it('does not show details for a single status with no additional content or actions', () => {
  render(<ChatComposer inputRef={null} value="" onChange={vi.fn()} blocked busy={false} onSend={vi.fn()}
                       reason="本轮文本超过模型输入字节上限。" statusDetails={<></>}/>);
  expect(screen.getByText('本轮文本超过模型输入字节上限。')).toBeVisible();
  expect(screen.queryByRole('button', {name: '查看详情'})).not.toBeInTheDocument();
});
