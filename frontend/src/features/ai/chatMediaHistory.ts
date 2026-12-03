import type {ConversationTurnResponse, InvocationResultResponse} from '@/services/arte-ai';
import type {InvocationView} from './useChatSession';

export type ChatImageArtifact = Extract<InvocationResultResponse, {kind: 'MEDIA'}>['result']['value']['artifacts'][number];

export interface ChatImageVersion {
  id: string;
  artifacts: ChatImageArtifact[];
}

export function successfulImageVersions(turn: ConversationTurnResponse, views: Record<string, InvocationView>): ChatImageVersion[] {
  return turn.invocationIds.flatMap(id => {
    const view = views[id];
    return view?.status?.state === 'SUCCEEDED' && view.status.kind === 'MEDIA'
      && view.status.conversation?.conversationId === turn.conversationId && view.status.conversation.turnId === turn.turnId
      && view.result?.kind === 'MEDIA' && view.result.invocationId === id && view.result.result.value.artifacts.length
      ? [{id, artifacts: view.result.result.value.artifacts}]
      : [];
  });
}

export async function readMediaHistory(turns: ConversationTurnResponse[], views: Record<string, InvocationView>,
                                       signal: AbortSignal, read: (id: string, turn: ConversationTurnResponse) => Promise<unknown>) {
  const unread = turns.flatMap(turn => {
    if (!turn.invocationIds.some(id => views[id]?.status?.kind === 'MEDIA')) {
      return [];
    }
    return turn.invocationIds.filter(id => {
      const view = views[id];
      return !view?.status || view.status.state === 'SUCCEEDED' && view.status.resultAvailable && !view.result;
    }).reverse().map(id => ({id, turn}));
  });
  for (let offset = 0; offset < unread.length && !signal.aborted; offset += 20) {
    await Promise.allSettled(unread.slice(offset, offset + 20).map(({id, turn}) => read(id, turn)));
  }
}
