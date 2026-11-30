import io.r2dbc.spi.Connection;
import io.r2dbc.spi.ConnectionFactories;
import io.r2dbc.spi.ConnectionFactoryOptions;
import io.r2dbc.spi.Row;
import io.r2dbc.spi.Statement;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.function.Function;

/** Owns the single MySQL session used by a probe. */
final class MysqlProbeConnection implements AutoCloseable {
    private static final Duration WAIT = Duration.ofSeconds(8);
    private final Connection connection;

    private MysqlProbeConnection(Connection connection) {
        this.connection = connection;
    }

    static MysqlProbeConnection open(String url, String user, String password) {
        if (url == null || !url.startsWith("r2dbc:mysql://")) {
            throw new IllegalArgumentException("Expected a MySQL R2DBC URL");
        }
        var options = ConnectionFactoryOptions.parse(url).mutate()
                .option(ConnectionFactoryOptions.USER, user)
                .option(ConnectionFactoryOptions.PASSWORD, password)
                .option(ConnectionFactoryOptions.CONNECT_TIMEOUT, WAIT).build();
        var connection = Mono.from(ConnectionFactories.get(options).create()).block(WAIT);
        return new MysqlProbeConnection(Objects.requireNonNull(connection));
    }

    <T> List<T> query(String sql, Function<Row, T> mapper, Object... args) {
        return Flux.from(bind(connection.createStatement(sql), args).execute())
                .concatMap(result -> result.map((row, metadata) -> mapper.apply(row)))
                .collectList().block(WAIT);
    }

    void consume(String sql, Object... args) {
        Flux.from(bind(connection.createStatement(sql), args).execute())
                .concatMap(result -> result.map((row, metadata) -> Boolean.TRUE))
                .then().block(WAIT);
    }

    void execute(String sql) {
        execute(connection.createStatement(sql));
    }

    void batch(String sql, List<Object[]> values) {
        var statement = connection.createStatement(sql);
        for (int index = 0; index < values.size(); index++) {
            if (index > 0) statement.add();
            bind(statement, values.get(index));
        }
        execute(statement);
    }

    private static void execute(Statement statement) {
        Flux.from(statement.execute()).concatMap(result -> result.getRowsUpdated()).then().block(WAIT);
    }

    private static Statement bind(Statement statement, Object[] args) {
        for (int index = 0; index < args.length; index++) {
            statement.bind(index, args[index]);
        }
        return statement;
    }

    @Override
    public void close() {
        Mono.from(connection.close()).block(WAIT);
    }
}
