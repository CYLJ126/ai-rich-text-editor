package com.arte.app.platform.persistence;

import com.arte.ai.application.tool.outcome.ToolOutcomeWorker;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PlatformToolOutcomeIntegrationTest extends ToolWriteAcceptanceRig {
    @Test
    void defaultOffDoesNotInstallWorkerOrRequireOutcomeTables() throws Exception {
        try (var r = new ToolAcceptanceRig()) {
            r.base.f.jdbc.execute("DROP TABLE arte_ai_tool_outcome_review_command");
            r.base.f.jdbc.execute("DROP TABLE arte_ai_tool_outcome_review");
            r.base.f.jdbc.execute("DROP TABLE arte_ai_tool_outcome_evidence");
            r.base.f.jdbc.execute("DROP TABLE arte_ai_tool_outcome_check");
            r.base.f.jdbc.execute("DROP TABLE arte_ai_tool_outcome_scan");
            context(r, Fault.LOSE_RESULT).run(c -> {
                assertNull(c.getStartupFailure());
                assertTrue(c.getBeansOfType(ToolOutcomeWorker.class).isEmpty());
                var client = r.client(c);
                var p = submit(r, client, publish(r, c, client), "0", "Old behavior");
                approve(r, client, p);
                run(c);
                assertEquals("UNKNOWN", status(r, client, p.id()).get("state").asString());
                assertEquals(1, version(r));
            });
        }
    }
}
