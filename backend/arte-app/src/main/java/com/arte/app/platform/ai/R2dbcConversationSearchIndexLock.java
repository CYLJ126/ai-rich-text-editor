package com.arte.app.platform.ai;

import com.arte.ainew.config.NewAiSearchProperties;
import com.arte.ainew.spi.search.ConversationSearchIndexLock;
import io.r2dbc.spi.Connection;
import io.r2dbc.spi.ConnectionFactory;
import io.r2dbc.spi.Wrapped;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.util.function.Supplier;
import java.util.concurrent.atomic.AtomicBoolean;

import static com.arte.ainew.serialization.CanonicalJson.key;

/**
 * 用应用 R2DBC 池内一条连接持有索引别名维护锁，失败或取消时释放。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/21 13:44 ✾
 */
@Component
@ConditionalOnProperty(name = {"arte.ai-new.enabled", "arte.ai-new-search.enabled"}, havingValue = "true")
@ConditionalOnExpression("${arte.ai-new-search.initialize-on-startup:false} || ${arte.ai-new-search.scan-enabled:false} || ${arte.ai-new-search.backfill-enabled:false} || ${arte.ai-new-search.reconcile-enabled:false}")
public final class R2dbcConversationSearchIndexLock implements ConversationSearchIndexLock.Reactive {
    private final ConnectionFactory connections;
    private final String name;
    private final Duration timeout;

    public R2dbcConversationSearchIndexLock(ConnectionFactory connections, NewAiSearchProperties properties) {
        this.connections = connections;
        this.name = key("conversation-search-bootstrap", properties.index().readAlias(), properties.index().writeAlias());
        this.timeout = properties.limits().requestTimeout();
    }

    @Override
    public <T> Mono<T> locked(Supplier<Mono<T>> action) {
        return Mono.defer(() -> {
            var acquired = new AtomicBoolean();
            return Mono.usingWhen(Mono.from(connections.create()),
                    connection -> scalar(connection, "SELECT GET_LOCK(?, 0)").filter(value -> value == 1)
                            .switchIfEmpty(Mono.error(() -> new IllegalStateException("SEARCH_INDEX_MAINTENANCE_BUSY")))
                            .doOnNext(ignored -> acquired.set(true)).then(Mono.defer(action)),
                    connection -> release(connection, acquired.get()), (connection, failure) -> release(connection, acquired.get()),
                    connection -> release(connection, acquired.get()));
        });
    }

    private Mono<Void> release(Connection connection, boolean acquired) {
        return scalar(connection, "SELECT RELEASE_LOCK(?)").defaultIfEmpty(-1L).flatMap(value ->
                        acquired && value != 1 ? Mono.error(new IllegalStateException("SEARCH_INDEX_LOCK_LOST")) : Mono.<Void>empty())
                .onErrorResume(failure -> discard(connection).then(Mono.error(failure)))
                .then(Mono.defer(() -> Mono.from(connection.close())));
    }

    private static Mono<Void> discard(Connection connection) {
        // 物理连接关闭后，池在关闭租借句柄时校验并废弃连接，避免残留命名锁。
        if (connection instanceof Wrapped<?> wrapper && wrapper.unwrap() instanceof Connection physical) {
            return Mono.from(physical.close()).then(Mono.defer(() -> Mono.from(connection.close())));
        }
        return Mono.from(connection.close());
    }

    private Mono<Long> scalar(Connection connection, String sql) {
        return Flux.from(connection.createStatement(sql).bind(0, name).execute())
                .concatMap(result -> result.map((row, metadata) -> {
                    var value = row.get(0, Long.class);
                    return value == null ? -1L : value;
                }), 1).singleOrEmpty().timeout(timeout);
    }
}
