package com.arte.article.infrastructure;

import io.r2dbc.h2.H2ConnectionConfiguration;
import io.r2dbc.h2.H2ConnectionFactory;
import io.r2dbc.spi.Connection;
import org.springframework.core.io.Resource;
import org.springframework.r2dbc.connection.SingleConnectionFactory;
import org.springframework.r2dbc.connection.init.ResourceDatabasePopulator;
import org.springframework.r2dbc.core.DatabaseClient;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

/**
 * In-memory article test session with an explicit R2DBC transaction boundary.
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/30 21:22 ✾
 */
public final class ArticleTestSql implements ArticleSql, AutoCloseable {

    private static final Duration WAIT = Duration.ofSeconds(10);
    private final Connection connection;
    private final DatabaseClient sql;
    private boolean transactionActive;

    private ArticleTestSql(Connection connection, H2ConnectionFactory factory) {
        this.connection = connection;
        this.sql = DatabaseClient.create(new SingleConnectionFactory(connection, factory.getMetadata(), true));
    }

    public static ArticleTestSql open() {
        var h2 = new H2ConnectionFactory(H2ConnectionConfiguration.builder()
                .url("mem:" + UUID.randomUUID() + ";MODE=MySQL").username("sa").password("").build());
        return new ArticleTestSql(Objects.requireNonNull(h2.create().block(WAIT)), h2);
    }

    public void install(Resource script) {
        new ResourceDatabasePopulator(script).populate(connection).block(WAIT);
    }

    public <T> T required(Supplier<T> work) {
        if (transactionActive) return work.get();
        Mono.from(connection.beginTransaction()).block(WAIT);
        transactionActive = true;
        try {
            var value = work.get();
            Mono.from(connection.commitTransaction()).block(WAIT);
            return value;
        } catch (RuntimeException | Error failure) {
            try {
                Mono.from(connection.rollbackTransaction()).block(WAIT);
            } catch (RuntimeException rollback) {
                failure.addSuppressed(rollback);
            }
            throw failure;
        } finally {
            transactionActive = false;
        }
    }

    public void execute(String statement) {
        sql.sql(statement).then().block(WAIT);
    }

    @Override
    public int update(String statement, Object... args) {
        return Math.toIntExact(bind(statement, args).fetch().rowsUpdated().blockOptional(WAIT).orElse(0L));
    }

    @Override
    public List<Map<String, Object>> queryForList(String statement, Object... args) {
        return bind(statement, args).fetch().all().collectList().block(WAIT);
    }

    @Override
    public <T> List<T> query(String statement, RowMapper<T> mapper, Object... args) {
        var index = new AtomicInteger();
        return bind(statement, args).map((row, metadata) -> Optional.ofNullable(mapper.map(new TestRow(row), index.getAndIncrement())))
                .all().collectList().block(WAIT).stream().map(value -> value.orElse(null)).toList();
    }

    private DatabaseClient.GenericExecuteSpec bind(String statement, Object[] args) {
        var bound = sql.sql(statement);
        for (int index = 0; index < args.length; index++) {
            Object value = args[index];
            if (value instanceof Instant instant) value = LocalDateTime.ofInstant(instant, ZoneOffset.UTC);
            bound = value == null ? bound.bindNull(index, String.class) : bound.bind(index, value);
        }
        return bound;
    }

    @Override
    public void close() {
        Mono.from(connection.close()).block(WAIT);
    }

    private record TestRow(io.r2dbc.spi.Row row) implements Row {
        @Override
        public <T> T getObject(int position, Class<T> type) {
            return row.get(position - 1, type);
        }

        @Override
        public <T> T getObject(String name, Class<T> type) {
            return row.get(name, type);
        }
    }
}
