import React from 'react';
import {ConfigProvider} from 'antd';
import {act, cleanup, fireEvent, render, screen, waitFor} from '@testing-library/react';
import {afterEach, expect, it, vi} from 'vitest';
import {ChatComposer, ChatHistorySelector, TurnSelectors} from './ChatComposer';
import {ChatComposerAttachments} from './ChatComposerAttachments';

afterEach(() => {
  cleanup();
  vi.restoreAllMocks();
  vi.unstubAllGlobals();
});

it('sends an empty text field when a ready image is attached', () => {
  const send = vi.fn();
  const props = {inputRef: null, value: '', onChange: vi.fn(), blocked: false, busy: false, reason: '', onSend: send};
  const view = render(<ChatComposer {...props}/>);
  expect(screen.getByRole('button', {name: '发送'})).toBeDisabled();
  view.rerender(<ChatComposer {...props} hasImageInput/>);
  fireEvent.click(screen.getByRole('button', {name: '发送'}));
  fireEvent.keyDown(screen.getByRole('textbox', {name: '输入问题'}), {key: 'Enter'});
  expect(send).toHaveBeenCalledTimes(2);
});

it.each([false, true])('collapses and restores the composer with draft, controls and stop action in compact=%s', async compact => {
  const stop = vi.fn();

  function Example() {
    const [value, setValue] = React.useState('保留的草稿');
    return <div className="ai-chat"><ChatComposer inputRef={null} value={value} onChange={setValue}
                                                     blocked={false} busy={false} reason="需要处理的状态"
                                                  onSend={vi.fn()} initiallyCompact={compact}
                                                     beforeInput={<button>已引用文章</button>}
                                                     controls={<button>助手配置</button>}
                                                     stop={<button onClick={stop}>停止生成</button>}/></div>;
  }

  const view = render(<Example/>);
  const input = screen.getByRole('textbox', {name: '输入问题'});
  fireEvent.change(input, {target: {value: '更新后的草稿'}});
  const collapse = screen.getByRole('button', {name: '收起输入区'});
  expect(collapse.querySelector('.anticon-down')).toBeInTheDocument();
  fireEvent.click(collapse);
  expect(input).not.toBeVisible();
  expect(screen.queryByRole('button', {name: '已引用文章'})).not.toBeInTheDocument();
  const expand = screen.getByRole('button', {name: '展开输入区'});
  expect(expand).toHaveClass('ai-scroll-button');
  expect(expand.querySelector('.anticon-up')).toBeInTheDocument();
  expect(expand).toHaveAttribute('aria-description', '有待查看的提示：需要处理的状态');
  expect(view.container.querySelector('.ai-composer-collapsed-indicator')).toBeInTheDocument();
  fireEvent.click(screen.getByRole('button', {name: '停止生成'}));
  expect(stop).toHaveBeenCalledOnce();
  fireEvent.click(expand);
  expect(input).toBeVisible();
  expect(input).toHaveValue('更新后的草稿');
  expect(screen.getByRole('button', {name: '已引用文章'})).toBeVisible();
  await waitFor(() => expect(input).toHaveFocus());
});

