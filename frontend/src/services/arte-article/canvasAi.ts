import type {CommandReceipt} from '@/services/platform/workspaceTypes';
import type {DefinitionRef, ResourceRef} from '@/services/arte-ai/types';
import {articlePost} from './writing';
import type {CanvasLocation, CanvasPosition} from './canvas';

export type CanvasAiTarget = Pick<CanvasLocation, 'scope' | 'articleId' | 'branch'>;

export interface CanvasAiDraft {
  canvasDraftId: string;
  canvasDraftVersion: number;
  editorInstance: string;
  sourceDigest: string;
  targetNode: CanvasPosition;
}

export interface CanvasAiSelection {
  kind: 'WHOLE' | 'NODES' | 'BRANCH';
  pageId?: string;
  nodeIds?: string[];
  rootNodeId?: string;
}

export interface CanvasAiPrepare {
  target: CanvasAiTarget;
  targetDraft: CanvasAiDraft;
  canvasType: 'drawio' | 'mindmap';
  task: 'GENERATE' | 'PATCH';
  instruction: string;
  basis: { kind: 'EMPTY' | 'CURRENT_DRAFT' | 'CANDIDATE'; candidateId?: string; sourceDigest?: string };
  selection: CanvasAiSelection;
  threadId?: string;
  expectedThreadVersion: number;
  parentTurnId?: string;
  history: { mode: 'NONE' | 'ANCESTORS'; headTurnId?: string; maxTurns: number };
  references: ResourceRef[];
  capability: DefinitionRef;
  binding: DefinitionRef;
  budgetRef: string;
  maxInputTokens: number;
  maxOutputTokens: number;
  timeoutSeconds: number;
}

export interface CanvasAiPrepared {
  prepareId: string;
  expiresAt: string;
  contentDigest: string;
  basisDigest: string;
  selectionDigest: string;
  targetDraftDigest: string;
  materialSnapshotId: string;
  materials: unknown;
  historyTurns: string[];
  truncations: string[];
  estimatedInputTokens: number;
  maximumFee: unknown;
}

export interface CanvasAiTurn {
  id: string;
  threadId: string;
  parentTurnId?: string;
  operationKey: string;
  materialId: string;
  executionState: string;
  candidateState: string;
  candidateId?: string;
  invocationId?: string;
  question?: { question: string; options: string[] };
  failureCode?: string;
  createdAt: string;
  validation?: { stage: string; path: string; reason: string };
}

export interface CanvasAiThread {
  id: string;
  canvasType: string;
  canvasDraftId: string;
  version: number;
  headTurnId?: string;
  activeTurnId?: string;
  updatedAt: string;
}

export interface CanvasAiOperation {
  target: CanvasAiTarget;
  threadId: string;
  threadVersion: number;
  turn: CanvasAiTurn;
}

export interface CanvasAiCandidate {
  candidate: {
    id: string; threadId: string; turnId: string; materialId: string; resultDigest: string;
    source: string; sourceDigest: string; result: { summary: string }; diff: unknown; expiresAt: string
  };
  stale: boolean;
  targetDraft?: CanvasAiDraft;
}

export interface CanvasAiAdoption {
  adoptionId: string;
  threadVersion: number;
  canvasDraftId: string;
  canvasDraftVersion: number;
  sourceDigest: string;
  source: string;
  editorInstance: string;
  undoAvailable: boolean;
}

export interface CanvasAiAdoptRequest {
  target: CanvasAiTarget;
  candidateId: string;
  resultDigest: string;
  candidateSourceDigest: string;
  destination: 'APPLY_DRAFT' | 'NEW_DRAFT';
  targetDraft: CanvasAiDraft;
  expectedThreadVersion: number;
}

export interface CanvasAiUndoRequest {
  target: CanvasAiTarget;
  adoptionId: string;
  editorInstance: string;
  expectedDraftVersion: number;
  expectedSourceDigest: string;
}

