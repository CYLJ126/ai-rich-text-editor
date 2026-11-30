package com.arte.app.platform.fixture;

import io.r2dbc.spi.IsolationLevel;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.AbstractPlatformTransactionManager;
import org.springframework.transaction.support.DefaultTransactionStatus;
import org.springframework.transaction.support.SmartTransactionObject;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import reactor.core.publisher.Mono;

import java.time.Duration;

import static com.arte.app.platform.fixture.FixtureDatabase.WAIT;

/**
 * Runs retained imperative test use cases against an actual R2DBC transaction.
 */
public final class FixtureTransactionManager extends AbstractPlatformTransactionManager {
    private final FixtureDatabase database;

    public FixtureTransactionManager(FixtureDatabase database) {
        this.database = database;
    }

    public boolean owns(FixtureDatabase source) {
        return database.transactionKey() == source.transactionKey();
    }

    private static final class Transaction implements SmartTransactionObject {
        private FixtureDatabase.TransactionState state;

        Transaction(FixtureDatabase.TransactionState state) {
            this.state = state;
        }

        @Override
        public boolean isRollbackOnly() {
            return state != null && state.rollbackOnly;
        }
    }

    @Override
    protected Object doGetTransaction() {
        return new Transaction(database.transaction());
    }

    @Override
    protected boolean isExistingTransaction(Object transaction) {
        return ((Transaction) transaction).state != null;
    }

    @Override
    protected void doBegin(Object transaction, TransactionDefinition definition) {
        var current = (Transaction) transaction;
        var state = new FixtureDatabase.TransactionState();
        state.connection = database.open();
        try {
            if (definition.getTimeout() != TransactionDefinition.TIMEOUT_DEFAULT) {
                Mono.from(state.connection.setStatementTimeout(Duration.ofSeconds(definition.getTimeout()))).block(WAIT);
            }
            Mono.from(state.connection.beginTransaction(databaseDefinition(definition))).block(WAIT);
            TransactionSynchronizationManager.bindResource(database.transactionKey(), state);
            current.state = state;
        } catch (RuntimeException failure) {
            try {
                Mono.from(state.connection.close()).block(WAIT);
            } catch (RuntimeException cleanup) {
                failure.addSuppressed(cleanup);
            }
            throw new CannotCreateTransactionException("Cannot open R2DBC fixture transaction", failure);
        }
    }

    private static io.r2dbc.spi.TransactionDefinition databaseDefinition(TransactionDefinition definition) {
        return new io.r2dbc.spi.TransactionDefinition() {
            @Override
            public <T> T getAttribute(io.r2dbc.spi.Option<T> option) {
                Object value = null;
                if (option.equals(READ_ONLY)) {
                    value = definition.isReadOnly();
                } else if (option.equals(ISOLATION_LEVEL)
                        && definition.getIsolationLevel() == TransactionDefinition.ISOLATION_REPEATABLE_READ) {
                    value = IsolationLevel.REPEATABLE_READ;
                }
                return option.cast(value);
            }
        };
    }

    @Override
    protected void doCommit(DefaultTransactionStatus status) {
        Mono.from(((Transaction) status.getTransaction()).state.connection.commitTransaction()).block(WAIT);
        database.committed();
    }

    @Override
    protected void doRollback(DefaultTransactionStatus status) {
        Mono.from(((Transaction) status.getTransaction()).state.connection.rollbackTransaction()).block(WAIT);
    }

    @Override
    protected void doSetRollbackOnly(DefaultTransactionStatus status) {
        ((Transaction) status.getTransaction()).state.rollbackOnly = true;
    }

    @Override
    protected Object doSuspend(Object transaction) {
        ((Transaction) transaction).state = null;
        return TransactionSynchronizationManager.unbindResource(database.transactionKey());
    }

    @Override
    protected void doResume(Object transaction, Object suspended) {
        TransactionSynchronizationManager.bindResource(database.transactionKey(), suspended);
    }

    @Override
    protected void doCleanupAfterCompletion(Object transaction) {
        TransactionSynchronizationManager.unbindResource(database.transactionKey());
        Mono.from(((Transaction) transaction).state.connection.close()).block(WAIT);
    }

    public void markRollbackOnly() {
        var active = database.transaction();
        if (active == null) throw new IllegalStateException("Fixture transaction required");
        active.rollbackOnly = true;
    }
}
