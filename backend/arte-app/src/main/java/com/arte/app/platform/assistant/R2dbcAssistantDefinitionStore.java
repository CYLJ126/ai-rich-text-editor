package com.arte.app.platform.assistant;

import com.arte.ai.pojo.assistant.Assistants.Content;
import com.arte.ai.pojo.assistant.Assistants.Draft;
import com.arte.ai.pojo.assistant.Assistants.Release;
import com.arte.ai.pojo.assistant.Assistants.Resource;
import com.arte.ai.pojo.assistant.Assistants.State;
import com.arte.app.platform.persistence.PlatformJson;
import com.arte.core.pojo.platform.Scope;
import io.r2dbc.spi.Row;
import org.springframework.r2dbc.core.DatabaseClient;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;

import static com.arte.ai.application.assistant.AssistantDefinitions.contentDigest;
import static com.arte.app.platform.assistant.R2dbcAssistantManagement.check;
import static com.arte.app.platform.assistant.R2dbcAssistantManagement.error;
import static com.arte.app.platform.assistant.R2dbcAssistantManagement.written;
import static com.arte.core.enums.platform.PlatformErrorCodeEnum.AUTHORITY_UNAVAILABLE;
import static com.arte.core.enums.platform.PlatformErrorCodeEnum.NOT_FOUND;

/**
 * 保存助手资源与草稿并追加固定发布版本，读取发布时复核内容摘要。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/12/02 13:28 ✾
 */
final class R2dbcAssistantDefinitionStore {
    private final DatabaseClient database;
    private final PlatformJson json;

    R2dbcAssistantDefinitionStore(DatabaseClient database, PlatformJson json) {
        this.database = database;
        this.json = json;
    }

    Mono<Resource> findResource(Scope scope, String id, boolean lock) {
        return scoped(scope, """
                        SELECT * FROM arte_ai_assistant_resource WHERE tenant_id = :tenant AND workspace_id = :workspace AND assistant_id = :id
                        """ + locking(lock)).bind("id", id).map((row, metadata) -> resource(row)).one().switchIfEmpty(Mono.error(() -> error(NOT_FOUND)));
    }

    Flux<Release> versions(String id, long after, int limit) {
        return database.sql("""
                                SELECT * FROM arte_ai_assistant_release WHERE assistant_id = :id AND release_version > :after
                                ORDER BY release_version LIMIT :limit FOR UPDATE
                                """).bind("id", id).bind("after", after).bind("limit", limit)
                        .map((row, metadata) -> release(row)).all();
    }

    Mono<Draft> draft(String id, boolean lock) {
        return database.sql("SELECT * FROM arte_ai_assistant_draft WHERE assistant_id = :id" + locking(lock)).bind("id", id)
                .map((row, metadata) -> new Draft(id, row.get("draft_revision", Long.class), content(row),
                        row.get("updated_by", String.class), time(row, "updated_at"))).one()
                .switchIfEmpty(Mono.error(() -> error(AUTHORITY_UNAVAILABLE)));
    }

    Mono<Release> release(String id, long version, boolean lock) {
        return database.sql("SELECT * FROM arte_ai_assistant_release WHERE assistant_id = :id AND release_version = :version" + locking(lock))
                .bind("id", id).bind("version", version).map((row, metadata) -> release(row)).one()
                .switchIfEmpty(Mono.error(() -> error(NOT_FOUND)));
    }

    Mono<Void> insert(Resource resource, Draft draft) {
        DatabaseClient.GenericExecuteSpec content = contentBindings(database.sql("""
                        INSERT INTO arte_ai_assistant_draft (assistant_id, draft_revision, display_name, description, system_instruction,
                            expected_output, example_prompts, updated_by, updated_at)
                        VALUES (:id, 1, :name, :description, :instruction, :output, :prompts, :subject, :at)
                        """), draft.content()).bind("id", resource.id()).bind("subject", draft.updatedBy()).bind("at", utc(draft.updatedAt()));
        return written(scoped(resource.scope(), """
                        INSERT INTO arte_ai_assistant_resource (assistant_id, tenant_id, workspace_id, chat_profile_id, state,
                            current_release_version, version, created_by, created_at, updated_by, updated_at)
                        VALUES (:id, :tenant, :workspace, :profile, 0, NULL, 0, :subject, :at, :subject, :at)
                        """).bind("id", resource.id()).bind("profile", resource.profileId()).bind("subject", resource.createdBy())
                .bind("at", utc(resource.createdAt()))).then(written(content));
    }

