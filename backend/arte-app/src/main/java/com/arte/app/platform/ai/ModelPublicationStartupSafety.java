package com.arte.app.platform.ai;

import com.arte.ainew.config.NewAiProperties;
import com.arte.ainew.spi.control.AiResourceEntitlementService;
import com.arte.ainew.spi.credential.ConnectionCredentialResolver;
import com.arte.ainew.spi.model.ModelAclAccess;
import com.arte.ainew.spi.model.ModelPublicationRuntime;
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
 * 已存在资源发布时必须具备完整运行门控
 * <p>
 * 关闭开关或误装旧解析器不能静默绕过。启动只检查，不建表。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/10/31 20:55 ✾
 */
@Component
@ConditionalOnProperty(prefix = "arte.ai-new", name = "enabled", havingValue = "true")
public final class ModelPublicationStartupSafety implements SmartInitializingSingleton {

    private final DatabaseClient database;
    private final NewAiProperties properties;
    private final ObjectProvider<ModelPublicationRuntime> runtime;
    private final ObjectProvider<R2dbcModelPublicationCommands> reactivePublications;
    private final ObjectProvider<R2dbcGenerationDispatchAuthorization> reactiveAuthority;
    private final boolean executionEnabled;
    private final ObjectProvider<ModelAclAccess> acl;
    private final ObjectProvider<AiResourceEntitlementService> entitlements;
    private final ObjectProvider<ConnectionCredentialResolver> credentials;

    public ModelPublicationStartupSafety(DatabaseClient database, NewAiProperties properties,
                                         ObjectProvider<ModelPublicationRuntime> runtime, ObjectProvider<ModelAclAccess> acl,
                                         ObjectProvider<AiResourceEntitlementService> entitlements, ObjectProvider<ConnectionCredentialResolver> credentials,
                                         ObjectProvider<R2dbcModelPublicationCommands> reactivePublications,
                                         ObjectProvider<R2dbcGenerationDispatchAuthorization> reactiveAuthority,
                                         org.springframework.core.env.Environment environment) {
        this.database = database;
        this.properties = properties;
        this.runtime = runtime;
        this.reactivePublications = reactivePublications;
        this.reactiveAuthority = reactiveAuthority;
        this.executionEnabled = environment.getProperty("arte.ai-new-execution.enabled", Boolean.class, false);
        this.acl = acl;
        this.entitlements = entitlements;
        this.credentials = credentials;
    }

    @Override
    public void afterSingletonsInstantiated() {
        ModelAclStartupSafety.tableExists(database, "arte_ai_model_publication").flatMap(present -> {
            boolean reactive = reactivePublications.getIfAvailable() != null;
            var gate = runtime.getIfAvailable();
            if (!present) {
                return gate == null && !reactive ? Mono.empty()
                        : Mono.error(new IllegalStateException("Model resource publication schema is required"));
            }
            return database.sql("SELECT binding_key FROM arte_ai_model_publication LIMIT 1")
                    .mapValue(String.class).one().hasElement().doOnNext(hasPublication -> {
                        if (hasPublication || gate != null || reactive) {
                            requireReady(reactive, gate);
                        }
                    }).then();
        }).timeout(Duration.ofSeconds(30))
                .onErrorMap(failure -> failure instanceof DataAccessException || failure instanceof TimeoutException,
                        failure -> new IllegalStateException("Cannot establish model resource publication authority", failure))
                .block();
    }

    private void requireReady(boolean reactive, ModelPublicationRuntime gate) {
        boolean authorityReady = reactive ? !executionEnabled || reactiveAuthority.getIfAvailable() != null
                : gate instanceof ModelPublicationRuntimeAdapter;
        if (!authorityReady || !(credentials.getIfAvailable() instanceof ModelPublicationCredentialResolver)) {
            throw new IllegalStateException("Stored resource models require enabled publication, DATABASE control and resource credential resolver");
        }
        ModelAclStartupSafety.requireReady(properties, acl.getIfAvailable(), entitlements.getIfAvailable());
    }
}
