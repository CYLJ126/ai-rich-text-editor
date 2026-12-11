import type {ChatTestConfig} from './config';
import {readValue, writeValue} from './storage';

type Entry = ChatTestConfig | 'cleared';
type Source = 'article' | 'chat';
const changedEvent = 'arte-ai-conversation-configuration-changed';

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
