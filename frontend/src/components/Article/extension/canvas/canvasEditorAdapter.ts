/** 文章画布编辑器的本地契约；服务端提交由工作区负责。 */
export interface CanvasEditorView {
  zoom: number;
  panX: number;
  panY: number;
  selection?: Record<string, true>;
  activeTool?: string;
  fingerDrawing?: boolean;
}

export interface CanvasEditorAdapter {
  load(source: string): Promise<void>;

  snapshot(): Promise<string>;

  exportPreview(): Promise<Blob>;

  getView(): CanvasEditorView;

  restoreView(view: CanvasEditorView): void;

  undo(): void;

  redo(): void;

  dispose(): void;
}
