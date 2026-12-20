import type {ArticleChatContext} from '@/services/arte-article/ai';

/** AI HTTP 请求和响应类型。 */
export interface AiScope {
  tenantId: string;
  workspaceId: string;
}

export interface DiscoverChatOptionsRequest {
  scope: AiScope;
  includeUnpreparedModels?: boolean;
}

/** 后端公开的配置选择白名单，金额由 getBudget 单独查询。 */
export interface ChatModelOption {
  /** 公共模型的稳定管理定位及定义来源；旧 Grant 目录可不返回。 */
  resourceId?: string;
  source?: 'FIXED' | 'DATABASE' | 'PERSONAL';
  displayName: string;
  binding: DefinitionRef<'binding'>;
  capability: DefinitionRef<'capability'>;
  contextWindowTokens: number;
  limits: {
    maxInputTokens: number;
    maxOutputTokens: number;
    maxInputBytes: number;
    maxOutputBytes: number;
    maxTimeoutSeconds: number;
  };
  defaults: {
    maxInputTokens: number;
    maxOutputTokens: number;
    timeoutSeconds: number;
  };
  budgetRefs: string[];
  /** 由当前网关及固定模型契约共同确认；旧服务未返回时按不支持处理。 */
  toolCallsSupported?: boolean;
  imageInputSupported?: boolean;
  thinking?: ThinkingCapability;
}

export interface ThinkingCapability {
  configurable: boolean;
  options: { value: string; label: string }[];
  defaultValue: string;
  visibility: 'TEXT' | 'SUMMARY' | 'HIDDEN' | 'NOT_GUARANTEED';
  streaming: boolean;
  tools: boolean;
  maxOutputTokens: number;
}

export interface ChatConfigurationResponse {
  modelOptions: ChatModelOption[];
  mediaOptions?: ChatMediaOption[];
}

export interface ChatMediaOption {
  resourceId?: string;
  displayName: string;
  binding: DefinitionRef<'binding'>;
  capability: DefinitionRef<'capability'>;
  budgetRefs: string[];
  image: { size: string; quality: string; outputFormat: string };
}

export interface DefinitionRef<T extends string = string> {
  type: T;
  id: string;
  version: string;
}

export interface ResourceRef {
  resourceType: string;
  resourceId: string;
  version: string | null;
  draftId: string | null;
  rangeRef: string | null;
  contentDigest: string | null;
}

export interface AiResultMetadata {
  success: true;
  code: string;
  desc: string;
}

export interface AiResult<T> extends AiResultMetadata {
  data: T;
  statistics?: Record<string, unknown> | null;
}

/** PageView 的 records 在顶层，不在 data 内。 */
export interface AiPage<T> extends AiResultMetadata {
  records: T[];
  current: number;
  size: number;
  total: number;
  pages?: number;
}

export interface AiHttpResponse<T> {
  httpStatus: number;
  body: T;
}

/** 页码从 1 开始，size 最大 100；省略时后端默认 current=1、size=20。 */
export interface PageQuery {
  current?: number;
  size?: number;
}

export interface CreateDefaultConversationRequest {
  scope: AiScope;
  /** 点击创建时固定的上海日期（yyyy-MM-dd）；缺省仅兼容旧待确认请求。 */
  localDate?: string;
}

export interface CreateConversationRequest {
  scope: AiScope;
  title: string;
  /** 可选的固定助手聊天配置。 */
  chatProfile?: DefinitionRef | null;
  /** 当前最小链路只支持省略或空数组。 */
  resources?: ResourceRef[];
}

export interface GetConversationRequest {
  scope: AiScope;
  conversationId: string;
}

export interface ListConversationsRequest {
  scope: AiScope;
  page?: PageQuery;
}

export interface QueryTurnsRequest extends ListConversationsRequest {
  conversationId: string;
  expectedVersion: number;
}

/** 会话入口的权威时点投影；同一业务版本也可能发生占用变化。 */
export interface ConversationExecutionState {
  conversationId: string;
  version: number;
  activeExecution: { kind: 'INVOCATION' | 'RUN'; executionId: string } | null;
  /** 仅供展示，不用作读取响应排序。 */
  observedAt: string;
  activeMediaInvocationId?: string | null;
  activeMediaStage?: string | null;
  mediaProgress?: {blockedOrigin?: string | null; saveUntil?: number | null; acceptedAt: number} | null;
  latestMediaInvocationId?: string | null;
}