export type CanvasAiPending =
  | {
  kind: 'submit';
  key: string;
  request: { target: CanvasAiTarget; prepareId: string; contentDigest: string; expectedThreadVersion: number }
}
  | { kind: 'adopt'; key: string; request: CanvasAiAdoptRequest }
  | { kind: 'undo'; key: string; request: CanvasAiUndoRequest }
  | { kind: 'cancel'; key: string; request: { target: CanvasAiTarget; turnId: string; expectedThreadVersion: number } };

export interface CanvasAiInputs {
  instruction: string;
  task: 'GENERATE' | 'PATCH';
  modelKey: string;
  budget: string;
  limits: { maxInputTokens: number; maxOutputTokens: number; timeoutSeconds: number };
  history: boolean;
  basis: 'CURRENT_DRAFT' | 'CANDIDATE';
  selection: CanvasAiSelection['kind'];
  pageId: string;
  nodes: string[];
  rootNodeId?: string;
  references: { title: string; reference: ResourceRef; text: string }[];
}

const call = <T>(path: string, data: object, key?: string) => articlePost<T>(`canvases/ai/${path}`, data, undefined, key);
export const canvasAiTasks = (target: CanvasAiTarget) => call<{
  canvasType: string;
  task: string;
  available: boolean;
  reason: string;
  maxOutputTokens: number;
  timeoutSeconds: number
}[]>('tasks', {target});
export const prepareCanvasAi = (request: CanvasAiPrepare) => call<CanvasAiPrepared>('prepare', request);
export const canvasAiThreads = (target: CanvasAiTarget, cursor?: string) => call<{
  records: CanvasAiThread[];
  nextCursor?: string
}>('threads', {target, cursor, limit: 50});
export const canvasAiTurns = (target: CanvasAiTarget, threadId: string, cursor?: string) => call<{
  records: CanvasAiTurn[];
  nextCursor?: string
}>('turns', {target, threadId, cursor, limit: 50});
export const canvasAiReceipt = (target: CanvasAiTarget, operationKey: string) => call<CanvasAiOperation>('receipt', {
  target,
  operationKey
});
export const canvasAiCandidate = (target: CanvasAiTarget, candidateId: string) => call<CanvasAiCandidate>('candidate', {
  target,
  candidateId
});
export const canvasAiMaterials = (target: CanvasAiTarget, materialSnapshotId: string) => call<unknown>('materials', {
  target,
  materialSnapshotId
});
export const canvasAiSelection = (target: CanvasAiTarget, targetDraft: CanvasAiDraft, candidateId?: string) =>
  call<{ id: string; label: string; pageId?: string }[]>('selection', {target, targetDraft, candidateId});
export const canvasAiReference = (target: CanvasAiTarget, articleId: string, revisionNo: number, headingId?: string) =>
  call<{ title: string; reference: ResourceRef; text: string; truncated: boolean }>('reference', {
    target,
    articleId,
    revisionNo,
    headingId
  });
export const canvasAiAdoptionReceipt = (pending: Extract<CanvasAiPending, { kind: 'adopt' | 'undo' }>) =>
  call<CommandReceipt<CanvasAiAdoption>>('adoptionReceipt', {
    target: pending.request.target,
    operationKey: pending.key,
    command: pending.kind
  });

export function executeCanvasAi(pending: CanvasAiPending): Promise<CanvasAiOperation | CanvasAiAdoption> {
  if (pending.kind === 'adopt' || pending.kind === 'undo') {
    return call<CommandReceipt<CanvasAiAdoption>>(pending.kind, pending.request, pending.key).then(value => value.value);
  }
  return call<CommandReceipt<CanvasAiOperation>>(pending.kind, pending.request, pending.key).then(value => value.value);
}

export const canvasAiSettled = (turn?: CanvasAiTurn) => !!turn && ['SUCCEEDED', 'FAILED', 'CANCELLED', 'EXPIRED'].includes(turn.executionState)
  && turn.candidateState !== 'VALIDATING';
