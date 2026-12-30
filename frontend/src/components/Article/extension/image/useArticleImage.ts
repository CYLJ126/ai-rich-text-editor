import {useContext, useEffect, useRef, useState} from 'react';
import {ArticleAttachmentContext, useAttachmentUrl} from '../articleAttachmentMedia';

type Visibility = 'visible' | 'preload' | 'outside';
type Listener = (visibility: Visibility) => void;

function scrollRoot(element: HTMLElement) {
  const editor = element.closest('.tiptap-editor-content');
  if (editor) return editor;
  for (let parent = element.parentElement; parent; parent = parent.parentElement) {
    if (/^(auto|scroll)$/.test(getComputedStyle(parent).overflowY)) return parent;
  }
  return null;
}

// 同一滚动容器共用两层观察器，区分可见请求和前后 800px 的预加载请求。
function createObservers(root: Element | null) {
  const listeners = new Map<Element, Listener>();
  const visible = new Set<Element>();
  const nearby = new Set<Element>();
  const observe = (set: Set<Element>, margin: number) => new IntersectionObserver(entries => {
    for (const {target, isIntersecting} of entries) {
      const listener = listeners.get(target);
      if (!listener) continue;
      if (isIntersecting) set.add(target);
      else set.delete(target);
      listener(visible.has(target) ? 'visible' : nearby.has(target) ? 'preload' : 'outside');
    }
  }, {root, rootMargin: `${margin}px 0px`});
  const viewport = observe(visible, 0);
  const preload = observe(nearby, 800);
  return (element: Element, listener: Listener) => {
    listeners.set(element, listener);
    viewport.observe(element);
    preload.observe(element);
    return () => {
      listeners.delete(element);
      visible.delete(element);
      nearby.delete(element);
      viewport.unobserve(element);
      preload.unobserve(element);
      if (!listeners.size) {
        viewport.disconnect();
        preload.disconnect();
        observers.delete(root);
      }
    };
  };
}

const observers = new Map<Element | null, ReturnType<typeof createObservers>>();

export function imagePlaceholder(width?: number, height?: number, size?: {width: number; height: number}) {
  const ratio = size ? size.width / size.height : 16 / 9;
  return {
    width: width ?? (height ? height * ratio : size?.width ?? 640),
    aspectRatio: width && height ? width / height : ratio,
  };
}

export function useArticleImage(id?: string | null) {
  const media = useContext(ArticleAttachmentContext);
  const ref = useRef<HTMLDivElement>(null);
  const [visibility, setVisibility] = useState<Visibility>('outside');
  const [size, setSize] = useState<{id: string; width: number; height: number}>();
  useEffect(() => {
    const element = ref.current;
    if (!element || !id) return;
    if (typeof IntersectionObserver === 'undefined') {
      setVisibility('visible');
      return;
    }
    const root = scrollRoot(element);
    const observe = observers.get(root) ?? createObservers(root);
    observers.set(root, observe);
    return observe(element, setVisibility);
  }, [id]);

  const outside = visibility === 'outside';
  const attachment = useAttachmentUrl(media?.imageSources && media.load, outside ? undefined : id, media?.imageSources,
    visibility === 'visible' ? 'visible' : 'preload');
  return {
    ...attachment, ref, outside,
    size: size && size.id === id ? size : undefined,
    measured(image: HTMLImageElement) {
      if (id && image.naturalWidth && image.naturalHeight) {
        attachment.measured(image);
        setSize({id, width: image.naturalWidth, height: image.naturalHeight});
      }
    },
  };
}
