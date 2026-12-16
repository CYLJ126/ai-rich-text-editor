import ArticleTooltip from '@/components/Article/components/ArticleTooltip';
import {ARTICLE_HEADING_INDENT, articleHeadingHierarchy} from '@/components/Article/articleHeadingHierarchy';
import {Alert, Button, ConfigProvider, Drawer, Flex, Input, Select, Space, Tag} from 'antd';
import {useEffect, useMemo, useRef, useState} from 'react';
import MarkdownText from '@/features/ai/MarkdownText';
import {type ChatTestConfig, taskTokenLimits} from '@/features/ai/config';
import {readValue, removeValue, storageKey, writeValue,} from '@/features/ai/storage';
import {AiApiError, currentAiCredential} from '@/services/arte-ai/request';
import type {ChatModelOption} from '@/services/arte-ai/types';
import {
  type ArticleReference,
  type AutomationKind,
  type AutomationOutput,
  automationPost,
  type AutomationRun,
  type AutomationStart,
  type Money,
  type SkillDraft,
  type SkillState,
  type SkillVersion,
} from '@/services/arte-article/automation';
import type {ArticleTarget, DraftReceipt,} from '@/services/arte-article/writing';
import type {CommandReceipt} from '@/services/platform/workspaceTypes';
import ArticleChapterReviewCoverage from './ArticleChapterReviewCoverage';
import './chapterReviewMarkdown.css';

// BIS April 2025 FX turnover, Table 25.2, with CNY and USD first.
const reviewCurrencyNames = new Intl.DisplayNames('zh-CN', {type: 'currency'});
const reviewCurrencies = [
  'CNY', 'USD', 'EUR', 'JPY', 'GBP', 'CHF', 'AUD', 'CAD', 'HKD', 'SGD',
  'INR', 'KRW', 'SEK', 'NZD', 'MXN', 'NOK', 'TWD', 'BRL', 'ZAR', 'PLN',
].map(value => ({value, label: `${value} ${reviewCurrencyNames.of(value)}`}));
const reviewFeeFieldStyle = {flex: 1, minWidth: 0};

const kinds = {
  SKILL_TRIAL: 'Skill 试用',
  DRAFTING: '资料起草',
  REVIEW_AGENT: '证据审阅',
  CHAPTER_REVIEW: '逐章审阅',
};
const states = {
  READY: '可继续',
  ADMITTING: '受理待确认',
  RUNNING: '执行中',
  WAITING_CONFIRMATION: '等待确认提纲',
  UNKNOWN: '等待核对',
  COMPLETED: '已完成',
  STOPPED: '已停止',
  FAILED: '未完成',
};
const steps = {
  TRIAL: '试用',
  OUTLINE: '提纲',
  DRAFT: '起草',
  VALIDATE: '校验',
  IDENTIFY_GAPS: '检查缺口',
  COMPARE: '比较证据',
  SUGGEST: '修订建议',
  REVIEW_CHAPTER: '审阅原文区间',
  REVIEW_SUMMARY: '汇总逐章结果',
};
const skillStates = {
  DRAFT: '草稿',
  VERIFIED: '已验证',
  PUBLISHED: '已发布',
  DISABLED: '已停用',
};
const reasons: Record<string, string> = {
  DEADLINE: '任务期限已到。',
  RECEIPT_UNCONFIRMED: '暂未找到原步骤回执。可继续核对。',
  RECONCILIATION_REQUIRED: '执行或结算仍待核对。',
  STOP_REQUESTED: '已登记停止，正在核对原调用。',
  USAGE_OUTSIDE_QUOTE: '供应商用量超出本次预估范围，需核对。',
  STOPPED: '任务已停止。',
  INSUFFICIENT_EVIDENCE: '当前资料不足以继续。',
  STEP_LIMIT: '已达到步骤上限。',
  INCOMPLETE_OUTPUT: '模型没有返回完整文本。',
};
type Pending = { key: string; path: string; body: object };
type SkillFields = Pick<
  SkillDraft,
  'name' | 'purpose' | 'instructions' | 'trialExpectation'
