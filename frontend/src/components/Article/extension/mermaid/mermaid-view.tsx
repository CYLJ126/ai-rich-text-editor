import {articleRandomId} from '@/services/arte-article/browserCrypto';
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
import mermaid from "mermaid";
import {useCallback, useEffect, useRef, useState} from "react";
import {MermaidInputDialog} from "./mermaid-input-dialog";
import {useArticleNodeEditable} from '../articleEditorMode';
import ClipboardUtil from "@/utils/ClipboardUtil";

/**
 * 从 TipTap Node 中正确提取带换行的文本
 * hardBreak 节点需要转换为 \n
 */
function extractCodeFromNode(node: any): string {
  const lines: string[] = [];
  let currentLine = "";

  node.forEach((child: any) => {
    if (child.type.name === "hardBreak") {
      lines.push(currentLine);
      currentLine = "";
    } else {
      currentLine += child.text ?? "";
    }
  });

  // 推入最后一行
  lines.push(currentLine);

  return lines.join("\n");
}

// ─── Mermaid 视图 ───
export function MermaidView({
                              editor,
                              getPos,
                              node,
                              HTMLAttributes,
                              extension,
                            }: ReactNodeViewProps) {
  const editable = useArticleNodeEditable(editor);
  const containerRef = useRef<HTMLDivElement | null>(null);
  const [openMermaidInputDialog, setOpenMermaidInputDialog] = useState(false);
  const [isCopied, setIsCopied] = useState(false);
  const [error, setError] = useState<string>();
  const {options} = extension;

  // 正确提取代码（包含换行符）
  const code = extractCodeFromNode(node);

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

  const renderDiagram = useCallback(async () => {
    // 重置错误状态
    setError(undefined);

    if (!code.trim()) {
      return;
    }

    try {
      // 使用提取出的、含换行的 code
      const id = "m-" + articleRandomId();
      const result = await mermaid.render(id, code);
      if (containerRef.current) {
        containerRef.current.innerHTML = result.svg;
      }
    } catch (error: any) {
      console.error("Mermaid render error:", error);
      // 提取更友好的错误信息
      const message =
        error?.message ?? error?.str ?? "Unknown mermaid render error";
      setError(message);
    }
  }, [code]);

  useEffect(() => {
    renderDiagram().then();
  }, [renderDiagram]);

  useEffect(() => {
    if (!editable) setOpenMermaidInputDialog(false);
  }, [editable]);

  return (
    <NodeViewWrapper>
      <NodeViewContent hidden />

      {error ? (
        <div className="w-full p-2">
          <Alert variant="destructive" className="mt-2">
            <p className="text-sm font-medium">{i18nText("app.article.mermaid.mermaidview.043407b5")}</p>
            <p className="text-xs mt-1 whitespace-pre-wrap break-all">
              {error}
            </p>
          </Alert>
        </div>
      ) : (
        <div
          ref={containerRef}
          className={cn(options.HTMLAttributes.class, HTMLAttributes.class)}
        />
      )}

      <div className="absolute flex space-x-1 top-2 right-2">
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