export interface ConversationResponse {
  conversationId: string;
  title: string;
  version: number;
  /** 后端已接入共享命令，可按原键查询和恢复。新发送资格由后端另行校验。 */
  publicChatCommands?: boolean;
  chatProfile: DefinitionRef | null;
  resources: ResourceRef[];
  state: 'ACTIVE' | 'DELETED';
  createdAt: string;
  updatedAt: string;
}

/** 新列表投影与 Conversation.version 独立，不包含消息／资源快照。 */
export interface ConversationTitleMetadata {
  title: string;
  metadataVersion: number;
  titleManuallyEdited: boolean;
  autoTitleResolved: boolean;
}

export interface ConversationListItem extends ConversationTitleMetadata {
  conversationId: string;
  pinned: boolean;
  previewText: string | null;
  userMessageCount: number | null;
  lastMessageGeneratedAt: string | null;
  sortActivityAt: string;
  createdAt: string;
  statisticsReady: boolean;
  executionState?: 'PENDING' | 'INVOCATION' | 'TOOL_CHAT_RUN' | null;
}

export interface ConversationCursorPage {
  records: ConversationListItem[];
  nextCursor: string | null;
  hasMore: boolean;
  total: number | null;
}

export interface ConversationWindow {
  pinned: ConversationCursorPage;
  normal: ConversationCursorPage;
  anchorConversationId: string | null;
  anchorFallback: boolean;
}

export interface ConversationMetadataReceipt {
  conversationId: string;
  commandId: string;
  conversation: ConversationListItem;
  pinnedCount: number;
  changed: boolean;
}

export type ConversationMetadataRequest =
  { scope: AiScope; conversationId: string; expectedMetadataVersion: number }
  & (
  { kind: 'rename'; title: string } | { kind: 'pin'; pinned: boolean }
  );

export interface ConversationCommandResult {
  commandId: string;
  outcome: string;
  receipt: ConversationMetadataReceipt | null;
}

export interface ArtifactRef {
  artifactId: string;
  version: string;
  mediaType: string;
  contentDigest: string;
  byteSize: number;
}

// HTTP 文本部分没有 type 字段，通过 text / modality 区分。
export type MessageContent =
  | { text: string }
  | { modality: 'IMAGE' | 'AUDIO' | 'VIDEO' | 'FILE'; reference: ArtifactRef };

export interface ChatMessage {
  messageId: string;
  role: 'SYSTEM' | 'USER' | 'ASSISTANT' | 'TOOL';
  content: MessageContent[];
  toolCalls: {
    callId: string;
    tool: DefinitionRef<'tool'>;
    /** 当前文本链路不解释 StructuredValue 的传输结构。 */
    arguments: unknown;
  }[];
  toolCallId: string | null;
}

/** 回答候选的根执行引用；Run ID 不放入 invocationIds。 */
export interface AnswerCandidate {
  kind: 'INVOCATION' | 'TOOL_CHAT_RUN';
  executionId: string;
}

export interface ConversationTurnResponse {
  turnId: string;
  conversationId: string;
  sequence: number;
  parentTurnId: string | null;
  supersedesTurnId: string | null;
  userMessage: ChatMessage;
  /** 普通 Invocation 的兼容投影。 */
  invocationIds: string[];
  selectedInvocationId: string | null;
  /** 旧服务端可能缺省；新服务端始终返回完整类型化候选。 */
  candidates?: AnswerCandidate[];
  selectedCandidate?: AnswerCandidate | null;
  version: number;
  createdAt: string;
  updatedAt: string;
}

export interface GenerationOptions {
  maxOutputTokens: number;
  thinkingEffort?: string;
  temperature?: number | null;
  topP?: number | null;
  stopSequences: string[];
}

export interface SubmitChatRequest extends GetConversationRequest {
  article?: ArticleChatContext;
  expectedVersion: number;
  text: string;
  capability: DefinitionRef<'capability'>;
  binding: DefinitionRef<'binding'>;
  budgetRef: string;
  maxInputTokens: number;
  generationOptions: GenerationOptions;
  timeoutSeconds: number;
}

/** HTTP 202 表示受理，不能据此判定回答成功。 */
export interface ChatAcceptedResponse {
  invocationId: string;
  conversationId: string;
  kind: 'INVOCATION';
  acceptedAt: string;
  titleMetadata?: ConversationTitleMetadata | null;
}

export type CapabilityKind =
  | 'GENERATION'
  | 'EMBEDDING'
  | 'MEDIA'
  | 'TOOL'
  | 'REMOTE_APPLICATION';

