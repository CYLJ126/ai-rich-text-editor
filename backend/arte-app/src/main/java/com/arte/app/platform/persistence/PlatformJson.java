package com.arte.app.platform.persistence;

import com.arte.ai.pojo.model.ModelResourceVersion;
import com.arte.ai.serialization.ResolvedBindingJson;
import com.arte.app.platform.ai.AiControlData;
import com.arte.app.platform.ai.R2dbcTenantAiCatalog;
import com.arte.app.platform.ai.TenantAiCatalog;
import com.arte.app.pojo.platform.PlatformCommandDto;
import com.arte.article.application.ArticleAiAdoptionService;
import com.arte.article.application.ArticleCollectionService;
import com.arte.article.contract.*;
import com.arte.article.spi.ArticleDeliveryPolicy;
import com.arte.core.application.platform.DefaultCommandExecutor;
import com.arte.core.pojo.access.GrantTarget;
import com.arte.core.pojo.access.ResourceGrant;
import com.arte.core.pojo.access.ResourceRef;
import com.arte.core.pojo.collection.ResourceCollection;
import com.arte.core.pojo.platform.CommandIdentity;
import com.arte.core.pojo.platform.CommandReceipt;
import com.arte.core.pojo.platform.Scope;
import com.arte.core.pojo.platform.StoredCommandReceipt;
import com.arte.core.pojo.tag.ResourceTags;
import com.arte.core.pojo.workspace.TenantPolicy;
import com.arte.core.pojo.workspace.WorkspacePolicy;
import com.arte.core.pojo.workspace.WorkspaceViews;
import com.arte.core.serialize.SerializerFactory;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.SerializationFeature;
import tools.jackson.databind.json.JsonMapper;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;

/**
 * 固定模式的 Json 序列化和反序列化，无默认类型，无类名。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/10/10 16:03 ✾
 */
public final class PlatformJson {

    private final JsonMapper mapper = SerializerFactory.buildJsonMapperWithoutTypeProperty()
            .rebuild()
            .addModule(ResolvedBindingJson.module(false))
            .addModule(ResourceAclJson.module())
            .disable(SerializationFeature.INDENT_OUTPUT)
            .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
            .build();

    public static final String WORKSPACE_CLOSURE_SCHEMA = "workspace:closure:v1";

