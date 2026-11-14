import {ArrowDownOutlined, ArrowUpOutlined} from '@ant-design/icons';
import {DiffEditor, type DiffOnMount, loader} from '@monaco-editor/react';
import {Button, Space} from 'antd';
import {useCallback, useEffect, useLayoutEffect, useMemo, useRef, useState} from 'react';
import {useThemeContext} from '@/contexts/ThemeContext';
import {i18nText} from '@/utils/i18n';

const messages = 'app.article.historysidebar.articlehistorycompare.';
const options = {
  automaticLayout: true,
  readOnly: true,
  originalEditable: false,
  renderSideBySide: true,
  useInlineViewWhenSpaceIsLimited: true,
  renderSideBySideInlineBreakpoint: 640,
  renderMarginRevertIcon: false,
  renderGutterMenu: false,
  ignoreTrimWhitespace: false,
  diffWordWrap: 'on',
  wordWrap: 'on',
  wordWrapOverride1: 'on',
  wordWrapOverride2: 'on',
  wrappingIndent: 'same',
  minimap: {enabled: false},
  scrollBeyondLastLine: false,
  scrollBeyondLastColumn: 0,
} as const;

export function ArticleHistoryDiff({original, modified, language = 'plaintext', originalLabel, modifiedLabel}: {
  original: string;
  modified: string;
  language?: string;
  originalLabel?: string;
  modifiedLabel?: string;
}) {
  const {isDark} = useThemeContext();
  const editorRef = useRef<Parameters<DiffOnMount>[0] | null>(null);
  const subscription = useRef<{ dispose: () => void } | null>(null);
  const [loadFailed, setLoadFailed] = useState(false);
  const [count, setCount] = useState<number>();
  const [index, setIndex] = useState(-1);
  const editorOptions = useMemo(() => ({
      ...options,
      originalAriaLabel: originalLabel,
      modifiedAriaLabel: modifiedLabel
    }),
    [originalLabel, modifiedLabel]);

  useLayoutEffect(() => () => {
    const editor = editorRef.current;
    if (!editor) return;
    subscription.current?.dispose();
    subscription.current = null;
    editorRef.current = null;
    // The React wrapper disposes its models before disposing the widget.
    const models = editor.getModel();
    editor.setModel(null);
    models?.original.dispose();
    models?.modified.dispose();
  }, []);

  useEffect(() => {
    const loading = loader.init();
    let active = true;
    const timeout = window.setTimeout(() => setLoadFailed(true), 12000);
    void loading.then(() => window.clearTimeout(timeout), () => window.clearTimeout(timeout));
    void loading.catch(() => {
      if (active) setLoadFailed(true);
    });
    return () => {
      active = false;
      window.clearTimeout(timeout);
      loading.cancel();
    };
  }, []);

  const mount: DiffOnMount = useCallback(editor => {
    editorRef.current = editor;
    const update = () => {
      const changes = editor.getLineChanges();
      setCount(changes?.length);
      setIndex(-1);
    };
    subscription.current?.dispose();
    subscription.current = editor.onDidUpdateDiff(update);
    update();
  }, []);

  function jump(direction: -1 | 1) {
    const editor = editorRef.current;
    const changes = editor?.getLineChanges();
    if (!editor || !changes?.length) return;
    const next = index < 0 ? (direction === 1 ? 0 : changes.length - 1)
      : (index + direction + changes.length) % changes.length;
    const change = changes[next];
    editor.getOriginalEditor().revealLineInCenter(Math.max(1, change.originalStartLineNumber));
    editor.getModifiedEditor().revealLineInCenter(Math.max(1, change.modifiedStartLineNumber));
    setIndex(next);
  }

  if (loadFailed) return <div className="flex min-h-0 flex-1 flex-col overflow-auto p-3">
    <p role="alert">{i18nText('app.article.versions.diffUnavailable')}</p>
    <div className="grid gap-3 sm:grid-cols-2">
      {[{text: original, label: originalLabel ?? i18nText(messages + 'fd9a5c58')},
        {text: modified, label: modifiedLabel ?? i18nText(messages + 'b24c8a0a')}].map(({text, label}, side) =>
        <div key={side} className="min-w-0">
          <h3 className="text-sm">{label}</h3>
          <pre className="whitespace-pre-wrap break-words">{text}</pre>
        </div>)}
    </div>
  </div>;

  return <div className="flex min-h-0 flex-1 flex-col">
    <div className="flex flex-wrap items-center justify-end gap-2 px-3 py-1">
      <span role="status" className="text-xs">
        {count === 0 ? i18nText(messages + '9fa8804d') : count === undefined ? ''
          : index < 0 ? i18nText('app.article.versions.diffCount', {count}) : `${index + 1}/${count}`}
      </span>
      <Space.Compact>
        <Button size="small" aria-label={i18nText(messages + '1146d73c')} icon={<ArrowUpOutlined/>}
                disabled={!count} onClick={() => jump(-1)}/>
        <Button size="small" aria-label={i18nText(messages + 'f6f6809a')} icon={<ArrowDownOutlined/>}
                disabled={!count} onClick={() => jump(1)}/>
      </Space.Compact>
    </div>
    <div className="min-h-0 flex-1">
      <DiffEditor original={original} modified={modified} language={language}
                  theme={isDark ? 'vs-dark' : 'light'} onMount={mount}
                  loading={i18nText('app.article.versions.diffLoading')}
                  options={editorOptions}/>
    </div>
  </div>;
}
