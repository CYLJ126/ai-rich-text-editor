import {type AiRequestOptions, post, postResult} from './request';
import type {AiResult, AiScope, AnswerCandidate, DefinitionRef, GenerationOptions} from './types';

export interface ChatCommandQuery {
  scope: AiScope;
  conversationId: string;
  operationKey?: string;
}

export interface ResourceSelection {
  resourceType: string;
  resourceId: string;
  version: string;
  draftId?: string | null;
  draftRevision?: number | null;
  rangeRef?: string | null;
  reference?: FixedResourceReference | null;
  credential?: string | null;
}

export interface FixedResourceReference extends Omit<ResourceSelection, 'reference' | 'credential'> {
  contentDigest: string | null;
}

export interface ChatSource {
  citationId: string;
  resource: FixedResourceReference;
  excerptDigest: string | null;
}

interface Truncation {
  selectionId: string;
  reason: string;
  omittedCharacters: number;
}

interface ResultReference {
  resultId: string;
  resultType: string;
  schemaVersion: number;
  contentDigest: string;
  partial: boolean;
}

export interface ChatResultCandidate {
  conversationId: string;
  turnId: string;
  candidate: AnswerCandidate;
}

export interface ResultSelection {
  query: ChatResultCandidate;
  expectedResult: ResultReference;
}

export interface ChatResultEvidence {
  query: ChatResultCandidate;
  result: ResultReference;
  executionVersion: number;
  text: string;
  sources: ChatSource[];
  historySources?: ChatSource[];
  truncations: Truncation[];
  assistant?: { displayName: string; profile: DefinitionRef<'chat-profile'> | null } | null;
  tools?: DefinitionRef<'binding'>[];
  adoption: 'ELIGIBLE' | 'TOOL_RESTRICTED' | 'INCOMPLETE_LINEAGE' | 'TRUNCATED';
}

export type HistoryMode = 'DEFAULT' | 'NONE' | 'EXCLUDE_MANAGED';
export type SelectionMode = 'INHERIT' | 'NONE' | 'OVERRIDE';

export interface TurnSelection<T extends string> {
  mode: SelectionMode;
  values: DefinitionRef<T>[];
}

export interface ChatDefaultSettings {
  assistant: DefinitionRef<'chat-profile'> | null;
  tools: DefinitionRef<'binding'>[];
}

export interface ChatDefaults {
  version: number;
  settings: ChatDefaultSettings;
}

export type VisionChatPart = { type: 'TEXT'; text: string }
  | { type: 'IMAGE'; source: { kind: 'DRAFT'; draftId: string; version: number } }
  | { type: 'IMAGE'; source: { kind: 'GENERATED'; artifactId: string; version: number; allowConversion?: boolean } };

export interface ChatCommandIntent {
  conversationId: string;
  conversationVersion: number;
  defaultsVersion: number;
  text?: string;
  content?: VisionChatPart[];
  binding: DefinitionRef<'binding'>;
  capability: DefinitionRef<'capability'>;
  modelBudgetRef: string;
  maxInputTokens: number;
  generation: GenerationOptions;
  timeoutSeconds: number;
  assistant: TurnSelection<'chat-profile'>;
  tools: TurnSelection<'binding'>;
  toolLimits?: { timeout: string; maxModelRounds: number; maxToolCalls: number; maxConcurrentTools: number };
  runBudgets?: { currency: string; amount: string }[];
  toolBudgetRefs?: Record<string, string>;
  resources: ResourceSelection[];
  historyMode: HistoryMode;
  rewriteSource?: ResultSelection;
  readOnlyTools?: boolean;
  mode?: undefined;
}

export interface MediaChatCommandIntent {
  mode: 'IMAGE_GENERATION';
  conversationId: string;
  conversationVersion: number;
  defaultsVersion: number;
  binding: DefinitionRef<'binding'>;
  capability: DefinitionRef<'capability'>;
  modelBudgetRef: string;
  prompt: string;
  size: string;
  quality: string;
  outputFormat: string;
}

export interface RegenerateMediaChatCommandIntent {
  mode: 'REGENERATE';
  conversationId: string;
  conversationVersion: number;
  defaultsVersion: number;
  originalInvocationId: string;
}

interface Fee {
  currency: string;
  amount: string | number;
}

export interface ConfirmedChatScope {
  version: number;
  scopeDigest: string;
  effective: ChatDefaultSettings;
  binding: DefinitionRef<'binding'>;
  fees: Fee[];
  accountRefs: string[];
  grantedAt: string;
}

