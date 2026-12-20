import {useEffect, useState} from 'react';
import {type ChatImageTarget, readImageContent} from '@/services/arte-ai/images';

export interface ChatImageReference {
  artifactId: string;
  version: string;
  mediaType: string;
}

interface ImageContent {
  url: string;
  blob: Blob;
  width: number;
  height: number;
}

interface CacheEntry {
  controller: AbortController;
  promise: Promise<ImageContent>;
  users: number;
  url?: string;
  content?: ImageContent;
}

const MAX_CACHED_IMAGES = 24;
const MAX_CACHED_BYTES = 48 * 1024 * 1024;
const imageKey = ({artifactId, version, mediaType}: ChatImageReference) => JSON.stringify([artifactId, version, mediaType]);

export function createChatImageCache(target: ChatImageTarget) {
  const entries = new Map<string, CacheEntry>();

  function remove(key: string, entry: CacheEntry) {
    if (entries.get(key) !== entry) return;
    entries.delete(key);
    entry.controller.abort();
    if (entry.url) URL.revokeObjectURL(entry.url);
  }

  function trim() {
    let bytes = 0;
    for (const entry of entries.values()) bytes += entry.content?.blob.size ?? 0;
    for (const [key, entry] of entries) {
      if (entries.size <= MAX_CACHED_IMAGES && bytes <= MAX_CACHED_BYTES) break;
      if (entry.users || !entry.content) continue;
      bytes -= entry.content.blob.size;
      remove(key, entry);
    }
  }

  async function load(ref: ChatImageReference, entry: CacheEntry) {
    const {signal} = entry.controller;
    signal.throwIfAborted();
    const blob = await readImageContent(target, ref.artifactId, Number(ref.version), ref.mediaType, signal);
    signal.throwIfAborted();
    entry.url = URL.createObjectURL(blob);
    const image = new Image();
    image.src = entry.url;
    await image.decode?.();
    signal.throwIfAborted();
    const content = {url: entry.url, blob, width: image.naturalWidth, height: image.naturalHeight};
    entry.content = content;
    trim();
    return content;
  }

  function acquire(ref: ChatImageReference) {
    const key = imageKey(ref);
    let entry = entries.get(key);
    if (entry) {
      entries.delete(key);
    } else {
      const created: CacheEntry = {
        controller: new AbortController(),
        users: 0,
        promise: Promise.resolve().then(() => load(ref, created)).catch(error => {
          remove(key, created);
          throw error;
        }),
      };
      entry = created;
    }
    entries.set(key, entry);
    entry.users++;
    const retained = entry;
    return {
      promise: retained.promise,
      release() {
        retained.users--;
        trim();
      }
    };
  }

  return {
    acquire,
    peek: (ref: ChatImageReference) => entries.get(imageKey(ref))?.content,
    prefetch(ref: ChatImageReference) {
      const entry = acquire(ref);
      void entry.promise.then(entry.release, entry.release);
    },
    clear() {
      for (const [key, entry] of entries) remove(key, entry);
    },
  };
}

export type ChatImageCache = ReturnType<typeof createChatImageCache>;

export function useChatImageContent(cache: ChatImageCache, image?: ChatImageReference) {
  const [attempt, setAttempt] = useState(0);
  const [result, setResult] = useState<{cache: ChatImageCache; key: string; attempt: number; failed?: boolean}>();
  const artifactId = image?.artifactId;
  const version = image?.version;
  const mediaType = image?.mediaType;
  const key = image && imageKey(image);

  useEffect(() => {
    if (artifactId === undefined || version === undefined || mediaType === undefined || key === undefined) return;
    let active = true;
    const entry = cache.acquire({artifactId, version, mediaType});
    void entry.promise.then(() => {
      if (active) setResult({cache, key, attempt});
    }, () => {
      if (active) setResult({cache, key, attempt, failed: true});
    });
    return () => {
      active = false;
      entry.release();
    };
  }, [cache, artifactId, version, mediaType, key, attempt]);

  const current = result?.cache === cache && result.key === key && result.attempt === attempt ? result : undefined;
  return {
    content: image && cache.peek(image),
    failed: current?.failed === true,
    retry: () => setAttempt(value => value + 1),
  };
}
