import {request} from '@umijs/max';
import {beforeEach, describe, expect, it, vi} from 'vitest';
import {postResult} from './request';
import {type ArticleAiSubmit, readArticleSource, submitArticleAi} from '@/services/arte-article/ai';
import {
  AiApiError,
  cancelInvocation,
  changeConversationMetadata,
  confirmReconciliation,
  createConversation,
  createDefaultConversation,
  discoverChatOptions,
  getBudget,
  getConversation,
  getInvocationResult,
  getInvocationStatus,
  getMetadataCommandReceipt,
  invocationEvent,
  listConversations,
  listConversationsCursor,
  pendingReconciliations,
  queryConversationWindow,
  queryTurnsOfConversation,
  regenerateChat,
  turnsForChat,
} from './index';
import type {SubmitChatRequest} from './types';

vi.mock('@umijs/max', () => ({request: vi.fn()}));

// Umi 的最后一个重载只接收 URL；显式声明测试使用的双参数调用。
const requestMock = vi.mocked(
  request as (
    url: string,
    options: {
      signal?: AbortSignal;
      validateStatus?: (status: number) => boolean;
    },
  ) => Promise<unknown>,
);

const scope = {tenantId: 'tenant-1', workspaceId: 'workspace-1'};
const conversationQuery = {scope, conversationId: 'conversation-1'};
const invocationQuery = {scope, invocationId: 'invocation-1'};
const replayQuery = {...invocationQuery, afterSequence: 7, limit: 100};
const budgetQuery = {scope, budgetRef: 'budget-1'};
const submit: SubmitChatRequest = {
  ...conversationQuery,
  expectedVersion: 3,
  text: '你好',
  capability: {type: 'capability', id: 'text-generation', version: 'v1'},
  binding: {type: 'binding', id: 'default-binding', version: 'v1'},
  budgetRef: 'budget-1',
  maxInputTokens: 4096,
  generationOptions: {
    maxOutputTokens: 512,
    temperature: null,
    topP: null,
    stopSequences: [],
  },
  timeoutSeconds: 60,
};
const metadata = {success: true, code: '000000', desc: '成功'};
const conversation = {
  conversationId: 'conversation-1',
  title: '测试会话',
  version: 3,
  chatProfile: null,
  resources: [],
  state: 'ACTIVE',
  createdAt: '2026-10-07T08:00:00Z',
  updatedAt: '2026-10-07T08:00:00Z',
};
const accepted = {
  invocationId: 'invocation-1',
  conversationId: 'conversation-1',
  kind: 'INVOCATION',
  acceptedAt: '2026-10-07T08:00:00Z',
};
const page = {
  ...metadata,
  records: [conversation],
  current: 2,
  size: 20,
  total: 21,
  pages: 2,
};

beforeEach(() => {
  vi.mocked(request).mockReset();
  vi.mocked(request).mockResolvedValue({
    status: 200,
    data: {...metadata, data: conversation},
  });
});

