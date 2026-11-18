import {canvasModalScrollbars, canvasSelectScrollbars} from './canvasScrollbars';
import {Alert, Button, Checkbox, Drawer, Input, InputNumber, Modal, Select, Space, Spin, Tag} from 'antd';
import {type ReactNode, useEffect, useRef, useState} from 'react';
import {CloseOutlined} from '@ant-design/icons';
import {type ChatModelOption, discoverChatOptions, getInvocationSnapshot} from '@/services/arte-ai';
import {AiApiError, currentAiCredential} from '@/services/arte-ai/request';
import {modelOptionKey} from '@/features/ainew/config';
import {articleRandomId} from '@/services/arte-article/browserCrypto';
import {type ArticleSummary, getWritingRevision, listWritingArticles} from '@/services/arte-article/writing';
import type {ResourceRef} from '@/services/arte-ai/types';
import {
  type CanvasAiAdoption,
  canvasAiAdoptionReceipt,
  canvasAiCandidate,
  type CanvasAiCandidate,
  type CanvasAiDraft,
  canvasAiMaterials,
  type CanvasAiOperation,
  type CanvasAiPending,
  type CanvasAiPrepare,
  type CanvasAiPrepared,
  canvasAiReceipt,
  canvasAiReference,
  canvasAiSelection,
  canvasAiSettled,
  canvasAiTasks,
  type CanvasAiThread,
  canvasAiThreads,
  type CanvasAiTurn,
  canvasAiTurns,
  executeCanvasAi,
  prepareCanvasAi,
} from '@/services/arte-article/canvasAi';
import {ArticleNativeCanvas} from './ArticleNativeCanvas';
import type {CanvasWork} from './articleCanvasRecovery';
import type {CanvasPosition} from '@/services/arte-article/canvas';

type AiState = NonNullable<CanvasWork['ai']>;
type Props = {
  work: CanvasWork; open: boolean; close: () => void;
  embedded?: boolean;
  getDraft: () => Promise<{ work: CanvasWork; draft: CanvasAiDraft }>;
  persist: (state: AiState) => Promise<void>;
  apply: (value: CanvasAiAdoption) => Promise<void>;
  freeze: (value: boolean) => void;
  newPosition: () => Promise<CanvasPosition>;
  applyNew: (value: CanvasAiAdoption, position: CanvasPosition) => Promise<void>;
};
const errorText = (error: unknown) => error instanceof Error ? error.message : '画布 AI 操作未完成。';
const authorizationFailure = (error: unknown) => error instanceof AiApiError && [401, 403].includes(error.httpStatus);
const definitive = (error: unknown) => error instanceof AiApiError && error.httpStatus >= 400 && error.httpStatus < 500 && error.httpStatus !== 429 && !authorizationFailure(error);
const stateLabels: Record<string, string> = {
  SUBMITTING: '正在确认受理',
  QUEUED: '已排队',
  RUNNING: '正在生成',
  UNKNOWN: '执行状态待核对',
  CANCEL_REQUESTED: '取消已请求，正在确认',
  SUCCEEDED: '生成已完成',
  FAILED: '生成失败',
  EXPIRED: '准备已过期',
  CANCELLED: '已取消',
  READY: '候选可预览',
  INVALID: '结果未通过校验',
  NEEDS_INPUT: '需要补充信息',
  PENDING: '等待结果',
  VALIDATING: '正在校验结果'
};
const responseLimitText = '响应超限，结果不完整';

