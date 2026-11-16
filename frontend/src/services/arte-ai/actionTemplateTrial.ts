import type {ArticleAiTaskPreview} from '@/services/arte-article/ai';
import {ARTICLE_API} from '@/services/arte-article/contract';
import type {ActionOverride, ActionRevisionRef, PersonalMessageTemplate} from './actionConfiguration';
import {type AiRequestOptions, postResult, requireIdempotencyKey} from './request';
import type {AiScope, DefinitionRef} from './types';

export type TrialVariant = {definitionRef: DefinitionRef} & (
  {kind: 'SYSTEM_DEFAULT'} |
  ({kind: 'PERSONAL'} & ActionRevisionRef) |
  {kind: 'DRAFT'; overrides: Record<string, ActionOverride>; messageTemplate?: PersonalMessageTemplate}
);

export interface TrialOptions {
  variant: TrialVariant;
  compareWithDefault: boolean;
  instruction: string;
  capability: DefinitionRef<'capability'>;
  binding: DefinitionRef<'binding'>;
  budgetRef: string;
  maxInputTokens: number;
  maxOutputTokens: number;
  timeoutSeconds: number;
}

type Fee = {amount: string | number; currency: string};

export interface TrialCandidate {
  preview: ArticleAiTaskPreview['preparation'];
  variantDigest: string;
  messages: {role: 'SYSTEM' | 'USER'; text: string}[];
  variables: Record<string, unknown>;
}

export interface TrialComparison {
  candidate: TrialCandidate;
  baseline?: TrialCandidate | null;
  maximumFee: Fee;
  source: {kind: 'SAMPLE' | 'ARTICLE'; title: string; version: string; range?: string | null};
}

export interface TrialResult {
  resultAccessible: boolean;
  output: {
    status: 'PENDING' | 'VALID' | 'INVALID_OUTPUT' | 'NO_RESULT';
    value?: {text: string} | null;
    reason?: string | null;
  } | null;
  state: string;
  error?: {code: string} | null;
  maximumFee: Fee;
  actualFee?: Fee | null;
  settlementState: string;
  rawResult?: string | null;
  originalText?: string | null;
}

export const listTrialSamples = (scope: AiScope, entryId: string, request?: AiRequestOptions) =>
  postResult<{sampleId: string; title: string; version: string}[]>('action/templateSamples', {scope, entryId}, request);

export const previewTemplateTrial = (scope: AiScope, entryId: string, sampleId: string, options: TrialOptions,
                                     sourceId: string | undefined, request?: AiRequestOptions) => sourceId
  ? postResult<TrialComparison>('ai/prepareTemplateTrial', {sourceId, options}, request, undefined, ARTICLE_API)
  : postResult<TrialComparison>('action/prepareTemplateTrial', {scope, entryId, sampleId, ...options}, request);

export const submitTemplateTrial = (scope: AiScope, prepareId: string, key: string, options?: AiRequestOptions) =>
  postResult<{executionId: string}>('action/submitTemplateTrial', {scope, prepareId}, options, requireIdempotencyKey(key));

export const templateTrialReceipt = (scope: AiScope, prepareId: string, key: string, options?: AiRequestOptions) =>
  postResult<{accepted: boolean; execution?: {executionId: string}}>('action/templateTrialReceipt',
    {scope, prepareId, operationKey: key}, options);

export const templateTrialResult = (scope: AiScope, invocationId: string, options?: AiRequestOptions) =>
  postResult<TrialResult>('action/templateTrialResult', {scope, invocationId}, options);
