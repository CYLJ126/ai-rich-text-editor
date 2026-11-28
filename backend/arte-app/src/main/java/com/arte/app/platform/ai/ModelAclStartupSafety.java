package com.arte.app.platform.ai;

import com.arte.ai.infrastructure.control.ConfigurationAiResourceEntitlementService;
import com.arte.ai.spi.control.AiResourceEntitlementService;
import com.arte.ai.spi.model.ModelAclAccess;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.dao.DataAccessException;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.util.concurrent.TimeoutException;

/**
 * 已存在迁移清单时，禁用公共服务、自定义旧资格服务或换数据源不能静默回到 Grant。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/10/31 12:00 ✾
 */
@Component
@ConditionalOnProperty(prefix = "arte.ai", name = "enabled", havingValue = "true")
public final class ModelAclStartupSafety implements SmartInitializingSingleton {

    private final DatabaseClient database;
    private final ObjectProvider<ModelAclAccess> access;
    private final ObjectProvider<AiResourceEntitlementService> entitlements;

    public ModelAclStartupSafety(DatabaseClient database,
                                 ObjectProvider<ModelAclAccess> access, ObjectProvider<AiResourceEntitlementService> entitlements) {
        this.database = database;
        this.access = access;
        this.entitlements = entitlements;
    }

    static void requireReady(ModelAclAccess gate, AiResourceEntitlementService service) {
        if (gate == null || !(service instanceof ConfigurationAiResourceEntitlementService configured) || !configured.usesModelAcl(gate)) {
            throw new IllegalStateException("Migrated model scopes require the public model ACL gate");
        }
    }

    @Override
    public void afterSingletonsInstantiated() {
        tableExists(database, "arte_ai_model_acl_scope").filter(Boolean::booleanValue)
                .flatMap(present -> database.sql("SELECT scope_key FROM arte_ai_model_acl_scope LIMIT 1").mapValue(String.class).one())
                .doOnNext(key -> requireReady(access.getIfAvailable(), entitlements.getIfAvailable()))
                .timeout(Duration.ofSeconds(30))
                .onErrorMap(failure -> failure instanceof DataAccessException || failure instanceof TimeoutException,
                        failure -> new IllegalStateException("Cannot establish model ACL migration authority", failure))
                .block();
    }

    static Mono<Boolean> tableExists(DatabaseClient database, String table) {
        return database.sql("""
                        SELECT 1 FROM information_schema.tables
                        WHERE table_schema = DATABASE() AND table_type = 'BASE TABLE' AND LOWER(table_name) = :table
                        LIMIT 1
                        """).bind("table", table).mapValue(Integer.class).one().hasElement();
    }
}
