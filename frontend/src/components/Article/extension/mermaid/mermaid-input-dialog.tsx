// Portions adapted from https://github.com/phyohtetarkar/tiptap-block-editor
// Copyright (c) 2025 Phyo Htet Arkar
// SPDX-License-Identifier: MIT
// See LICENSES/tiptap-block-editor-MIT.txt in the repository root.

import {i18nText} from '@/utils/i18n';
import {Button, Input, Modal, Typography} from "antd";
import mermaid from "mermaid";
import {type KeyboardEvent, useEffect, useRef, useState} from "react";
import {useEditorDialogShortcut} from '../../components/editor/editorDialogShortcut';

const {Text} = Typography;

// 全局只初始化一次 mermaid
let mermaidInitialized = false;

function ensureMermaidInit() {
  if (!mermaidInitialized) {
    mermaid.initialize({
      startOnLoad: false,
      // 使用 loose 安全级别，避免某些图表被过滤
      securityLevel: "loose",
      theme: "default",
    });
    mermaidInitialized = true;
  }
}

export function MermaidInputDialog({
                                     value,
                                     isOpen,
                                     onOpenChange,
                                     onInsert,
                                   }: {
  value?: string;
  isOpen: boolean;
  onOpenChange: (open: boolean) => void;
  onInsert?: (code: string) => void;
}) {
  const [code, setCode] = useState(value ?? "");
  const [error, setError] = useState<string>();
  const [loading, setLoading] = useState(false);
  const parseRequest = useRef<symbol | null>(null);
  const shortcut = useEditorDialogShortcut();

  const handleSubmit = async () => {
    if (parseRequest.current || !code.trim()) return;
    const request = Symbol();
    parseRequest.current = request;
    setError(undefined);
    setLoading(true);

    try {
      ensureMermaidInit();
      // 使用 mermaid.parse 第二个参数传 { suppressErrors: false }
      await mermaid.parse(code, {suppressErrors: false});

      if (parseRequest.current === request) {
        onInsert?.(code);
      }
    } catch (err: any) {
      if (parseRequest.current === request) {
        const message =
          err?.message ?? err?.str ?? i18nText("app.article.mermaid.mermaidinputdialog.6f7612ef");
        setError(message);
      }
    } finally {
      if (parseRequest.current === request) {
        parseRequest.current = null;
        setLoading(false);
      }
    }
  };

  const handleCancel = () => {
    parseRequest.current = null;
    setLoading(false);
    onOpenChange(false);
  };

  const handleKeyDown = (event: KeyboardEvent) => {
    if (event.key === "Escape" && !event.nativeEvent.isComposing) {
      event.preventDefault();
      event.stopPropagation();
      handleCancel();
      return;
    }

    if (shortcut) {
      shortcut.wrapProps.onKeyDownCapture(event);
      return;
    }

    if ((event.metaKey || event.ctrlKey) && event.key === "Enter") {
      event.preventDefault();
      if (!loading && code.trim().length > 0) {
        void handleSubmit();
      }
    }
  };

  useEffect(() => {
    ensureMermaidInit();
  }, []);

  useEffect(() => {
    if (isOpen) {
      setCode(value ?? "");
      setError(undefined);
    }
  }, [isOpen, value]);

  useEffect(() => {
    if (!isOpen) return;
    setLoading(false);
    return () => {
      parseRequest.current = null;
    };
  }, [isOpen]);

  return (
    <Modal
      wrapProps={shortcut ? {onKeyDownCapture: handleKeyDown} : undefined}
      open={isOpen}
      title={i18nText("app.article.mermaid.mermaidinputdialog.f9aecd74")}
      width={shortcut ? "max(55%, min(360px, calc(100vw - 32px)))" : "55%"}
      mask={{closable: false}} // 点击遮罩层不关闭，对应 disablePointerDismissal
      onCancel={handleCancel}
      keyboard
      closable={false}
      destroyOnHidden
      footer={
        <div style={{display: "flex", justifyContent: "flex-end", flexWrap: shortcut ? "wrap" : undefined, gap: 8}}>
          <Button {...shortcut?.cancelButtonProps}
                  onClick={handleCancel}>{i18nText("app.article.mermaid.mermaidinputdialog.cf744d77")}</Button>
          <Button
            {...shortcut?.okButtonProps}
            type="primary"
            disabled={code.trim().length === 0}
            loading={loading}
            onClick={handleSubmit}
          >
            {value ? i18nText("app.article.mermaid.mermaidinputdialog.3948bca5") : i18nText("app.article.mermaid.mermaidinputdialog.12bb7e7c")}
          </Button>
        </div>
      }
    >
      <Input.TextArea
        id="mermaid-code"
        className="overflow-auto scrollbar-none"
        autoSize={{minRows: 15, maxRows: 25}}
        value={code}
        onKeyDown={shortcut ? undefined : handleKeyDown}
        onChange={(e) => {
          setCode(e.target.value);
          // 输入时清除旧错误
          if (error) setError(undefined);
        }}
        placeholder={`graph TD\n    A[Start] --> B{Is it?}\n    B -- Yes --> C[OK]\n    B -- No --> D[End]`}
      />
      {error && (
        <Text
          type="danger"
          style={{
            marginTop: 6,
            fontSize: 12,
            whiteSpace: "pre-wrap",
            wordBreak: "break-all",
          }}
        >
          {error}
        </Text>
      )}
    </Modal>
  );
}
