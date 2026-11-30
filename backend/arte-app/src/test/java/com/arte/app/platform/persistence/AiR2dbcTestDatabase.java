package com.arte.app.platform.persistence;

import io.r2dbc.h2.H2ConnectionConfiguration;
import io.r2dbc.h2.H2ConnectionFactory;
import io.r2dbc.pool.ConnectionPool;
import io.r2dbc.pool.ConnectionPoolConfiguration;
import io.r2dbc.spi.*;
import org.springframework.r2dbc.connection.R2dbcTransactionManager;
import org.springframework.r2dbc.core.DatabaseClient;
import reactor.core.publisher.Mono;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.time.Duration;

/** Connects R2DBC to the isolated test database used by both test fixtures. */
public record AiR2dbcTestDatabase(DatabaseClient client, R2dbcPublicTransactionRunner transactions) {
    private static final Duration WAIT = Duration.ofSeconds(10);

    public DatabaseClient.GenericExecuteSpec sql(String sql, Object... args) {
        var statement = client.sql(sql);
        for (int index = 0; index < args.length; index++) {
            statement = statement.bind(index, args[index]);
        }
        return statement;
    }

    public void execute(String statement, Object... args) {
        sql(statement, args).then().block(WAIT);
    }

    public <T> T scalar(String statement, Class<T> type, Object... args) {
        return sql(statement, args).mapValue(type).one().block(WAIT);
    }

    static AiR2dbcTestDatabase forSchema(String schema, String mysqlAdminUrl, String password) {
        if (mysqlAdminUrl == null)
            return connect(h2("mem:" + schema + ";MODE=MySQL;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=5000", "sa", ""));
        String schemaUrl = mysqlAdminUrl.replaceFirst("/mysql(?=\\?|$)", "/" + schema);
        if (schemaUrl.equals(mysqlAdminUrl))
            throw new IllegalArgumentException("The test MySQL URL must select the mysql admin schema");
        return connect(mysql(schemaUrl, "root", password));
    }

    public static ConnectionFactory mysql(String url, String user, String password) {
        String reactiveUrl = url.startsWith("jdbc:") ? "r2dbc:" + url.substring("jdbc:".length()) : url;
        return ConnectionFactories.get(ConnectionFactoryOptions.parse(reactiveUrl)
                .mutate().option(ConnectionFactoryOptions.USER, user).option(ConnectionFactoryOptions.PASSWORD, password).build());
    }

    public static ConnectionPool mysqlPool(String url, String user, String password, int maxSize) {
        return new ConnectionPool(ConnectionPoolConfiguration.builder(mysql(url, user, password))
                .initialSize(2).maxSize(maxSize).maxAcquireTime(Duration.ofSeconds(5)).build());
    }

    public static AiR2dbcTestDatabase connect(ConnectionFactory connections) {
        return new AiR2dbcTestDatabase(DatabaseClient.create(connections),
                new R2dbcPublicTransactionRunner(new R2dbcTransactionManager(connections), 10));
    }

    public static ConnectionFactory h2(String url, String user, String password) {
        var source = new H2ConnectionFactory(H2ConnectionConfiguration.builder().url(url).username(user).password(password).build());
        return new ConnectionFactory() {
            @Override
            public Mono<Connection> create() {
                return source.create().map(connection -> (Connection) Proxy.newProxyInstance(
                        Connection.class.getClassLoader(), new Class<?>[]{Connection.class}, (proxy, method, args) -> {
                            if (method.getName().equals("createStatement") && args[0].equals("SELECT CURRENT_TIMESTAMP(6)")) {
                                // MySQL's CURRENT_TIMESTAMP reads as a local date/time. H2 preserves an offset unless LOCALTIMESTAMP is used.
                                return connection.createStatement("SELECT LOCALTIMESTAMP(6)");
                            }
                            if (method.getName().equals("createStatement")
                                    && args[0].equals("SELECT TIMESTAMPDIFF(MICROSECOND, '1970-01-01 00:00:00', UTC_TIMESTAMP(3)) DIV 1000")) {
                                // H2 supplies the same database epoch time without MySQL's UTC_TIMESTAMP and DIV syntax.
                                return connection.createStatement("SELECT CAST(EXTRACT(EPOCH FROM CURRENT_TIMESTAMP(3)) * 1000 AS BIGINT)");
                            }
                            if (method.getName().equals("createStatement") && args[0] instanceof String sql
                                    && sql.contains("CAST(CAST(UNIX_TIMESTAMP(CURRENT_TIMESTAMP(3)) AS DECIMAL(20,3)) * 1000 AS SIGNED)")) {
                                return connection.createStatement(sql.replace(
                                        "CAST(CAST(UNIX_TIMESTAMP(CURRENT_TIMESTAMP(3)) AS DECIMAL(20,3)) * 1000 AS SIGNED)",
                                        "CAST(EXTRACT(EPOCH FROM CURRENT_TIMESTAMP(3)) * 1000 AS BIGINT)"));
                            }
                            try {
                                return method.invoke(connection, args);
                            } catch (InvocationTargetException failure) {
                                throw failure.getCause();
                            }
                        }));
            }

            @Override
            public ConnectionFactoryMetadata getMetadata() {
                return source.getMetadata();
            }
        };
    }
}
