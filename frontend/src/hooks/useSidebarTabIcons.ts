import {type RefObject, useLayoutEffect, useState} from 'react';

export function useSidebarTabIcons(containerRef: RefObject<HTMLElement | null>,
                                   measureRef: RefObject<HTMLDivElement | null>, count: number,
                                   horizontalPadding: number, active = true) {
  const [iconsOnly, setIconsOnly] = useState(false);

  useLayoutEffect(() => {
    const container = containerRef.current;
    const measure = measureRef.current;
    if (!active || !container || !measure || !count) return;

    const labels = Array.from(measure.children);
    const update = () => {
      const available = container.getBoundingClientRect().width - horizontalPadding;
      const longest = Math.max(0, ...labels.map(label => label.getBoundingClientRect().width));
      if (available <= 0 || !longest) return;
      // Keep labels stable when the splitter moves a few pixels around the threshold.
      setIconsOnly(previous => available < longest * count + (previous ? 8 : 0));
    };

    update();
    const observer = new ResizeObserver(update);
    observer.observe(container);
    labels.forEach(label => observer.observe(label));
    return () => observer.disconnect();
  }, [containerRef, measureRef, count, horizontalPadding, active]);

  return iconsOnly;
}
