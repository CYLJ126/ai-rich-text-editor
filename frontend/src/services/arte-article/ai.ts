import type {AiRequestOptions} from '@/services/arte-ai/request';
import {postResult, shareAiRead} from '@/services/arte-ai/request';
import {
  conversationPageSchema,
  conversationWindowSchema,
  directoryData
} from '@/services/arte-ai/conversationDirectorySchema';
import type {AiScope, DefinitionRef, GenerationOptions, ResourceRef} from '@/services/arte-ai/types';
import type {CommandReceipt} from '@/services/platform/workspaceTypes';
import {ARTICLE_API} from './contract';
import type {Attachment} from './collaboration';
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

export interface ArticleAiInsertion {
  nodeId: string;
  offset: number;
}

export interface ArticleAiSelection {
  material: 'NONE' | 'FULL' | 'RANGE' | 'CHAPTER' | 'INSERTION';
  base?: ArticleAiBase;
  range?: ArticleAiRange;
  insertion?: ArticleAiInsertion;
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
  | 'SECTION_SUMMARY'
  | 'WRITE_AT_CURSOR'
  | 'INLINE_COMPLETE';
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
  prepareId?: string;
}

export interface ArticleAiActiveAction {
  selection: 'SYSTEM_DEFAULT' | 'PERSONAL';
  definitionRef: DefinitionRef<'action'>;
  ref?: { presetId: string; presetRevision: string } | null;
}

export interface ArticleAiTaskAvailability {
  task: ArticleAiTask | 'QUESTION';
  available: boolean;
  reason: string | null;
  action: ArticleAiActiveAction | null;
  includeBefore: boolean;
  includeAfter: boolean;
  templateTrialAvailable?: boolean;
}

export interface ArticleAiTaskPreview {
  selection: ArticleAiSelection;
  request?: ArticleAiSubmit;
  preparation: {
    prepareId: string;
    expiresAt: string;
    action: ArticleAiActiveAction;
    contentDigest: string;
    materials: Array<{
      role: 'TARGET' | 'BEFORE' | 'AFTER' | 'USER_SELECTED';
      source: ArticleAiProposal['sources'][number]; includedCharacters: number; excerpt: string
    }>;
    truncations: ArticleAiProposal['truncations'];
    estimatedInputTokens: number;
    maximumFee: { amount: number | string; currency: string };
  };
}

export interface ArticleAiOperation {
  key: string;
  invocationId: string | null;
  acceptedAt: string | null;
  conversationId: string | null;
  task: ArticleAiTask | null;
  selection: ArticleAiSelection;
  action?: ArticleAiActiveAction;
}

export interface ArticleAiLink {
  conversationId: string;
  target: ArticleTarget;
  title: string;
  chatProfile: DefinitionRef<'chat-profile'> | null;
  hasCopiedHistory?: boolean;
}

