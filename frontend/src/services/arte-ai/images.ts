import type {AiScope} from './types';
import {AiApiError, currentAiCredential, postResult, requireIdempotencyKey} from './request';

export interface ChatImageTarget {
  scope: AiScope;
  conversationId: string;
}

export interface ChatImageDraft {
  draftId: string;
  state: 'UPLOADING' | 'PROCESSING' | 'READY' | 'FAILED' | 'REMOVED' | 'EXPIRED' | 'BOUND';
  phase: 'WAITING_FOR_FILE' | 'STAGING' | 'VALIDATING' | null;
  version: number;
  expiresAt: string;
  uploadTicket?: string;
  mediaType: string;
  name: string;
  size: number;
  contentVersion?: number;
  frames?: number;
  failureCode?: string;
  canUpload: boolean;
}

export async function registerChatImage(target: ChatImageTarget, file: {name: string; size: number; mediaType: string},
                                        key: string, signal: AbortSignal) {
  const {body} = await postResult<ChatImageDraft>('images/uploads', {...target, ...file}, {signal}, requireIdempotencyKey(key));
  return body.data;
}

export async function readChatImage(target: ChatImageTarget, draftId: string, signal: AbortSignal) {
  const {body} = await postResult<ChatImageDraft>('images/uploads/status', {...target, draftId}, {signal});
  return body.data;
}

export async function removeChatImage(target: ChatImageTarget, draft: Pick<ChatImageDraft, 'draftId' | 'version'>,
                                      key: string, signal: AbortSignal) {
  const {body} = await postResult<ChatImageDraft>(`images/uploads/${encodeURIComponent(draft.draftId)}/remove`,
    {...target, expectedVersion: draft.version}, {signal}, requireIdempotencyKey(key));
  return body.data;
}

async function imageRequest(target: ChatImageTarget, path: string, init: RequestInit, version?: number) {
  const token = currentAiCredential();
  const query = new URLSearchParams({...target.scope, conversationId: target.conversationId});
  if (version !== undefined) {
    query.set('version', String(version));
  }
  const headers = new Headers(init.headers);
  if (token) {
    headers.set('Authorization', `Bearer ${token}`);
  }
  const response = await fetch(`/arte/ai/images/${path}?${query}`, {...init, headers, cache: 'no-store'});
  if (token !== currentAiCredential()) {
    throw new DOMException('Account changed', 'AbortError');
  }
  if (!response.ok) {
    throw new AiApiError(response.status, await response.json().catch(() => null));
  }
  return response;
}

export async function uploadChatImage(target: ChatImageTarget, draftId: string, ticket: string,
                                      file: File, key: string, signal: AbortSignal): Promise<ChatImageDraft> {
  const form = new FormData();
  form.append('file', file);
  const response = await imageRequest(target, `uploads/${encodeURIComponent(draftId)}/content`, {
    method: 'POST', body: form, signal,
    headers: {'Idempotency-Key': requireIdempotencyKey(key), 'Upload-Ticket': ticket},
  });
  const body = await response.json();
  if (body?.success !== true || body.data?.draftId !== draftId) {
    throw new AiApiError(response.status, body);
  }
  return body.data;
}

export async function previewChatImage(target: ChatImageTarget, draft: ChatImageDraft, signal: AbortSignal) {
  if (!draft.contentVersion) {
    throw new Error('图片尚未就绪');
  }
  return readImageContent(target, draft.draftId, draft.contentVersion, draft.mediaType, signal);
}

export async function readImageContent(target: ChatImageTarget, id: string, version: number, mediaType: string, signal: AbortSignal) {
  const response = await imageRequest(target, `${encodeURIComponent(id)}/content`, {signal}, version);
  if (response.headers.get('Content-Type') !== mediaType) {
    throw new Error('图片预览格式不一致');
  }
  return response.blob();
}
