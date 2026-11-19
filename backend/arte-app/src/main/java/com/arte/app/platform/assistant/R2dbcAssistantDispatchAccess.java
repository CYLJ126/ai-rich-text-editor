package com.arte.app.platform.assistant;

import com.arte.ainew.application.assistant.DefaultAssistantManager;
import com.arte.ainew.application.support.AdmissionException;
import com.arte.ainew.common.execution.ExecutionContext;
import com.arte.ainew.common.execution.ExecutionOwners;
import com.arte.ainew.pojo.assistant.Assistants.Content;
import com.arte.ainew.pojo.assistant.Assistants.State;
import com.arte.ainew.pojo.assistant.Assistants.Trial;
import com.arte.ainew.pojo.context.ContextSnapshot;
import com.arte.ainew.spi.persistence.ContextSnapshotReader;
import com.arte.app.platform.persistence.PlatformJson;
import com.arte.app.platform.persistence.R2dbcResourceAcl;
import com.arte.core.application.workspace.WorkspaceAccessSupport.WorkspaceSnapshot;
import com.arte.core.enums.ResultCodeEnum;
import com.arte.core.enums.access.ResourceOwnershipTypeEnum;
import com.arte.core.exception.platform.PlatformException;
import com.arte.core.pojo.access.ResourceDescriptor;
import com.arte.core.pojo.access.ResourceOwnership;
import com.arte.core.pojo.access.ResourceRef;
import com.arte.core.pojo.platform.Scope;
import com.arte.core.spi.platform.PublicTransactionRunner;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;

import java.time.Clock;
import java.util.List;

import static com.arte.core.constant.platform.PlatformActions.ASSISTANT_EDIT;
import static com.arte.core.constant.platform.PlatformActions.ASSISTANT_USE;
import static com.arte.core.constant.platform.PlatformResourceTypes.ASSISTANT;

/**
 * 模型派发事务内复核已发布助手或本人试用的授权与固定指令。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/19 22:15 ✾
 */
@Component
@ConditionalOnProperty(prefix = "arte", name = {"ai-new.enabled", "ai-new-execution.enabled", "ai-new-assistant.enabled"}, havingValue = "true")
public final class R2dbcAssistantDispatchAccess {
    private final DatabaseClient database;
    private final PublicTransactionRunner transactions;
    private final ContextSnapshotReader snapshots;
    private final PlatformJson json;
    private final R2dbcResourceAcl acl;

    public R2dbcAssistantDispatchAccess(DatabaseClient database, PublicTransactionRunner transactions, ContextSnapshotReader snapshots,
                                       PlatformJson json, @Qualifier("platformWorkspaceClock") Clock clock) {
        this.database = database;
        this.transactions = transactions;
        this.snapshots = snapshots;
        this.json = json;
        this.acl = new R2dbcResourceAcl(database, json, clock);
    }

    public Mono<Void> require(WorkspaceSnapshot workspace, ExecutionContext context, ContextSnapshot snapshot) {
        return transactions.requireWritable().then(Mono.defer(() -> {
            Scope scope = workspace.workspace().scope();
            var source = snapshot.assistant();
            if (source == null) return Mono.empty();
            var resource = database.sql("""
                    SELECT assistant_id, state, version, created_by FROM arte_ai_assistant_resource
                    WHERE tenant_id = :tenant AND workspace_id = :workspace AND assistant_id = :id
                    """ + (source.profile() == null ? "" : " AND chat_profile_id = :profile") + " FOR UPDATE")
                    .bind("tenant", scope.tenantId()).bind("workspace", scope.workspaceId()).bind("id", source.assistantId());
            if (source.profile() != null) resource = resource.bind("profile", source.profile().id());
            return resource.map((row, metadata) -> new ResourceDescriptor(new ResourceRef(scope.tenantId(), ASSISTANT, row.get("assistant_id", String.class)),
                            new ResourceOwnership(ResourceOwnershipTypeEnum.WORKSPACE, scope.tenantId(), scope.workspaceId()),
                            State.fromCode(row.get("state", Integer.class)).name(), row.get("version", Long.class), row.get("created_by", String.class)))
                    .one().filter(found -> source.profile() == null ? !State.DISABLED.name().equals(found.domainState())
                            : State.ACTIVE.name().equals(found.domainState()))
                    .switchIfEmpty(Mono.error(R2dbcAssistantDispatchAccess::unavailable)).flatMap(found ->
                            acl.allows(found, workspace, source.profile() == null ? List.of(ASSISTANT_EDIT, ASSISTANT_USE) : List.of(ASSISTANT_USE))
                                    .onErrorMap(PlatformException.class, failure -> unavailable())
                                    .flatMap(allowed -> !allowed ? Mono.error(unavailable()) : source.profile() == null
                                            ? requireTrial(context, snapshot) : requireRelease(snapshot)));
        }));
    }

