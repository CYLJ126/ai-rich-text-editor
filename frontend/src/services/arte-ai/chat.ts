import {submitArticleAi} from '@/services/arte-article/ai';
import {AiApiError, type AiRequestOptions, postResult, requireIdempotencyKey,} from './request';
import type {ChatAcceptedResponse, SubmitChatRequest} from './types';

/** 返回 HTTP 202 受理回执；执行状态/结果由 invocation 接口查询。 */
export function turnsForChat(
  data: SubmitChatRequest,
  idempotencyKey: string,
  options?: AiRequestOptions,
) {
  if (data.article) {
    const {article, scope, generationOptions, ...input} = data;
    if (scope.tenantId !== article.target.scope.tenantId || scope.workspaceId !== article.target.scope.workspaceId) {
      return Promise.reject(new AiApiError(409, {code: 'ARTICLE_SCOPE_MISMATCH'}, '原发送的文章和会话空间不匹配'));
    }
    return submitArticleAi({
      ...input, ...article,
      generation: generationOptions
    }, requireIdempotencyKey(idempotencyKey), options)
      .then(response => {
        const operation = response.body.data;
        if (!operation.invocationId || !operation.acceptedAt || !operation.conversationId) {
          throw new Error('文章调用受理结果待确认');
        }
        const accepted: ChatAcceptedResponse = {
          invocationId: operation.invocationId, conversationId: operation.conversationId,
          kind: 'INVOCATION', acceptedAt: operation.acceptedAt,
        };
        return {...response, body: {...response.body, data: accepted}};
      });
  }
  return postResult<ChatAcceptedResponse>(
    'chat/turnsForChat',
    data,
    options,
    requireIdempotencyKey(idempotencyKey),
  );
}

/** 独立的新调用；固定原问题、模型参数、预算和原上下文。 */
export function regenerateChat(data: import('./types').RegenerateChatRequest, idempotencyKey: string, options?: AiRequestOptions) {
  return postResult<import('./types').RegenerateAcceptedResponse>('chat/regenerate', data, options, requireIdempotencyKey(idempotencyKey));
}
