package com.arte.app.platform.ai.image;

import com.arte.core.pojo.platform.ExecutionOwner;
import io.r2dbc.spi.Row;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.r2dbc.connection.R2dbcTransactionManager;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.reactive.TransactionalOperator;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.util.List;
import java.util.UUID;

import static com.arte.ai.serialization.CanonicalJson.key;

/**
 * 图片元数据、草稿和会话引用的 R2DBC 持久化。状态、处理租约及回收通过行版本和 SQL 条件仲裁。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/12/3 12:00 ✾
 */
@Component
@ConditionalOnProperty(name = "arte.ai.enabled", havingValue = "true")
final class R2dbcAiImages {
    static final long TTL = Duration.ofHours(24).toMillis();
    static final long INGEST_LEASE = Duration.ofMinutes(3).toMillis();
    static final long WORK_LEASE = Duration.ofMinutes(3).toMillis();
    static final long RETRY_DELAY = Duration.ofSeconds(15).toMillis();
    private static final String NO_REFERENCES = """
            AND NOT EXISTS (SELECT 1 FROM arte_ai_image_link l
                WHERE l.artifact_id IN (i.artifact_id, i.derivative_id) AND l.retired_at IS NULL)
            """;
    private static final String IN_FLIGHT = """
            JSON_ARRAY(c.active_invocation, c.active_media_invocation,
                (SELECT pending.execution_key FROM arte_ai_chat_command pending WHERE pending.active_key = c.id_key))
            """;
    private static final String NO_RETAINED_INVOCATIONS = """
            COALESCE(JSON_CONTAINS(i.retention_holds, JSON_QUOTE(c.active_invocation)), 0) = 0
            AND COALESCE(JSON_CONTAINS(i.retention_holds, JSON_QUOTE(c.active_media_invocation)), 0) = 0
            AND NOT EXISTS (SELECT 1 FROM arte_ai_chat_command pending WHERE pending.active_key = c.id_key
                AND JSON_CONTAINS(i.retention_holds, JSON_QUOTE(pending.execution_key)) = 1)
            """;

    private final DatabaseClient database;
    private final TransactionalOperator tx;

    R2dbcAiImages(DatabaseClient database, R2dbcTransactionManager manager) {
        this.database = database;
        this.tx = TransactionalOperator.create(manager);
    }

    Mono<Image> create(ExecutionOwner owner, String conversation, String name, String type, long size,
                       String requestKey, String backend, long reserveBytes, long now) {
        String ownerKey = ownerKey(owner);
        String chat = key(conversation);
        String workspace = key(owner.tenantId(), owner.workspaceId());
        String create = key(requestKey);
        String metadata = key(conversation, name, type, Long.toString(size));
        Mono<Image> work = database.sql("INSERT INTO arte_ai_lock (lock_key) VALUES (:lock) ON DUPLICATE KEY UPDATE lock_key = lock_key")
                .bind("lock", key("ai-image-drafts", workspace)).fetch().rowsUpdated()
                .then(read(database.sql("SELECT * FROM arte_ai_image WHERE owner_key = :owner AND create_key = :create")
                        .bind("owner", ownerKey).bind("create", create)))
                .flatMap(row -> metadata.equals(row.createDigest) ? Mono.just(row) : Mono.error(AiUploadFailure.conflict()))
                .switchIfEmpty(Mono.defer(() -> quota(ownerKey, chat, workspace, reserveBytes, now).then(Mono.defer(() -> {
                    String id = uuid();
                    return database.sql("""
                            INSERT INTO arte_ai_image (artifact_id, owner_key, conversation_key, workspace_key, tenant_id, workspace_id,
                                created_by, purpose, state, row_version, backend, expires_at, created_at, file_name,
                                media_type, byte_size, reserved_bytes, create_key, create_digest, upload_ticket)
                            VALUES (:id, :owner, :chat, :workspace, :tenant, :space, :subject, 'UPLOAD', 'UPLOADING', 1,
                                :backend, :expires, :now, :name, :type, :size, :reserved, :create, :digest, :ticket)
                            """).bind("id", id).bind("owner", ownerKey).bind("chat", chat).bind("workspace", workspace).bind("tenant", owner.tenantId())
                            .bind("space", owner.workspaceId()).bind("subject", owner.subjectId())
                            .bind("backend", backend).bind("expires", now + TTL).bind("now", now)
                            .bind("name", name).bind("type", type).bind("size", size).bind("reserved", reserveBytes)
                            .bind("create", create).bind("digest", metadata).bind("ticket", uuid()).fetch().rowsUpdated()
                            .then(find(owner, conversation, id));
                }))));
        return tx.transactional(work);
    }