export interface ArticleAiProposal {
  invocationId: string;
  resultVersion: number;
  resultDigest: string | null;
  text: string | null;
  resultStatus?: 'PENDING' | 'VALID' | 'INVALID_OUTPUT' | 'NO_RESULT';
  invalidReason?: 'INCOMPLETE' | 'INVALID_JSON' | 'SCHEMA_MISMATCH' | 'LIMIT_EXCEEDED';
  rawResult?: string;
  titles?: string[];
  sections?: { title: string; points: string[] }[];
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
  titleCandidate?: number;
  title?: string;
  editorInstance?: string;
  existing?: ArticleTarget;
  existingBase?: ArticleAiBase;
  translationPlacement?: 'REPLACE' | 'APPEND_INLINE' | 'INSERT_QUOTE';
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
  continuation?: { nodeId: string; insertedText: string };
  copiedConversationId?: string;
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

type ArticleTrialTarget = ArticleTarget & {conversationId: string; revision: number};
type ArticleTrialVersionTarget = ArticleTrialTarget & {retained?: boolean; draftId?: string | null; draftRevision?: number | null; chapter?: string};
export interface ArticleTrialPreview {
  token: string;
  topK: number;
  expiresAt: string;
  evidence: Array<{
    index: number;
    reference: import('@/services/arte-ai/chatCommands').FixedResourceReference;
    markdown: string;
    characters: number;
    estimatedInputTokens?: number;
  }>;
}

export const prepareArticleChatTrial = (target: ArticleTrialVersionTarget, question: string, signal: AbortSignal) =>
  call<ArticleTrialPreview>('chat-trial/prepare', {target, question}, {signal});
export const applyArticleChatTrial = (target: ArticleTrialVersionTarget, token: string, items: number[], signal: AbortSignal) =>
  call<import('@/services/arte-ai/chatCommands').ResourceSelection>('chat-trial/apply', {target, token, items}, {signal});

export interface ArticleAutoQuote {
  preparationId: string;
  quote: {maximum: {amount: string; currency: string}; fingerprint: string};
  quoteUntil: string;
  prepareUntil: string;
}

export interface ArticleAutoStatus {
  preparationId: string;
  state: string;
  intent: 'FACT' | 'OVERVIEW' | 'REVIEW' | 'UNCERTAIN' | null;
  reason?: string;
}

export const quoteArticleChatAuto = (input: ArticleTrialTarget & {
  draftKey: string; draftVersion: string; question: string;
  binding: DefinitionRef<'binding'>; capability: DefinitionRef<'capability'>; budgetRef: string;
}, signal: AbortSignal) => call<ArticleAutoQuote>('chat-auto/quote', input, {signal});

export const confirmArticleChatAuto = (scope: AiScope, quote: ArticleAutoQuote, signal: AbortSignal) =>
  call<ArticleAutoStatus>('chat-auto/confirm', {scope, preparationId: quote.preparationId, fingerprint: quote.quote.fingerprint}, {signal});

export const getArticleChatAuto = (scope: AiScope, preparationId: string, signal: AbortSignal) =>
  call<ArticleAutoStatus>('chat-auto/status', {scope, preparationId}, {signal});

export const prepareArticleChatVersion = (input: {
  scope: AiScope; articleId: string; revision: number; draftId?: string; draftRevision?: number; retry?: boolean;
}, signal: AbortSignal) =>
  call<{state: 'PENDING' | 'RUNNING' | 'DONE' | 'FAILED' | 'EXPIRED'; expiresAt: string}>('chat-version/index', input, {signal});

export const openArticleImageSession = (target: ArticleTarget, options?: AiRequestOptions) =>
  call<ArticleAiLink>('images/session', target, options);

export const transferArticleImage = (target: ArticleTarget, conversationId: string, invocationId: string, options?: AiRequestOptions) =>
  call<Attachment>('images/attachment', {target, conversationId, invocationId}, options);

function writingInput(data: ArticleAiSubmit) {
  return {
    ...data,
    selection: {
      ...data.selection,
      before: data.selection.before ?? false,
      after: data.selection.after ?? false,
    },
  };
}

export const listArticleAiTasks = (target: ArticleTarget, options?: AiRequestOptions, configurationRevision = 0) =>
  shareAiRead([ARTICLE_API, 'ai/tasks', target, configurationRevision], options?.signal,
    signal => call<ArticleAiTaskAvailability[]>('tasks', target, {signal}));
export const prepareArticleAi = (data: ArticleAiSubmit, options?: AiRequestOptions) =>
  call<ArticleAiTaskPreview>('prepare', writingInput(data), options);
export const submitArticleAi = (data: ArticleAiSubmit, key: string, options?: AiRequestOptions) =>
  call<ArticleAiOperation>('submit', writingInput(data), options, key);
export const listArticleAi = (target: ArticleTarget, options?: AiRequestOptions) =>
  call<ArticleAiOperation[]>('operations', target, options);
export const articleAiReceipt = (target: ArticleTarget, key: string, options?: AiRequestOptions) =>
  call<ArticleAiOperation>('receipt', {target, key}, options);
export const resumeArticleAi = (target: ArticleTarget, key: string, options?: AiRequestOptions) =>
  call<ArticleAiOperation>('resume', {target, key}, options);
export const prepareArticleAiRepeat = (target: ArticleTarget, invocationId: string, options?: AiRequestOptions) =>
  call<ArticleAiTaskPreview>('repeatPrepare', {target, invocationId}, options);
export const repeatArticleAi = (target: ArticleTarget, invocationId: string, key: string, options?: AiRequestOptions) =>
  call<ArticleAiOperation>('repeat', {target, invocationId}, options, key);
export const articleAiProposal = (target: ArticleTarget, invocationId: string, options?: AiRequestOptions) =>
  call<ArticleAiProposal>('proposal', {target, invocationId}, options);
export const adoptArticleAi = (data: ArticleAiApply, key: string, options?: AiRequestOptions) =>
  call<CommandReceipt<ArticleAiAdopted>>('adopt', data, options, key);
export const undoArticleContinuation = (target: ArticleTarget, adoptionKey: string, editorInstance: string, options?: AiRequestOptions) =>
  call<CommandReceipt<ArticleAiAdopted>>('undoContinuation', {target, adoptionKey, editorInstance}, options);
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
}, options?: AiRequestOptions, workspace = false) =>
  call<import('@/services/arte-ai').ConversationWindow>('conversations/window', {
    target,
    title,
    window,
    workspace
  }, options)
    .then(directoryData(conversationWindowSchema));

