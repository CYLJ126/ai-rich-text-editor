package com.arte.app.platform.assistant;

import com.arte.ainew.application.assistant.DefaultAssistantManager;
import com.arte.ainew.application.support.AdmissionException;
import com.arte.ainew.common.execution.AcceptedExecution;
import com.arte.ainew.common.execution.ExecutionContext;
import com.arte.ainew.common.execution.ExecutionOwners;
import com.arte.ainew.pojo.assistant.Assistants.Content;
import com.arte.ainew.pojo.assistant.Assistants.ConversationAssistant;
import com.arte.ainew.pojo.assistant.Assistants.Draft;
import com.arte.ainew.pojo.assistant.Assistants.Page;
import com.arte.ainew.pojo.assistant.Assistants.State;
import com.arte.ainew.pojo.assistant.Assistants.Summary;
import com.arte.ainew.pojo.assistant.Assistants.Trial;
import com.arte.ainew.pojo.assistant.Assistants.TrialHistory;
import com.arte.ainew.pojo.context.AssistantSource;
import com.arte.ainew.pojo.context.ContextSnapshot;
import com.arte.ainew.spi.assistant.AssistantContextAccess;
import com.arte.ainew.spi.persistence.ContextSnapshotReader;
import com.arte.ainew.spi.persistence.ExecutionLookupStore;
import com.arte.app.platform.ai.R2dbcContextSnapshotStore;
import com.arte.app.platform.identity.R2dbcRbacIdentityService;
import com.arte.app.platform.persistence.PlatformJson;
import com.arte.app.platform.persistence.R2dbcResourceAcl;
import com.arte.app.platform.workspace.R2dbcWorkspaceAccessStore;
import com.arte.core.application.workspace.WorkspaceAccessSupport.WorkspaceSnapshot;
import com.arte.core.enums.access.ResourceOwnershipTypeEnum;
import com.arte.core.enums.platform.PlatformErrorCodeEnum;
import com.arte.core.exception.platform.PlatformException;
import com.arte.core.pojo.access.ResourceDescriptor;
import com.arte.core.pojo.access.ResourceOwnership;
import com.arte.core.pojo.access.ResourceRef;
import com.arte.core.pojo.platform.ExecutionOwner;
import com.arte.core.pojo.platform.Scope;
import com.arte.core.pojo.reference.DefinitionRef;
import com.arte.core.spi.platform.PublicTransactionRunner;
import io.r2dbc.spi.Row;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;

import java.time.Clock;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;

import static com.arte.core.constant.platform.PlatformActions.ASSISTANT_EDIT;
import static com.arte.core.constant.platform.PlatformActions.ASSISTANT_READ;
import static com.arte.core.constant.platform.PlatformActions.ASSISTANT_USE;
import static com.arte.core.constant.platform.PlatformResourceTypes.ASSISTANT;
import static com.arte.core.enums.ResultCodeEnum.*;

/**
 * 同库响应式冻结助手试用输入，查询试用历史并读取会话指向的固定助手发布版本。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/20 00:37 ✾
 */
@Component
@ConditionalOnProperty(prefix = "arte", name = {"ai-new.enabled", "ai-new-execution.enabled", "ai-new-assistant.enabled"}, havingValue = "true")
public final class R2dbcAssistantTrialStore implements AssistantContextAccess {
    private final DatabaseClient database;
    private final PublicTransactionRunner transactions;
    private final R2dbcRbacIdentityService identities;
    private final R2dbcWorkspaceAccessStore workspaces;
    private final R2dbcResourceAcl acl;
    private final R2dbcContextSnapshotStore writer;
    private final ContextSnapshotReader snapshots;
    private final ExecutionLookupStore executions;
    private final PlatformJson json;

    public R2dbcAssistantTrialStore(DatabaseClient database, PublicTransactionRunner transactions, R2dbcRbacIdentityService identities,
                                   PlatformJson json, @Qualifier("platformWorkspaceClock") Clock clock, R2dbcContextSnapshotStore writer,
                                   ContextSnapshotReader snapshots, ExecutionLookupStore executions) {
        this.database = database;
        this.transactions = transactions;
        this.identities = identities;
        this.workspaces = new R2dbcWorkspaceAccessStore(database, transactions, json, clock);
        this.acl = new R2dbcResourceAcl(database, json, clock);
        this.writer = writer;
        this.snapshots = snapshots;
        this.executions = executions;
        this.json = json;
    }

