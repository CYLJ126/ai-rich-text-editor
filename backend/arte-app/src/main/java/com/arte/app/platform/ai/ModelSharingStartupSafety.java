package com.arte.app.platform.ai;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.dao.DataAccessException;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.util.concurrent.TimeoutException;
import java.util.stream.Collectors;

/**
 * 在启动时检查租户模型的共享表及门控状态，防止已有登记绕过共享策略。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/01 19:25 ✾
 */
@Component
@ConditionalOnProperty(prefix = "arte.ai-new", name = "enabled", havingValue = "true")
public final class ModelSharingStartupSafety implements SmartInitializingSingleton {

    private final DatabaseClient database;
    private final boolean enabled;
    private final boolean publicationEnabled;

    public ModelSharingStartupSafety(
            DatabaseClient database,
            @Value("${arte.ai-new-model-sharing.enabled:false}") boolean enabled,
            @Value("${arte.ai-new-model-publication.enabled:false}") boolean publicationEnabled) {
        this.database = database;
        this.enabled = enabled;
        this.publicationEnabled = publicationEnabled;
    }

    @Override
    public void afterSingletonsInstantiated() {
        if (enabled && !publicationEnabled) {
            throw new IllegalStateException("Tenant models require DATABASE and enabled model publication");
        }
        database.sql("""
                        SELECT LOWER(table_name)
                        FROM information_schema.tables
                        WHERE table_schema = DATABASE() AND table_type = 'BASE TABLE'
                          AND LOWER(table_name) IN ('arte_ai_model_sharing', 'arte_ai_model_use_scope')
                        """)
                .mapValue(String.class).all().collect(Collectors.toSet())
                .flatMap(tables -> {
                    boolean sharingTable = tables.contains("arte_ai_model_sharing");
                    if (enabled && !(sharingTable && tables.contains("arte_ai_model_use_scope"))) {
                        return Mono.error(new IllegalStateException("Tenant model sharing schema is required"));
                    }
                    if (!sharingTable) {
                        return Mono.empty();
                    }
                    return database.sql("SELECT resource_key FROM arte_ai_model_sharing LIMIT 1")
                            .mapValue(String.class).one()
                            .filter(key -> !enabled)
                            .flatMap(key -> Mono.error(new IllegalStateException("Stored tenant models require enabled sharing gates")));
                })
                .timeout(Duration.ofSeconds(30))
                .onErrorMap(failure -> failure instanceof DataAccessException || failure instanceof TimeoutException,
                        failure -> new IllegalStateException("Cannot establish tenant model sharing authority", failure))
                .block();
    }
}
