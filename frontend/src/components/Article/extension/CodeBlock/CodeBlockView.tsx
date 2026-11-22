// Portions adapted from https://github.com/phyohtetarkar/tiptap-block-editor
// Copyright (c) 2025 Phyo Htet Arkar
// SPDX-License-Identifier: MIT
// See LICENSES/tiptap-block-editor-MIT.txt in the repository root.

import {CheckOutlined, CopyOutlined, DeleteOutlined, DownOutlined, UpOutlined,} from '@ant-design/icons';
import {NodeViewContent, NodeViewWrapper, type ReactNodeViewProps,} from '@tiptap/react';
import {Button, Input, Popover} from 'antd';
import {createStyles} from 'antd-style';
import {common} from 'lowlight';
import {TextWrap} from 'lucide-react';
import {useEffect, useLayoutEffect, useMemo, useRef, useState} from 'react';
import ArticleTooltip from '@/components/Article/components/ArticleTooltip';
import {i18nText} from '@/utils/i18n';
import {useArticleNodeEditable} from '../articleEditorMode';

const useStyles = createStyles(({ css, token }) => ({
  wrapper: css`
    margin: 1.5rem 0;
    border-radius: ${token.borderRadius}px;
    overflow: hidden;
    border: 1px solid #374151;
    font-family: "Fira Code", "Cascadia Code", "JetBrains Mono", monospace;
  `,

  header: css`
    display: flex;
    align-items: center;
    gap: 8px;
    padding: 6px 12px;
    background-color: #151f2d;
    border-bottom: 1px solid #414e65;
  `,

  langLabel: css`
    display: flex;
    align-items: center;
    gap: 4px;
    color: #9ca3af;
    font-size: 13px;
    padding: 2px 6px;
    border-radius: 4px;
    border: none;
    background: transparent;
    transition: color 0.2s, background 0.2s;

    &:is(button) {
      cursor: pointer;

      &:hover {
        color: #f3f4f6;
        background: #374151;
      }
    }
  `,

  headerActions: css`
    margin-left: auto;
    display: flex;
    align-items: center;
    gap: 8px;
  `,

  iconBtn: css`
    color: #9ca3af !important;
    background: transparent !important;
    border: none !important;
    box-shadow: none !important;
    padding: 4px !important;
    height: auto !important;
    line-height: 1 !important;

    &:hover {
      color: #f3f4f6 !important;
    }

    &[aria-pressed='true'] {
      color: #f3f4f6 !important;
      background: #374151 !important;
    }

    &:disabled {
      opacity: 0.5 !important;
      cursor: not-allowed !important;
    }
  `,

  codeBody: css`
    display: flex;
    background-color: #1f2937;
    overflow-x: auto;
    /* 隐藏滚动条但保留滚动 */
    scrollbar-width: thin;
    scrollbar-color: #374151 transparent;

    &[data-code-wrap='true'] > pre {
      min-width: 0;

      > code {
        white-space: pre-wrap !important;
        overflow-wrap: anywhere;
      }
    }

    &::-webkit-scrollbar {
      height: 6px;
    }
    &::-webkit-scrollbar-track {
      background: transparent;
    }
    &::-webkit-scrollbar-thumb {
      background-color: #374151;
      border-radius: 3px;
    }
  `,

  lineNumbers: css` // 行号样式
    position: sticky;
    left: 0;
    top: 0;
    padding: 12px 8px 12px 8px;
    background-color: #1f2937;
    color: rgba(156, 163, 175, 0.6);
    text-align: right;
    user-select: none;
    font-size: 14px;
    line-height: 1.5;
    min-width: 50px;
    border-right: 1px solid #374151;
  `,

  lineNumber: css`
    display: block;
    line-height: 1.5;
  `,

  pre: css`
    margin: 0 !important;
    padding: 12px !important;
    background: transparent !important;
    font-size: 14px !important;
    line-height: 1.5 !important;
    flex: 1;
    overflow: visible;
  `,

  code: css`
    display: block;
    background: transparent !important;
    color: #e5e7eb !important;
    font-family: inherit !important;
    font-size: inherit !important;
    white-space: pre !important;
    padding: 0 !important;
  `,

  // 下拉内容
  popoverContent: css`
    padding: 0;
    width: 160px;
  `,

  searchInput: css`
    margin: 6px;
    width: calc(100% - 12px);
  `,

  langList: css`
    max-height: 240px;
    overflow-y: auto;
    padding-left: 3px;

    scrollbar-width: thin;
    scrollbar-color: #d9d9d9 transparent;
    &::-webkit-scrollbar {
      width: 4px;
    }
    &::-webkit-scrollbar-thumb {
      background-color: #d9d9d9;
      border-radius: 2px;
    }
  `,

  langItem: css`
    padding: 5px 8px;
    border-radius: 4px;
    cursor: pointer;
    font-size: 13px;
    transition: background 0.15s;

    &:hover {
      background: var(--ant-color-fill-secondary);
    }
  `,

  langItemActive: css`
    background: var(--ant-color-fill-secondary);
    color: var(--ant-color-primary);
    font-weight: 500;
  `,
}));

