package com.arte.app.platform.fixture;

import com.arte.app.platform.persistence.AiR2dbcTestDatabase;
import io.r2dbc.spi.Connection;
import io.r2dbc.spi.ConnectionFactory;
import org.springframework.core.io.Resource;
import org.springframework.r2dbc.connection.SingleConnectionFactory;
import org.springframework.r2dbc.connection.init.ResourceDatabasePopulator;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.util.Objects;
import java.util.function.Consumer;

/**
 * R2DBC connection ownership for synchronous integration test contracts.
 */
public final class FixtureDatabase {
    public static final Duration WAIT = Duration.ofSeconds(30);
    private final ConnectionFactory factory;
    private final DatabaseClient client;
    private final Object transactionKey;
    private final Consumer<String> statements;
    private final Runnable committed;

    public FixtureDatabase(ConnectionFactory factory) {
        this(factory, new Object(), ignored -> {
        }, () -> {
        });
    }

    private FixtureDatabase(ConnectionFactory factory, Object transactionKey, Consumer<String> statements, Runnable committed) {
        this.factory = Objects.requireNonNull(factory);
        this.client = DatabaseClient.create(factory);
        this.transactionKey = transactionKey;
        this.statements = statements;
        this.committed = committed;
    }

    public static FixtureDatabase forSchema(String schema, String adminUrl, String password) {
        return new FixtureDatabase(AiR2dbcTestDatabase.forSchema(schema, adminUrl, password).client().getConnectionFactory());
    }

    public static FixtureDatabase mysql(String url, String username, String password) {
        return new FixtureDatabase(AiR2dbcTestDatabase.mysql(url, username, password));
    }

    public boolean mysql() {
        return factory.getMetadata().getName().equalsIgnoreCase("MySQL");
    }

    public FixtureDatabase observe(Consumer<String> statements, Runnable commits) {
        return new FixtureDatabase(factory, transactionKey, statements, commits);
    }

    public FixtureDatabase independentSession() {
        return new FixtureDatabase(factory);
    }

    public Object transactionKey() {
        return transactionKey;
    }

    public boolean transactionActive() {
        return TransactionSynchronizationManager.isActualTransactionActive() && transaction() != null;
    }

    TransactionState transaction() {
        return (TransactionState) TransactionSynchronizationManager.getResource(transactionKey);
    }

    void record(String statement) {
        statements.accept(statement);
    }

    void committed() {
        committed.run();
    }

    public DatabaseClient currentClient() {
        var transaction = transaction();
        if (transaction == null) return client;
        return DatabaseClient.create(new SingleConnectionFactory(transaction.connection, factory.getMetadata(), true));
    }

    Connection open() {
        return Objects.requireNonNull(Mono.from(factory.create()).block(WAIT));
    }

    public Session session() {
        return new Session(open());
    }

    public static final class Session implements AutoCloseable {
        private final Connection connection;

        private Session(Connection connection) {
            this.connection = connection;
        }

        public void install(Resource script) {
            new ResourceDatabasePopulator(script).populate(connection).block(WAIT);
        }

        @Override
        public void close() {
            Mono.from(connection.close()).block(WAIT);
        }
    }

    static final class TransactionState {
        Connection connection;
        boolean rollbackOnly;
    }
}