    private Mono<Void> quota(String owner, String chat, String workspace, long reserveBytes, long now) {
        return database.sql("""
                        SELECT COUNT(*) AS total,
                            COUNT(CASE WHEN conversation_key = :chat AND state IN ('UPLOADING','PROCESSING','READY') THEN 1 END) AS active_drafts
                        FROM arte_ai_image WHERE owner_key = :owner AND purpose = 'UPLOAD' AND expires_at > :now
                        """).bind("chat", chat).bind("owner", owner).bind("now", now)
                .map((row, ignored) -> row.get("total", Long.class) >= 64 || row.get("active_drafts", Long.class) >= 4)
                .one().flatMap(exceeded -> exceeded ? Mono.error(AiUploadFailure.limit()) : Mono.empty())
                .then(database.sql("""
                        SELECT CAST(COALESCE(SUM(reserved_bytes), 0) AS SIGNED) FROM arte_ai_image
                        WHERE workspace_key = :workspace AND purpose = 'UPLOAD' AND reserved_bytes > 0
                        """).bind("workspace", workspace).mapValue(Long.class).one())
                .flatMap(reserved -> reserved + reserveBytes > 256L * AiImageFiles.MIB
                        ? Mono.error(AiUploadFailure.limit()) : Mono.empty());
    }

    Mono<Image> find(ExecutionOwner owner, String conversation, String id) {
        return read(database.sql("""
                SELECT * FROM arte_ai_image WHERE artifact_id = :id AND owner_key = :owner
                    AND conversation_key = :chat AND purpose = 'UPLOAD'
                """).bind("id", id).bind("owner", ownerKey(owner)).bind("chat", key(conversation)))
                .switchIfEmpty(Mono.error(AiUploadFailure.notFound()));
    }

    Mono<Image> findPreview(ExecutionOwner owner, String chat, String id) {
        return read(database.sql("""
                SELECT * FROM arte_ai_image WHERE artifact_id = :id AND owner_key = :owner AND conversation_key = :chat
                  AND (purpose = 'UPLOAD' OR purpose = 'GENERATED' AND state = 'BOUND')
                """).bind("id", id).bind("owner", ownerKey(owner)).bind("chat", key(chat)));
    }

    Mono<Image> stageGenerated(ExecutionOwner owner, String chat, String id, String backend, long size, String digest,
                               AiImageDecoder.ImageInfo info, long expiresAt, String derivedId) {
        String attempt = uuid();
        return database.sql("""
                        INSERT INTO arte_ai_image
                           (artifact_id, owner_key, conversation_key, workspace_key, tenant_id, workspace_id, created_by,
                            purpose, state, row_version, content_version, backend, object_key, attempt_id, expires_at,
                            created_at, media_type, byte_size, digest, width, height, frames, derivative_id)
                        VALUES (:id, :owner, :chat, :workspace, :tenant, :space, :subject, 'GENERATED', 'PROCESSING',
                            1, 1, :backend, :object, :attempt, :expires, CAST(UNIX_TIMESTAMP(CURRENT_TIMESTAMP(3)) * 1000 AS SIGNED),
                            'image/png', :size, :digest, :width, :height, 1, :derived)
                        ON DUPLICATE KEY UPDATE artifact_id = artifact_id
                        """).bind("id", id).bind("owner", ownerKey(owner)).bind("chat", key(chat))
                .bind("workspace", key(owner.tenantId(), owner.workspaceId())).bind("tenant", owner.tenantId())
                .bind("space", owner.workspaceId()).bind("subject", owner.subjectId()).bind("backend", backend)
                .bind("object", objectKey(id, attempt, false)).bind("attempt", attempt).bind("expires", expiresAt).bind("size", size)
                .bind("digest", digest).bind("width", info.width()).bind("height", info.height()).bind("derived", derivedId).then()
                .then(read(database.sql("""
                        SELECT * FROM arte_ai_image WHERE artifact_id = :id AND owner_key = :owner AND conversation_key = :chat
                          AND purpose = 'GENERATED' AND state = 'PROCESSING' AND digest = :digest AND byte_size = :size
                        """).bind("id", id).bind("owner", ownerKey(owner)).bind("chat", key(chat)).bind("digest", digest).bind("size", size)))
                .switchIfEmpty(Mono.error(AiUploadFailure.conflict()));
    }

