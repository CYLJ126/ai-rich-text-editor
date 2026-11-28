package com.arte.app.platform.assistant;

import com.arte.ai.pojo.assistant.Assistants.Content;
import com.arte.ai.pojo.assistant.Assistants.Trial;
import com.arte.ai.pojo.context.AssistantSource;
import com.arte.ai.pojo.context.ContextSnapshot;
import com.arte.ai.pojo.generation.ChatMessage;

import java.util.List;

/** 固定助手指令及试用快照的校验规则。 */
final class AssistantExecutionEvidence {

    private AssistantExecutionEvidence() {
    }

    static String instruction(Content content) {
        return content.systemInstruction() + "\n\n预期输出\n" + content.expectedOutput();
    }

    static boolean matches(Trial trial, ContextSnapshot snapshot) {
        if (snapshot == null || snapshot.assistant() == null) {
            return false;
        }
        AssistantSource source = snapshot.assistant();
        return trial.id().equals(source.trialId()) && trial.assistantId().equals(source.assistantId())
                && trial.snapshotId().equals(snapshot.snapshotId()) && trial.draftRevision() == source.revision()
                && trial.contentDigest().equals(source.contentDigest());
    }

    static boolean hasInstruction(ContextSnapshot snapshot, String text) {
        return snapshot.messages().getFirst().role() == ChatMessage.Role.SYSTEM
                && snapshot.messages().getFirst().content().equals(List.of(new ChatMessage.Text(text)));
    }
}
