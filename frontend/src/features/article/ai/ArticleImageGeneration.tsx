import {Alert, Button, Input, Modal, Select} from 'antd';
import {useEffect, useState} from 'react';
import {HistoricalChatImage} from '@/features/ai/ChatImageUploads';
import {ComposerChoiceLabel, ModelPickerLabel, modelIconName} from '@/features/ai/ComposerChoiceLabel';
import {modelOptionKey} from '@/features/ai/config';
import type {BrowserContext} from '@/features/ai/storage';
import {useChatCommands} from '@/features/ai/useChatCommands';
import {useConversationExecutionState} from '@/features/ai/useConversationExecutionState';
import {isActive} from '@/features/ai/useChatSession';
import {getInvocationResult, getInvocationStatus, type ChatMediaOption} from '@/services/arte-ai';
import type {InvocationResultResponse, InvocationStatusResponse} from '@/services/arte-ai/types';
import {openArticleImageSession} from '@/services/arte-article/ai';
import type {ArticleTarget} from '@/services/arte-article/writing';

type ImageArtifact = Extract<InvocationResultResponse, { kind: 'MEDIA' }>['result']['value']['artifacts'][number];

export interface ArticleImageResult {
  conversationId: string;
  invocationId: string;
  artifact: ImageArtifact;
}

interface Props {
  active: boolean;
  editable: boolean;
  canInsert: boolean;
  context: BrowserContext;
  target: ArticleTarget;
  models: ChatMediaOption[];
  modelSelectionDisabled?: boolean;
  onChooseModel?: (model: ChatMediaOption) => void;
  onInsert: (result: ArticleImageResult) => Promise<void>;
}

const stageText: Record<string, string> = {
  QUEUED: '图片排队中', GENERATING: '正在提交生图', REMOTE_PENDING: '远端已受理，等待生成',
  REMOTE_RUNNING: '远端正在生图', SAVING: '正在保存图片', REMOTE_RECONCILING: '正在核对远端结果',
};

/** 文章任务只在写作生图页签打开时恢复，使用独立的会话及耐久执行记录。 */
export default function ArticleImageGeneration(props: Props) {
  const {active, editable, target} = props;
  const [conversationId, setConversationId] = useState<string>();
  const [error, setError] = useState('');
  const [revision, setRevision] = useState(0);
  const {articleId, scope: {tenantId, workspaceId}} = target;
  useEffect(() => {
    if (!active || !editable || conversationId) {
      return;
    }
    const controller = new AbortController();
    setError('');
    void openArticleImageSession({articleId, scope: {tenantId, workspaceId}}, {signal: controller.signal}).then(({body: {data}}) => {
      if (controller.signal.aborted) {
        return;
      }
      if (data.target.articleId !== articleId || data.target.scope.tenantId !== tenantId ||
        data.target.scope.workspaceId !== workspaceId) {
        throw new Error('生图任务与当前文章不匹配。');
      }
      setConversationId(data.conversationId);
    }).catch(() => {
      if (!controller.signal.aborted) {
        setError('无法打开文章生图任务，请核对文章编辑权限后重试。');
      }
    });
    return () => controller.abort();
  }, [active, editable, conversationId, articleId, tenantId, workspaceId, revision]);
  if (conversationId) {
    return <ArticleImageTask {...props} conversationId={conversationId}/>;
  }
  if (!editable) {
    return <p>需要文章编辑权限才能生成插图。</p>;
  }
  return error ? <Alert type="warning" title={error} action={<Button size="small" onClick={() => setRevision(n => n + 1)}>重试</Button>}/>
    : <p role="status">正在读取文章生图任务…</p>;
}