    Mono<Void> generatedDerivative(Image row, AiImageDecoder.ImageInfo info, String digest) {
        return database.sql("""
                        INSERT INTO arte_ai_image (artifact_id, owner_key, conversation_key, workspace_key, tenant_id, workspace_id,
                            created_by, purpose, state, row_version, original_id, original_version, transform_version,
                            backend, object_key, expires_at, created_at, media_type, byte_size, digest, width, height, frames)
                        SELECT :derived, owner_key, conversation_key, workspace_key, tenant_id, workspace_id, created_by, 'DERIVED',
                            'READY', 1, artifact_id, content_version, :transform, backend, :object, expires_at, created_at,
                            :type, :size, :digest, :width, :height, 1 FROM arte_ai_image WHERE artifact_id = :id AND state = 'PROCESSING'
                        ON DUPLICATE KEY UPDATE artifact_id = :derived
                        """).bind("derived", row.derived).bind("id", row.id).bind("transform", AiImageDecoder.TRANSFORM)
                .bind("object", objectKey(row.id, row.attempt, true)).bind("type", info.derivativeType())
                .bind("size", info.derivativeSize()).bind("digest", digest).bind("width", info.derivativeWidth())
                .bind("height", info.derivativeHeight()).then()
                .then(derivative(row).filter(image -> digest.equals(image.digest)).switchIfEmpty(Mono.error(AiUploadFailure.conflict()))).then();
    }

    Mono<Image> generated(ExecutionOwner owner, String chat, String id, long version) {
        return read(database.sql("""
                SELECT i.* FROM arte_ai_image i WHERE i.artifact_id = :id AND i.owner_key = :owner AND i.conversation_key = :chat
                  AND i.purpose = 'GENERATED' AND i.state = 'BOUND' AND i.content_version = :version
                  AND EXISTS (SELECT 1 FROM arte_ai_image_link l WHERE l.artifact_id = i.artifact_id
                    AND l.content_version = i.content_version AND l.role = 'OUTPUT' AND l.retired_at IS NULL)
                """).bind("id", id).bind("owner", ownerKey(owner)).bind("chat", key(chat)).bind("version", version));
    }

    Mono<Void> publishGenerated(ExecutionOwner owner, com.arte.ai.pojo.execution.Invocation.ConversationLink chat,
                                String candidate, com.arte.core.pojo.reference.ArtifactRef artifact) {
        return read(database.sql("""
                        SELECT * FROM arte_ai_image WHERE artifact_id = :id AND owner_key = :owner AND conversation_key = :chat
                          AND purpose = 'GENERATED' AND state = 'PROCESSING' AND digest = :digest FOR UPDATE
                        """).bind("id", artifact.artifactId()).bind("owner", ownerKey(owner)).bind("chat", key(chat.conversationId()))
                .bind("digest", artifact.contentDigest())).switchIfEmpty(Mono.error(AiUploadFailure.notFound()))
                .flatMap(row -> update("SET state = 'BOUND', row_version = row_version + 1", row, " AND state = 'PROCESSING'", spec -> spec)
                        .flatMap(won -> won ? link(row, chat.conversationId(), chat.turnId(), candidate, "OUTPUT", 0)
                                : Mono.error(AiUploadFailure.version())));
    }

    Mono<Image> reserve(Image row, String operation, String digest, long now) {
        String attempt = uuid();
        String object = objectKey(row.id, attempt, false);
        return update("""
                SET row_version = row_version + 1, state = 'UPLOADING', attempt_id = :attempt, content_key = :operation,
                    digest = :digest, derivative_id = :derived, object_key = :object, lease_until = :lease,
                    failure_code = NULL, processing_attempts = 0, purged_at = NULL
                """, row, "AND expires_at > :now AND attempt_id IS NULL", spec -> spec
                .bind("attempt", attempt).bind("operation", key(operation)).bind("digest", digest).bind("derived", uuid())
                .bind("object", object).bind("lease", now + INGEST_LEASE).bind("now", now))
                .flatMap(updated -> updated ? internal(row.id) : Mono.error(AiUploadFailure.version()))
                .onErrorMap(org.springframework.dao.DuplicateKeyException.class, ignored -> AiUploadFailure.conflict());
    }

