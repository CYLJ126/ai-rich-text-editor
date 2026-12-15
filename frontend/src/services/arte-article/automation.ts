import type {DefinitionRef} from '@/services/arte-ai/types';
import {articlePost, type ArticleTarget} from './writing';

export type AutomationKind = 'SKILL_TRIAL' | 'DRAFTING' | 'REVIEW_AGENT' | 'CHAPTER_REVIEW';
export type RunState =
  'READY'
  | 'ADMITTING'
  | 'RUNNING'
  | 'WAITING_CONFIRMATION'
  | 'UNKNOWN'
  | 'COMPLETED'
  | 'STOPPED'
  | 'FAILED';
export type StepKind = 'TRIAL' | 'OUTLINE' | 'DRAFT' | 'VALIDATE' | 'IDENTIFY_GAPS' | 'COMPARE' | 'SUGGEST'
  | 'REVIEW_CHAPTER' | 'REVIEW_SUMMARY';
export type SkillState = 'DRAFT' | 'VERIFIED' | 'PUBLISHED' | 'DISABLED';
export type Money = { amount: string; currency: string };
export type ArticleReference = { articleId: string; revisionNo: number };

export interface SkillDraft {
  skillId: string;
  expectedVersion: number;
  name: string;
  purpose: string;
  instructions: string;
  examples: string[];
  resources: unknown[];
  action: DefinitionRef<'action'>;
  capability: DefinitionRef<'capability'>;
  binding: DefinitionRef<'binding'>;
  trialExpectation: string;
}

export interface SkillVersion {
  reference: DefinitionRef<'skill'>;
  draft: SkillDraft;
  state: SkillState;
  trialRunId: string | null;
}

export interface AutomationStart {
  target: ArticleTarget;
  revisionNo: number;
  kind: AutomationKind;
  skill?: DefinitionRef<'skill'>;
  sources: ArticleReference[];
  capability: DefinitionRef<'capability'>;
  binding: DefinitionRef<'binding'>;
  budgetRef: string;
  maxCost: Money;
  inputTokens: number;
  outputTokens: number;
  maxSteps: number;
  maxSources: number;
  timeoutSeconds: number;
  instruction: string;
}

export interface AutomationRun {
  id: string;
  revision: number;
  intent: { kind: AutomationKind; skill: DefinitionRef<'skill'> | null; target: { version: string }; maxCost: Money;
    sources?: AutomationSource[]; maxSteps?: number };
  deadline: string;
  state: RunState;
  steps: Array<{ kind: StepKind; requestDigest: string; invocationId: string | null; outputDigest: string | null }>;
  next: StepKind | null;
  reason: string | null;
  perStep: Money;
  reusedOutlineFrom: string | null;
}

export interface AutomationOutput {
  invocationId: string;
  resultId: string;
  digest: string;
  text: string;
  sources: AutomationSource[];
}

export type AutomationSource = {resourceType: string; resourceId: string; version: string; rangeRef?: string | null};
export type ChapterReviewSource = {reference: AutomationSource; markdown: string};
export type ChapterReviewFee = {step: number; state: string; charge?: Money | null};
export type ChapterReviewFees = {confirmedTotal: Money; steps: ChapterReviewFee[]};

export const automationPost = <T>(path: string, body: object, signal?: AbortSignal, key?: string) =>
  articlePost<T>(`automation/${path}`, body, signal, key);
