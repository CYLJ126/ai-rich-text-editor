import ArticleTooltip from '@/components/Article/components/ArticleTooltip';
import {Button, type ButtonProps} from 'antd';
import {type ReactNode, useLayoutEffect, useRef, useState} from 'react';
import styles from './ArticleHomeToolbar.module.css';

export type ArticleHomeToolbarAction = Pick<ButtonProps, 'autoInsertSpace' | 'disabled' | 'loading' | 'onClick' | 'type'> & {
  label: string;
  icon: ReactNode;
  hint?: string;
};

export default function ArticleHomeToolbar({children, actions, filtersLabel}: {
  children: ReactNode;
  actions: ArticleHomeToolbarAction[];
  filtersLabel: string;
}) {
  const rowRef = useRef<HTMLDivElement>(null);
  const filtersRef = useRef<HTMLDivElement>(null);
  const fullActionsRef = useRef<HTMLDivElement>(null);
  const [compact, setCompact] = useState(false);

  useLayoutEffect(() => {
    const row = rowRef.current;
    const filters = filtersRef.current;
    const fullActions = fullActionsRef.current;
    if (!row || !filters || !fullActions) return;
    const measure = () => {
      const available = row.getBoundingClientRect().width;
      if (!available) return;
      const gap = Number.parseFloat(getComputedStyle(row).columnGap) || 0;
      const required = filters.getBoundingClientRect().width + fullActions.getBoundingClientRect().width + gap;
      setCompact(required > available);
    };
    measure();
    if (typeof ResizeObserver === 'undefined') return;
    const observer = new ResizeObserver(measure);
    observer.observe(row);
    observer.observe(filters);
    observer.observe(fullActions);
    return () => observer.disconnect();
  }, []);

  return <div ref={rowRef} className={`${styles.row} tiny-scrollbar`}>
    <div className={`${styles.viewport} tiny-scrollbar`} role="group" aria-label={filtersLabel}
         tabIndex={compact ? 0 : undefined}>
      <div ref={filtersRef} className={styles.filters}>{children}</div>
    </div>
    <div className={styles.actions}>
      {actions.map(({label, icon, hint, ...button}) =>
        <ArticleTooltip key={label} label={label} title={hint ?? (compact ? label : null)} wrapTrigger>
          <Button {...button} icon={compact ? icon : undefined}>{compact ? null : label}</Button>
        </ArticleTooltip>)}
    </div>
    {/* Measure the full labels even when the live buttons use icons. */}
    <div className={styles.probe} aria-hidden inert>
      <div ref={fullActionsRef} className={styles.actions}>
        {actions.map(({label, type, autoInsertSpace, loading}) =>
          <Button key={label} type={type} autoInsertSpace={autoInsertSpace} loading={loading}>{label}</Button>)}
      </div>
    </div>
  </div>;
}
