import {AiApiError, currentAiCredential} from '@/services/arte-ai/request';
import type {CommandReceipt} from '@/services/platform/workspaceTypes';
import type {ArticleScope} from './contract';
import {articlePost, type ArticleTarget} from './writing';

export type Fixed = { target: ArticleTarget; revisionNo: number; nodeId?: string };
export type Template = { id: string; source: Fixed; name: string; active: boolean; version: number };
export type ArticleLink = {
  id: string; article: Fixed; source: Fixed | null; otherTitle: string | null;
  state: 'CURRENT' | 'SOURCE_UPDATED' | 'ANCHOR_UNAVAILABLE' | 'UNAVAILABLE'
};
export type Links = { incoming: ArticleLink[]; outgoing: ArticleLink[] };
export type ReviewAction = 'COMMENT' | 'REQUEST_CHANGES' | 'APPROVE' | 'CANCEL' | 'REASSIGN';

export interface ReviewView {
  review: {
    id: string; fixed: Fixed; requester: string; reviewer: string; instruction: string;
    state: 'REQUESTED' | 'CHANGES_REQUESTED' | 'APPROVED' | 'CANCELLED'; version: number
  };
  currentRevision: boolean;
  reviewerAvailable: boolean;
  notes: Array<{ id: string; author: string; body: string; createdAt: string }>;
}

export interface MaintenanceView {
  plan: {
    owner: string; applicability: string; verifiedRevision: number | null; verifiedAt: string | null;
    dueAt: string | null; version: number
  };
  state: 'UNVERIFIED' | 'VERIFIED' | 'NEEDS_UPDATE' | 'EXPIRED';
  sourceChanged: boolean;
}

export interface NoticeView {
  id: string;
  target: ArticleTarget;
  title: string;
  kind: 'REVIEW_REQUEST' | 'REVIEW_UPDATE' | 'REVIEW_REASSIGNED' | 'MAINTENANCE_DUE' | 'SOURCE_CHANGED' | 'MENTION' | 'COMMENT_REPLY' | 'ACCESS_REQUEST';
  referenceId: string | null;
  createdAt: string;
  readAt: string | null;
}

export interface Profile {
  enabled: boolean;
  tone: string;
  language: string;
  length: string;
  terminology: string;
  preserve: string;
  muted: boolean;
}

export interface WorkspaceTerms {
  enabled: boolean;
  terminology: string;
  preserve: string;
  sensitivityNotice: string;
  requireApprovedPublicRevision: boolean;
}

export interface WritingSettings {
  personalVersion: number;
  personal: Profile;
  termsVersion: number;
  terms: WorkspaceTerms;
  canManageTerms: boolean;
}

export const governanceRead = <T>(path: string, body: object, signal?: AbortSignal) =>
  articlePost<T>(`governance/${path}`, body, signal);

/** 同一账号、动作和载荷在响应不确定时复用原键。 */
export async function governanceWrite<T>(subject: string, path: string, body: object): Promise<CommandReceipt<T>> {
  const credential = currentAiCredential();
  const bytes = new TextEncoder().encode(JSON.stringify([subject, path, body]));
  const digest = [...new Uint8Array(await crypto.subtle.digest('SHA-256', bytes))]
    .map(value => value.toString(16).padStart(2, '0')).join('');
  if (currentAiCredential() !== credential) throw new DOMException('登录账号已切换', 'AbortError');
  const storage = `arte-article:governance:v1:${digest}`;
  const key = sessionStorage.getItem(storage) ?? crypto.randomUUID();
  sessionStorage.setItem(storage, key);
  try {
    const receipt = await articlePost<CommandReceipt<T>>(`governance/${path}`, body, undefined, key);
    sessionStorage.removeItem(storage);
    return receipt;
  } catch (error) {
    if (error instanceof AiApiError && error.httpStatus >= 400 && error.httpStatus < 500 && error.httpStatus !== 408) {
      sessionStorage.removeItem(storage);
    }
    throw error;
  }
}

export const writingSettings = (scope: ArticleScope, signal?: AbortSignal) =>
  governanceRead<WritingSettings>('writing/get', scope, signal);
