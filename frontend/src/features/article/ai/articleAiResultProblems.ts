import type {ArticleAiProposal} from '@/services/arte-article/ai';

export const articleAiResultProblems: Record<NonNullable<ArticleAiProposal['invalidReason']>, string> = {
  INCOMPLETE: '模型只返回了部分内容。',
  INVALID_JSON: '模型返回的内容无法解析为 JSON。',
  SCHEMA_MISMATCH: '模型返回的字段不符合任务要求。',
  LIMIT_EXCEEDED: '生成结果超出任务的字数或条数限制。',
};
