import type {DefinitionRef} from '@/services/arte-ai/types';
import {articlePost, type ArticleTarget} from './writing';

export type AutomationKind = 'SKILL_TRIAL' | 'DRAFTING' | 'REVIEW_AGENT';
export type RunState =
  'READY'
  | 'ADMITTING'
  | 'RUNNING'
  | 'WAITING_CONFIRMATION'
  | 'UNKNOWN'
  | 'COMPLETED'
  | 'STOPPED'
  | 'FAILED';
export type StepKind = 'TRIAL' | 'OUTLINE' | 'DRAFT' | 'VALIDATE' | 'IDENTIFY_GAPS' | 'COMPARE' | 'SUGGEST';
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
  intent: { kind: AutomationKind; skill: DefinitionRef<'skill'> | null; target: { version: string }; maxCost: Money };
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
  sources: Array<{ resourceType: string; resourceId: string; version: string }>;
}

export const automationPost = <T>(path: string, body: object, signal?: AbortSignal, key?: string) =>
  articlePost<T>(`automation/${path}`, body, signal, key);
