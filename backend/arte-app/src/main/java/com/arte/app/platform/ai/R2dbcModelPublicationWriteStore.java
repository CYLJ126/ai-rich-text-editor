package com.arte.app.platform.ai;

import com.arte.ai.pojo.model.ModelPublications.Release;
import com.arte.ai.pojo.model.ModelResource;
import com.arte.ai.pojo.model.ModelResourceVersion;
import com.arte.app.platform.persistence.PlatformJson;
import com.arte.core.application.platform.DefaultCommandExecutor;
import com.arte.core.enums.platform.PlatformErrorCodeEnum;
import com.arte.core.pojo.access.ResourceRef;
import com.arte.core.pojo.platform.Scope;
import com.arte.core.pojo.reference.DefinitionRef;
import com.arte.core.serialize.CanonicalJson;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.r2dbc.core.DatabaseClient;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.util.Comparator;
import java.util.List;
import java.util.Map;

import static com.arte.ai.application.model.ModelPublicationRules.error;
import static com.arte.app.platform.ai.R2dbcModelDispatchEligibility.bindingKey;
import static com.arte.app.platform.ai.R2dbcModelDispatchEligibility.scopeKey;
import static com.arte.app.platform.persistence.PlatformJson.resourceKey;

/**
 * 记录不可变模型版本和定义来源，并按预期版本更新资源发布指针。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/12/02 13:23 ✾
 */
final class R2dbcModelPublicationWriteStore {
    private final DatabaseClient database;
    private final PlatformJson json;

    R2dbcModelPublicationWriteStore(DatabaseClient database, PlatformJson json) {
        this.database = database;
        this.json = json;
    }

    Mono<Void> advance(ModelResource old, ModelResource updated, Scope scope) {
        ResourceRef ref = old.resource();
        return changed(database.sql("""
                        UPDATE arte_ai_model_resource SET version = :version, payload = :payload
                        WHERE resource_key = :key AND tenant_id = :tenant AND workspace_id = :workspace
                          AND resource_id = :id AND version = :expected
                        """).bind("version", updated.version()).bind("payload", json.write(updated)).bind("key", resourceKey(ref))
                        .bind("tenant", scope.tenantId()).bind("workspace", scope.workspaceId()).bind("id", ref.resourceId())
                        .bind("expected", old.version()));
    }

    Mono<Void> writeVersion(ModelResourceVersion version, Release release) {
        ResourceRef ref = version.resource();
        DefinitionRef binding = release.binding();
        String modelKey = resourceKey(ref);
        String key = bindingKey(ref.tenantId(), binding);
        List<Map.Entry<DefinitionRef, String>> definitions = version.publication().definitionDigests().entrySet().stream()
                .sorted(Comparator.comparing((Map.Entry<DefinitionRef, String> item) -> item.getKey().type())
                        .thenComparing(item -> item.getKey().id()).thenComparing(item -> item.getKey().version())).toList();
        int source = version.publication().source().code();
        return Flux.fromIterable(definitions).concatMap(entry -> registerDefinition(entry.getKey(), entry.getValue(), source), 1).then()
                .then(Mono.defer(() -> changed(database.sql("""
                        INSERT INTO arte_ai_model_version (binding_key, resource_key, tenant_id, binding_id, binding_version, snapshot_digest, payload)
                        VALUES (:key, :model, :tenant, :binding, :version, :digest, :payload)
                        """).bind("key", key).bind("model", modelKey).bind("tenant", ref.tenantId()).bind("binding", binding.id())
                        .bind("version", binding.version()).bind("digest", PlatformJson.modelVersionDigest(version)).bind("payload", json.write(version)))))
                .then(Mono.defer(() -> changed(database.sql("""
                        INSERT INTO arte_ai_model_publication (binding_key, scope_key, resource_key, digest, payload)
                        VALUES (:key, :scope, :model, :digest, :payload)
                        """).bind("key", key).bind("scope", scopeKey(release.scope())).bind("model", modelKey)
                        .bind("digest", CanonicalJson.digest(release)).bind("payload", json.write(release)))));
    }

    private Mono<Void> registerDefinition(DefinitionRef ref, String digest, int source) {
        String key = DefaultCommandExecutor.digest(List.of(ref.type(), ref.id(), ref.version()));
        return database.sql("""
                        INSERT INTO arte_ai_model_definition_source (definition_key, definition_type, definition_id, definition_version, source, content_digest)
                        VALUES (:key, :type, :id, :version, :source, :digest)
                        """).bind("key", key).bind("type", ref.type()).bind("id", ref.id()).bind("version", ref.version())
                .bind("source", source).bind("digest", digest).fetch().rowsUpdated().filter(rows -> rows == 1)
                .onErrorResume(DuplicateKeyException.class, duplicate -> database.sql("""
                        SELECT definition_type, definition_id, definition_version, source, content_digest
                        FROM arte_ai_model_definition_source WHERE definition_key = :key FOR UPDATE
                        """).bind("key", key).map((row, metadata) -> ref.type().equals(row.get("definition_type", String.class))
                                && ref.id().equals(row.get("definition_id", String.class)) && ref.version().equals(row.get("definition_version", String.class))
                                && digest.equals(row.get("content_digest", String.class))
                                && (!"binding".equals(ref.type()) || Integer.valueOf(source).equals(row.get("source", Integer.class))))
                        .one().filter(Boolean::booleanValue).map(compatible -> 1L))
                .switchIfEmpty(Mono.error(() -> error(PlatformErrorCodeEnum.IDENTITY_CONFLICT))).then();
    }

    private static Mono<Void> changed(DatabaseClient.GenericExecuteSpec statement) {
        return statement.fetch().rowsUpdated().filter(rows -> rows == 1)
                .switchIfEmpty(Mono.error(() -> error(PlatformErrorCodeEnum.VERSION_CONFLICT)))
                .onErrorMap(DuplicateKeyException.class, duplicate -> error(PlatformErrorCodeEnum.VERSION_CONFLICT)).then();
    }
}
