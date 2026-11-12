import type {AiRequestOptions} from '@/services/arte-ai/request';
import {postResult} from '@/services/arte-ai/request';
import type {AiScope, DefinitionRef, GenerationOptions, ResourceRef} from '@/services/arte-ai/types';
import type {CommandReceipt} from '@/services/platform/workspaceTypes';
import {ARTICLE_API} from './contract';
import type {ArticleTarget} from './writing';

export interface ArticleAiBase {
  articleVersion: number;
  revisionNo: number;
  draftId?: string;
  draftRevision?: number;
}

export interface ArticleAiRange {
  nodeId: string;
  from: number;
  to: number;
}

export interface ArticleAiSelection {
  material: 'NONE' | 'FULL' | 'RANGE' | 'CHAPTER';
  base?: ArticleAiBase;
  range?: ArticleAiRange;
  headingId?: string;
  before?: boolean;
  after?: boolean;
}

export type ArticleAiTask =
  'POLISH'
  | 'PROOFREAD'
  | 'TRANSLATE'
  | 'REWRITE'
  | 'CONTINUE'
  | 'SUMMARIZE'
  | 'TITLE'
  | 'EXPAND'
  | 'CONDENSE'
  | 'OUTLINE'
  | 'EXPLAIN'
  | 'COMPARE'
  | 'REVIEW'
  | 'FORMULA_SUGGESTION'
  | 'DIAGRAM_SUGGESTION'
  | 'SECTION_SUMMARY';
export type ArticleAiDestination = 'EDITOR' | 'PRIVATE_DRAFT' | 'FORMAL' | 'NEW_ARTICLE' | 'EXISTING_ARTICLE';

export interface ArticleChatContext {
  target: ArticleTarget;
  selection: ArticleAiSelection;
  usePreferences?: boolean;
  references?: Array<{ articleId: string; revisionNo: number }>;
  collection?: { collectionId: string; membershipVersion: number };
}

export interface ArticleAiSubmit extends ArticleChatContext {
  conversationId?: string;
  expectedVersion?: number;
  task?: ArticleAiTask;
  text: string;
  capability: DefinitionRef<'capability'>;
  binding: DefinitionRef<'binding'>;
  budgetRef: string;
  maxInputTokens: number;
  generation: GenerationOptions;
  timeoutSeconds: number;
}

export interface ArticleAiOperation {
  key: string;
  invocationId: string | null;
  acceptedAt: string | null;
  conversationId: string | null;
  task: ArticleAiTask | null;
  selection: ArticleAiSelection;
}

export interface ArticleAiLink {
  conversationId: string;
  target: ArticleTarget;
  title: string;
  chatProfile: DefinitionRef<'chat-profile'> | null;
}

export interface ArticleAiProposal {
  invocationId: string;
  resultVersion: number;
  resultDigest: string;
  text: string;
  originalText: string | null;
  selection: ArticleAiSelection;
  task: ArticleAiTask | null;
  sources: Array<{ citationId: string; resource: ResourceRef; excerptDigest: string }>;
  truncations: Array<{ selectionId: string; omittedCharacters: number }>;
  collectionCoverage?: { membershipVersion: number; articlesIncluded: number } | null;
}

export interface ArticleAiApply {
  target: ArticleTarget;
  invocationId: string;
  resultDigest: string;
  destination: ArticleAiDestination;
  edited?: string;
  title?: string;
  editorInstance?: string;
  existing?: ArticleTarget;
  existingBase?: ArticleAiBase;
}

export interface ArticleAiAdopted {
  target: ArticleTarget;
  originalTarget: ArticleTarget;
  invocationId: string;
  destination: ArticleAiDestination;
  articleVersion: number;
  revisionNo: number;
  draftId: string | null;
  draftRevision: number | null;
}

function call<T>(path: string, data: unknown, options?: AiRequestOptions, key?: string) {
  return postResult<T>(`ai/${path}`, data, options, key, ARTICLE_API);
}

export interface ArticleSourceExcerpt {
  title: string;
  reference: ResourceRef;
  text: string;
  truncated: boolean;
}

export const readArticleSource = (scope: AiScope, reference: ResourceRef, options?: AiRequestOptions) =>
  postResult<ArticleSourceExcerpt>('knowledge/source', {scope, reference}, options, undefined, ARTICLE_API);

export const createArticleConversation = (data: {
  target: ArticleTarget;
  chatProfile?: DefinitionRef
}, key: string, options?: AiRequestOptions) =>
  call<ArticleAiLink>('conversations/create', data, options, key);
export const listArticleConversations = (target: ArticleTarget, options?: AiRequestOptions) =>
  call<ArticleAiLink[]>('conversations/list', target, options);
export const articleConversationOrigin = (scope: AiScope, conversationId: string, options?: AiRequestOptions) =>
  call<{ link: ArticleAiLink | null }>('conversations/origin', {scope, conversationId}, options);
export const submitArticleAi = (data: ArticleAiSubmit, key: string, options?: AiRequestOptions) =>
  call<ArticleAiOperation>('submit', data, options, key);
export const listArticleAi = (target: ArticleTarget, options?: AiRequestOptions) =>
  call<ArticleAiOperation[]>('operations', target, options);
export const articleAiReceipt = (target: ArticleTarget, key: string, options?: AiRequestOptions) =>
  call<ArticleAiOperation>('receipt', {target, key}, options);
export const resumeArticleAi = (target: ArticleTarget, key: string, options?: AiRequestOptions) =>
  call<ArticleAiOperation>('resume', {target, key}, options);
export const repeatArticleAi = (target: ArticleTarget, invocationId: string, key: string, options?: AiRequestOptions) =>
  call<ArticleAiOperation>('repeat', {target, invocationId}, options, key);
export const articleAiProposal = (target: ArticleTarget, invocationId: string, options?: AiRequestOptions) =>
  call<ArticleAiProposal>('proposal', {target, invocationId}, options);
export const adoptArticleAi = (data: ArticleAiApply, key: string, options?: AiRequestOptions) =>
  call<CommandReceipt<ArticleAiAdopted>>('adopt', data, options, key);
export const articleAdoptionReceipt = (target: ArticleTarget, key: string, options?: AiRequestOptions) =>
  call<CommandReceipt<ArticleAiAdopted>>('adoptionReceipt', {target, key}, options);

export interface ArticleSectionSummary {
  headingId: string;
  revisionNo: number;
  sectionDigest: string;
  summary: string;
  stale: boolean;
}

export const getArticleSection = (data: {
  target: ArticleTarget;
  base: ArticleAiBase;
  headingId: string
}, options?: AiRequestOptions) =>
  call<{ section: ArticleSectionSummary | null }>('sections/get', data, options);
export const saveArticleSection = (data: {
                                     target: ArticleTarget;
                                     base: ArticleAiBase;
                                     headingId: string;
                                     summary: string
                                   },
                                   key: string, options?: AiRequestOptions) =>
  call<CommandReceipt<ArticleSectionSummary>>('sections/save', data, options, key);
