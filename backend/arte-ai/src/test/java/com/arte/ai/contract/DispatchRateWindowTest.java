package com.arte.ai.contract;

import com.arte.ai.spi.persistence.DispatchLimitStore.Decision;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DispatchRateWindowTest {
    @Test
    void exhaustedFixedWindowCannotBeRetriedAtOrAfterTheTaskDeadline() {
        var nextWindow = Instant.parse("2026-12-09T00:01:00Z");
        var denied = new Decision(false, Duration.ofSeconds(40), nextWindow);
        assertTrue(denied.rateWindowReaches(nextWindow.minusMillis(1)));
        assertTrue(denied.rateWindowReaches(nextWindow));
        assertFalse(denied.rateWindowReaches(nextWindow.plusMillis(1)));
    }

    @Test
    void concurrencyBackoffIsNotEvidenceOfAnExhaustedFixedWindow() {
        var delayed = new Decision(false, Duration.ofMillis(250));
        assertFalse(delayed.rateWindowReaches(Instant.parse("2026-12-09T00:00:00Z")));
    }
}
