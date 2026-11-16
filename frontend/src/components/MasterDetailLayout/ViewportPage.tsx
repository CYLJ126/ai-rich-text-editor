import React, {useLayoutEffect, useRef} from 'react';
import './style.css';

/** 填满应用导航下的可用视口，内容滚动交给内部面板。 */
export default function ViewportPage({as: Element = 'main', children, className = '', label}: {
  as?: 'main' | 'section'; children: React.ReactNode; className?: string; label: string;
}) {
  const ref = useRef<HTMLElement>(null);
  useLayoutEffect(() => {
    const update = () => {
      if (!ref.current || !ref.current.getClientRects().length) return;
      const top = Math.max(0, ref.current.getBoundingClientRect().top);
      ref.current.style.height = `calc(100dvh - ${top}px - var(--viewport-page-bottom-inset, 0px))`;
    };
    update();
    const observer = new ResizeObserver(update);
    if (ref.current?.parentElement) observer.observe(ref.current.parentElement);
    window.addEventListener('resize', update);
    return () => {
      observer.disconnect();
      window.removeEventListener('resize', update);
    };
  }, []);
  return <Element ref={ref} className={`viewport-page ${className}`} aria-label={label}>{children}</Element>;
}
