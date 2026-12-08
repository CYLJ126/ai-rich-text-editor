package com.arte.app.diagnostics;

import com.arte.core.diagnostics.RequestObservation;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.core.LogEvent;
import org.apache.logging.log4j.core.Logger;
import org.apache.logging.log4j.core.appender.AbstractAppender;
import org.apache.logging.log4j.core.config.Property;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.r2dbc.autoconfigure.ProxyConnectionFactoryCustomizer;
import org.springframework.boot.r2dbc.autoconfigure.R2dbcAutoConfiguration;
import org.springframework.boot.r2dbc.autoconfigure.R2dbcProxyAutoConfiguration;
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.core.env.SimpleCommandLinePropertySource;
import org.springframework.r2dbc.core.DatabaseClient;
import tools.jackson.databind.json.JsonMapper;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 验证 SQL 日志的配置优先级、慢查询过滤和绑定参数脱敏。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/12/08 21:30 ✾
 */
class SqlQueryLogConfigurationTest {

    private static final String SQL = "SELECT CAST($1 AS INT) + CAST($2 AS INT)";
    private static final String PREFIX = "arte.observability.sql-log.";
    private static final Duration TIMEOUT = Duration.ofSeconds(5);
    private static final JsonMapper JSON = JsonMapper.builder().build();

    @TempDir
    Path temporaryDirectory;

    @Test
    void logsQueryWhenAppPropertiesEnablesItAndCommandLineCanDisableIt() throws Exception {
        var file = Files.writeString(temporaryDirectory.resolve("app.properties"), PREFIX + "enabled=true\n");
        var context = runner(file);

        try (var capture = new Capture()) {
            context.run(app -> {
                assertThat(app).hasNotFailed().hasSingleBean(ProxyConnectionFactoryCustomizer.class);
                var trace = new RequestObservation("POST", "/ai/test", null);
                var query = app.getBean(DatabaseClient.class).sql(SQL).bind(0, 7).bind(1, 13)
                        .map((row, metadata) -> row.get(0, Integer.class)).one();
                assertThat(trace.inContext(query).block(TIMEOUT)).isEqualTo(20);
                assertThat(capture.events).hasSize(1);
                var record = JSON.readTree(capture.events.getFirst());
                assertThat(record.path("status").asText()).isEqualTo("SUCCESS");
                assertThat(record.path("traceId").asText()).isEqualTo(trace.traceId);
                assertThat(record.path("proxyConnectionId").asText()).isNotBlank();
                assertThat(record.path("executeMs").asDouble()).isNotNegative();
                assertThat(Instant.parse(record.path("endedAt").asText()))
                        .isAfterOrEqualTo(Instant.parse(record.path("startedAt").asText()));
                var statement = record.path("statements").get(0);
                assertThat(statement.path("sql").asText()).isEqualTo(SQL);
                var parameters = statement.path("bindSets").get(0).path("parameters");
                assertThat(parameters.get(0).path("value").asText()).isEqualTo("<masked>");
                assertThat(parameters.get(1).path("value").asText()).isEqualTo("<masked>");
            });

            capture.events.clear();
            context.withInitializer(app -> app.getEnvironment().getPropertySources().addFirst(
                            new SimpleCommandLinePropertySource("--" + PREFIX + "enabled=false")))
                    .run(app -> {
                        assertThat(app).hasNotFailed().doesNotHaveBean("sqlQueryLogCustomizer");
                        selectOne(app.getBean(DatabaseClient.class));
                        assertThat(capture.events).isEmpty();
                    });
        }
    }

    @Test
    void commandLineEnablesLogsAndSlowThresholdStillKeepsErrors() throws Exception {
        var file = Files.writeString(temporaryDirectory.resolve("app.properties"), PREFIX + "enabled=false\n");
        try (var capture = new Capture()) {
            runner(file).withInitializer(app -> app.getEnvironment().getPropertySources().addFirst(
                            new SimpleCommandLinePropertySource("--" + PREFIX + "enabled=true",
                                    "--" + PREFIX + "slow-threshold=1h")))
                    .run(app -> {
                        assertThat(app).hasNotFailed().hasSingleBean(ProxyConnectionFactoryCustomizer.class);
                        var database = app.getBean(DatabaseClient.class);
                        selectOne(database);
                        assertThat(capture.events).isEmpty();

                        assertThatThrownBy(() -> database.sql("SELECT * FROM SQL_LOG_TEST_MISSING_TABLE")
                                .fetch().all().collectList().block(TIMEOUT)).isInstanceOf(RuntimeException.class);
                        assertThat(capture.events).hasSize(1);
                        var record = JSON.readTree(capture.events.getFirst());
                        assertThat(record.path("status").asText()).isEqualTo("ERROR");
                        assertThat(record.path("sqlState").asText()).isNotBlank();
                    });
        }
    }

    @Test
    void configuredParameterIsDisclosedOnlyForTheExactSqlTemplate() throws Exception {
        var file = Files.writeString(temporaryDirectory.resolve("app.properties"), PREFIX + "enabled=true\n"
                + PREFIX + "log-bind-values=true\n" + PREFIX + "bind-value-sql=" + SQL + "\n"
                + PREFIX + "bind-value-indexes=0\n");
        try (var capture = new Capture()) {
            runner(file).run(app -> {
                var database = app.getBean(DatabaseClient.class);
                for (String sql : List.of(SQL, SQL + " + 0")) {
                    assertThat(database.sql(sql).bind(0, 7).bind(1, 13)
                            .map((row, metadata) -> row.get(0, Integer.class)).one().block(TIMEOUT)).isEqualTo(20);
                }

                assertThat(capture.events).hasSize(2);
                var allowed = JSON.readTree(capture.events.get(0))
                        .at("/statements/0/bindSets/0/parameters");
                assertThat(allowed.get(0).path("value").asInt()).isEqualTo(7);
                assertThat(allowed.get(1).path("value").asText()).isEqualTo("<masked>");
                assertThat(JSON.readTree(capture.events.get(1))
                        .at("/statements/0/bindSets/0/parameters/0/value").asText()).isEqualTo("<masked>");
            });
        }
    }

    private ApplicationContextRunner runner(Path config) {
        return new ApplicationContextRunner()
                .withInitializer(new ConfigDataApplicationContextInitializer())
                .withConfiguration(AutoConfigurations.of(R2dbcAutoConfiguration.class, R2dbcProxyAutoConfiguration.class))
                .withUserConfiguration(SqlQueryLogConfiguration.class)
                .withPropertyValues("spring.config.location=" + config.toUri(), "spring.r2dbc.url=r2dbc:h2:mem:///"
                        + UUID.randomUUID(), "spring.r2dbc.username=sa", "spring.r2dbc.pool.initial-size=0");
    }

    private void selectOne(DatabaseClient database) {
        assertThat(database.sql("SELECT 1").map((row, metadata) -> row.get(0, Integer.class))
                .one().block(TIMEOUT)).isEqualTo(1);
    }

    private static final class Capture extends AbstractAppender implements AutoCloseable {
        final List<String> events = new CopyOnWriteArrayList<>();
        private final Logger logger = (Logger) LogManager.getLogger(SqlQueryLog.class);

        Capture() {
            super("sql-test-capture", null, null, false, Property.EMPTY_ARRAY);
            start();
            logger.addAppender(this);
        }

        @Override
        public void append(LogEvent event) {
            events.add(event.getMessage().getFormattedMessage());
        }

        @Override
        public void close() {
            logger.removeAppender(this);
            stop();
        }
    }
}
