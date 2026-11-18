import React from 'react';
import {createRoot} from 'react-dom/client';
import type {Editor} from '@tiptap/core';
import {useArticleCanvasWorkspace} from '../../src/components/Article/extension/canvas/ArticleCanvasWorkspace';
import {canvasWorkKey, persistCanvasWork} from '../../src/components/Article/extension/canvas/articleCanvasRecovery';

const editor = {
  state: {
    selection: {$from: {depth: 0}},
    doc: {childCount: 1, firstChild: {type: {name: 'paragraph'}, textContent: ''}}
  }
} as unknown as Editor;

function Harness() {
  const canvas = useArticleCanvasWorkspace({
    editor, enabled: true, aiEnabled: true, editable: true, subjectId: 'fixture', articleVersion: 1,
    target: {scope: {tenantId: 'tenant', workspaceId: 'workspace'}, articleId: 'article'},
    branch: {kind: 'FORMAL', revisionNo: 1}, reserve: () => () => {
    }, applied: async () => true,
  });
  return <>
    <button id="open" onClick={() => canvas.openNew('mindmap')}>打开思维导图</button>
    <button id="drawio" onClick={() => canvas.context.open('drawio-node')}>编辑 Draw.io</button>
    <button id="edit" onClick={() => void (async () => {
      const target = {scope: {tenantId: 'tenant', workspaceId: 'workspace'}, articleId: 'article'};
      const branch = {kind: 'FORMAL' as const, revisionNo: 1};
      await persistCanvasWork({
        ...target,
        branch,
        position: {kind: 'REPLACE', nodeId: 'canvas-node', nodeDigest: 'node-digest'},
        key: canvasWorkKey('fixture', target, branch, 'saved-local'),
        editorInstance: 'saved-local',
        title: '本机草稿',
        canvasType: 'mindmap',
        source: JSON.stringify({nodeData: {id: 'root', topic: '本机草稿', root: true}}),
        coverPage: 1,
        updatedAt: Date.now()
      });
      canvas.context.open('canvas-node');
    })()}>编辑文章画布
    </button>
    {canvas.ui}</>;
}

createRoot(document.getElementById('root')!).render(<Harness/>);
