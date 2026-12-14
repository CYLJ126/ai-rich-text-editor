package com.arte.ai.persistence;

import com.arte.ai.common.execution.AcceptedExecution;
import com.arte.ai.persistence.codec.JacksonExecutionRecordCodec;
import com.arte.ai.pojo.entry.ChatCommands;
import com.arte.core.pojo.reference.ResourceVersionRef;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;

class ChatCommandRecordCodecTest {
    private final JacksonExecutionRecordCodec codec = new JacksonExecutionRecordCodec();

    @Test
    void acceptedReceiptKeepsOnlyFixedArticleReferences() {
        var article = new ResourceVersionRef("article", "copy", "3", null, "chapter:intro", "a".repeat(64));
        var document = new ResourceVersionRef("chat-document", "other", "1", null, null, "b".repeat(64));
        var materials = new ChatCommands.Materials(List.of(article, document), List.of(), List.of(), List.of(),
                null, 0, false, null);
        var plan = new ChatCommands.Plan(null, null, AcceptedExecution.Kind.INVOCATION, "private-plan",
                null, List.of(), List.of(), 0, null, List.of(), materials);
        var registered = new ChatCommands.Registered("conversation", AcceptedExecution.Kind.INVOCATION, plan, "digest",
                "execution", "turn", "key", null, Instant.EPOCH);
        String encoded = codec.encode(registered.acceptedWithoutInput());
        var accepted = codec.decode(encoded, ChatCommands.Registered.class);
        assertNull(accepted.plan());
        assertEquals(List.of(article), accepted.submittedArticles());
        assertFalse(encoded.contains("private-plan"));
        assertFalse(encoded.contains("chat-document"));
        assertNull(codec.decode(codec.encode(registered.withoutInput()), ChatCommands.Registered.class).submittedArticles());
    }
}