export type ActiveInvocationState = 'ACCEPTED' | 'WAITING_APPROVAL' | 'QUEUED' | 'RUNNING';
export type TerminalInvocationState =
  | 'SUCCEEDED'
  | 'FAILED'
  | 'CANCELLED'
  | 'TIMED_OUT'
  | 'INTERRUPTED'
  | 'UNKNOWN';
export type InvocationState = ActiveInvocationState | TerminalInvocationState;

export interface ExecutionError {
  code: string;
  phase:
    | 'VALIDATION'
    | 'AUTHORIZATION'
    | 'ADMISSION'
    | 'DISPATCH'
    | 'INVOCATION'
    | 'OUTPUT'
    | 'PERSISTENCE'
    | 'SETTLEMENT';
  retryable: boolean;
  sideEffect: 'NONE' | 'POSSIBLE' | 'CONFIRMED';
  certainty: 'KNOWN' | 'UNKNOWN';
  correlationId: string;
}

export interface ControlReceipt {
  commandId: string;
  executionId: string;
  command: 'CANCEL' | 'PAUSE' | 'RESUME';
  outcome: 'ACCEPTED' | 'ALREADY_TERMINAL' | 'UNSUPPORTED';
  receivedAt: string;
}

export interface InvocationQuery {
  scope: AiScope;
  invocationId: string;
}

export interface InvocationEventsRequest extends InvocationQuery {
  /** 排他游标，首次为 0；下一页使用 nextCursor.afterSequence。 */
  afterSequence: number;
  /** 1～256。 */
  limit: number;
}

export type InvocationBudgetState =
  | 'NOT_RESERVED'
  | 'RESERVED'
  | 'PENDING_RECONCILIATION'
  | 'SETTLED'
  | 'RELEASED';

export interface InvocationStatusResponse {
  /** 该调用是否要求保留直接所属会话占用；不代表整个会话空闲或当前可发送。 */
  blocksConversation: boolean;
  thinkingEnabled?: boolean;
  invocationId: string;
  kind: CapabilityKind;
  conversation: {
    conversationId: string;
    conversationVersion: number;
    turnId: string;
  } | null;
  state: InvocationState;
  version: number;
  /** 本次调用的预留状态；终态与账本结算可先后提交。 */
  budgetState?: InvocationBudgetState;
  activeAttemptId: string | null;
  resultAvailable: boolean;
  partial: boolean | null;
  error: ExecutionError | null;
  acceptedAt: string;
  updatedAt: string;
}

/** null 为未知用量，与已知为 0 区别对待。 */
export interface Usage {
  basis: 'UNKNOWN' | 'ESTIMATED' | 'PROVIDER_REPORTED';
  inputTokens: number | null;
  outputTokens: number | null;
  totalTokens: number | null;
}

export type FinishReason =
  | 'STOP'
  | 'TOOL_CALLS'
  | 'LENGTH'
  | 'CONTENT_FILTER'
  | 'OTHER';

export interface ModelResult {
  resultId: string;
  model: { providerId: string; modelId: string; revision: string | null };
  outputs: ChatMessage[];
  finishReason: FinishReason;
  complete: boolean;
  structuredOutput: unknown;
  usage: Usage;
  sources: {
    citationId: string;
    resource: ResourceRef;
    excerptDigest: string;
  }[];
}

/** 文本页面只解释 GENERATION；其他能力的结果保留原始值。 */
export type InvocationResultResponse =
  | { invocationId: string; kind: 'GENERATION'; result: { value: ModelResult } }
  | {
  invocationId: string; kind: 'MEDIA'; result: {
    value: {
      artifacts: {
        artifactId: string; version: string; mediaType: string; byteSize: number;
      }[]; usage: Usage; reportedImages?: number
    }
  }
}
  | {
  invocationId: string;
  kind: Exclude<CapabilityKind, 'GENERATION' | 'MEDIA'>;
  result: { value: unknown };
  /** TOOL 标准 JSON 原文，保留大整数与精确小数；不要转为 JS number。 */
  outputJson?: string | null;
};

export type GenerationEvent =
  | { text: string }
  | {
  index: number;
  callId: string | null;
  toolName: string | null;
  argumentsFragment: string;
}
  | { usage: Usage }
  | { reason: FinishReason };

export interface ResultRef {
  resultId: string;
  resultType: string;
  schemaVersion: number;
  contentDigest: string;
  partial: boolean;
}

