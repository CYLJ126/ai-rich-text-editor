import {useEffect, useState} from 'react';
import {ACTION_CONFIGURATION_CHANGED} from '@/services/arte-ai/actionConfiguration';
import type {AiScope} from '@/services/arte-ai/types';

export const translationLanguages = [
  '中文', '中文（繁体）', '英文', '日语', '韩语', '法语', '德语', '西班牙语', '俄语', '阿拉伯语',
] as const;
export const defaultTranslationLanguage = '英文';

export function translationLanguage(value: unknown): string {
  const language = typeof value === 'string' ? value.trim() : '';
  if (language === '简体中文') return '中文';
  if (language === '繁体中文') return '中文（繁体）';
  return language || defaultTranslationLanguage;
}

export function useActionConfigurationRevision({tenantId, workspaceId}: AiScope) {
  const [revision, setRevision] = useState(0);
  useEffect(() => {
    const refresh = () => setRevision(value => value + 1);
    const changed = (event: Event) => {
      const scope = (event as CustomEvent<AiScope>).detail;
      if (scope?.tenantId === tenantId && scope.workspaceId === workspaceId) refresh();
    };
    window.addEventListener(ACTION_CONFIGURATION_CHANGED, changed);
    window.addEventListener('focus', refresh);
    return () => {
      window.removeEventListener(ACTION_CONFIGURATION_CHANGED, changed);
      window.removeEventListener('focus', refresh);
    };
  }, [tenantId, workspaceId]);
  return revision;
}