    private static final Map<String, Class<?>> RESULTS =
            Map.ofEntries(
                    Map.entry(ResourceTags.TAG_RECEIPT, ResourceTags.Node.class),
                    Map.entry(ResourceTags.BINDINGS_RECEIPT, ResourceTags.Bindings.class),
                    Map.entry(ArticleAiAdoptionService.SCHEMA, ArticleAi.Adopted.class),
                    Map.entry(ArticleAiAdoptionService.SECTION_SCHEMA, ArticleAi.SectionSummary.class),
                    Map.entry(ArticleEditPlan.RECEIPT, ArticleEditPlan.Applied.class),
                    Map.entry(ArticleGovernance.CHANGE_SCHEMA, ArticleGovernance.Changed.class),
                    Map.entry(ArticleWriting.SAVE_RESULT_SCHEMA, ArticleContracts.SaveReceipt.class),
                    Map.entry(ArticleCanvas.DRAFT_RESULT, ArticleCanvas.DraftReceipt.class),
                    Map.entry(ArticleCanvas.COMMIT_RESULT, ArticleCanvas.CommitReceipt.class),
                    Map.entry(ArticleCanvasAi.OPERATION_RESULT, ArticleCanvasAi.Operation.class),
                    Map.entry(ArticleCanvasAi.ADOPTION_RESULT, ArticleCanvasAi.Adoption.class),
                    Map.entry(ArticleWriting.DRAFT_RESULT_SCHEMA, ArticleWriting.DraftReceipt.class),
                    Map.entry(ArticleWriting.CHECKPOINT_RESULT_SCHEMA, ArticleWriting.Checkpoint.class),
                    Map.entry(ArticleOrganization.COLLECTION_RESULT, ResourceCollection.class),
                    Map.entry(ArticleCollectionService.COLLECTION_VIEW_RESULT, ArticleOrganization.CollectionView.class),
                    Map.entry(ArticleOrganization.FOLDER_RESULT, ArticleOrganization.Folder.class),
                    Map.entry(ArticleOrganization.POSITION_RESULT, ArticleOrganization.Position.class),
                    Map.entry(ArticleOrganization.POSITIONS_RESULT, ArticleOrganization.Positions.class),
                    Map.entry(ArticleOrganization.TAGS_RESULT, ArticleOrganization.Tags.class),
                    Map.entry(ArticleOrganization.PERSONAL_RESULT, ArticleOrganization.Personal.class),
                    Map.entry(ArticleOrganization.RESTRICTION_RESULT, ArticleOrganization.Restriction.class),
                    Map.entry(ArticleSearch.REBUILD_RESULT, ArticleSearch.Rebuild.class),
                    Map.entry(ArticleCollaboration.THREAD_RESULT, ArticleCollaboration.ThreadView.class),
                    Map.entry(ArticleCollaboration.COMMENT_RESULT, ArticleCollaboration.Comment.class),
                    Map.entry(ArticleCollaboration.TRASH_RESULT, ArticleCollaboration.Lifecycle.class),
                    Map.entry(ArticleCollaboration.TRASH_BATCH_RESULT, ArticleCollaboration.LifecycleBatch.class),
                    Map.entry(ArticleCollaboration.ATTACHMENT_RESULT, ArticleCollaboration.Attachment.class),
                    Map.entry(ArticleCollaboration.DELIVERY_RESULT, ArticleCollaboration.Delivery.class),
                    Map.entry(ArticleCollaboration.EXPORT_RESULT, ArticleCollaboration.Export.class),
                    Map.entry(ArticleCollaboration.IMPORT_BATCH_RESULT, ArticleCollaboration.ImportBatch.class),
                    Map.entry(ArticleCollaboration.POLICY_RESULT, ArticleDeliveryPolicy.Rule.class),
                    Map.entry(ArticleOrganization.RULE_RESULT, ArticleOrganization.RuleResult.class),
                    Map.entry("personal:view:v1", WorkspaceViews.PersonalWorkspaceView.class),
                    Map.entry("workspace:view:v1", WorkspaceViews.WorkspaceView.class),
                    Map.entry(WORKSPACE_CLOSURE_SCHEMA, com.arte.core.pojo.workspace.ClosureView.class),
                    Map.entry("preference:view:v1", WorkspaceViews.PreferenceView.class),
                    Map.entry("tenant:policy:v1", TenantPolicy.class),
                    Map.entry("tenant:view:v1", WorkspaceViews.TenantView.class),
                    Map.entry("tenant:invitation:v1", WorkspaceViews.TenantInvitationView.class),
                    Map.entry("workspace:invitation:v1", WorkspaceViews.InvitationView.class),
                    Map.entry("tenant:join:v1", WorkspaceViews.TenantJoinResult.class),
                    Map.entry("workspace:join:v1", WorkspaceViews.JoinResult.class),
                    Map.entry("tenant:member:v1", WorkspaceViews.TenantMemberView.class),
                    Map.entry("workspace:member:v1", WorkspaceViews.MemberView.class),
                    Map.entry("membership:void:v1", Void.class),
                    Map.entry("workspace:policy:v1", WorkspacePolicy.class),
                    Map.entry("workspace:ai:view:v2", AiControlData.WorkspaceView.class),
                    Map.entry("workspace:ai:rules:v1", AiControlData.BudgetRulesView.class),
                    Map.entry("tenant:ai:budget-caps:v1", AiControlData.TenantBudgetCapsView.class),
                    Map.entry("workspace:ai:cutover:v1", com.arte.app.platform.ai.WorkspaceModelCutover.View.class),
                    Map.entry(com.arte.app.platform.ai.R2dbcLegacyModelRetirement.RESULT_SCHEMA, com.arte.app.platform.ai.R2dbcLegacyModelRetirement.State.class),
                    Map.entry("ai:catalog:view:v1", AiControlData.CatalogView.class),
                    Map.entry(R2dbcTenantAiCatalog.RESULT_SCHEMA, TenantAiCatalog.View.class),
                    Map.entry("ai:egress:view:v1", AiControlData.EgressPolicyView.class),
                    Map.entry("resource:access:v1", com.arte.core.pojo.access.ResourceAccessViews.AccessView.class),
                    Map.entry("resource:grant:v1", com.arte.core.pojo.access.ResourceAccessViews.GrantResult.class),
                    Map.entry("resource:void:v1", Void.class),
                    Map.entry("model:usage:preparation:v1", com.arte.ai.pojo.model.ModelUsagePreparation.class),
                    Map.entry(com.arte.ai.application.assistant.AssistantDefinitions.RECEIPT_SCHEMA,
                            com.arte.ai.pojo.assistant.Assistants.Receipt.class),
                    Map.entry("model:resource:v1", com.arte.ai.pojo.model.ModelResource.class),
                    Map.entry("model:resource:v2", com.arte.ai.pojo.model.ModelResource.class),
                    Map.entry("model:sharing:v1", com.arte.ai.pojo.model.ModelSharingPolicy.class),
                    Map.entry("model:version:v1", com.arte.ai.pojo.model.ModelResourceVersion.class),
                    Map.entry("model:version:v2", com.arte.ai.pojo.model.ModelResourceVersion.class),
                    Map.entry("model:draft:v1", com.arte.ai.pojo.model.ModelDrafts.Draft.class),
                    Map.entry("model:draft:v2", com.arte.ai.pojo.model.ModelDrafts.Draft.class),
                    Map.entry("model:create-draft:v1", com.arte.app.platform.ai.R2dbcModelAclOperations.InitialDraft.class),
                    Map.entry("model:credential:view:v1", com.arte.ai.pojo.model.ModelDrafts.CredentialView.class),
                    Map.entry("model:validation:v1", com.arte.ai.pojo.model.ModelDrafts.Validation.class),
                    Map.entry("model:acl:scope:v1", com.arte.ai.pojo.model.ModelAclScope.class));