    Mono<AssistantTrialService.Preparation> prepare(ExecutionContext context, String assistant, long revision, String key, String digest) {
        var owner = ExecutionOwners.from(context);
        return transactions.required(() -> workspace(context).flatMap(workspace -> existing(owner, key, digest)
                .map(frozen -> new AssistantTrialService.Preparation(null, frozen))
                .switchIfEmpty(Mono.defer(() -> draft(workspace, assistant, revision)
                        .map(draft -> new AssistantTrialService.Preparation(draft, null))))));
    }

    Mono<AssistantTrialService.Frozen> freeze(ExecutionContext context, Draft prepared, ContextSnapshot snapshot, String key, String digest) {
        var owner = ExecutionOwners.from(context);
        return transactions.required(() -> workspace(context).flatMap(workspace -> existing(owner, key, digest)
                .switchIfEmpty(Mono.defer(() -> draft(workspace, prepared.assistantId(), prepared.revision()).flatMap(current -> {
                    if (!current.content().equals(prepared.content())) throw new AdmissionException(AI_VERSION_CONFLICT);
                    var source = snapshot.assistant();
                    if (source == null || source.trialId() == null) throw new AdmissionException(AI_INVALID_CONTEXT_SNAPSHOT);
                    var trial = new Trial(source.trialId(), prepared.assistantId(), prepared.revision(), owner.subjectId(),
                            source.contentDigest(), snapshot.snapshotId(), context.executionId());
                    if (!PlatformAssistantExecutionAccess.matches(trial, snapshot)
                            || !DefaultAssistantManager.contentDigest(current.content()).equals(source.contentDigest())
                            || !PlatformAssistantExecutionAccess.hasInstruction(snapshot, PlatformAssistantExecutionAccess.instruction(current.content()))) {
                        throw new AdmissionException(AI_INVALID_CONTEXT_SNAPSHOT);
                    }
                    return writer.putInCurrentTransaction(owner, snapshot).flatMap(saved -> {
                        if (!saved.successful()) return Mono.error(AdmissionException.fromStoreRejection(saved.code()));
                        return insert(trial, key, digest, snapshot)
                                .thenReturn(new AssistantTrialService.Frozen(trial, saved.value(), null));
                    });
                })))));
    }

    Mono<Void> requireSucceeded(Scope scope, Trial trial) {
        var owner = new ExecutionOwner(scope.tenantId(), scope.workspaceId(), trial.actorId());
        return transactions.requireWritable().then(executions.lockInvocation(owner, trial.invocationId()))
                .filter(invocation -> invocation.state() == com.arte.ainew.pojo.execution.Invocation.State.SUCCEEDED
                        && invocation.conversation() == null && trial.snapshotId().equals(invocation.contextSnapshotId()))
                .flatMap(invocation -> snapshots.findSnapshot(owner, trial.snapshotId()))
                .filter(snapshot -> PlatformAssistantExecutionAccess.matches(trial, snapshot))
                .switchIfEmpty(Mono.error(() -> new PlatformException(PlatformErrorCodeEnum.INVALID_ARGUMENT, "assistant-trial"))).then();
    }

    @Override
    public Mono<Void> requireEligible(ExecutionContext context, ContextSnapshot snapshot) {
        var source = snapshot.assistant();
        if (source.profile() != null) {
            return resolve(context, source.profile()).filter(prompt -> source.equals(prompt.source())
                            && PlatformAssistantExecutionAccess.hasInstruction(snapshot, prompt.instruction()))
                    .switchIfEmpty(Mono.error(R2dbcAssistantTrialStore::unavailable)).then();
        }
        return transactions.required(() -> workspace(context).flatMap(workspace -> resource(workspace, source.assistantId())
                        .filter(resource -> !State.DISABLED.name().equals(resource.domainState()))
                        .filterWhen(resource -> acl.allows(resource, workspace, List.of(ASSISTANT_EDIT, ASSISTANT_USE))
                                .onErrorReturn(PlatformException.class, false)))
                .switchIfEmpty(Mono.error(R2dbcAssistantTrialStore::unavailable))
                .then(requireFrozenTrial(database, snapshots, context, snapshot)));
    }

    static Mono<Void> requireFrozenTrial(DatabaseClient database, ContextSnapshotReader snapshots,
                                        ExecutionContext context, ContextSnapshot snapshot) {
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
                .switchIfEmpty(Mono.error(R2dbcAssistantTrialStore::unavailable)).then();
    }

