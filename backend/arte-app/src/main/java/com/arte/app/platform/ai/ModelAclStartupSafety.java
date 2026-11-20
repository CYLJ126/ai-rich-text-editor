package com.arte.app.platform.ai;

import com.arte.ainew.config.NewAiProperties;
import com.arte.ainew.infrastructure.control.ConfigurationAiResourceEntitlementService;
import com.arte.ainew.spi.control.AiResourceEntitlementService;
import com.arte.ainew.spi.model.ModelAclAccess;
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
@ConditionalOnProperty(prefix = "arte.ai-new", name = "enabled", havingValue = "true")
public final class ModelAclStartupSafety implements SmartInitializingSingleton {

    private final DatabaseClient database;
    private final NewAiProperties properties;
    private final ObjectProvider<ModelAclAccess> access;
    private final ObjectProvider<AiResourceEntitlementService> entitlements;

    public ModelAclStartupSafety(DatabaseClient database, NewAiProperties properties,
                                 ObjectProvider<ModelAclAccess> access, ObjectProvider<AiResourceEntitlementService> entitlements) {
        this.database = database;
        this.properties = properties;
        this.access = access;
        this.entitlements = entitlements;
    }

    static void requireReady(NewAiProperties properties, ModelAclAccess gate, AiResourceEntitlementService service) {
        if (gate == null || !(service instanceof ConfigurationAiResourceEntitlementService configured) || !configured.usesModelAcl(gate)
                || !"appDataSource".equals(properties.dataSourceBean())) {
            throw new IllegalStateException("Migrated model scopes require the public model ACL gate and shared appDataSource");
        }
    }

    @Override
    public void afterSingletonsInstantiated() {
        tableExists(database, "arte_ai_model_acl_scope").filter(Boolean::booleanValue)
                .flatMap(present -> database.sql("SELECT scope_key FROM arte_ai_model_acl_scope LIMIT 1").mapValue(String.class).one())
                .doOnNext(key -> requireReady(properties, access.getIfAvailable(), entitlements.getIfAvailable()))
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