>;
const emptySkill: SkillFields = {
  name: '',
  purpose: '',
  instructions: '',
  trialExpectation: '',
};
const labels: Record<keyof SkillFields, string> = {
  name: 'Skill 名称',
  purpose: '用途',
  instructions: '写作规范',
  trialExpectation: '试用核对要求',
};

export default function ArticleAutomationPanel({
                                                 target,
                                                 subjectId,
                                                 revisionNo,
                                                 articleVersion,
                                                 clean,
                                                 editable,
                                                 config,
                                                 model,
                                                 sources,
                                                 agent,
                                                 reviewOnly,
                                                 initialInstruction,
                                                 chapters,
                                                 close,
                                               }: {
  target: ArticleTarget;
  subjectId: string;
  revisionNo: number;
  articleVersion: number;
  clean: boolean;
  editable: boolean;
  config: ChatTestConfig | null;
  model?: ChatModelOption;
  sources: ArticleReference[];
  agent?: boolean;
  reviewOnly?: boolean;
  initialInstruction?: string;
  chapters?: Array<{ id: string; title: string; level?: number }>;
  close?(): void;
}) {
  const storage = storageKey(
    {userId: subjectId, scope: target.scope},
    reviewOnly ? 'article-chapter-review-pending' : 'article-automation-pending',
    target.articleId,
  );
  const [pending, setPending] = useState(
    () => readValue<Pending>(storage).value ?? undefined,
  );
  const [skills, setSkills] = useState<SkillVersion[]>([]);
  const [selected, setSelected] = useState<SkillVersion>();
  const [skillForm, setSkillForm] = useState<SkillFields>(emptySkill);
  const [runs, setRuns] = useState<AutomationRun[]>([]);
  const [run, setRun] = useState<AutomationRun>();
  const [output, setOutput] = useState<{
    step: number;
    value: AutomationOutput;
  }>();
  const credential = currentAiCredential();
  const reviewOutputs = useMemo(() => new Map<number, AutomationOutput>(), [run?.id, storage, credential]);
  const [kind, setKind] = useState<AutomationKind>(reviewOnly ? 'CHAPTER_REVIEW' : 'DRAFTING');
  const [chapterIds, setChapterIds] = useState<string[]>([]);
  const [instruction, setInstruction] = useState(() => initialInstruction?.slice(0, 400).replace(/[\uD800-\uDBFF]$/, '') ?? '');
  const [draftInstruction, setDraftInstruction] = useState('');
  const [amount, setAmount] = useState('');
  const [currency, setCurrency] = useState('');
  const [maxSteps, setMaxSteps] = useState(3);
  const [draftSections, setDraftSections] = useState(2);
  const [timeout, setTimeoutSeconds] = useState(600);
  const [error, setError] = useState('');
  const [savedDraft, setSavedDraft] = useState(false);
  const [busy, setBusy] = useState(false);
  const mutation = useRef(false);
  const lifetime = useRef<AbortController | null>(null);
  const {
    articleId,
    scope: {tenantId, workspaceId},
  } = target;
  const choice =
    kind === 'SKILL_TRIAL'
      ? selected?.state === 'DRAFT'
      : !selected || selected.state === 'PUBLISHED';
  const money: Money | undefined =
    /^\d{1,12}(?:\.\d{1,8})?$/.test(amount) && /^[A-Z]{3}$/.test(currency)
      ? {amount, currency}
      : undefined;
  const validTimeout =
    Number.isInteger(timeout) && timeout >= 15 && timeout <= 3600;
  const reviewInputMinimum = 12_000;
  const tokenLimits = config && (kind === 'CHAPTER_REVIEW' || kind === 'DRAFTING'
    ? model && taskTokenLimits(model, reviewOnly ? Math.min(config.maxInputTokens, 32_000) : config.maxInputTokens,
    4096, reviewOnly ? reviewInputMinimum : 1)
    : {maxInputTokens: config.maxInputTokens, maxOutputTokens: Math.min(config.maxOutputTokens, 512)});
  const canPrepare = tokenLimits && tokenLimits.maxOutputTokens > 0
    && (reviewOnly ? tokenLimits.maxInputTokens >= reviewInputMinimum : sources.length <= 8);

  useEffect(() => {
    const controller = new AbortController();
    lifetime.current = controller;
    const scopeTarget = {articleId, scope: {tenantId, workspaceId}};
    const token = currentAiCredential();
    void Promise.all([
      reviewOnly ? Promise.resolve([] as SkillVersion[]) : automationPost<SkillVersion[]>(
        'skills/list',
        scopeTarget,
        controller.signal,
      ),
      automationPost<AutomationRun[]>(
        reviewOnly ? 'runs/chapter-review-recent' : 'runs/recent',
        scopeTarget,
        controller.signal,
      ),
    ])
      .then(([versions, history]) => {
        if (!controller.signal.aborted && currentAiCredential() === token) {
          const matching = history.filter(value => (value.intent.kind === 'CHAPTER_REVIEW') === !!reviewOnly);
          setSkills(versions);
          setRuns(matching);
          setRun((current) => current ?? matching[0]);
        }
      })
      .catch((failure) => {
        if (!controller.signal.aborted) setError(message(failure));
      });
    return () => controller.abort();
  }, [articleId, tenantId, workspaceId, subjectId, reviewOnly]);

  function operate(work: (signal?: AbortSignal) => Promise<void>) {
    if (mutation.current) return;
    mutation.current = true;
    setBusy(true);
    setError('');
    void work(lifetime.current?.signal)
      .catch((failure) => {
        setOutput(undefined);
        setError(message(failure));
      })
      .finally(() => {
        mutation.current = false;
        setBusy(false);
      });
  }

  function remember(next: AutomationRun) {
    setRun(next);
    setRuns((history) =>
      [next, ...history.filter((value) => value.id !== next.id)].slice(0, 20),
    );
  }

  function saveSkill(next: SkillVersion) {
    setSelected(next);
    setSkillForm(next.draft);
    setSkills((previous) => [
      next,
      ...previous.filter((value) => skillKey(value) !== skillKey(next)),
    ]);
  }

  function create(next: Pending) {
    operate(async (signal) => {
      if (!writeValue(storage, next))
        throw new Error('浏览器无法保存原任务请求。');
      setPending(next);
      try {
        const token = currentAiCredential();
        const value = await automationPost<AutomationRun>(
          next.path,
          next.body,
          signal,
          next.key,
        );
        if (signal?.aborted || currentAiCredential() !== token) return;
        if (!removeValue(storage))
          throw new Error('已受理，原请求仍保存在本地。');
        setPending(undefined);
        setOutput(undefined);
        remember(value);
      } catch (failure) {
        if (
          failure instanceof AiApiError &&
          failure.httpStatus >= 400 &&
          failure.httpStatus < 500 &&
          failure.httpStatus !== 408 &&
          failure.httpStatus !== 409
        ) {
          removeValue(storage);
          setPending(undefined);
        }
        if (reviewOnly && failure instanceof AiApiError && failure.code === '205010')
          throw new Error('当前资料超过单任务容量，请缩小章节范围或提高模型输入额度。');
        throw failure;
      }
    });
  }

  function start() {
    if (
      !config ||
      !tokenLimits ||
      !canPrepare ||
      !money ||
      !clean ||
      !validTimeout ||
      !choice
    )
      return;
    const body: AutomationStart = {
      target,
      revisionNo,
      kind,
      skill: selected?.reference,
      sources,
      capability: {
        type: 'capability',
        id: config.capabilityId,
        version: config.capabilityVersion,
      },
      binding: {
        type: 'binding',
        id: config.bindingId,
        version: config.bindingVersion,
      },
      budgetRef: config.budgetRef,
      maxCost: money,
      inputTokens: tokenLimits.maxInputTokens,
      outputTokens: tokenLimits.maxOutputTokens,
      maxSteps:
        kind === 'SKILL_TRIAL'
          ? 1
          : kind === 'DRAFTING'
            ? draftSections + 2
            : maxSteps,
      maxSources: 8,
      timeoutSeconds: timeout,
      instruction,
    };
    if (reviewOnly) {
      const {
        target,
        revisionNo,
        capability,
        binding,
        budgetRef,
        maxCost,
        inputTokens,
        outputTokens,
        timeoutSeconds,
        instruction
      } = body;
      create({path: 'runs/start-chapter-review', key: crypto.randomUUID(), body: {
          target,
          revisionNo,
          capability,
          binding,
          budgetRef,
          maxCost,
          inputTokens,
          outputTokens,
          timeoutSeconds,
          instruction,
          chapterIds,
      }});
    } else {
      create({path: 'runs/start', body, key: crypto.randomUUID()});
    }
  }

  function draft() {
    if (!config) return;
    operate(async (signal) => {
      const skillId = selected?.reference.id ?? crypto.randomUUID();
      const version = Math.max(
        0,
        ...skills
          .filter((item) => item.reference.id === skillId)
          .map((item) => Number(item.reference.version)),
      );
      saveSkill(
        await automationPost<SkillVersion>(
          'skills/draft',
          {
            target,
            draft: {
              ...skillForm,
              skillId,
              expectedVersion: version,
              examples: [],
              resources: [],
              action: {type: 'action', id: 'outline', version: '1'},
              capability: {
                type: 'capability',
                id: config.capabilityId,
                version: config.capabilityVersion,
              },
              binding: {
                type: 'binding',
                id: config.bindingId,
                version: config.bindingVersion,
              },
            },
          },
          signal,
        ),
      );
    });
  }

  function changeSkill(next: SkillState) {
    if (!selected) return;
    operate(async (signal) =>
      saveSkill(
        await automationPost<SkillVersion>(
          'skills/transition',
          {
            target,
            change: {
              reference: selected.reference,
              expected: selected.state,
              next,
              trialRunId: next === 'VERIFIED' ? run?.id : undefined,
            },
          },
          signal,
        ),
      ),
    );
  }

  function refresh(id: string) {
    operate(async (signal) =>
      remember(
        await automationPost<AutomationRun>(
          'runs/refresh',
          {target, id},
          signal,
        ),
      ),
    );
  }

  function stepCommand(path: 'advance' | 'stop', confirmOutputDigest?: string) {
    if (!run) return;
    operate(async (signal) =>
      remember(
        await automationPost<AutomationRun>(
          `runs/${path}`,
          {
            target,
            command: {
              id: run.id,
              revision: run.revision,
              confirmOutputDigest,
            },
          },
          signal,
        ),
      ),
    );
  }

  function readOutput(step: number) {
    if (!run) return;
    const token = currentAiCredential();
    const cache = run.intent.kind === 'CHAPTER_REVIEW' && token === credential ? reviewOutputs : undefined;
    const digest = run.steps[step]?.outputDigest;
    const cached = cache?.get(step);
    if (cached && cached.digest === digest) {
      setError('');
      setOutput({step, value: cached});
      return;
    }
    operate(async (signal) => {
      const value = await automationPost<AutomationOutput>('runs/output', {target, id: run.id, step}, signal);
      if (signal?.aborted || currentAiCredential() !== token) return;
      if (value.digest === digest) cache?.set(step, value);
      setOutput({step, value});
    });
  }

  function savePrivateDraft() {
    if (!run || !output) return;
    operate(async (signal) => {
      await automationPost<CommandReceipt<DraftReceipt>>(
        'runs/save-private-draft',
        {
          target,
          id: run.id,
          step: output.step,
          baseVersion: articleVersion,
          digest: output.value.digest,
        },
        signal,
      );
      setSavedDraft(true);
    });
  }

  const trialReady =
    run?.state === 'COMPLETED' &&
    run.intent.kind === 'SKILL_TRIAL' &&
    output?.step === 0 &&
    run.steps[0]?.outputDigest === output.value.digest &&
    selected &&
    run.intent.skill &&
    skillKey(selected) === refKey(run.intent.skill);
  const confirmedOutline =
    run?.state === 'WAITING_CONFIRMATION' &&
    output?.step === 0 &&
    run.steps[0]?.outputDigest === output.value.digest;

  const feeAmount = <Input aria-label="任务费用上限" placeholder="费用上限" value={amount} inputMode="decimal"
                           style={reviewOnly ? reviewFeeFieldStyle : undefined}
                           onChange={event => setAmount(event.target.value)}/>;
  const timeoutField = <Input aria-label="任务时限" type="number" min={15} max={3600} value={timeout}
                              suffix={reviewOnly ? '秒' : undefined}
                              onChange={event => setTimeoutSeconds(Number(event.target.value))}/>;
  const startAction = pending ? (
    <Button block={reviewOnly} disabled={busy} onClick={() => create(pending)}>核对原任务</Button>
  ) : (
    <Button block={reviewOnly}
            disabled={busy || !config || !clean || !money || !validTimeout || !choice || !canPrepare}
            onClick={start}>
      {reviewOnly ? '准备审阅计划' : '登记任务'}
    </Button>
  );
  const recentTasks = runs.length > 0 && <Select
    aria-label="最近自动化任务"
    placeholder="打开最近任务"
    value={run?.id}
    options={runs.map(value => ({
      value: value.id,
      label: `${kinds[value.intent.kind]} · 修订 ${value.intent.target.version} · ${states[value.state]}`,
    }))}
    onChange={id => {
      setOutput(undefined);
      refresh(id);
    }}
  />;

  const body = (
    <div style={reviewOnly ? {display: 'flex', flexDirection: 'column', gap: 8} : undefined}
         className={reviewOnly ? undefined : 'space-y-4'}>
        {error && <Alert type="error" title={error}/>}
        {!reviewOnly && <details>
          <summary>Skill 版本</summary>
          <div className="space-y-2">
            <Select
              className="w-full"
              aria-label="固定 Skill"
              allowClear
              placeholder="选择 Skill 版本"
              value={selected ? skillKey(selected) : undefined}
              options={skills.map((value) => ({
                value: skillKey(value),
                label: `${value.draft.name} · v${value.reference.version} · ${skillStates[value.state]}`,
              }))}
              onChange={(key) => {
                const value = skills.find((item) => skillKey(item) === key);
                setSelected(value);
                setSkillForm(value?.draft ?? emptySkill);
              }}
            />
            {(Object.keys(labels) as Array<keyof SkillFields>).map((key) => (
              <Input.TextArea
                key={key}
                aria-label={labels[key]}
                placeholder={labels[key]}
                value={skillForm[key]}
                autoSize
                maxLength={
                  {
                    name: 100,
                    purpose: 200,
                    instructions: 800,
                    trialExpectation: 300,
                  }[key]
                }
                onChange={(event) =>
                  setSkillForm((value) => ({
                    ...value,
                    [key]: event.target.value,
                  }))
                }
              />
            ))}
            <Space wrap>
              <Button
                disabled={
                  busy ||
                  !config ||
                  Object.values(skillForm).some((value) => !value.trim())
                }
                onClick={draft}
              >
                {selected ? '保存为新版本' : '保存 Skill 草稿'}
              </Button>
              {selected?.state === 'DRAFT' && (
                <Button
                  disabled={busy || !trialReady}
                  onClick={() => changeSkill('VERIFIED')}
                >
                  确认试用通过
                </Button>
              )}
              {selected?.state === 'VERIFIED' && (
                <Button
                  disabled={busy}
                  onClick={() => changeSkill('PUBLISHED')}
                >
                  发布该版本
                </Button>
              )}
              {selected?.state === 'PUBLISHED' && (
                <Button disabled={busy} onClick={() => changeSkill('DISABLED')}>
                  停用该版本
                </Button>
              )}
            </Space>
          </div>
        </details>}

        {!config && (
          <Alert type="info" title={reviewOnly ? '请先在会话配置中应用模型和预算。' : '先在文章 AI 中应用模型和预算配置。'}/>
        )}
        <div>
          {reviewOnly ? `审阅已保存修订 ${revisionNo}。先查看区间和费用上限，再确认执行。`
            : `目标为整篇文章的已保存修订 ${revisionNo}，附带 ${sources.length} 篇已选参考资料。`}
        </div>
        {reviewOnly && !!chapters?.length &&
          <Select<string[], { label: string; value: string; depth: number }>
            mode="multiple" aria-label="审阅章节" placeholder="选择章节，留空审阅全文"
            options={articleHeadingHierarchy(chapters).map(({depth}, index) => ({
              label: chapters[index].title, value: chapters[index].id, depth,
            }))}
            optionRender={({data}) => <span className="block truncate"
                                            style={{paddingInlineStart: data.depth * ARTICLE_HEADING_INDENT}}>
                    {data.label}
                  </span>}
                  maxCount={24} className="w-full" value={chapterIds} onChange={setChapterIds}/>}
      {reviewOnly ? <>
        <Flex gap={8}>
          {feeAmount}
          <Select aria-label="预算币种" placeholder="预算币种" value={currency || undefined}
                  style={reviewFeeFieldStyle} options={reviewCurrencies}
                  showSearch={{optionFilterProp: 'label'}} onChange={setCurrency}/>
        </Flex>
        {timeoutField}
      </> : <Space wrap>
        <Select
            aria-label="自动化类型"
            value={kind}
            onChange={setKind}
            options={(agent
                ? ['DRAFTING', 'SKILL_TRIAL', 'REVIEW_AGENT']
                : ['DRAFTING', 'SKILL_TRIAL']
            ).map((value) => ({
              value: value as AutomationKind,
              label: kinds[value as AutomationKind],
            }))}
        />
        {feeAmount}
          <Input
            aria-label="预算币种"
            placeholder="预算币种"
            maxLength={3}
            value={currency}
            onChange={(event) => setCurrency(event.target.value.toUpperCase())}
          />
          <ArticleTooltip label="任务时限（秒）">
            {timeoutField}
          </ArticleTooltip>
          {kind === 'REVIEW_AGENT' && (
            <Select
              aria-label="最大步骤数"
              value={maxSteps}
              onChange={setMaxSteps}
              options={[1, 2, 3].map((value) => ({
                value,
                label: `最多 ${value} 步`,
              }))}
            />
          )}
          {kind === 'DRAFTING' && (
            <Select
              aria-label="正文起草段数"
              value={draftSections}
              onChange={setDraftSections}
              options={[
                {value: 1, label: '单段起草'},
                {value: 2, label: '两段起草'},
              ]}
            />
          )}
      </Space>}
        {selected && (
          <div>
            选用 Skill {selected.draft.name} · v{selected.reference.version}
          </div>
        )}
        <Input.TextArea
          aria-label="任务要求"
          placeholder="任务要求"
          maxLength={400}
          value={instruction}
          onChange={(event) => setInstruction(event.target.value)}
          autoSize={{minRows: 2, maxRows: 5}}
        />
      {reviewOnly ? <>{startAction}{recentTasks}</> : <Space wrap>{startAction}{recentTasks}</Space>}

        {run && (
          <section aria-label="任务检查点" className="space-y-2 border-t pt-3">
            {run.intent.kind === 'REVIEW_AGENT' && !agent && (
              <Alert type="info" title="证据审阅已停用，仍可核对历史任务。"/>
            )}
            <Space wrap>
              <Tag>{kinds[run.intent.kind]}</Tag>
              <Tag>{states[run.state]}</Tag>
              <span>
                修订 {run.intent.target.version} · 每步预估上限{' '}
                {run.perStep.amount} {run.perStep.currency}
              </span>
              <span>截止 {new Date(run.deadline).toLocaleString()}</span>
              <span>
                任务上限 {run.intent.maxCost.amount}{' '}
                {run.intent.maxCost.currency}
              </span>
            </Space>
            {run.reusedOutlineFrom && <div>已复用原任务的固定提纲。</div>}
            {run.reason && (
              <Alert
                type="info"
                title={reasons[run.reason] ?? `执行状态 ${run.reason}`}
              />
            )}
            {run.next && <div>下一步 {steps[run.next]}</div>}
            {run.intent.kind === 'CHAPTER_REVIEW' && <ArticleChapterReviewCoverage key={run.id} run={run} target={target}/>}
            <ol className="space-y-1">
              {run.steps.map((step, index) => {
                const label =
                  step.kind === 'DRAFT'
                    ? `起草第 ${index} 段`
                    : step.kind === 'REVIEW_CHAPTER' ? `审阅区间 ${index + 1}` : steps[step.kind];
                const expanded = run.intent.kind === 'CHAPTER_REVIEW' ? output?.step === index : undefined;
                return (
                  <li key={step.requestDigest}>
                    <Space wrap>
                      <span>
                        {label} ·{' '}
                        {step.outputDigest
                          ? '已核对'
                          : step.invocationId
                            ? '已受理'
                            : '回执待确认'}
                      </span>
                      {step.outputDigest && (
                        <Button
                          size="small"
                          disabled={busy}
                          aria-expanded={expanded}
                          onClick={() => expanded ? setOutput(undefined) : readOutput(index)}
                        >
                          {expanded ? '收起' : '查看'}{label}
                        </Button>
                      )}
                    </Space>
                  </li>
                );
              })}
            </ol>
            {output && (
              <section className="rounded border p-3" aria-label="固定步骤结果">
                {run.intent.kind === 'CHAPTER_REVIEW'
                  ? <MarkdownText text={output.value.text} className="ai-markdown chapter-review-markdown"/>
                  : <div className="whitespace-pre-wrap break-words">{output.value.text}</div>}
                {run.state === 'COMPLETED' &&
                  ['DRAFT', 'SUGGEST'].includes(
                    run.steps[output.step]?.kind ?? '',
                  ) && (
                    <Button
                      size="small"
                      disabled={
                        busy ||
                        !clean ||
                        !editable ||
                        String(revisionNo) !== run.intent.target.version ||
                        output.value.sources.some(
                          (source) =>
                            source.resourceId !== articleId ||
                            source.version !== run.intent.target.version,
                        )
                      }
                      onClick={savePrivateDraft}
                    >
                      确认追加到私有草稿
                    </Button>
                  )}
              </section>
            )}
            {savedDraft && (
              <Alert type="success" title="已保存到我的私有草稿。"/>
            )}
            <Space wrap>
              <Button disabled={busy} onClick={() => refresh(run.id)}>
                核对任务状态
              </Button>
              {run.state === 'READY' &&
                (run.intent.kind !== 'REVIEW_AGENT' || agent) && (
                  <Button
                    type="primary"
                    disabled={busy}
                    onClick={() => stepCommand('advance')}
                  >
                    {reviewOnly && run.steps.length === 0 ? '确认费用并执行首段' : '执行下一步'}
                  </Button>
                )}
              {run.state === 'ADMITTING' &&
                (run.intent.kind !== 'REVIEW_AGENT' || agent) && (
                  <Button
                    disabled={busy}
                    onClick={() => stepCommand('advance')}
                  >
                    用原键恢复受理
                  </Button>
                )}
              {run.state === 'WAITING_CONFIRMATION' && (
                <Button
                  type="primary"
                  disabled={busy || !confirmedOutline}
                  onClick={() => stepCommand('advance', output?.value.digest)}
                >
                  确认此提纲并起草
                </Button>
              )}
              {[
                'READY',
                'WAITING_CONFIRMATION',
                'RUNNING',
                'ADMITTING',
                'UNKNOWN',
              ].includes(run.state) && (
                <Button disabled={busy} onClick={() => stepCommand('stop')}>
                  停止任务
                </Button>
              )}
            </Space>
            {run.intent.kind === 'DRAFTING' && run.steps[0]?.outputDigest && (
              <Space wrap>
                <Input
                  aria-label="起草补充要求"
                  placeholder="起草补充要求"
                  value={draftInstruction}
                  maxLength={200}
                  onChange={(event) => setDraftInstruction(event.target.value)}
                />
                <Button
                  disabled={
                    busy ||
                    !!pending ||
                    !money ||
                    !validTimeout ||
                    !draftInstruction.trim()
                  }
                  onClick={() =>
                    create({
                      key: crypto.randomUUID(),
                      path: 'runs/redraft',
                      body: {
                        target,
                        command: {
                          id: run.id,
                          revision: run.revision,
                          draftInstruction,
                          maxCost: money,
                          timeoutSeconds: timeout,
                        },
                      },
                    })
                  }
                >
                  复用提纲并登记新起草
                </Button>
              </Space>
            )}
          </section>
        )}
      </div>
  );
  return reviewOnly ? <ConfigProvider componentSize="small">{body}</ConfigProvider>
    : <Drawer title="写作自动化" size="large" open onClose={close}>{body}</Drawer>;
}

function refKey(ref: { id: string; version: string }) {
  return JSON.stringify([ref.id, ref.version]);
}

function skillKey(skill: SkillVersion) {
  return refKey(skill.reference);
}

function message(failure: unknown) {
  return failure instanceof Error ? failure.message : '操作暂不可用';
}