it('keeps the input height for one and two lines, then grows for a third', async () => {
  vi.spyOn(HTMLElement.prototype, 'scrollHeight', 'get').mockImplementation(function (this: HTMLElement) {
    if (!(this instanceof HTMLTextAreaElement)) return 0;
    const styles = getComputedStyle(this);
    const padding = (parseFloat(styles.paddingTop) || 0) + (parseFloat(styles.paddingBottom) || 0);
    return this.value.split('\n').length * 22 + padding;
  });
  const props = {inputRef: null, onChange: vi.fn(), blocked: false, busy: false, reason: '', onSend: vi.fn()};
  const view = render(<ChatComposer {...props} value="第一行"/>);
  const input = screen.getByRole('textbox', {name: '输入问题'});
  await waitFor(() => expect(parseFloat(input.style.height)).toBeGreaterThan(0));
  const initialHeight = parseFloat(input.style.height);
  view.rerender(<ChatComposer {...props} value={'第一行\n第二行'}/>);
  await waitFor(() => expect(parseFloat(input.style.height)).toBe(initialHeight));
  view.rerender(<ChatComposer {...props} value={'第一行\n第二行\n第三行'}/>);
  await waitFor(() => expect(parseFloat(input.style.height)).toBeGreaterThan(initialHeight));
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
  const {container} = render(<div className="ai-chat"><ChatComposer inputRef={null} value="test"
                                                                       onChange={() => undefined} blocked={false}
                                                                       busy={false} reason="" onSend={() => undefined}/>
  </div>);
  const chat = container.querySelector('.ai-chat') as HTMLElement;
  const composer = container.querySelector('.ai-composer') as HTMLElement;
  const textAreaContainer = container.querySelector('.ai-composer-text') as HTMLElement;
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
  expect(assistant()).not.toHaveClass('ai-composer-choice');
  expect(tools()).not.toHaveClass('ai-tool-selector-active');
  expect(assistant()).toHaveClass('ai-composer-empty');
  expect(assistant()?.querySelector('.ant-select-suffix')).toBeNull();
  expect(tools().querySelector('.anticon-down')).toBeNull();
  expect(assistant()?.querySelector('.anticon-robot')).toHaveAttribute('aria-hidden', 'true');
  expect(tools().querySelector('.anticon-tool')).toHaveAttribute('aria-hidden', 'true');
  view.rerender(<TurnSelectors {...props} defaults={{
    assistant: {type: 'chat-profile', id: 'a', version: 'r1'},
    tools: [{type: 'binding', id: 't', version: 'r1'}]
  }}/>);
  expect(assistant()).toHaveClass('ai-composer-choice');
  expect(tools()).toHaveClass('ai-tool-selector-active');
  expect(assistant()).not.toHaveClass('ai-composer-empty');
  view.rerender(<TurnSelectors {...props} state={{
    ...props.state,
    draft: {...props.state.draft, assistant: {mode: 'NONE', values: []}, tools: {mode: 'NONE', values: []}}
  }}/>);
  expect(assistant()).not.toHaveClass('ai-composer-choice');
  expect(tools()).not.toHaveClass('ai-tool-selector-active');
});

it('keeps non-default history visible in the lower toolbar when the composer narrows', () => {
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
  const state = {
    draft: {historyMode: 'NONE', rewriteSource: undefined},
    patch: vi.fn()
  } as unknown as React.ComponentProps<typeof ChatHistorySelector>['state'];
  const view = render(<ChatComposer inputRef={null} value="" onChange={vi.fn()} blocked={false} busy={false}
                                    reason="" onSend={vi.fn()} initiallyCompact
                                    historyControl={<ChatHistorySelector state={state} disabled={false}/>}
                                    compactPrimary={<button>助手</button>} modelControl={<button>模型</button>}/>);
  const composer = view.container.querySelector('.ai-composer')!;
  const observer = observers.find(item => item.targets.includes(composer));
  expect(observer).toBeDefined();
  act(() => observer!.callback([{contentRect: {width: 320}} as ResizeObserverEntry], {} as ResizeObserver));
  const history = screen.getByRole('combobox', {name: '历史资料使用方式'});
  expect(history.closest('.ai-compose-actions')).not.toBeNull();
  expect(history.closest('.ai-history-control')).toHaveClass('is-nondefault');
  expect(history.closest('.ant-select')?.querySelector('.anticon-clock-circle')).toHaveAttribute('aria-hidden', 'true');
  expect(screen.getByText('不使用历史')).toBeInTheDocument();
  expect(screen.queryByRole('button', {name: '助手'})).not.toBeInTheDocument();
  expect(screen.getByRole('button', {name: '模型'}).closest('.ai-compose-actions')).not.toBeNull();
  expect(screen.getByRole('button', {name: '发送'}).closest('.ai-compose-actions')).not.toBeNull();
  fireEvent.click(screen.getByRole('button', {name: '更多配置'}));
  expect(screen.getByRole('button', {name: '助手'})).toBeInTheDocument();
  expect(screen.getByRole('combobox', {name: '历史资料使用方式'})).toBeInTheDocument();
  act(() => observer!.callback([{contentRect: {width: 260}} as ResizeObserverEntry], {} as ResizeObserver));
  expect(screen.getByRole('combobox', {name: '历史资料使用方式'}).closest('.ai-compose-overflow')).not.toBeNull();
  expect(screen.getByRole('button', {name: '收起输入区'}).closest('.ai-compose-overflow')).not.toBeNull();
  expect(screen.getByRole('button', {name: '发送'}).closest('.ai-compose-send')).not.toBeNull();
});