    Mono<Void> insert(Release release) {
        return written(contentBindings(database.sql("""
                        INSERT INTO arte_ai_assistant_release (assistant_id, release_version, source_draft_revision, trial_id,
                            schema_version, content_digest, published_by, published_at, display_name, description,
                            system_instruction, expected_output, example_prompts)
                        VALUES (:id, :version, :revision, :trial, 1, :digest, :subject, :at, :name, :description, :instruction, :output, :prompts)
                        """), release.content()).bind("id", release.assistantId()).bind("version", release.version()).bind("revision", release.draftRevision())
                .bind("trial", release.trialId()).bind("digest", release.contentDigest()).bind("subject", release.publishedBy()).bind("at", utc(release.publishedAt())));
    }

    Mono<Void> replaceDraft(Draft draft, long expected) {
        return written(contentBindings(database.sql("""
                        UPDATE arte_ai_assistant_draft SET draft_revision = :revision, display_name = :name, description = :description,
                            system_instruction = :instruction, expected_output = :output, example_prompts = :prompts,
                            updated_by = :subject, updated_at = :at WHERE assistant_id = :id AND draft_revision = :expected
                        """), draft.content()).bind("id", draft.assistantId()).bind("revision", draft.revision()).bind("expected", expected)
                .bind("subject", draft.updatedBy()).bind("at", utc(draft.updatedAt())));
    }

    Mono<Void> replaceResource(Resource resource, long expected) {
        DatabaseClient.GenericExecuteSpec update = scoped(resource.scope(), """
                        UPDATE arte_ai_assistant_resource SET state = :state, current_release_version = :release,
                            version = :version, updated_by = :subject, updated_at = :at
                        WHERE tenant_id = :tenant AND workspace_id = :workspace AND assistant_id = :id AND version = :expected
                        """).bind("id", resource.id()).bind("state", resource.state().code()).bind("version", resource.version())
                .bind("expected", expected).bind("subject", resource.updatedBy()).bind("at", utc(resource.updatedAt()));
        return written(resource.releaseVersion() == null ? update.bindNull("release", Long.class) : update.bind("release", resource.releaseVersion()));
    }

    private DatabaseClient.GenericExecuteSpec contentBindings(DatabaseClient.GenericExecuteSpec spec, Content content) {
        return spec.bind("name", content.displayName()).bind("description", content.description()).bind("instruction", content.systemInstruction())
                .bind("output", content.expectedOutput()).bind("prompts", json.write(content.examplePrompts()));
    }

    private DatabaseClient.GenericExecuteSpec scoped(Scope scope, String sql) {
        return database.sql(sql).bind("tenant", scope.tenantId()).bind("workspace", scope.workspaceId());
    }

    private Content content(Row row) {
        return new Content(row.get("display_name", String.class), row.get("description", String.class), row.get("system_instruction", String.class),
                row.get("expected_output", String.class), List.of(json.read(row.get("example_prompts", String.class), String[].class)));
    }

    Resource resource(Row row) {
        return new Resource(row.get("assistant_id", String.class), new Scope(row.get("tenant_id", String.class), row.get("workspace_id", String.class)),
                row.get("chat_profile_id", String.class), State.fromCode(row.get("state", Integer.class)), row.get("current_release_version", Long.class),
                row.get("version", Long.class), row.get("created_by", String.class), time(row, "created_at"), row.get("updated_by", String.class), time(row, "updated_at"));
    }

    private Release release(Row row) {
        Content content = content(row);
        String digest = row.get("content_digest", String.class);
        check(row.get("schema_version", Integer.class) == 1 && contentDigest(content).equals(digest), AUTHORITY_UNAVAILABLE);
        return new Release(row.get("assistant_id", String.class), row.get("release_version", Long.class), row.get("source_draft_revision", Long.class),
                row.get("trial_id", String.class), digest, content, row.get("published_by", String.class), time(row, "published_at"));
    }

    private static LocalDateTime utc(Instant value) {
        return LocalDateTime.ofInstant(value, ZoneOffset.UTC);
    }

    private static Instant time(Row row, String name) {
        return row.get(name, LocalDateTime.class).toInstant(ZoneOffset.UTC);
    }

    private static String locking(boolean lock) {
        return lock ? " FOR UPDATE" : "";
    }
}