interface ExecutionEventMetadata {
  schemaVersion: number;
  executionId: string;
  attemptId: string | null;
  sequence: number;
  occurredAt: string;
  payloadType: string;
  payloadVersion: number;
}

export type ExecutionEvent = ExecutionEventMetadata &
  (
    | {
    kind: 'ACCEPTED' | 'STARTED' | 'CHECKPOINT';
    payload: { state: ActiveInvocationState };
  }
    | { kind: 'OUTPUT'; payload: { events: GenerationEvent[] } }
    | {
    kind: 'BUDGET_CHANGED';
    payload: {
      state: Exclude<InvocationBudgetState, 'NOT_RESERVED'>;
      reservationVersion: number;
      accountVersion: number;
    };
  }
    | {
    kind: 'CONTROL';
    payload: {
      receipt: {
        commandId: string;
        executionId: string;
        command: 'CANCEL' | 'PAUSE' | 'RESUME';
        outcome: 'ACCEPTED' | 'ALREADY_TERMINAL' | 'UNSUPPORTED';
        receivedAt: string;
      };
    };
  }
    | {
    kind: 'TERMINAL';
    payload: {
      state: TerminalInvocationState;
      result: ResultRef | null;
      error: ExecutionError | null;
    };
  }
    );

export interface InvocationEventsResponse {
  invocationId: string;
  /** 空数组仅表示本次没有新事件，不代表调用结束。 */
  events: ExecutionEvent[];
  nextCursor: { executionId: string; afterSequence: number };
  retainedAfterSequence: number;
}

export interface BudgetQuery {
  scope: AiScope;
  budgetRef: string;
}

/** 金额为十进制字符串，available 可以为负数；不要转为 JS number。 */
export interface BudgetAccountRef {
  tenantId: string;
  type: 'budget-account';
  resourceId: string
}

export interface ReconciliationHandling {
  status: 'SELF_SERVICE' | 'ASSIGNED' | 'UNASSIGNED';
  responsible: { subjectId: string; displayName: string | null } | null;
}
export interface BudgetAccountResponse {
  accountRef: BudgetAccountRef;
  reconciliationHandling: ReconciliationHandling;
  budgetRef: string;
  currency: string;
  limit: string;
  held: string;
  charged: string;
  available: string;
  rateVersion: DefinitionRef<'rate'>;
  version: number;
}

export interface RegenerateChatRequest {
  scope: AiScope;
  originalInvocationId: string;
  expectedConversationVersion: number;
  timeoutSeconds: number;
}

export interface RegenerateAcceptedResponse {
  executionId: string;
  kind: 'INVOCATION';
  acceptedAt: string;
  titleMetadata?: ConversationTitleMetadata | null;
}

export interface PendingReconciliation {
  invocationId: string;
  conversationId: string | null;
  state: InvocationStatusResponse['state'];
  invocationVersion: number;
  reservationId: string;
  reservationVersion: number;
  budgetRef: string;
  reserved: { amount: string; currency: string };
  remoteRequestId: string | null;
  acceptedAt: string;
  pendingSince: string | null;
}

export interface PendingReconciliationResponse {
  page: { current: number; size: number; total: number; records: PendingReconciliation[] };
  canReconcile: boolean;
}

export interface ConfirmReconciliationRequest {
  scope: AiScope;
  budgetRef: string;
  invocationId: string;
  invocationVersion: number;
  reservationId: string;
  reservationVersion: number;
  actualCharge: string;
  currency: string;
  evidenceRef: string;
  note: string;
  executionEnded: boolean;
}

export interface ReconciliationReceipt {
  key: string;
  invocationId: string;
  reservationId: string;
  budgetRef: string;
  charge: { amount: string; currency: string };
  evidenceRef: string;
  note: string;
  reviewer: { subjectId: string; displayName: string | null; kind: 'USER' | 'SERVICE' };
  traceId: string;
  state: InvocationStatusResponse['state'];
  invocationVersion: number;
  reservationVersion: number;
  confirmedAt: string;
}

/** 每批最多 20 个；missing 对不存在及归属不符使用相同投影。 */
export interface InvocationSnapshotResponse {
  invocationId: string;
  status: InvocationStatusResponse | null;
  result: InvocationResultResponse | null;
  /** 随可读结果返回的持久化引用 ID，用于匹配已固定的回答。 */
  storedResultId?: string | null;
  missing: boolean;
}
