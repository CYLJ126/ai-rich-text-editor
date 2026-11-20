package com.arte.app.platform.persistence;

import com.arte.core.spi.platform.PublicTransactionRunner;
import io.r2dbc.spi.ConnectionFactory;
import org.reactivestreams.Publisher;
import org.springframework.r2dbc.connection.ConnectionHolder;
import org.springframework.r2dbc.connection.R2dbcTransactionManager;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.NoTransactionException;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.reactive.TransactionSynchronization;
import org.springframework.transaction.reactive.TransactionSynchronizationManager;
import org.springframework.transaction.reactive.TransactionalOperator;
import org.springframework.transaction.support.DefaultTransactionDefinition;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

/**
 * 基于 Spring R2DBC 的公共本地事务。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/19 12:12 ✾
 */
public final class R2dbcPublicTransactionRunner implements PublicTransactionRunner {

    private final ConnectionFactory source;
    private final StateKey stateKey;
    private final TransactionalOperator required;
    private final TransactionalOperator joined;
    private final TransactionalOperator readOnly;

    public R2dbcPublicTransactionRunner(R2dbcTransactionManager manager, int timeoutSeconds) {
        source = manager.getConnectionFactory();
        stateKey = new StateKey(source);
        var write = new DefaultTransactionDefinition();
        write.setTimeout(timeoutSeconds);
        required = TransactionalOperator.create(manager, write);
        var mandatory = new DefaultTransactionDefinition(TransactionDefinition.PROPAGATION_MANDATORY);
        joined = TransactionalOperator.create(manager, mandatory);
        var snapshot = new DefaultTransactionDefinition();
        snapshot.setTimeout(timeoutSeconds);
        snapshot.setReadOnly(true);
        snapshot.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
        readOnly = TransactionalOperator.create(manager, snapshot);
    }

    @Override
    public <T> Mono<T> required(Supplier<? extends Mono<T>> work) {
        return actualTransaction()
                .hasElement()
                .flatMap(active -> active
                        ? requireWritable().then(guarded(joined, work))
                        : guarded(required, work));
    }

    @Override
    public <T> Mono<T> readOnly(Supplier<? extends Mono<T>> work) {
        return actualTransaction()
                .hasElement()
                .flatMap(active -> active
                        ? Mono.error(new IllegalStateException("Read snapshot requires its own transaction boundary"))
                        : guarded(readOnly, work));
    }

    @Override
    public <T> Flux<T> readOnlyStream(Supplier<? extends Publisher<T>> work) {
        return actualTransaction().hasElement().flatMapMany(active -> active
                ? Flux.error(new IllegalStateException("Read stream requires its own transaction boundary"))
                : readOnly.transactional(TransactionSynchronizationManager.forCurrentTransaction()
                        .doOnNext(this::state).thenMany(Flux.defer(work))));
    }

    @Override
    public Mono<Boolean> isTransactionActive() {
        return sameSourceTransaction().hasElement();
    }

    @Override
    public Mono<Boolean> isReadOnly() {
        return sameSourceTransaction().map(TransactionSynchronizationManager::isCurrentTransactionReadOnly)
                .defaultIfEmpty(false);
    }

    @Override
    public Mono<Void> requireActive() {
        return requiredContext().then();
    }

    @Override
    public Mono<Void> requireWritable() {
        return requiredContext().flatMap(context -> context.isCurrentTransactionReadOnly()
                ? Mono.error(new IllegalStateException("Write gate cannot join a read-only snapshot"))
                : Mono.empty());
    }

    @Override
    public <T> Mono<T> resource(Object key, Supplier<T> factory) {
        return requiredContext().map(context -> state(context).get(key, factory));
    }

    @Override
    public Mono<Void> markRollbackOnly() {
        return requiredContext().doOnNext(context -> state(context).holder.setRollbackOnly()).then();
    }

    private <T> Mono<T> guarded(TransactionalOperator operator, Supplier<? extends Mono<T>> work) {
        return operator.transactional(TransactionSynchronizationManager.forCurrentTransaction()
                .doOnNext(this::state)
                .then(Mono.defer(work)));
    }

    private static Mono<TransactionSynchronizationManager> actualTransaction() {
        return TransactionSynchronizationManager.forCurrentTransaction()
                .onErrorResume(NoTransactionException.class, ignored -> Mono.empty())
                .filter(TransactionSynchronizationManager::isActualTransactionActive);
    }

    private Mono<TransactionSynchronizationManager> sameSourceTransaction() {
        // A synchronization can hold a connection without an actual transaction on this source.
        // MANDATORY asks Spring to validate participation without acquiring another connection.
        return actualTransaction().filter(context -> context.hasResource(source))
                .flatMap(context -> joined.transactional(Mono.just(context))
                        .onErrorResume(IllegalTransactionStateException.class, ignored -> Mono.empty()));
    }

    private Mono<TransactionSynchronizationManager> requiredContext() {
        return sameSourceTransaction().switchIfEmpty(Mono.error(
                new IllegalStateException("Active transaction on the app ConnectionFactory is required")));
    }

    private TransactionState state(TransactionSynchronizationManager context) {
        if (!context.isSynchronizationActive()) {
            throw new IllegalStateException("Transaction synchronization is required");
        }
        var holder = (ConnectionHolder) Objects.requireNonNull(context.getResource(source));
        synchronized (holder) {
            if (context.getResource(stateKey) instanceof TransactionState existing) {
                return existing;
            }
            var state = new TransactionState(context, holder, stateKey);
            context.bindResource(stateKey, state);
            context.registerSynchronization(state);
            return state;
        }
    }

    /**
     * 同一连接工厂的事务运行器共享协作资源。
     *
     * @author CYLJ126 ≧◔◡◔≦
     * @since 2026/11/19 12:12 ✾
     */
    private record StateKey(ConnectionFactory source) {
    }

    /**
     * 随实际数据库事务清理的协作状态。
     *
     * @author CYLJ126 ≧◔◡◔≦
     * @since 2026/11/19 12:12 ✾
     */
    private static final class TransactionState implements TransactionSynchronization {
        private final TransactionSynchronizationManager context;
        private final ConnectionHolder holder;
        private final StateKey key;
        private final Map<Object, Object> values = new ConcurrentHashMap<>();

        private TransactionState(TransactionSynchronizationManager context, ConnectionHolder holder, StateKey key) {
            this.context = context;
            this.holder = holder;
            this.key = key;
        }

        @SuppressWarnings("unchecked")
        <T> T get(Object key, Supplier<T> factory) {
            return (T) values.computeIfAbsent(key, ignored -> Objects.requireNonNull(factory.get()));
        }

        @Override
        public Mono<Void> beforeCommit(boolean readOnly) {
            // A failed participant marks the holder. The reactive manager's outer status is separate.
            return Mono.defer(() -> holder.isRollbackOnly()
                    ? Mono.error(new IllegalStateException("App R2DBC transaction is marked rollback-only"))
                    : Mono.empty());
        }

        @Override
        public Mono<Void> suspend() {
            return Mono.fromRunnable(() -> context.unbindResource(key));
        }

        @Override
        public Mono<Void> resume() {
            return Mono.fromRunnable(() -> context.bindResource(key, this));
        }

        @Override
        public Mono<Void> afterCompletion(int status) {
            return Mono.fromRunnable(() -> {
                context.unbindResourceIfPossible(key);
                values.clear();
            });
        }
    }
}
