import type {Node as ProseMirrorNode} from '@tiptap/pm/model';
import {NodeViewWrapper, type ReactNodeViewProps} from '@tiptap/react';
import {App, Input} from 'antd';
import {ChevronDownIcon, ChevronUpIcon, CopyIcon, EditIcon, TrashIcon, Undo2Icon} from 'lucide-react';
import {type ComponentRef, useEffect, useId, useMemo, useRef, useState} from 'react';
import ArticleTooltip from '@/components/Article/components/ArticleTooltip';
import {
  articleNodeActionButtonClassName,
  articleNodeActionIconClassName
} from '@/components/Article/components/articleNodeActionStyles';
import {Button} from '@/components/ui/button';
import ClipboardUtil from '@/utils/ClipboardUtil';
import {i18nText} from '@/utils/i18n';
import {useArticleNodeEditable} from '../articleEditorMode';
import {openMathFormulaEditor} from './openMathFormulaEditor';
import {renderMathFormula} from './renderMathFormula';

const messages = 'app.article.mathformula.block.';

export function BlockMathView({editor, extension, getPos, node, enableClickEdit}: ReactNodeViewProps & {
  enableClickEdit: boolean
}) {
  const {message} = App.useApp();
  const editable = useArticleNodeEditable(editor);
  const errorId = useId();
  const [draft, setDraft] = useState<{ node: ProseMirrorNode; value: string; invalid?: boolean }>();
  const [collapsed, setCollapsed] = useState(false);
  const textareaRef = useRef<ComponentRef<typeof Input.TextArea>>(null);
  const latex: string = node.attrs.latex ?? '';
  const {katexOptions} = extension.options;
  const preview = useMemo(() => renderMathFormula(latex, katexOptions), [latex, katexOptions]);
  const activeDraft = editable && draft?.node === node ? draft : undefined;
  const showFormula = editable || !collapsed;

  useEffect(() => {
    setDraft(undefined);
  }, [editable, node]);

  function commitDraft() {
    if (!activeDraft || !editor.isEditable || editor.isDestroyed) return;
    const pos = getPos();
    if (pos === undefined || editor.state.doc.nodeAt(pos) !== node) {
      setDraft(undefined);
      return;
    }
    const value = activeDraft.value.trim();
    if (!value || renderMathFormula(value, katexOptions).error) {
      setDraft({...activeDraft, invalid: true});
      return;
    }
    setDraft(undefined);
    if (activeDraft.value !== latex && value !== latex) editor.commands.updateBlockMath({pos, latex: value});
  }

  function deleteFormula() {
    if (!editable || !editor.isEditable || editor.isDestroyed) return;
    const pos = getPos();
    if (pos === undefined || editor.state.doc.nodeAt(pos) !== node) return;
    editor.chain().focus().deleteBlockMath({pos}).run();
  }

  async function copyLatex() {
    if (await ClipboardUtil.writeText(latex)) {
      message.success?.(i18nText(messages + 'copied'));
    } else {
      message.error?.(i18nText('app.article.table.clipboardError'));
    }
  }

  function restoreLatex() {
    setDraft({node, value: latex});
    textareaRef.current?.focus({preventScroll: true});
  }

  const CollapseIcon = collapsed ? ChevronDownIcon : ChevronUpIcon;

  // KaTeX 生成数学标记并转义输入。
  const math = <span className="block-math-inner">
    {preview.html ? <span dangerouslySetInnerHTML={{__html: preview.html}}/> : latex}
  </span>;

  return <NodeViewWrapper
    className={`tiptap-mathematics-render relative min-h-[44px]${preview.error && showFormula && !activeDraft ? ' block-math-error' : ''}`}
    contentEditable={false}
    data-type="block-math"
    data-latex={latex}
    style={activeDraft ? {paddingTop: 40} : undefined}
  >
    <div className="absolute top-[8px] right-[10px] z-10 flex gap-1">
      {editable && <ArticleTooltip label={i18nText('app.article.mathformula.mathformulamodal.480646f1')}>
        <Button size="icon" variant="secondary" className={articleNodeActionButtonClassName}
                onClick={() => openMathFormulaEditor(editor, getPos, 'block')}>
          <EditIcon className={articleNodeActionIconClassName} strokeWidth={3}/>
        </Button>
      </ArticleTooltip>}
      <ArticleTooltip label={i18nText(messages + 'copy')}>
        <Button size="icon" variant="secondary" className={articleNodeActionButtonClassName}
                onClick={() => void copyLatex()}>
          <CopyIcon className={articleNodeActionIconClassName} strokeWidth={3}/>
        </Button>
      </ArticleTooltip>
      {editable && <ArticleTooltip label={i18nText(messages + 'delete')}>
        <Button size="icon" variant="destructive" className={articleNodeActionButtonClassName}
                onMouseDown={event => event.preventDefault()} onClick={deleteFormula}>
          <TrashIcon className={articleNodeActionIconClassName} strokeWidth={3}/>
        </Button>
      </ArticleTooltip>}
      {!editable && <ArticleTooltip label={i18nText(messages + (collapsed ? 'expand' : 'collapse'))}>
        <Button size="icon" variant="secondary" className={articleNodeActionButtonClassName}
                aria-expanded={!collapsed} onClick={() => setCollapsed(value => !value)}>
          <CollapseIcon className={articleNodeActionIconClassName} strokeWidth={3}/>
        </Button>
      </ArticleTooltip>}
    </div>
    {activeDraft ? <div onBlur={event => {
      if (!event.currentTarget.contains(event.relatedTarget)) commitDraft();
    }}>
      <Input.TextArea ref={textareaRef} autoFocus autoSize={{minRows: 2, maxRows: 8}} spellCheck={false}
                      aria-label={i18nText(messages + 'latexLabel')}
                      aria-invalid={activeDraft.invalid || undefined}
                      aria-describedby={activeDraft.invalid ? errorId : undefined}
                      status={activeDraft.invalid ? 'error' : undefined}
                      value={activeDraft.value}
                      onChange={event => setDraft({...activeDraft, value: event.target.value})}/>
      {activeDraft.invalid && <div className="mt-1 flex items-center gap-1 text-left text-error">
        <span id={errorId} role="alert">{i18nText(messages + 'invalid')}</span>
        <ArticleTooltip label={i18nText(messages + 'restore')}>
          <Button size="icon" variant="secondary" className={articleNodeActionButtonClassName}
                  onMouseDown={event => event.preventDefault()} onClick={restoreLatex}>
            <Undo2Icon className={articleNodeActionIconClassName} strokeWidth={3}/>
          </Button>
        </ArticleTooltip>
      </div>}
    </div> : editable && enableClickEdit
      ? <button type="button" className="block-math-trigger" aria-label={i18nText(messages + 'editInPlace')}
                onClick={() => setDraft({node, value: latex})}>{math}</button>
      : showFormula && math}
  </NodeViewWrapper>;
}
