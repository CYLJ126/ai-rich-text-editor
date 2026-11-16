import type {AiRequestOptions} from '@/services/arte-ai/request';
import {postResult} from '@/services/arte-ai/request';
import {
  conversationPageSchema,
  conversationWindowSchema,
  directoryData
} from '@/services/arte-ai/conversationDirectorySchema';
import type {AiScope, DefinitionRef, GenerationOptions, ResourceRef} from '@/services/arte-ai/types';
import type {CommandReceipt} from '@/services/platform/workspaceTypes';
import {ARTICLE_API} from './contract';
import type {ArticleTarget} from './writing';

export interface ArticleAiBase {
  articleVersion: number;
  revisionNo: number;
  draftId?: string | null;
  draftRevision?: number | null;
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
  call<ArticleAiOperation>('submit', {
    ...data,
    selection: {
      ...data.selection,
      before: data.selection.before ?? false,
      after: data.selection.after ?? false,
    },
  }, options, key);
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

export interface NewArticleConversation {
  target: ArticleTarget;
  title: string;
  settings: import('@/services/arte-ai/chatCommands').ChatDefaultSettings;
}

export const createArticleChat = (data: NewArticleConversation, key: string, options?: AiRequestOptions) =>
  call<ArticleAiLink>('conversations/public-create', data, options, key);

export const articleChatWindow = (target: ArticleTarget, title: string, window: {
  normalSize: number; anchorConversationId?: string;
}, options?: AiRequestOptions) =>
  call<import('@/services/arte-ai').ConversationWindow>('conversations/window', {target, title, window}, options)
    .then(directoryData(conversationWindowSchema));

export const articleChatPage = (target: ArticleTarget, title: string, page: {
  pinned: boolean; size: number; cursor: string | null; includeTotal?: boolean;
}, options?: AiRequestOptions) =>
  call<import('@/services/arte-ai').ConversationCursorPage>('conversations/page', {target, title, page}, options)
    .then(directoryData(conversationPageSchema.refine(value => value.records.length <= page.size &&
      value.records.every(item => item.pinned === page.pinned))));

export type ArticleChatAction = 'APPEND' | 'REPLACE' | 'SUMMARY' | 'NEW_ARTICLE';

export interface ArticleChatLocate {
  target: ArticleTarget;
  candidate: import('@/services/arte-ai/chatCommands').ChatResultCandidate;
}

export interface ArticleChatPrepare {
  locate: ArticleChatLocate;
  action: ArticleChatAction;
  base?: ArticleAiBase;
  range?: ArticleAiRange;
}

export interface ArticleChatPreview {
  proposalId: string;
  fixed: { selection: ArticleChatPrepare; expiresAt: string };
  suggestedText: string;
  originalText: string | null;
}

export interface ArticleChatConfirm {
  target: ArticleTarget;
  proposalId: string;
  edited?: string;
  title?: string;
  editorInstance: string;
}

export const articleChatActions = (data: ArticleChatLocate, options?: AiRequestOptions) =>
  call<{ actions: ArticleChatAction[]; reason: string | null }>('chat-proposal/availability', data, options);
export const prepareArticleChatProposal = (data: ArticleChatPrepare, options?: AiRequestOptions) =>
  call<ArticleChatPreview>('chat-proposal/prepare', data, options);
export const adoptArticleChatProposal = (data: ArticleChatConfirm, key: string, options?: AiRequestOptions) =>
  call<CommandReceipt<ArticleAiAdopted>>('chat-proposal/adopt', data, options, key);
export const articleChatAdoptionReceipt = (target: ArticleTarget, key: string, options?: AiRequestOptions) =>
  call<CommandReceipt<ArticleAiAdopted>>('chat-proposal/receipt', {target, key}, options);