    private static AdmissionException unavailable() {
        return new AdmissionException(AI_CONFIGURATION_NOT_AVAILABLE);
    }

    public Mono<ContextSnapshot> invocationSnapshot(ExecutionOwner owner, String invocationId) {
        return executions.find(owner, invocationId)
                .switchIfEmpty(Mono.error(() -> new AdmissionException(AI_NOT_FOUND)))
                .flatMap(invocation -> invocation.contextSnapshotId() == null
                        ? Mono.empty() : snapshots.findSnapshot(owner, invocation.contextSnapshotId()));
    }

    public Mono<Page<TrialHistory>> trialHistory(ExecutionContext context, String assistant, String after, int limit) {
        return transactions.required(() -> workspace(context).flatMap(workspace -> resource(workspace, assistant)
                .flatMap(resource -> acl.allows(resource, workspace, List.of(ASSISTANT_READ)))
                .onErrorMap(PlatformException.class, ignored -> new AdmissionException(AI_CONFIGURATION_NOT_AVAILABLE))
                .filter(Boolean::booleanValue)
                .switchIfEmpty(Mono.error(() -> new AdmissionException(AI_CONFIGURATION_NOT_AVAILABLE)))
                .flatMap(ignored -> database.sql("""
                            SELECT trial_id, draft_revision, invocation_id, created_at FROM arte_ai_assistant_trial
                            WHERE assistant_id = :assistant AND actor_id = :subject AND trial_id > :after ORDER BY trial_id LIMIT :limit
                            """).bind("assistant", assistant).bind("subject", workspace.tenant().principal().subjectId())
                        .bind("after", after == null ? "" : after).bind("limit", limit + 1)
                        .map((row, metadata) -> new TrialHistory(row.get("trial_id", String.class), row.get("draft_revision", Long.class),
                                row.get("invocation_id", String.class), row.get("created_at", LocalDateTime.class).toInstant(ZoneOffset.UTC)))
                        .all().collectList().map(items -> items.size() <= limit ? new Page<>(items, null)
                                : new Page<>(items.subList(0, limit), items.get(limit - 1).trialId())))));
    }

    public Mono<ConversationAssistant> conversationAssistant(ExecutionContext context, DefinitionRef profile) {
        if (profile == null || !"chat-profile".equals(profile.type())) return Mono.empty();
        var scope = new Scope(context.authorization().tenantId(), context.authorization().workspaceId());
        return transactions.required(() -> workspace(context).onErrorResume(AdmissionException.class, ignored -> Mono.empty()).singleOptional()
                .flatMap(current -> fixedRelease(scope, profile, current.isPresent()).flatMap(published -> {
                            var resource = published.resource();
                            var content = published.content();
                            var summary = new Summary(resource.resource().resourceId(), content.displayName(), content.description(),
                                    content.examplePrompts(), profile);
                            var available = current.map(workspace -> canUseRelease(resource, workspace)).orElseGet(() -> Mono.just(false));
                            return available.map(allowed -> new ConversationAssistant(summary, allowed,
                                    State.DISABLED.name().equals(resource.domainState())));
                        })));
    }

    @Override
    public Mono<Prompt> resolve(ExecutionContext context, DefinitionRef profile) {
        return transactions.required(() -> eligibleRelease(context, profile, false).map(published -> {
            var assistant = published.resource().resource().resourceId();
            var source = new AssistantSource(assistant, profile, null, published.draftRevision(), published.digest(),
                    published.content().displayName(), null);
            return new Prompt(source, PlatformAssistantExecutionAccess.instruction(published.content()));
        }));
    }

    @Override
    public boolean supportsReactiveNewConversation() {
        return true;
    }

    @Override
    public Mono<Void> requireNewConversationReactive(ExecutionContext context, DefinitionRef profile) {
        return transactions.requireWritable().then(Mono.defer(() -> eligibleRelease(context, profile, true))).then();
    }

    @Override
    public void requireNewConversation(ExecutionContext context, DefinitionRef profile) {
        throw unavailable();
    }

    @Override
    public void requireCurrent(ExecutionContext context, ContextSnapshot snapshot) {
        throw unavailable();
    }