    private Mono<Void> requireRelease(ContextSnapshot snapshot) {
        var source = snapshot.assistant();
        return database.sql("""
                SELECT source_draft_revision, content_digest, schema_version, display_name, description, system_instruction, expected_output,
                       example_prompts FROM arte_ai_assistant_release WHERE assistant_id = :id AND release_version = :version FOR UPDATE
                """).bind("id", source.assistantId()).bind("version", DefaultAssistantManager.parseVersion(source.profile().version()))
                .map((row, metadata) -> {
                    var content = new Content(row.get("display_name", String.class), row.get("description", String.class),
                            row.get("system_instruction", String.class), row.get("expected_output", String.class),
                            List.of(json.read(row.get("example_prompts", String.class), String[].class)));
                    String digest = row.get("content_digest", String.class);
                    if (row.get("schema_version", Integer.class) != 1 || !DefaultAssistantManager.contentDigest(content).equals(digest)) {
                        throw new PlatformException(com.arte.core.enums.platform.PlatformErrorCodeEnum.AUTHORITY_UNAVAILABLE, "assistant-release");
                    }
                    return source.revision() == row.get("source_draft_revision", Long.class) && source.contentDigest().equals(digest)
                            && source.displayName().equals(content.displayName())
                            && PlatformAssistantExecutionAccess.hasInstruction(snapshot, PlatformAssistantExecutionAccess.instruction(content));
                }).one().filter(Boolean::booleanValue).switchIfEmpty(Mono.error(R2dbcAssistantDispatchAccess::unavailable)).then();
    }

    private Mono<Void> requireTrial(ExecutionContext context, ContextSnapshot snapshot) {
        var source = snapshot.assistant();
        return database.sql("""
                SELECT draft_revision, actor_id, content_digest, context_snapshot_id, invocation_id
                FROM arte_ai_assistant_trial WHERE assistant_id = :assistant AND trial_id = :trial FOR UPDATE
                """).bind("assistant", source.assistantId()).bind("trial", source.trialId())
                .map((row, metadata) -> new Trial(source.trialId(), source.assistantId(), row.get("draft_revision", Long.class),
                        row.get("actor_id", String.class), row.get("content_digest", String.class),
                        row.get("context_snapshot_id", String.class), row.get("invocation_id", String.class))).one()
                .filter(trial -> trial.invocationId().equals(context.executionId()) && trial.actorId().equals(context.authorization().principal().subjectId()))
                .flatMap(trial -> snapshots.findSnapshot(ExecutionOwners.from(context), trial.snapshotId())
                        .filter(saved -> snapshot.equals(saved) && PlatformAssistantExecutionAccess.matches(trial, saved)))
                .switchIfEmpty(Mono.error(R2dbcAssistantDispatchAccess::unavailable)).then();
    }

    private static AdmissionException unavailable() {
        return new AdmissionException(ResultCodeEnum.AI_CONFIGURATION_NOT_AVAILABLE);
    }
}