    Mono<Image> staged(Image row) {
        return update("SET state = 'PROCESSING', row_version = row_version + 1, lease_until = 0", row,
                "AND state = 'UPLOADING'", spec -> spec)
                .flatMap(updated -> updated ? internal(row.id) : Mono.error(AiUploadFailure.version()));
    }

    Flux<Image> work(long now, int limit) {
        return database.sql("""
                SELECT * FROM arte_ai_image
                WHERE purpose = 'UPLOAD' AND state IN ('PROCESSING','UPLOADING') AND lease_until <= :now
                    AND expires_at > :now AND attempt_id IS NOT NULL
                ORDER BY lease_until, created_at LIMIT :limit
                """).bind("now", now).bind("limit", limit).map(R2dbcAiImages::row).all();
    }

    Mono<Image> claim(Image row, long now) {
        return update("""
                SET row_version = row_version + 1, lease_until = :lease,
                    processing_attempts = processing_attempts + 1
                """, row, "AND lease_until <= :now AND expires_at > :now", spec -> spec
                .bind("lease", now + WORK_LEASE).bind("now", now))
                .filter(Boolean::booleanValue).flatMap(ignored -> internal(row.id));
    }

    Mono<Void> publish(Image row, AiImageDecoder.ImageInfo image, String sha, long now) {
        return publish(row, image, image.derivativeType(), image.derivativeSize(), image.transform(), sha, now);
    }

    Mono<Void> publishDocument(Image row, long size, String sha, long now) {
        return publish(row, null, "text/plain", size, AiDocumentText.TRANSFORM, sha, now);
    }

    private Mono<Void> publish(Image row, AiImageDecoder.ImageInfo image, String derivativeType,
                               long size, String transform, String sha, long now) {
        Mono<Void> work = update("""
                SET state = 'READY', row_version = row_version + 1, lease_until = NULL,
                    width = :width, height = :height, frames = :frames, failure_code = NULL, reserved_bytes = :reserved
                """, row, "AND state IN ('UPLOADING','PROCESSING') AND lease_until > :now AND expires_at > :now",
                spec -> shapes(spec.bind("now", now).bind("reserved", row.size + size), image, false))
                .flatMap(updated -> {
                    if (!updated) {
                        return Mono.empty();
                    }
                    DatabaseClient.GenericExecuteSpec metadata = database.sql("""
                            INSERT INTO arte_ai_image (artifact_id, owner_key, conversation_key, workspace_key, tenant_id, workspace_id,
                                created_by, purpose, state, row_version, original_id, original_version, transform_version,
                                backend, object_key, expires_at, created_at, media_type, byte_size, digest, width, height, frames)
                            SELECT :derived, owner_key, conversation_key, workspace_key, tenant_id, workspace_id, created_by, 'DERIVED',
                                'READY', 1, artifact_id, content_version, :transform, backend, :object, expires_at, :now,
                                :type, :size, :digest, :width, :height, :frames FROM arte_ai_image WHERE artifact_id = :id
                            """).bind("derived", row.derived).bind("transform", transform)
                            .bind("object", objectKey(row.id, row.attempt, true)).bind("now", now)
                            .bind("type", derivativeType).bind("size", size).bind("digest", sha).bind("id", row.id);
                    return shapes(metadata, image, true).then();
                });
        return tx.transactional(work);
    }

    private static DatabaseClient.GenericExecuteSpec shapes(DatabaseClient.GenericExecuteSpec spec,
                                                            AiImageDecoder.ImageInfo image, boolean derivative) {
        if (image == null) {
            return spec.bindNull("width", Integer.class).bindNull("height", Integer.class).bindNull("frames", Integer.class);
        }
        return spec.bind("width", derivative ? image.derivativeWidth() : image.width())
                .bind("height", derivative ? image.derivativeHeight() : image.height())
                .bind("frames", derivative ? image.sampleFrames() : image.frames());
    }

    Mono<Void> failed(Image row, String failure, long now, boolean retry) {
        if (retry) {
            return update("SET row_version = row_version + 1, lease_until = :retry, failure_code = :failure", row,
                    "AND state IN ('UPLOADING','PROCESSING')", spec -> spec.bind("retry", now + RETRY_DELAY).bind("failure", failure)).then();
        }
        return update("""
                SET state = 'FAILED', row_version = row_version + 1, lease_until = NULL, failure_code = :failure,
                    purge_at = :purge
                """, row, "AND state IN ('UPLOADING','PROCESSING')", spec -> spec
                .bind("failure", failure).bind("purge", failure.equals(AiUploadFailure.INTERRUPTED)
                        ? now : safePurgeTime(row, now))).then();
    }

