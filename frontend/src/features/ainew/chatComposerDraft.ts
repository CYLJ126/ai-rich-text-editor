import {useEffect, useRef, useState} from 'react';
import type {ChatCommandIntent, HistoryMode, ResourceSelection, ResultSelection} from '@/services/arte-ai/chatCommands';
import type {ToolChatChoice} from '@/services/arte-ai/toolChat';
import {type BrowserContext, readValue, storageKey, writeValue} from './storage';

export interface ComposerMaterial {
  label: string;
  selection: ResourceSelection;
}

interface ComposerDraft {
  revision: string;
  text: string;
  materials: ComposerMaterial[];
  historyMode: HistoryMode;
  assistant: ChatCommandIntent['assistant'];
  tools: ChatCommandIntent['tools'];
  toolSettings?: ToolChatChoice;
  thinking?: { model: string; value: string };
  rewriteSource?: ResultSelection;
}

const draftKey = (context: BrowserContext, conversationId: string, workArea: string) =>
  storageKey(context, 'shared-chat-draft', JSON.stringify([conversationId, workArea]));

function empty(revision: string, text = '', materials: ComposerMaterial[] = []): ComposerDraft {
  return {
    revision,
    text,
    materials,
    historyMode: 'DEFAULT',
    assistant: {mode: 'INHERIT', values: []},
    tools: {mode: 'INHERIT', values: []}
  };
}

export function clearAcceptedDraft(context: BrowserContext, conversationId: string, workArea: string, revision: string) {
  const key = draftKey(context, conversationId, workArea);
  const saved = readValue<ComposerDraft>(key);
  if (saved.warning) return false;
  return saved.value?.revision !== revision || writeValue(key, empty(crypto.randomUUID()));
}

export function useChatComposerDraft(
  context: BrowserContext,
  conversationId: string,
  workArea: string,
  initialMaterials: ComposerMaterial[],
  legacyDraft = '',
) {
  const key = draftKey(context, conversationId, workArea);
  const [initial] = useState(() => {
    const stored = readValue<ComposerDraft>(key);
    const value = stored.value;
    const valid = !value || (typeof value.revision === 'string' && typeof value.text === 'string' &&
      Array.isArray(value.materials) && Array.isArray(value.tools?.values) && Array.isArray(value.assistant?.values));
    return {
      draft: value && valid ? value : empty(crypto.randomUUID(), legacyDraft, initialMaterials),
      error: !!stored.warning || !valid
    };
  });
  const [draft, setDraft] = useState(initial.draft);
  const [storageError, setStorageError] = useState(initial.error);
  const latest = useRef(draft);
  const alive = useRef(false);
  useEffect(() => {
    alive.current = true;
    return () => {
      alive.current = false;
    };
  }, []);

  function patch(change: Partial<Omit<ComposerDraft, 'revision'>>) {
    const value = {...latest.current, ...change, revision: crypto.randomUUID()};
    latest.current = value;
    setDraft(value);
    setStorageError(!writeValue(key, value));
  }

  function persist() {
    const ok = writeValue(key, latest.current);
    setStorageError(!ok);
    return ok;
  }

  function syncAccepted(revision: string) {
    if (latest.current.revision !== revision) return;
    const saved = readValue<ComposerDraft>(key).value;
    if (saved && saved.revision !== revision) {
      latest.current = saved;
      setDraft(saved);
    }
  }

  return {
    draft,
    storageError,
    patch,
    persist,
    syncAccepted,
    isCurrent: (revision: string) => alive.current && latest.current.revision === revision
  };
}
