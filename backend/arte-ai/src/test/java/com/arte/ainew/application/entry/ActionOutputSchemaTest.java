package com.arte.ainew.application.entry;

import com.arte.ainew.api.entry.PreparedActionService;
import com.arte.ainew.pojo.execution.Usage;
import com.arte.ainew.pojo.generation.ChatMessage;
import com.arte.ainew.pojo.generation.ModelResult;
import com.arte.core.pojo.reference.DefinitionRef;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

public class ActionOutputSchemaTest {
    private static final JsonMapper JSON = JsonMapper.builder().build();

    @Test
    public void parsesRegisteredStructuredResultsAndRejectsMalformedOrPartialOutput() {
        ActionOutputSchema schema = new ActionOutputSchema(JSON.readTree("""
                {"type":"object","properties":{"status":{"type":"string","enum":["READY"]},"nodes":{"type":"array","maxItems":1000,"items":{"type":"integer"}}},"required":["status","nodes"],"additionalProperties":false}
                """));
        String valid = "{\"status\":\"READY\",\"nodes\":[1,2]}";
        PreparedActionResults.Checked result = validate(valid, false, schema);
        assertNull(result.reason());
        assertTrue(result.value() instanceof PreparedActionService.StructuredData);
        assertEquals(PreparedActionService.InvalidReason.INCOMPLETE, validate(valid, true, schema).reason());
        assertEquals(PreparedActionService.InvalidReason.INVALID_JSON, validate(valid + "{}", false, schema).reason());
        assertEquals(PreparedActionService.InvalidReason.INVALID_JSON, validate("{\"status\":\"READY\",\"status\":\"READY\",\"nodes\":[]}", false, schema).reason());
        assertEquals(PreparedActionService.InvalidReason.SCHEMA_MISMATCH, validate(valid.replace("[1,2]", "[\"x\"]"), false, schema).reason());
        assertEquals(PreparedActionService.InvalidReason.SCHEMA_MISMATCH, validate(valid.replace("\"nodes\"", "\"unknown\""), false, schema).reason());
        assertEquals(PreparedActionService.InvalidReason.INVALID_JSON, validate("```json\n" + valid + "\n```", false, schema).reason());
        assertThrows(IllegalArgumentException.class, () -> new ActionOutputSchema(JSON.readTree("{\"$ref\":\"https://external/schema\"}")));
    }

    @Test
    public void handlesGraphSizedArraysWithoutRelaxingWritingSchemas() {
        ActionOutputSchema schema = new ActionOutputSchema(JSON.readTree("{\"type\":\"object\",\"properties\":{\"nodes\":{\"type\":\"array\",\"maxItems\":1000}}}"));
        String source = "{\"nodes\":[" + String.join(",", java.util.Collections.nCopies(1000, "1")) + "]}";
        assertNull(validate(source, false, schema).reason());
        assertEquals(PreparedActionService.InvalidReason.SCHEMA_MISMATCH, validate(source.replace("[1,", "[1,1,"), false, schema).reason());
    }

    @Test
    public void localRecursiveSchemasAreClosedAndNeverResolveExternalReferences() {
        ActionOutputSchema schema = new ActionOutputSchema(JSON.readTree("""
                {"$defs":{"node":{"type":"object","properties":{"topic":{"type":"string"},"children":{"type":"array","items":{"$ref":"#/$defs/node"}}},"required":["topic","children"],"additionalProperties":false}},
                 "oneOf":[{"type":"object","properties":{"root":{"$ref":"#/$defs/node"}},"required":["root"],"additionalProperties":false},
                          {"type":"object","properties":{"question":{"type":"string"}},"required":["question"],"additionalProperties":false}]}
                """));
        assertNull(validate("{\"root\":{\"topic\":\"主\",\"children\":[{\"topic\":\"子\",\"children\":[]}]}}", false, schema).reason());
        assertNull(validate("{\"question\":\"哪个场景\"}", false, schema).reason());
        assertNotNull(validate("{\"root\":{\"topic\":\"主\",\"children\":[{\"topic\":\"子\",\"children\":[],\"script\":\"x\"}]}}", false, schema).reason());
        assertThrows(IllegalArgumentException.class, () -> new ActionOutputSchema(JSON.readTree("{\"$ref\":\"file:///private/file\"}")));
    }

    private static PreparedActionResults.Checked validate(String source, boolean partial, ActionOutputSchema schema) {
        ChatMessage message = new ChatMessage("reply", ChatMessage.Role.ASSISTANT, List.of(new ChatMessage.Text(source)), List.of(), null);
        ModelResult result = new ModelResult("reply", new ModelResult.ModelIdentity("test", "test", null), List.of(message), ModelResult.FinishReason.STOP, true, null, Usage.unknown(), List.of());
        return PreparedActionResults.validate(result, partial, new DefinitionRef("schema", "registered-graph", "1"), 1000, null, schema);
    }
}