    Mono<Image> remove(Image row, String operation, long expected, long now) {
        String request = key(operation);
        if (request.equals(row.removeKey)) {
            return row.removeVersion != null && row.removeVersion == expected ? Mono.just(row) : Mono.error(AiUploadFailure.conflict());
        }
        if (row.state.equals("BOUND")) {
            return Mono.error(new AiUploadFailure("IMAGE_ALREADY_BOUND", 409, com.arte.core.enums.ResultCodeEnum.AI_VERSION_CONFLICT));
        }
        if (row.version != expected) {
            return Mono.error(AiUploadFailure.version());
        }
        if (row.state.equals("REMOVED") || row.state.equals("EXPIRED")) {
            return Mono.just(row);
        }
        return update("""
                SET state = 'REMOVED', row_version = row_version + 1, lease_until = NULL,
                    remove_key = :operation, remove_version = :expected, purge_at = :purge
                """, row, "AND state <> 'BOUND'", spec -> spec.bind("operation", request).bind("expected", expected)
                .bind("purge", safePurgeTime(row, now)))
                .flatMap(updated -> updated ? internal(row.id) : internal(row.id).flatMap(current ->
                        request.equals(current.removeKey) && current.removeVersion != null && current.removeVersion == expected
                                ? Mono.just(current) : Mono.error(AiUploadFailure.version())))
                .onErrorMap(org.springframework.dao.DuplicateKeyException.class, ignored -> AiUploadFailure.conflict());
    }

    Mono<Void> expire(long now) {
        return database.sql("""
                UPDATE arte_ai_image i SET state = 'EXPIRED', row_version = row_version + 1, lease_until = NULL,
                    purge_at = GREATEST(COALESCE(purge_at, :now), :now)
                WHERE i.purpose IN ('UPLOAD','GENERATED') AND i.state IN ('UPLOADING','PROCESSING','READY','FAILED') AND i.expires_at <= :now
                    AND (i.lease_until IS NULL OR i.lease_until <= :now)
                    AND NOT EXISTS (SELECT 1 FROM arte_ai_image_link l WHERE l.artifact_id = i.artifact_id
                        AND l.content_version = i.content_version AND l.retired_at IS NULL)
                ORDER BY expires_at LIMIT 32
                """).bind("now", now).fetch().rowsUpdated().then();
    }

    Mono<Void> retire(ExecutionOwner owner, String chat, String id, long version, String turn, long now) {
        String chatKey = key(chat);
        Mono<Void> work = lockConversation(chatKey).then(read(database.sql("""
                SELECT * FROM arte_ai_image WHERE artifact_id = :id AND owner_key = :owner AND conversation_key = :chat
                    AND content_version = :version AND purpose IN ('UPLOAD','GENERATED') AND state IN ('BOUND','REMOVED') FOR UPDATE
                """).bind("id", id).bind("owner", ownerKey(owner)).bind("chat", chatKey).bind("version", version)))
                .switchIfEmpty(Mono.error(AiUploadFailure.notFound())).flatMap(row -> database.sql("""
                        SELECT 1 FROM arte_ai_image_link WHERE artifact_id = :id AND content_version = :version
                            AND conversation_key = :chat AND turn_id = :turn LIMIT 1
                        """).bind("id", id).bind("version", version).bind("chat", chatKey).bind("turn", turn)
                        .mapValue(Integer.class).one().switchIfEmpty(Mono.error(AiUploadFailure.notFound()))
                        .then(database.sql("""
                                UPDATE arte_ai_image_link SET retired_at = :now
                                WHERE ((artifact_id = :id AND content_version = :version) OR artifact_id = :derived)
                                    AND conversation_key = :chat AND turn_id = :turn AND retired_at IS NULL
                                """).bind("id", id).bind("derived", row.derived == null ? "" : row.derived)
                                .bind("chat", chatKey).bind("turn", turn).bind("version", version).bind("now", now)
                                .fetch().rowsUpdated())
                        .then(database.sql("""
                                UPDATE arte_ai_image i JOIN arte_ai_conversation c ON c.id_key = i.conversation_key
                                SET i.purge_at = :now, i.retention_holds =
                                """ + IN_FLIGHT + """
                                WHERE i.artifact_id = :id AND i.state = 'BOUND' AND i.purge_at IS NULL
                                """ + NO_REFERENCES).bind("id", id).bind("now", now).fetch().rowsUpdated())
                        .then(scheduleRetired(row, now)));
        return tx.transactional(work);
    }

