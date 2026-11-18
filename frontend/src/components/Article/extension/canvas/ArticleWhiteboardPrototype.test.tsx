import {act, cleanup, fireEvent, render, screen, waitFor} from '@testing-library/react';
import {afterEach, beforeEach, describe, expect, it, vi} from 'vitest';
import {ArticleWhiteboardPrototype} from './ArticleWhiteboardPrototype';
import {emptyWhiteboard} from './whiteboardPrototype';

const mocks = vi.hoisted(() => ({store: vi.fn(), download: vi.fn(), confirm: vi.fn(), document: undefined as unknown}));
vi.mock('./whiteboardPrototype', async original => ({
  ...await original<typeof import('./whiteboardPrototype')>(),
  whiteboardDraft: mocks.store
}));
vi.mock('./articleCanvasRecovery', () => ({saveCanvasFile: mocks.download}));
vi.mock('antd', () => ({
  Button: ({children, ...props}: any) => <button {...props}>{children}</button>,
  Space: ({children}: any) => <div>{children}</div>,
  Alert: ({title}: any) => <div role="alert">{title}</div>,
  Switch: ({checked, onChange}: any) => <input type="checkbox" checked={checked}
                                               onChange={event => onChange(event.target.checked)}/>,
  Modal: {confirm: mocks.confirm},
}));
vi.mock('./ArticleWhiteboardEditor', async () => {
  const React = await import('react');
  return {
    ArticleWhiteboardEditor: React.forwardRef(function Fixture(props: any, ref) {
      React.useImperativeHandle(ref, () => ({
        readDraft: () => ({document: mocks.document, view: {zoom: 1, panX: 0, panY: 0}}),
        snapshot: async () => JSON.stringify(mocks.document),
      }));
      React.useEffect(() => {
        props.onReady();
      }, []);
      return <button onClick={props.onChange}>画一笔</button>;
    })
  };
});

beforeEach(() => {
  mocks.store.mockReset().mockImplementation(async (_key, value) => value);
  mocks.download.mockReset();
  mocks.confirm.mockReset();
  mocks.document = emptyWhiteboard();
});
afterEach(cleanup);

async function open() {
  const onClose = vi.fn();
  render(<ArticleWhiteboardPrototype draftKey="user/tenant/workspace/article" preferenceKey="finger-user"
                                     onClose={onClose}/>);
  await screen.findByText('画一笔');
  return onClose;
}

describe('手绘白板原型恢复和退出保护', () => {
  it('连续变更合并到一次本机写入，状态明确不表示文章已保存', async () => {
    await open();
    for (let i = 0; i < 20; i++) fireEvent.click(screen.getByText('画一笔'));
    await waitFor(() => expect(mocks.store.mock.calls.filter(call => !!call[1])).toHaveLength(1));
    expect(screen.getByRole('status')).toHaveTextContent('尚未保存到文章');
    expect(mocks.store.mock.calls[1][0]).toBe('user/tenant/workspace/article');
  });

  it('本机写入失败时不直接退出，下载后才退出', async () => {
    const onClose = await open();
    mocks.store.mockRejectedValue(new Error('QuotaExceededError'));
    fireEvent.click(screen.getByText('返回文章'));
    await waitFor(() => expect(mocks.confirm).toHaveBeenCalledOnce());
    expect(onClose).not.toHaveBeenCalled();
    expect(screen.getByRole('alert')).toHaveTextContent('本机草稿保存失败');
    await act(async () => {
      await mocks.confirm.mock.calls[0][0].onOk();
    });
    expect(mocks.download).toHaveBeenCalledWith(expect.any(Blob), '手绘白板.excalidraw');
    expect(onClose).toHaveBeenCalledOnce();
  });

  it('本机读取失败时保持原记录，仍提供源文件下载', async () => {
    mocks.store.mockRejectedValue(new Error('SecurityError'));
    await open();
    fireEvent.click(screen.getByText('画一笔'));
    await new Promise(resolve => setTimeout(resolve, 300));
    expect(mocks.store.mock.calls.filter(call => !!call[1])).toHaveLength(0);
    expect(screen.getByRole('alert')).toHaveTextContent('不覆盖本机记录');
    fireEvent.click(screen.getByText('下载原生文件'));
    await waitFor(() => expect(mocks.download).toHaveBeenCalledOnce());
  });

  it('退出前写入最新快照而非等待节流定时器', async () => {
    const onClose = await open();
    fireEvent.click(screen.getByText('画一笔'));
    fireEvent.click(screen.getByText('返回文章'));
    await waitFor(() => expect(onClose).toHaveBeenCalledOnce());
    expect(mocks.store.mock.calls.some(call => call[1]?.document === mocks.document)).toBe(true);
  });
});
