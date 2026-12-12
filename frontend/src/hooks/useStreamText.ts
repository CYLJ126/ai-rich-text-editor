import {useLayoutEffect, useRef, useState} from 'react';

export type StreamTextMode = 'streaming' | 'paused' | 'complete';

const FIRST_CHUNK = 20;
const SMALL_CHUNK = 8;
// Leave time for React to commit the last update and the browser to paint.
const WAIT_BUDGET = 88;
const FRAME_INTERVAL = 16;
const graphemes = new Intl.Segmenter(undefined, {granularity: 'grapheme'});
const words = new Intl.Segmenter(undefined, {granularity: 'word'});

function chunkEnd(text: string, start: number, size: number) {
  if (text.length - start <= size) return text.length;
  const tail = text.slice(start);
  let boundary = 0;
  for (const {index, segment} of words.segment(tail)) {
    const end = index + segment.length;
    if (end > size) break;
    boundary = end;
  }
  if (boundary >= size * 0.6) return start + boundary;
  const cluster = graphemes.segment(tail).containing(size);
  return cluster ? start + (cluster.index || cluster.segment.length) : text.length;
}

function presentableText(text: string) {
  // A delta can end between the two UTF-16 code units of a character.
  const last = text.charCodeAt(text.length - 1);
  return last >= 0xd800 && last <= 0xdbff ? text.slice(0, -1) : text;
}

/** Paces cumulative text independently of its source and renderer. */
export function useStreamText(text: string, mode: StreamTextMode, previousText?: string) {
  const [visible, setVisible] = useState(() => {
    if (mode === 'complete') return text;
    if (previousText && text.startsWith(previousText)) return previousText;
    if (mode === 'paused') return '';
    const usable = presentableText(text);
    return usable.slice(0, chunkEnd(usable, 0, FIRST_CHUNK));
  });
  const queue = useRef<{
    source: string;
    visible: string;
    pending: { end: number; since: number }[];
    frame: number | null;
    mode: StreamTextMode;
  }>({source: visible, visible, pending: [], frame: null, mode});
  const state = queue.current;

  function cancelFrame() {
    if (state.frame !== null) cancelAnimationFrame(state.frame);
    state.frame = null;
  }

  function release(end: number) {
    if (end <= state.visible.length) return;
    const cluster = graphemes.segment(state.source).containing(end);
    if (cluster && cluster.index < end) end = cluster.index + cluster.segment.length;
    state.visible = state.source.slice(0, end);
    const remaining = state.pending.findIndex(packet => packet.end > end);
    if (remaining !== 0) state.pending.splice(0, remaining < 0 ? state.pending.length : remaining);
    setVisible(state.visible);
  }

  function advance(now: number) {
    state.frame = null;
    const first = state.pending[0];
    if (!first || state.mode !== 'streaming') return;
    const start = state.visible.length;
    const backlog = state.source.length - start;
    const framesLeft = Math.max(1, Math.ceil((WAIT_BUDGET - (now - first.since)) / FRAME_INTERVAL));
    const size = Math.max(SMALL_CHUNK, Math.ceil(backlog / framesLeft));
    let end = chunkEnd(state.source, start, size);
    // Start draining before the deadline. Any due text then leaves on this frame.
    for (const packet of state.pending) {
      if (now - packet.since < WAIT_BUDGET - FRAME_INTERVAL) break;
      end = Math.max(end, packet.end);
    }
    if (document.hidden) end = state.source.length;
    release(end);
    if (state.pending.length) state.frame = requestAnimationFrame(advance);
  }

  useLayoutEffect(() => {
    if (mode !== 'streaming') return;
    const catchUp = () => {
      if (state.mode !== 'streaming' || !state.pending.length) return;
      cancelFrame();
      release(state.source.length);
    };
    document.addEventListener('visibilitychange', catchUp);
    return () => {
      document.removeEventListener('visibilitychange', catchUp);
      cancelFrame();
    };
  }, [mode, state]);

  useLayoutEffect(() => {
    state.mode = mode;
    if (mode === 'paused') {
      cancelFrame();
      return;
    }
    if (mode === 'complete') {
      cancelFrame();
      state.pending.length = 0;
      state.source = text;
      state.visible = text;
      setVisible(text);
      return;
    }
    const now = performance.now();
    const source = presentableText(text);
    if (!source.startsWith(state.source)) {
      cancelFrame();
      state.pending.length = 0;
      state.source = '';
      state.visible = '';
      setVisible('');
    }
    if (source.length > state.source.length) {
      state.source = source;
      state.pending.push({end: source.length, since: now});
    }
    if (!state.pending.length) return;
    if (document.hidden || state.source.length - state.visible.length <= SMALL_CHUNK) {
      cancelFrame();
      release(source.length);
    } else if (!state.visible.length) {
      release(chunkEnd(source, 0, FIRST_CHUNK));
    }
    if (state.pending.length && state.frame === null) state.frame = requestAnimationFrame(advance);
  }, [text, mode, state]);

  return mode === 'complete' ? text : visible;
}