describe('新 AI 接口封装', () => {
  it.each([
    [200, 'ARTE Authentication failed\n', 401],
    [401, {success: false, code: 'PLATFORM_UNAUTHENTICATED', desc: '未认证'}, 401],
    [200, 'ARTE Access denied\n', 403],
    [403, {success: false, code: 'PLATFORM_ACCESS_DENIED', desc: '权限不足'}, 403],
  ])('安全入口 HTTP %s 返回明确认证错误，保留原响应', async (status, body, expectedStatus) => {
    requestMock.mockResolvedValueOnce({status, data: body});
    const failure = await postResult('canvases/ai/receipt', {}, undefined, undefined, '/arte/article').catch(error => error);
    expect(failure).toBeInstanceOf(AiApiError);
    expect(failure.httpStatus).toBe(expectedStatus);
    expect(failure.body).toEqual(body);
    expect(failure.message).not.toContain('Invalid AI API response envelope');
    if (typeof body === 'string' && expectedStatus === 401) expect(failure.message).toContain('请重新登录');
  });

  it('集合问答保留固定成员版本和原操作键', async () => {
    const article = {
      target: {scope, articleId: 'article-1'},
      selection: {material: 'NONE' as const, base: {articleVersion: 5, revisionNo: 3}},
      collection: {collectionId: 'collection-1', membershipVersion: 7},
    };
    requestMock.mockResolvedValue({status: 202, data: {...metadata, data: accepted}});
    await turnsForChat({...submit, article}, 'collection-send');
    expect(requestMock).toHaveBeenLastCalledWith('/arte/article/ai/submit', expect.objectContaining({
      data: expect.objectContaining({
        ...article,
        selection: {...article.selection, before: false, after: false},
      }),
      headers: expect.objectContaining({'Idempotency-Key': 'collection-send'}),
    }));
  });

  it('整篇标题建议允许留空补充要求并显式提交选区前后文开关', async () => {
    const input: ArticleAiSubmit = {
      target: {scope, articleId: 'article-1'},
      task: 'TITLE',
      text: '',
      selection: {material: 'FULL', base: {articleVersion: 6, revisionNo: 6}},
      capability: submit.capability,
      binding: submit.binding,
      budgetRef: submit.budgetRef,
      maxInputTokens: submit.maxInputTokens,
      generation: submit.generationOptions,
      timeoutSeconds: submit.timeoutSeconds,
    };
    await submitArticleAi(input, 'article-title');
    expect(requestMock).toHaveBeenCalledExactlyOnceWith('/arte/article/ai/submit', expect.objectContaining({
      data: {...input, selection: {...input.selection, before: false, after: false}},
      headers: expect.objectContaining({'Idempotency-Key': 'article-title'}),
    }));
  });

  it('按当前空间和固定来源读取原文', async () => {
    const reference = {
      resourceType: 'article', resourceId: 'article-2', version: '3', draftId: null,
      rangeRef: '@collection:collection-1:7', contentDigest: 'f'.repeat(64)
    };
    const signal = new AbortController().signal;
    await readArticleSource(scope, reference, {signal});
    expect(requestMock).toHaveBeenLastCalledWith('/arte/article/knowledge/source',
      expect.objectContaining({data: {scope, reference}, signal}));
  });
  it('停止请求携带幂等键和取消信号，保留受理回执', async () => {
    const receipt = {
      commandId: 'command',
      executionId: 'invocation',
      command: 'CANCEL',
      outcome: 'ACCEPTED',
      receivedAt: conversation.createdAt
    };
    vi.mocked(request).mockResolvedValue({status: 202, data: {...metadata, data: receipt}});
    const controller = new AbortController();
    expect(await cancelInvocation({
      scope,
      invocationId: 'invocation'
    }, 'cancel-key', {signal: controller.signal})).toEqual({httpStatus: 202, body: {...metadata, data: receipt}});
    expect(request).toHaveBeenCalledWith('/arte/ai-new/invocation/cancelInvocation', expect.objectContaining({
      method: 'POST', data: {scope, invocationId: 'invocation'}, signal: controller.signal,
      headers: {'Content-Type': 'application/json', 'Idempotency-Key': 'cancel-key'},
    }));
  });
  const createData = {scope, title: '测试会话'};
  const listData = {scope, page: {current: 2, size: 20}};
  const turnsData = {
    ...conversationQuery,
    expectedVersion: 3,
    page: {current: 1, size: 20},
  };
  const cases = [
    {
      path: 'configuration/discoverChatOptions',
      data: {scope},
      call: () => discoverChatOptions({scope}),
    },
    {
      path: 'conversation/createConversation',
      data: createData,
      key: 'create-key',
      call: () => createConversation(createData, 'create-key'),
    },
    {
      path: 'conversation/listConversations',
      data: listData,
      call: () => listConversations(listData),
      paged: true,
    },
    {
      path: 'conversation/getConversation',
      data: conversationQuery,
      call: () => getConversation(conversationQuery),
    },
    {
      path: 'conversation/queryTurnsOfConversation',
      data: turnsData,
      call: () => queryTurnsOfConversation(turnsData),
      paged: true,
    },
    {
      path: 'chat/turnsForChat',
      data: submit,
      key: 'submit-key',
      call: () => turnsForChat(submit, 'submit-key'),
    },
    {
      path: 'invocation/getInvocationStatus',
      data: invocationQuery,
      call: () => getInvocationStatus(invocationQuery),
    },
    {
      path: 'invocation/getInvocationResult',
      data: invocationQuery,
      call: () => getInvocationResult(invocationQuery),
    },
    {
      path: 'invocation/invocationEvent',
      data: replayQuery,
      call: () => invocationEvent(replayQuery),
    },
    {
      path: 'budget/getBudget',
      data: budgetQuery,
      call: () => getBudget(budgetQuery),
    },
  ];

  it.each(cases)(
    'POST $path，保留原始参数及按需幂等键',
    async ({path, data, key, call, paged}) => {
      if (paged)
        vi.mocked(request).mockResolvedValue({status: 200, data: page});
      if (path === 'budget/getBudget') vi.mocked(request).mockResolvedValue({
        status: 200,
        data: {
          ...metadata,
          data: {
            accountRef: {
              tenantId: budgetQuery.scope.tenantId,
              type: 'budget-account',
              resourceId: budgetQuery.budgetRef
            }, reconciliationHandling: {status: 'UNASSIGNED', responsible: null}
          }
        }
      });
      if (path === 'invocation/getInvocationStatus') vi.mocked(request).mockResolvedValue({
        status: 200,
        data: {...metadata, data: {...invocationQuery, blocksConversation: true}}
      });
      await call();
      expect(request).toHaveBeenCalledExactlyOnceWith(
        `/arte/ai-new/${path}`,
        expect.objectContaining({
          method: 'POST',
          data,
          getResponse: true,
          skipErrorHandler: true,
          headers: {
            'Content-Type': 'application/json',
            ...(key ? {'Idempotency-Key': key} : {}),
          },
        }),
      );
      // 409/410 等响应交由封装解析，而不是丢失业务响应体。
      expect(requestMock.mock.calls[0][1]?.validateStatus?.(409)).toBe(true);
    },
  );

  it('创建返回会话以及 HTTP/业务元数据', async () => {
    const body = {...metadata, data: conversation};
    expect(await createConversation(createData, 'create-key')).toEqual({
      httpStatus: 200,
      body,
    });
  });

  it('HTTP 202 只保留受理回执，不补造轮次或会话版本', async () => {
    const body = {...metadata, data: accepted};
    vi.mocked(request).mockResolvedValue({status: 202, data: body});
    expect(await turnsForChat(submit, 'same-key')).toEqual({
      httpStatus: 202,
      body,
    });
    expect(request).toHaveBeenCalledTimes(1);
  });

  it('分页保留顶层 records、页码、总数及空页', async () => {
    vi.mocked(request).mockResolvedValueOnce({status: 200, data: page});
    expect(await listConversations(listData)).toEqual({
      httpStatus: 200,
      body: page,
    });
    const emptyPage = {...page, records: [], total: 0};
    vi.mocked(request).mockResolvedValueOnce({status: 200, data: emptyPage});
    expect((await listConversations(listData)).body.records).toEqual([]);
  });

  it('生成结果保留空白、部分输出与未知 Token 用量', async () => {
    const result = {
      invocationId: 'invocation-1',
      kind: 'GENERATION',
      result: {
        value: {
          resultId: 'result-1',
          model: {
            providerId: 'provider-1',
            modelId: 'model-1',
            revision: null,
          },
          outputs: [
            {
              messageId: 'message-1',
              role: 'ASSISTANT',
              content: [{text: '  第一行\n第二行  '}],
              toolCalls: [],
              toolCallId: null,
            },
          ],
          complete: false,
          finishReason: 'LENGTH',
          structuredOutput: null,
          usage: {
            basis: 'UNKNOWN',
            inputTokens: null,
            outputTokens: null,
            totalTokens: null,
          },
          sources: [],
        },
      },
    };
    vi.mocked(request).mockResolvedValue({
      status: 200,
      data: {...metadata, data: result},
    });
    expect((await getInvocationResult(invocationQuery)).body.data).toEqual(
      result,
    );
  });

  it('事件空页保留原游标，状态 UNKNOWN 保持未知', async () => {
    const events = {
      invocationId: 'invocation-1',
      events: [],
      nextCursor: {executionId: 'invocation-1', afterSequence: 7},
      retainedAfterSequence: 0,
    };
    vi.mocked(request).mockResolvedValueOnce({
      status: 200,
      data: {...metadata, data: events},
    });
    expect((await invocationEvent(replayQuery)).body.data).toEqual(events);
    const status = {
      invocationId: 'invocation-1',
      state: 'UNKNOWN',
      blocksConversation: false,
      resultAvailable: false,
      partial: null,
    };
    vi.mocked(request).mockResolvedValueOnce({
      status: 200,
      data: {...metadata, data: status},
    });
    expect((await getInvocationStatus(invocationQuery)).body.data.state).toBe(
      'UNKNOWN',
    );
  });

  it('预算金额保持十进制字符串，包括负余额', async () => {
    const budget = {
      budgetRef: 'budget-1',
      accountRef: {tenantId: budgetQuery.scope.tenantId, type: 'budget-account', resourceId: 'budget-1'},
      reconciliationHandling: {status: 'UNASSIGNED', responsible: null},
      currency: 'USD',
      limit: '9999999999999999.123456789',
      held: '1.00',
      charged: '9999999999999999.123456789',
      available: '-1.00',
      rateVersion: {type: 'rate', id: 'default', version: 'v1'},
      version: 2,
    };
    vi.mocked(request).mockResolvedValue({
      status: 200,
      data: {...metadata, data: budget},
    });
    expect((await getBudget(budgetQuery)).body.data).toEqual(budget);
  });

  it('网络取消原样抛出且不重试，共享读取使用独立传输 signal', async () => {
    const controller = new AbortController();
    const cancelled = new Error('canceled');
    cancelled.name = 'CanceledError';
    vi.mocked(request).mockRejectedValue(cancelled);
    await expect(
      getInvocationStatus(invocationQuery, {signal: controller.signal}),
    ).rejects.toBe(cancelled);
    expect(request).toHaveBeenCalledTimes(1);
    expect(requestMock.mock.calls[0][1]?.signal).toBeInstanceOf(AbortSignal);
    expect(requestMock.mock.calls[0][1]?.signal).not.toBe(controller.signal);
  });
});

