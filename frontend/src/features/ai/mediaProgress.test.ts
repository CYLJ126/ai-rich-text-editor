import {expect, it} from 'vitest';
import {mediaFailureText, mediaProgressText} from './mediaProgress';

const state = {
  conversationId: 'chat', version: 1, activeExecution: null, observedAt: '2026-01-01T00:00:30Z',
  mediaProgress: {acceptedAt: Date.parse('2026-01-01T00:00:00Z'), blockedOrigin: 'https://example.org', saveUntil: Date.parse('2026-01-01T00:30:00Z')},
};

it('explains queue time, policy review and download retries separately', () => {
  expect(mediaProgressText({...state, activeMediaStage: 'QUEUED'})).toContain('30 秒');
  const waiting = mediaProgressText({...state, activeMediaStage: 'WAITING_DOWNLOAD_POLICY'});
  expect(waiting).toContain('https://example.org');
  expect(waiting).toContain('保存截止时间');
  expect(waiting).toContain('无需重新生成');
  expect(mediaProgressText({...state, activeMediaStage: 'RETRYING_DOWNLOAD'})).toContain('重试下载');
  expect(mediaProgressText({...state, activeMediaStage: 'RETRYING_QUERY'})).toContain('重试查询');
});

it.each(['SAVING', 'WAITING_DOWNLOAD_POLICY', 'RETRYING_DOWNLOAD', 'WAITING_QUERY_AUTHORIZATION',
  'WAITING_QUERY_CREDENTIAL', 'RETRYING_QUERY'])('uses the server deadline for %s in both views', activeMediaStage => {
  const progress = {...state, activeMediaStage};
  const deadline = state.mediaProgress.saveUntil;
  const expired = '图片保存已超时，正在处理任务及费用';
  for (const compact of [true, false]) {
    expect(mediaProgressText({...progress, observedAt: new Date(deadline - 1).toISOString()}, compact)).not.toBe(expired);
    expect(mediaProgressText({...progress, observedAt: new Date(deadline).toISOString()}, compact)).toBe(expired);
    expect(mediaProgressText({...progress, mediaProgress: null}, compact)).not.toBe(expired);
  }
});

it('keeps non-saving stages independent of the save deadline', () => {
  expect(mediaProgressText({...state, activeMediaStage: 'REMOTE_RUNNING', observedAt: '2026-01-02T00:00:00Z'})).toBe('远端正在生图');
  expect(mediaProgressText({...state, activeMediaStage: 'WAITING_DOWNLOAD_POLICY'}, true)).toBe('图片已生成，等待平台放行下载');
});

it('distinguishes a never-sent request from a generated but unavailable image', () => {
  expect(mediaFailureText('MEDIA_AUTHORIZATION_CHANGED')).toContain('未发送');
  expect(mediaFailureText('MEDIA_QUEUE_TIMED_OUT')).toContain('未发送');
  expect(mediaFailureText('MEDIA_RESULT_UNAVAILABLE')).toContain('可能已计费');
  expect(mediaFailureText('MEDIA_DOWNLOAD_TARGET_REJECTED')).toContain('安全校验');
});