export interface ChatPreview {
  confirmation: string;
  effective: ChatDefaultSettings;
  kind: 'INVOCATION' | 'RUN';
  fees: Fee[];
  accountRefs: string[];
  inputTokens: number;
  maxInputTokens: number;
  maxOutputTokens: number;
  expiresAt: string;
  canRemember: boolean;
  canReuse: boolean;
  requiresImageConfirmation?: boolean;
  requiresDocumentConfirmation?: boolean;
  mediaExecutionSeconds?: number;
  historyTurnIds: string[];
  materials: {
    resolved: FixedResourceReference[];
    included: ChatSource[];
    truncations: Truncation[];
    coverage: {
      reference: FixedResourceReference; citationId: string | null; includedCharacters: number;
      omittedCharacters: number; previewText: string | null
    }[];
    historyMode: HistoryMode;
    excludedHistory: number;
    historyEvidenceIncomplete: boolean;
    rewriteSource: ResultSelection | null;
  } | null;
}

export type ChatConfirmationMode = 'ONCE' | 'REMEMBER' | 'REUSE';

export interface ChatSendRequest {
  scope: AiScope;
  intent: ChatCommandIntent | MediaChatCommandIntent | RegenerateMediaChatCommandIntent;
  confirmation: string;
  mode: ChatConfirmationMode;
}

export interface ReceiptIdentity extends Required<Pick<ChatCommandQuery, 'conversationId' | 'operationKey'>> {
  kind: 'INVOCATION' | 'RUN';
  deadline: string;
}

export type ChatSendReceipt = ReceiptIdentity & (
  | { state: 'PENDING' }
  | { state: 'NOT_ACCEPTED'; reason: string | null }
  | { state: 'ACCEPTED'; executionId: string; turnId: string; acceptedAt: string }
  );

export const CHAT_DEFAULTS_CHANGED = 'arte-ai-chat-defaults-changed';

const command = 'chat/commands/';

async function value<T>(path: string, data: unknown, options?: AiRequestOptions, key?: string) {
  return (await postResult<T>(command + path, data, options, key)).body.data;
}

async function nullable<T>(path: string, data: unknown, options?: AiRequestOptions, key?: string) {
  return (await post<AiResult<T | null>>(command + path, data, options, key)).body.data ?? null;
}

export const getChatDefaults = (query: ChatCommandQuery, options?: AiRequestOptions) =>
  value<ChatDefaults>('defaults/get', query, options);
export const applyChatDefaults = (query: ChatCommandQuery, defaults: {
  expectedVersion: number;
  settings: ChatDefaultSettings
}, key: string, options?: AiRequestOptions) =>
  value<ChatDefaults>('defaults/apply', {...query, defaults}, options, key);
export const getConfirmedChatScope = (query: ChatCommandQuery, options?: AiRequestOptions) =>
  nullable<ConfirmedChatScope>('confirmation/get', query, options);
export const revokeConfirmedChatScope = (query: ChatCommandQuery, version: number, options?: AiRequestOptions) =>
  value<boolean>('confirmation/revoke', {...query, version}, options);
export const preflightChat = (data: {
  scope: AiScope;
  intent: ChatSendRequest['intent']
}, options?: AiRequestOptions) =>
  value<ChatPreview>('preflight', data, options);
export const sendChatCommand = (data: ChatSendRequest, key: string, options?: AiRequestOptions) =>
  value<ChatSendReceipt>('send', data, options, key);
export const getChatCommandStatus = (query: ChatCommandQuery, options?: AiRequestOptions) =>
  nullable<ChatSendReceipt>('status', query, options);
export const getRecentChatCommands = (query: ChatCommandQuery, options?: AiRequestOptions) =>
  value<ChatSendReceipt[]>('recent', query, options);
export const continueChatCommand = (query: ChatCommandQuery & { operationKey: string }, options?: AiRequestOptions) =>
  value<ChatSendReceipt>('continue', query, options, query.operationKey);
export const closeChatCommand = (query: ChatCommandQuery & {
  operationKey: string
}, action: 'withdraw' | 'reconcile', options?: AiRequestOptions) =>
  nullable<ChatSendReceipt>(action, query, options, query.operationKey);
export const getChatResultEvidence = (scope: AiScope, candidate: ChatResultCandidate, options?: AiRequestOptions) =>
  value<ChatResultEvidence>('result-evidence', {scope, candidate}, options);

export const getChatTurnArticles = (scope: AiScope, conversationId: string, turnId: string, options?: AiRequestOptions) =>
  value<{ recorded: boolean; unavailable: boolean; articles: FixedResourceReference[] }>('turn-articles', {
    scope,
    conversationId,
    turnId
  }, options);
