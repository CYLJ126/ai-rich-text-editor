package com.arte.ainew.application.entry;

import com.arte.ainew.api.entry.PreparedActionService.InvalidReason;
import com.arte.ainew.api.entry.PreparedActionService.WritingText;
import com.arte.ainew.api.entry.WritingActionDefinition.Schema;
import com.arte.ainew.pojo.execution.Usage;
import com.arte.ainew.pojo.generation.ChatMessage;
import com.arte.ainew.pojo.generation.ModelResult;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

public class PreparedActionResultsTest {

    @Test
    public void acceptsInlineTextAndJsonWhilePreservingLeadingSpace() {
        for (String output : List.of(" 继续书写", "{\"text\":\" 继续书写\"}", "```json\n{\"text\":\" 继续书写\"}\n```")) {
            assertEquals(new WritingText(" 继续书写"), validate(output, Schema.INLINE_COMPLETION, false).value());
        }
    }

    @Test
    public void rejectsIncompleteMultilineOverlongAndMalformedInlineOutput() {
        assertEquals(InvalidReason.INCOMPLETE, validate("续文", Schema.INLINE_COMPLETION, true).reason());
        assertEquals(InvalidReason.SCHEMA_MISMATCH, validate("首行\n次行", Schema.INLINE_COMPLETION, false).reason());
        assertEquals(InvalidReason.SCHEMA_MISMATCH, validate("{\"text\":\"首行\\n次行\"}", Schema.INLINE_COMPLETION, false).reason());
        assertEquals(InvalidReason.LIMIT_EXCEEDED, validate("字".repeat(161), Schema.INLINE_COMPLETION, false).reason());
        assertEquals(InvalidReason.INVALID_JSON, validate("{\"text\":\"半截续文", Schema.INLINE_COMPLETION, false).reason());
        assertEquals(InvalidReason.INVALID_JSON, validate("```json\n{\"text\":\"缺少围栏\"}", Schema.INLINE_COMPLETION, false).reason());
    }

    @Test
    public void historicalWritingSchemaStillRequiresJson() {
        assertEquals(InvalidReason.INVALID_JSON, validate("续文", Schema.TEXT, false).reason());
        assertEquals(InvalidReason.INVALID_JSON, validate("```json\n{\"text\":\"续文\"}\n```", Schema.TEXT, false).reason());
        assertEquals(new WritingText("首行\n次行"), validate("{\"text\":\"首行\\n次行\"}", Schema.TEXT, false).value());
    }

    private static PreparedActionResults.Checked validate(String output, Schema schema, boolean partial) {
        ChatMessage message = new ChatMessage("reply", ChatMessage.Role.ASSISTANT, List.of(new ChatMessage.Text(output)), List.of(), null);
        ModelResult result = new ModelResult("reply", new ModelResult.ModelIdentity("test-provider", "test-model", null),
                List.of(message), ModelResult.FinishReason.STOP, true, null, Usage.unknown(), List.of());
        return PreparedActionResults.validate(result, partial, schema.reference(), 160, null);
    }
}
