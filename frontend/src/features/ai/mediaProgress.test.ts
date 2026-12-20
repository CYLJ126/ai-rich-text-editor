import {expect, it} from 'vitest';
import {mediaFailureText, mediaProgressText} from './mediaProgress';

const state = {
  conversationId: 'chat', version: 1, activeExecution: null, observedAt: '2026-01-01T00:00:30Z',
  mediaProgress: {acceptedAt: Date.parse('2026-01-01T00:00:00Z'), blockedOrigin: 'https://example.org', saveUntil: 1800000},
};

it('explains queue time, policy review and download retries separately', () => {
  expect(mediaProgressText({...state, activeMediaStage: 'QUEUED'})).toContain('30 秒');
  const waiting = mediaProgressText({...state, activeMediaStage: 'WAITING_DOWNLOAD_POLICY'});
  expect(waiting).toContain('https://example.org');
  expect(waiting).toContain('保存截止时间');
  expect(waiting).toContain('无需重新生成');
  expect(mediaProgressText({...state, activeMediaStage: 'RETRYING_DOWNLOAD'})).toContain('重试下载');
});

it('distinguishes a never-sent request from a generated but unavailable image', () => {
  expect(mediaFailureText('MEDIA_QUEUE_TIMED_OUT')).toContain('未发送');
  expect(mediaFailureText('MEDIA_RESULT_UNAVAILABLE')).toContain('可能已计费');
  expect(mediaFailureText('MEDIA_DOWNLOAD_TARGET_REJECTED')).toContain('安全校验');
});
