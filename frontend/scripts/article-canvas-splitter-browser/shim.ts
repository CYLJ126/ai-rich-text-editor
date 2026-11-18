export const getLocale = () => 'zh-CN';
export const history = {};
export const getIntl = () => ({formatMessage: ({defaultMessage}: { defaultMessage: string }) => defaultMessage});
export const useModel = () => ({});

let preparedCanvas: any;
let generationKey = '';

export async function request(path: string, options: {
  data?: any;
  getResponse?: boolean;
  headers?: Record<string, string>
} = {}) {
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
  const drawioSource = '<mxfile><diagram id="page1" name="第一页"><mxGraphModel><root><mxCell id="0"/><mxCell id="1" parent="0"/><mxCell id="shape1" value="Drawio分栏测试" style="rounded=1;whiteSpace=wrap;html=1;" vertex="1" parent="1"><mxGeometry x="80" y="80" width="160" height="80" as="geometry"/></mxCell></root></mxGraphModel></diagram><diagram id="page2" name="第二页"><mxGraphModel><root><mxCell id="0"/><mxCell id="1" parent="0"/></root></mxGraphModel></diagram></mxfile>';
  const tallSource = '<mxfile><diagram id="dynasties" name="书法朝代流程图"><mxGraphModel><root><mxCell id="0"/><mxCell id="1" parent="0"/>' + ['秦', '汉', '魏晋', '唐', '宋', '元', '明', '清'].map((label, i) => `<mxCell id="node${i}" value="${label}" style="rounded=0;whiteSpace=wrap;html=0;" vertex="1" parent="1"><mxGeometry x="0" y="${i * 320}" width="160" height="80" as="geometry"/></mxCell>`).join('') + '</root></mxGraphModel></diagram></mxfile>';
  const operation = {
    target: preparedCanvas?.target, threadId: 'fixture-thread', threadVersion: 2,
    turn: {
      id: 'fixture-turn',
      threadId: 'fixture-thread',
      materialId: 'fixture-material',
      operationKey: generationKey,
      executionState: 'SUCCEEDED',
      candidateState: 'READY',
      candidateId: 'fixture-candidate',
      createdAt: new Date().toISOString()
    }
  };
  if (path.endsWith('/canvases/ai/prepare')) preparedCanvas = options.data;
  if (path.endsWith('/canvases/ai/submit')) generationKey = options.headers?.['Idempotency-Key'] ?? 'fixture-generation';
  const value = path.endsWith('/discoverChatOptions') ? {modelOptions: [model]}
    : path.endsWith('/canvases/ai/prepare') ? {
        prepareId: 'fixture-prepare',
        contentDigest: 'fixture-content',
        basisDigest: 'basis',
        selectionDigest: 'selection',
        targetDraftDigest: 'target',
        materialSnapshotId: 'fixture-material',
        expiresAt: new Date(Date.now() + 60000).toISOString(),
        materials: {instruction: preparedCanvas.instruction},
        historyTurns: [],
        truncations: [],
        estimatedInputTokens: 100,
        maximumFee: {amount: 1, currency: 'CNY'}
      }
      : path.endsWith('/canvases/ai/submit') ? {
          value: {
            ...operation,
            turn: {...operation.turn, operationKey: generationKey}
          }
        }
        : path.endsWith('/canvases/ai/receipt') ? operation
          : path.endsWith('/canvases/ai/candidate') ? {
              candidate: {
                id: 'fixture-candidate',
                threadId: 'fixture-thread',
                turnId: 'fixture-turn',
                materialId: 'fixture-material',
                source: tallSource,
                sourceDigest: 'b'.repeat(64),
                resultDigest: 'c'.repeat(64),
                result: {summary: '生成纵向朝代流程图'},
                diff: {summary: '替换为八个朝代节点'},
                expiresAt: new Date(Date.now() + 60000).toISOString()
              }, stale: false, targetDraft: preparedCanvas.targetDraft
            }
            : path.endsWith('/canvases/ai/adopt') || path.endsWith('/canvases/ai/undo') ? {
                value: {
                  adoptionId: 'fixture-adoption',
                  threadVersion: 3,
                  canvasDraftId: preparedCanvas.targetDraft.canvasDraftId,
                  canvasDraftVersion: 2,
                  sourceDigest: 'b'.repeat(64),
                  source: path.endsWith('/undo') ? drawioSource : tallSource,
                  editorInstance: preparedCanvas.targetDraft.editorInstance,
                  undoAvailable: !path.endsWith('/undo')
                }
              }
              : path.endsWith('/canvases/drafts/save') ? {
                  value: {
                    canvasDraftId: 'fixture-synced', canvasDraftVersion: 1,
                    sourceDigest: options.data.data.sourceDigest, updatedAt: new Date().toISOString()
                  }
                }
                : path.endsWith('/canvases/get') ? options.data?.nodeId === 'drawio-node'
                    ? {
                      editable: true, source: {
                        canvasType: 'drawio', title: 'Draw.io 分栏测试', source: drawioSource,
                        sourceDigest: 'digest', coverPage: 1
                      }, targetNode: {...node, nodeId: 'drawio-node'}, drafts: []
                    }
                    : options.data?.canvasDraftId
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
                  : path.endsWith('/canvases/ai/tasks') ? ['mindmap', 'drawio'].map(canvasType => ({
                      canvasType,
          task: 'GENERATE',
          available: true,
          timeoutSeconds: 120,
          maxOutputTokens: 4096
                    }))
        : undefined;
  if (value === undefined) throw new Error('Unexpected fixture request: ' + path);
  const data = {success: true, code: 'OK', desc: '', data: value};
  return options.getResponse ? {status: 200, data} : data;
}