    Mono<Void> scheduleUnreferenced(long now) {
        return database.sql("""
                SELECT i.* FROM arte_ai_image i JOIN arte_ai_conversation c ON c.id_key = i.conversation_key
                WHERE i.purpose IN ('UPLOAD','GENERATED') AND i.state = 'BOUND' AND i.purge_at <= :now AND
                """ + NO_RETAINED_INVOCATIONS + NO_REFERENCES + """
                ORDER BY i.purge_at, i.artifact_id LIMIT 32
                """).bind("now", now).map(R2dbcAiImages::row).all().concatMap(row ->
                tx.transactional(lockConversation(row.chatKey).then(scheduleRetired(row, now))), 1).then();
    }

    private Mono<Integer> lockConversation(String chatKey) {
        return database.sql("SELECT 1 FROM arte_ai_conversation WHERE id_key = :chat FOR UPDATE")
                .bind("chat", chatKey).mapValue(Integer.class).one().switchIfEmpty(Mono.error(AiUploadFailure.notFound()));
    }

    private Mono<Void> scheduleRetired(Image row, long now) {
        return database.sql("""
                UPDATE arte_ai_image i JOIN arte_ai_conversation c ON c.id_key = i.conversation_key
                SET i.state = 'REMOVED', i.row_version = i.row_version + 1, i.unreferenced_at = :now,
                    i.purge_at = :now, i.retention_holds = NULL
                WHERE i.artifact_id = :id AND i.state = 'BOUND' AND i.purge_at <= :now AND
                """ + NO_RETAINED_INVOCATIONS + NO_REFERENCES)
                .bind("id", row.id).bind("now", now).fetch().rowsUpdated().then();
    }

    Mono<Boolean> retentionOverdue(long now) {
        return database.sql("""
                SELECT 1 FROM arte_ai_image WHERE unreferenced_at <= :deadline AND purged_at IS NULL LIMIT 1
                """).bind("deadline", now - Duration.ofDays(7).toMillis()).mapValue(Integer.class).one().hasElement();
    }

    Flux<Image> purgeDue(long now) {
        return database.sql("""
                SELECT * FROM arte_ai_image WHERE purpose IN ('UPLOAD','GENERATED') AND state IN ('EXPIRED','REMOVED','FAILED')
                    AND purge_at <= :now ORDER BY purge_at LIMIT 16
                """).bind("now", now).map(R2dbcAiImages::row).all();
    }

    Mono<Image> claimPurge(Image row, long now) {
        return update("SET row_version = row_version + 1, purge_at = :lease", row, """
                AND purge_at <= :now AND NOT EXISTS (SELECT 1 FROM arte_ai_image_link l
                    WHERE l.artifact_id = :id AND l.retired_at IS NULL)
                AND NOT EXISTS (SELECT 1 FROM arte_ai_image_link l WHERE l.artifact_id = :derived AND l.retired_at IS NULL)
                """, spec -> spec.bind("lease", now + WORK_LEASE).bind("now", now)
                .bind("derived", row.derived == null ? row.id : row.derived))
                .filter(Boolean::booleanValue).flatMap(ignored -> internal(row.id));
    }

    Mono<Void> purged(Image row, long now) {
        Mono<Void> work = update("""
                SET row_version = row_version + 1, object_key = NULL, derivative_id = NULL,
                    digest = CASE WHEN state = 'FAILED' THEN digest ELSE NULL END,
                    attempt_id = NULL, purge_at = NULL, purged_at = :now, reserved_bytes = CASE WHEN state = 'FAILED' AND failure_code IN ('IMAGE_STORAGE_UNAVAILABLE', 'IMAGE_UPLOAD_INTERRUPTED')
                        THEN reserved_bytes ELSE 0 END,
                    file_name = CASE WHEN state = 'FAILED' THEN file_name ELSE NULL END
                """, row, "", spec -> spec.bind("now", now))
                .flatMap(updated -> updated && row.derived != null ? database.sql("""
                        DELETE FROM arte_ai_image WHERE artifact_id = :derived AND original_id = :id
                        """).bind("derived", row.derived).bind("id", row.id).fetch().rowsUpdated().then() : Mono.empty());
        return tx.transactional(work);
    }