    private Mono<PublishedRelease> eligibleRelease(ExecutionContext context, DefinitionRef profile, boolean latest) {
        if (profile == null || !"chat-profile".equals(profile.type())) return Mono.error(() -> new AdmissionException(AI_CONFIGURATION_NOT_AVAILABLE));
        return workspace(context).flatMap(workspace -> fixedRelease(workspace.workspace().scope(), profile, latest)
                        .filterWhen(published -> canUseRelease(published.resource(), workspace)))
                .switchIfEmpty(Mono.error(() -> new AdmissionException(AI_CONFIGURATION_NOT_AVAILABLE)));
    }

    private Mono<Boolean> canUseRelease(ResourceDescriptor resource, WorkspaceSnapshot workspace) {
        return State.ACTIVE.name().equals(resource.domainState())
                ? acl.allows(resource, workspace, List.of(ASSISTANT_USE)).onErrorReturn(PlatformException.class, false)
                : Mono.just(false);
    }

    private Mono<PublishedRelease> fixedRelease(Scope scope, DefinitionRef profile, boolean latest) {
        return database.sql("""
                        SELECT r.assistant_id, r.state, r.version, r.created_by, p.schema_version, p.content_digest, p.display_name,
                               p.description, p.system_instruction, p.expected_output, p.example_prompts, p.source_draft_revision
                        FROM arte_ai_assistant_resource r JOIN arte_ai_assistant_release p ON p.assistant_id = r.assistant_id
                        WHERE r.tenant_id = :tenant AND r.workspace_id = :workspace AND r.chat_profile_id = :profile
                          AND p.release_version = :version
                        """ + (latest ? " AND r.current_release_version = p.release_version" : "") + " FOR SHARE")
                .bind("tenant", scope.tenantId()).bind("workspace", scope.workspaceId())
                .bind("profile", profile.id()).bind("version", DefaultAssistantManager.parseVersion(profile.version())).map((row, metadata) -> {
                    var content = content(row);
                    String digest = row.get("content_digest", String.class);
                    if (row.get("schema_version", Integer.class) != 1 || !DefaultAssistantManager.contentDigest(content).equals(digest)) {
                        throw new PlatformException(PlatformErrorCodeEnum.AUTHORITY_UNAVAILABLE, "assistant-release");
                    }
                    var resource = descriptor(scope, row.get("assistant_id", String.class), row);
                    return new PublishedRelease(resource, content, row.get("source_draft_revision", Long.class), digest);
                }).one();
    }

    /**
     * 会话绑定的固定发布内容及当前助手资源事实。
     *
     * @author CYLJ126 ≧◔◡◔≦
     * @since 2026/11/20 09:09 ✾
     */
    private record PublishedRelease(ResourceDescriptor resource, Content content, long draftRevision, String digest) {
    }

    private Mono<WorkspaceSnapshot> workspace(ExecutionContext context) {
        Scope scope = new Scope(context.authorization().tenantId(), context.authorization().workspaceId());
        return identities.requireCurrentExecutionPrincipal(context.authorization().principal())
                .flatMap(principal -> workspaces.currentSnapshot(principal, scope))
                .onErrorMap(failure -> failure instanceof PlatformException || failure instanceof AccessDeniedException,
                        ignored -> new AdmissionException(AI_CONFIGURATION_NOT_AVAILABLE));
    }

    private Mono<ResourceDescriptor> resource(WorkspaceSnapshot workspace, String assistant) {
        var scope = workspace.workspace().scope();
        return database.sql("""
                        SELECT state, version, created_by FROM arte_ai_assistant_resource
                        WHERE tenant_id = :tenant AND workspace_id = :workspace AND assistant_id = :id FOR UPDATE
                        """).bind("tenant", scope.tenantId()).bind("workspace", scope.workspaceId()).bind("id", assistant)
                .map((row, metadata) -> descriptor(scope, assistant, row))
                .one();
    }

    private static ResourceDescriptor descriptor(Scope scope, String assistant, Row row) {
        return new ResourceDescriptor(new ResourceRef(scope.tenantId(), ASSISTANT, assistant),
                new ResourceOwnership(ResourceOwnershipTypeEnum.WORKSPACE, scope.tenantId(), scope.workspaceId()),
                State.fromCode(row.get("state", Integer.class)).name(), row.get("version", Long.class), row.get("created_by", String.class));
    }

