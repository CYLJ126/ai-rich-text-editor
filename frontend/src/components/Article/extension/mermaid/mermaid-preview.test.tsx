import {act, cleanup, fireEvent, render, screen, waitFor, within} from '@testing-library/react';
import type {JSONContent} from '@tiptap/core';
import Image from '@tiptap/extension-image';
import {EditorContent, useEditor} from '@tiptap/react';
import StarterKit from '@tiptap/starter-kit';
import {afterEach, describe, expect, it, vi} from 'vitest';
import {ArticleEditorMode} from '../articleEditorMode';
import {Mermaid} from './mermaid';

vi.mock('mermaid', () => ({
  default: {
    initialize: vi.fn(),
    render: async (id: string, code: string) => {
      if (code === 'broken') throw new Error('Invalid diagram');
      return {svg: `<svg id="${id}" viewBox="0 0 1400 1000"><text>${code}</text></svg>`};
    },
  },
}));

const openLabel = '全屏查看 Mermaid 图';
const title = 'Mermaid 图表预览';
const figure = (name: string): JSONContent => ({
  type: 'mermaid',
  content: [{type: 'text', text: name}],
});

function Article({editable, content}: { editable: boolean; content: JSONContent[] }) {
  const editor = useEditor({
    editable,
    extensions: [StarterKit, Image, Mermaid.configure({HTMLAttributes: {class: 'mermaid'}})],
    content: {type: 'doc', content},
  });
  return <ArticleEditorMode.Provider value={editable}><EditorContent editor={editor}/></ArticleEditorMode.Provider>;
}

async function openPreview(index = 0) {
  const trigger = await waitFor(() => {
    const button = screen.getAllByRole('button', {name: openLabel})[index];
    expect(button).toBeEnabled();
    expect(button).not.toHaveAttribute('aria-disabled', 'true');
    return button;
  });
  act(() => trigger.focus());
  fireEvent.click(trigger);
  const dialog = await screen.findByRole('dialog', {name: title});
  return {dialog, preview: within(dialog), trigger};
}

async function expectDiagram(preview: ReturnType<typeof within>, name: string) {
  await waitFor(() => {
    const iframe = preview.getByRole('img', {name: title}).querySelector('iframe');
    expect(iframe).toHaveAttribute('sandbox', '');
    expect(iframe).toHaveAttribute('srcdoc', expect.stringContaining(`<text>${name}</text>`));
  });
}

describe('Mermaid full-screen preview', () => {
  afterEach(() => {
    cleanup();
    vi.restoreAllMocks();
  });

  it('starts at the selected read-only diagram, skips images and wraps in article order', async () => {
    render(<Article editable={false} content={[
      figure('first'),
      {type: 'image', attrs: {src: 'https://example.test/photo.png', alt: 'Outside gallery'}},
      {type: 'blockquote', content: [figure('second')]},
      figure('broken'),
    ]}/>);
    expect(screen.queryByRole('button', {name: '编辑 Mermaid 图表'})).toBeNull();
    const {dialog, preview, trigger} = await openPreview(1);
    await expectDiagram(preview, 'second');
    expect(preview.getByText('2 / 3')).toBeInTheDocument();
    const close = preview.getByRole('button', {name: '关闭'});
    act(() => close.focus());
    fireEvent.keyDown(close, {key: 'ArrowRight'});
    expect(await preview.findByText('Invalid diagram')).toBeInTheDocument();
    fireEvent.click(preview.getByRole('button', {name: '下一张 Mermaid 图'}));
    await expectDiagram(preview, 'first');
    expect(preview.getByText('1 / 3')).toBeInTheDocument();
    fireEvent.keyDown(close, {key: 'ArrowRight'});
    await expectDiagram(preview, 'second');
    fireEvent.keyDown(close, {key: 'Escape'});
    await waitFor(() => expect(dialog).not.toBeInTheDocument());
    await waitFor(() => expect(trigger).toHaveFocus());
  });

  it('opens in edit mode and locates the diagram currently being viewed', async () => {
    render(<Article editable content={[figure('first'), figure('second')]}/>);
    const buttons = await waitFor(() => {
      const found = screen.getAllByRole('button', {name: openLabel});
      expect(found).toHaveLength(2);
      return found;
    });
    const secondBlock = buttons[1].closest<HTMLElement>('.node-mermaid');
    if (!secondBlock) throw new Error('Mermaid block was not mounted');
    const scroll = vi.spyOn(secondBlock, 'scrollIntoView').mockImplementation(() => undefined);
    expect(screen.getAllByRole('button', {name: '编辑 Mermaid 图表'})).toHaveLength(2);
    const {preview} = await openPreview();
    fireEvent.click(preview.getByRole('button', {name: '下一张 Mermaid 图'}));
    await expectDiagram(preview, 'second');
    fireEvent.click(preview.getByRole('button', {name: '定位到正文'}));
    await waitFor(() => expect(scroll).toHaveBeenCalledWith({behavior: 'smooth', block: 'center'}));
    expect(buttons[1]).toHaveFocus();
  });

  it('fits a long diagram, zooms around the pointer, pans, and resets with the keyboard', async () => {
    vi.spyOn(HTMLElement.prototype, 'clientWidth', 'get').mockReturnValue(1000);
    vi.spyOn(HTMLElement.prototype, 'clientHeight', 'get').mockReturnValue(600);
    render(<Article editable={false} content={[figure('only')]}/>);
    const {dialog, preview} = await openPreview();
    const graph = await preview.findByRole('img', {name: title});
    const viewport = graph.parentElement;
    if (!viewport) throw new Error('Mermaid viewport was not mounted');
    vi.spyOn(viewport, 'getBoundingClientRect').mockReturnValue(new DOMRect(20, 40, 1000, 600));
    viewport.setPointerCapture = vi.fn();

    const fit = preview.getByRole('button', {name: '适应整图'});
    await waitFor(() => expect(fit).toHaveTextContent('56%'));
    expect(preview.queryByRole('button', {name: '下一张 Mermaid 图'})).toBeNull();
    fireEvent.click(preview.getByRole('button', {name: '适应宽度'}));
    expect(Number.parseFloat(graph.style.width)).toBeCloseTo(960);
    expect((600 - Number.parseFloat(graph.style.height)) / 2 + Number.parseFloat(graph.style.marginTop))
      .toBeCloseTo(20);

    const wheel = new WheelEvent('wheel', {bubbles: true, cancelable: true, deltaY: -100});
    Object.assign(wheel, {clientX: 620, clientY: 340});
    expect(fireEvent(viewport, wheel)).toBe(false);
    const offset = Number.parseFloat(graph.style.marginLeft);
    expect(offset).toBeCloseTo(100 - 100 * Math.exp(0.25));
    fireEvent.pointerDown(viewport, {pointerId: 7, button: 0, clientX: 620, clientY: 340});
    fireEvent.pointerMove(viewport, {pointerId: 7, clientX: 660, clientY: 310});
    fireEvent.pointerUp(viewport, {pointerId: 7});
    expect(Number.parseFloat(graph.style.marginLeft)).toBeCloseTo(offset + 40);

    fireEvent.keyDown(dialog, {key: '0'});
    expect(fit).toHaveTextContent('56%');
    expect(graph.style.marginLeft).toBe('0px');
    fireEvent.keyDown(dialog, {key: '+'});
    expect(fit).toHaveTextContent('67%');
  });
});