    Mono<Void> forgetExpired(long now) {
        return database.sql("""
                DELETE FROM arte_ai_image WHERE purpose = 'UPLOAD' AND state IN ('EXPIRED','REMOVED')
                    AND purged_at <= :before AND purge_at IS NULL AND attempt_id IS NULL
                    AND NOT EXISTS (SELECT 1 FROM arte_ai_image_link l WHERE l.artifact_id = arte_ai_image.artifact_id)
                ORDER BY purged_at LIMIT 32
                """).bind("before", now - Duration.ofDays(30).toMillis()).fetch().rowsUpdated().then();
    }

    Mono<Image> derivative(Image original) {
        if (original.derived == null) {
            return Mono.empty();
        }
        return read(database.sql("""
                SELECT * FROM arte_ai_image WHERE artifact_id = :id AND purpose = 'DERIVED' AND state = 'READY'
                    AND original_id = :original AND original_version = :version
                """).bind("id", original.derived).bind("original", original.id).bind("version", original.contentVersion));
    }

    Mono<Boolean> referenced(String id, long contentVersion) {
        return database.sql("""
                SELECT 1 FROM arte_ai_image_link WHERE artifact_id = :id AND content_version = :version
                    AND retired_at IS NULL LIMIT 1
                """).bind("id", id).bind("version", contentVersion).mapValue(Integer.class).one().hasElement();
    }

    Flux<Image> bound(ExecutionOwner owner, String chat, List<String> artifacts) {
        return database.sql("""
                        SELECT i.* FROM arte_ai_image i WHERE i.artifact_id IN (:ids)
                            AND i.owner_key = :owner AND i.conversation_key = :chat
                        AND i.purpose IN ('UPLOAD','GENERATED') AND i.state = 'BOUND'
                            AND EXISTS (SELECT 1 FROM arte_ai_image_link l WHERE l.artifact_id = i.artifact_id
                            AND l.content_version = i.content_version AND l.retired_at IS NULL)
                        """).bind("ids", artifacts).bind("owner", ownerKey(owner)).bind("chat", key(chat))
                .map(R2dbcAiImages::row).all();
    }

    Mono<Void> bind(Image original, Image derivative, String chat, String turn, String candidate, int position) {
        if ("BOUND".equals(original.state)) {
            return database.sql("""
                            SELECT 1 FROM arte_ai_image i WHERE i.artifact_id = :id AND i.state = 'BOUND' AND i.purpose = 'GENERATED'
                            AND EXISTS (SELECT 1 FROM arte_ai_image_link l WHERE l.artifact_id = i.artifact_id
                                AND l.content_version = i.content_version AND l.role = 'OUTPUT' AND l.retired_at IS NULL)
                            FOR UPDATE
                            """).bind("id", original.id).mapValue(Integer.class).one().switchIfEmpty(Mono.error(AiUploadFailure.version()))
                    .then(link(original, chat, turn, candidate, "ORIGINAL", position))
                    .then(link(derivative, chat, turn, candidate, "INPUT", position));
        }
        return update("SET state = 'BOUND', row_version = row_version + 1, reserved_bytes = 0", original, """
                AND state = 'READY' AND expires_at > CAST(UNIX_TIMESTAMP(CURRENT_TIMESTAMP(3)) * 1000 AS SIGNED)
                """, spec -> spec).flatMap(updated -> updated
                ? link(original, chat, turn, candidate, "ORIGINAL", position)
                .then(link(derivative, chat, turn, candidate, "INPUT", position))
                : Mono.error(AiUploadFailure.version()));
    }

    Flux<DocumentLink> documents(ExecutionOwner owner, String chat, List<String> turns) {
        return database.sql("""
                        SELECT DISTINCT l.turn_id, i.artifact_id, i.content_version, i.file_name, i.media_type, i.byte_size
                        FROM arte_ai_image_link l JOIN arte_ai_image i ON l.artifact_id = i.artifact_id
                        WHERE i.owner_key = :owner AND i.conversation_key = :chat AND l.conversation_key = :chat
                          AND l.turn_id IN (:turns) AND l.content_version = i.content_version AND l.retired_at IS NULL
                          AND l.role = 'ORIGINAL' AND i.purpose = 'UPLOAD' AND i.state = 'BOUND'
                          AND i.media_type IN (:pdf, :docx)
                        ORDER BY l.turn_id, i.artifact_id
                        """).bind("owner", ownerKey(owner)).bind("chat", key(chat)).bind("turns", turns)
                .bind("pdf", AiDocumentText.PDF).bind("docx", AiDocumentText.DOCX)
                .map((row, metadata) -> new DocumentLink(row.get("turn_id", String.class), row.get("artifact_id", String.class),
                        row.get("content_version", Long.class), row.get("file_name", String.class), row.get("media_type", String.class),
                        row.get("byte_size", Long.class))).all();
    }