function ArticleImageTask({active, editable, canInsert, context, conversationId, models, modelSelectionDisabled,
                             onChooseModel, onInsert}: Props & {conversationId: string}) {
  const [modal, modalContext] = Modal.useModal();
  const [prompt, setPrompt] = useState('');
  const [chosen, setChosen] = useState<string>();
  const [chosenBudget, setChosenBudget] = useState<string>();
  const [lastInvocation, setLastInvocation] = useState<string>();
  const [job, setJob] = useState<InvocationStatusResponse>();
  const [image, setImage] = useState<{invocationId: string; artifact: ImageArtifact}>();
  const [jobError, setJobError] = useState('');
  const [insertionNotice, setInsertionNotice] = useState('');
  const [inserting, setInserting] = useState(false);
  const [refresh, setRefresh] = useState(0);
  const selectedModel = models.find(model => modelOptionKey(model) === chosen)
    ?? (!chosen && models.length === 1 && models[0].budgetRefs.length === 1 ? models[0] : undefined);
  const budget = selectedModel?.budgetRefs.find(value => value === chosenBudget) ?? selectedModel?.budgetRefs[0];
  const execution = useConversationExecutionState(context.scope, conversationId, active);
  const mediaId = execution.state?.activeMediaInvocationId ?? execution.state?.latestMediaInvocationId ?? lastInvocation;
  const configuration = JSON.stringify([selectedModel?.binding, budget, editable]);
  const command = useChatCommands(context, conversationId, 'article-image', active && editable, prompt, configuration,
    (receipt, acceptedPrompt) => {
      setLastInvocation(receipt.executionId);
      setRefresh(n => n + 1);
      if (acceptedPrompt !== undefined) {
        setPrompt(current => current === acceptedPrompt ? '' : current);
        setInsertionNotice('');
      }
    }, () => void execution.refresh(true).catch(() => undefined));
  const refreshExecution = execution.refresh;
  const {tenantId, workspaceId} = context.scope;
  useEffect(() => {
    if (!active) {
      return;
    }
    const controller = new AbortController();
    let timer: ReturnType<typeof setTimeout> | undefined;
    const read = async () => {
      try {
        const current = await refreshExecution(true);
        const invocationId = current?.activeMediaInvocationId ?? current?.latestMediaInvocationId ?? lastInvocation;
        if (!invocationId || controller.signal.aborted) {
          return;
        }
        const query = {scope: {tenantId, workspaceId}, invocationId};
        const {body: {data: status}} = await getInvocationStatus(query, {signal: controller.signal});
        if (status.kind !== 'MEDIA' || status.invocationId !== invocationId || status.conversation?.conversationId !== conversationId) {
          throw new Error('生图任务与当前文章不匹配。');
        }
        controller.signal.throwIfAborted();
        setJob(status);
        setJobError('');
        if (status.state === 'SUCCEEDED' && status.resultAvailable) {
          const {body: {data: result}} = await getInvocationResult(query, {signal: controller.signal});
          if (result.kind !== 'MEDIA' || result.invocationId !== invocationId || result.result.value.artifacts.length !== 1) {
            throw new Error('生图结果不可用。');
          }
          controller.signal.throwIfAborted();
          setImage({invocationId, artifact: result.result.value.artifacts[0]});
        } else {
          setImage(undefined);
        }
        if (isActive(status)) {
          timer = setTimeout(() => void read(), 4000);
        }
      } catch {
        if (!controller.signal.aborted) {
          setJobError('暂时无法读取生图结果，请刷新原任务。');
        }
      }
    };
    void read();
    return () => {
      controller.abort();
      clearTimeout(timer);
    };
  }, [active, conversationId, lastInvocation, refresh, refreshExecution, tenantId, workspaceId]);

  const currentJob = job?.invocationId === mediaId ? job : undefined;
  const running = Boolean(execution.state?.activeMediaInvocationId || currentJob && isActive(currentJob));
  const result = currentJob?.state === 'SUCCEEDED' && image?.invocationId === mediaId ? image?.artifact : undefined;
  const problem = command.problem || (command.storageError ? '无法读取浏览器中的发送记录，请重新核对原操作。' : '');

  function generate() {
    const version = execution.state?.version;
    if (!selectedModel || !budget || modelSelectionDisabled || version === undefined || running || !editable || !prompt.trim()) {
      return;
    }
    void command.start({
      mode: 'IMAGE_GENERATION', conversationId, conversationVersion: version, prompt: prompt.trim(),
      binding: selectedModel.binding, capability: selectedModel.capability, modelBudgetRef: budget, ...selectedModel.image,
    }, prompt, async plan => await modal.confirm({
      title: '确认生成一张文章插图',
      content: <p>本次费用上限 {plan.fees.map(fee => `${fee.amount} ${fee.currency}`).join('、')}。</p>,
      okText: '确认生图', cancelText: '返回编辑', focusable: {autoFocusButton: 'cancel'},
    }));
  }

  async function insert() {
    if (!result || !mediaId || inserting || !canInsert) {
      return;
    }
    setInserting(true);
    setInsertionNotice('');
    try {
      await onInsert({conversationId, invocationId: mediaId, artifact: result});
      setInsertionNotice('图片已在当前正文中，可随文章保存。');
    } catch (error) {
      setInsertionNotice(error instanceof Error ? error.message : '插入失败，请重新选择正文位置后重试。');
    } finally {
      setInserting(false);
    }
  }

  return <div className="flex flex-col gap-2 p-2">
    {modalContext}
    <Select aria-label="文章生图模型" placeholder="选择生图模型"
            value={selectedModel ? modelOptionKey(selectedModel) : chosen}
            onSelect={(key, {model}) => {
              setChosen(key);
              setChosenBudget(undefined);
              onChooseModel?.(model);
            }}
            disabled={!editable || command.busy || modelSelectionDisabled}
            optionRender={({data}) => <ModelPickerLabel name={data.label} capabilities={['生图']}/>}
            labelRender={({label}) => <ComposerChoiceLabel icon={modelIconName(selectedModel?.displayName)}>{label}</ComposerChoiceLabel>}
            options={models.map(model => ({value: modelOptionKey(model), label: model.displayName, model}))}/>
    {selectedModel && selectedModel.budgetRefs.length > 1 &&
      <Select aria-label="文章生图预算" value={budget} onChange={setChosenBudget}
              disabled={!editable || command.busy || modelSelectionDisabled}
              options={selectedModel.budgetRefs.map(value => ({value, label: value}))}/>}
    <Input.TextArea aria-label="插图描述" placeholder="描述需要的插图" value={prompt} maxLength={800}
                    autoSize={{minRows: 3, maxRows: 8}} disabled={!editable || command.busy}
                    onChange={event => setPrompt(event.target.value)}/>
    <div className="flex flex-wrap gap-2">
      <Button type="primary" onClick={generate} loading={command.busy}
              disabled={!editable || modelSelectionDisabled || !selectedModel || !budget || !prompt.trim() || running || command.pending !== null || command.unregistered ||
                command.storageError || !command.ready || !execution.state || inserting}>生成插图</Button>
      <Button onClick={() => {void command.reload(); setRefresh(n => n + 1);}}>刷新任务</Button>
    </div>
    {!models.length && <p>当前空间暂无可用生图模型。</p>}
    {problem && <Alert type="warning" title={problem}/>}
    {(command.pending || command.unregistered || command.storageError) && <div className="flex flex-wrap gap-2">
      <Button size="small" onClick={() => void (command.storageError ? command.retryStorage() : command.recover('check'))}>核对原任务</Button>
      {(command.pending || command.unregistered) && <Button size="small" disabled={!editable || command.busy}
        onClick={() => void command.recover('continue')}>继续原提交</Button>}
    </div>}
    {running && <p role="status">{stageText[execution.state?.activeMediaStage ?? ''] ?? '图片生成中'}</p>}
    {jobError && <Alert type="warning" title={jobError}/>}
    {currentJob && !running && !result && !jobError && <p role="status">{currentJob.state === 'UNKNOWN'
      ? '远端结果和费用待核对。' : currentJob.state === 'SUCCEEDED' ? '正在读取生成图片…'
        : currentJob.state === 'TIMED_OUT' ? '生图任务排队超时。' : '生图未完成，可修改描述后重新提交。'}</p>}
    {result && mediaId && <div className="flex flex-col items-start gap-2">
      <HistoricalChatImage target={{scope: context.scope, conversationId}} id={result.artifactId}
                           version={result.version} mediaType={result.mediaType}/>
      <Button onClick={() => void insert()} loading={inserting} disabled={!canInsert}>插入正文</Button>
      {!canInsert && <span>切到富文本编辑后可插入。</span>}
    </div>}
    {insertionNotice && <p role="status">{insertionNotice}</p>}
  </div>;
}