    public String write(Object value) {
        return mapper.writeValueAsString(value);
    }

    public <T> T read(String json, Class<T> type) {
        return mapper.readValue(json, type);
    }

    public static String resourceKey(ResourceRef ref) {
        return DefaultCommandExecutor.digest(List.of(ref.tenantId(), ref.type().value(), ref.resourceId()));
    }

    public static String modelVersionDigest(ModelResourceVersion version) {
        var publication = version.publication();
        return DefaultCommandExecutor.digest(Arrays.asList(resourceKey(version.resource()), publication.contentDigest(), publication.source().name(),
                publication.catalogRevision() == null ? null : publication.catalogRevision().toString(), publication.releaseRef(),
                publication.planRef() == null ? null : com.arte.core.serialize.CanonicalJson.encode(publication.planRef()),
                publication.credentialKind() == null ? null : publication.credentialKind().name(), version.linkedBy(), version.linkedAt().toString()));
    }

    public static String resourceGrantSourceKey(ResourceGrant g) {
        var fields = new ArrayList<String>();
        fields.add(resourceKey(g.resource()));
        fields.add(g.action().value());
        fields.add(g.source().name());
        fields.add(g.sourceOperationId());
        switch (g.target()) {
            case GrantTarget.Subject s -> {
                fields.add("SUBJECT");
                fields.add(s.subjectId());
                fields.add(s.scope().tenantId());
                fields.add(s.scope().workspaceId());
                fields.add(Long.toString(s.membershipGeneration()));
            }
            case GrantTarget.SpaceRole s -> {
                fields.add("SPACE_ROLE");
                fields.add(s.scope().tenantId());
                fields.add(s.scope().workspaceId());
                fields.add(s.role().name());
            }
            case GrantTarget.Space s -> {
                fields.add("WORKSPACE");
                fields.add(s.scope().tenantId());
                fields.add(s.scope().workspaceId());
            }
        }
        return DefaultCommandExecutor.digest(fields);
    }

    public String writeWorkspaceFavorites(Set<Scope> scopes) {
        return write(new WorkspaceFavorites(scopes));
    }

    public Set<Scope> readWorkspaceFavorites(String value) {
        return read(value, WorkspaceFavorites.class).scopes();
    }

    /**
     * 工作区偏好使用的固定收藏 JSON 结构。
     *
     * @author CYLJ126 ≧◔◡◔≦
     * @since 2026/11/19 16:48 ✾
     */
    private record WorkspaceFavorites(Set<Scope> scopes) {
    }

