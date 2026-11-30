package com.arte.ai.tool.execution;

import com.arte.ai.web.ConversationExceptionHandler;
import com.arte.core.enums.ResultCodeEnum;
import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.core.LogEvent;
import org.apache.logging.log4j.core.Logger;
import org.apache.logging.log4j.core.appender.AbstractAppender;
import org.apache.logging.log4j.core.config.Property;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import org.springframework.transaction.CannotCreateTransactionException;

import java.io.PrintWriter;
import java.io.StringWriter;
import java.util.*;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 捕获真实日志事件，验证诊断字段、脱敏栈及执行语义；不连接供应商或业务库。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/10/6 21:38 ✾
 */
public class FailureDiagnosticsTest {

    static final class Capture implements AutoCloseable {
        final List<LogEvent> events = new CopyOnWriteArrayList<>();
        final Map<Logger, Level> levels = new HashMap<>();
        final AbstractAppender appender = new AbstractAppender("failure-diagnostics-" + UUID.randomUUID(), null, null, false, Property.EMPTY_ARRAY) {
            public void append(LogEvent event) {
                events.add(event.toImmutable());
            }
        };

        Capture(Class<?>... types) {
            appender.start();
            for (var type : types) {
                var logger = (Logger) LogManager.getLogger(type);
                levels.put(logger, logger.getLevel());
                logger.addAppender(appender);
                logger.setLevel(Level.WARN);
            }
        }

        LogEvent find(String marker) {
            return events.stream().filter(e -> e.getMessage().getFormattedMessage().contains(marker)).findFirst().orElseThrow();
        }

        public void close() {
            levels.forEach((logger, level) -> {
                logger.removeAppender(appender);
                logger.setLevel(level);
            });
            appender.stop();
        }
    }

    static String rendered(LogEvent event) {
        var out = new StringWriter();
        out.append(event.getMessage().getFormattedMessage());
        if (event.getThrown() != null) event.getThrown().printStackTrace(new PrintWriter(out));
        return out.toString();
    }

    @Test
    public void httpUnexpectedFailureHasSafeCauseFramesAndExpectedRejectionHasNoStack() {
        try (var logs = new Capture(ConversationExceptionHandler.class)) {
            var request = org.springframework.mock.web.server.MockServerWebExchange.from(
                    org.springframework.mock.http.server.reactive.MockServerHttpRequest.post("/arte/ai/tool-chat/submitToolChat")
                            .header("Authorization", "Bearer private-header").body("private-body"));
            var handler = new ConversationExceptionHandler();
            var failure = new IllegalStateException("private-model", new io.r2dbc.spi.R2dbcNonTransientResourceException("private-sql", "08006", 11));
            assertEquals(500, handler.handle(failure, request, Locale.US).getStatusCode().value());
            var event = logs.find("AI HTTP failure");
            assertEquals(Level.ERROR, event.getLevel());
            assertNotNull(event.getThrown());
            assertTrue(rendered(event).contains("io.r2dbc.spi.R2dbcNonTransientResourceException"));
            assertTrue(rendered(event).contains("sqlState=08006"));
            assertTrue(rendered(event).contains("FailureDiagnosticsTest.java"));
            assertFalse(rendered(event).contains("private-"));
            assertEquals(400, handler.handle(new IllegalArgumentException("private-invalid"), request, Locale.US).getStatusCode().value());
            assertNull(logs.find("AI HTTP rejected").getThrown());
        }
    }

    @Test
    void invocationStatusReportsUnavailableDatabaseWithoutChangingUnexpectedErrors() {
        var request = MockServerWebExchange.from(MockServerHttpRequest.post("/arte/ai/invocation/getInvocationStatus"));
        var handler = new ConversationExceptionHandler();
        for (var failure : List.of(new DataAccessResourceFailureException("Connection closed"),
                new CannotCreateTransactionException("Could not open transaction"))) {
            var response = handler.handle(failure, request, Locale.US);
            assertEquals(503, response.getStatusCode().value());
            assertEquals(ResultCodeEnum.SYSTEM_EXCEPTION.getCode(), response.getBody().getCode());
        }
        assertEquals(500, handler.handle(new IllegalStateException("Unexpected state"), request, Locale.US)
                .getStatusCode().value());
    }

}
