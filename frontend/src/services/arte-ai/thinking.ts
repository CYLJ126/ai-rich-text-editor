import {z} from 'zod';
import {streamAiEvents} from './invocationStream';
import {postResult} from './request';
import type {InvocationQuery} from './types';

const MAX_CHARS = 262_144;
const MAX_BLOCKS = 64;
const MAX_DELTA = 256;
const id = z.string().min(1).max(256).refine(value => value.trim().length > 0);
const state = z.enum(['DISABLED', 'WAITING', 'STREAMING', 'COMPLETE', 'TRUNCATED', 'INCOMPLETE', 'UNAVAILABLE']);
const block = z.object({
  blockId: id,
  kind: z.enum(['TEXT', 'SUMMARY']),
  blockIndex: z.number().int().min(0).max(MAX_BLOCKS - 1),
  text: z.string().max(MAX_CHARS),
});
const frameState = z.object({
  invocationId: id,
  attemptId: id.nullable(),
  terminal: z.boolean(),
  state,
});
const snapshot = frameState.extend({
  snapshot: z.object({
    executionId: id,
    attemptId: id,
    blocks: z.array(block).max(MAX_BLOCKS),
  }).nullable(),
});

export type ThinkingView = z.infer<typeof frameState> & { blocks: z.infer<typeof block>[] };

export async function getInvocationThinking(request: InvocationQuery, signal: AbortSignal): Promise<ThinkingView> {
  const {body} = await postResult<unknown>('invocation/getInvocationThinking', request, {signal});
  const {snapshot: saved, ...view} = snapshot.parse(body.data);
  const blocks = saved?.blocks ?? [];
  if (view.invocationId !== request.invocationId
    || (saved && (view.invocationId !== saved.executionId || view.attemptId !== saved.attemptId))
    || new Set(blocks.map(item => item.blockId)).size !== blocks.length
    || new Set(blocks.map(item => item.blockIndex)).size !== blocks.length
    || blocks.reduce((length, item) => length + item.text.length, 0) > MAX_CHARS) {
    throw new Error('Invalid thinking snapshot');
  }
  return {...view, blocks: blocks.sort((a, b) => a.blockIndex - b.blockIndex)};
}

const delta = block.extend({
  executionId: id,
  attemptId: id,
  offset: z.number().int().min(0).max(MAX_CHARS - 1),
  text: z.string().min(1).max(MAX_DELTA),
});
const change = frameState.extend({reset: z.boolean()});

/** 服务端重置帧和 UTF-16 偏移只用于本次订阅，断线后重新授权并读取已提交快照。 */
export async function watchInvocationThinking(
  request: InvocationQuery,
  onView: (value: ThinkingView) => void,
  signal: AbortSignal,
) {
  let view: ThinkingView | undefined;
  let totalChars = 0;
  await streamAiEvents('watchInvocationThinking', request, ({type, id: eventId, payload}) => {
    if (type !== 'thinking-state' && type !== 'thinking-delta') return;
    if (eventId || view?.terminal) throw new Error('Invalid thinking stream');
    if (type === 'thinking-state') {
      const {reset, ...next} = change.parse(payload);
      if (request.invocationId !== next.invocationId || (!reset && (!view || view.attemptId !== next.attemptId))) {
        throw new Error('Invalid thinking stream identity');
      }
      if (reset) totalChars = 0;
      view = {...next, blocks: reset ? [] : view!.blocks};
    } else {
      const part = delta.parse(payload);
      if (!view || view.state === 'DISABLED' || request.invocationId !== part.executionId || view.attemptId !== part.attemptId) {
        throw new Error('Invalid thinking fragment identity');
      }
      const {blockId, kind, blockIndex, text, offset} = part;
      const existing = view.blocks.find(item => item.blockId === blockId);
      if (offset !== (existing?.text.length ?? 0) || totalChars + text.length > MAX_CHARS
        || (existing && (existing.blockIndex !== blockIndex || existing.kind !== kind))
        || (!existing && view.blocks.some(item => item.blockIndex === blockIndex))) {
        throw new Error('Invalid thinking fragment offset');
      }
      const blocks = view.blocks.filter(item => item.blockId !== blockId);
      blocks.push({blockId, kind, blockIndex, text: (existing?.text ?? '') + text});
      totalChars += text.length;
      view = {...view, blocks: blocks.sort((a, b) => a.blockIndex - b.blockIndex)};
    }
    onView(view);
  }, {signal}, 4096);
  if (!view?.terminal && view?.state !== 'DISABLED') throw new Error('Thinking stream ended before completion');
}
