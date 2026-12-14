package com.arte.app.platform.article;

import com.arte.article.contract.ArticleWriting.Target;
import com.arte.core.pojo.platform.Scope;
import io.r2dbc.spi.R2dbcBadGrammarException;
import org.junit.jupiter.api.Test;
import org.springframework.r2dbc.BadSqlGrammarException;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.r2dbc.core.RowsFetchSpec;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.time.Duration;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class R2dbcArticleChatDirectoryTest {
    private static final Target TARGET = new Target(new Scope("tenant", "space"), "article");
    private static final Duration WAIT = Duration.ofSeconds(1);

    @Test
    void onlyAStoredCopyEnablesCopiedHistory() {
        assertFalse(copiedHistory(Mono.empty()).block(WAIT));
        assertTrue(copiedHistory(Mono.just(1)).block(WAIT));
    }

    @Test
    void unmigratedSchemaSupportsOpeningAnOrdinaryConversation() {
        var missingTable = new BadSqlGrammarException("metadata", "SELECT 1",
                new R2dbcBadGrammarException("Table does not exist", "42S02", 1146));
        assertFalse(copiedHistory(Mono.error(missingTable)).block(WAIT));
    }

    private static Mono<Boolean> copiedHistory(Mono<Integer> row) {
        RowsFetchSpec<Integer> result = new RowsFetchSpec<>() {
            @Override
            public Mono<Integer> one() {
                return row;
            }

            @Override
            public Mono<Integer> first() {
                return row;
            }

            @Override
            public Flux<Integer> all() {
                return row.flux();
            }
        };
        var query = stub(DatabaseClient.GenericExecuteSpec.class, (proxy, method, args) -> switch (method.getName()) {
            case "bind" -> proxy;
            case "mapValue" -> result;
            default -> throw new UnsupportedOperationException(method.getName());
        });
        var database = stub(DatabaseClient.class, (proxy, method, args) -> {
            if (!method.getName().equals("sql")) throw new UnsupportedOperationException(method.getName());
            assertTrue(((String) args[0]).contains("arte_article_chat_history_copy"));
            return query;
        });
        return new R2dbcArticleChatDirectory(database).hasCopiedHistory("user", TARGET, "conversation");
    }

    private static <T> T stub(Class<T> type, InvocationHandler handler) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type}, handler));
    }
}
