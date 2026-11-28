package com.arte.app.platform.persistence;

import io.r2dbc.h2.H2ConnectionConfiguration;
import io.r2dbc.h2.H2ConnectionFactory;
import io.r2dbc.spi.Connection;
import io.r2dbc.spi.ConnectionFactories;
import io.r2dbc.spi.ConnectionFactory;
import io.r2dbc.spi.ConnectionFactoryMetadata;
import io.r2dbc.spi.ConnectionFactoryOptions;
import org.h2.jdbcx.JdbcDataSource;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.r2dbc.connection.R2dbcTransactionManager;
import org.springframework.r2dbc.core.DatabaseClient;
import reactor.core.publisher.Mono;

import javax.sql.DataSource;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;

/** Connects R2DBC to the isolated test database used by both test fixtures. */
public record AiR2dbcTestDatabase(DatabaseClient client, R2dbcPublicTransactionRunner transactions) {
    public static AiR2dbcTestDatabase connect(DataSource source) {
        ConnectionFactory connections = switch (source) {
            case JdbcDataSource h2 -> h2(h2.getURL().substring("jdbc:h2:".length()), h2.getUser(), h2.getPassword());
            case DriverManagerDataSource jdbc when jdbc.getUrl().startsWith("jdbc:h2:") ->
                    h2(jdbc.getUrl().substring("jdbc:h2:".length()), jdbc.getUsername(), jdbc.getPassword());
            case DriverManagerDataSource mysql -> ConnectionFactories.get(ConnectionFactoryOptions
                    .parse("r2dbc:" + mysql.getUrl().substring("jdbc:".length())).mutate()
                    .option(ConnectionFactoryOptions.USER, mysql.getUsername())
                    .option(ConnectionFactoryOptions.PASSWORD, mysql.getPassword()).build());
            default -> throw new IllegalArgumentException("Unsupported AI test database");
        };
        return connect(connections);
    }

    public static AiR2dbcTestDatabase connect(ConnectionFactory connections) {
        return new AiR2dbcTestDatabase(DatabaseClient.create(connections),
                new R2dbcPublicTransactionRunner(new R2dbcTransactionManager(connections), 10));
    }

    static ConnectionFactory h2(String url, String user, String password) {
        var source = new H2ConnectionFactory(H2ConnectionConfiguration.builder().url(url).username(user).password(password).build());
        return new ConnectionFactory() {
            @Override
            public Mono<Connection> create() {
                return source.create().map(connection -> (Connection) Proxy.newProxyInstance(
                        Connection.class.getClassLoader(), new Class<?>[]{Connection.class}, (proxy, method, args) -> {
                            if (method.getName().equals("createStatement")
                                    && args[0].equals("SELECT TIMESTAMPDIFF(MICROSECOND, '1970-01-01 00:00:00', UTC_TIMESTAMP(3)) DIV 1000")) {
                                // H2 supplies the same database epoch time without MySQL's UTC_TIMESTAMP and DIV syntax.
                                return connection.createStatement("SELECT CAST(EXTRACT(EPOCH FROM CURRENT_TIMESTAMP(3)) * 1000 AS BIGINT)");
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