describe('失败处理', () => {
  it.each([
    [200, '205024'],
    [400, '205025'],
    [401, '000001'],
    [403, '000001'],
    [404, '205029'],
    [409, '205030'],
    [409, '205041'],
    [410, '205037'],
    [500, '000001'],
  ])('保留 HTTP %s 及业务 code=%s', async (httpStatus, code) => {
    const body = {success: false, code, desc: '后端错误说明', data: null};
    vi.mocked(request).mockResolvedValue({status: httpStatus, data: body});
    const error = await getInvocationResult(invocationQuery).catch(
      (value: unknown) => value,
    );
    expect(error).toBeInstanceOf(AiApiError);
    expect(error).toMatchObject({
      httpStatus,
      code,
      desc: body.desc,
      body,
      message: body.desc,
    });
    expect(request).toHaveBeenCalledTimes(1);
  });

  it('HTTP 错误没有标准 JSON 时也保留状态及原始响应', async () => {
    vi.mocked(request).mockResolvedValue({
      status: 502,
      data: '<html>Bad Gateway</html>',
    });
    await expect(getBudget(budgetQuery)).rejects.toMatchObject({
      httpStatus: 502,
      code: undefined,
      body: '<html>Bad Gateway</html>',
    });
  });

  it.each([undefined, {}, '<html>login</html>', {...metadata, data: null}])(
    '拒绝缺失/不合法成功响应 %#',
    async (body) => {
      vi.mocked(request).mockResolvedValue({status: 200, data: body});
      await expect(getConversation(conversationQuery)).rejects.toBeInstanceOf(
        AiApiError,
      );
    },
  );

  it('分页不误读 data 中的 records，也不默认制造空页', async () => {
    vi.mocked(request).mockResolvedValue({
      status: 200,
      data: {...metadata, data: {records: []}},
    });
    await expect(listConversations({scope})).rejects.toMatchObject({
      message: 'Invalid AI API page response',
    });
  });

  it('网络异常原样抛出，不伪造 HTTP 或业务错误码', async () => {
    const networkError = new Error('Network Error');
    vi.mocked(request).mockRejectedValue(networkError);
    await expect(turnsForChat(submit, 'submit-key')).rejects.toBe(networkError);
    expect(request).toHaveBeenCalledTimes(1);
  });

  it.each(['', ' ', 'a'.repeat(257), 'key\r\nX-Test: bad'])(
    '非法幂等键不发请求 %#',
    (key) => {
      expect(() => createConversation({scope, title: '测试'}, key)).toThrow(
        TypeError,
      );
      expect(() => turnsForChat(submit, key)).toThrow(TypeError);
      expect(() => cancelInvocation({scope, invocationId: "id"}, key)).toThrow(TypeError);
      expect(request).not.toHaveBeenCalled();
    },
  );
});


