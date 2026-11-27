import React from 'react';
import {act, cleanup, render, screen} from '@testing-library/react';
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
  const tools = () => screen.getByRole('combobox', {name: '工具使用方式'}).closest('.ant-select');
  expect(assistant()).not.toHaveClass('ainew-composer-choice');
  expect(tools()).not.toHaveClass('ainew-composer-choice');
  view.rerender(<TurnSelectors {...props} defaults={{
    assistant: {type: 'chat-profile', id: 'a', version: 'r1'},
    tools: [{type: 'binding', id: 't', version: 'r1'}]
  }}/>);
  expect(assistant()).toHaveClass('ainew-composer-choice');
  expect(tools()).toHaveClass('ainew-composer-choice');
  view.rerender(<TurnSelectors {...props} state={{
    ...props.state,
    draft: {...props.state.draft, assistant: {mode: 'NONE', values: []}, tools: {mode: 'NONE', values: []}}
  }}/>);
  expect(assistant()).not.toHaveClass('ainew-composer-choice');
  expect(tools()).not.toHaveClass('ainew-composer-choice');
});
