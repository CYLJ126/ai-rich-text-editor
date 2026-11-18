import {articleRandomId} from '@/services/arte-article/browserCrypto';
import ArticleTooltip from '@/components/Article/components/ArticleTooltip';
import {i18nText} from '@/utils/i18n';
import {NodeViewWrapper, type ReactNodeViewProps} from '@tiptap/react';
import {
  BrainCircuitIcon,
  CircleHelpIcon,
  EditIcon,
  GitBranchPlusIcon,
  Maximize2Icon,
  Minimize2Icon,
  NetworkIcon,
  PencilRulerIcon,
  PlusIcon,
  Redo2Icon,
  RotateCcwIcon,
  SaveIcon,
  SparklesIcon,
  Trash2Icon,
  Undo2Icon,
  XIcon,
  ZoomInIcon,
  ZoomOutIcon,
} from 'lucide-react';
import MindElixir, {type MindElixirData, type MindElixirInstance, SIDE, THEME} from 'mind-elixir';
import {useCallback, useContext, useEffect, useLayoutEffect, useMemo, useRef, useState} from 'react';
import {useArticleInfoStore} from '@/components/Article/stores/articleInfoStore';
import {useEditorStore} from '@/components/Article/stores/editorStore';
import {Button} from '@/components/ui/button';
import {Dialog, DialogContent, DialogHeader, DialogTitle,} from '@/components/ui/dialog';
import {useThemeContext} from '@/contexts/ThemeContext';
import {cn} from '@/lib/utils';
import {deleteUploadedFile, readUploadedText, uploadFile, uploadImage,} from '@/services/upload';
import type {CanvasBlockAttrs, CanvasType} from './canvas';
import {MindMapEditor, type MindMapEditorHandle} from './mindmap-editor';
import {CanvasAiDialog} from './canvas-ai-dialog';
import type {ModelConfig} from '@/types/ai.type';
import {ArticleCanvasContext} from './LazyCanvasBlockView';

const DRAWIO_BASE_URL =
  '/drawio/?embed=1&ui=atlas&spin=1&proto=json&saveAndExit=1&noExitBtn=1';

function getDrawioLanguage() {
  const language = navigator.languages?.[0] ?? navigator.language ?? 'zh-CN';
  const normalizedLanguage = language.toLowerCase();

  if (normalizedLanguage.startsWith('zh')) return 'zh';
  return normalizedLanguage.split('-')[0] || 'zh';
}

const canvasMeta: Record<
  CanvasType,
  { description: string; icon: typeof NetworkIcon; label: string }
> = {
  drawio: {
    label: i18nText("app.article.canvas.canvasblockview.9abf51ff"),
    description: i18nText("app.article.canvas.canvasblockview.dc071f65"),
    icon: NetworkIcon,
  },
  mindmap: {
    label: i18nText("app.article.canvas.canvasblockview.9442c76b"),
    description: i18nText("app.article.canvas.canvasblockview.1ed0ebcf"),
    icon: BrainCircuitIcon,
  },
  whiteboard: {
    label: i18nText("app.article.canvas.canvasblockview.2b59a543"),
    description: i18nText("app.article.canvas.canvasblockview.04628a98"),
    icon: PencilRulerIcon,
  },
};

const decodeCanvasData = (value: string) => {
  if (!value) return '';

  try {
    return decodeURIComponent(escape(window.atob(value)));
  } catch {
    return '';
  }
};

function encodeCanvasData(value: string) {
  const bytes = new TextEncoder().encode(value);
  let binary = '';
  for (const byte of bytes) binary += String.fromCharCode(byte);
  return window.btoa(binary);
}

async function svgToFile(svg: string) {
  const blob = svg.startsWith('data:')
    ? await fetch(svg).then((response) => response.blob())
    : new Blob([svg], { type: 'image/svg+xml' });

  return normalizeSvgFile(blob, `drawio-${articleRandomId()}.svg`);
}

async function normalizeSvgFile(blob: Blob, filename: string) {
  const document = new DOMParser().parseFromString(
    await blob.text(),
    'image/svg+xml',
  );
  if (document.querySelector('parsererror'))
    throw new Error(i18nText("app.article.canvas.canvasblockview.614295ff"));
  const root = document.documentElement;
  if (root.tagName.toLowerCase() !== 'svg')
    throw new Error(i18nText("app.article.canvas.canvasblockview.a1370d69"));

  if (!root.hasAttribute('viewBox')) {
    const width = Number.parseFloat(root.getAttribute('width') ?? '');
    const height = Number.parseFloat(root.getAttribute('height') ?? '');
    if (
      !Number.isFinite(width) ||
      !Number.isFinite(height) ||
      width <= 0 ||
      height <= 0
    ) {
      throw new Error(i18nText("app.article.canvas.canvasblockview.e16c9016"));
    }
    root.setAttribute('viewBox', `0 0 ${width} ${height}`);
  }

  const bounds = root.getAttribute('viewBox')!.trim().split(/[\s,]+/).map(Number);
  if (bounds.length !== 4 || !bounds.every(Number.isFinite) || bounds[2] <= 0 || bounds[3] <= 0) {
    throw new Error(i18nText("app.article.canvas.canvasblockview.e16c9016"));
  }
  root.setAttribute('width', String(bounds[2]));
  root.setAttribute('height', String(bounds[3]));
  root.setAttribute('preserveAspectRatio', 'xMidYMid meet');
  const normalizedSvg = new XMLSerializer().serializeToString(root);
  return new File([normalizedSvg], filename, { type: 'image/svg+xml' });
}

function xmlToFile(xml: string) {
  return new File([xml], `drawio-${articleRandomId()}.drawio`, {
    type: 'application/xml',
  });
}

function mindMapToFile(data: MindElixirData) {
  return new File(
    [JSON.stringify(data)],
    `mindmap-${articleRandomId()}.json`,
    {
      type: 'application/json',
    },
  );
}

function mindMapSvgToFile(blob: Blob) {
  return normalizeSvgFile(blob, `mindmap-${articleRandomId()}.svg`);
}

function readMessage(data: unknown): Record<string, any> | undefined {
  if (typeof data === 'object' && data !== null)
    return data as Record<string, any>;
  if (typeof data !== 'string') return undefined;

  try {
    return JSON.parse(data);
  } catch {
    return undefined;
  }
}

