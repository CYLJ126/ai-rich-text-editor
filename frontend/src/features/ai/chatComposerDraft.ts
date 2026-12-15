import {useEffect, useRef, useState} from 'react';
import type {ChatCommandIntent, HistoryMode, ResourceSelection, ResultSelection} from '@/services/arte-ai/chatCommands';
import type {ToolChatChoice} from '@/services/arte-ai/toolChat';
import {type BrowserContext, readValue, storageKey, writeValue} from './storage';

export const ARTICLE_MARKDOWN_RANGE = '@md1:';
export const ARTICLE_MARKDOWN_WHOLE = `${ARTICLE_MARKDOWN_RANGE}whole`;

export interface ComposerMaterial {
  label: string;
  selection: ResourceSelection;
  preview?: string;
}

interface ComposerDraft {
  revision: string;
  text: string;
  materials: ComposerMaterial[];
  historyMode: HistoryMode;
  assistant: ChatCommandIntent['assistant'];
  tools: ChatCommandIntent['tools'];
  articleToolResolution?: 'skip-article' | 'skip-tools';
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

// Keep only the revision and settings needed to reconcile an accepted send.
// The recoverable send request is stored separately by useChatCommands.
function reconciliationDraft(value: ComposerDraft): ComposerDraft {
  return {...value, text: '', materials: [], rewriteSource: undefined};
}

export function clearAcceptedDraft(context: BrowserContext, conversationId: string, workArea: string, revision: string) {
  const key = draftKey(context, conversationId, workArea);
  const saved = readValue<ComposerDraft>(key);
  if (saved.warning) return false;
  if (saved.value?.revision !== revision) return true;
  const previous = saved.value;
  return writeValue(key, {
    ...empty(crypto.randomUUID()),
    historyMode: previous.historyMode,
    assistant: previous.assistant,
    tools: previous.tools,
    toolSettings: previous.toolSettings,
    thinking: previous.thinking,
  });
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
      // Drafts are deliberately not restored; the separately stored send receipt remains recoverable.
      draft: empty(crypto.randomUUID(), legacyDraft, initialMaterials),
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
    setStorageError(!writeValue(key, reconciliationDraft(value)));
  }

  function persist() {
    const ok = writeValue(key, reconciliationDraft(latest.current));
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
