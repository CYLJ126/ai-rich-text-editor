export const getLocale = () => 'zh-CN';
export const history = {};
export const getIntl = () => ({formatMessage: ({defaultMessage}: { defaultMessage: string }) => defaultMessage});
export const useModel = () => ({});

export async function request(path: string, options: { data?: any; getResponse?: boolean } = {}) {
  const node = {kind: 'REPLACE', nodeId: 'canvas-node', nodeDigest: 'node-digest'};
  const source = (title: string) => ({
    canvasType: 'mindmap',
    title,
    source: JSON.stringify({nodeData: {id: 'root', topic: title, root: true}}),
    sourceDigest: 'digest',
    coverPage: 1
  });
  const draft = {
    receipt: {
      canvasDraftId: 'remote',
      canvasDraftVersion: 3,
      sourceDigest: 'digest',
      updatedAt: '2026-11-18T06:00:00Z'
    },
    targetNode: node, baseRevision: 1, title: '远程草稿', canvasType: 'mindmap'
  };
  const model = {
    displayName: '测试模型', binding: {type: 'binding', id: 'model', version: '1'},
    capability: {type: 'capability', id: 'text', version: '1'},
    budgetRefs: ['ws-budget-8662ebdc279c3ee0a81f96ad7784ee93b71ee3a7948f4bc9268e2028'],
    limits: {maxInputTokens: 20000, maxOutputTokens: 4096, maxTimeoutSeconds: 120},
  };
  const value = path.endsWith('/discoverChatOptions') ? {modelOptions: [model]}
    : path.endsWith('/canvases/get') ? options.data?.canvasDraftId
        ? {
          editable: true,
          source: source('远程草稿'),
          draft,
          draftEditorInstance: 'remote-editor',
          targetNode: node,
          drafts: []
        }
        : {
          editable: true, source: source('文章版本'), targetNode: node, drafts: [draft,
            ...Array.from({length: 12}, (_, i) => ({
              ...draft,
              title: `示例草稿 ${i}`,
              receipt: {...draft.receipt, canvasDraftId: `remote-${i}`}
            }))]
        }
      : path.endsWith('/canvases/ai/tasks') ? [{
          canvasType: 'mindmap',
          task: 'GENERATE',
          available: true,
          timeoutSeconds: 120,
          maxOutputTokens: 4096
        }]
        : undefined;
  if (value === undefined) throw new Error('Unexpected fixture request: ' + path);
  const data = {success: true, code: 'OK', desc: '', data: value};
  return options.getResponse ? {status: 200, data} : data;
}
