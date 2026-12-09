// Portions adapted from https://github.com/phyohtetarkar/tiptap-block-editor
// Copyright (c) 2025 Phyo Htet Arkar
// SPDX-License-Identifier: MIT
// See LICENSES/tiptap-block-editor-MIT.txt in the repository root.

import {type Editor, Extension, type Range} from "@tiptap/core";
import {PluginKey, type Transaction} from "@tiptap/pm/state";
import {isInTable} from "@tiptap/pm/tables";
import Suggestion, {type SuggestionOptions} from "@tiptap/suggestion";

type OnCommandSelect = (props: { editor: Editor; range: Range }) => void;

export interface SuggestionItem {
  id: string;
  title: string;
  description: string;
  keywords: string[];
  command: OnCommandSelect;
}

export interface SlashCommandNodeAttrs {
  command: OnCommandSelect;
}

export interface SlashCommandOptions<Item extends SuggestionItem = any> {
  /**
   * 命令建议选项。
   * @default {}
   * @example { char: '/', pluginKey: slashCommandPluginKey, command: ({ editor, range, props }) => { ... } }
   */
  suggestion: Omit<SuggestionOptions<Item, SlashCommandNodeAttrs>, "editor">;
}

/**
 * 斜杠命令扩展 key。
 */
export const slashCommandPluginKey = new PluginKey<{ active: boolean; range: Range }>("slashCommand");

/**
 * 斜杠命令扩展，输入 / 后显示命令列表，点击命令后执行命令。
 */
export const SlashCommand = Extension.create<SlashCommandOptions>({
  name: "slashCommand",

  addOptions() {
    return {
      suggestion: {
        char: "/",
        allowedPrefixes: null,
        pluginKey: slashCommandPluginKey,
        command: ({editor, range, props}) => {
          const active = slashCommandPluginKey.getState(editor.state);
          // 快速输入后按 Enter 时，菜单渲染可能仍持有上一帧的搜索范围。
          if (active?.active && active.range.from === range.from) {
            props.command({editor, range: active.range});
          }
        },
        allow: ({state, range}) => {
          const $slash = state.doc.resolve(range.from);
          return !isInTable(state) && !$slash.parent.type.spec.code &&
            !$slash.nodeAfter?.marks.some(mark => mark.type.name === 'code' || mark.type.name === 'link') &&
            !/\b(?:https?|ftp):(?:\/\/[^\s]*|\/)?$/i.test($slash.nodeBefore?.text ?? '');
        },
        shouldShow: ({editor, range, transaction}) => {
          const original = transaction.getMeta('appendedTransaction') as Transaction | undefined;
          if ((original ?? transaction).getMeta('paste')) return false;

          const mapping = original?.mapping.slice() ?? transaction.mapping;
          if (original) mapping.appendMapping(transaction.mapping);
          const previous = slashCommandPluginKey.getState(editor.state);
          // 将搜索范围随编辑映射，光标移入右侧原文时关闭菜单。
          if (previous?.active && mapping.map(previous.range.from, -1) === range.from) {
            return mapping.map(previous.range.to, 1) === range.to;
          }
          // 新菜单只在插入斜杠时开启，跳过正文中已有的斜杠。
          return mapping.invert().mapResult(range.from + 1, -1).deleted;
        },
      },
    };
  },

  addProseMirrorPlugins() {
    return [
      Suggestion({
        editor: this.editor,
        ...this.options.suggestion,
      }),
    ];
  },
});