export const articleChatPage = (target: ArticleTarget, title: string, page: {
  pinned: boolean; size: number; cursor: string | null; includeTotal?: boolean;
}, options?: AiRequestOptions, workspace = false) =>
  call<import('@/services/arte-ai').ConversationCursorPage>('conversations/page', {
    target, title, page: {...page, includeTotal: page.includeTotal ?? false}, workspace,
  }, options)
    .then(directoryData(conversationPageSchema.refine(value => value.records.length <= page.size &&
      value.records.every(item => item.pinned === page.pinned))));

export type ArticleChatAction = 'APPEND' | 'INSERT_AT_CURSOR' | 'REPLACE' | 'SUMMARY' | 'NEW_ARTICLE';

export interface ArticleChatLocate {
  target: ArticleTarget;
  candidate: import('@/services/arte-ai/chatCommands').ChatResultCandidate;
  sourceArticle?: ArticleTarget;
}

export interface ArticleCopiedHistoryPage {
  sourceTitle: string | null;
  selected: import('@/services/arte-ai/chatCommands').ChatResultCandidate | null;
  messages: {
    turn: {
      turnId: string;
      sequence: number;
      answers: { candidate: import('@/services/arte-ai').AnswerCandidate; resultId: string }[];
      selected: import('@/services/arte-ai').AnswerCandidate | null;
    };
    question: import('@/services/arte-ai').ChatMessage;
  }[];
  previousOffset: number | null;
  nextOffset: number | null;
}

export interface ArticleChatPrepare {
  locate: ArticleChatLocate;
  action: ArticleChatAction;
  base?: ArticleAiBase;
  range?: ArticleAiRange;
  insertion?: ArticleAiInsertion;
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
export const articleCopiedHistory = (target: ArticleTarget, conversationId: string, offset: number | undefined, options?: AiRequestOptions) =>
  call<ArticleCopiedHistoryPage>('chat-proposal/copied-history', {target, conversationId, offset}, options);

export const createArticleTemplateTrialSource = (input: {
  entryId: string; target: ArticleTarget; selection: ArticleAiSelection; references?: ArticleChatContext['references'];
}, options?: AiRequestOptions) =>
  call<{sourceId: string; scope: AiScope; title: string; expiresAt: string}>('templateTrialSource', input, options);
