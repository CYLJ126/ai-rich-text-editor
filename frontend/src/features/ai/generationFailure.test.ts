import {describe, expect, it} from 'vitest';
import type {InvocationStatusResponse, ModelResult} from '@/services/arte-ai';
import {generationFailure} from './generationFailure';

const status: InvocationStatusResponse = {
  invocationId: 'inv', kind: 'GENERATION', state: 'UNKNOWN', blocksConversation: false,
  conversation: null, version: 1, activeAttemptId: null, resultAvailable: true, partial: true,
  error: null, acceptedAt: '', updatedAt: '',
};
const result: ModelResult = {
  resultId: 'result', model: {providerId: 'p', modelId: 'm', revision: null},
  outputs: [], finishReason: 'OTHER', complete: false, structuredOutput: null,
  usage: {basis: 'UNKNOWN', inputTokens: null, outputTokens: null, totalTokens: null}, sources: []
};
const error = (code: string): NonNullable<InvocationStatusResponse['error']> => ({
  code, phase: 'OUTPUT', retryable: false, sideEffect: 'POSSIBLE', certainty: 'UNKNOWN', correlationId: 'trace',
});

describe('generationFailure', () => {
  it('distinguishes the connection response byte limit from the token limit and preserves uncertainty', () => {
    const text = generationFailure({...status, error: error('RESPONSE_LIMIT_EXCEEDED')}, result);
    expect(text).toContain('连接响应字节上限');
    expect(text).toContain('远端结果及费用仍待核对');
    expect(text).not.toContain('最大输出 Token');
  });
  it('explains a model token limit and content filtering only when supported by the finish reason', () => {
    expect(generationFailure({...status, state: 'FAILED'}, {
      ...result,
      finishReason: 'LENGTH'
    })).toContain('输出 Token 限制');
    expect(generationFailure({...status, state: 'FAILED'}, {
      ...result,
      finishReason: 'CONTENT_FILTER'
    })).toContain('内容过滤');
    expect(generationFailure({...status, state: 'FAILED'}, result)).toContain('未记录具体原因');
  });
  it('explains timeouts and interrupted streams without treating stopped or active calls as failures', () => {
    expect(generationFailure({...status, state: 'TIMED_OUT'}, result)).toContain('超时');
    expect(generationFailure({...status, error: error('PROVIDER_STREAM_INTERRUPTED')}, result)).toContain('响应流中断');
    expect(generationFailure({...status, state: 'CANCELLED'}, result)).toBeNull();
    expect(generationFailure({...status, state: 'RUNNING'}, null)).toBeNull();
  });
});