describe('重新生成和费用核对请求契约', () => {
  it('重新生成携带新操作键和固定来源，不转发角色或历史', async () => {
    requestMock.mockResolvedValue({
      status: 202,
      data: {...metadata, data: {executionId: 'new-invocation', kind: 'INVOCATION', acceptedAt: accepted.acceptedAt}}
    });
    const data = {scope, originalInvocationId: 'invocation-1', expectedConversationVersion: 3, timeoutSeconds: 60};
    await regenerateChat(data, 'regen-key');
    expect(requestMock).toHaveBeenCalledWith('/arte/ai-new/chat/regenerate', expect.objectContaining({
      data,
      headers: expect.objectContaining({'Idempotency-Key': 'regen-key'})
    }));
  });
  it('核对金额保持十进制字符串，要求幂等键且列表读取不需要键', async () => {
    requestMock.mockResolvedValue({status: 200, data: {...metadata, data: {}}});
    const data = {
      scope, budgetRef: 'budget-1', invocationId: 'invocation-1', invocationVersion: 4,
      reservationId: 'reservation-1', reservationVersion: 1, actualCharge: '0.123456789012345678', currency: 'CNY',
      evidenceRef: 'bill', note: 'verified', executionEnded: true
    };
    await confirmReconciliation(data, 'bill-key');
    expect(requestMock).toHaveBeenLastCalledWith('/arte/ai-new/budget/confirmReconciliation', expect.objectContaining({
      data,
      headers: expect.objectContaining({'Idempotency-Key': 'bill-key'})
    }));
    await pendingReconciliations({...budgetQuery, current: 1, size: 10});
    expect(requestMock).toHaveBeenLastCalledWith('/arte/ai-new/budget/pendingReconciliations', expect.objectContaining({
      data: {
        ...budgetQuery,
        current: 1,
        size: 10
      }
    }));
    expect(() => confirmReconciliation(data, '')).toThrow();
  });
});