    public Class<?> resultType(String schema) {
        Class<?> type = RESULTS.get(schema);
        if (type == null) throw new IllegalStateException("Unsupported command result schema");
        return type;
    }

    public void validate(StoredCommandReceipt stored) {
        Class<?> type = resultType(stored.resultSchema());
        if (type == Void.class ? stored.receipt().value() != null : !type.isInstance(stored.receipt().value()))
            throw new IllegalArgumentException("Receipt does not match registered result schema");
    }

    public static String commandIdentityDigest(CommandIdentity identity) {
        try {
            var bytes = new ByteArrayOutputStream();
            var out = new DataOutputStream(bytes);
            for (String v :
                    Arrays.asList(
                            identity.actorSubjectId(),
                            identity.scope().tenantId(),
                            identity.scope().workspaceId(),
                            identity.commandType(),
                            identity.operationKey())) {
                if (v == null) {
                    out.writeInt(-1);
                } else {
                    byte[] b = v.getBytes(StandardCharsets.UTF_8);
                    out.writeInt(b.length);
                    out.write(b);
                }
            }
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes.toByteArray()));
        } catch (Exception failure) {
            throw new IllegalStateException("Cannot encode command identity", failure);
        }
    }

    public PlatformCommandDto commandReceiptRow(StoredCommandReceipt value) {
        validate(value);
        var row = new PlatformCommandDto();
        row.setOperationId(value.receipt().operationId());
        row.setIdentityDigest(commandIdentityDigest(value.identity()));
        row.setActorId(value.identity().actorSubjectId());
        row.setTenantId(value.identity().scope().tenantId());
        row.setWorkspaceId(value.identity().scope().workspaceId());
        row.setCommandType(value.identity().commandType());
        row.setOperationKey(value.identity().operationKey());
        row.setRequestDigest(value.requestDigest());
        row.setResultSchema(value.resultSchema());
        row.setReceipt(write(value));
        row.setVersion(value.version());
        return row;
    }

    public StoredCommandReceipt readCommandReceipt(PlatformCommandDto row) {
        StoredCommandReceipt value = receipt(row.getReceipt());
        if (!value.receipt().operationId().equals(row.getOperationId()) || value.version() != row.getVersion()
                || !commandIdentityDigest(value.identity()).equals(row.getIdentityDigest())
                || !value.identity().actorSubjectId().equals(row.getActorId())
                || !Objects.equals(value.identity().scope().tenantId(), row.getTenantId())
                || !Objects.equals(value.identity().scope().workspaceId(), row.getWorkspaceId())
                || !value.identity().commandType().equals(row.getCommandType())
                || !value.identity().operationKey().equals(row.getOperationKey())
                || !value.requestDigest().equals(row.getRequestDigest()) || !value.resultSchema().equals(row.getResultSchema())) {
            throw new IllegalStateException("Corrupt command envelope");
        }
        return value;
    }

    public StoredCommandReceipt receipt(String json) {
        var tree = mapper.readTree(json);
        String schema = tree.get("resultSchema").asString();
        var identity = mapper.treeToValue(tree.get("identity"), CommandIdentity.class);
        var r = tree.get("receipt");
        var result = resultType(schema) == Void.class ? null : mapper.treeToValue(r.get("value"), resultType(schema));
        if (resultType(schema) == Void.class && !r.get("value").isNull())
            throw new IllegalArgumentException("Invalid void result");
        var receipt = new CommandReceipt<>(
                r.get("operationId").asString(),
                mapper.treeToValue(
                        r.get("status"),
                        com.arte.core.enums.platform.CommandStatusEnum.class),
                mapper.treeToValue(
                        r.get("delivery"),
                        com.arte.core.enums.platform.CommandDeliveryEnum.class),
                result,
                r.get("resultVersion").asLong(),
                mapper.treeToValue(r.get("acceptedAt"), java.time.Instant.class),
                r.get("completedAt").isNull()
                        ? null
                        : mapper.treeToValue(
                        r.get("completedAt"), java.time.Instant.class));
        return new StoredCommandReceipt(
                identity,
                tree.get("requestDigest").asString(),
                schema,
                receipt,
                tree.get("version").asLong());
    }
}
