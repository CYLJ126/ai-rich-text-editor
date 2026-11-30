package com.arte.app.platform.fixture;

import com.arte.article.infrastructure.ArticleSql;
import io.r2dbc.spi.Readable;
import io.r2dbc.spi.RowMetadata;
import org.springframework.core.convert.support.DefaultConversionService;
import org.springframework.r2dbc.core.ColumnMapRowMapper;
import org.springframework.r2dbc.core.DatabaseClient;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;

import static com.arte.app.platform.fixture.FixtureDatabase.WAIT;

/**
 * Binds test seed and verification SQL to the fixture's current R2DBC connection.
 */
public final class FixtureSql implements ArticleSql {
    private final FixtureDatabase database;

    public FixtureSql(FixtureDatabase database) {
        this.database = database;
    }

    public int update(String statement, Object... args) {
        return updated(positional(statement, args));
    }

    public int update(String statement, Map<String, ?> args) {
        return updated(named(statement, args));
    }

    public void execute(String statement) {
        positional(statement, new Object[0]).then().block(WAIT);
    }

    public <T> List<T> query(String statement, RowMapper<T> mapper, Object... args) {
        return select(positional(statement, args), mapper);
    }

    public <T> List<T> query(String statement, Map<String, ?> args, RowMapper<T> mapper) {
        return select(named(statement, args), mapper);
    }

    public List<Map<String, Object>> queryForList(String statement, Object... args) {
        return query(statement, mapping(ColumnMapRowMapper.INSTANCE), args);
    }

    public <T> List<T> queryForList(String statement, Map<String, ?> args, Class<T> type) {
        return query(statement, args, (row, index) -> row.getObject(1, type));
    }

    public void forEachRow(String statement, Consumer<ArticleSql.Row> action, Object... args) {
        query(statement, (row, index) -> {
            action.accept(row);
            return Boolean.TRUE;
        }, args);
    }

    public static <T> RowMapper<T> mapping(Function<Readable, T> mapper) {
        return (row, index) -> mapper.apply(((SqlRow) row).raw());
    }

    public static <T> RowMapper<T> mapping(BiFunction<io.r2dbc.spi.Row, RowMetadata, T> mapper) {
        return (row, index) -> {
            var nativeRow = ((SqlRow) row).raw();
            return mapper.apply(nativeRow, nativeRow.getMetadata());
        };
    }

    private static int updated(DatabaseClient.GenericExecuteSpec sql) {
        return Math.toIntExact(sql.fetch().rowsUpdated().blockOptional(WAIT).orElse(0L));
    }

    private static <T> List<T> select(DatabaseClient.GenericExecuteSpec sql, RowMapper<T> mapper) {
        var index = new AtomicInteger();
        return sql.map((row, metadata) -> Optional.ofNullable(mapper.map(new SqlRow(row), index.getAndIncrement())))
                .all().collectList().block(WAIT).stream().map(value -> value.orElse(null)).toList();
    }

    private DatabaseClient.GenericExecuteSpec positional(String statement, Object[] args) {
        database.record(statement);
        var sql = database.currentClient().sql(statement);
        for (int index = 0; index < args.length; index++) {
            Object value = normalize(args[index]);
            sql = value == null ? sql.bindNull(index, String.class) : sql.bind(index, value);
        }
        return sql;
    }

    private DatabaseClient.GenericExecuteSpec named(String statement, Map<String, ?> args) {
        database.record(statement);
        var sql = database.currentClient().sql(statement);
        for (var entry : args.entrySet()) {
            Object value = normalize(entry.getValue());
            sql = value == null ? sql.bindNull(entry.getKey(), String.class) : sql.bind(entry.getKey(), value);
        }
        return sql;
    }

    private static Object normalize(Object value) {
        return value instanceof Instant instant ? LocalDateTime.ofInstant(instant, ZoneOffset.UTC) : value;
    }

    private record SqlRow(io.r2dbc.spi.Row raw) implements ArticleSql.Row {
        @Override
        public <T> T getObject(int position, Class<T> type) {
            return convert(raw.get(position - 1), type, () -> raw.get(position - 1, type));
        }

        @Override
        public <T> T getObject(String name, Class<T> type) {
            return convert(raw.get(name), type, () -> raw.get(name, type));
        }

        @Override
        public Instant instant(String name) {
            return timestamp(raw.get(name));
        }

        @Override
        public Instant instant(int position) {
            return timestamp(raw.get(position - 1));
        }

        private static Instant timestamp(Object value) {
            return switch (value) {
                case null -> null;
                case LocalDateTime local -> local.toInstant(ZoneOffset.UTC);
                case OffsetDateTime offset -> offset.toInstant();
                case Instant instant -> instant;
                default ->
                        throw new IllegalArgumentException("Unexpected timestamp type " + value.getClass().getName());
            };
        }

        private static <T> T convert(Object value, Class<T> type, Supplier<T> typedRead) {
            if (value == null || type.isInstance(value)) return type.cast(value);
            if (value instanceof Number && (type == String.class || Number.class.isAssignableFrom(type))) {
                return DefaultConversionService.getSharedInstance().convert(value, type);
            }
            return typedRead.get();
        }
    }
}