function MindMapShortcutGroup({
  title,
  shortcuts,
}: {
  title: string;
  shortcuts: Array<[string, string]>;
}) {
  return (
    <section>
      <h4 className="m-0 mb-3 font-medium">{title}</h4>
      <dl className="m-0 space-y-2">
        {shortcuts.map(([key, description]) => (
          <div key={key} className="flex items-center justify-between gap-4">
            <dt className="text-sm text-slate-600 dark:text-slate-300">
              {description}
            </dt>
            <dd className="m-0 shrink-0 rounded border border-slate-200 bg-slate-50 px-2 py-1 font-mono text-xs dark:border-slate-700 dark:bg-slate-800">
              {key}
            </dd>
          </div>
        ))}
      </dl>
    </section>
  );
}

export function CanvasBlockView({ editor, getPos, node }: ReactNodeViewProps) {
  const articleCanvas = useContext(ArticleCanvasContext);
  const operationMode = useEditorStore((state) => state.operationMode);
  const saveArticle = useArticleInfoStore((state) => state.saveArticle);
  const { isDark } = useThemeContext();
  const [open, setOpen] = useState(false);
  const [aiOpen, setAiOpen] = useState(false);
  const [uploadingPreview, setUploadingPreview] = useState(false);
  const [uploadingSource, setUploadingSource] = useState(false);
  const [loadingSource, setLoadingSource] = useState(false);
  const [mindMapData, setMindMapData] = useState<MindElixirData>();
  const [showMindMapHelp, setShowMindMapHelp] = useState(false);
  const [previewScale, setPreviewScale] = useState<number>();
  const [previewDimensions, setPreviewDimensions] = useState<{ source: string; width: number; height: number }>();
  const [previewViewport, setPreviewViewport] = useState({width: 0, height: 0});
  const [inlinePreview, setInlinePreview] = useState<{ source: string; image: string }>();
  const [inlinePreviewError, setInlinePreviewError] = useState('');
  const [previewAttempt, setPreviewAttempt] = useState(0);
  const [isPreviewFullscreen, setIsPreviewFullscreen] = useState(false);
  const iframeRef = useRef<HTMLIFrameElement>(null);
  const mindMapEditorRef = useRef<MindMapEditorHandle>(null);
  const previewContainerRef = useRef<HTMLDivElement>(null);
  const previewViewportRef = useRef<HTMLDivElement>(null);
  const fullscreenButtonRef = useRef<HTMLButtonElement>(null);
  const fullscreenScrollRef = useRef<Array<{ element: HTMLElement; top: number; left: number }> | undefined>(undefined);
  const canvasCardRef = useRef<HTMLDivElement>(null);
  const pendingXmlRef = useRef('');
  const pendingMindMapRef = useRef<MindElixirData | undefined>(undefined);
  const loadedXmlRef = useRef('');
  const newSourceUrlRef = useRef('');
  const previousSourceUrlRef = useRef('');
  const previousPreviewUrlRef = useRef('');
  const savingSourceRef = useRef(false);
  const awaitingPreviewRef = useRef(false);
  const closeAfterPreviewRef = useRef(false);
  const attrs = node.attrs;
  const canvasType = attrs.canvasType as CanvasType;
  const meta = canvasMeta[canvasType] ?? canvasMeta.drawio;
  const Icon = meta.icon;
  const editable = articleCanvas ? articleCanvas.editable : operationMode === 'edit';
  const canEdit = canvasType === 'drawio' || canvasType === 'mindmap';
  const viewOnly = !!articleCanvas && !editable;
  const storedPreview = attrs.preview as string;
  const storedPreviewAvailable = Number(attrs.schemaVersion) >= 3 && !storedPreview.startsWith('data:');
  const articlePreview = inlinePreview?.source === attrs.data ? inlinePreview?.image : undefined;
  const preview = articleCanvas ? articlePreview ?? '' : storedPreviewAvailable ? storedPreview : '';
  const dimensions = previewDimensions?.source === preview ? previewDimensions : undefined;
  const fitScale = dimensions && previewViewport.width > 0 && previewViewport.height > 0
    ? Math.min(1, previewViewport.width / dimensions.width, previewViewport.height / dimensions.height) : 1;
  const displayScale = previewScale ?? fitScale;
  const restoreCanvasPreview = !!articleCanvas && canEdit && !!attrs.data && !articlePreview;
  const drawioUrl = useMemo(() => {
    const url = new URL(DRAWIO_BASE_URL, window.location.origin);
    if (!url.searchParams.has('lang'))
      url.searchParams.set('lang', getDrawioLanguage());
    url.searchParams.set('dark', isDark ? '1' : '0');
    return url.toString();
  }, [isDark]);
  const drawioOrigin = useMemo(() => new URL(drawioUrl).origin, [drawioUrl]);

  useLayoutEffect(() => {
    setPreviewScale(undefined);
    const viewport = previewViewportRef.current;
    if (!viewport) return;
    const measure = () => setPreviewViewport({width: viewport.clientWidth - 32, height: viewport.clientHeight - 64});
    measure();
    if (typeof ResizeObserver !== 'undefined') {
      const observer = new ResizeObserver(measure);
      observer.observe(viewport);
      return () => observer.disconnect();
    }
    window.addEventListener('resize', measure);
    return () => window.removeEventListener('resize', measure);
  }, [preview]);

  useEffect(() => {
    setInlinePreviewError('');
    if (!restoreCanvasPreview) return;
    const source = attrs.data as string;
    let active = true;
    let frame: number | undefined;
    let renderer: MindElixirInstance | undefined;
    let host: HTMLDivElement | undefined;
    let drawioFrame: HTMLIFrameElement | undefined;
    let timeout: number | undefined;
    let receive: ((event: MessageEvent) => void) | undefined;
    let started = false;
    const dispose = () => {
      if (receive) window.removeEventListener('message', receive);
      window.clearTimeout(timeout);
      drawioFrame = undefined;
      renderer?.destroy();
      renderer = undefined;
      host?.remove();
      host = undefined;
    };
    const fail = () => {
      if (active) setInlinePreviewError(`${canvasType === 'drawio' ? 'Draw.io' : '思维导图'}预览生成失败，可重试或打开编辑查看内容。`);
    };
    const show = async (svg: Blob) => {
      const file = await normalizeSvgFile(svg, `${canvasType}-preview.svg`);
      const text = await file.text();
      if (active) setInlinePreview({source, image: `data:image/svg+xml,${encodeURIComponent(text)}`});
    };
    const generate = () => {
      if (!active || started) return;
      started = true;
      try {
        const decoded = decodeCanvasData(source);
        if (!decoded) throw new Error('画布源数据为空。');
        host = document.createElement('div');
        host.setAttribute('aria-hidden', 'true');
        host.inert = true;
        Object.assign(host.style, {position: 'fixed', left: '-10000px', top: '0', width: '1024px', height: '640px'});
        document.body.append(host);
        if (canvasType === 'drawio') {
          drawioFrame = document.createElement('iframe');
          drawioFrame.title = 'Draw.io 预览渲染';
          drawioFrame.tabIndex = -1;
          Object.assign(drawioFrame.style, {width: '1024px', height: '640px', border: '0'});
          const url = new URL(drawioUrl);
          url.searchParams.set('readOnly', '1');
          url.searchParams.set('noSaveBtn', '1');
          url.searchParams.set('saveAndExit', '0');
          let exporting = false;
          receive = event => {
            if (!active || event.origin !== drawioOrigin || event.source !== drawioFrame?.contentWindow) return;
            const message = readMessage(event.data);
            if (!message) return;
            const post = (payload: object) => drawioFrame?.contentWindow?.postMessage(JSON.stringify(payload), drawioOrigin);
            if (message.event === 'init') post({action: 'load', xml: decoded, readOnly: true, autosave: 0});
            if (message.event === 'load' && !exporting) {
              exporting = true;
              post({action: 'export', format: 'svg', xml: decoded, theme: 'light', background: 'transparent'});
            }
            if (message.error || message.event === 'error') {
              dispose();
              fail();
            } else if (exporting && message.event === 'export' && typeof message.data === 'string') {
              const exported = message.data;
              dispose();
              if (exported.length > 16 * 1024 * 1024) {
                fail();
                return;
              }
              const blob = exported.startsWith('data:') ? fetch(exported).then(response => response.blob())
                : Promise.resolve(new Blob([exported], {type: 'image/svg+xml'}));
              void blob.then(show).catch(fail);
            }
          };
          window.addEventListener('message', receive);
          timeout = window.setTimeout(() => {
            dispose();
            fail();
          }, 30000);
          drawioFrame.src = url.toString();
          host.append(drawioFrame);
          return;
        }
        const data = JSON.parse(decoded) as MindElixirData;
        renderer = new MindElixir({
          el: host, direction: SIDE, editable: false, keypress: false,
          toolBar: false, contextMenu: false, theme: THEME
        });
        const error = renderer.init({...data, theme: THEME});
        if (error) throw error;
        frame = window.requestAnimationFrame(() => {
          try {
            const svg = renderer!.exportSvg(false);
            void show(svg).catch(fail);
          } catch {
            fail();
          } finally {
            dispose();
          }
        });
      } catch {
        dispose();
        fail();
      }
    };
    let observer: IntersectionObserver | undefined;
    if (canvasCardRef.current && typeof IntersectionObserver !== 'undefined') {
      observer = new IntersectionObserver(entries => {
        if (entries.some(entry => entry.isIntersecting)) {
          observer?.disconnect();
          generate();
        }
      }, {rootMargin: '180px'});
      observer.observe(canvasCardRef.current);
    } else {
      generate();
    }
    return () => {
      active = false;
      observer?.disconnect();
      if (frame !== undefined) window.cancelAnimationFrame(frame);
      dispose();
    };
  }, [restoreCanvasPreview, canvasType, attrs.data, previewAttempt, drawioUrl, drawioOrigin]);

  const updateAttrs = useCallback(
    (nextAttrs: Partial<CanvasBlockAttrs>) => {
      const position = getPos();
      if (position === undefined) return;

      editor
        .chain()
        .command(({ tr }) => {
          const currentNode = tr.doc.nodeAt(position);
          if (!currentNode || currentNode.type.name !== 'canvasBlock')
            return false;

          tr.setNodeMarkup(position, undefined, {
            ...currentNode.attrs,
            ...nextAttrs,
          });
          return true;
        })
        .run();
    },
    [editor, getPos],
  );

  useEffect(() => {
    const handleFullscreenChange = () => {
      setIsPreviewFullscreen(
        document.fullscreenElement === previewContainerRef.current,
      );
    };

    document.addEventListener('fullscreenchange', handleFullscreenChange);
    return () =>
      document.removeEventListener('fullscreenchange', handleFullscreenChange);
  }, []);

  useLayoutEffect(() => {
    const positions = fullscreenScrollRef.current;
    if (isPreviewFullscreen || !positions) return;
    const restore = () => {
      fullscreenButtonRef.current?.focus({preventScroll: true});
      for (const {element, top, left} of positions) {
        if (element.isConnected) {
          element.scrollTop = top;
          element.scrollLeft = left;
        }
      }
    };
    // The fullscreen layout and the normal article layout settle in separate frames.
    restore();
    const frame = window.requestAnimationFrame(() => {
      restore();
      fullscreenScrollRef.current = undefined;
    });
    return () => window.cancelAnimationFrame(frame);
  }, [isPreviewFullscreen]);

  const handleOpenChange = (nextOpen: boolean) => {
    if (nextOpen) {
      awaitingPreviewRef.current = false;
      closeAfterPreviewRef.current = false;
      loadedXmlRef.current = '';
      newSourceUrlRef.current = '';
    } else {
      pendingXmlRef.current = '';
      pendingMindMapRef.current = undefined;
      setMindMapData(undefined);
      setShowMindMapHelp(false);
    }
    setOpen(nextOpen);
  };

  const editExistingCanvas = () => {
    if (articleCanvas?.edit) {
      articleCanvas.edit();
      return;
    }
    pendingXmlRef.current = '';
    pendingMindMapRef.current = undefined;
    handleOpenChange(true);
  };

  useEffect(() => {
    if (!open || canvasType !== 'drawio') return;

    const requestPreview = (xml: string) => {
      iframeRef.current?.contentWindow?.postMessage(
        JSON.stringify({
          action: 'export',
          format: 'svg',
          xml,
          theme: 'auto',
          background: 'transparent',
        }),
        drawioOrigin,
      );
    };

    const receiveMessage = async (event: MessageEvent) => {
      if (event.origin !== drawioOrigin) return;
      if (event.source !== iframeRef.current?.contentWindow) return;

      const message = readMessage(event.data);
      if (!message) return;

      if (message.event === 'init') {
        setLoadingSource(true);
        try {
          let xml = pendingXmlRef.current;
          if (!articleCanvas && !xml && attrs.sourceUrl)
            xml = await readUploadedText(attrs.sourceUrl as string);
          if (!xml && attrs.data) xml = decodeCanvasData(attrs.data as string);
          loadedXmlRef.current = xml;
          iframeRef.current?.contentWindow?.postMessage(
            JSON.stringify({ action: 'load', xml }),
            drawioOrigin,
          );
        } catch (error: any) {
          console.error('Draw.io source load failed:', error);
          window.alert(error?.message ?? i18nText("app.article.canvas.canvasblockview.c40ac313"));
          setOpen(false);
        } finally {
          setLoadingSource(false);
        }
        return;
      }

      if (
        message.event === 'load' &&
        !preview &&
        (pendingXmlRef.current || loadedXmlRef.current)
      ) {
        requestPreview(pendingXmlRef.current || loadedXmlRef.current);
        return;
      }

      if (message.event === 'save' && typeof message.xml === 'string') {
        if (articleCanvas) {
          if (!articleCanvas.editable || !editor.isEditable) return;
          pendingXmlRef.current = message.xml;
          closeAfterPreviewRef.current = Boolean(message.exit);
          updateAttrs({data: encodeCanvasData(message.xml), sourceUrl: '', preview: '', schemaVersion: 4});
          requestPreview(message.xml);
          return;
        }
        if (savingSourceRef.current) return;
        savingSourceRef.current = true;
        pendingXmlRef.current = message.xml;
        closeAfterPreviewRef.current = Boolean(message.exit);
        previousSourceUrlRef.current = attrs.sourceUrl as string;
        previousPreviewUrlRef.current = preview;
        setUploadingSource(true);
        try {
          const sourceUrl = await uploadFile(
            xmlToFile(message.xml),
            'files/article/drawio',
          );
          newSourceUrlRef.current = sourceUrl;
          updateAttrs({ sourceUrl, data: '', schemaVersion: 4 });
          awaitingPreviewRef.current = true;
          requestPreview(message.xml);
        } catch (error: any) {
          console.error('Draw.io source upload failed:', error);
          window.alert(
            error?.message ?? i18nText("app.article.canvas.canvasblockview.d9c0be0d"),
          );
        } finally {
          savingSourceRef.current = false;
          setUploadingSource(false);
        }
        return;
      }

      if (message.event === 'export' && typeof message.data === 'string') {
        if (articleCanvas) {
          const svg = message.data;
          const image = svg.startsWith('data:image/svg+xml') ? svg : `data:image/svg+xml,${encodeURIComponent(svg)}`;
          const source = pendingXmlRef.current ? encodeCanvasData(pendingXmlRef.current) : attrs.data as string;
          setInlinePreview({source, image});
          if (closeAfterPreviewRef.current) setOpen(false);
          return;
        }
        const shouldSaveArticle = awaitingPreviewRef.current;
        setUploadingPreview(true);
        try {
          const previewFile = await svgToFile(message.data);
          const previewUrl = await uploadImage(
            previewFile,
            'images/article/drawio',
          );
          const sourceUrl =
            newSourceUrlRef.current || (attrs.sourceUrl as string);
          awaitingPreviewRef.current = false;
          updateAttrs(
            sourceUrl
              ? { sourceUrl, data: '', preview: previewUrl, schemaVersion: 4 }
              : { preview: previewUrl, schemaVersion: 3 },
          );
          if (shouldSaveArticle) {
            const articleSaved = await saveArticle(editor, 'manual');
            if (!articleSaved) {
              window.alert(
                i18nText("app.article.canvas.canvasblockview.5f84bc55"),
              );
              return;
            }
            if (
              previousSourceUrlRef.current &&
              previousSourceUrlRef.current !== sourceUrl
            ) {
              deleteUploadedFile(previousSourceUrlRef.current).catch(
                (error) => {
                  console.warn('Draw.io old source deletion failed:', error);
                },
              );
            }
            if (
              previousPreviewUrlRef.current &&
              previousPreviewUrlRef.current !== previewUrl
            ) {
              deleteUploadedFile(previousPreviewUrlRef.current).catch(
                (error) => {
                  console.warn('Draw.io old preview deletion failed:', error);
                },
              );
            }
          }
          if (closeAfterPreviewRef.current) {
            pendingXmlRef.current = '';
            setOpen(false);
          }
        } catch (error: any) {
          awaitingPreviewRef.current = false;
          console.error('Draw.io preview upload failed:', error);
          window.alert(
            error?.message ??
              i18nText("app.article.canvas.canvasblockview.3b4b04ec"),
          );
        } finally {
          setUploadingPreview(false);
        }
        return;
      }

      if (message.error && awaitingPreviewRef.current) {
        awaitingPreviewRef.current = false;
        if (closeAfterPreviewRef.current) {
          pendingXmlRef.current = '';
          setOpen(false);
        }
        return;
      }
    };

    window.addEventListener('message', receiveMessage);
    return () => window.removeEventListener('message', receiveMessage);
  }, [
    attrs.data,
    attrs.sourceUrl,
    articleCanvas,
    canvasType,
    drawioOrigin,
    editor,
    open,
    preview,
    saveArticle,
    updateAttrs,
  ]);

  useEffect(() => {
    if (!open || canvasType !== 'mindmap') return;
    let cancelled = false;

    const loadMindMap = async () => {
      setLoadingSource(true);
      try {
        let data = pendingMindMapRef.current;
        if (!data && articleCanvas && attrs.data) {
          data = JSON.parse(decodeCanvasData(attrs.data as string)) as MindElixirData;
        } else if (!data && !articleCanvas && attrs.sourceUrl) {
          const source = await readUploadedText(attrs.sourceUrl as string);
          data = JSON.parse(source) as MindElixirData;
        }
        if (!data) data = MindElixir.new(i18nText("app.article.canvas.canvasblockview.b709a807"));
        if (!cancelled) setMindMapData(data);
      } catch (error: any) {
        console.error('Mind map source load failed:', error);
        window.alert(error?.message ?? i18nText("app.article.canvas.canvasblockview.e2f35955"));
        if (!cancelled) setOpen(false);
      } finally {
        if (!cancelled) setLoadingSource(false);
      }
    };

    loadMindMap();
    return () => {
      cancelled = true;
    };
  }, [articleCanvas, attrs.data, attrs.sourceUrl, canvasType, open]);

  useEffect(() => {
    if (!open || canvasType !== 'mindmap') return;

    const handleHelpShortcut = (event: KeyboardEvent) => {
      const target = event.target;
      if (
        target instanceof HTMLElement &&
        (target.isContentEditable ||
          ['INPUT', 'TEXTAREA'].includes(target.tagName))
      )
        return;
      if (event.key !== '?') return;
      event.preventDefault();
      event.stopPropagation();
      setShowMindMapHelp((current) => !current);
    };

    window.addEventListener('keydown', handleHelpShortcut, true);
    return () =>
      window.removeEventListener('keydown', handleHelpShortcut, true);
  }, [canvasType, open]);

  const saveMindMap = async () => {
    if (!mindMapEditorRef.current || savingSourceRef.current) return;
    if (articleCanvas) {
      if (!articleCanvas.editable || !editor.isEditable) return;
      try {
        const source = encodeCanvasData(JSON.stringify(mindMapEditorRef.current.exportData()));
        updateAttrs({data: source, sourceUrl: '', preview: '', schemaVersion: 4});
        const svg = mindMapEditorRef.current.exportSvg();
        if (svg) void mindMapSvgToFile(svg).then(blob => blob.text()).then(text => {
          if (!editor.isDestroyed) setInlinePreview({source, image: `data:image/svg+xml,${encodeURIComponent(text)}`});
        }).catch(() => undefined);
        setOpen(false);
      } catch (failure) {
        window.alert(failure instanceof Error ? failure.message : i18nText('app.article.canvas.canvasblockview.ef3cb9ca'));
      }
      return;
    }
    savingSourceRef.current = true;
    setUploadingSource(true);
    let uploadedSourceUrl = '';
    try {
      const data = mindMapEditorRef.current.exportData();
      const svg = mindMapEditorRef.current.exportSvg();
      const previousSourceUrl = attrs.sourceUrl as string;
      const previousPreviewUrl = preview;
      const sourceUrl = await uploadFile(
        mindMapToFile(data),
        'files/article/mindmap',
      );
      uploadedSourceUrl = sourceUrl;
      setUploadingPreview(true);
      const previewFile = await mindMapSvgToFile(svg);
      const previewUrl = await uploadImage(
        previewFile,
        'images/article/mindmap',
      );

      updateAttrs({
        sourceUrl,
        data: '',
        preview: previewUrl,
        schemaVersion: 4,
      });
      const articleSaved = await saveArticle(editor, 'manual');
      if (!articleSaved) {
        window.alert(
          i18nText("app.article.canvas.canvasblockview.10062817"),
        );
        return;
      }
      if (previousSourceUrl && previousSourceUrl !== sourceUrl) {
        deleteUploadedFile(previousSourceUrl).catch((error) =>
          console.warn('Old mind map source deletion failed:', error),
        );
      }
      if (previousPreviewUrl && previousPreviewUrl !== previewUrl) {
        deleteUploadedFile(previousPreviewUrl).catch((error) =>
          console.warn('Old mind map preview deletion failed:', error),
        );
      }
      pendingMindMapRef.current = undefined;
      setOpen(false);
    } catch (error: any) {
      if (uploadedSourceUrl) {
        deleteUploadedFile(uploadedSourceUrl).catch((cleanupError) =>
          console.warn('Failed to clean up new mind map source:', cleanupError),
        );
      }
      console.error('Mind map save failed:', error);
      window.alert(
        error?.message ?? i18nText("app.article.canvas.canvasblockview.ef3cb9ca"),
      );
    } finally {
      savingSourceRef.current = false;
      setUploadingSource(false);
      setUploadingPreview(false);
    }
  };

  const runMindMapAction = (
    action: (editor: MindMapEditorHandle) => void | Promise<void>,
  ) => {
    const mindMapEditor = mindMapEditorRef.current;
    if (!mindMapEditor) return;
    Promise.resolve(action(mindMapEditor)).catch((error: any) => {
      window.alert(error?.message ?? i18nText("app.article.canvas.canvasblockview.932d0846"));
    });
  };

  const deleteNode = () => {
    if (articleCanvas && !editor.isEditable) return;
    const position = getPos();
    if (position === undefined) return;

    editor
      .chain()
      .focus()
      .command(({ tr }) => {
        tr.delete(position, position + node.nodeSize);
        return true;
      })
      .run();
  };

  const zoomPreview = (step: number) => {
    setPreviewScale((currentScale) =>
      Math.min(4, Math.max(0.1, Number(((currentScale ?? fitScale) + step).toFixed(2)))),
    );
  };

  const togglePreviewFullscreen = async () => {
    try {
      if (document.fullscreenElement === previewContainerRef.current) {
        await document.exitFullscreen();
      } else if (previewContainerRef.current?.requestFullscreen) {
        const positions: Array<{ element: HTMLElement; top: number; left: number }> = [];
        for (let element = previewContainerRef.current.parentElement; element; element = element.parentElement) {
          positions.push({element, top: element.scrollTop, left: element.scrollLeft});
        }
        fullscreenScrollRef.current = positions;
        await previewContainerRef.current.requestFullscreen();
      } else {
        throw new Error(i18nText("app.article.canvas.canvasblockview.2c75d219"));
      }
    } catch (error: any) {
      if (document.fullscreenElement !== previewContainerRef.current) fullscreenScrollRef.current = undefined;
      window.alert(error?.message ?? i18nText("app.article.canvas.canvasblockview.50ecb4c9"));
    }
  };

  const getAiSource = async () => {
    if (attrs.sourceUrl) return readUploadedText(attrs.sourceUrl as string);
    return attrs.data ? decodeCanvasData(attrs.data as string) : '';
  };

  const saveAiConversation = async (aiConversationId: string, model: ModelConfig) => {
    updateAttrs({aiConversationId, aiModelId: Number(attrs.aiModelId) || model.id,
      aiModelName: attrs.aiModelName || model.modelName || model.modelId});
    if (!await saveArticle(editor, 'manual')) {
      throw new Error(i18nText('app.article.canvas.ai.articleSaveFailed'));
    }
  };

  const applyAiCanvas = async (source: string, svg: Blob) => {
    const sourceFile = canvasType === 'mindmap'
      ? mindMapToFile(JSON.parse(source) as MindElixirData)
      : xmlToFile(source);
    const previewFile = await normalizeSvgFile(svg, `${canvasType}-${articleRandomId()}.svg`);
    let sourceUrl = '';
    let previewUrl = '';
    let updated = false;
    try {
      sourceUrl = await uploadFile(sourceFile, `files/article/${canvasType}`);
      previewUrl = await uploadImage(previewFile, `images/article/${canvasType}`);
      updateAttrs({sourceUrl, data: '', preview: previewUrl, schemaVersion: 4});
      updated = true;
      if (!await saveArticle(editor, 'manual')) {
        throw new Error(i18nText('app.article.canvas.ai.articleSaveFailed'));
      }
    } catch (error) {
      if (updated) updateAttrs({sourceUrl: attrs.sourceUrl, data: attrs.data, preview: attrs.preview, schemaVersion: attrs.schemaVersion});
      for (const url of [sourceUrl, previewUrl].filter(Boolean)) {
        deleteUploadedFile(url).catch(cleanupError => console.warn('New canvas file cleanup failed:', cleanupError));
      }
      throw error;
    }
    if (attrs.sourceUrl && attrs.sourceUrl !== sourceUrl) {
      deleteUploadedFile(attrs.sourceUrl as string).catch(error => console.warn('Old canvas source deletion failed:', error));
    }
    if (preview && preview !== previewUrl) {
      deleteUploadedFile(preview).catch(error => console.warn('Old canvas preview deletion failed:', error));
    }
  };

  return (
    <NodeViewWrapper className="relative my-4">
      <div ref={canvasCardRef}
           className="overflow-hidden rounded-lg border border-slate-200 bg-white shadow-sm dark:border-slate-700 dark:bg-slate-900">
        {preview ? (
          <div
            ref={previewContainerRef}
            className={cn(
              'relative h-[min(60vh,640px)] min-h-64 w-full overflow-hidden bg-white dark:bg-slate-950',
              isPreviewFullscreen && 'h-screen max-h-none min-h-0 w-screen',
            )}
          >
            <div className="absolute top-3 right-3 h-8 z-10 flex items-center gap-1 rounded-md border border-slate-200 bg-white/90 p-1 shadow-sm backdrop-blur dark:border-slate-700 dark:bg-slate-900/90">
              <ArticleTooltip label={i18nText("app.article.canvas.canvasblockview.5d4207ed")} wrapTrigger>
                <Button
                  variant="ghost"
                  size="icon-sm"
                  onClick={() => zoomPreview(-0.1)}
                  disabled={displayScale <= 0.1}
                >
                  <ZoomOutIcon className="size-4"/>
                </Button>
              </ArticleTooltip>
              <span className="min-w-12 text-center text-xs text-slate-500">
                {Math.round(displayScale * 100)}%
              </span>
              <ArticleTooltip label={i18nText("app.article.canvas.canvasblockview.5f612f64")} wrapTrigger>
                <Button
                  variant="ghost"
                  size="icon-sm"
                  onClick={() => zoomPreview(0.1)}
                  disabled={displayScale >= 4}
                >
                  <ZoomInIcon className="size-4"/>
                </Button>
              </ArticleTooltip>
              <ArticleTooltip label={i18nText("app.article.canvas.canvasblockview.e13328ad")} wrapTrigger>
                <Button
                  variant="ghost"
                  size="icon-sm"
                  onClick={() => setPreviewScale(undefined)}
                  disabled={previewScale === undefined}
                >
                  <RotateCcwIcon className="size-4"/>
                </Button>
              </ArticleTooltip>
              <ArticleTooltip
                label={isPreviewFullscreen ? i18nText("app.article.canvas.canvasblockview.23d28ca1") : i18nText("app.article.canvas.canvasblockview.edf8deaf")}>
                <Button
                  ref={fullscreenButtonRef}
                  variant="ghost"
                  size="icon-sm"
                  onClick={togglePreviewFullscreen}
                >
                  {isPreviewFullscreen ? (
                    <Minimize2Icon className="size-4"/>
                  ) : (
                    <Maximize2Icon className="size-4"/>
                  )}
                </Button>
              </ArticleTooltip>
            </div>

            <div ref={previewViewportRef} className="tiny-scrollbar size-full overflow-auto"
                 style={{padding: '48px 16px 16px', boxSizing: 'border-box'}}>
              {articleCanvas ? <img src={preview} alt={attrs.title || meta.label} className="mx-auto block"
                                    onLoad={event => {
                                      const image = event.currentTarget;
                                      if (image.naturalWidth > 0 && image.naturalHeight > 0) {
                                        setPreviewDimensions({
                                          source: preview,
                                          width: image.naturalWidth,
                                          height: image.naturalHeight
                                        });
                                      }
                                    }}
                                    style={{
                                      width: dimensions ? dimensions.width * displayScale : undefined,
                                      height: dimensions ? dimensions.height * displayScale : undefined,
                                      maxWidth: dimensions ? 'none' : '100%', maxHeight: dimensions ? 'none' : '100%',
                                      marginBlock: 0
                                    }}/> : <object
                data={preview}
                type="image/svg+xml"
                aria-label={attrs.title || meta.label}
                className="block shrink-0 bg-transparent p-4"
                style={{
                  colorScheme: isDark ? 'dark' : 'light',
                  height: `${displayScale * 100}%`,
                  margin: 'auto',
                  objectFit: 'contain',
                  objectPosition: 'center',
                  width: `${displayScale * 100}%`,
                }}
              >
                <a href={preview} target="_blank" rel="noreferrer">
                  {i18nText("app.article.canvas.canvasblockview.df7e368b")}{meta.label}
                </a>
              </object>}
            </div>
          </div>
        ) : (
          <div className="flex min-h-36 items-center gap-3 bg-slate-50 p-5 text-slate-700 dark:bg-slate-950 dark:text-slate-200">
            <span className="flex size-10 items-center justify-center rounded-md bg-white shadow-sm dark:bg-slate-800">
              <Icon className="size-5" />
            </span>
            <div>
              <p className="m-0 font-medium">{attrs.title || meta.label}</p>
              <p role={inlinePreviewError ? 'alert' : restoreCanvasPreview ? 'status' : undefined}
                 className="m-0 mt-1 text-sm text-slate-500 dark:text-slate-400">
                {inlinePreviewError || (restoreCanvasPreview ? `正在生成${canvasType === 'drawio' ? 'Draw.io' : '思维导图'}预览…` : meta.description)}
              </p>
              {inlinePreviewError &&
                <Button variant="ghost" size="sm" onClick={() => setPreviewAttempt(attempt => attempt + 1)}>
                  重试预览
                </Button>}
            </div>
          </div>
        )}
        <div className="flex items-center justify-between gap-2 border-t border-slate-100 px-4 py-2 dark:border-slate-800">
          <ArticleTooltip title={attrs.aiModelName || undefined}>
            <span className="min-w-0 truncate text-xs text-slate-500">
              {meta.label}{attrs.aiModelName && ` · ${attrs.aiModelName}`}
            </span>
          </ArticleTooltip>
          {viewOnly && canvasType === 'mindmap' && attrs.data &&
            <Button variant="ghost" size="sm" onClick={editExistingCanvas}>
              查看画布
            </Button>}
          {editable && (
            <div className="flex shrink-0 gap-1">
              {canEdit && !articleCanvas && (
                <Button
                  variant="ghost"
                  size="sm"
                  onClick={() => setAiOpen(true)}
                >
                  <SparklesIcon className="size-4" />
                  {i18nText("app.article.canvas.canvasblockview.4df4d9e1")}
                </Button>
              )}
              <Button
                variant="ghost"
                size="sm"
                disabled={!canEdit}
                className={cn(!canEdit && 'cursor-not-allowed')}
                onClick={editExistingCanvas}
              >
                <EditIcon className="size-4" />
                {i18nText("app.article.canvas.canvasblockview.0f778d3c")}
              </Button>
              <ArticleTooltip label={i18nText("app.article.canvas.canvasblockview.a8725ed2")}>
                <Button variant="ghost" size="icon-sm" onClick={deleteNode}>
                  <Trash2Icon className="size-4"/>
                </Button>
              </ArticleTooltip>
            </div>
          )}
        </div>
      </div>

      {aiOpen && editable && canEdit && !articleCanvas && <CanvasAiDialog
        type={canvasType}
        title={attrs.title || meta.label}
        conversationId={attrs.aiConversationId as string}
        initialModelId={editor.aiModel?.id}
        savedModelId={Number(attrs.aiModelId) || undefined}
        savedModelName={attrs.aiModelName as string}
        preview={preview}
        getSource={getAiSource}
        onConversationCreated={saveAiConversation}
        onApply={applyAiCanvas}
        onEdit={() => { setAiOpen(false); editExistingCanvas(); }}
        onClose={() => setAiOpen(false)}
      />}

      <Dialog
        open={open}
        onOpenChange={handleOpenChange}
        disablePointerDismissal
      >
        <DialogContent
          className="!z-[1100] !flex h-[calc(100vh-3rem)] max-w-[calc(100vw-3rem)] !flex-col gap-3 p-4 sm:max-w-[calc(100vw-3rem)]"
          overlayClassName="!z-[1099]"
          showCloseButton
        >
          <DialogHeader className="shrink-0 pr-10">
            <div className="flex items-center justify-between gap-4">
              <DialogTitle>
                {attrs.title ||
                  (canvasType === 'mindmap'
                    ? i18nText("app.article.canvas.canvasblockview.cbf06f86")
                    : i18nText("app.article.canvas.canvasblockview.107310c6"))}
                {loadingSource
                  ? i18nText("app.article.canvas.canvasblockview.5a10395c")
                  : uploadingSource
                    ? i18nText("app.article.canvas.canvasblockview.a7193766")
                    : uploadingPreview
                      ? i18nText("app.article.canvas.canvasblockview.1441344d")
                      : ''}
              </DialogTitle>
              {canvasType === 'mindmap' && !viewOnly && (
                <div className="flex items-center gap-1">
                  <ArticleTooltip label={i18nText("app.article.canvas.canvasblockview.203fff44")}>
                    <Button
                      variant="ghost"
                      size="sm"
                      onClick={() => runMindMapAction((mind) => mind.addChild())}
                    >
                      <GitBranchPlusIcon className="size-4"/>
                      {i18nText("app.article.canvas.canvasblockview.a1f87b57")}
                    </Button>
                  </ArticleTooltip>
                  <ArticleTooltip label={i18nText("app.article.canvas.canvasblockview.94b0b121")}>
                    <Button
                      variant="ghost"
                      size="sm"
                      onClick={() =>
                        runMindMapAction((mind) => mind.addSibling())
                      }
                    >
                      <PlusIcon className="size-4"/>
                      {i18nText("app.article.canvas.canvasblockview.144b67c1")}
                    </Button>
                  </ArticleTooltip>
                  <ArticleTooltip label={i18nText("app.article.canvas.canvasblockview.6e78f039")}>
                    <Button
                      variant="ghost"
                      size="icon-sm"
                      onClick={() =>
                        runMindMapAction((mind) => mind.editSelected())
                      }
                    >
                      <EditIcon className="size-4"/>
                    </Button>
                  </ArticleTooltip>
                  <ArticleTooltip label={i18nText("app.article.canvas.canvasblockview.d50d5865")}>
                    <Button
                      variant="ghost"
                      size="icon-sm"
                      onClick={() =>
                        runMindMapAction((mind) => mind.removeSelected())
                      }
                    >
                      <Trash2Icon className="size-4"/>
                    </Button>
                  </ArticleTooltip>
                  <ArticleTooltip label={i18nText("app.article.canvas.canvasblockview.c5414bed")}>
                    <Button
                      variant="ghost"
                      size="icon-sm"
                      onClick={() => runMindMapAction((mind) => mind.undo())}
                    >
                      <Undo2Icon className="size-4"/>
                    </Button>
                  </ArticleTooltip>
                  <ArticleTooltip label={i18nText("app.article.canvas.canvasblockview.030f50a0")}>
                    <Button
                      variant="ghost"
                      size="icon-sm"
                      onClick={() => runMindMapAction((mind) => mind.redo())}
                    >
                      <Redo2Icon className="size-4"/>
                    </Button>
                  </ArticleTooltip>
                  <ArticleTooltip label={i18nText("app.article.canvas.canvasblockview.b94af55c")}>
                    <Button
                      variant="ghost"
                      size="icon-sm"
                      onClick={() => setShowMindMapHelp(true)}
                    >
                      <CircleHelpIcon className="size-4"/>
                    </Button>
                  </ArticleTooltip>
                  <Button
                    size="sm"
                    disabled={
                      !mindMapData || uploadingSource || uploadingPreview
                    }
                    onClick={saveMindMap}
                  >
                    <SaveIcon className="size-4" />
                    {i18nText("app.article.canvas.canvasblockview.9c876095")}
                  </Button>
                </div>
              )}
            </div>
          </DialogHeader>
          <div className="relative min-h-0 flex-1">
            {canvasType === 'drawio' && (
              <iframe
                ref={iframeRef}
                title={i18nText("app.article.canvas.canvasblockview.f5c69a59")}
                src={drawioUrl}
                className="size-full border-0"
              />
            )}
            {canvasType === 'mindmap' && mindMapData && (
              <MindMapEditor
                ref={mindMapEditorRef}
                data={mindMapData}
                isDark={isDark}
                editable={!viewOnly}
              />
            )}
            {canvasType === 'mindmap' && showMindMapHelp && (
              <div
                className="tiny-scrollbar absolute inset-4 z-[200] overflow-auto rounded-xl border border-slate-200 bg-white/95 p-6 shadow-2xl backdrop-blur dark:border-slate-700 dark:bg-slate-900/95">
                <div className="mb-5 flex items-center justify-between">
                  <div>
                    <h3 className="m-0 text-lg font-semibold">
                      {i18nText("app.article.canvas.canvasblockview.10017ddf")}
                    </h3>
                    <p className="m-0 mt-1 text-sm text-slate-500">
                      {i18nText("app.article.canvas.canvasblockview.95cf7345")}
                    </p>
                  </div>
                  <Button
                    variant="ghost"
                    size="icon-sm"
                    onClick={() => setShowMindMapHelp(false)}
                    aria-label={i18nText("app.article.canvas.canvasblockview.991be50b")}
                  >
                    <XIcon className="size-4" />
                  </Button>
                </div>
                <div className="grid gap-6 md:grid-cols-2 xl:grid-cols-3">
                  <MindMapShortcutGroup
                    title={i18nText("app.article.canvas.canvasblockview.9976e86a")}
                    shortcuts={[
                      ['Tab', i18nText("app.article.canvas.canvasblockview.a1afdfbf")],
                      ['Enter', i18nText("app.article.canvas.canvasblockview.c094f96d")],
                      ['Shift + Enter', i18nText("app.article.canvas.canvasblockview.bc858025")],
                      ['Ctrl/Cmd + Enter', i18nText("app.article.canvas.canvasblockview.16e7ab8b")],
                      [i18nText("app.article.canvas.canvasblockview.2ac62e48"), i18nText("app.article.canvas.canvasblockview.7c3adfd6")],
                      ['Delete / Backspace', i18nText("app.article.canvas.canvasblockview.29efe486")],
                    ]}
                  />
                  <MindMapShortcutGroup
                    title={i18nText("app.article.canvas.canvasblockview.4bbd8f23")}
                    shortcuts={[
                      [i18nText("app.article.canvas.canvasblockview.191fcfcf"), i18nText("app.article.canvas.canvasblockview.a77adb9d")],
                      ['PageUp / Alt + ↑', i18nText("app.article.canvas.canvasblockview.79f8e04c")],
                      ['PageDown / Alt + ↓', i18nText("app.article.canvas.canvasblockview.1eae6744")],
                      ['F1', i18nText("app.article.canvas.canvasblockview.90684e96")],
                      ['Ctrl/Cmd + ←', i18nText("app.article.canvas.canvasblockview.e6615090")],
                      ['Ctrl/Cmd + →', i18nText("app.article.canvas.canvasblockview.b3065c75")],
                      ['Ctrl/Cmd + ↑', i18nText("app.article.canvas.canvasblockview.556451cd")],
                    ]}
                  />
                  <MindMapShortcutGroup
                    title={i18nText("app.article.canvas.canvasblockview.37cf48ce")}
                    shortcuts={[
                      ['Ctrl/Cmd + =', i18nText("app.article.canvas.canvasblockview.5f612f64")],
                      ['Ctrl/Cmd + -', i18nText("app.article.canvas.canvasblockview.5d4207ed")],
                      ['Ctrl/Cmd + 0', i18nText("app.article.canvas.canvasblockview.18b1c971")],
                      ['Ctrl/Cmd + Z', i18nText("app.article.canvas.canvasblockview.c5414bed")],
                      ['Ctrl/Cmd + Shift + Z / Ctrl + Y', i18nText("app.article.canvas.canvasblockview.030f50a0")],
                      ['Ctrl/Cmd + C / X / V', i18nText("app.article.canvas.canvasblockview.fca1320d")],
                      [i18nText("app.article.canvas.canvasblockview.41403531"), i18nText("app.article.canvas.canvasblockview.6e8f0035")],
                      [i18nText("app.article.canvas.canvasblockview.2d9c67c0"), i18nText("app.article.canvas.canvasblockview.a1f4c1b5")],
                    ]}
                  />
                </div>
              </div>
            )}
          </div>
        </DialogContent>
      </Dialog>
    </NodeViewWrapper>
  );
}
