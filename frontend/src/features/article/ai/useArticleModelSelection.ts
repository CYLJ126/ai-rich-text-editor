import {useCallback, useEffect, useMemo, useState} from 'react';
import {
  adjustChatLimits,
  chatConfigSchema,
  type ChatTestConfig,
  compatibleChatModel,
  matchesModel,
  modelOptionKey,
  recommendedChatLimits,
  selectedChatConfigSchema,
} from '@/features/ai/config';
import {
  readConversationConfiguration,
  readRecentConversationConfiguration,
  rememberConversationConfiguration,
  saveConversationConfiguration,
  subscribeConversationConfiguration,
} from '@/features/ai/conversationConfiguration';
import {type BrowserContext, readValue, sameScope, writeValue} from '@/features/ai/storage';
import type {ChatModelOption} from '@/services/arte-ai';

export const articleParameterLabels = {
  maxInputTokens: '最大输入 Token',
  maxOutputTokens: '最大输出 Token',
  timeoutSeconds: '超时（秒）',
} as const;

export function useArticleModelSelection({context, key, legacyKey, options, active, ready, shared}: {
  context: BrowserContext;
  key?: string;
  legacyKey: string;
  options: ChatModelOption[];
  active: boolean;
  ready: boolean;
  shared: boolean;
}) {
  const [revision, setRevision] = useState(0);
  const [pending, setPending] = useState<{ key: string; model: string; budget?: string }>();
  const [feedback, setFeedback] = useState<{ key: string; error?: string; adjustment?: string }>();
  const [temporary, setTemporary] = useState<{ key: string; value: ChatTestConfig }>();
  const legacy = useMemo(() => chatConfigSchema.safeParse(readValue(legacyKey).value).data, [legacyKey]);
  const stored = useMemo(() => key ? shared ? readConversationConfiguration(key) : readValue(key) : null,
    [key, shared, revision]);
  const parsed = useMemo(() => chatConfigSchema.safeParse(stored?.value).data, [stored]);
  const saved = temporary?.key === key ? temporary?.value : parsed;
  const candidate = saved ?? (key && !stored?.value && !stored?.warning ? legacy : undefined);
  const applied = candidate && sameScope(candidate, context.scope) ? candidate : null;
  const appliedOption = options.find(option => applied && matchesModel(applied, option));
  const config = applied && appliedOption && selectedChatConfigSchema(appliedOption).safeParse(applied).success ? applied : null;
  const draft = pending?.key === key ? pending : undefined;
  const appliedModel = appliedOption ? modelOptionKey(appliedOption) : undefined;
  const model = draft?.model ?? (config ? appliedModel : undefined);
  const selectedModel = options.find(option => modelOptionKey(option) === model);
  const compatibleBudgets = selectedModel?.budgetRefs ?? [];
  const savedBudget = draft?.budget ?? (model === appliedModel ? config?.budgetRef : undefined);
  const budget = savedBudget && compatibleBudgets.includes(savedBudget) ? savedBudget
    : compatibleBudgets.length === 1 ? compatibleBudgets[0] : undefined;

  useEffect(() => {
    if (!shared || !key) return;
    const changed = () => setRevision(value => value + 1);
    const unsubscribe = subscribeConversationConfiguration(key, 'article', changed);
    const storageChanged = (event: StorageEvent) => {
      if (event.key === key) changed();
    };
    window.addEventListener('storage', storageChanged);
    return () => {
      unsubscribe();
      window.removeEventListener('storage', storageChanged);
    };
  }, [key, shared]);

  const save = useCallback((option: ChatModelOption, next: ChatTestConfig, adjustment?: string, remember = true) => {
    if (!key) return false;
    const parsed = selectedChatConfigSchema(option).safeParse(next);
    if (!parsed.success) {
      setFeedback({key, error: '配置已失效，请重新选择模型和兼容预算。'});
      return false;
    }
    const savedLocally = shared ? saveConversationConfiguration(key, parsed.data, 'article') : writeValue(key, parsed.data);
    if (!savedLocally && shared) {
      setFeedback({key, error: '发送配置未应用。请检查浏览器存储后重试。'});
      return false;
    }
    if (shared && remember) rememberConversationConfiguration(context, parsed.data);
    setFeedback({key, adjustment, error: savedLocally ? undefined : '本次设置已生效，浏览器暂时无法保存。'});
    setTemporary(savedLocally ? undefined : {key, value: parsed.data});
    setRevision(value => value + 1);
    return true;
  }, [context, key, shared]);

  useEffect(() => {
    if (!key || !active || !ready) return;
    if (!draft) {
      if (!shared || stored?.value || stored?.warning) return;
      const recent = readRecentConversationConfiguration(context);
      const option = compatibleChatModel(options, recent);
      if (recent && option) {
        const current = readConversationConfiguration(key);
        if (!current.value && !current.warning) save(option, recent, undefined, false);
      }
      return;
    }
    if (!selectedModel || !budget) return;
    const switching = !applied || !matchesModel(applied, selectedModel);
    const limits = !shared ? selectedModel.defaults : applied && switching
      ? adjustChatLimits(selectedModel, applied) : recommendedChatLimits(selectedModel);
    const next: ChatTestConfig = config && !switching ? {...config, budgetRef: budget} : {
      ...context.scope,
      bindingId: selectedModel.binding.id, bindingVersion: selectedModel.binding.version,
      capabilityId: selectedModel.capability.id, capabilityVersion: selectedModel.capability.version,
      budgetRef: budget, ...limits, temperature: shared ? applied?.temperature ?? null : null,
      topP: shared ? applied?.topP ?? null : null,
    };
    if (shared && next.maxInputTokens + next.maxOutputTokens > selectedModel.contextWindowTokens) {
      Object.assign(next, recommendedChatLimits(selectedModel));
    }
    const adjusted = shared && applied && switching ? (Object.keys(articleParameterLabels) as (keyof typeof articleParameterLabels)[])
      .filter(field => applied[field] !== next[field]).map(field => `${articleParameterLabels[field]} ${applied[field]} → ${next[field]}`) : [];
    if (save(selectedModel, next, adjusted.length ? `已按当前模型调整 ${adjusted.join('、')}。` : undefined)) setPending(undefined);
  }, [key, active, ready, draft, selectedModel, budget, config, applied, context, options, shared, stored, save]);

  function chooseModel(modelKey: string) {
    if (!key) return;
    setFeedback(undefined);
    if (config && appliedOption && modelKey === modelOptionKey(appliedOption)) {
      setPending(undefined);
      return;
    }
    const option = options.find(item => modelOptionKey(item) === modelKey);
    if (option) setPending({
      key,
      model: modelKey,
      budget: option.budgetRefs.includes(budget ?? '') ? budget : undefined
    });
  }

  function chooseBudget(value: string) {
    if (key && model) {
      setFeedback(undefined);
      setPending({key, model, budget: value});
    }
  }

  function persistLegacy() {
    if (!key || !shared || stored?.value || stored?.warning || draft || !config || !appliedOption) return true;
    if (readConversationConfiguration(key).value) return true;
    return save(appliedOption, config, undefined, false);
  }

  const feedbackForKey = feedback?.key === key ? feedback : undefined;
  return {
    config, appliedOption, model, selectedModel, requestedModel: draft?.model, compatibleBudgets, budget,
    unavailable: !!applied && !config || !!stored?.warning || !!(stored?.value && stored.value !== 'cleared' && !saved),
    error: feedbackForKey?.error, adjustment: feedbackForKey?.adjustment,
    chooseModel, chooseBudget, cancelModel: () => setPending(undefined), save, persistLegacy,
  };
}
