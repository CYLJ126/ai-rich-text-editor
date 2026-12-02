package com.arte.app.platform.ai;

import com.arte.ai.pojo.model.ModelDrafts;
import com.arte.app.platform.persistence.PlatformJson;
import com.arte.core.enums.platform.PlatformErrorCodeEnum;
import com.arte.core.pojo.access.ResourceRef;
import com.arte.core.pojo.platform.Scope;
import org.springframework.r2dbc.core.DatabaseClient;
import reactor.core.publisher.Mono;

import static com.arte.app.platform.ai.R2dbcModelAclOperations.error;
import static com.arte.app.platform.ai.R2dbcModelAclOperations.inserted;
import static com.arte.app.platform.persistence.PlatformJson.resourceKey;

/**
 * 锁定模型草稿和凭据状态，核对资源、管理范围和乐观版本后持久化。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/12/02 13:19 ✾
 */
final class R2dbcModelDraftStateStore {
    private final DatabaseClient database;
    private final PlatformJson json;

    R2dbcModelDraftStateStore(DatabaseClient database, PlatformJson json) {
        this.database = database;
        this.json = json;
    }

    Mono<ModelDrafts.Draft> lockDraft(Scope scope, ResourceRef ref) {
        return database.sql("SELECT payload, version FROM arte_ai_model_draft WHERE resource_key = :key FOR UPDATE")
                .bind("key", resourceKey(ref)).map((row, metadata) -> {
                    ModelDrafts.Draft draft = json.read(row.get("payload", String.class), ModelDrafts.Draft.class);
                    if (!ref.equals(draft.resource()) || !scope.equals(draft.scope()) || draft.version() != row.get("version", Long.class)) {
                        throw error(PlatformErrorCodeEnum.AUTHORITY_UNAVAILABLE);
                    }
                    return draft;
                }).one();
    }

    Mono<Void> writeDraft(ModelDrafts.Draft draft, long expected) {
        DatabaseClient.GenericExecuteSpec write = expected == 0
                ? database.sql("INSERT INTO arte_ai_model_draft (resource_key, version, payload) VALUES (:key, :version, :payload)")
                : database.sql("""
                        UPDATE arte_ai_model_draft SET version = :version, payload = :payload WHERE resource_key = :key AND version = :expected
                        """).bind("expected", expected);
        return inserted(write.bind("key", resourceKey(draft.resource())).bind("version", draft.version()).bind("payload", json.write(draft)));
    }

    Mono<ModelDrafts.Credential> lockCredential(Scope scope, ResourceRef ref) {
        return database.sql("SELECT payload, version FROM arte_ai_model_credential WHERE resource_key = :key FOR UPDATE")
                .bind("key", resourceKey(ref)).map((row, metadata) -> {
                    ModelDrafts.Credential credential = json.read(row.get("payload", String.class), ModelDrafts.Credential.class);
                    if (!ref.equals(credential.resource()) || !scope.equals(credential.scope()) || credential.version() != row.get("version", Long.class)) {
                        throw error(PlatformErrorCodeEnum.AUTHORITY_UNAVAILABLE);
                    }
                    return credential;
                }).one();
    }

    Mono<Void> insertCredential(ModelDrafts.Credential credential) {
        return inserted(database.sql("""
                        INSERT INTO arte_ai_model_credential (resource_key, version, payload) VALUES (:key, :version, :payload)
                        """).bind("key", resourceKey(credential.resource())).bind("version", credential.version()).bind("payload", json.write(credential)));
    }

    Mono<Void> updateCredential(ModelDrafts.Credential credential, long expected) {
        return database.sql("""
                        UPDATE arte_ai_model_credential SET version = :version, payload = :payload
                        WHERE resource_key = :key AND version = :expected
                        """).bind("version", credential.version()).bind("payload", json.write(credential))
                .bind("key", resourceKey(credential.resource())).bind("expected", expected)
                .fetch().rowsUpdated().filter(rows -> rows == 1)
                .switchIfEmpty(Mono.error(() -> error(PlatformErrorCodeEnum.VERSION_CONFLICT))).then();
    }
}
