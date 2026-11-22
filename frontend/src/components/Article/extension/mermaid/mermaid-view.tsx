// Portions adapted from https://github.com/phyohtetarkar/tiptap-block-editor
// Copyright (c) 2025 Phyo Htet Arkar
// SPDX-License-Identifier: MIT
// See LICENSES/tiptap-block-editor-MIT.txt in the repository root.
import ArticleTooltip from '@/components/Article/components/ArticleTooltip';
import {
  articleNodeActionButtonClassName,
  articleNodeActionIconClassName
} from '@/components/Article/components/articleNodeActionStyles';
import {i18nText} from '@/utils/i18n';
import {Button} from "@/components/ui/button";
import {Alert} from "@/components/ui/alert";
import {cn} from "@/lib/utils";
import {NodeViewContent, NodeViewWrapper, type ReactNodeViewProps} from "@tiptap/react";
import {CheckIcon, CopyIcon, EditIcon, TrashIcon} from "lucide-react";
import {useCallback, useEffect, useLayoutEffect, useRef, useState} from "react";
import {MermaidInputDialog} from "./mermaid-input-dialog";
import {useArticleNodeEditable} from '../articleEditorMode';
import ClipboardUtil from "@/utils/ClipboardUtil";
import {MermaidPreview} from './mermaid-preview';
import {getMermaidCode, useMermaidDiagram} from './useMermaidDiagram';

// ─── Mermaid 视图 ───
export function MermaidView({
                              editor,
                              getPos,
                              node,
                              HTMLAttributes,
                              extension,
                            }: ReactNodeViewProps) {
  const editable = useArticleNodeEditable(editor);
  const containerRef = useRef<HTMLDivElement>(null);
  const [openMermaidInputDialog, setOpenMermaidInputDialog] = useState(false);
  const [isCopied, setIsCopied] = useState(false);
  const {options} = extension;

  const code = getMermaidCode(node);
  const diagram = useMermaidDiagram(code);

  useLayoutEffect(() => {
    if (containerRef.current) containerRef.current.innerHTML = diagram?.svg ?? '';
  }, [diagram]);

  const deleteNode = useCallback(() => {
    const pos = getPos();
    if (pos === undefined) {
      return;
    }

    editor.chain().focus().command(({tr}) => {
        tr.delete(pos, pos + node.nodeSize);
        return true;
      })
      .run();
  }, [editor, getPos, node.nodeSize]);

  const copyCode = useCallback(async () => {
    if (isCopied) {
      return;
    }

    if (await ClipboardUtil.writeText(code)) {
      setIsCopied(true);
      window.setTimeout(() => setIsCopied(false), 2000);
    }
  }, [code, isCopied]);

  useEffect(() => {
    if (!editable) setOpenMermaidInputDialog(false);
  }, [editable]);

  return (
    <NodeViewWrapper>
      <NodeViewContent hidden />

      {diagram?.error !== undefined ? (
        <div className="w-full p-2">
          <Alert variant="destructive" className="mt-2">
            <p className="text-sm font-medium">{i18nText("app.article.mermaid.mermaidview.043407b5")}</p>
            <p data-mermaid-render-error className="text-xs mt-1 whitespace-pre-wrap break-all">
              {diagram.error}
            </p>
          </Alert>
        </div>
      ) : (
        <div
          ref={containerRef}
          data-mermaid-render
          className={cn(options.HTMLAttributes.class, HTMLAttributes.class)}
        />
      )}

      <div className="absolute flex space-x-1 top-2 right-2">
        <MermaidPreview editor={editor} getPos={getPos} ready={!!diagram?.svg}/>
        <ArticleTooltip label={i18nText("app.article.code.copy")} wrapTrigger>
          <Button
            variant="secondary"
            size="icon"
            className={articleNodeActionButtonClassName}
            disabled={isCopied}
            onClick={copyCode}
          >
            {isCopied ? (
              <CheckIcon className="text-green-500" strokeWidth={3}/>
            ) : (
              <CopyIcon className={articleNodeActionIconClassName} strokeWidth={3}/>
            )}
          </Button>
        </ArticleTooltip>
        {editable && (
          <>
            <ArticleTooltip label={i18nText('app.article.mermaid.mermaidview.edit')}>
              <Button
                variant="secondary"
                size="icon"
                className={articleNodeActionButtonClassName}
                onClick={() => setOpenMermaidInputDialog(true)}
              >
                <EditIcon className={articleNodeActionIconClassName} strokeWidth={3}/>
              </Button>
            </ArticleTooltip>
            <ArticleTooltip label={i18nText('app.article.mermaid.mermaidview.delete')}>
              <Button
                variant="destructive"
                size="icon"
                className={articleNodeActionButtonClassName}
                onClick={() => {
                  if (editable && editor.isEditable) deleteNode();
                }}
              >
                <TrashIcon className={articleNodeActionIconClassName} strokeWidth={3}/>
              </Button>
            </ArticleTooltip>
          </>
        )}
      </div>

      <MermaidInputDialog
        value={code}
        isOpen={editable && openMermaidInputDialog}
        onOpenChange={setOpenMermaidInputDialog}
        onInsert={(newCode) => {
          if (!editable || !editor.isEditable) return;
          const pos = getPos();
          if (pos === undefined) {
            return;
          }
          editor
            .chain()
            .focus()
            .setNodeSelection(pos)
            .updateMermaid({code: newCode})
            .run();
          setOpenMermaidInputDialog(false);
        }}
      />
    </NodeViewWrapper>
  );
}