    /**
     * 历史中仍有有效引用的文档下载元数据。
     *
     * @author CYLJ126 ≧◔◡◔≦
     * @since 2026/12/3 17:40 ✾
     */
    record DocumentLink(String turnId, String artifactId, long contentVersion, String name, String mediaType, long size) {
    }

    private Mono<Void> link(Image image, String chat, String turn, String candidate, String role, int position) {
        return database.sql("""
                        INSERT INTO arte_ai_image_link
                            (artifact_id, content_version, conversation_key, turn_id, candidate_id, role, position_no)
                        VALUES (:id, :version, :chat, :turn, :candidate, :role, :position)
                        """).bind("id", image.id).bind("version", image.contentVersion).bind("chat", key(chat)).bind("turn", turn)
                .bind("candidate", candidate).bind("role", role).bind("position", position).fetch().rowsUpdated().then();
    }

    Mono<Image> internal(String id) {
        return read(database.sql("SELECT * FROM arte_ai_image WHERE artifact_id = :id").bind("id", id));
    }

    private Mono<Boolean> update(String set, Image row, String conditions,
                                 java.util.function.UnaryOperator<DatabaseClient.GenericExecuteSpec> bind) {
        return bind.apply(database.sql("UPDATE arte_ai_image " + set + " WHERE artifact_id = :id AND row_version = :version " + conditions)
                .bind("id", row.id).bind("version", row.version)).fetch().rowsUpdated().map(count -> count == 1);
    }

    private static Mono<Image> read(DatabaseClient.GenericExecuteSpec statement) {
        return statement.map(R2dbcAiImages::row).one();
    }

    private static Image row(Row row, io.r2dbc.spi.RowMetadata ignored) {
        return new Image(row.get("artifact_id", String.class), row.get("conversation_key", String.class),
                row.get("state", String.class), row.get("row_version", Long.class),
                row.get("content_version", Long.class), row.get("file_name", String.class), row.get("media_type", String.class),
                row.get("byte_size", Long.class), row.get("expires_at", Long.class), row.get("backend", String.class),
                row.get("object_key", String.class), row.get("attempt_id", String.class), row.get("lease_until", Long.class),
                row.get("digest", String.class), row.get("upload_ticket", String.class), row.get("derivative_id", String.class),
                row.get("width", Integer.class), row.get("height", Integer.class), row.get("frames", Integer.class),
                row.get("create_digest", String.class), row.get("content_key", String.class), row.get("remove_key", String.class),
                row.get("remove_version", Long.class), row.get("failure_code", String.class), row.get("processing_attempts", Integer.class));
    }

    static String objectKey(String id, String attempt, boolean derived) {
        return "arte-ai/images/v1/" + id + "/" + attempt + "/" + (derived ? "normalized" : "original");
    }

    private static long safePurgeTime(Image row, long now) {
        return row.leaseUntil == null ? now : Math.max(row.leaseUntil + WORK_LEASE, now);
    }

    private static String ownerKey(ExecutionOwner owner) {
        return key(owner.tenantId(), owner.workspaceId(), owner.subjectId());
    }

    private static String uuid() {
        return UUID.randomUUID().toString();
    }

    /**
     * 草稿行快照。内容版本标识不可变字节，行版本独立仲裁上传、发布和回收。
     *
     * @author CYLJ126 ≧◔◡◔≦
     * @since 2026/12/3 12:00 ✾
     */
    record Image(String id, String chatKey, String state, long version, long contentVersion, String name, String type, long size,
                 long expires, String backend, String object, String attempt, Long leaseUntil, String digest, String ticket,
                 String derived, Integer width, Integer height, Integer frames, String createDigest, String contentKey,
                 String removeKey, Long removeVersion, String failure, int processingAttempts) {}
}