describe('会话目录游标与元数据契约', () => {
  const item = {
    conversationId: 'conversation-1', title: '名称', metadataVersion: 2, pinned: false,
    titleManuallyEdited: true, autoTitleResolved: true, previewText: '摘要', userMessageCount: 3,
    lastMessageGeneratedAt: '2026-10-15T01:00:00Z', sortActivityAt: '2026-10-15T01:00:00Z',
    createdAt: '2026-10-15T00:00:00Z', statisticsReady: true
  };
  const page = {records: [item], nextCursor: 'opaque-cursor', hasMore: true, total: null};
  it('uses ResultContext cursor/window reads with the original opaque cursor and abort signal', async () => {
    vi.mocked(request).mockResolvedValueOnce({status: 200, data: {...metadata, data: page}});
    const signal = new AbortController().signal;
    expect((await listConversationsCursor({
      scope,
      pinned: false,
      size: 20,
      cursor: 'original-cursor'
    }, {signal})).body.data).toEqual(page);
    expect(request).toHaveBeenLastCalledWith('/arte/ai-new/conversation/listConversationsCursor', expect.objectContaining({
      data: {scope, pinned: false, size: 20, cursor: 'original-cursor'}, signal: expect.any(AbortSignal),
    }));
    const window = {
      pinned: {...page, records: [], nextCursor: null, hasMore: false}, normal: page,
      anchorConversationId: 'conversation-1', anchorFallback: false
    };
    vi.mocked(request).mockResolvedValueOnce({status: 200, data: {...metadata, data: window}});
    expect((await queryConversationWindow({
      scope,
      normalSize: 93,
      anchorConversationId: 'conversation-1'
    })).body.data).toEqual(window);
  });
  it('sends explicit pin/name targets with a stable key and excludes the local command discriminator', async () => {
    const saved = {
      conversationId: 'conversation-1',
      commandId: 'same-key',
      conversation: item,
      pinnedCount: 0,
      changed: true
    };
    vi.mocked(request).mockResolvedValueOnce({status: 200, data: {...metadata, data: saved}});
    await changeConversationMetadata({
      scope,
      kind: 'rename',
      conversationId: 'conversation-1',
      expectedMetadataVersion: 1,
      title: '名称'
    }, 'same-key');
    expect(request).toHaveBeenLastCalledWith('/arte/ai-new/conversation/renameConversation', expect.objectContaining({
      data: {scope, conversationId: 'conversation-1', expectedMetadataVersion: 1, title: '名称'},
      headers: expect.objectContaining({'Idempotency-Key': 'same-key'}),
    }));
    const rejected = {commandId: 'same-key', outcome: 'VERSION_CONFLICT', receipt: null};
    vi.mocked(request).mockResolvedValueOnce({status: 200, data: {...metadata, data: rejected}});
    expect((await getMetadataCommandReceipt({scope, commandId: 'same-key'})).body.data).toEqual(rejected);
  });
  it('rejects malformed metadata/end-of-page responses instead of displaying fake completion or success', async () => {
    vi.mocked(request).mockResolvedValueOnce({status: 200, data: {...metadata, data: {...page, nextCursor: null}}});
    await expect(listConversationsCursor({scope, pinned: false, size: 20})).rejects.toBeInstanceOf(AiApiError);
    vi.mocked(request).mockResolvedValueOnce({
      status: 200,
      data: {...metadata, data: {commandId: 'key', outcome: 'APPLIED', receipt: null}}
    });
    await expect(getMetadataCommandReceipt({scope, commandId: 'key'})).rejects.toBeInstanceOf(AiApiError);
  });
  it('creates default date names with only scope while keeping the caller original key', async () => {
    await createDefaultConversation({scope}, 'date-key');
    expect(request).toHaveBeenLastCalledWith('/arte/ai-new/conversation/createDefaultConversation', expect.objectContaining({
      data: {scope}, headers: expect.objectContaining({'Idempotency-Key': 'date-key'}),
    }));
  });
});