function getWrappedLineRows(code: HTMLElement) {
  const lineHeight = Number.parseFloat(getComputedStyle(code).lineHeight);
  const {top, width} = code.getBoundingClientRect();
  if (!lineHeight || !width) return [0];

  const rows = [0];
  const walker = document.createTreeWalker(code, NodeFilter.SHOW_TEXT);
  const range = document.createRange();
  for (let text = walker.nextNode(); text; text = walker.nextNode()) {
    const value = text.nodeValue ?? '';
    for (let index = value.indexOf('\n'); index !== -1; index = value.indexOf('\n', index + 1)) {
      range.setStart(text, index);
      range.setEnd(text, index + 1);
      // The line after each source newline starts one visual row below it.
      const lastRow = Math.round((range.getBoundingClientRect().top - top) / lineHeight);
      rows.push(Math.max(rows[rows.length - 1], lastRow) + 1);
    }
  }
  return rows;
}

// 代码扩展 - 代码块视图
const CodeBlockView = ({
  editor,
  extension,
  node,
  getPos,
                         updateAttributes,
}: ReactNodeViewProps) => {
  const { styles: s, cx } = useStyles();
  const editable = useArticleNodeEditable(editor);

  const [search, setSearch] = useState('');
  const [popoverOpen, setPopoverOpen] = useState(false);
  const [isCopied, setCopied] = useState(false);
  const [wrapCode, setWrapCode] = useState(false);
  const [wrappedLineRows, setWrappedLineRows] = useState<number[]>([]);
  const codeRef = useRef<HTMLElement>(null);
  // false-代码块正常显示；true-代码块折叠
  const [foldFlag, setFoldFlag] = useState(false);

  const codeLines = useMemo(
    () => node.textContent.split('\n'),
    [node.textContent],
  );
  const lineCount = codeLines.length;
  const canFold = lineCount > 3;
  const isFolded = foldFlag && canFold;
  const lineNumbers = isFolded ? [1, '…', lineCount] : codeLines.map((_, index) => index + 1);

  // 语言列表
  const languages = useMemo(() => {
    return Object.keys(common).sort();
  }, []);

  // 代码不足四行时保持展开
  useEffect(() => {
    if (!canFold) {
      setFoldFlag(false);
    }
  }, [canFold]);

  useEffect(() => {
    if (!editable) setPopoverOpen(false);
  }, [editable]);

  const languageClassPrefix =
    extension.options.languageClassPrefix ?? 'language-';
  const language: string = node.attrs.language ?? 'plaintext';

  useLayoutEffect(() => {
    const code = codeRef.current;
    if (!wrapCode || !code) return;

    const measure = () => {
      const rows = getWrappedLineRows(code);
      setWrappedLineRows(previous => previous.length === rows.length && previous.every((row, index) => row === rows[index])
        ? previous : rows);
    };
    measure();
    const observer = new ResizeObserver(measure);
    observer.observe(code);
    return () => observer.disconnect();
  }, [wrapCode, codeLines, isFolded, language]);

  // 过滤语言列表
  const filteredLanguages = useMemo(() => {
    if (!search.trim()) return languages;
    return languages.filter((l) =>
      l.toLowerCase().includes(search.toLowerCase()),
    );
  }, [languages, search]);

  // 复制代码
  const handleCopy = () => {
    if (isCopied) return;
    navigator.clipboard.writeText(node.textContent).then(() => {
      setCopied(true);
      setTimeout(() => setCopied(false), 2000);
    });
  };

  // 删除节点
  const handleDelete = () => {
    if (!editable || !editor.isEditable) return;
    const pos = getPos();
    if (pos === undefined) return;
    editor
      .chain()
      .focus()
      .command(({ tr }) => {
        tr.delete(pos, pos + node.nodeSize);
        return true;
      })
      .run();
  };

  // 切换语言
  const handleSelectLanguage = (lang: string) => {
    if (!editable || !editor.isEditable) return;
    updateAttributes({language: lang});
    editor.commands.focus(undefined, {scrollIntoView: false});
    setPopoverOpen(false);
    setSearch('');
  };

  // 语言选择器下拉内容
  const popoverContent = (
    <div className={s.popoverContent}>
      <Input
        size="small"
        placeholder={i18nText('app.common.search.placeholder')}
        className={s.searchInput}
        value={search}
        onChange={(e) => setSearch(e.target.value)}
        allowClear
        autoFocus
      />
      <div className={s.langList}>
        {filteredLanguages.length === 0 ? (
          <div style={{ padding: '8px', color: '#999', fontSize: 12 }}>
            {i18nText('app.common.noResults')}
          </div>
        ) : (
          filteredLanguages.map((l) => (
            <div
              key={l}
              className={cx(s.langItem, l === language && s.langItemActive)}
              onClick={() => handleSelectLanguage(l)}
            >
              {l}
            </div>
          ))
        )}
      </div>
    </div>
  );

  return (
    <NodeViewWrapper>
      <div className={s.wrapper}>
        {/* 顶栏 */}
        <div className={s.header}>
          {/* 语言选择器 */}
          {editable ? <Popover
            open={popoverOpen}
            onOpenChange={(open) => {
              setPopoverOpen(open);
              if (open) setSearch('');
            }}
            content={popoverContent}
            trigger="click"
            placement="bottomLeft"
            styles={{ container: { padding: 0 } }}
            arrow={false}
          >
            <button className={s.langLabel} type="button">
              <span>{language}</span>
              <DownOutlined style={{ fontSize: 11 }} />
            </button>
          </Popover> : <span className={s.langLabel}>{language}</span>}

          {/* 右侧操作按钮 */}
          <div className={s.headerActions}>
            {/* 复制 */}
            <ArticleTooltip label={i18nText('app.article.code.copy')} wrapTrigger>
              <Button
                type="text"
                size="small"
                className={s.iconBtn}
                disabled={isCopied}
                onClick={handleCopy}
                icon={
                  isCopied ? (
                    <CheckOutlined style={{color: '#4ade80'}}/>
                  ) : (
                    <CopyOutlined/>
                  )
                }
              />
            </ArticleTooltip>
            <ArticleTooltip label={i18nText('app.article.code.wrap')}>
              <Button
                type="text"
                size="small"
                className={s.iconBtn}
                aria-pressed={wrapCode}
                onMouseDown={(event) => event.preventDefault()}
                onClick={() => setWrapCode(previous => !previous)}
                icon={<TextWrap size={14} aria-hidden="true"/>}
              />
            </ArticleTooltip>
            {/* 删除 */}
            {editable && <ArticleTooltip label={i18nText('app.article.code.delete')}>
              <Button
                type="text"
                size="small"
                className={s.iconBtn}
                onClick={handleDelete}
                icon={<DeleteOutlined/>}
              />
            </ArticleTooltip>}
            {/* 展开收起 */}
            {canFold && (
              <ArticleTooltip label={i18nText('app.article.code.fold')}>
                <Button
                  type="text"
                  size="small"
                  className={s.iconBtn}
                  onClick={() => {
                    setFoldFlag(!foldFlag);
                  }}
                  icon={isFolded ? <DownOutlined/> : <UpOutlined/>}
                />
              </ArticleTooltip>
            )}
          </div>
        </div>

        {/* 代码区域 */}
        <div className={s.codeBody} data-code-wrap={wrapCode}>
          <div className={s.lineNumbers} aria-hidden="true">
            {lineNumbers.map((lineNumber, index) => {
              const extraRows = wrapCode ? (wrappedLineRows[index] ?? index) - index : 0;
              return <span key={lineNumber} className={s.lineNumber}
                           style={extraRows ? {transform: `translateY(${extraRows * 100}%)`} : undefined}>
                {lineNumber}
              </span>;
            })}
          </div>
          <pre className={s.pre}>
            <code ref={codeRef} className={cx(s.code, language ? `${languageClassPrefix}${language}` : undefined)}>
              {isFolded ? <>
                {[codeLines[0], '……', codeLines[lineCount - 1]].join('\n')}
                {codeLines[lineCount - 1] === '' && <br/>}
              </> : (
                <NodeViewContent style={{whiteSpace: 'inherit', display: 'block'}}/>
              )}
            </code>
          </pre>
        </div>
      </div>
    </NodeViewWrapper>
  );
};

export default CodeBlockView;
