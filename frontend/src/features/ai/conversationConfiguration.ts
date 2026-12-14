import {chatConfigSchema, type ChatTestConfig} from './config';
import {type BrowserContext, readValue, sameScope, storageKey, writeValue} from './storage';

type Entry = ChatTestConfig | 'cleared';
type Source = 'article' | 'chat';
const changedEvent = 'arte-ai-conversation-configuration-changed';

export const recentConversationConfigurationKey = (context: BrowserContext) => storageKey(context, 'recentConfiguration');

export function readRecentConversationConfiguration(context: BrowserContext) {
  const stored = readValue<ChatTestConfig>(recentConversationConfigurationKey(context), true);
  const parsed = chatConfigSchema.safeParse(stored.value);
  return parsed.success && sameScope(parsed.data, context.scope) ? parsed.data : null;
}

export function rememberConversationConfiguration(context: BrowserContext, value: ChatTestConfig) {
  return writeValue(recentConversationConfigurationKey(context), value, true);
}

export function readConversationConfiguration(key: string) {
  return readValue<Entry>(key, true);
}

export function saveConversationConfiguration(key: string, value: Entry, source: Source) {
  const previous = readConversationConfiguration(key);
  if (!previous.warning && JSON.stringify(previous.value) === JSON.stringify(value)) return true;
  if (!writeValue(key, value, true)) return false;
  window.dispatchEvent(new CustomEvent(changedEvent, {detail: {key, source}}));
  return true;
}

export function subscribeConversationConfiguration(key: string, source: Source, changed: () => void) {
  const sameTab = (event: Event) => {
    const detail = (event as CustomEvent<{ key: string; source: Source }>).detail;
    if (detail?.key === key && detail.source !== source) changed();
  };
  window.addEventListener(changedEvent, sameTab);
  return () => window.removeEventListener(changedEvent, sameTab);
}