describe('文章会话的发送与恢复', () => {
  it('保留固定章节、兼容预算、会话版本和原操作键', async () => {
    const article = {
      target: {scope, articleId: 'article-1'},
      selection: {material: 'CHAPTER' as const, headingId: 'heading-1', base: {articleVersion: 5, revisionNo: 3}},
    };
    requestMock.mockResolvedValueOnce({
      status: 202, data: {...metadata, data: {...accepted, key: 'article-send', selection: article.selection}},
    });
    expect((await turnsForChat({...submit, article}, 'article-send')).body.data).toEqual(accepted);
    expect(requestMock).toHaveBeenLastCalledWith('/arte/article/ai/submit', expect.objectContaining({
      data: expect.objectContaining({
        ...article,
        selection: {...article.selection, before: false, after: false},
        expectedVersion: 3,
        conversationId: 'conversation-1',
        generation: submit.generationOptions,
        budgetRef: submit.budgetRef,
      }),
      headers: expect.objectContaining({'Idempotency-Key': 'article-send'}),
    }));
  });

  it('拒绝还原到不同空间的文章发送', async () => {
    await expect(turnsForChat({
      ...submit, article: {
        target: {scope: {...scope, workspaceId: 'elsewhere'}, articleId: 'article-1'},
        selection: {material: 'NONE'},
      }
    }, 'article-send')).rejects.toMatchObject({code: 'ARTICLE_SCOPE_MISMATCH'});
    expect(requestMock).not.toHaveBeenCalled();
  });
});