    private Content content(Row row) {
        return new Content(row.get("display_name", String.class), row.get("description", String.class),
                row.get("system_instruction", String.class), row.get("expected_output", String.class),
                List.of(json.read(row.get("example_prompts", String.class), String[].class)));
    }

    private Mono<Draft> draft(WorkspaceSnapshot workspace, String assistant, long revision) {
        return resource(workspace, assistant).flatMap(resource -> acl.allows(resource, workspace, List.of(ASSISTANT_EDIT, ASSISTANT_USE)))
                .onErrorMap(PlatformException.class, ignored -> new AdmissionException(AI_CONFIGURATION_NOT_AVAILABLE))
                .filter(Boolean::booleanValue).flatMap(ignored -> database.sql("""
                        SELECT draft_revision, display_name, description, system_instruction, expected_output, example_prompts, updated_by, updated_at
                        FROM arte_ai_assistant_draft WHERE assistant_id = :id FOR UPDATE
                        """).bind("id", assistant).map((row, metadata) -> {
                    if (row.get("draft_revision", Long.class) != revision) throw new AdmissionException(AI_VERSION_CONFLICT);
                    var content = content(row);
                    DefaultAssistantManager.requireComplete(content);
                    return new Draft(assistant, revision, content, row.get("updated_by", String.class),
                            row.get("updated_at", LocalDateTime.class).toInstant(ZoneOffset.UTC));
                }).one()).switchIfEmpty(Mono.error(() -> new AdmissionException(AI_CONFIGURATION_NOT_AVAILABLE)));
    }

    private Mono<AssistantTrialService.Frozen> existing(ExecutionOwner owner, String key, String digest) {
        return database.sql("""
                        SELECT trial_id, assistant_id, draft_revision, actor_id, content_digest, context_snapshot_id, invocation_id, request_digest
                        FROM arte_ai_assistant_trial WHERE idempotency_digest = :key FOR UPDATE
                        """).bind("key", key).map((row, metadata) -> {
                    if (!digest.equals(row.get("request_digest", String.class))) throw new AdmissionException(AI_IDEMPOTENCY_CONFLICT);
                    return new Trial(row.get("trial_id", String.class), row.get("assistant_id", String.class), row.get("draft_revision", Long.class),
                            row.get("actor_id", String.class), row.get("content_digest", String.class), row.get("context_snapshot_id", String.class),
                            row.get("invocation_id", String.class));
                }).one().flatMap(trial -> snapshots.findSnapshot(owner, trial.snapshotId())
                        .filter(snapshot -> trial.actorId().equals(owner.subjectId()) && PlatformAssistantExecutionAccess.matches(trial, snapshot))
                        .switchIfEmpty(Mono.error(() -> new AdmissionException(AI_INVALID_CONTEXT_SNAPSHOT)))
                        .flatMap(snapshot -> executions.find(owner, trial.invocationId()).map(invocation -> {
                            if (invocation.conversation() != null || !trial.snapshotId().equals(invocation.contextSnapshotId())) {
                                throw new AdmissionException(AI_INVALID_CONTEXT_SNAPSHOT);
                            }
                            return new AssistantTrialService.Frozen(trial, snapshot, new AcceptedExecution(trial.invocationId(),
                                    AcceptedExecution.Kind.INVOCATION, invocation.acceptedAt()));
                        }).defaultIfEmpty(new AssistantTrialService.Frozen(trial, snapshot, null))));
    }

    private Mono<Void> insert(Trial trial, String key, String digest, ContextSnapshot snapshot) {
        return database.sql("""
                        INSERT INTO arte_ai_assistant_trial (trial_id, assistant_id, draft_revision, actor_id, idempotency_digest,
                            request_digest, content_digest, context_snapshot_id, invocation_id, created_at)
                        VALUES (:id, :assistant, :revision, :actor, :key, :digest, :content, :snapshot, :invocation, :time)
                        """).bind("id", trial.id()).bind("assistant", trial.assistantId()).bind("revision", trial.draftRevision())
                .bind("actor", trial.actorId()).bind("key", key).bind("digest", digest).bind("content", trial.contentDigest())
                .bind("snapshot", trial.snapshotId()).bind("invocation", trial.invocationId())
                .bind("time", LocalDateTime.ofInstant(snapshot.createdAt(), ZoneOffset.UTC)).fetch().rowsUpdated()
                .doOnNext(rows -> {
                    if (rows != 1) throw new IllegalStateException("Assistant trial insert did not write a row");
                }).then();
    }
}
