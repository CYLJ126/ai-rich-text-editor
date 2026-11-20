package com.arte.app.platform.ai;

import com.arte.ainew.config.NewAiProperties;
import com.arte.app.platform.persistence.PlatformJson;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;

import java.time.Duration;

/**
 * DATABASE 启动核验数据库权威可读；head=0 合法，缺表／指针或数据库故障不可伪装成空目录。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/01 13:50 ✾
 */
@Component
@ConditionalOnProperty(prefix = "arte.ai-new", name = "enabled", havingValue = "true")
public final class DatabaseAiControlStartupSafety implements SmartInitializingSingleton {

    private final ObjectProvider<DatabaseAiControlService> legacy;
    private final ObjectProvider<DatabaseClient> databases;
    private final PlatformJson json;
    private final NewAiProperties properties;
    private final Environment environment;

    public DatabaseAiControlStartupSafety(ObjectProvider<DatabaseAiControlService> legacy, ObjectProvider<DatabaseClient> databases,
                                          PlatformJson json, NewAiProperties properties, Environment environment) {
        this.legacy = legacy;
        this.databases = databases;
        this.json = json;
        this.properties = properties;
        this.environment = environment;
    }

    @Override
    public void afterSingletonsInstantiated() {
        if (environment.acceptsProfiles(Profiles.of("ai-fixed"))) {
            throw new IllegalStateException("DATABASE mode must not load the ai-fixed file definitions profile");
        }
        var database = databases.getIfAvailable();
        if (database != null) {
            verifyDatabase(database).block(Duration.ofSeconds(30));
            return;
        }
        var source = legacy.getObject();
        source.definitions();
        source.workspaceSafety();
        source.egressSafety();
    }

    Mono<Void> verifyDatabase(DatabaseClient database) {
        return database.sql("SELECT version FROM arte_ai_control_head WHERE id = 1").mapValue(Long.class).one()
                .flatMap(version -> version == 0 ? Mono.just(AiControlData.Catalog.empty())
                        : database.sql("SELECT payload FROM arte_ai_control_revision WHERE version = :version")
                                .bind("version", version).mapValue(String.class).one()
                                .map(payload -> DatabaseAiControlService.readCatalog(json, version, payload)))
                .switchIfEmpty(Mono.error(() -> new IllegalStateException("AI catalog head or referenced revision is missing")))
                .doOnNext(catalog -> DatabaseAiControlService.nonGenerationDefinitions(catalog, properties))
                .then(database.sql("SELECT COUNT(*) FROM arte_ai_workspace_budget_rule WHERE 1 = 0").mapValue(Long.class).one())
                .then(R2dbcModelDispatchEligibility.egress(database, json, false)).then();
    }
}