it('shows selected materials on demand and uses a separate remove action', async () => {
  const onOpenDraftSources = vi.fn();
  const state = {
    draft: {materials: [], rewriteSource: undefined},
    patch: vi.fn()
  } as unknown as NonNullable<React.ComponentProps<typeof ChatComposerAttachments>['state']>;
  const materials = (value: typeof state) => <ConfigProvider theme={{token: {motion: false}}}>
    <ChatComposerAttachments state={value} onOpenDraftSources={onOpenDraftSources}/>
  </ConfigProvider>;
  const view = render(materials(state));
  expect(screen.queryByRole('list', {name: '本轮添加内容'})).not.toBeInTheDocument();
  const material = {
    label: '文章',
    preview: '选区摘录',
    selection: {resourceType: 'article' as const, resourceId: 'a', version: '1'}
  };
  const reference = {label: '参考文章', selection: {resourceType: 'article' as const, resourceId: 'b', version: '2'}};
  view.rerender(materials({...state, draft: {...state.draft, materials: [material, reference]}}));
  expect(screen.getByRole('list', {name: '本轮添加内容'})).toHaveClass('tiny-scrollbar');
  fireEvent.click(screen.getByRole('button', {name: '查看文章 · 文章'}));
  await waitFor(() => expect(screen.getByText('选区摘录')).toBeVisible());
  expect(state.patch).not.toHaveBeenCalled();
  expect(screen.getByRole('button', {name: '查看文章 · 参考文章'})).toBeVisible();
  const openSources = screen.getByRole('button', {name: '在资料引用查看文章 · 参考文章'});
  const remove = screen.getByRole('button', {name: '移除文章 · 参考文章'});
  expect(openSources.nextElementSibling).toBe(remove);
  fireEvent.click(openSources);
  expect(onOpenDraftSources).toHaveBeenCalledOnce();
  expect(state.patch).not.toHaveBeenCalled();
  fireEvent.click(remove);
  expect(state.patch).toHaveBeenCalledWith({materials: [material]});
});

it('keeps the existing history-mode choices when using the lower selector', async () => {
  const patch = vi.fn();
  const state = {
    draft: {historyMode: 'DEFAULT', rewriteSource: undefined},
    patch
  } as unknown as React.ComponentProps<typeof ChatHistorySelector>['state'];
  render(<ChatHistorySelector state={state} disabled={false}/>);
  fireEvent.mouseDown(screen.getByRole('combobox', {name: '历史资料使用方式'}));
  fireEvent.click(await screen.findByText('排除含受管资料的历史'));
  expect(patch).toHaveBeenCalledWith({historyMode: 'EXCLUDE_MANAGED'});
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
    initiallyCompact: compact
  };
  const recover = vi.fn();
  const notice = {message: '会话关联《A》 · 本轮引用《B》', onDismiss: vi.fn()};
  const view = render(<ChatComposer {...props} reason=""/>);
  const input = screen.getByLabelText('输入问题');
  const parent = input.parentElement;
  expect(view.container.querySelector('.ai-composer-status')).toBeNull();
  view.rerender(<ChatComposer {...props} reason="原消息待确认。" statusItems={['历史读取失败。']}
                              articleContextNotice={notice}
                              statusDetails={<button onClick={recover}>继续原发送</button>}/>);
  expect(screen.getByLabelText('输入问题').parentElement).toBe(parent);
  const status = view.container.querySelector('.ai-composer-status');
  expect(status?.parentElement).toHaveClass('ai-composer');
  expect(status).toContainElement(screen.getByText(notice.message));
  expect(screen.queryByRole('button', {name: '继续原发送'})).not.toBeInTheDocument();
  fireEvent.click(screen.getByRole('button', {name: '还有 1 项'}));
  fireEvent.click(screen.getByRole('button', {name: '关闭会话引用提示'}));
  expect(notice.onDismiss).toHaveBeenCalledOnce();
  fireEvent.click(screen.getByRole('button', {name: '继续原发送'}));
  expect(recover).toHaveBeenCalledOnce();
  view.rerender(<ChatComposer {...props} reason=""/>);
  expect(view.container.querySelector('.ai-composer-status')).toBeNull();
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
    initiallyCompact: compact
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
  expect(view.container.querySelector('.ai-composer-status')).toBeNull();
});

it('does not show details for a single status with no additional content or actions', () => {
  render(<ChatComposer inputRef={null} value="" onChange={vi.fn()} blocked busy={false} onSend={vi.fn()}
                       reason="本轮文本超过模型输入字节上限。" statusDetails={<></>}/>);
  expect(screen.getByText('本轮文本超过模型输入字节上限。')).toBeVisible();
  expect(screen.queryByRole('button', {name: '查看详情'})).not.toBeInTheDocument();
});
