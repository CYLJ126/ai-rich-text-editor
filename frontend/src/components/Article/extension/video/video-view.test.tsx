import {fireEvent, render, screen, waitFor} from '@testing-library/react';
import type {ReactNodeViewProps} from '@tiptap/react';
import type {HTMLAttributes, ReactNode} from 'react';
import {describe, expect, it, vi} from 'vitest';
import {ArticleEditorMode} from '../articleEditorMode';
import {resolveVideoSource} from '@/components/Video/resolveVideoSource';
import {VideoView} from './video-view';

vi.mock('@tiptap/react', () => ({
  NodeViewWrapper: ({children, ...props}: HTMLAttributes<HTMLDivElement>) => (
    <div data-node-view-wrapper="" {...props}>
      {children as ReactNode}
    </div>
  ),
}));
vi.mock('@/components/Article/stores/editorStore', () => ({
  useEditorStore: (selector: (state: {operationMode: string}) => unknown) =>
    selector({operationMode: 'edit'}),
}));
vi.mock('@/components/Video', () => ({
  VideoPlayer: () => <div data-testid="video-player" />,
  resolveVideoSource,
}));
vi.mock('./video-input-dialog', () => ({
  DEFAULT_VIDEO_ATTRIBUTES: {widthPercent: 100},
  VideoInputDialog: () => null,
}));

describe('VideoView resizing', () => {
  it('shows a tooltip and commits the resized width when pointer dragging ends', async () => {
    const updateAttributes = vi.fn();
    const {container} = render(
      <VideoView
        {...({
          node: {
            attrs: {
              src: 'https://cdn.example.com/video.mp4',
              widthPercent: 80,
            },
          },
          updateAttributes,
          deleteNode: vi.fn(),
        } as unknown as ReactNodeViewProps)}
      />,
    );
    const wrapper = container.querySelector<HTMLElement>(
      '[data-node-view-wrapper]',
    );
    const handle = screen.getByRole('button', {
      name: '拖动右下角调整视频大小',
    });
    expect(handle).not.toHaveAttribute('title');
    fireEvent.mouseEnter(handle);
    expect(await screen.findByRole('tooltip')).toHaveTextContent('拖动右下角调整视频大小');
    fireEvent.mouseLeave(handle);

    expect(
      screen.getAllByRole('button', {name: /拖动.*角调整视频大小/}),
    ).toHaveLength(4);
    expect(wrapper).not.toBeNull();
    if (!wrapper) return;

    wrapper.getBoundingClientRect = () =>
      ({width: 800}) as DOMRect;
    container.getBoundingClientRect = () =>
      ({width: 1000}) as DOMRect;
    handle.setPointerCapture = vi.fn();

    fireEvent.pointerDown(handle, {pointerId: 1, clientX: 800});
    fireEvent.pointerMove(handle, {pointerId: 1, clientX: 600});

    expect(wrapper).toHaveStyle({width: '60%'});

    fireEvent.pointerUp(handle, {pointerId: 1, clientX: 600});
    expect(updateAttributes).toHaveBeenCalledWith({widthPercent: 60});
  });
});

it('在只读模式下打开外部视频并下载直链文件', async () => {
  const directSrc = 'https://cdn.example.com/video.mp4';
  const platformSrc = 'https://www.bilibili.com/video/BV1xx411c7mD';
  const open = vi.spyOn(window, 'open').mockReturnValue(null);
  const downloaded: Array<{ href: string; name: string }> = [];
  const click = vi.spyOn(HTMLAnchorElement.prototype, 'click').mockImplementation(function (this: HTMLAnchorElement) {
    downloaded.push({href: this.href, name: this.download});
  });
  const load = vi.spyOn(globalThis, 'fetch').mockResolvedValue(new Response('video', {
    headers: {'Content-Type': 'video/mp4'},
  }));
  const createUrl = vi.spyOn(URL, 'createObjectURL').mockReturnValue('blob:remote-video');
  const renderVideo = (src: string) => <ArticleEditorMode.Provider value={false}>
    <VideoView {...({node: {attrs: {src}}} as unknown as ReactNodeViewProps)}/>
  </ArticleEditorMode.Provider>;
  try {
    const {rerender} = render(renderVideo(directSrc));
    fireEvent.click(screen.getByRole('button', {name: '在新标签页打开原视频'}));
    expect(open).toHaveBeenLastCalledWith(directSrc, '_blank', 'noopener,noreferrer');
    fireEvent.click(screen.getByRole('button', {name: '下载视频'}));
    await waitFor(() => expect(downloaded).toEqual([{href: 'blob:remote-video', name: 'video.mp4'}]));
    expect(load).toHaveBeenCalledWith(directSrc, {credentials: 'same-origin'});
    expect(createUrl).toHaveBeenCalledWith(expect.objectContaining({type: 'video/mp4'}));

    rerender(renderVideo(platformSrc));
    expect(screen.queryByRole('button', {name: '下载视频'})).not.toBeInTheDocument();
    fireEvent.click(screen.getByRole('button', {name: '在新标签页打开原视频'}));
    expect(open).toHaveBeenLastCalledWith(platformSrc, '_blank', 'noopener,noreferrer');
  } finally {
    createUrl.mockRestore();
    load.mockRestore();
    click.mockRestore();
    open.mockRestore();
  }
});
