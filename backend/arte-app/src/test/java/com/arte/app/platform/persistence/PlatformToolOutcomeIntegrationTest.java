package com.arte.app.platform.persistence;

import com.arte.ai.application.tool.outcome.ToolOutcomeWorker;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;

class PlatformToolOutcomeIntegrationTest {
    @Test
    void manualDispatchDoesNotStartTheOutcomeWorkerOrRequireOutcomeTables() throws Exception {
        try (var r = new ToolAcceptanceRig()) {
            r.database.execute("DROP TABLE arte_ai_tool_outcome_review_command");
            r.database.execute("DROP TABLE arte_ai_tool_outcome_review");
            r.database.execute("DROP TABLE arte_ai_tool_outcome_evidence");
            r.database.execute("DROP TABLE arte_ai_tool_outcome_check");
            r.database.execute("DROP TABLE arte_ai_tool_outcome_scan");
            r.context().run(c -> {
                assertNull(c.getStartupFailure());
                assertFalse(c.getBean(ToolOutcomeWorker.class).isRunning());
            });
        }
    }
}
