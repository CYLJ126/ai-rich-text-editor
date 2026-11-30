package com.arte.app.platform.persistence;

import com.arte.app.platform.fixture.FixtureDatabase;
import com.arte.app.platform.fixture.FixtureTransactionManager;
import com.arte.core.spi.platform.SynchronousTransactionRunner;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.function.Supplier;

/**
 * 同步业务契约测试的 R2DBC 事务入口。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/10/10 16:03 ✾
 */
public final class FixtureTransactionRunner implements SynchronousTransactionRunner {

    private final FixtureDatabase source;
    private final FixtureTransactionManager manager;
    private final TransactionTemplate template;
    private final TransactionTemplate readTemplate;

    private record StateKey(Object database) {
    }

    private final Object stateKey;

    public FixtureTransactionRunner(
            FixtureDatabase source, PlatformTransactionManager manager, int timeoutSeconds) {
        if (!(manager instanceof FixtureTransactionManager fixtureManager)
                || !fixtureManager.owns(source))
            throw new IllegalArgumentException(
                    "Platform transaction manager must own platformFixtureDatabase");
        this.source = source;
        this.manager = fixtureManager;
        this.stateKey = new StateKey(source.transactionKey());
        template = new TransactionTemplate(manager);
        template.setTimeout(timeoutSeconds);
        readTemplate = new TransactionTemplate(manager);
        readTemplate.setTimeout(timeoutSeconds);
        readTemplate.setReadOnly(true);
        readTemplate.setIsolationLevel(org.springframework.transaction.TransactionDefinition.ISOLATION_REPEATABLE_READ);
    }

    @Override
    public <T> T required(Supplier<T> work) {
        if (TransactionSynchronizationManager.isActualTransactionActive() && !isTransactionActive())
            throw new IllegalStateException("Cannot join a transaction on another datasource");
        if (isTransactionActive() && isReadOnly())
            throw new IllegalStateException("Write transaction cannot join a read-only snapshot");
        return template.execute(
                status -> {
                    try {
                        return work.get();
                    } catch (RuntimeException | Error failure) {
                        status.setRollbackOnly();
                        throw failure;
                    }
                });
    }

    @Override
    public <T> T readOnly(Supplier<T> work) {
        if (TransactionSynchronizationManager.isActualTransactionActive())
            throw new IllegalStateException("Read snapshot requires its own transaction boundary");
        return readTemplate.execute(status -> work.get());
    }

    @Override
    public boolean isTransactionActive() {
        return TransactionSynchronizationManager.isActualTransactionActive()
                && source.transactionActive();
    }

    @Override
    public boolean isReadOnly() {
        return isTransactionActive() && TransactionSynchronizationManager.isCurrentTransactionReadOnly();
    }

    @SuppressWarnings("unchecked")
    @Override
    public <T> T resource(Object key, Supplier<T> factory) {
        requireActive();
        if (!TransactionSynchronizationManager.isSynchronizationActive())
            throw new IllegalStateException("Transaction synchronization is required");
        Map<Object, Object> state =
                (Map<Object, Object>) TransactionSynchronizationManager.getResource(stateKey);
        if (state == null) {
            state = new HashMap<>();
            Map<Object, Object> bound = state;
            TransactionSynchronizationManager.bindResource(stateKey, bound);
            TransactionSynchronizationManager.registerSynchronization(
                    new TransactionSynchronization() {
                        @Override
                        public void suspend() {
                            TransactionSynchronizationManager.unbindResource(stateKey);
                        }

                        @Override
                        public void resume() {
                            TransactionSynchronizationManager.bindResource(stateKey, bound);
                        }

                        @Override
                        public void afterCompletion(int status) {
                            TransactionSynchronizationManager.unbindResourceIfPossible(stateKey);
                            bound.clear();
                        }
                    });
        }
        return (T) state.computeIfAbsent(key, ignored -> Objects.requireNonNull(factory.get()));
    }

    @Override
    public void markRollbackOnly() {
        requireActive();
        manager.markRollbackOnly();
    }
}