/** 候选预览、采纳和多轮均绑定当前个人画布草稿；不直接修改正文。 */
export function ArticleCanvasAiPanel(props: Props) {
  const target = {scope: props.work.scope, articleId: props.work.articleId, branch: props.work.branch};
  const kind = props.work.canvasType as 'drawio' | 'mindmap';
  const [ai, setAi] = useState<AiState>(props.work.ai ?? {});
  const initialInputs = props.work.ai?.inputs;
  const aiRef = useRef(ai);
  const current = useRef(props);
  current.current = props;
  const credential = useRef(currentAiCredential());
  const alive = useRef(true);
  const valid = () => alive.current && currentAiCredential() === credential.current;
  const [models, setModels] = useState<ChatModelOption[]>([]);
  const [modelKey, setModelKey] = useState(initialInputs?.modelKey ?? '');
  const model = models.find(value => modelOptionKey(value) === modelKey);
  const [budget, setBudget] = useState(initialInputs?.budget ?? '');
  const [limits, setLimits] = useState(initialInputs?.limits ?? {
    maxInputTokens: 16384,
    maxOutputTokens: 8192,
    timeoutSeconds: 120
  });
  const [tasks, setTasks] = useState<Awaited<ReturnType<typeof canvasAiTasks>>>([]);
  const [task, setTask] = useState<'GENERATE' | 'PATCH'>(initialInputs?.task ?? 'GENERATE');
  const [instruction, setInstruction] = useState(initialInputs?.instruction ?? '');
  const [history, setHistory] = useState(initialInputs?.history ?? false);
  const [basis, setBasis] = useState<'CURRENT_DRAFT' | 'CANDIDATE'>(initialInputs?.basis ?? 'CURRENT_DRAFT');
  const [selection, setSelection] = useState<'WHOLE' | 'NODES' | 'BRANCH'>(initialInputs?.selection ?? 'WHOLE');
  const [options, setOptions] = useState<Awaited<ReturnType<typeof canvasAiSelection>>>([]);
  const [pageId, setPageId] = useState(initialInputs?.pageId ?? '');
  const [nodes, setNodes] = useState<string[]>(initialInputs?.nodes ?? []);
  const [rootNodeId, setRootNodeId] = useState<string | undefined>(initialInputs?.rootNodeId);
  const [prepared, setPrepared] = useState<CanvasAiPrepared>();
  const [preparedDraft, setPreparedDraft] = useState<CanvasAiDraft>();
  const [candidate, setCandidate] = useState<CanvasAiCandidate>();
  const [preview, setPreview] = useState(false);
  const [comparePreview, setComparePreview] = useState(false);
  const [usage, setUsage] = useState<unknown>();
  const [error, setError] = useState('');
  const [authorizationPaused, setAuthorizationPaused] = useState(false);
  const authorizationPausedRef = useRef(false);
  const [busy, setBusy] = useState(false);
  const [threads, setThreads] = useState<CanvasAiThread[]>([]);
  const [threadCursor, setThreadCursor] = useState<string>();
  const [turns, setTurns] = useState<CanvasAiTurn[]>([]);
  const [turnCursor, setTurnCursor] = useState<string>();
  const [viewThread, setViewThread] = useState<string>();
  const [articles, setArticles] = useState<ArticleSummary[]>([]);
  const [referenceArticle, setReferenceArticle] = useState<string>();
  const [headingId, setHeadingId] = useState('');
  const [headings, setHeadings] = useState<{ value: string; label: string }[]>([]);
  const [references, setReferences] = useState<{
    title: string;
    reference: ResourceRef;
    text: string
  }[]>(initialInputs?.references ?? []);
  const [material, setMaterial] = useState<unknown>();
  const active = !!ai.operation && !canvasAiSettled(ai.operation.turn);
  const pending = !!ai.pending;
  const responseExceeded = ai.operation?.turn.failureCode === 'RESPONSE_LIMIT_EXCEEDED';
  const availableTask = tasks.find(value => value.canvasType === kind && value.task === task);
  const inputKey = JSON.stringify([instruction, task, modelKey, budget, limits, history, basis, selection, pageId, nodes, rootNodeId, references]);
  const latestInputKey = useRef(inputKey);
  latestInputKey.current = inputKey;
  const preparedInputKey = useRef<string | undefined>(undefined);

  function reportFailure(failure: unknown) {
    if (!valid()) return;
    if (authorizationFailure(failure)) {
      authorizationPausedRef.current = true;
      setAuthorizationPaused(true);
    }
    setError(failure instanceof AiApiError && failure.httpStatus === 401
      ? '登录状态已失效，请重新登录。' : errorText(failure));
  }

  async function saveAi(next: AiState) {
    if (!valid()) throw new Error('账号已切换，请重新打开文章。');
    aiRef.current = next;
    await current.current.persist(next);
    if (valid() && aiRef.current === next) setAi(next);
  }

  async function run(work: () => Promise<void>) {
    if (busy) return;
    if (!valid()) {
      setError('登录状态已变化，请重新打开文章后核对原操作。');
      return;
    }
    setBusy(true);
    setError('');
    try {
      await work();
    } catch (failure) {
      reportFailure(failure);
    } finally {
      if (valid()) setBusy(false);
    }
  }

  async function showOperation(operation: CanvasAiOperation) {
    if (!valid()) return;
    await saveAi({...aiRef.current, operation, pending: undefined});
    authorizationPausedRef.current = false;
    setAuthorizationPaused(false);
    setError('');
    setPrepared(undefined);
    if (operation.turn.candidateId) {
      const value = await canvasAiCandidate(target, operation.turn.candidateId);
      if (valid()) {
        setCandidate(value);
        if (value.targetDraft) await saveAi({...aiRef.current, targetDraft: value.targetDraft});
      }
    } else {
      setCandidate(undefined);
    }
    if (operation.turn.invocationId) {
      void getInvocationSnapshot({scope: target.scope, invocationId: operation.turn.invocationId})
        .then(value => {
          if (valid()) setUsage(value);
        }).catch(() => undefined);
    }
  }

  async function finish(pending: CanvasAiPending, value: CanvasAiOperation | CanvasAiAdoption) {
    if (!valid()) return;
    if ('adoptionId' in value) {
      if (pending.kind === 'adopt' && pending.request.destination === 'NEW_DRAFT') {
        await saveAi({...aiRef.current, pending: undefined});
        current.current.freeze(false);
        await current.current.applyNew(value, pending.request.targetDraft.targetNode);
        return;
      }
      await current.current.apply(value);
      const operation = aiRef.current.operation;
      await saveAi({
        ...aiRef.current, pending: undefined, adoption: value,
        operation: operation && {...operation, threadVersion: value.threadVersion}
      });
      current.current.freeze(false);
      setPrepared(undefined);
      setCandidate(previous => previous && {...previous, stale: true});
    } else {
      await showOperation(value);
    }
  }

  async function perform(pending: CanvasAiPending) {
    if (!valid()) throw new Error('账号已切换，请重新打开文章。');
    if (pending.kind === 'adopt' || pending.kind === 'undo') current.current.freeze(true);
    await saveAi({...aiRef.current, pending});
    try {
      await finish(pending, await executeCanvasAi(pending));
    } catch (failure) {
      if (definitive(failure)) {
        await saveAi({...aiRef.current, pending: undefined});
        current.current.freeze(false);
      }
      throw failure;
    }
  }

  async function recover() {
    const pending = aiRef.current.pending;
    if (!pending) {
      if (aiRef.current.operation) await showOperation(await canvasAiReceipt(target, aiRef.current.operation.turn.operationKey));
      return;
    }
    try {
      if (pending.kind === 'submit') await finish(pending, await canvasAiReceipt(target, pending.key));
      else if (pending.kind === 'adopt' || pending.kind === 'undo') await finish(pending, (await canvasAiAdoptionReceipt(pending)).value);
      else await finish(pending, await executeCanvasAi(pending));
    } catch (failure) {
      if (failure instanceof AiApiError && failure.httpStatus === 404) await perform(pending);
      else throw failure;
    }
  }

  useEffect(() => {
    alive.current = true;
    const controller = new AbortController();
    void discoverChatOptions({scope: target.scope}, {signal: controller.signal}).then(({body}) => {
      if (!valid()) return;
      setModels(body.data.modelOptions);
      const first = body.data.modelOptions[0];
      if (first) {
        setModelKey(previous => previous || modelOptionKey(first));
        setBudget(previous => previous || first.budgetRefs[0] || '');
      }
    }).catch(failure => {
      reportFailure(failure);
    });
    void canvasAiTasks(target).then(value => {
      if (valid()) setTasks(value);
    }).catch(failure => {
      reportFailure(failure);
    });
    if (aiRef.current.pending || aiRef.current.operation) void recover().catch(failure => {
      reportFailure(failure);
    });
    return () => {
      alive.current = false;
      controller.abort();
    };
  }, []);

  useEffect(() => {
    if ((!active && !pending) || !props.open || authorizationPaused) return;
    const timer = window.setTimeout(() => {
      void recover().catch(failure => {
        reportFailure(failure);
      });
    }, 2500);
    return () => window.clearTimeout(timer);
  }, [active, pending, ai, props.open, authorizationPaused]);
  useEffect(() => {
    const online = () => {
      if (valid() && !authorizationPausedRef.current && (aiRef.current.pending || aiRef.current.operation && !canvasAiSettled(aiRef.current.operation.turn))) {
        void recover().catch(failure => {
          reportFailure(failure);
        });
      }
    };
    window.addEventListener('online', online);
    return () => window.removeEventListener('online', online);
  }, []);
  // Any changed input invalidates a previously displayed preparation.
  useEffect(() => {
    setPrepared(undefined);
  }, [instruction, task, modelKey, budget, limits, history, basis, selection, pageId, nodes, rootNodeId, references]);
  useEffect(() => {
    const timer = window.setTimeout(() => {
      if (!valid()) return;
      void saveAi({
        ...aiRef.current,
        inputs: {
          instruction,
          task,
          modelKey,
          budget,
          limits,
          history,
          basis,
          selection,
          pageId,
          nodes,
          rootNodeId,
          references
        }
      })
        .catch(failure => {
          if (valid()) setError('本机输入保存失败：' + errorText(failure));
        });
    }, 300);
    return () => window.clearTimeout(timer);
  }, [instruction, task, modelKey, budget, limits, history, basis, selection, pageId, nodes, rootNodeId, references]);

  useEffect(() => {
    if (!referenceArticle) return;
    const selected = articles.find(value => value.articleId === referenceArticle);
    if (!selected) return;
    const controller = new AbortController();
    setHeadingId('');
    setHeadings([]);
    void getWritingRevision({
      scope: target.scope,
      articleId: selected.articleId
    }, selected.revisionNo, controller.signal).then(value => {
      if (!valid() || controller.signal.aborted) return;
      const document = JSON.parse(value.document.canonicalJson);
      const result: { value: string; label: string }[] = [];

      function walk(node: { type?: string; attrs?: { nodeId?: string }; text?: string; content?: typeof document[] }) {
        if (node.type === 'heading' && node.attrs?.nodeId) {
          const text = (node.content ?? []).map(child => child.text ?? '').join('');
          result.push({value: node.attrs.nodeId, label: text || '未命名章节'});
        }
        node.content?.forEach(walk);
      }

      walk(document);
      setHeadings(result);
    }).catch(failure => {
      if (valid() && !controller.signal.aborted) setError(errorText(failure));
    });
    return () => controller.abort();
  }, [referenceArticle]);

  async function loadSelection() {
    const currentDraft = await current.current.getDraft();
    const result = await canvasAiSelection(target, currentDraft.draft, basis === 'CANDIDATE' ? candidate?.candidate.id : undefined);
    if (!valid()) return;
    setOptions(result);
    setPageId(result[0]?.pageId ?? '');
    setNodes([]);
    setRootNodeId(undefined);
  }

  async function prepare() {
    const key = latestInputKey.current;
    if (!model || !model.budgetRefs.includes(budget)) throw new Error('请选择可用模型和预算。');
    if (!instruction.trim()) throw new Error('请输入希望绘制或修改的内容。');
    if (!availableTask?.available) throw new Error(availableTask?.reason || '此 AI 动作尚未配置。');
    if (task === 'PATCH' && (selection === 'NODES' && !nodes.length || selection === 'BRANCH' && !rootNodeId)) throw new Error('请先明确本轮可修改的节点或分支。');
    const synced = await current.current.getDraft();
    if (!valid()) throw new Error('账号已切换，请重新打开文章。');
    const operation = aiRef.current.operation;
    const candidateBasis = basis === 'CANDIDATE' && task === 'PATCH' ? candidate?.candidate : undefined;
    if (basis === 'CANDIDATE' && task === 'PATCH' && !candidateBasis) throw new Error('请先选择可继续修改的候选。');
    const request: CanvasAiPrepare = {
      target,
      targetDraft: synced.draft,
      canvasType: kind,
      task,
      instruction: instruction.trim(),
      basis: task === 'GENERATE' ? {kind: 'EMPTY'} : candidateBasis
        ? {
          kind: 'CANDIDATE',
          candidateId: candidateBasis.id,
          sourceDigest: candidateBasis.sourceDigest
        } : {kind: 'CURRENT_DRAFT'},
      selection: task === 'GENERATE' ? {kind: 'WHOLE'} : {kind: selection, pageId, nodeIds: nodes, rootNodeId},
      threadId: operation?.threadId,
      expectedThreadVersion: operation?.threadVersion ?? 0,
      parentTurnId: operation?.turn.id,
      history: history && operation ? {mode: 'ANCESTORS', headTurnId: operation.turn.id, maxTurns: 4} : {
        mode: 'NONE',
        maxTurns: 0
      },
      references: references.map(value => value.reference),
      capability: model.capability,
      binding: model.binding,
      budgetRef: budget,
      maxInputTokens: Math.min(limits.maxInputTokens, model.limits.maxInputTokens),
      maxOutputTokens: Math.min(limits.maxOutputTokens, model.limits.maxOutputTokens, availableTask.maxOutputTokens),
      timeoutSeconds: Math.min(limits.timeoutSeconds, model.limits.maxTimeoutSeconds, availableTask.timeoutSeconds),
    };
    const value = await prepareCanvasAi(request);
    if (valid() && latestInputKey.current === key) {
      preparedInputKey.current = key;
      setPrepared(value);
      setPreparedDraft(synced.draft);
    } else if (valid()) throw new Error('输入已变化，请重新预检后发送。');
  }

  async function loadThreads(cursor?: string) {
    const value = await canvasAiThreads(target, cursor);
    if (valid()) {
      const selected = value.records.filter(thread => thread.canvasType === kind && thread.canvasDraftId === props.work.receipt?.canvasDraftId);
      setThreads(previous => cursor ? [...previous, ...selected] : selected);
      setThreadCursor(value.nextCursor);
    }
  }

  async function viewTurn(turn: CanvasAiTurn) {
    const value = await canvasAiReceipt(target, turn.operationKey);
    await showOperation(value);
  }

  return <CanvasAiPanelFrame embedded={props.embedded} open={props.open}
                             title={kind === 'drawio' ? 'Draw.io AI 绘图' : '思维导图 AI 绘图'} close={props.close}>
    <Space orientation="vertical" style={{width: '100%'}} size="middle">
      <Alert type="info" title="AI 结果先保存为候选。采纳只更新本人的画布草稿，仍需“保存并返回文章”。"/>
      {error && <Alert type="warning" title={error}
                       description={authorizationPaused ? '已暂停自动核对，原操作记录和画布草稿继续保留。重新登录后重新打开文章，核对原操作，避免重复生成或采纳。'
                         : pending ? '原操作已保存在此设备。请核对原操作，避免重复生成或采纳。' : undefined}/>}
      {!error && (ai.pending?.kind === 'submit' || ai.operation?.turn.executionState === 'SUBMITTING') &&
        <Alert type="info" showIcon
               title="正在确认生成请求是否受理，请稍候。"/>}
      {!error && ai.operation?.turn.executionState === 'UNKNOWN' && ai.operation.turn.failureCode === 'ACCESS_DENIED' &&
        <Alert type="warning" showIcon
               title="本轮受理权限校验未通过。"
               description="请检查当前文章、参考资料和 AI 执行权限后核对原操作。原操作记录已保留，请勿重复发起生成。"/>}
      {!error && responseExceeded && <Alert type="warning" showIcon title={responseLimitText}
                                            description="本轮未获得完整响应，无法生成可采纳的完整候选。请检查该模型已发布版本的连接响应字节上限；原操作和用量记录仍保留待核对。"/>}
      {!error && !responseExceeded && ai.operation?.turn.executionState === 'UNKNOWN' && ai.operation.turn.failureCode !== 'ACCESS_DENIED' &&
        <Alert type="info"
               title={ai.operation.turn.invocationId ? '模型执行状态尚未确认，正在核对原操作。' : '尚未确认模型受理，正在核对原操作。'}
               description="原操作记录已保留，请勿重复发起生成。"/>}
      {ai.operation?.turn.executionState === 'EXPIRED' && <Alert type="warning"
                                                                 title={ai.operation.turn.invocationId ? '本轮生成已过期，请重新预检后生成。' : '本轮尚未受理，准备已过期，请重新预检后生成。'}/>}
      {(active || pending) &&
        <Space wrap><Tag
          color={responseExceeded ? 'warning' : 'processing'}>{ai.pending?.kind === 'adopt' || ai.pending?.kind === 'undo'
          ? '正在确认是否已应用到草稿' : ai.pending?.kind === 'cancel' ? '正在确认取消' : responseExceeded ? responseLimitText : stateLabels[ai.operation?.turn.executionState ?? 'SUBMITTING']}</Tag>
          {ai.operation?.turn.candidateState === 'VALIDATING' && <Tag color="processing">正在校验结果</Tag>}
          <Button loading={busy} onClick={() => void run(recover)}>核对原操作</Button>
          {active && !pending && <Button disabled={busy} onClick={() => void run(() => perform({
            kind: 'cancel', key: articleRandomId(),
            request: {target, turnId: ai.operation!.turn.id, expectedThreadVersion: ai.operation!.threadVersion}
          }))}>请求取消</Button>}
        </Space>}
      <fieldset disabled={busy || active || pending || authorizationPaused}
                style={{border: 0, padding: 0, width: '100%'}}>
        <Space orientation="vertical" style={{width: '100%'}}>
          <Select {...canvasSelectScrollbars} aria-label="绘图任务" value={task} style={{width: '100%'}}
                  options={[{value: 'GENERATE', label: '生成完整新图'}, {value: 'PATCH', label: '修改选定内容'}]}
                  onChange={setTask}/>
          {availableTask && !availableTask.available && <Alert type="warning" title={availableTask.reason}/>}
          <Select {...canvasSelectScrollbars} aria-label="画布 AI 模型" placeholder="选择模型" style={{width: '100%'}}
                  value={modelKey || undefined}
                  options={models.map(value => ({value: modelOptionKey(value), label: value.displayName}))}
                  onChange={key => {
                    setModelKey(key);
                    setBudget(models.find(value => modelOptionKey(value) === key)?.budgetRefs[0] ?? '');
                  }}/>
          <Select {...canvasSelectScrollbars} aria-label="画布 AI 预算" placeholder="选择预算" style={{width: '100%'}}
                  value={budget || undefined}
                  options={model?.budgetRefs.map(value => ({value, label: value}))} onChange={setBudget}/>
          {task === 'PATCH' && <>
            <Select {...canvasSelectScrollbars} aria-label="修改基准" value={basis} style={{width: '100%'}}
                    options={[{value: 'CURRENT_DRAFT', label: '当前画布草稿'},
                      {value: 'CANDIDATE', label: '当前候选（尚未采纳也可继续）', disabled: !candidate}]}
                    onChange={value => {
                      setBasis(value);
                      setOptions([]);
                    }}/>
            <Button onClick={() => void run(loadSelection)}>读取可修改范围</Button>
            {options.length > 0 && <>
              {kind === 'drawio' &&
                <Select {...canvasSelectScrollbars} aria-label="修改页面" style={{width: '100%'}} value={pageId}
                                            options={[...new Set(options.map(value => value.pageId ?? ''))].map(value => ({
                                              value,
                                              label: value || '当前页面'
                                            }))}
                                            onChange={value => {
                                              setPageId(value);
                                              setNodes([]);
                                            }}/>}
              <Select {...canvasSelectScrollbars} aria-label="修改范围" value={selection} style={{width: '100%'}}
                      onChange={setSelection} options={[
                {value: 'WHOLE', label: kind === 'drawio' ? '当前整页（最多 200 节点）' : '整棵导图（最多 200 节点）'},
                {
                  value: kind === 'drawio' ? 'NODES' : 'BRANCH',
                  label: kind === 'drawio' ? '指定节点' : '指定分支（含子节点）'
                }]}/>
              {selection !== 'WHOLE' &&
                <Select {...canvasSelectScrollbars} aria-label="可修改节点"
                        mode={selection === 'NODES' ? 'multiple' : undefined} showSearch
                        optionFilterProp="label"
                        style={{width: '100%'}} value={selection === 'NODES' ? nodes : rootNodeId}
                        options={options.filter(value => kind !== 'drawio' || (value.pageId ?? '') === pageId).map(value => ({
                          value: value.id,
                          label: `${value.label || '未命名'} · ${value.id}`
                        }))}
                        onChange={value => {
                          if (Array.isArray(value)) setNodes(value); else setRootNodeId(value);
                        }}/>}
            </>}
          </>}
          <Input.TextArea className="tiny-scrollbar" aria-label="绘图要求"
                          placeholder="描述希望绘制的图，或需要补充和修改的内容…"
                          value={instruction} maxLength={4096} autoSize={{minRows: 4, maxRows: 10}}
                          onChange={event => setInstruction(event.target.value)}/>
          <Checkbox checked={history} onChange={event => setHistory(event.target.checked)} disabled={!ai.operation}>带上所选轮次的祖先历史（最多
            4 轮）</Checkbox>
          <details>
            <summary>参考文章与章节（最多 4 项，默认不发送正文）</summary>
            <Button onClick={() => void run(async () => {
              const value = await listWritingArticles({workspaceFilters: [target.scope], limit: 40});
              if (valid()) setArticles(value.items);
            })}>读取可选文章</Button>
            <Select {...canvasSelectScrollbars} aria-label="参考文章" style={{width: '100%'}}
                    placeholder="选择固定正式修订"
                    value={referenceArticle}
                    options={articles.map(value => ({
                      value: value.articleId,
                      label: `${value.title} · v${value.revisionNo}`
                    }))} onChange={setReferenceArticle}/>
            <Select {...canvasSelectScrollbars} aria-label="参考范围" style={{width: '100%'}} value={headingId}
                    options={[{value: '', label: '整篇文章'}, ...headings]} onChange={setHeadingId}/>
            <Button disabled={!referenceArticle || references.length >= 4} onClick={() => void run(async () => {
              const selected = articles.find(value => value.articleId === referenceArticle);
              if (!selected) return;
              const value = await canvasAiReference(target, selected.articleId, selected.revisionNo, headingId.trim() || undefined);
              if (value.truncated) throw new Error('此资料超过 8192 字，请改为选择一个章节。');
              if (valid()) setReferences(previous => [...previous, value]);
            })}>加入本轮资料</Button>
            {references.map((value, i) => <div key={i}><Tag closable
                                                            onClose={() => setReferences(previous => previous.filter((_, at) => at !== i))}>{value.title} ·
              v{value.reference.version}</Tag>
              <details>
                <summary>固定原文</summary>
                <p className="tiny-scrollbar"
                   style={{whiteSpace: 'pre-wrap', maxHeight: 180, overflow: 'auto'}}>{value.text}</p></details>
            </div>)}
          </details>
          <details>
            <summary>执行上限</summary>
            <Space wrap>
              <label>输入 Token <InputNumber min={1} max={65536} value={limits.maxInputTokens}
                                             onChange={value => setLimits(previous => ({
                                               ...previous,
                                               maxInputTokens: value ?? 1
                                             }))}/></label>
              <label>输出 Token <InputNumber min={1} max={32768} value={limits.maxOutputTokens}
                                             onChange={value => setLimits(previous => ({
                                               ...previous,
                                               maxOutputTokens: value ?? 1
                                             }))}/></label>
              <label>超时秒数 <InputNumber min={1} max={300} value={limits.timeoutSeconds}
                                           onChange={value => setLimits(previous => ({
                                             ...previous,
                                             timeoutSeconds: value ?? 1
                                           }))}/></label>
            </Space></details>
          <Button type="primary" loading={busy}
                  disabled={!availableTask?.available || !model || !budget || !instruction.trim()}
                  onClick={() => void run(prepare)}>预检本轮资料</Button>
        </Space>
      </fieldset>
      {prepared && <section aria-label="本轮准备详情">
        <p>有效至 {new Date(prepared.expiresAt).toLocaleTimeString()} ·
          预计输入 {prepared.estimatedInputTokens} Token</p>
        <p>费用上限：{JSON.stringify(prepared.maximumFee)}</p>
        {prepared.truncations.map((value, i) => <Alert key={i} type="warning" title={value}/>)}
        <details open>
          <summary>本轮实际发送内容</summary>
          <pre className="tiny-scrollbar" style={{
            maxHeight: 240,
            overflow: 'auto',
            whiteSpace: 'pre-wrap'
          }}>{JSON.stringify(prepared.materials, null, 2)}</pre>
        </details>
        <Button type="primary" loading={busy}
                disabled={busy || active || pending || authorizationPaused || Date.parse(prepared.expiresAt) <= Date.now()}
                onClick={() => void run(async () => {
                  if (preparedInputKey.current !== latestInputKey.current || Date.parse(prepared.expiresAt) <= Date.now()) throw new Error('资料或有效期已变化，请重新预检。');
                  await saveAi({...aiRef.current, targetDraft: preparedDraft});
                  await perform({
                    kind: 'submit', key: articleRandomId(), request: {
                      target, prepareId: prepared.prepareId,
                      contentDigest: prepared.contentDigest, expectedThreadVersion: ai.operation?.threadVersion ?? 0
                    }
                  });
                })}>确认发送并生成</Button>
      </section>}
      {ai.operation && canvasAiSettled(ai.operation.turn) && ai.operation.turn.executionState !== 'EXPIRED' && <section>
        <Tag>{responseExceeded ? responseLimitText : stateLabels[ai.operation.turn.executionState]}</Tag><Tag>{stateLabels[ai.operation.turn.candidateState] || ai.operation.turn.candidateState}</Tag>
        {ai.operation.turn.failureCode &&
          <Alert type="warning" title={`本轮未产生可用候选：${ai.operation.turn.failureCode}`}
                 description={ai.operation.turn.validation ? `${ai.operation.turn.validation.reason}（${ai.operation.turn.validation.path}）。原图仍保留。` : '原图仍保留，可调整要求后开启下一轮。'}/>}
        {ai.operation.turn.question && <Alert type="info" title={ai.operation.turn.question.question}
                                              description={<>
                                                <p>请在绘图要求中补充答案，再预检发送。此问题会随下一轮明确发送。</p>{ai.operation.turn.question.options.map(value =>
                                                <Button key={value}
                                                        onClick={() => setInstruction(value)}>{value}</Button>)}</>}/>}
      </section>}
      {candidate && <section aria-label="AI 画布候选">
        <p>{candidate.candidate.result.summary}</p>
        <p>候选有效至 {new Date(candidate.candidate.expiresAt).toLocaleString()}</p>
        {candidate.stale && <Alert type="warning" title="目标草稿已变化。请核对修改；可将候选作为新画布草稿保留。"/>}
        <Space wrap><Button onClick={() => setPreview(true)}>预览候选</Button>
          <Button disabled={busy || pending || active} onClick={() => {
            setTask('PATCH');
            setBasis('CANDIDATE');
            setOptions([]);
            setPrepared(undefined);
          }}>继续修改候选</Button>
          <Button type="primary" disabled={busy || pending || active || candidate.stale || !ai.targetDraft}
                  onClick={() => void run(async () => {
                    await current.current.getDraft();
                    await perform({
                      kind: 'adopt', key: articleRandomId(), request: {
                        target,
                        candidateId: candidate.candidate.id,
                        resultDigest: candidate.candidate.resultDigest,
                        candidateSourceDigest: candidate.candidate.sourceDigest,
                        destination: 'APPLY_DRAFT',
                        targetDraft: aiRef.current.targetDraft!,
                        expectedThreadVersion: aiRef.current.operation!.threadVersion
                      }
                    });
                  })}>采纳到当前草稿</Button>
          <Button disabled={busy || pending || active} onClick={() => void run(async () => {
            const draft = await current.current.getDraft();
            const position = await current.current.newPosition();
            await perform({
              kind: 'adopt', key: articleRandomId(), request: {
                target,
                candidateId: candidate.candidate.id,
                resultDigest: candidate.candidate.resultDigest,
                candidateSourceDigest: candidate.candidate.sourceDigest,
                destination: 'NEW_DRAFT',
                targetDraft: {...draft.draft, targetNode: position},
                expectedThreadVersion: aiRef.current.operation!.threadVersion
              }
            });
          })}>作为新画布草稿</Button>
        </Space>
        <details>
          <summary>变更说明</summary>
          <pre className="tiny-scrollbar"
               style={{whiteSpace: 'pre-wrap'}}>{JSON.stringify(candidate.candidate.diff, null, 2)}</pre>
        </details>
      </section>}
      {ai.adoption?.undoAvailable && <Button disabled={busy || pending || active} onClick={() => void run(async () => {
        const draft = await current.current.getDraft();
        if (draft.draft.sourceDigest !== ai.adoption!.sourceDigest || draft.draft.canvasDraftVersion !== ai.adoption!.canvasDraftVersion) throw new Error('采纳后已有新修改，不能覆盖撤销。原版本仍保留在本轮资料中。');
        await perform({
          kind: 'undo', key: articleRandomId(), request: {
            target,
            adoptionId: ai.adoption!.adoptionId,
            editorInstance: ai.adoption!.editorInstance,
            expectedDraftVersion: ai.adoption!.canvasDraftVersion,
            expectedSourceDigest: ai.adoption!.sourceDigest
          }
        });
      })}>撤销本次采纳</Button>}
      <details>
        <summary>服务端线程与轮次</summary>
        <Button disabled={busy || active || pending} onClick={() => void run(async () => {
          await saveAi({inputs: aiRef.current.inputs, adoption: aiRef.current.adoption});
          setCandidate(undefined);
          setPrepared(undefined);
          setBasis('CURRENT_DRAFT');
          setHistory(false);
        })}>新开绘图对话</Button>
        <Button disabled={busy || active || pending}
                onClick={() => void run(() => loadThreads())}>读取此草稿的线程</Button>
        {threadCursor && <Button disabled={busy || active || pending}
                                 onClick={() => void run(() => loadThreads(threadCursor))}>更多线程</Button>}
        {threads.map(thread => <Button key={thread.id} disabled={busy || active || pending}
                                       onClick={() => void run(async () => {
                                         const value = await canvasAiTurns(target, thread.id);
                                         if (valid()) {
                                           setTurns(value.records);
                                           setTurnCursor(value.nextCursor);
                                           setViewThread(thread.id);
                                         }
                                       })}>{new Date(thread.updatedAt).toLocaleString()} · {thread.id.slice(-8)}</Button>)}
        {turns.map(turn => <div key={turn.id}><Button disabled={busy || active || pending}
                                                      onClick={() => void run(() => viewTurn(turn))}>
          {new Date(turn.createdAt).toLocaleString()} · {turn.failureCode === 'RESPONSE_LIMIT_EXCEEDED' ? responseLimitText : stateLabels[turn.candidateState] || stateLabels[turn.executionState]}</Button>
          <Button onClick={() => void run(async () => {
            const value = await canvasAiMaterials(target, turn.materialId);
            if (valid()) setMaterial(value);
          })}>查看固定资料</Button></div>)}
        {turnCursor && viewThread && <Button disabled={busy || active || pending} onClick={() => void run(async () => {
          const value = await canvasAiTurns(target, viewThread, turnCursor);
          if (valid()) {
            setTurns(previous => [...previous, ...value.records]);
            setTurnCursor(value.nextCursor);
          }
        })}>更早轮次</Button>}
      </details>
      {usage !== undefined && <details>
        <summary>实际执行与费用记录</summary>
        <pre className="tiny-scrollbar"
             style={{whiteSpace: 'pre-wrap', maxHeight: 240, overflow: 'auto'}}>{JSON.stringify(usage, null, 2)}</pre>
      </details>}
      {busy && <Spin/>}
    </Space>
    {preview && candidate &&
      <Modal classNames={canvasModalScrollbars} open title="候选预览" width={1200} zIndex={1100} footer={null}
             onCancel={() => setPreview(false)}>
        <Checkbox checked={comparePreview}
                  onChange={event => setComparePreview(event.target.checked)}>对比当前缓存草稿</Checkbox>
        <div className="tiny-scrollbar" style={{
          display: 'grid',
          gridTemplateColumns: comparePreview ? 'repeat(auto-fit, minmax(280px, 1fr))' : '1fr',
          gap: 12,
          maxHeight: '75vh',
          overflow: 'auto'
        }}>
          {comparePreview &&
            <section><h3>当前缓存草稿</h3><ArticleNativeCanvas kind={kind} source={props.work.source} readOnly/>
            </section>}
          <section><h3>AI 候选</h3><ArticleNativeCanvas kind={kind} source={candidate.candidate.source} readOnly/>
          </section>
        </div>
      </Modal>}
    {material !== undefined && <Modal classNames={canvasModalScrollbars} open title="固定输入资料" footer={null}
                                      onCancel={() => setMaterial(undefined)}>
      <pre className="tiny-scrollbar"
        style={{whiteSpace: 'pre-wrap', maxHeight: '70vh', overflow: 'auto'}}>{JSON.stringify(material, null, 2)}</pre>
    </Modal>}
  </CanvasAiPanelFrame>;
}

function CanvasAiPanelFrame({embedded, open, title, close, children}: {
  embedded?: boolean; open: boolean; title: string; close: () => void; children: ReactNode;
}) {
  if (!embedded) return <Drawer classNames={{body: 'tiny-scrollbar tiny-scrollbar-scope'}} open={open} title={title}
                                width={560} onClose={close} destroyOnHidden={false}>{children}</Drawer>;
  return <aside className="article-canvas-ai-pane" aria-label={title} hidden={!open} inert={!open}>
    <header className="article-canvas-ai-pane-header">
      <strong>{title}</strong>
      <Button type="text" aria-label="收起 AI 绘图面板" icon={<CloseOutlined/>} onClick={close}/>
    </header>
    <div className="article-canvas-ai-pane-body tiny-scrollbar-scope">{children}</div>
  </aside>;
}
