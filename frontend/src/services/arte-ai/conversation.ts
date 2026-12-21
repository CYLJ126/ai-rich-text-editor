import {z} from 'zod';
import {AiApiError, type AiRequestOptions, postPage, postResult, requireIdempotencyKey} from './request';
import {
  conversationCommandSchema,
  conversationItemSchema,
  conversationPageSchema,
  conversationReceiptSchema,
  conversationWindowSchema,
  directoryData
} from './conversationDirectorySchema';
import type {
  AiScope,
  ConversationCommandResult,
  ConversationCursorPage,
  ConversationExecutionState,
  ConversationListItem,
  ConversationMetadataReceipt,
  ConversationMetadataRequest,
  ConversationResponse,
  ConversationTurnResponse,
  ConversationWindow,
  CreateConversationRequest,
  CreateDefaultConversationRequest,
  GetConversationRequest,
  ListConversationsRequest,
  QueryTurnsRequest,
} from './types';

/** 同一次创建的重试应复用调用方保存的幂等键。 */
export function createConversation(
  data: CreateConversationRequest,
  idempotencyKey: string,
  options?: AiRequestOptions,
) {
  return postResult<ConversationResponse>(
    'conversation/createConversation',
    data,
    options,
    requireIdempotencyKey(idempotencyKey),
  );
}

export function listConversations(
  data: ListConversationsRequest,
  options?: AiRequestOptions,
) {
  return postPage<ConversationResponse>(
    'conversation/listConversations',
    data,
    options,
  );
}

export function getConversation(
  data: GetConversationRequest,
  options?: AiRequestOptions,
) {
  return postResult<ConversationResponse>(
    'conversation/getConversation',
    data,
    options,
  );
}

export function queryTurnsOfConversation(
  data: QueryTurnsRequest,
  options?: AiRequestOptions,
) {
  return postPage<ConversationTurnResponse>(
    'conversation/queryTurnsOfConversation',
    data,
    options,
  );
}


export function createDefaultConversation(data: CreateDefaultConversationRequest, key: string, options?: AiRequestOptions) {
  return postResult<ConversationResponse>('conversation/createDefaultConversation', data, options, requireIdempotencyKey(key));
}

export function getConversationMetadata(data: GetConversationRequest, options?: AiRequestOptions) {
  return postResult<ConversationListItem>('conversation/getConversationMetadata', data, options).then(directoryData(conversationItemSchema.refine(value => value.conversationId === data.conversationId)));
}

export function queryConversationWindow(data: {
  scope: AiScope;
  normalSize: number;
  anchorConversationId?: string
}, options?: AiRequestOptions) {
  return postResult<ConversationWindow>('conversation/queryConversationWindow', data, options).then(directoryData(conversationWindowSchema));
}

export function listConversationsCursor(data: {
  scope: AiScope;
  pinned: boolean;
  size: number;
  cursor?: string;
  includeTotal?: boolean
}, options?: AiRequestOptions) {
  return postResult<ConversationCursorPage>('conversation/listConversationsCursor', data, options).then(directoryData(conversationPageSchema.refine(value => value.records.length <= data.size && value.records.every(item => item.pinned === data.pinned))));
}

export function changeConversationMetadata(request: ConversationMetadataRequest, key: string, options?: AiRequestOptions) {
  const {kind, ...data} = request;
  return postResult<ConversationMetadataReceipt>(
    kind === 'rename' ? 'conversation/renameConversation' : 'conversation/setConversationPinned', data, options, requireIdempotencyKey(key)).then(directoryData(conversationReceiptSchema));
}

export function getMetadataCommandReceipt(data: { scope: AiScope; commandId: string }, options?: AiRequestOptions) {
  return postResult<ConversationCommandResult>('conversation/getMetadataCommandReceipt', data, options).then(directoryData(conversationCommandSchema));
}

/** 缺字段或未知 kind 必须失败，不能把不完整响应当成空闲。 */
const executionStateSchema: z.ZodType<ConversationExecutionState> = z.object({
  conversationId: z.string().trim().min(1).max(256),
  version: z.number().int().nonnegative().max(Number.MAX_SAFE_INTEGER),
  activeExecution: z.object({
    kind: z.enum(['INVOCATION', 'RUN']),
    executionId: z.string().trim().min(1).max(256)
  }).nullable(),
  observedAt: z.iso.datetime({offset: true}),
  activeMediaInvocationId: z.string().trim().min(1).max(256).nullish(),
  activeMediaStage: z.enum(['QUEUED', 'GENERATING', 'REMOTE_PENDING', 'REMOTE_RUNNING', 'SAVING', 'REMOTE_RECONCILING',
    'WAITING_DOWNLOAD_POLICY', 'RETRYING_DOWNLOAD', 'WAITING_QUERY_AUTHORIZATION', 'WAITING_QUERY_CREDENTIAL',
    'RETRYING_QUERY']).nullish(),
  mediaProgress: z.object({
    blockedOrigin: z.string().regex(/^https:\/\/[a-z0-9.-]+$/).nullish(),
    saveUntil: z.number().int().nonnegative().nullish(), acceptedAt: z.number().int().nonnegative(),
  }).nullish(),
  latestMediaInvocationId: z.string().trim().min(1).max(256).nullish(),
});

export async function getConversationExecutionState(data: GetConversationRequest, options?: AiRequestOptions) {
  const response = await postResult<ConversationExecutionState>('conversation/getConversationExecutionState', data, options);
  const parsed = executionStateSchema.safeParse(response.body.data);
  if (!parsed.success || parsed.data.conversationId !== data.conversationId)
    throw new AiApiError(response.httpStatus, response.body, 'Invalid conversation execution state');
  return {...response, body: {...response.body, data: parsed.data}};
}
