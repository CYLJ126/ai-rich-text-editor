package com.arte.app.platform.persistence;

import com.arte.ainew.application.execution.LocalExecutionEventNotifier;
import com.arte.ainew.application.execution.LocalDispatchNotifier;
import com.arte.ainew.application.execution.DefaultExecutionEventService;
import com.arte.ainew.application.auth.AdmissionAuthorization;
import com.arte.ainew.application.assistant.DefaultAssistantManager;
import com.arte.ainew.application.support.TextInputs;
import com.arte.ainew.application.control.BudgetAccountQueryService;
import com.arte.ainew.application.model.DefaultModelPublicationService;
import com.arte.ainew.application.model.ReviewedModelPlanChecks;
import com.arte.ainew.application.support.AdmissionException;
import com.arte.ainew.application.tool.outcome.ToolOutcomeQueryRegistry;
import com.arte.ainew.common.execution.ExecutionAuthorization;
import com.arte.ainew.common.execution.AcceptedExecution;
import com.arte.ainew.common.execution.ExecutionContext;
import com.arte.ainew.common.execution.ExecutionError;
import com.arte.ainew.common.execution.ExecutionEvent;
import com.arte.ainew.common.execution.ExecutionPrincipal;
import com.arte.ainew.config.NewAiExecutionProperties;
import com.arte.ainew.config.NewAiProperties;
import com.arte.ainew.infrastructure.http.ChatCompletionsSseProtocolAdapter;
import com.arte.ainew.infrastructure.http.GenerationException;
import com.arte.ainew.persistence.codec.JacksonExecutionRecordCodec;
import com.arte.ainew.persistence.mybatis.MybatisExecutionPersistence;
import com.arte.ainew.persistence.mybatis.MybatisPayloadPersistence;
import com.arte.ainew.pojo.budget.BudgetReservation;
import com.arte.ainew.pojo.budget.BudgetCommands;
import com.arte.ainew.pojo.budget.BudgetSettlement;
import com.arte.ainew.pojo.budget.Money;
import com.arte.ainew.pojo.budget.Reconciliation;
import com.arte.ainew.pojo.context.ContextBudget;
import com.arte.ainew.pojo.context.AssistantSource;
import com.arte.ainew.pojo.context.ChatLineage;
import com.arte.ainew.pojo.context.ContextSnapshot;
import com.arte.ainew.pojo.conversation.Conversation;
import com.arte.ainew.pojo.conversation.ConversationExecutionState;
import com.arte.ainew.pojo.conversation.AnswerCandidate;
import com.arte.ainew.pojo.assistant.Assistants.Content;
import com.arte.ainew.pojo.assistant.Assistants.Draft;
import com.arte.ainew.pojo.conversation.Turn;
import com.arte.ainew.pojo.entry.ChatCommands;
import com.arte.ainew.pojo.control.CapabilityDescriptor;
import com.arte.ainew.pojo.control.AiEntitlement;
import com.arte.ainew.pojo.control.ConnectionDefinition;
import com.arte.ainew.pojo.control.ControlConfiguration;
import com.arte.ainew.pojo.control.RateDefinition;
import com.arte.ainew.pojo.control.ResolvedBinding;
import com.arte.ainew.pojo.execution.Attempt;
import com.arte.ainew.pojo.execution.ControlReceipt;
import com.arte.ainew.pojo.execution.ExecutionControlRequest;
import com.arte.ainew.pojo.execution.ExecutionCommands;
import com.arte.ainew.pojo.execution.DispatchPlan;
import com.arte.ainew.pojo.execution.ExecutionOptions;
import com.arte.ainew.pojo.execution.Invocation;
import com.arte.ainew.pojo.execution.InvocationBudgetState;
import com.arte.ainew.pojo.execution.InvocationRequest;
import com.arte.ainew.pojo.execution.InvocationResult;
import com.arte.ainew.pojo.execution.ExecutionPayload;
import com.arte.ainew.pojo.execution.OutboxMessage;
import com.arte.ainew.pojo.execution.ResultRef;
import com.arte.ainew.pojo.generation.ChatMessage;
import com.arte.ainew.pojo.generation.GenerationOptions;
import com.arte.ainew.pojo.generation.GenerationEvent;
import com.arte.ainew.pojo.generation.GenerationRequest;
import com.arte.ainew.pojo.generation.ModelResult;
import com.arte.ainew.pojo.generation.ToolCall;
import com.arte.ainew.pojo.model.ModelDrafts;
import com.arte.ainew.pojo.model.ModelAccessProof;
import com.arte.ainew.pojo.model.ModelPublication;
import com.arte.ainew.pojo.model.ModelPublications;
import com.arte.ainew.pojo.model.ModelResource;
import com.arte.ainew.pojo.model.ModelResourceVersion;
import com.arte.ainew.pojo.model.ModelSelection;
import com.arte.ainew.pojo.model.ReviewedModelPlan;
import com.arte.ainew.application.execution.DispatchSchedulingException;
import com.arte.ainew.config.NewAiSchedulingProperties;
import com.arte.ainew.pojo.execution.StoreOutcome;
import com.arte.ainew.pojo.execution.Usage;
import com.arte.ainew.pojo.tool.ToolInvocation;
import com.arte.ainew.pojo.tool.ToolApproval;
import com.arte.ainew.pojo.tool.ToolBindingCommand;
import com.arte.ainew.pojo.tool.ToolBindingResult;
import com.arte.ainew.pojo.tool.ToolBindingSettings;
import com.arte.ainew.pojo.tool.ToolDefinition;
import com.arte.ainew.pojo.tool.ToolDefinitionRevision;
import com.arte.ainew.pojo.tool.ToolProviderDefinition;
import com.arte.ainew.pojo.tool.ToolRelease;
import com.arte.ainew.pojo.tool.ToolReleaseCommand;
import com.arte.ainew.pojo.tool.ToolSchemaDefinition;
import com.arte.ainew.serialization.ToolReleaseDigests;
import com.arte.ainew.spi.persistence.ToolCatalogStore;
import com.arte.ainew.pojo.tool.ToolChatBudget;
import com.arte.ainew.pojo.tool.ToolChatBudgetAllocation;
import com.arte.ainew.pojo.tool.ToolChatBudgetPlan;
import com.arte.ainew.pojo.tool.ToolChatCommands;
import com.arte.ainew.pojo.tool.ToolChatRun;
import com.arte.ainew.pojo.tool.ToolChatRunSnapshot;
import com.arte.ainew.pojo.tool.ToolChatStep;
import com.arte.ainew.pojo.tool.ToolAdmissionInput;
import com.arte.ainew.pojo.tool.ToolBindingResolution;
import com.arte.ainew.pojo.tool.ToolExecutionSnapshot;
import com.arte.ainew.pojo.tool.ToolExecutionPolicy;
import com.arte.ainew.pojo.tool.ToolPrice;
import com.arte.ainew.pojo.tool.ToolResult;
import com.arte.ainew.pojo.tool.ToolSetSnapshot;
import com.arte.ainew.serialization.CanonicalJson;
import com.arte.ainew.serialization.ToolAdmissionDigests;
import com.arte.ainew.serialization.ToolCatalogDigests;
import com.arte.ainew.serialization.ToolChatRunDigests;
import com.arte.ainew.spi.persistence.DispatchPreparationStore;
import com.arte.ainew.spi.persistence.ToolRecoveryStore;
import com.arte.ainew.spi.adapter.ResourceContextAdapter.Purpose;
import com.arte.ainew.spi.auth.AiAdmissionAuthorizationGuard;
import com.arte.ainew.spi.auth.AiControlConfigurationSource;
import com.arte.ainew.spi.auth.ToolInvocationAccess;
import com.arte.ainew.spi.gateway.ModelGateway;
import com.arte.ainew.spi.model.ModelCredentialCipher;
import com.arte.ainew.spi.persistence.ExecutionReadStore;
import com.arte.app.platform.ai.R2dbcExecutionReadStore;
import com.arte.app.platform.ai.R2dbcContextSnapshotStore;
import com.arte.app.platform.ai.R2dbcGenerationAdmissionStore;
import com.arte.app.platform.ai.R2dbcConversationStateStore;
import com.arte.app.platform.ai.R2dbcInvocationControlStore;
import com.arte.app.platform.ai.R2dbcExecutionEventStore;
import com.arte.app.platform.ai.R2dbcExecutionResultStore;
import com.arte.app.platform.ai.R2dbcExecutionRecoveryStore;
import com.arte.app.platform.ai.R2dbcBudgetSettlementService;
import com.arte.app.platform.ai.AiControlData;
import com.arte.app.platform.ai.R2dbcModelDispatchControl;
import com.arte.app.platform.ai.R2dbcModelDispatchEligibility;
import com.arte.app.platform.ai.R2dbcGenerationDispatchAuthorization;
import com.arte.app.platform.ai.R2dbcExecutionCompletionStore;
import com.arte.app.platform.ai.ReviewedModelConnectionTemplates;
import com.arte.app.platform.ai.ModelPublicationCredentialResolver;
import com.arte.app.platform.ai.R2dbcBudgetReviewAuthorization;
import com.arte.app.platform.ai.PlatformToolInvocationAccess;
import com.arte.app.platform.ai.R2dbcReconciliationStore;
import com.arte.app.platform.ai.R2dbcExecutionOutboxStore;
import com.arte.app.platform.ai.R2dbcExecutionAttemptStore;
import com.arte.app.platform.ai.R2dbcToolDispatchPreparation;
import com.arte.app.platform.ai.R2dbcToolApprovalReadStore;
import com.arte.app.platform.ai.R2dbcToolBindingCurrentReader;
import com.arte.app.platform.ai.R2dbcToolAdmissionStore;
import com.arte.app.platform.ai.R2dbcToolUseAuthorization;
import com.arte.app.platform.ai.R2dbcToolApprovalExpiryStore;
import com.arte.app.platform.ai.R2dbcToolApprovalDecisionStore;
import com.arte.ainew.pojo.tool.ToolApprovalCommand;
import com.arte.app.platform.ai.PlatformPaidToolAccess;
import com.arte.app.platform.ai.R2dbcToolOutcomeClaimStore;
import com.arte.app.platform.ai.R2dbcToolOutcomeEvidenceStore;
import com.arte.app.platform.ai.R2dbcToolReconciliationStore;
import com.arte.app.platform.ai.PlatformToolManagementAccess;
import com.arte.ainew.spi.auth.ToolManagementAccess;
import com.arte.ainew.pojo.tool.ToolReconciliation;
import com.arte.ainew.pojo.tool.ToolOutcomeCheck;
import com.arte.ainew.pojo.tool.ToolOutcomeEvidence;
import com.arte.ainew.spi.adapter.ToolOutcomeQueryAdapter;
import com.arte.app.platform.ai.R2dbcToolRecovery;
import com.arte.app.platform.ai.R2dbcToolOutcomeRegistration;
import com.arte.app.platform.ai.R2dbcToolOutcomeRecoveryStore;
import com.arte.app.platform.ai.tool.LocalTextTools;
import com.arte.app.platform.article.R2dbcArticleReadSessionExchange;
import com.arte.app.platform.article.R2dbcArticleWritingSettingsCommands;
import com.arte.app.platform.article.R2dbcArticleRevisionCommands;
import com.arte.app.platform.article.R2dbcArticleWritingQueries;
import com.arte.app.platform.article.R2dbcArticleSourceAuthorization;
import com.arte.app.platform.assistant.R2dbcAssistantDispatchAccess;
import com.arte.app.platform.assistant.R2dbcAssistantTrialStore;
import com.arte.app.platform.assistant.PlatformAssistantExecutionAccess;
import com.arte.article.contract.ArticleWriting;
import com.arte.article.application.ArticleDocumentCodec;
import com.arte.article.application.ArticleCanvasService;
import com.arte.article.contract.ArticleContracts;
import com.arte.article.contract.ArticleRevisionCommitted;
import com.arte.article.contract.ArticleCanvas;
import com.arte.article.infrastructure.ArticleJdbcStore;
import com.arte.article.contract.ArticleCollaboration.DeliveryKind;
import com.arte.article.pojo.ArticleContentLimits;
import com.arte.core.enums.access.GrantSourceEnum;
import com.arte.core.enums.ResultCodeEnum;
import com.arte.core.enums.access.GrantStateEnum;
import com.arte.core.enums.access.ResourceOwnershipTypeEnum;
import com.arte.core.enums.access.ResourceVisibilityEnum;
import com.arte.core.pojo.access.GrantTarget;
import com.arte.core.pojo.access.ResourceAccess;
import com.arte.core.pojo.access.ResourceGrant;
import com.arte.core.pojo.access.ResourceOwnership;
import com.arte.core.pojo.access.ResourceRef;
import com.arte.core.application.platform.DefaultCommandExecutor;
import com.arte.core.pojo.reference.ResourceVersionRef;
import com.arte.core.pojo.platform.AuthorizationVersions;
import com.arte.app.config.DataSourceConfig;
import com.arte.app.config.R2dbcTransactionConfiguration;
import com.arte.app.common.constant.WebsiteNewsParamHandler;
import com.arte.app.platform.identity.R2dbcRbacAccountService;
import com.arte.app.platform.identity.R2dbcCurrentOperations;
import com.arte.app.platform.identity.R2dbcRbacIdentityService;
import com.arte.app.platform.identity.JdbcPrincipalIdentityStore;
import com.arte.app.platform.identity.PlatformIdentityProperties;
import com.arte.app.platform.identity.RbacAccountMapperConfiguration;
import com.arte.app.platform.identity.RbacAccountReader;
import com.arte.app.platform.identity.RbacIdentityProvider;
import com.arte.app.platform.workspace.R2dbcTenantGovernanceService;
import com.arte.app.platform.workspace.TenantDirectoryBrowser;
import com.arte.app.platform.workspace.R2dbcWorkspaceAccessStore;
import com.arte.app.platform.workspace.R2dbcWorkspaceDisplayAccess;
import com.arte.core.application.access.DefaultAuthorizationService;
import com.arte.core.constant.platform.PlatformActions;
import com.arte.core.enums.access.AccessReasonEnum;
import com.arte.core.pojo.access.AccessDecision;
import com.arte.core.pojo.access.Action;
import com.arte.app.platform.workspace.R2dbcWorkspaceDirectoryService;
import com.arte.app.platform.workspace.PlatformWorkspaceProperties;
import com.arte.app.platform.workspace.WorkspaceDirectoryBrowser;
import com.arte.app.platform.workspace.WorkspaceDirectoryProperties;
import com.arte.app.platform.workspace.R2dbcMembershipAcceptanceService;
import com.arte.app.platform.workspace.R2dbcMembershipManagementService;
import com.arte.app.platform.workspace.R2dbcWorkspaceWriteService;
import com.arte.app.platform.workspace.R2dbcWorkspacePolicyService;
import com.arte.app.platform.workspace.R2dbcWorkspaceClosureService;
import com.arte.app.platform.workspace.R2dbcWorkspaceRetentionChecks;
import com.arte.app.platform.workspace.R2dbcPersonalWorkspaceService;
import com.arte.core.application.workspace.DefaultWorkspacePolicies;
import com.arte.core.pojo.platform.TrustedActor;
import com.arte.core.pojo.workspace.WorkspaceCommands.CreateWorkspace;
import com.arte.core.pojo.workspace.WorkspaceCommands.DeclineInvitation;
import com.arte.core.enums.workspace.InvitationStateEnum;
import com.arte.core.enums.workspace.JoinOutcomeEnum;
import com.arte.core.enums.workspace.TenantRoleEnum;
import com.arte.core.enums.workspace.TenantTypeEnum;
import com.arte.core.enums.workspace.WorkspaceRoleEnum;
import com.arte.core.enums.workspace.WorkspaceStateEnum;
import com.arte.core.enums.workspace.ClosureWorkStateEnum;
import com.arte.core.pojo.platform.PageQuery;
import com.arte.core.pojo.workspace.ClosureBlocker;
import com.arte.core.pojo.workspace.ClosureOperation;
import com.arte.core.pojo.workspace.ClosureWorkItem;
import com.arte.core.pojo.workspace.TenantBrowseQuery;
import com.arte.core.pojo.workspace.TenantDirectoryViews;
import com.arte.core.pojo.workspace.WorkspaceBrowseBudget;
import com.arte.core.pojo.workspace.WorkspaceBrowseQuery;
import com.arte.core.pojo.workspace.WorkspaceViews.WorkspaceSummary;
import com.arte.core.pojo.workspace.WorkspaceCommands.AcceptInvitation;
import com.arte.core.pojo.workspace.WorkspaceCommands.ChangeMemberRole;
import com.arte.core.pojo.workspace.WorkspaceCommands.RemoveMember;
import com.arte.core.pojo.workspace.WorkspaceCommands.TransferOwner;
import com.arte.core.pojo.workspace.WorkspaceCommands.InviteMember;
import com.arte.core.pojo.workspace.WorkspaceCommands.LeaveWorkspace;
import com.arte.core.spi.workspace.WorkspaceProvisioningParticipant;
import com.arte.app.pojo.base.SummaryDto;
import com.arte.app.pojo.home.website.WebsiteInfoDto;
import com.arte.app.pojo.rbac.JwtUserDto;
import com.arte.app.pojo.rbac.param.MenuOperationParam;
import com.arte.app.pojo.rbac.param.MenuParam;
import com.arte.app.pojo.rbac.param.RbacRelationParam;
import com.arte.app.pojo.rbac.param.RoleParam;
import com.arte.app.pojo.rbac.param.UserParam;
import com.arte.app.service.base.SummaryServiceImpl;
import com.arte.app.service.home.WebsiteInfoServiceImpl;
import com.arte.app.service.rbac.MenuOperationServiceImpl;
import com.arte.app.service.rbac.MenuServiceImpl;
import com.arte.app.service.rbac.RbacCaches;
import com.arte.app.service.rbac.RoleServiceImpl;
import com.arte.app.service.rbac.UserServiceImpl;
import com.arte.article.application.ArticleDeliveryService;
import com.arte.article.application.ArticleGovernanceService;
import com.arte.article.contract.ArticleFailure;
import com.arte.article.contract.ArticleOrganization.Container;
import com.arte.article.contract.ArticleGovernance;
import com.arte.article.infrastructure.ArticleGovernanceStore;
import com.arte.article.spi.ArticleDeliveryPolicy.LinkRules;
import com.arte.article.spi.ArticleDeliveryPolicy.Rule;
import com.arte.core.cache.CacheConfig;
import com.arte.core.cache.CacheTypeEnum;
import com.arte.core.cache.redis.RedissonCacheManager;
import com.arte.core.cache.redis.RedissonReactiveCache;
import com.arte.core.enums.StatusEnum;
import com.arte.core.enums.YesOrNoEnum;
import com.arte.core.enums.platform.CommandDeliveryEnum;
import com.arte.core.enums.platform.PlatformErrorCodeEnum;
import com.arte.core.exception.platform.PlatformException;
import com.arte.core.pojo.UserOnlineInfo;
import com.arte.core.pojo.platform.CommandScope;
import com.arte.core.pojo.platform.CommandMeta;
import com.arte.core.pojo.platform.ExecutionOwner;
import com.arte.core.pojo.platform.PublicEvent;
import com.arte.core.pojo.platform.Scope;
import com.arte.core.pojo.reference.DefinitionRef;
import com.arte.core.pojo.value.StructuredValue;
import com.arte.core.pojo.workspace.OrganizationTenantPolicyTemplate;
import com.arte.core.pojo.workspace.PolicyRules;
import com.arte.core.pojo.workspace.TenantCommands;
import com.arte.core.pojo.workspace.WorkspaceCommands.RenameWorkspace;
import com.arte.core.pojo.workspace.WorkspaceCommands.UpdatePreference;
import com.arte.core.pojo.workspace.WorkspaceCommands.UpdateWorkspacePolicy;
import com.arte.core.pojo.workspace.WorkspaceCommands.RevokeInvitation;
import com.arte.core.spi.platform.PlatformIdGenerator;
import com.arte.core.spi.platform.PublicOutboxStore;
import com.arte.core.spi.platform.PublicTransactionRunner;
import com.arte.core.utils.ContentDigests;
import com.arte.core.utils.crypto.Sm3Util;
import io.r2dbc.pool.ConnectionPool;
import io.r2dbc.spi.ConnectionFactories;
import io.r2dbc.spi.ConnectionFactory;
import io.r2dbc.spi.ConnectionFactoryOptions;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.mock.env.MockEnvironment;
import org.redisson.Redisson;
import org.redisson.client.codec.ByteArrayCodec;
import org.redisson.config.Config;
import org.springframework.boot.r2dbc.autoconfigure.R2dbcAutoConfiguration;
import org.springframework.boot.r2dbc.autoconfigure.R2dbcTransactionManagerAutoConfiguration;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.core.env.MapPropertySource;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.dao.IncorrectResultSizeDataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.r2dbc.connection.R2dbcTransactionManager;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionManager;
import org.springframework.transaction.reactive.TransactionalOperator;
import org.springframework.transaction.support.DefaultTransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Sinks;
import reactor.core.scheduler.Schedulers;
import reactor.core.scheduler.Scheduler;

import javax.sql.DataSource;
import java.net.URI;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.Arrays;
import java.util.Currency;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * 在 R0 隔离 MySQL 上验证 R2DBC 事务与停用账号链路。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/19 12:22 ✾
 */
class R2dbcMySqlIT {

    private static final Duration DEADLINE = Duration.ofSeconds(Long.getLong("arte.reactive.it.operation-timeout-seconds", 15));
    private static final Duration FIXTURE_DEADLINE = Duration.ofSeconds(Long.getLong("arte.reactive.it.fixture-timeout-seconds", 15));
    private static final String RUN = "r2-" + UUID.randomUUID().toString().substring(0, 8);
    private static final String ACTOR = RUN + "-actor";
    private static final String TARGET = RUN + "-target";
    private static final String ROLE = RUN + "-role";
    private static final Set<String> EVENT_IDS = ConcurrentHashMap.newKeySet();
    private static AnnotationConfigApplicationContext context;
    private static ConnectionFactory factory;
    private static DatabaseClient db;
    private static PublicTransactionRunner transactions;
    private static R2dbcTransactionManager manager;
    private static R2dbcRbacAccountService accounts;
    private static long actorId;
    private static LocalDateTime actorCreatedAt;

    @BeforeAll
    static void start() {
        String url = System.getenv("ARTE_R2_TEST_R2DBC_URL");
        assumeTrue(url != null, "Set ARTE_R2_TEST_R2DBC_URL to the isolated MySQL instance");
        var options = ConnectionFactoryOptions.parse(url);
        String host = options.getRequiredValue(ConnectionFactoryOptions.HOST).toString();
        assertTrue("127.0.0.1".equals(host) || "localhost".equals(host), "Use the isolated loopback instance");
        String database = options.getRequiredValue(ConnectionFactoryOptions.DATABASE).toString();
        assertTrue(Set.of("arte", "arte_verify").contains(database), "Use an isolated acceptance database");
        context = new AnnotationConfigApplicationContext();
        String jdbcUrl = "jdbc:mysql://" + host + ":" + options.getRequiredValue(ConnectionFactoryOptions.PORT)
                + "/" + database + "?sslMode=REQUIRED&connectionTimeZone=Asia/Shanghai";
        String user = System.getenv("ARTE_R2_TEST_MYSQL_USER");
        String password = System.getenv("ARTE_R2_TEST_MYSQL_PASSWORD");
        context.getEnvironment().getPropertySources().addFirst(new MapPropertySource("testMySql", Map.of(
                "spring.r2dbc.url", url,
                "spring.r2dbc.username", user,
                "spring.r2dbc.password", password,
                "spring.r2dbc.pool.initial-size", 0,
                "spring.r2dbc.pool.max-size", 4,
                "spring.r2dbc.pool.max-acquire-time", System.getProperty("arte.reactive.it.acquire-timeout", "3s"),
                "spring.datasource.druid.app.url", jdbcUrl,
                "spring.datasource.druid.app.username", user,
                "spring.datasource.druid.app.password", password
        )));
        context.register(R2dbcAutoConfiguration.class, R2dbcTransactionManagerAutoConfiguration.class,
                DataSourceConfig.class, R2dbcTransactionConfiguration.class, R2dbcRbacAccountService.class);
        context.registerBean(PublicOutboxStore.class, () -> {
            var store = new R2dbcPublicOutboxStore(context.getBean(DatabaseClient.class), context.getBean(PublicTransactionRunner.class));
            return event -> {
                EVENT_IDS.add(event.id());
                return store.append(event);
            };
        });
        context.refresh();
        factory = context.getBean(ConnectionFactory.class);
        assertInstanceOf(ConnectionPool.class, factory);
        manager = context.getBean(R2dbcTransactionManager.class);
        assertSame(factory, manager.getConnectionFactory());
        assertInstanceOf(JdbcTransactionManager.class, context.getBean(TransactionManager.class));
        db = context.getBean(DatabaseClient.class);
        assertSame(factory, db.getConnectionFactory());
        transactions = context.getBean(PublicTransactionRunner.class);
        accounts = context.getBean(R2dbcRbacAccountService.class);
        insert(ACTOR, "1").then(insert(TARGET, "2")).block(FIXTURE_DEADLINE);
        actorId = db.sql("SELECT id FROM arte_rbac_user WHERE user_name = :name").bind("name", ACTOR)
                .mapValue(Long.class).one().block(FIXTURE_DEADLINE);
        // The existing servlet login obtains the account birth fingerprint via JDBC/MyBatis.
        var jdbc = new JdbcTemplate(context.getBean(DataSource.class));
        actorCreatedAt = jdbc.queryForObject("SELECT create_time FROM arte_rbac_user WHERE id = ?",
                (row, index) -> row.getObject("create_time", LocalDateTime.class), actorId);
    }

    @AfterAll
    static void stop() {
        if (context == null) return;
        try {
            if (db != null) {
                purgeEvents().then(clearGrants()).then(db.sql("DELETE FROM arte_rbac_user WHERE user_name IN (:actor, :target)")
                        .bind("actor", ACTOR).bind("target", TARGET).then()).block(FIXTURE_DEADLINE);
            }
        } finally {
            context.close();
        }
    }

    @BeforeEach
    void resetAccounts() {
        purgeEvents().then(clearGrants()).then(grant(ACTOR, "user_to_operation", "user:delete"))
                .then(db.sql("UPDATE arte_rbac_user SET status = '1', update_by = :audit WHERE user_name IN (:actor, :target)")
                        .bind("audit", RUN).bind("actor", ACTOR).bind("target", TARGET).then()).block(FIXTURE_DEADLINE);
    }

    @Test
    void reactivePrivateTagRelationsLimitAccessToTheOwnerAndReplayExistingLinks() {
        var service = new com.arte.app.service.base.TagRelationServiceImpl();
        ReflectionTestUtils.setField(service, "databaseClient", db);
        ReflectionTestUtils.setField(service, "transactions", transactions);
        int sourceId = (int) (Long.parseLong(RUN.substring(3), 16) & 0x3fffffff) + 1;
        var sticky = com.arte.app.common.enums.TagTypeEnum.STICKY;
        var news = com.arte.app.common.enums.TagTypeEnum.NEWS;
        var own = new com.arte.app.pojo.base.TagRelationDto();
        own.setTagType(sticky).setSourceId(sourceId);
        var foreign = new com.arte.app.pojo.base.TagRelationDto();
        foreign.setTagType(sticky).setSourceId(sourceId);
        var list = new com.arte.app.pojo.base.TagRelationDto();
        list.setTagType(sticky).setSourceId(sourceId);
        try {
            db.sql("""
                            INSERT INTO arte_base_tag (name, status, order_id, create_by, update_by)
                            VALUES (:label, '1', 1, :actor, :actor), (:label, '1', 2, :target, :target)
                            """).bind("label", RUN).bind("actor", ACTOR).bind("target", TARGET).then().block(DEADLINE);
            var id = db.sql("SELECT id FROM arte_base_tag WHERE name = :label AND create_by = :owner").bind("label", RUN);
            own.setTagId(id.bind("owner", ACTOR).mapValue(Integer.class).one().block(DEADLINE));
            foreign.setTagId(id.bind("owner", TARGET).mapValue(Integer.class).one().block(DEADLINE));
            assertThrows(org.springframework.security.access.AccessDeniedException.class, () ->
                    service.addRelation(ACTOR, foreign).block(DEADLINE));
            assertEquals("relation rollback", assertThrows(IllegalStateException.class, () -> transactions.required(() ->
                    service.addRelation(ACTOR, own).then(Mono.error(new IllegalStateException("relation rollback"))))
                    .block(DEADLINE)).getMessage());
            assertTrue(service.relatedTags(ACTOR, list).block(DEADLINE).isEmpty());
            assertTrue(service.addRelation(ACTOR, own).block(DEADLINE));
            assertFalse(service.addRelation(ACTOR, own).block(DEADLINE));
            own.setTagType(news);
            assertThrows(org.springframework.dao.DuplicateKeyException.class, () ->
                    service.addRelation(ACTOR, own).block(DEADLINE));
            own.setTagType(sticky);
            assertTrue(service.addRelation(TARGET, foreign).block(DEADLINE));
            var tags = service.relatedTags(ACTOR, list).block(DEADLINE);
            assertEquals(List.of(own.getTagId()), tags.stream().map(tag -> tag.getId()).toList());
            assertEquals(ACTOR, tags.getFirst().getCreateBy());
            assertEquals(1, tags.getFirst().getOrderId());
            assertFalse(service.deleteRelation(ACTOR, foreign).block(DEADLINE));
            assertTrue(service.deleteRelation(ACTOR, list).block(DEADLINE));
            assertTrue(service.relatedTags(ACTOR, list).block(DEADLINE).isEmpty());
            assertEquals(List.of(foreign.getTagId()), service.relatedTags(TARGET, list).block(DEADLINE)
                    .stream().map(tag -> tag.getId()).toList());
        } finally {
            db.sql("DELETE FROM arte_base_tag_relation WHERE source_id = :source AND tag_id IN (SELECT id FROM arte_base_tag WHERE name = :label)")
                    .bind("source", sourceId).bind("label", RUN).then()
                    .then(db.sql("DELETE FROM arte_base_tag WHERE name = :label AND create_by IN (:owners)")
                            .bind("label", RUN).bind("owners", List.of(ACTOR, TARGET)).then()).block(FIXTURE_DEADLINE);
        }
    }

    @Test
    void reactivePrivateTagTreeAndWritesStayWithinOwnerAndCommitTogether() {
        var tags = new com.arte.app.service.base.TagServiceImpl();
        ReflectionTestUtils.setField(tags, "databaseClient", db);
        ReflectionTestUtils.setField(tags, "transactions", transactions);
        var relations = new com.arte.app.service.base.TagRelationServiceImpl();
        ReflectionTestUtils.setField(relations, "databaseClient", db);
        ReflectionTestUtils.setField(relations, "transactions", transactions);
        var root = new com.arte.app.pojo.base.TagDto();
        root.setName(RUN).setStatus(com.arte.core.enums.StatusEnum.DOING);
        root.setCreateBy(TARGET);
        var rootFilter = new com.arte.app.pojo.base.param.TagParam().setName(RUN);
        try {
            assertTrue(tags.addTag(ACTOR, root).block(DEADLINE));
            assertTrue(tags.addTag(TARGET, root).block(DEADLINE));
            var ownRoot = tags.listTags(ACTOR, rootFilter).block(DEADLINE).getFirst();
            var foreignRoot = tags.listTags(TARGET, rootFilter).block(DEADLINE).getFirst();
            assertNotEquals(ownRoot.getId(), foreignRoot.getId());
            assertEquals(ACTOR, ownRoot.getCreateBy());
            assertEquals(1, ownRoot.getOrderId());
            var child = new com.arte.app.pojo.base.TagDto();
            child.setName(RUN + "-child").setFatherId(foreignRoot.getId());
            assertFalse(tags.addTag(ACTOR, child).block(DEADLINE));
            child.setFatherId(ownRoot.getId()).setStatus(com.arte.core.enums.StatusEnum.CLOSED);
            assertTrue(tags.addTag(ACTOR, child).block(DEADLINE));
            var sibling = new com.arte.app.pojo.base.TagDto();
            sibling.setName(RUN + "-sibling").setFatherId(ownRoot.getId());
            assertTrue(tags.addTag(ACTOR, sibling).block(DEADLINE));
            var childrenFilter = new com.arte.app.pojo.base.param.TagParam().setFatherIds(Set.of(ownRoot.getId()));
            var children = tags.listTags(ACTOR, childrenFilter).block(DEADLINE);
            assertEquals(List.of(1, 2), children.stream().map(tag -> tag.getOrderId()).toList());
            var ownChild = children.getFirst();
            var ownSibling = children.getLast();
            var link = new com.arte.app.pojo.base.TagRelationDto();
            link.setTagType(com.arte.app.common.enums.TagTypeEnum.STICKY)
                    .setTagId(ownChild.getId()).setSourceId(ownRoot.getId());
            assertTrue(relations.addRelation(ACTOR, link).block(DEADLINE));
            rootFilter.setSourceId(ownRoot.getId()).setStatus(com.arte.core.enums.StatusEnum.DOING);
            var tree = tags.listRecursive(ACTOR, rootFilter).block(DEADLINE);
            assertEquals(List.of(ownRoot.getId()), tree.stream().map(tag -> tag.getId()).toList());
            assertEquals(List.of(ownChild.getId(), ownSibling.getId()),
                    tree.getFirst().getChildren().stream().map(tag -> tag.getId()).toList());
            assertTrue(tree.getFirst().getChildren().getFirst().getChecked());
            var update = new com.arte.app.pojo.base.TagDto();
            update.setId(ownRoot.getId()).setFatherId(ownChild.getId());
            assertFalse(tags.updateTag(ACTOR, update).block(DEADLINE));
            update.setId(ownChild.getId()).setFatherId(null).setDescription("updated");
            assertFalse(tags.updateTag(TARGET, update).block(DEADLINE));
            assertTrue(tags.updateTag(ACTOR, update).block(DEADLINE));
            assertEquals("updated", tags.listTags(ACTOR, childrenFilter).block(DEADLINE).getFirst().getDescription());
            assertFalse(tags.reorderTags(ACTOR, List.of(ownSibling, foreignRoot)).block(DEADLINE));
            assertEquals(ownChild.getId(), tags.listTags(ACTOR, childrenFilter).block(DEADLINE).getFirst().getId());
            assertTrue(tags.reorderTags(ACTOR, List.of(ownSibling, ownChild)).block(DEADLINE));
            assertEquals(ownSibling.getId(), tags.listTags(ACTOR, childrenFilter).block(DEADLINE).getFirst().getId());
            assertFalse(tags.removeRecursive(ACTOR, foreignRoot.getId()).block(DEADLINE));
            assertEquals("tag rollback", assertThrows(IllegalStateException.class, () -> transactions.required(() ->
                    tags.removeRecursive(ACTOR, ownRoot.getId()).then(Mono.error(new IllegalStateException("tag rollback"))))
                    .block(DEADLINE)).getMessage());
            assertEquals(2, tags.listTags(ACTOR, childrenFilter).block(DEADLINE).size());
            assertEquals(1, relations.relatedTags(ACTOR, link).block(DEADLINE).size());
            assertTrue(tags.removeRecursive(ACTOR, ownRoot.getId()).block(DEADLINE));
            assertTrue(tags.listTags(ACTOR, childrenFilter).block(DEADLINE).isEmpty());
            assertTrue(relations.relatedTags(ACTOR, link).block(DEADLINE).isEmpty());
            assertEquals(foreignRoot.getId(), tags.listTags(TARGET, rootFilter).block(DEADLINE).getFirst().getId());
        } finally {
            db.sql("""
                            DELETE FROM arte_base_tag_relation WHERE tag_id IN
                                (SELECT id FROM arte_base_tag WHERE create_by IN (:owners) AND name LIKE CONCAT(:label, '%'))
                            """).bind("owners", List.of(ACTOR, TARGET)).bind("label", RUN).then()
                    .then(db.sql("DELETE FROM arte_base_tag WHERE name LIKE CONCAT(:label, '%') AND create_by IN (:owners)")
                            .bind("label", RUN).bind("owners", List.of(ACTOR, TARGET)).then()).block(FIXTURE_DEADLINE);
        }
    }

    @Test
    void reactiveStickyFiltersAndWritesScopeRowsAndTagTypes() {
        var stickies = new com.arte.app.service.dw.StickyServiceImpl();
        ReflectionTestUtils.setField(stickies, "databaseClient", db);
        ReflectionTestUtils.setField(stickies, "transactions", transactions);
        var relations = new com.arte.app.service.base.TagRelationServiceImpl();
        ReflectionTestUtils.setField(relations, "databaseClient", db);
        ReflectionTestUtils.setField(relations, "transactions", transactions);
        var command = new com.arte.app.pojo.dw.StickyDto();
        command.setTitle(RUN).setOrderId(1).setContent("verify sticky").setWidth(200).setHeight(100);
        command.setCreateBy(TARGET);
        var tagIds = db.sql("SELECT id FROM arte_base_tag WHERE name IN (:labels) AND create_by IN (:owners)")
                .bind("labels", List.of(RUN, RUN + "-news")).bind("owners", List.of(ACTOR, TARGET));
        var filters = new com.arte.app.pojo.dw.param.StickyParam();
        filters.setTitle(RUN);
        filters.setContent("verify");
        filters.setSize(1);
        var locale = java.util.Locale.SIMPLIFIED_CHINESE;
        try {
            var actorSticky = stickies.addSticky(ACTOR, command).block(DEADLINE);
            var targetSticky = stickies.addSticky(TARGET, command).block(DEADLINE);
            var second = stickies.addSticky(ACTOR, command).block(DEADLINE);
            assertNotEquals(actorSticky.getId(), targetSticky.getId());
            assertEquals(ACTOR, actorSticky.getCreateBy());
            assertEquals(com.arte.core.enums.YesOrNoEnum.YES, actorSticky.getFoldFlag());
            assertEquals(com.arte.app.common.enums.DwStickyShowTypeEnum.TEXT, actorSticky.getShowType());
            assertEquals(LocalDate.now(), actorSticky.getEndDate());
            assertNull(stickies.getStickyById(TARGET, actorSticky.getId()).block(DEADLINE));
            var firstPage = stickies.listStickies(ACTOR, filters, locale).block(DEADLINE);
            assertEquals(2, firstPage.getTotal());
            assertEquals(List.of(actorSticky.getId()), firstPage.getRecords().stream().map(item -> item.getId()).toList());
            filters.setCurrent(2);
            assertEquals(second.getId(), stickies.listStickies(ACTOR, filters, locale).block(DEADLINE)
                    .getRecords().getFirst().getId());
            filters.setCurrent(1);
            db.sql("""
                            INSERT INTO arte_base_tag (name, status, order_id, create_by, update_by)
                            VALUES (:label, '1', 1, :actor, :actor), (:label, '1', 1, :target, :target),
                                   (:news, '1', 2, :actor, :actor)
                            """).bind("label", RUN).bind("news", RUN + "-news").bind("actor", ACTOR)
                    .bind("target", TARGET).then().block(DEADLINE);
            var tag = db.sql("SELECT id FROM arte_base_tag WHERE name = :label AND create_by = :owner");
            int ownTag = tag.bind("label", RUN).bind("owner", ACTOR).mapValue(Integer.class).one().block(DEADLINE);
            int foreignTag = tag.bind("label", RUN).bind("owner", TARGET).mapValue(Integer.class).one().block(DEADLINE);
            int newsTag = tag.bind("label", RUN + "-news").bind("owner", ACTOR).mapValue(Integer.class).one().block(DEADLINE);
            var link = new com.arte.app.pojo.base.TagRelationDto();
            link.setTagType(com.arte.app.common.enums.TagTypeEnum.STICKY).setSourceId(actorSticky.getId()).setTagId(ownTag);
            assertTrue(relations.addRelation(ACTOR, link).block(DEADLINE));
            link.setTagId(foreignTag);
            assertTrue(relations.addRelation(TARGET, link).block(DEADLINE));
            link.setTagId(newsTag).setTagType(com.arte.app.common.enums.TagTypeEnum.NEWS);
            assertTrue(relations.addRelation(ACTOR, link).block(DEADLINE));
            assertEquals(List.of(ownTag), stickies.getStickyById(ACTOR, actorSticky.getId()).block(DEADLINE).getTags());
            filters.setTags(Set.of(foreignTag, newsTag));
            assertEquals(0, stickies.listStickies(ACTOR, filters, locale).block(DEADLINE).getTotal());
            filters.setTags(Set.of(ownTag));
            assertEquals(List.of(actorSticky.getId()), stickies.listStickies(ACTOR, filters, locale).block(DEADLINE)
                    .getRecords().stream().map(item -> item.getId()).toList());

            var edit = new com.arte.app.pojo.dw.StickyDto();
            edit.setId(actorSticky.getId()).setTitle(RUN + "-edit").setEndDate(LocalDate.now().plusDays(1))
                    .setWidth(300).setHeight(250).setOrderId(2).setFoldFlag(com.arte.core.enums.YesOrNoEnum.NO)
                    .setThemeColor("#abcdef");
            assertFalse(stickies.deleteSticky(TARGET, edit).block(DEADLINE));
            assertFalse(stickies.updateSticky(TARGET, edit).block(DEADLINE));
            assertEquals("sticky rollback", assertThrows(IllegalStateException.class, () ->
                    transactions.required(() -> stickies.resizeSticky(ACTOR, edit)
                            .then(stickies.deleteSticky(ACTOR, edit))
                            .then(Mono.error(new IllegalStateException("sticky rollback")))).block(DEADLINE)).getMessage());
            assertEquals(200, stickies.getStickyById(ACTOR, actorSticky.getId()).block(DEADLINE).getWidth());
            assertTrue(stickies.updateSticky(ACTOR, edit).block(DEADLINE));
            assertTrue(stickies.resizeSticky(ACTOR, edit).block(DEADLINE));
            assertTrue(stickies.orderSticky(ACTOR, edit).block(DEADLINE));
            assertTrue(stickies.foldSticky(ACTOR, edit).block(DEADLINE));
            assertTrue(stickies.switchThemeColor(ACTOR, edit).block(DEADLINE));
            var saved = stickies.getStickyById(ACTOR, actorSticky.getId()).block(DEADLINE);
            assertEquals(edit.getTitle(), saved.getTitle());
            assertNull(saved.getContent());
            assertEquals(edit.getEndDate(), saved.getEndDate());
            assertEquals(300, saved.getWidth());
            assertEquals(250, saved.getHeight());
            assertEquals(2, saved.getOrderId());
            assertEquals(com.arte.core.enums.YesOrNoEnum.NO, saved.getFoldFlag());
            assertEquals("abcdef", saved.getThemeColor());
            assertTrue(stickies.deleteSticky(ACTOR, edit).block(DEADLINE));
            assertEquals(com.arte.core.enums.StatusEnum.CLOSED,
                    stickies.getStickyById(ACTOR, actorSticky.getId()).block(DEADLINE).getStatus());
            filters.setContent(null);
            assertEquals(0, stickies.listStickies(ACTOR, filters, locale).block(DEADLINE).getTotal());
        } finally {
            tagIds.mapValue(Integer.class).all().collectList()
                    .filter(ids -> !ids.isEmpty())
                    .flatMap(ids -> db.sql("DELETE FROM arte_base_tag_relation WHERE tag_id IN (:ids)").bind("ids", ids).then()
                            .then(db.sql("DELETE FROM arte_base_tag WHERE id IN (:ids)").bind("ids", ids).then()))
                    .then(db.sql("DELETE FROM arte_dw_sticky WHERE title IN (:titles) AND create_by IN (:owners)")
                            .bind("titles", List.of(RUN, RUN + "-edit")).bind("owners", List.of(ACTOR, TARGET)).then())
                    .block(FIXTURE_DEADLINE);
        }
    }

    @Test
    void reactiveMenuWritesPersistAuditAndInvalidateCachesOnlyOnCommit() {
        var menus = new MenuServiceImpl();
        ReflectionTestUtils.setField(menus, "databaseClient", db);
        ReflectionTestUtils.setField(menus, "publicTransactionRunner", transactions);
        ReflectionTestUtils.setField(menus, "publicOutboxStore", context.getBean(PublicOutboxStore.class));
        ReflectionTestUtils.setField(menus, "caches", new RbacCaches(null, true, false));
        var create = new com.arte.app.pojo.rbac.MenuDto();
        create.setMenuCode(RUN);
        create.setMenuName("fixture menu");
        create.setMenuUrl("/fixture");
        create.setStatus(StatusEnum.DOING);
        create.setCreateBy("fixture-body-ignored");
        try {
            assertEquals("menu rollback", assertThrows(IllegalStateException.class, () -> transactions.required(() ->
                    menus.addMenu(ACTOR, create).then(Mono.error(new IllegalStateException("menu rollback"))))
                    .block(DEADLINE)).getMessage());
            assertNull(menus.getDisplayByCode(RUN).block(DEADLINE));
            assertTrue(menus.addMenu(ACTOR, create).block(DEADLINE));
            var current = menus.getDisplayByCode(RUN).block(DEADLINE);
            assertEquals(ACTOR, current.getCreateBy());
            assertEquals(YesOrNoEnum.YES, current.getShowFlag());
            assertEquals(0, current.getRowVersion());
            var update = new com.arte.app.pojo.rbac.MenuDto();
            update.setId(current.getId());
            update.setMenuName("updated menu");
            update.setOrderId(7);
            update.setUpdateBy("fixture-body-ignored");
            assertTrue(menus.updateMenu(TARGET, update).block(DEADLINE));
            var saved = menus.getDisplayByCode(RUN).block(DEADLINE);
            assertEquals("updated menu", saved.getMenuName());
            assertEquals(7, saved.getOrderId());
            assertEquals("/fixture", saved.getMenuUrl());
            assertEquals(ACTOR, saved.getCreateBy());
            assertEquals(TARGET, saved.getUpdateBy());
            assertEquals(6L, db.sql("SELECT COUNT(*) FROM arte_platform_outbox WHERE id IN (:events)")
                    .bind("events", List.copyOf(EVENT_IDS)).mapValue(Long.class).one().block(DEADLINE));

            var operations = new MenuOperationServiceImpl();
            ReflectionTestUtils.setField(operations, "databaseClient", db);
            ReflectionTestUtils.setField(operations, "publicTransactionRunner", transactions);
            ReflectionTestUtils.setField(operations, "publicOutboxStore", context.getBean(PublicOutboxStore.class));
            ReflectionTestUtils.setField(operations, "caches", new RbacCaches(null, true, false));
            ReflectionTestUtils.setField(menus, "menuOperationService", operations);
            var operation = new com.arte.app.pojo.rbac.MenuOperationDto();
            operation.setMenuCode(RUN);
            operation.setOperationCode("view");
            operation.setOperationName("fixture grant");
            operation.setStatus(StatusEnum.DOING);
            assertTrue(operations.addMenuOperation(ACTOR, operation).block(DEADLINE));
            String authority = RUN + ":view";
            grant(ACTOR, "user_to_operation", authority).then(grant(ROLE, "role_to_operation", authority)).block(DEADLINE);
            var operationQuery = new MenuOperationParam().setMenuCodes(Set.of(RUN)).setOperationCode("view");
            var menuParam = new MenuParam().setMenuCode(RUN);
            menuParam.setId(current.getId());
            assertEquals("cascade rollback", assertThrows(IllegalStateException.class, () -> transactions.required(() ->
                    menus.deactivateMenu(ACTOR, menuParam).then(Mono.error(new IllegalStateException("cascade rollback"))))
                    .block(DEADLINE)).getMessage());
            assertEquals(StatusEnum.DOING, menus.getDisplayByCode(RUN).block(DEADLINE).getStatus());
            assertEquals(StatusEnum.DOING, operations.getMenuOperation(operationQuery).block(DEADLINE).getStatus());
            assertTrue(bindingTargets(ACTOR, "user_to_operation").contains(authority));
            assertTrue(bindingTargets(ROLE, "role_to_operation").contains(authority));
            assertTrue(menus.deactivateMenu(ACTOR, menuParam).block(DEADLINE));
            assertEquals(StatusEnum.CLOSED, menus.getDisplayByCode(RUN).block(DEADLINE).getStatus());
            assertEquals(StatusEnum.CLOSED, operations.getMenuOperation(operationQuery).block(DEADLINE).getStatus());
            assertEquals(List.of("user:delete"), bindingTargets(ACTOR, "user_to_operation"));
            assertTrue(bindingTargets(ROLE, "role_to_operation").isEmpty());
            assertEquals(13L, db.sql("SELECT COUNT(*) FROM arte_platform_outbox WHERE id IN (:events)")
                    .bind("events", List.copyOf(EVENT_IDS)).mapValue(Long.class).one().block(DEADLINE));
            assertTrue(operations.deactivateMenuOperation(ACTOR, operationQuery.setStatus(StatusEnum.DOING)).block(DEADLINE));
            assertEquals(StatusEnum.DOING, operations.getMenuOperation(operationQuery).block(DEADLINE).getStatus());
            assertEquals(List.of("user:delete"), bindingTargets(ACTOR, "user_to_operation"));
        } finally {
            db.sql("DELETE FROM arte_rbac_menu_operation WHERE menu_code = :menu").bind("menu", RUN).then()
                    .then(db.sql("DELETE FROM arte_rbac_menu WHERE menu_code = :menu").bind("menu", RUN).then())
                    .then(clearGrants()).block(FIXTURE_DEADLINE);
        }
    }

    @Test
    void reactiveMenuOperationWritesPersistAuditAndInvalidateCachesOnlyOnCommit() {
        var operations = new MenuOperationServiceImpl();
        ReflectionTestUtils.setField(operations, "databaseClient", db);
        ReflectionTestUtils.setField(operations, "publicTransactionRunner", transactions);
        ReflectionTestUtils.setField(operations, "publicOutboxStore", context.getBean(PublicOutboxStore.class));
        ReflectionTestUtils.setField(operations, "caches", new RbacCaches(null, true, false));
        var create = new com.arte.app.pojo.rbac.MenuOperationDto();
        create.setMenuCode(RUN);
        create.setOperationCode("view");
        create.setOperationName("fixture operation");
        create.setStatus(StatusEnum.DOING);
        create.setCreateBy("fixture-body-ignored");
        var query = new MenuOperationParam().setMenuCodes(Set.of(RUN)).setOperationCode("view");
        try {
            assertEquals("operation rollback", assertThrows(IllegalStateException.class, () -> transactions.required(() ->
                    operations.addMenuOperation(ACTOR, create).then(Mono.error(new IllegalStateException("operation rollback"))))
                    .block(DEADLINE)).getMessage());
            assertNull(operations.getMenuOperation(query).block(DEADLINE));
            assertTrue(operations.addMenuOperation(ACTOR, create).block(DEADLINE));
            assertFalse(operations.addMenuOperation(ACTOR, create).block(DEADLINE));
            var current = operations.getMenuOperation(query).block(DEADLINE);
            assertEquals(ACTOR, current.getCreateBy());
            assertEquals(ACTOR, current.getUpdateBy());

            var update = new com.arte.app.pojo.rbac.MenuOperationDto();
            update.setId(current.getId());
            update.setDescription("updated operation");
            update.setUpdateBy("fixture-body-ignored");
            assertTrue(operations.updateMenuOperation(TARGET, update).block(DEADLINE));
            var saved = operations.getMenuOperation(query).block(DEADLINE);
            assertEquals("updated operation", saved.getDescription());
            assertEquals(ACTOR, saved.getCreateBy());
            assertEquals(TARGET, saved.getUpdateBy());
            assertEquals(StatusEnum.DOING, saved.getStatus());
            assertEquals(6L, db.sql("SELECT COUNT(*) FROM arte_platform_outbox WHERE id IN (:events)")
                    .bind("events", List.copyOf(EVENT_IDS)).mapValue(Long.class).one().block(DEADLINE));
        } finally {
            db.sql("DELETE FROM arte_rbac_menu_operation WHERE menu_code = :menu").bind("menu", RUN).then().block(FIXTURE_DEADLINE);
        }
    }

    @Test
    void reactiveAccountProfileWriteKeepsCredentialsAndCommitsCacheInvalidation() {
        var users = new UserServiceImpl();
        ReflectionTestUtils.setField(users, "databaseClient", db);
        ReflectionTestUtils.setField(users, "publicTransactionRunner", transactions);
        ReflectionTestUtils.setField(users, "publicOutboxStore", context.getBean(PublicOutboxStore.class));
        ReflectionTestUtils.setField(users, "caches", new RbacCaches(null, true, false));
        String name = RUN + "-profile";
        try {
            insert(name, "9").block(DEADLINE);
            var original = users.getDisplayByName(name).block(DEADLINE);
            var update = new com.arte.app.pojo.rbac.UserDto();
            update.setId(original.getId());
            update.setDescription("profile description");
            update.setPassword("fixture-body-ignored");
            update.setCreateBy("fixture-body-ignored");
            update.setUpdateBy("fixture-body-ignored");
            assertEquals("profile rollback", assertThrows(IllegalStateException.class, () -> transactions.required(() ->
                    users.updateUser(ACTOR, update).then(Mono.error(new IllegalStateException("profile rollback")))).block(DEADLINE)).getMessage());
            assertNull(users.getDisplayByName(name).block(DEADLINE).getDescription());
            assertTrue(users.updateUser(ACTOR, update).block(DEADLINE));
            var saved = users.getDisplayByName(name).block(DEADLINE);
            assertEquals("profile description", saved.getDescription());
            assertEquals(original.getCreateBy(), saved.getCreateBy());
            assertEquals(original.getCreateTime(), saved.getCreateTime());
            assertEquals(original.getEmail(), saved.getEmail());
            assertEquals(ACTOR, saved.getUpdateBy());
            assertEquals("unused", db.sql("SELECT password FROM arte_rbac_user WHERE id = :id")
                    .bind("id", original.getId()).mapValue(String.class).one().block(DEADLINE));
            assertEquals(1L, db.sql("SELECT COUNT(*) FROM arte_platform_outbox WHERE id IN (:events)")
                    .bind("events", List.copyOf(EVENT_IDS)).mapValue(Long.class).one().block(DEADLINE));
        } finally {
            db.sql("DELETE FROM arte_rbac_user WHERE user_name = :name").bind("name", name).then().block(FIXTURE_DEADLINE);
        }
    }

    @Test
    void reactiveAccountCreationInitializesDefaultsOnlyAfterCommit() {
        var users = new UserServiceImpl();
        var relations = new com.arte.app.service.rbac.RbacRelationServiceImpl();
        var caches = new RbacCaches(null, true, false);
        var encoder = new org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder(4);
        var security = new com.arte.app.config.bean.WebSecurityProperties();
        security.setDefaultPassword("rbac-test-default");
        for (var service : List.of(users, relations)) {
            ReflectionTestUtils.setField(service, "databaseClient", db);
            ReflectionTestUtils.setField(service, "publicTransactionRunner", transactions);
            ReflectionTestUtils.setField(service, "publicOutboxStore", context.getBean(PublicOutboxStore.class));
            ReflectionTestUtils.setField(service, "caches", caches);
        }
        ReflectionTestUtils.setField(users, "bCryptPasswordEncoder", encoder);
        ReflectionTestUtils.setField(users, "webSecurityProperties", security);
        ReflectionTestUtils.setField(users, "rbacRelationService", relations);
        String name = RUN + "-new";
        var account = new com.arte.app.pojo.rbac.UserDto();
        account.setUserName(name);
        account.setStatus(StatusEnum.DOING);
        account.setEmail(name + "@test.invalid");
        account.setMobile(RUN.substring(3) + "9");
        account.setCreateBy("body-actor-ignored");
        account.setPassword("body-password-ignored");
        var defaults = db.sql("""
                        SELECT CONCAT(binding_type, ':', target) FROM arte_rbac_relation
                        WHERE source = :name AND create_by = :name ORDER BY 1
                        """).bind("name", name).mapValue(String.class).all().collectList();
        var labels = db.sql("""
                        SELECT name FROM arte_base_tag WHERE create_by = :name AND update_by = :name ORDER BY order_id
                        """).bind("name", name).mapValue(String.class).all().collectList();
        try {
            assertEquals("account rollback", assertThrows(IllegalStateException.class, () -> transactions.required(() ->
                    users.addUser(ACTOR, account).then(Mono.error(new IllegalStateException("account rollback"))))
                    .block(DEADLINE)).getMessage());
            assertNull(users.getDisplayByName(name).block(DEADLINE));
            assertEquals(List.of(), defaults.block(DEADLINE));
            assertEquals(List.of(), labels.block(DEADLINE));

            assertTrue(users.addUser(ACTOR, account).block(DEADLINE));
            var saved = users.getDisplayByName(name).block(DEADLINE);
            assertTrue(saved.getId() > 0);
            assertEquals(ACTOR, saved.getCreateBy());
            assertEquals(ACTOR, saved.getUpdateBy());
            var hash = db.sql("SELECT password FROM arte_rbac_user WHERE id = :id")
                    .bind("id", saved.getId()).mapValue(String.class).one().block(DEADLINE);
            assertTrue(encoder.matches(security.getDefaultPassword(), hash));
            assertEquals(List.of("user_to_menu:HomePage", "user_to_menu:TextFormatter", "user_to_menu:Tools",
                            "user_to_operation:menu:list", "user_to_operation:tag:list", "user_to_operation:website:list",
                            "user_to_operation:website:refresh"),
                    defaults.filter(grants -> grants.size() == 7)
                            .repeatWhenEmpty(retries -> retries.delayElements(Duration.ofMillis(25))).block(DEADLINE));
            assertEquals(Arrays.stream(com.arte.app.common.enums.TagTypeEnum.values())
                    .map(com.arte.app.common.enums.TagTypeEnum::getDescription).toList(), labels.block(DEADLINE));
            assertEquals(2L, db.sql("SELECT COUNT(*) FROM arte_platform_outbox WHERE id IN (:events)")
                    .bind("events", List.copyOf(EVENT_IDS)).mapValue(Long.class).one().block(DEADLINE));
        } finally {
            db.sql("DELETE FROM arte_rbac_relation WHERE source = :name").bind("name", name).then()
                    .then(db.sql("DELETE FROM arte_base_tag WHERE create_by = :name").bind("name", name).then())
                    .then(db.sql("DELETE FROM arte_rbac_user WHERE user_name = :name").bind("name", name).then())
                    .block(FIXTURE_DEADLINE);
        }
    }

    @Test
    void reactiveLoginReadsCommittedCredentialsAndActivePermissionsFromOneSnapshot() {
        var users = new UserServiceImpl();
        ReflectionTestUtils.setField(users, "databaseClient", db);
        ReflectionTestUtils.setField(users, "publicTransactionRunner", transactions);
        var source = context.getBean(DataSource.class);
        var jdbc = new JdbcTemplate(source);
        var caller = new TransactionTemplate(new JdbcTransactionManager(source));
        try {
            db.sql("""
                            INSERT INTO arte_rbac_role (role_code, role_name, status, create_by, update_by)
                            VALUES (:role, :role, '1', :actor, :actor)
                            """).bind("role", ROLE).bind("actor", ACTOR).then()
                    .then(grant(ACTOR, "user_to_role", ROLE))
                    .then(grant(ROLE, "role_to_operation", "tag:list"))
                    .block(DEADLINE);
            caller.executeWithoutResult(transaction -> {
                jdbc.update("UPDATE arte_rbac_user SET password = 'fixture-uncommitted', status = '3' WHERE id = ?", actorId);
                var details = (JwtUserDto) users.loadUserByUsername(ACTOR);
                assertEquals("unused", details.getPassword());
                assertTrue(details.isEnabled());
                assertEquals(actorId, details.userOnlineInfo().getId());
                assertEquals(actorCreatedAt, details.userOnlineInfo().getAccountCreatedAt());
                assertEquals(ACTOR + "@test.invalid", details.userOnlineInfo().getEmail());
                assertEquals(List.of(ROLE), details.userOnlineInfo().getRoles());
                assertEquals(Set.of("tag:list", "user:delete"), new HashSet<>(details.userOnlineInfo().getMenuOperations()));
                assertEquals("fixture-uncommitted", jdbc.queryForObject(
                        "SELECT password FROM arte_rbac_user WHERE id = ?", String.class, actorId));
                transaction.setRollbackOnly();
            });
            db.sql("UPDATE arte_rbac_role SET status = '3' WHERE role_code = :role")
                    .bind("role", ROLE).then().block(DEADLINE);
            var current = (JwtUserDto) users.readLoginDetails(ACTOR).block(DEADLINE);
            assertEquals(Set.of("user:delete"), new HashSet<>(current.userOnlineInfo().getMenuOperations()));
            assertTrue(current.userOnlineInfo().getRoles().isEmpty());
        } finally {
            clearGrants().block(FIXTURE_DEADLINE);
        }
    }

    @Test
    void reactiveLoginRejectsMissingInactiveAndIncompleteCredentials() {
        var users = new UserServiceImpl();
        ReflectionTestUtils.setField(users, "databaseClient", db);
        ReflectionTestUtils.setField(users, "publicTransactionRunner", transactions);
        var rejected = org.springframework.security.core.userdetails.UsernameNotFoundException.class;
        assertThrows(rejected, () -> new UserServiceImpl().loadUserByUsername(" "));
        assertThrows(rejected, () -> users.readLoginDetails(RUN + "-missing").block(DEADLINE));
        assertThrows(rejected, () -> users.readLoginDetails(ACTOR + "' OR '1'='1").block(DEADLINE));
        try {
            for (String unavailableStatus : List.of("0", "2", "3", "9")) {
                db.sql("UPDATE arte_rbac_user SET status = :status WHERE id = :id").bind("status", unavailableStatus)
                        .bind("id", actorId).then().block(DEADLINE);
                assertThrows(rejected, () -> users.readLoginDetails(ACTOR).block(DEADLINE));
            }
            db.sql("UPDATE arte_rbac_user SET status = '1', password = ' ' WHERE id = :id").bind("id", actorId)
                    .then().block(DEADLINE);
            assertThrows(rejected, () -> users.readLoginDetails(ACTOR).block(DEADLINE));
        } finally {
            db.sql("UPDATE arte_rbac_user SET status = '1', password = 'unused' WHERE id = :id").bind("id", actorId)
                    .then().block(FIXTURE_DEADLINE);
        }
    }

    @Test
    void reactiveSessionPermissionsRequireTheOriginalActiveAccount() {
        var users = new UserServiceImpl();
        ReflectionTestUtils.setField(users, "databaseClient", db);
        ReflectionTestUtils.setField(users, "publicTransactionRunner", transactions);
        var session = new UserOnlineInfo().setId(actorId).setUserName(ACTOR).setAccountCreatedAt(actorCreatedAt)
                .setStatus(StatusEnum.CLOSED).setMenuOperations(List.of("obsolete-grant"));
        try {
            db.sql("""
                            INSERT INTO arte_rbac_role (role_code, role_name, status, create_by, update_by)
                            VALUES (:role, :role, '1', :actor, :actor)
                            """).bind("role", ROLE).bind("actor", ACTOR).then()
                    .then(grant(ACTOR, "user_to_role", ROLE))
                    .then(grant(ROLE, "role_to_menu", "inherited-menu"))
                    .then(grant(ROLE, "role_to_operation", "tag:list"))
                    .block(DEADLINE);
            var current = users.refreshSessionPermissions(session).block(DEADLINE);
            assertEquals(StatusEnum.DOING, current.getStatus());
            assertEquals(List.of("inherited-menu"), current.getMenus());
            assertEquals(List.of(ROLE), current.getRoles());
            assertEquals(Set.of("tag:list", "user:delete"), new HashSet<>(current.getMenuOperations()));

            assertNull(users.refreshSessionPermissions(session.setAccountCreatedAt(actorCreatedAt.minusSeconds(1))).block(DEADLINE));
            assertNull(users.refreshSessionPermissions(session.setAccountCreatedAt(null)).block(DEADLINE));
            assertNull(users.refreshSessionPermissions(session.setId(null).setAccountCreatedAt(actorCreatedAt)).block(DEADLINE));
            assertNull(users.refreshSessionPermissions(session.setId(Long.MAX_VALUE)).block(DEADLINE));
            session.setId(actorId);
            db.sql("UPDATE arte_rbac_user SET user_name = :name WHERE id = :id")
                    .bind("name", RUN + "-renamed").bind("id", actorId).then().block(DEADLINE);
            assertNull(users.refreshSessionPermissions(session).block(DEADLINE));
            db.sql("UPDATE arte_rbac_user SET user_name = :name, status = '3' WHERE id = :id")
                    .bind("name", ACTOR).bind("id", actorId).then().block(DEADLINE);
            assertNull(users.refreshSessionPermissions(session).block(DEADLINE));
        } finally {
            db.sql("UPDATE arte_rbac_user SET user_name = :name, status = '1' WHERE id = :id")
                    .bind("name", ACTOR).bind("id", actorId).then().then(clearGrants()).block(FIXTURE_DEADLINE);
        }
    }

    @Test
    void reactivePasswordWriteRequiresTheCurrentVerifiedAccountAndCommitsInvalidation() {
        var users = new UserServiceImpl();
        var encoder = new org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder(4);
        ReflectionTestUtils.setField(users, "databaseClient", db);
        ReflectionTestUtils.setField(users, "publicTransactionRunner", transactions);
        ReflectionTestUtils.setField(users, "publicOutboxStore", context.getBean(PublicOutboxStore.class));
        ReflectionTestUtils.setField(users, "caches", new RbacCaches(null, true, false));
        ReflectionTestUtils.setField(users, "bCryptPasswordEncoder", encoder);
        String name = RUN + "-pwd";
        try {
            insert(name, "9").block(DEADLINE);
            var original = users.getDisplayByName(name).block(DEADLINE);
            String oldPassword = "fixture-old-password";
            String oldHash = encoder.encode(oldPassword);
            db.sql("UPDATE arte_rbac_user SET password = :hash WHERE id = :id")
                    .bind("hash", oldHash).bind("id", original.getId()).then().block(DEADLINE);
            var storedHash = db.sql("SELECT password FROM arte_rbac_user WHERE id = :id")
                    .bind("id", original.getId()).mapValue(String.class).one();
            var online = new UserOnlineInfo().setId(original.getId()).setUserName(name)
                    .setAccountCreatedAt(original.getCreateTime()).setPassword(oldHash).setStatus(StatusEnum.DOING);
            var provider = new org.springframework.security.authentication.dao.DaoAuthenticationProvider(
                    username -> new JwtUserDto(online));
            provider.setPasswordEncoder(encoder);
            var manager = new org.springframework.security.authentication.ProviderManager(provider);
            var verified = manager.authenticate(UsernamePasswordAuthenticationToken.unauthenticated(name, oldPassword));
            assertNull(verified.getCredentials());
            assertFalse(users.changePassword(UsernamePasswordAuthenticationToken.unauthenticated(name, oldPassword),
                    "fixture-new-password").block(DEADLINE));
            var stale = UsernamePasswordAuthenticationToken.authenticated(new JwtUserDto(new UserOnlineInfo()
                    .setId(original.getId()).setUserName(name).setPassword(oldHash)
                    .setAccountCreatedAt(original.getCreateTime().minusSeconds(1))), null, List.of());
            assertFalse(users.changePassword(stale, "fixture-new-password").block(DEADLINE));
            assertEquals("password rollback", assertThrows(IllegalStateException.class, () -> transactions.required(() ->
                    users.changePassword(verified, "fixture-new-password")
                            .then(Mono.error(new IllegalStateException("password rollback")))).block(DEADLINE)).getMessage());
            assertTrue(encoder.matches(oldPassword, storedHash.block(DEADLINE)));
            assertTrue(users.changePassword(verified, "fixture-new-password").block(DEADLINE));
            assertFalse(users.changePassword(verified, "fixture-overwrite").block(DEADLINE));
            assertTrue(encoder.matches("fixture-new-password", storedHash.block(DEADLINE)));
            assertEquals(name, users.getDisplayByName(name).block(DEADLINE).getUpdateBy());
            assertEquals(1L, db.sql("SELECT COUNT(*) FROM arte_platform_outbox WHERE id IN (:events)")
                    .bind("events", List.copyOf(EVENT_IDS)).mapValue(Long.class).one().block(DEADLINE));
        } finally {
            db.sql("DELETE FROM arte_rbac_user WHERE user_name = :name").bind("name", name).then().block(FIXTURE_DEADLINE);
        }
    }

    @Test
    void reactiveRoleWritesUseTrustedAuditAndTransactionalCacheInvalidation() {
        var roles = new RoleServiceImpl();
        ReflectionTestUtils.setField(roles, "databaseClient", db);
        ReflectionTestUtils.setField(roles, "publicTransactionRunner", transactions);
        ReflectionTestUtils.setField(roles, "publicOutboxStore", context.getBean(PublicOutboxStore.class));
        ReflectionTestUtils.setField(roles, "caches", new RbacCaches(null, true, false));
        var create = new com.arte.app.pojo.rbac.RoleDto();
        create.setRoleCode(ROLE);
        create.setRoleName(ROLE);
        create.setStatus(StatusEnum.DOING);
        create.setCreateBy("body-actor");
        try {
            assertEquals("role rollback", assertThrows(IllegalStateException.class, () -> transactions.required(() ->
                    roles.addRole(ACTOR, create).then(Mono.error(new IllegalStateException("role rollback")))).block(DEADLINE)).getMessage());
            assertNull(roles.getDisplayByCode(new RoleParam().setRoleCode(ROLE)).block(DEADLINE));
            assertTrue(roles.addRole(ACTOR, create).block(DEADLINE));
            assertFalse(roles.addRole(ACTOR, create).block(DEADLINE));
            var current = roles.getDisplayByCode(new RoleParam().setRoleCode(ROLE)).block(DEADLINE);
            assertEquals(ACTOR, current.getCreateBy());
            assertEquals(ACTOR, current.getUpdateBy());
            assertEquals(0, current.getRowVersion());

            var update = new com.arte.app.pojo.rbac.RoleDto();
            update.setId(current.getId());
            update.setDescription("updated");
            update.setUpdateBy("body-actor");
            assertTrue(roles.updateRole(TARGET, update).block(DEADLINE));
            var updated = roles.getDisplayByCode(new RoleParam().setRoleCode(ROLE)).block(DEADLINE);
            assertEquals("updated", updated.getDescription());
            assertEquals(ACTOR, updated.getCreateBy());
            assertEquals(TARGET, updated.getUpdateBy());
            var deactivate = new RoleParam().setRoleCode(RUN + "-wrong");
            deactivate.setId(current.getId());
            assertFalse(roles.deactivateRole(ACTOR, deactivate).block(DEADLINE));
            assertTrue(roles.deactivateRole(ACTOR, deactivate.setRoleCode(ROLE)).block(DEADLINE));
            assertEquals(StatusEnum.CLOSED, roles.getDisplayByCode(new RoleParam().setRoleCode(ROLE)).block(DEADLINE).getStatus());
            assertEquals(6L, db.sql("SELECT COUNT(*) FROM arte_platform_outbox WHERE id IN (:events)")
                    .bind("events", List.copyOf(EVENT_IDS)).mapValue(Long.class).one().block(DEADLINE));
        } finally {
            clearGrants().block(FIXTURE_DEADLINE);
        }
    }

    @Test
    void reactiveRbacBindingReplacementCommitsRelationsAndCacheEventsAtomically() {
        var relations = new com.arte.app.service.rbac.RbacRelationServiceImpl();
        ReflectionTestUtils.setField(relations, "databaseClient", db);
        ReflectionTestUtils.setField(relations, "publicTransactionRunner", transactions);
        ReflectionTestUtils.setField(relations, "publicOutboxStore", context.getBean(PublicOutboxStore.class));
        ReflectionTestUtils.setField(relations, "caches", new RbacCaches(null, true, false));
        var userBinding = com.arte.app.common.enums.RbacRelationEnum.USER_TO_ROLE;
        var roleBinding = com.arte.app.common.enums.RbacRelationEnum.ROLE_TO_MENU;
        try {
            db.sql("""
                    INSERT INTO arte_rbac_role (role_code, role_name, status, create_by, update_by)
                    VALUES (:code, :code, '1', :audit, :audit)
                    """).bind("code", ROLE).bind("audit", RUN).then()
                    .then(grant(ACTOR, userBinding.getValue(), "prior-role"))
                    .then(grant(ROLE, roleBinding.getValue(), "prior-menu")).block(DEADLINE);
            assertFalse(relations.replaceBindings(ACTOR, RUN + "-missing", List.of("role"), userBinding).block(DEADLINE));
            assertEquals("binding rollback", assertThrows(IllegalStateException.class, () -> transactions.required(() ->
                    relations.replaceBindings(ACTOR, ACTOR, List.of(ROLE, ROLE), userBinding)
                            .then(relations.replaceBindings(ACTOR, ROLE, List.of("menu-one", "menu-two"), roleBinding))
                            .then(Mono.error(new IllegalStateException("binding rollback")))).block(DEADLINE)).getMessage());
            assertEquals(List.of("prior-role"), bindingTargets(ACTOR, userBinding.getValue()));
            assertEquals(List.of("prior-menu"), bindingTargets(ROLE, roleBinding.getValue()));
            assertEquals(0L, db.sql("SELECT COUNT(*) FROM arte_platform_outbox WHERE id IN (:events)")
                    .bind("events", List.copyOf(EVENT_IDS)).mapValue(Long.class).one().block(DEADLINE));

            assertTrue(transactions.required(() -> relations.replaceBindings(ACTOR, ACTOR, List.of(ROLE, ROLE), userBinding)
                    .then(relations.replaceBindings(ACTOR, ROLE, List.of("menu-two", "menu-one"), roleBinding))).block(DEADLINE));
            assertEquals(List.of(ROLE), bindingTargets(ACTOR, userBinding.getValue()));
            assertEquals(List.of("menu-one", "menu-two"), bindingTargets(ROLE, roleBinding.getValue()));
            assertEquals(ACTOR, db.sql("""
                    SELECT create_by FROM arte_rbac_relation WHERE source = :source AND binding_type = :type
                    """).bind("source", ACTOR).bind("type", userBinding.getValue()).mapValue(String.class).one().block(DEADLINE));
            var cacheNames = db.sql("""
                    SELECT JSON_UNQUOTE(JSON_EXTRACT(event, '$.attributes.cacheName')) AS name
                    FROM arte_platform_outbox WHERE id IN (:events)
                    """).bind("events", List.copyOf(EVENT_IDS)).mapValue(String.class).all().collectList().block(DEADLINE);
            assertEquals(2, cacheNames.size());
            assertEquals(Set.of(com.arte.core.cache.CacheTypeEnum.USER.getCacheName(), com.arte.core.cache.CacheTypeEnum.ROLE.getCacheName()),
                    Set.copyOf(cacheNames));

            assertTrue(relations.replaceBindings(ACTOR, ROLE, null, roleBinding).block(DEADLINE));
            assertEquals(List.of(), bindingTargets(ROLE, roleBinding.getValue()));
            var alreadyRemoved = Set.copyOf(EVENT_IDS);
            assertTrue(relations.replaceBindings(ACTOR, ROLE, List.of(), roleBinding).block(DEADLINE));
            assertEquals(alreadyRemoved, EVENT_IDS);

            var reverse = new RoleParam().setRoleCode(ROLE).setUserNames(List.of(ACTOR, TARGET, TARGET, RUN + "-missing"))
                    .setAssignOrCancel(true);
            assertTrue(relations.assignRoleToUsers(ACTOR, reverse).block(DEADLINE));
            assertEquals(List.of(ROLE), bindingTargets(TARGET, userBinding.getValue()));
            assertFalse(relations.assignRoleToUsers(ACTOR, reverse).block(DEADLINE));
            reverse.setAssignOrCancel(false);
            db.sql("UPDATE arte_rbac_role SET status = '3' WHERE role_code = :role").bind("role", ROLE).then().block(DEADLINE);
            assertFalse(relations.assignRoleToUsers(ACTOR, reverse).block(DEADLINE));
            assertEquals(List.of(ROLE), bindingTargets(TARGET, userBinding.getValue()));
            db.sql("UPDATE arte_rbac_role SET status = '1' WHERE role_code = :role").bind("role", ROLE).then().block(DEADLINE);
            assertEquals("reverse rollback", assertThrows(IllegalStateException.class, () -> transactions.required(() ->
                    relations.assignRoleToUsers(ACTOR, reverse).then(Mono.error(new IllegalStateException("reverse rollback"))))
                    .block(DEADLINE)).getMessage());
            assertEquals(List.of(ROLE), bindingTargets(ACTOR, userBinding.getValue()));
            assertEquals(List.of(ROLE), bindingTargets(TARGET, userBinding.getValue()));
            assertTrue(relations.assignRoleToUsers(ACTOR, reverse).block(DEADLINE));
            assertEquals(List.of(), bindingTargets(ACTOR, userBinding.getValue()));
            assertEquals(List.of(), bindingTargets(TARGET, userBinding.getValue()));
            assertFalse(relations.assignRoleToUsers(ACTOR, reverse).block(DEADLINE));
        } finally {
            db.sql("DELETE FROM arte_rbac_relation WHERE source = :source AND target = :role AND binding_type = 'user_to_role'")
                    .bind("source", TARGET).bind("role", ROLE).then().then(clearGrants()).block(FIXTURE_DEADLINE);
        }
    }

    private static List<String> bindingTargets(String source, String type) {
        return db.sql("""
                        SELECT target FROM arte_rbac_relation WHERE source = :source AND binding_type = :type ORDER BY target
                        """).bind("source", source).bind("type", type).mapValue(String.class).all().collectList().block(DEADLINE);
    }

    @Test
    void rbacDisplayDetailsUseDatabaseClientWithExistingFiltersAndRelations() {
        String roleCode = RUN + "-detail";
        String activeRole = roleCode + "-2";
        String menuCode = RUN + "-menu";
        String otherMenuCode = menuCode + "-2";
        var caches = new RbacCaches(null, false, false);
        var roles = new RoleServiceImpl();
        ReflectionTestUtils.setField(roles, "databaseClient", db);
        ReflectionTestUtils.setField(roles, "caches", caches);
        ReflectionTestUtils.setField(roles, "publicTransactionRunner", transactions);
        var operations = new MenuOperationServiceImpl();
        ReflectionTestUtils.setField(operations, "databaseClient", db);
        ReflectionTestUtils.setField(operations, "caches", caches);
        ReflectionTestUtils.setField(operations, "publicTransactionRunner", transactions);
        var menus = new MenuServiceImpl();
        ReflectionTestUtils.setField(menus, "databaseClient", db);
        ReflectionTestUtils.setField(menus, "caches", caches);
        ReflectionTestUtils.setField(menus, "publicTransactionRunner", transactions);
        var users = new UserServiceImpl();
        ReflectionTestUtils.setField(users, "databaseClient", db);
        ReflectionTestUtils.setField(users, "caches", caches);
        ReflectionTestUtils.setField(users, "publicTransactionRunner", transactions);
        try {
            db.sql("""
                            INSERT INTO arte_rbac_role (role_code, role_name, status, create_by, update_by, row_version)
                            VALUES (:code, :name, '3', :audit, :audit, 4), (:active, :active, '1', :audit, :audit, 0)
                            """).bind("code", roleCode).bind("name", roleCode + " title")
                    .bind("active", activeRole).bind("audit", RUN).then()
                    .then(db.sql("""
                                    INSERT INTO arte_rbac_menu (menu_code, menu_name, menu_url, status, show_flag, create_time)
                                    VALUES (:first, :first, '/', 1, '0', CURRENT_TIMESTAMP),
                                           (:second, :second, '/', 3, '1', CURRENT_TIMESTAMP)
                                    """).bind("first", menuCode).bind("second", otherMenuCode).then())
                    .then(grant(roleCode, "role_to_menu", menuCode))
                    .then(grant(roleCode, "role_to_operation", menuCode + ":view"))
                    .then(grant(roleCode, "user_to_role", "unrelated"))
                    .then(grant(TARGET, "user_to_role", activeRole))
                    .then(grant(TARGET, "user_to_role", roleCode))
                    .then(grant(TARGET, "user_to_menu", menuCode))
                    .then(grant(TARGET, "user_to_menu", otherMenuCode))
                    .then(grant(TARGET, "user_to_operation", menuCode + ":view"))
                    .then(db.sql("""
                                    INSERT INTO arte_rbac_menu_operation
                                        (menu_code, operation_code, operation_name, status, row_version, create_by, create_time)
                                    VALUES (:first, 'view', :name, 1, 7, :audit, CURRENT_TIMESTAMP),
                                           (:second, 'view', :name, 3, 8, :audit, CURRENT_TIMESTAMP)
                                    """).bind("first", menuCode).bind("second", otherMenuCode)
                            .bind("name", RUN).bind("audit", RUN).then()).block(DEADLINE);

            var role = roles.getDisplayByCode(new RoleParam().setRoleCode(roleCode)).block(DEADLINE);
            assertNotNull(role);
            assertEquals(StatusEnum.CLOSED, role.getStatus());
            assertEquals(4, role.getRowVersion());
            assertEquals(List.of(menuCode), role.getMenus());
            assertEquals(List.of(menuCode + ":view"), role.getMenuOperations());
            var roleFilter = new RoleParam().setRoleName(roleCode + " title").setStatus(StatusEnum.CLOSED);
            roleFilter.setId(role.getId());
            roleFilter.setCreateBy(RUN);
            roleFilter.setCreateTimeFloor(role.getCreateTime().minusSeconds(1));
            roleFilter.setCreateTimeCeil(role.getCreateTime().plusSeconds(1));
            var filteredRole = roles.getDisplayByCode(roleFilter).block(DEADLINE);
            assertNotNull(filteredRole);
            assertEquals(role.getId(), filteredRole.getId());
            assertEquals(role.getCreateTime(), filteredRole.getCreateTime());
            assertEquals(role.getMenus(), filteredRole.getMenus());
            assertEquals(role.getMenuOperations(), filteredRole.getMenuOperations());
            assertNull(roles.getDisplayByCode(roleFilter.setStatus(StatusEnum.DOING)).block(DEADLINE));

            var rolesPageFilter = new RoleParam();
            rolesPageFilter.setCreateBy(RUN);
            rolesPageFilter.setSize(1);
            var rolePage = roles.selectRoles(rolesPageFilter, java.util.Locale.US).block(DEADLINE);
            assertEquals(2L, rolePage.getTotal());
            assertEquals(roleCode, rolePage.getFirst().getRoleCode());
            rolesPageFilter.setCurrent(2);
            assertEquals(activeRole, roles.selectRoles(rolesPageFilter, java.util.Locale.US).block(DEADLINE).getFirst().getRoleCode());
            assertTrue(roles.selectRoles(rolesPageFilter.setStatus(StatusEnum.CLOSED), java.util.Locale.US).block(DEADLINE).isEmpty());
            var assignedRoles = roles.listRolesByUser(TARGET, java.util.Locale.US).block(DEADLINE);
            assertEquals(Boolean.TRUE, assignedRoles.stream().filter(item -> activeRole.equals(item.getRoleCode())).findFirst().orElseThrow().getAssigned());
            assertNull(assignedRoles.stream().filter(item -> roleCode.equals(item.getRoleCode())).findFirst().orElseThrow().getAssigned());
            assertThrows(IllegalStateException.class, () -> roles.listRolesByUser(RUN + "-missing", java.util.Locale.US).block(DEADLINE));

            var operation = operations.getMenuOperation(new MenuOperationParam().setMenuCodes(Set.of(menuCode))
                    .setOperationCode("view")).block(DEADLINE);
            assertNotNull(operation);
            assertEquals(StatusEnum.DOING, operation.getStatus());
            assertEquals(7, operation.getRowVersion());
            assertEquals(RUN, operation.getCreateBy());
            assertNull(operation.getUpdateTime());
            var operationFilter = new MenuOperationParam().setMenuCodes(Set.of(menuCode, otherMenuCode))
                    .setOperationName(RUN).setOperationCode("view");
            assertThrows(IncorrectResultSizeDataAccessException.class,
                    () -> operations.getMenuOperation(operationFilter).block(DEADLINE));
            assertEquals(operation.getId(), operations.getMenuOperation(operationFilter.setStatus(StatusEnum.DOING))
                    .block(DEADLINE).getId());
            assertNull(operations.getMenuOperation(operationFilter.setId(operation.getId()).setStatus(StatusEnum.CLOSED))
                    .block(DEADLINE));
            var operationPageFilter = new MenuOperationParam().setMenuCodes(Set.of(menuCode, otherMenuCode))
                    .setOperationName(RUN).setOperationCode("view");
            operationPageFilter.setSize(1);
            var operationPage = operations.selectMenuOperations(operationPageFilter, java.util.Locale.US).block(DEADLINE);
            assertEquals(2L, operationPage.getTotal());
            assertEquals(menuCode, operationPage.getFirst().getMenuCode());
            operationPageFilter.setCurrent(2);
            assertEquals(otherMenuCode, operations.selectMenuOperations(operationPageFilter, java.util.Locale.US).block(DEADLINE).getFirst().getMenuCode());
            assertTrue(operations.selectMenuOperations(operationPageFilter.setStatus(StatusEnum.DOING), java.util.Locale.US).block(DEADLINE).isEmpty());
            var operationAssignment = new RbacRelationParam().setSource(TARGET)
                    .setBindingType(com.arte.app.common.enums.RbacRelationEnum.USER_TO_OPERATION);
            var assignedOperations = operations.listMenuOperationsBySource(operationAssignment, java.util.Locale.US).block(DEADLINE);
            assertEquals(Boolean.TRUE, assignedOperations.stream().filter(item -> menuCode.equals(item.getMenuCode())).findFirst().orElseThrow().getAssigned());
            assertEquals(Boolean.FALSE, assignedOperations.stream().filter(item -> otherMenuCode.equals(item.getMenuCode())).findFirst().orElseThrow().getAssigned());
            operationAssignment.setSource(RUN + "-missing");
            var unassignedOperations = operations.listMenuOperationsBySource(operationAssignment, java.util.Locale.US).block(DEADLINE);
            assertNull(unassignedOperations.stream().filter(item -> menuCode.equals(item.getMenuCode())).findFirst().orElseThrow().getAssigned());

            var menu = menus.getDisplayByCode(menuCode).block(DEADLINE);
            assertNotNull(menu);
            assertEquals(YesOrNoEnum.NO, menu.getShowFlag());
            assertEquals(StatusEnum.DOING, menu.getStatus());
            assertNull(menu.getFatherId());
            assertNull(menus.getDisplayByCode(RUN + "-missing").block(DEADLINE));
            var exactMenu = new MenuParam().setMenuName(menuCode).setMenuUrl("/").setStatus(StatusEnum.DOING).setShowFlag(YesOrNoEnum.NO);
            exactMenu.setId(menu.getId());
            assertEquals(menu.getId(), menus.getDisplay(exactMenu).block(DEADLINE).getId());
            assertEquals(menu.getId(), menus.getDisplay(exactMenu.setMenuCode(menuCode).setStatus(StatusEnum.CLOSED)).block(DEADLINE).getId());
            exactMenu.setMenuCode(null).setStatus(StatusEnum.DOING);
            exactMenu.setSize(1);
            var menuPage = menus.selectMenus(exactMenu, java.util.Locale.US).block(DEADLINE);
            assertEquals(1L, menuPage.getTotal());
            assertEquals(menuCode, menuPage.getFirst().getMenuCode());
            exactMenu.setCurrent(2);
            assertTrue(menus.selectMenus(exactMenu, java.util.Locale.US).block(DEADLINE).isEmpty());

            var assignment = new RbacRelationParam().setSource(ACTOR)
                    .setBindingType(com.arte.app.common.enums.RbacRelationEnum.USER_TO_MENU);
            var unassigned = menus.listMenusBySource(assignment, java.util.Locale.US).block(DEADLINE);
            assertTrue(unassigned.stream().filter(item -> menuCode.equals(item.getMenuCode())).allMatch(item -> item.getAssigned() == null));
            grant(ACTOR, "user_to_menu", menuCode).block(DEADLINE);
            var assigned = menus.listMenusBySource(assignment, java.util.Locale.US).block(DEADLINE);
            assertEquals(Boolean.TRUE, assigned.stream().filter(item -> menuCode.equals(item.getMenuCode())).findFirst().orElseThrow().getAssigned());
            assertEquals(Boolean.FALSE, assigned.stream().filter(item -> otherMenuCode.equals(item.getMenuCode())).findFirst().orElseThrow().getAssigned());
            db.sql("""
                    UPDATE arte_rbac_menu SET father_id = :parent, description = 'fixture child', order_id = 10 WHERE menu_code = :code
                    """).bind("parent", menu.getId()).bind("code", otherMenuCode).then().block(DEADLINE);
            var tree = menus.listRecursive(new com.arte.app.pojo.rbac.MenuDto()).block(DEADLINE);
            var root = tree.stream().filter(item -> menuCode.equals(item.getMenuCode())).findFirst().orElseThrow();
            assertEquals(List.of(otherMenuCode), root.getChildren().stream().map(item -> item.getMenuCode()).toList());
            assertNull(root.getChildren().getFirst().getDescription());
            var filteredTree = new com.arte.app.pojo.rbac.MenuDto();
            filteredTree.setStatus(StatusEnum.DOING);
            var filteredRoot = menus.listRecursive(filteredTree).block(DEADLINE).stream()
                    .filter(item -> menuCode.equals(item.getMenuCode())).findFirst().orElseThrow();
            assertNull(filteredRoot.getChildren());
            var orphanFilter = new com.arte.app.pojo.rbac.MenuDto();
            orphanFilter.setDescription("fixture child");
            assertTrue(menus.listRecursive(orphanFilter).block(DEADLINE).isEmpty());


            var user = users.getDisplayByName(TARGET).block(DEADLINE);
            assertNotNull(user);
            assertEquals(TARGET, user.getUserName());
            assertEquals(List.of(activeRole), user.getRoles());
            assertEquals(List.of(menuCode), user.getMenus());
            assertEquals(List.of(menuCode + ":view"), user.getMenuOperations());
            assertNull(user.getPassword());
            assertNull(users.getDisplayByName(RUN + "-missing").block(DEADLINE));

            var list = new UserParam().setStatus(StatusEnum.DOING).setTarget(activeRole)
                    .setRelationType(com.arte.app.common.enums.RbacRelationEnum.USER_TO_ROLE);
            list.setCreateBy(RUN);
            list.setSize(1);
            var firstPage = users.selectUsers(list, true, java.util.Locale.CHINA).block(DEADLINE);
            assertEquals(2L, firstPage.getTotal());
            assertEquals(ACTOR, firstPage.getFirst().getUserName());
            assertNull(firstPage.getFirst().getAssigned());
            assertNull(firstPage.getFirst().getPassword());
            list.setCurrent(2);
            var secondPage = users.selectUsers(list, true, java.util.Locale.CHINA).block(DEADLINE);
            assertEquals(2L, secondPage.getTotal());
            assertEquals(2L, secondPage.getCurrent());
            assertEquals(TARGET, secondPage.getFirst().getUserName());
            assertEquals(Boolean.TRUE, secondPage.getFirst().getAssigned());
            list.setCurrent(3);
            assertTrue(users.selectUsers(list, true, java.util.Locale.CHINA).block(DEADLINE).isEmpty());
            var exact = new UserParam().setId(user.getId()).setUserName(TARGET).setMobile(user.getMobile()).setEmail(user.getEmail());
            exact.setCreateTimeFloor(user.getCreateTime());
            exact.setCreateTimeCeil(user.getCreateTime());
            var exactPage = users.selectUsers(exact, false, java.util.Locale.US).block(DEADLINE);
            assertEquals(1L, exactPage.getTotal());
            assertEquals(user.getId(), exactPage.getFirst().getId());
            assertNull(exactPage.getFirst().getAssigned());
            assertTrue(users.selectUsers(exact.setStatus(StatusEnum.CLOSED), false, java.util.Locale.US).block(DEADLINE).isEmpty());

        } finally {
            db.sql("DELETE FROM arte_rbac_menu_operation WHERE menu_code IN (:first, :second)")
                    .bind("first", menuCode).bind("second", otherMenuCode).then()
                    .then(db.sql("DELETE FROM arte_rbac_relation WHERE source IN (:code, :user)")
                            .bind("code", roleCode).bind("user", TARGET).then())
                    .then(db.sql("DELETE FROM arte_rbac_menu WHERE menu_code IN (:first, :second)")
                            .bind("first", menuCode).bind("second", otherMenuCode).then())
                    .then(db.sql("DELETE FROM arte_rbac_role WHERE role_code IN (:code, :active)")
                            .bind("code", roleCode).bind("active", activeRole).then())
                    .block(DEADLINE);
        }
    }

    @Test
    void accountInvalidationEventCommitsWithTheWriteAndDuplicateConflictsRollBack() {
        assertThrows(IllegalStateException.class, () -> transactions.required(() ->
                accounts.deactivate(authentication(actorCreatedAt, "admin"), TARGET)
                        .then(Mono.error(new IllegalStateException("abort")))).block(DEADLINE));
        assertEquals(List.of(), storedEvents().block(DEADLINE));
        assertTrue(accounts.deactivate(authentication(actorCreatedAt, "admin"), TARGET).block(DEADLINE));
        var events = storedEvents().block(DEADLINE);
        assertNotNull(events);
        assertEquals(1, events.size());
        var event = events.getFirst();
        assertEquals(CommandScope.GLOBAL_RBAC, event.scope());
        assertEquals(PublicEvent.CACHE_INVALIDATE, event.eventType());
        assertEquals(Map.of("cacheName", "userCache", "operation", "CLEAR", "cacheScope", "GLOBAL_RBAC"), event.attributes());
        var outbox = context.getBean(PublicOutboxStore.class);
        transactions.required(() -> outbox.append(event)).block(DEADLINE);
        assertEquals(List.of(event), storedEvents().block(DEADLINE));
        var conflict = new PublicEvent(event.id(), event.scope(), event.eventType(), event.schemaVersion(),
                event.version() + 1, event.occurredAt(), event.attributes());
        assertThrows(IllegalStateException.class, () -> transactions.required(() ->
                outbox.append(conflict).onErrorComplete()).block(DEADLINE));
        assertEquals(List.of(event), storedEvents().block(DEADLINE));
    }

    @Test
    void outboxDeliverySkipsLockedRowsAndRejectsARecoveredLeasesOldToken() {
        var store = new R2dbcPublicOutboxStore(db, transactions);
        assertThrows(IllegalStateException.class, () -> transactions.required(() ->
                store.claim(1, Duration.ofSeconds(30))).block(DEADLINE));
        assertEquals(0L, db.sql("SELECT COUNT(*) FROM arte_platform_outbox WHERE available_at <= CURRENT_TIMESTAMP")
                .mapValue(Long.class).one().block(DEADLINE), "Use an isolated database with no unrelated ready outbox rows");

        var a = deliveryEvent(RUN + "-a");
        var b = deliveryEvent(RUN + "-b");
        var outbox = context.getBean(PublicOutboxStore.class);
        transactions.required(() -> outbox.append(a).then(outbox.append(b))).block(DEADLINE);
        var held = Sinks.<Boolean>one();
        var release = Sinks.<Void>empty();
        var rowLock = transactions.required(() -> db.sql("SELECT id FROM arte_platform_outbox WHERE id = :id FOR UPDATE")
                .bind("id", a.id()).mapValue(String.class).one()
                .doOnNext(id -> held.tryEmitValue(true))
                .then(release.asMono())).toFuture();
        try {
            assertTrue(held.asMono().block(DEADLINE));
            var second = store.claim(1, Duration.ofSeconds(30)).block(DEADLINE).getFirst();
            assertEquals(b, second.event());
            assertEquals(second.leaseToken(), db.sql("SELECT lease_token FROM arte_platform_outbox WHERE id = :id")
                    .bind("id", b.id()).mapValue(String.class).one().block(DEADLINE));
            assertTrue(store.retry(second, Duration.ZERO).block(DEADLINE));
            var reclaimed = store.claim(1, Duration.ofSeconds(30)).block(DEADLINE).getFirst();
            assertEquals(b, reclaimed.event());
            assertNotEquals(reclaimed.leaseToken(), second.leaseToken());
            assertFalse(store.acknowledge(second).block(DEADLINE));
            assertFalse(store.retry(second, Duration.ZERO).block(DEADLINE));
            assertTrue(store.acknowledge(reclaimed).block(DEADLINE));
        } finally {
            release.tryEmitEmpty();
            Mono.fromFuture(rowLock).block(DEADLINE);
        }
        var first = store.claim(1, Duration.ofSeconds(30)).block(DEADLINE).getFirst();
        assertEquals(a, first.event());
        assertTrue(store.acknowledge(first).block(DEADLINE));
        assertTrue(store.claim(1, Duration.ofSeconds(30)).block(DEADLINE).isEmpty());
    }

    private static PublicEvent deliveryEvent(String id) {
        return new PublicEvent(id, new CommandScope(null, null), "test:delivery", 1, 0,
                Instant.parse("2026-11-19T00:00:00Z"), Map.of());
    }

    @Test
    void articleShareSessionUsesCurrentPolicyAndMembershipGenerationsAndCommitsOnlyTokenDigest() {
        var scope = new Scope(RUN + "-link-tenant", RUN + "-link-space");
        String delivery = RUN + "-link";
        String article = RUN + "-doc";
        String folder = RUN + "-folder";
        String collection = RUN + "-collection";
        String publication = RUN + "-publication";
        String attachment = RUN + "-public-asset";
        byte[] derivative = {1, 2, 3, 4};
        String secret = ArticleDeliveryService.randomSecret();
        Instant now = Instant.now().truncatedTo(ChronoUnit.MICROS);
        var sessions = new R2dbcArticleReadSessionExchange(db, transactions, Clock.fixed(now, java.time.ZoneOffset.UTC));
        Instant expires = now.plusSeconds(120);
        try {
            db.sql("""
                            INSERT INTO arte_platform_tenant
                                (id, name, type, state, created_by, version, auth_epoch, created_at, updated_at)
                            VALUES (:tenant, 'fixture', 1, 0, 'fixture', 0, 0, UTC_TIMESTAMP(6), UTC_TIMESTAMP(6))
                            """).bind("tenant", scope.tenantId()).then()
                    .then(scopeSql(scope, """
                            INSERT INTO arte_platform_workspace
                                (tenant_id, id, name, description, state, created_by, version, auth_epoch, created_at, updated_at)
                            VALUES (:tenant, :workspace, 'fixture', '', 0, 'fixture', 0, 0, UTC_TIMESTAMP(6), UTC_TIMESTAMP(6))
                            """).then())
                    .then(scopeSql(scope, """
                            INSERT INTO arte_article_delivery_policy (policy_kind, tenant_id, workspace_id, version, rules_json)
                            VALUES ('TENANT', :tenant, '', 1, :rules), ('WORKSPACE', :tenant, :workspace, 1, :rules)
                            """).bind("rules", new PlatformJson().write(
                            new Rule(1, true, false, new LinkRules(Duration.ofHours(2), false, false), Set.of()))).then())
                    .then(scopeSql(scope, """
                            INSERT INTO arte_article_document
                                (id, tenant_id, workspace_id, state, title, author_display, current_revision, version,
                                 created_by, updated_by, created_at, updated_at)
                            VALUES (:article, :tenant, :workspace, 'ACTIVE', 'fixture', 'Published writer', 1, 0,
                                    'fixture', 'fixture', UTC_TIMESTAMP(6), UTC_TIMESTAMP(6))
                            """).bind("article", article).then())
                    .then(scopeSql(scope, """
                            INSERT INTO arte_article_revision
                                (tenant_id, workspace_id, article_id, revision_no, document_schema, digest_version,
                                 converter_version, canonical_json, content_digest, metadata_snapshot, origin_kind, created_by, created_at)
                            VALUES (:tenant, :workspace, :article, 1, 'fixture', 'fixture', 'fixture',
                                    '{}', :digest, :metadata, 'CREATE', 'fixture', UTC_TIMESTAMP(6))
                            """).bind("article", article).bind("digest", "a".repeat(64)).bind("metadata",
                            ArticleJdbcStore.writeRevisionMetadata("Pinned revision", null)).then())
                    .then(scopeSql(scope, """
                            INSERT INTO arte_article_folder
                                (id, tenant_id, workspace_id, name, sort_rank, state, version, created_by, updated_by, created_at, updated_at)
                            VALUES (:folder, :tenant, :workspace, 'fixture', 1, 'ACTIVE', 0,
                                    'fixture', 'fixture', UTC_TIMESTAMP(6), UTC_TIMESTAMP(6))
                            """).bind("folder", folder).then())
                    .then(scopeSql(scope, """
                            INSERT INTO arte_article_location (tenant_id, workspace_id, article_id, folder_id, sort_rank, version, updated_at)
                            VALUES (:tenant, :workspace, :article, :folder, 1, 0, UTC_TIMESTAMP(6))
                            """).bind("article", article).bind("folder", folder).then())
                    .then(scopeSql(scope, """
                            INSERT INTO arte_article_folder_membership (tenant_id, workspace_id, article_id, generation)
                            VALUES (:tenant, :workspace, :article, 1)
                            """).bind("article", article).then())
                    .then(scopeSql(scope, """
                            INSERT INTO arte_article_delivery
                                (id, tenant_id, workspace_id, source_kind, source_id, kind, state, mode, mode_epoch, version,
                                 content_generation, credential_generation, secret_digest, expires_at, label, owner_id, updated_at)
                            VALUES (:id, :tenant, :workspace, 'article-folder', :folder, 'LINK', 'ACTIVE', 'FIXED', 0, 0,
                                    1, 2, :digest, :expires, '', 'fixture', UTC_TIMESTAMP(6))
                            """).bind("id", delivery).bind("folder", folder).bind("digest", ArticleDeliveryService.digest(secret))
                            .bind("expires", expires).then())
                    .then(scopeSql(scope, """
                            INSERT INTO arte_article_delivery_item
                                (tenant_id, workspace_id, delivery_id, content_generation, article_id, revision_no,
                                 position_no, relation_generation, revoked)
                            VALUES (:tenant, :workspace, :id, 1, :article, 1, 0, 1, FALSE)
                            """).bind("id", delivery).bind("article", article).then())
                    .then(scopeSql(scope, """
                            INSERT INTO arte_article_delivery (id, tenant_id, workspace_id, source_kind, source_id, kind, state, mode,
                                mode_epoch, version, content_generation, credential_generation, allow_copy, label, owner_id, updated_at)
                            VALUES (:id, :tenant, :workspace, 'article', :article, 'PUBLICATION', 'ACTIVE', 'FIXED',
                                    0, 0, 3, 0, TRUE, '', 'fixture', UTC_TIMESTAMP(6))
                            """).bind("id", publication).bind("article", article).then())
                    .then(scopeSql(scope, """
                            INSERT INTO arte_article_delivery_item (tenant_id, workspace_id, delivery_id, content_generation, article_id,
                                revision_no, position_no, relation_generation, revoked)
                            VALUES (:tenant, :workspace, :id, 3, :article, 1, 0, NULL, FALSE)
                            """).bind("id", publication).bind("article", article).then())
                    .then(db.sql("""
                            INSERT INTO arte_article_delivery_asset (delivery_id, content_generation, article_id, attachment_id, media_type, payload)
                            VALUES (:link, 1, :article, :asset, 'image/png', :bytes), (:publication, 3, :article, :asset, 'image/png', :bytes)
                            """).bind("link", delivery).bind("publication", publication).bind("article", article)
                            .bind("asset", attachment).bind("bytes", java.nio.ByteBuffer.wrap(derivative)).then()).block(DEADLINE);

            assertThrows(ArticleFailure.class, () -> sessions.exchange(delivery, ArticleDeliveryService.randomSecret()).block(DEADLINE));
            assertEquals(0L, countOrganizationRows("arte_article_link_session", "delivery_id", delivery));
            var session = sessions.exchange(delivery, secret).block(DEADLINE);
            assertNotNull(session);
            assertTrue(session.age().isPositive() && session.age().compareTo(Duration.ofSeconds(120)) <= 0);
            assertEquals(1L, countOrganizationRows("arte_article_link_session", "token_digest", ArticleDeliveryService.digest(session.value())));
            var jdbc = new JdbcTemplate(context.getBean(DataSource.class));
            assertEquals(2L, jdbc.queryForObject("SELECT credential_generation FROM arte_article_link_session WHERE delivery_id = ?",
                    Long.class, delivery));
            assertEquals(expires, jdbc.queryForObject("SELECT expires_at FROM arte_article_link_session WHERE delivery_id = ?",
                    (row, index) -> row.getTimestamp(1).toInstant(), delivery));
            assertThrows(ArticleFailure.class, () -> sessions.content(DeliveryKind.LINK, delivery, null).block(DEADLINE));
            var linked = sessions.content(DeliveryKind.LINK, delivery, session.value()).block(DEADLINE);
            var published = sessions.content(DeliveryKind.PUBLICATION, publication, null).block(DEADLINE);
            assertEquals(1L, linked.contentGeneration());
            assertEquals(3L, published.contentGeneration());
            assertTrue(published.allowCopy());
            assertEquals(linked.items(), published.items());
            assertEquals("Pinned revision", linked.items().getFirst().title());
            assertEquals("Published writer", linked.items().getFirst().author());
            assertEquals(List.of(attachment), linked.items().getFirst().attachments());
            assertArrayEquals(derivative, sessions.publicAttachment(DeliveryKind.LINK, delivery, session.value(), 1, article, attachment)
                    .block(DEADLINE).bytes());
            assertArrayEquals(derivative, sessions.publicAttachment(DeliveryKind.PUBLICATION, publication, null, 3, article, attachment)
                    .block(DEADLINE).bytes());
            assertEquals(com.arte.article.contract.ArticleErrorCode.VERSION_CONFLICT, assertThrows(ArticleFailure.class, () ->
                    sessions.publicAttachment(DeliveryKind.LINK, delivery, session.value(), 2, article, attachment).block(DEADLINE)).code());
            var changeCredential = db.sql("UPDATE arte_article_delivery SET credential_generation = :generation WHERE id = :id")
                    .bind("id", delivery);
            changeCredential.bind("generation", 3).then().block(DEADLINE);
            assertThrows(ArticleFailure.class, () -> sessions.content(DeliveryKind.LINK, delivery, session.value()).block(DEADLINE));
            changeCredential.bind("generation", 2).then().block(DEADLINE);

            scopeSql(scope, """
                    UPDATE arte_article_folder_membership SET generation = 2
                    WHERE tenant_id = :tenant AND workspace_id = :workspace AND article_id = :article
                    """).bind("article", article).then().block(DEADLINE);
            assertThrows(ArticleFailure.class, () -> sessions.exchange(delivery, secret).block(DEADLINE));
            assertThrows(ArticleFailure.class, () -> sessions.content(DeliveryKind.LINK, delivery, session.value()).block(DEADLINE));
            assertThrows(ArticleFailure.class, () ->
                    sessions.publicAttachment(DeliveryKind.LINK, delivery, session.value(), 1, article, attachment).block(DEADLINE));
            scopeSql(scope, """
                    INSERT INTO arte_article_collection (id, tenant_id, workspace_id, name, description, state,
                        version, membership_version, created_by, updated_at)
                    VALUES (:collection, :tenant, :workspace, 'fixture', '', 'ACTIVE', 0, 0, 'fixture', UTC_TIMESTAMP(6))
                    """).bind("collection", collection).then()
                    .then(scopeSql(scope, """
                            INSERT INTO arte_article_collection_item (tenant_id, workspace_id, collection_id, article_id,
                                relation_generation, active_slot, sort_rank, added_by, added_at)
                            VALUES (:tenant, :workspace, :collection, :article, 3, 1, 1, 'fixture', UTC_TIMESTAMP(6))
                            """).bind("collection", collection).bind("article", article).then())
                    .then(db.sql("UPDATE arte_article_delivery SET source_kind = 'collection', source_id = :source WHERE id = :id")
                            .bind("source", collection).bind("id", delivery).then())
                    .then(scopeSql(scope, """
                            UPDATE arte_article_delivery_item SET relation_generation = 3
                            WHERE tenant_id = :tenant AND workspace_id = :workspace AND delivery_id = :id
                            """).bind("id", delivery).then()).block(DEADLINE);
            assertNotNull(sessions.exchange(delivery, secret).block(DEADLINE));
            scopeSql(scope, """
                    UPDATE arte_article_collection_item SET active_slot = NULL
                    WHERE tenant_id = :tenant AND workspace_id = :workspace AND collection_id = :collection
                    """).bind("collection", collection).then().block(DEADLINE);
            assertThrows(ArticleFailure.class, () -> sessions.exchange(delivery, secret).block(DEADLINE));

            db.sql("UPDATE arte_article_delivery SET source_kind = 'article', source_id = :source WHERE id = :id")
                    .bind("source", article).bind("id", delivery).then().then(scopeSql(scope, """
                    UPDATE arte_article_delivery_item SET relation_generation = NULL
                    WHERE tenant_id = :tenant AND workspace_id = :workspace AND delivery_id = :id
                    """).bind("id", delivery).then()).block(DEADLINE);
            assertNotNull(sessions.exchange(delivery, secret).block(DEADLINE));
            scopeSql(scope, """
                    DELETE FROM arte_article_delivery_policy
                    WHERE tenant_id = :tenant AND workspace_id = :workspace AND policy_kind = 'WORKSPACE'
                    """).then().block(DEADLINE);
            assertThrows(ArticleFailure.class, () -> sessions.exchange(delivery, secret).block(DEADLINE));
            assertThrows(ArticleFailure.class, () -> sessions.content(DeliveryKind.PUBLICATION, publication, null).block(DEADLINE));
            scopeSql(scope, """
                    INSERT INTO arte_article_delivery_policy (policy_kind, tenant_id, workspace_id, version, rules_json)
                    VALUES ('WORKSPACE', :tenant, :workspace, 1, :rules)
                    """).bind("rules", new PlatformJson().write(
                    new Rule(1, false, false, new LinkRules(Duration.ofHours(2), false, false), Set.of()))).then()
                    .then(db.sql("UPDATE arte_article_document SET access_restriction_mode = 'DENY_LIST' WHERE id = :article")
                            .bind("article", article).then()).block(DEADLINE);
            assertThrows(ArticleFailure.class, () -> sessions.exchange(delivery, secret).block(DEADLINE));

            db.sql("UPDATE arte_article_document SET access_restriction_mode = 'UNRESTRICTED' WHERE id = :article")
                    .bind("article", article).then()
                    .then(db.sql("UPDATE arte_article_delivery SET state = 'REVOKED' WHERE id = :id")
                            .bind("id", delivery).then()).block(DEADLINE);
            assertThrows(ArticleFailure.class, () -> sessions.exchange(delivery, secret).block(DEADLINE));
            db.sql("UPDATE arte_article_delivery SET state = 'ACTIVE', expires_at = :expired WHERE id = :id")
                    .bind("id", delivery).bind("expired", expires.minusSeconds(180)).then().block(DEADLINE);
            assertThrows(ArticleFailure.class, () -> sessions.exchange(delivery, secret).block(DEADLINE));
            assertEquals(3L, countOrganizationRows("arte_article_link_session", "delivery_id", delivery));

            var cleanup = sessions.cleanSessions();
            Instant cutoff = now;
            var expiredSessions = db.sql("SELECT COUNT(*) FROM arte_article_link_session WHERE expires_at <= :cutoff")
                    .bind("cutoff", cutoff).mapValue(Long.class).one();
            assertEquals(0L, expiredSessions.block(DEADLINE), "Use an isolated database with no unrelated expired sessions");
            var tokens = IntStream.range(0, 201).mapToObj(index -> ArticleDeliveryService.digest(delivery + "-expired-" + index)).toList();
            db.sql("""
                            INSERT INTO arte_article_link_session (token_digest, delivery_id, credential_generation, expires_at)
                            SELECT tokens.digest, :id, 2, :expires
                            FROM JSON_TABLE(:tokens, '$[*]' COLUMNS (digest CHAR(64) PATH '$')) tokens
                            """).bind("tokens", new PlatformJson().write(tokens))
                    .bind("id", delivery).bind("expires", cutoff.minusSeconds(60)).then().block(DEADLINE);
            assertEquals(201L, expiredSessions.block(DEADLINE));
            assertThrows(IllegalStateException.class, () -> transactions.required(() -> cleanup
                    .then(Mono.error(new IllegalStateException("rollback cleanup")))).block(DEADLINE));
            assertEquals(201L, expiredSessions.block(DEADLINE));
            cleanup.block(DEADLINE);
            assertEquals(1L, expiredSessions.block(DEADLINE));
            cleanup.block(DEADLINE);
            assertEquals(0L, expiredSessions.block(DEADLINE));
            assertEquals(3L, countOrganizationRows("arte_article_link_session", "delivery_id", delivery));
        } finally {
            db.sql("DELETE FROM arte_article_link_session WHERE delivery_id = :id").bind("id", delivery).then()
                    .then(db.sql("DELETE FROM arte_article_delivery_asset WHERE delivery_id IN (:ids)")
                            .bind("ids", List.of(delivery, publication)).then())
                    .thenMany(Flux.fromIterable(List.of("arte_article_delivery_item", "arte_article_delivery", "arte_article_location",
                            "arte_article_folder_membership", "arte_article_collection_item", "arte_article_collection",
                            "arte_article_revision", "arte_article_document", "arte_article_folder",
                            "arte_article_delivery_policy", "arte_platform_workspace"))
                            .concatMap(table -> db.sql("DELETE FROM " + table + " WHERE tenant_id = :tenant")
                                    .bind("tenant", scope.tenantId()).then(), 1))
                    .then(db.sql("DELETE FROM arte_platform_tenant WHERE id = :tenant").bind("tenant", scope.tenantId()).then())
                    .block(DEADLINE);
        }
    }

    private static DatabaseClient.GenericExecuteSpec scopeSql(Scope scope, String sql) {
        return db.sql(sql).bind("tenant", scope.tenantId()).bind("workspace", scope.workspaceId());
    }

    @Test
    void articleDiscussionCommitsThreadReplyAndAuthorizedNoticesTogether() {
        var clock = Clock.systemUTC();
        var json = new PlatformJson();
        var provider = new RbacIdentityProvider(null, null, null, new PlatformIdentityProperties(true, 0L, List.of()), List::of, clock);
        var identities = new R2dbcRbacIdentityService(db, transactions, provider);
        var receipts = new R2dbcCommandReceiptStore(db, transactions, json);
        var codec = new ArticleDocumentCodec(ArticleContentLimits.defaults());
        var service = new R2dbcArticleRevisionCommands(db, transactions, identities, receipts, json, () -> UUID.randomUUID().toString(),
                context.getBean(PublicOutboxStore.class), codec, clock,
                true, true, true, false, false, false, true,
                new StaticListableBeanFactory().getBeanProvider(com.arte.article.spi.ArticlePrivateObjectStore.class));
        var queries = new R2dbcArticleWritingQueries(db, transactions, identities, receipts, service, json, false);
        var settings = new R2dbcArticleWritingSettingsCommands(db, transactions, identities, receipts, json,
                () -> UUID.randomUUID().toString(), clock, true, context.getBean(PublicOutboxStore.class), codec, service);
        var auth = authentication(actorCreatedAt, "user:list");
        var otherAuth = authenticationFor(TARGET);
        String subject = transactions.required(() -> identities.requireCurrentActor(auth)).block(DEADLINE).actor().principal().subjectId();
        String other = transactions.required(() -> identities.requireCurrentActor(otherAuth)).block(DEADLINE).actor().principal().subjectId();
        var scope = new Scope(RUN + "-discussion-tenant", RUN + "-discussion-workspace");
        var anchor = new com.arte.article.contract.ArticleCollaboration.Anchor(1, "p1", 1, 3, ContentDigests.sha256("🌱"));
        var create = new CommandMeta(RUN + "-discussion-create", RUN);
        try {
            seedRenameWorkspace(scope, subject, json)
                    .then(db.sql("""
                            INSERT INTO arte_platform_tenant_member (id, tenant_id, subject_id, role, state, generation, version)
                            VALUES (:id, :tenant, :subject, 2, 0, 0, 0)
                            """).bind("id", RUN + "-discussion-tm").bind("tenant", scope.tenantId()).bind("subject", other).then())
                    .then(scopeSql(scope, """
                            INSERT INTO arte_platform_workspace_member (id, tenant_id, workspace_id, subject_id, subject_digest,
                                workspace_created_at, role, state, generation, version)
                            VALUES (:id, :tenant, :workspace, :subject, :digest, '2025-01-01', 2, 0, 0, 0)
                            """).bind("id", RUN + "-discussion-wm").bind("subject", other).bind("digest", ContentDigests.sha256(other)).then())
                    .block(FIXTURE_DEADLINE);
            String article = service.create(auth, new ArticleContracts.Create(new CommandMeta(RUN + "-discussion-article", RUN), scope, null,
                    "批注", ResourceAclIntegrationTest.articleDocument("甲🌱乙"))).block(DEADLINE).value().articleId();
            var target = new ArticleWriting.Target(scope, article);
            var feedScope = new ArticleContracts.HomeQuery(List.of(scope), null, 1);
            var recent = com.arte.article.contract.ArticleOrganization.FeedView.RECENT;
            var favorites = com.arte.article.contract.ArticleOrganization.FeedView.FAVORITES;
            var shared = com.arte.article.contract.ArticleOrganization.FeedView.SHARED;
            var createdFeed = com.arte.article.contract.ArticleOrganization.FeedView.CREATED;
            assertEquals(List.of(article), queries.feed(auth, feedScope, createdFeed, null, null).block(DEADLINE)
                    .items().stream().map(ArticleWriting.Summary::articleId).toList());
            assertTrue(queries.feed(otherAuth, feedScope, shared, null, null).block(DEADLINE).items().isEmpty());
            var requestAccess = new com.arte.article.contract.ArticleGovernance.AccessApplication(scope, article);
            assertEquals("access application rollback", assertThrows(IllegalStateException.class, () -> transactions.required(() ->
                    settings.requestAccess(otherAuth, requestAccess).then(Mono.error(new IllegalStateException("access application rollback"))))
                    .block(DEADLINE)).getMessage());
            assertTrue(settings.inbox(auth, scope).block(DEADLINE).isEmpty());
            settings.requestAccess(otherAuth, new com.arte.article.contract.ArticleGovernance.AccessApplication(scope, "missing-article")).block(DEADLINE);
            assertTrue(settings.inbox(auth, scope).block(DEADLINE).isEmpty());
            settings.requestAccess(otherAuth, requestAccess).block(DEADLINE);
            settings.requestAccess(otherAuth, requestAccess).block(DEADLINE);
            var applications = settings.inbox(auth, scope).block(DEADLINE);
            assertEquals(1, applications.size());
            assertEquals("ACCESS_REQUEST", applications.getFirst().kind().name());
            assertEquals(other, applications.getFirst().referenceId());
            assertTrue(settings.inbox(otherAuth, scope).block(DEADLINE).isEmpty());
            db.sql("DELETE FROM arte_article_inbox WHERE id = :id").bind("id", applications.getFirst().id()).then().block(DEADLINE);
            var watermark = queries.notices(auth, target, null).block(DEADLINE);
            assertTrue(watermark.items().isEmpty());
            assertTrue(watermark.next() > 0);
            assertThrows(IllegalArgumentException.class, () -> queries.notices(auth, target, -1L).block(DEADLINE));
            var ref = new ResourceRef(scope.tenantId(), com.arte.core.constant.platform.PlatformResourceTypes.ARTICLE, article);
            var grantTarget = new GrantTarget.Subject(other, new CommandScope(scope.tenantId(), scope.workspaceId()), 0);
            String key = PlatformJson.resourceKey(ref);
            Flux.just(PlatformActions.ARTICLE_READ, PlatformActions.ARTICLE_COMMENT).concatMap(action -> {
                var grant = new ResourceGrant(UUID.randomUUID().toString(), ref, grantTarget, action, GrantStateEnum.ACTIVE, null,
                        GrantSourceEnum.MANAGEMENT, RUN, subject, clock.instant(), 0);
                return db.sql("INSERT INTO arte_platform_resource_grant (id, resource_key, source_identity_digest, payload, version) VALUES (:id, :key, :source, :payload, 0)")
                        .bind("id", grant.id()).bind("key", key).bind("source", PlatformJson.resourceGrantSourceKey(grant))
                        .bind("payload", json.write(grant)).then();
            }).then().block(DEADLINE);
            assertEquals(article, queries.feed(otherAuth, feedScope, shared, null, null).block(DEADLINE).items().getFirst().articleId());
            assertEquals(new com.arte.article.contract.ArticleOrganization.Restriction(article,
                    com.arte.article.contract.ArticleOrganization.RestrictionMode.UNRESTRICTED, List.of(), 1, 0),
                    queries.restriction(auth, target).block(DEADLINE));
            assertEquals(PlatformErrorCodeEnum.ACCESS_DENIED, assertThrows(PlatformException.class,
                    () -> queries.restriction(otherAuth, target).block(DEADLINE)).getCode());
            var sharingTarget = new com.arte.article.contract.ArticleOrganization.Container(scope, ref);
            assertEquals(0L, queries.shareAccess(auth, sharingTarget).block(DEADLINE).aclVersion());
            var grantPage = queries.shareGrants(auth, sharingTarget, new PageQuery(1, 2), false).block(DEADLINE);
            assertEquals(2, grantPage.records().size());
            assertTrue(grantPage.total() > grantPage.records().size());
            assertEquals(PlatformErrorCodeEnum.ACCESS_DENIED, assertThrows(PlatformException.class, () ->
                    queries.shareGrants(otherAuth, sharingTarget, new PageQuery(1, 2), false).block(DEADLINE)).getCode());
            assertEquals(PlatformErrorCodeEnum.NOT_FOUND, assertThrows(PlatformException.class, () ->
                    queries.ownShareGrants(auth, sharingTarget).block(DEADLINE)).getCode());
            var own = queries.ownShareGrants(otherAuth, sharingTarget).block(DEADLINE);
            assertEquals(Set.of(PlatformActions.ARTICLE_READ, PlatformActions.ARTICLE_COMMENT), own.grants().stream()
                    .map(com.arte.core.pojo.access.ResourceAccessViews.GrantView::action).collect(java.util.stream.Collectors.toSet()));
            assertEquals(0L, own.aclVersion());
            assertTrue(queries.shareGrants(auth, sharingTarget, new PageQuery(1, 10), true).block(DEADLINE).records().isEmpty());
            var issued = new ResourceGrant(UUID.randomUUID().toString(), ref, grantTarget, PlatformActions.ARTICLE_READ,
                    GrantStateEnum.ACTIVE, null, GrantSourceEnum.SHARE, RUN + "-read-issue", subject, clock.instant(), 0);
            db.sql("""
                    INSERT INTO arte_platform_resource_grant (id, resource_key, source_identity_digest, payload, version)
                    VALUES (:id, :key, :source, :payload, 0)
                    """).bind("id", issued.id()).bind("key", key).bind("source", PlatformJson.resourceGrantSourceKey(issued))
                    .bind("payload", json.write(issued)).then().block(DEADLINE);
            assertEquals(List.of(issued.id()), queries.shareGrants(auth, sharingTarget, new PageQuery(1, 10), true).block(DEADLINE).records().stream()
                    .map(com.arte.core.pojo.access.ResourceAccessViews.GrantView::id).toList());
            var directGrantMeta = new CommandMeta(RUN + "-direct-share", RUN);
            var recipient = new com.arte.core.pojo.access.GrantRecipient.Subject(other);
            var directGrant = new com.arte.core.pojo.access.ResourceAccessCommands.GrantResource(directGrantMeta, scope, ref, 0,
                    recipient, Set.of(PlatformActions.ARTICLE_EXPORT), null);
            assertEquals(PlatformErrorCodeEnum.ACCESS_DENIED, assertThrows(PlatformException.class, () ->
                    service.grantShare(otherAuth, directGrant).block(DEADLINE)).getCode());
            assertEquals(PlatformErrorCodeEnum.INVALID_ARGUMENT, assertThrows(PlatformException.class, () ->
                    service.grantShare(auth, new com.arte.core.pojo.access.ResourceAccessCommands.GrantResource(directGrantMeta, scope, ref, 0,
                            recipient, Set.of(PlatformActions.ARTICLE_EXPORT), Instant.EPOCH)).block(DEADLINE)).getCode());
            assertEquals("grant rollback", assertThrows(IllegalStateException.class, () -> transactions.required(() ->
                    service.grantShare(auth, directGrant).then(Mono.error(new IllegalStateException("grant rollback"))))
                    .block(DEADLINE)).getMessage());
            assertEquals(0L, queries.shareAccess(auth, sharingTarget).block(DEADLINE).aclVersion());
            var granted = service.grantShare(auth, directGrant).block(DEADLINE);
            assertEquals(1L, granted.value().aclVersion());
            assertEquals(GrantSourceEnum.MANAGEMENT, granted.value().grants().getFirst().source());
            assertEquals(CommandDeliveryEnum.REPLAYED, service.grantShare(auth, directGrant).block(DEADLINE).delivery());
            assertEquals(1L, countOrganizationRows("arte_platform_audit", "operation_id", granted.operationId()));
            var afterGrant = queries.ownShareGrants(otherAuth, sharingTarget).block(DEADLINE);
            assertTrue(afterGrant.grants().stream().anyMatch(grant -> grant.id().equals(granted.value().grants().getFirst().id())));
            assertEquals(PlatformErrorCodeEnum.VERSION_CONFLICT, assertThrows(PlatformException.class, () -> service.grantShare(auth,
                    new com.arte.core.pojo.access.ResourceAccessCommands.GrantResource(new CommandMeta(RUN + "-stale-share", RUN), scope, ref, 0,
                            recipient, Set.of(PlatformActions.ARTICLE_EXPORT), null)).block(DEADLINE)).getCode());
            String directGrantId = granted.value().grants().getFirst().id();
            var revoke = new com.arte.core.pojo.access.ResourceAccessCommands.RevokeGrant(new CommandMeta(RUN + "-revoke-share", RUN),
                    scope, ref, directGrantId, 1, 0);
            assertEquals(PlatformErrorCodeEnum.ACCESS_DENIED, assertThrows(PlatformException.class, () ->
                    service.revokeShare(otherAuth, revoke, false).block(DEADLINE)).getCode());
            assertEquals("revoke rollback", assertThrows(IllegalStateException.class, () -> transactions.required(() ->
                    service.revokeShare(auth, revoke, false).then(Mono.error(new IllegalStateException("revoke rollback"))))
                    .block(DEADLINE)).getMessage());
            assertEquals(1L, queries.shareAccess(auth, sharingTarget).block(DEADLINE).aclVersion());
            var revoked = service.revokeShare(auth, revoke, false).block(DEADLINE);
            assertEquals(2L, revoked.resultVersion());
            assertEquals(CommandDeliveryEnum.REPLAYED, service.revokeShare(auth, revoke, false).block(DEADLINE).delivery());
            assertTrue(queries.ownShareGrants(otherAuth, sharingTarget).block(DEADLINE).grants().stream().noneMatch(grant -> directGrantId.equals(grant.id())));
            String creatorGrant = queries.shareGrants(auth, sharingTarget, new PageQuery(1, 100), false).block(DEADLINE).records().stream()
                    .filter(grant -> grant.source() == GrantSourceEnum.CREATION).findFirst().orElseThrow().id();
            assertEquals(PlatformErrorCodeEnum.NOT_FOUND, assertThrows(PlatformException.class, () ->
                    service.revokeShare(auth, new com.arte.core.pojo.access.ResourceAccessCommands.RevokeGrant(
                            new CommandMeta(RUN + "-try-leave-creator", RUN), scope, ref, creatorGrant, 2, 0), true).block(DEADLINE)).getCode());
            var leave = new com.arte.core.pojo.access.ResourceAccessCommands.RevokeGrant(new CommandMeta(RUN + "-leave-share", RUN),
                    scope, ref, issued.id(), 2, 0);
            assertEquals(3L, service.revokeShare(otherAuth, leave, true).block(DEADLINE).resultVersion());
            assertEquals(CommandDeliveryEnum.REPLAYED, service.revokeShare(otherAuth, leave, true).block(DEADLINE).delivery());
            assertEquals(GrantStateEnum.REVOKED,
                    queries.shareGrants(auth, sharingTarget, new PageQuery(1, 10), true).block(DEADLINE).records().getFirst().state());
            assertEquals(Set.of(PlatformActions.ARTICLE_READ, PlatformActions.ARTICLE_COMMENT),
                    queries.ownShareGrants(otherAuth, sharingTarget).block(DEADLINE).grants().stream()
                            .map(com.arte.core.pojo.access.ResourceAccessViews.GrantView::action).collect(java.util.stream.Collectors.toSet()));
            var visibilityGrant = new com.arte.core.pojo.access.VisibilityGrant(
                    new com.arte.core.pojo.access.GrantRecipient.Space(scope), Set.of(PlatformActions.ARTICLE_READ), null);
            var visibility = new com.arte.core.pojo.access.ResourceAccessCommands.ChangeVisibility(
                    new CommandMeta(RUN + "-make-shared", RUN), scope, ref, 3, ResourceVisibilityEnum.SPACE_SHARED, List.of(visibilityGrant));
            assertEquals(PlatformErrorCodeEnum.ACCESS_DENIED, assertThrows(PlatformException.class, () ->
                    service.changeShareVisibility(otherAuth, visibility).block(DEADLINE)).getCode());
            assertEquals(PlatformErrorCodeEnum.INVALID_ARGUMENT, assertThrows(PlatformException.class, () ->
                    service.changeShareVisibility(auth, new com.arte.core.pojo.access.ResourceAccessCommands.ChangeVisibility(
                            visibility.meta(), scope, ref, 3, ResourceVisibilityEnum.SPACE_SHARED,
                            List.of(visibilityGrant, visibilityGrant))).block(DEADLINE)).getCode());
            assertEquals("visibility rollback", assertThrows(IllegalStateException.class, () -> transactions.required(() ->
                    service.changeShareVisibility(auth, visibility).then(Mono.error(new IllegalStateException("visibility rollback"))))
                    .block(DEADLINE)).getMessage());
            assertEquals(3L, queries.shareAccess(auth, sharingTarget).block(DEADLINE).aclVersion());
            var modeChanged = service.changeShareVisibility(auth, visibility).block(DEADLINE);
            assertEquals(ResourceVisibilityEnum.SPACE_SHARED, modeChanged.value().visibility());
            assertEquals(4L, modeChanged.resultVersion());
            assertEquals(CommandDeliveryEnum.REPLAYED, service.changeShareVisibility(auth, visibility).block(DEADLINE).delivery());
            String visibilityGrantId = queries.shareGrants(auth, sharingTarget, new PageQuery(1, 100), false).block(DEADLINE).records().stream()
                    .filter(grant -> grant.source() == GrantSourceEnum.SHARE && grant.state() == GrantStateEnum.ACTIVE).findFirst().orElseThrow().id();
            var explicit = new com.arte.core.pojo.access.ResourceAccessCommands.ChangeVisibility(
                    new CommandMeta(RUN + "-make-explicit", RUN), scope, ref, 4, ResourceVisibilityEnum.EXPLICIT, List.of());
            assertEquals(5L, service.changeShareVisibility(auth, explicit).block(DEADLINE).resultVersion());
            assertEquals(ResourceVisibilityEnum.EXPLICIT, queries.shareAccess(auth, sharingTarget).block(DEADLINE).visibility());
            assertTrue(queries.shareGrants(auth, sharingTarget, new PageQuery(1, 100), false).block(DEADLINE).records().stream()
                    .anyMatch(grant -> grant.id().equals(visibilityGrantId) && grant.state() == GrantStateEnum.REVOKED));
            assertEquals(Set.of(PlatformActions.ARTICLE_READ, PlatformActions.ARTICLE_COMMENT),
                    queries.ownShareGrants(otherAuth, sharingTarget).block(DEADLINE).grants().stream()
                            .map(com.arte.core.pojo.access.ResourceAccessViews.GrantView::action).collect(java.util.stream.Collectors.toSet()));
            settings.requestAccess(otherAuth, requestAccess).block(DEADLINE);
            assertTrue(settings.inbox(auth, scope).block(DEADLINE).isEmpty());
            service.updatePersonal(otherAuth, new CommandMeta(RUN + "-feed-favorite", RUN), target, true).block(DEADLINE);
            service.updatePersonal(otherAuth, new CommandMeta(RUN + "-feed-recent", RUN), target, null).block(DEADLINE);
            assertEquals(article, queries.feed(otherAuth, feedScope, recent, null, null).block(DEADLINE).items().getFirst().articleId());
            assertEquals(article, queries.feed(otherAuth, feedScope, favorites, null, null).block(DEADLINE).items().getFirst().articleId());
            assertTrue(queries.feed(auth, feedScope, favorites, null, null).block(DEADLINE).items().isEmpty());
            var initialStatus = queries.projectionStatus(auth, scope, false).block(DEADLINE);
            assertEquals("initial", initialStatus.rebuild().activeGeneration());
            assertEquals("READY", initialStatus.rebuild().state());
            assertEquals(1L, initialStatus.pending());
            assertNotNull(initialStatus.oldestPendingAt());
            assertFalse(initialStatus.indexAvailable());
            assertEquals(com.arte.article.contract.ArticleErrorCode.ACCESS_DENIED, assertThrows(com.arte.article.contract.ArticleFailure.class,
                    () -> queries.projectionStatus(otherAuth, scope, false).block(DEADLINE)).code());
            scopeSql(scope, """
                    UPDATE arte_article_search_work SET state = 'FAILED', applied_version = 1, error_code = 'fixture'
                    WHERE tenant_id = :tenant AND workspace_id = :workspace AND resource_id = :article
                    """).bind("article", article).then().block(DEADLINE);
            var failedProjection = queries.projectionStatus(auth, scope, true).block(DEADLINE);
            assertEquals(0L, failedProjection.pending());
            assertEquals(1L, failedProjection.failed());
            assertEquals(1L, failedProjection.indexed());
            assertNull(failedProjection.oldestPendingAt());
            assertTrue(failedProjection.indexAvailable());
            var startProjection = new CommandMeta(RUN + "-article-project-start", RUN);
            assertEquals(com.arte.article.contract.ArticleErrorCode.INDEX_NOT_READY, assertThrows(com.arte.article.contract.ArticleFailure.class,
                    () -> service.manageProjection(auth, startProjection, scope, "start", 0, false).block(DEADLINE)).code());
            assertEquals(PlatformErrorCodeEnum.ACCESS_DENIED, assertThrows(PlatformException.class,
                    () -> service.manageProjection(otherAuth, startProjection, scope, "start", 0, true).block(DEADLINE)).getCode());
            assertEquals("projection rollback", assertThrows(IllegalStateException.class, () -> transactions.required(() ->
                    service.manageProjection(auth, startProjection, scope, "start", 0, true)
                            .then(Mono.error(new IllegalStateException("projection rollback")))).block(DEADLINE)).getMessage());
            assertEquals(failedProjection, queries.projectionStatus(auth, scope, true).block(DEADLINE));
            var started = service.manageProjection(auth, startProjection, scope, "start", 0, true).block(DEADLINE);
            assertEquals("BUILDING", started.value().state());
            assertNotNull(started.value().buildGeneration());
            assertEquals(1L, started.resultVersion());
            assertEquals(CommandDeliveryEnum.REPLAYED, service.manageProjection(auth, startProjection, scope, "start", 0, true).block(DEADLINE).delivery());
            assertEquals(1L, countOrganizationRows("arte_platform_audit", "operation_id", started.operationId()));
            assertEquals(1L, queries.projectionStatus(auth, scope, true).block(DEADLINE).pending());

            var pauseProjection = new CommandMeta(RUN + "-article-project-pause", RUN);
            assertEquals(com.arte.article.contract.ArticleErrorCode.VERSION_CONFLICT, assertThrows(com.arte.article.contract.ArticleFailure.class,
                    () -> service.manageProjection(auth, pauseProjection, scope, "pause", 0, true).block(DEADLINE)).code());
            assertEquals("PAUSED", service.manageProjection(auth, pauseProjection, scope, "pause", 1, true).block(DEADLINE).value().state());
            var resumed = service.manageProjection(auth, new CommandMeta(RUN + "-article-project-resume", RUN), scope, "resume", 2, true).block(DEADLINE);
            assertEquals("BUILDING", resumed.value().state());
            assertEquals(started.value().buildGeneration(), resumed.value().buildGeneration());
            assertEquals(3L, resumed.resultVersion());
            var cancelled = service.manageProjection(auth, new CommandMeta(RUN + "-article-project-cancel", RUN), scope, "cancel", 3, true).block(DEADLINE);
            assertEquals("CANCELLED", cancelled.value().state());
            assertNull(cancelled.value().buildGeneration());
            assertEquals(cancelled.value(), queries.projectionStatus(auth, scope, true).block(DEADLINE).rebuild());
            String mention = "@{" + other + "} @{" + other + "} @{" + subject + "} @{unknown-subject}";
            assertEquals("discussion rollback", assertThrows(IllegalStateException.class, () -> transactions.required(() ->
                    service.createThread(auth, create, target, anchor, mention)
                            .then(Mono.error(new IllegalStateException("discussion rollback")))).block(DEADLINE)).getMessage());
            assertEquals(0L, countOrganizationRows("arte_article_comment_thread", "article_id", article));
            assertEquals(0L, countOrganizationRows("arte_article_comment", "article_id", article));
            assertEquals(0L, countOrganizationRows("arte_article_inbox", "article_id", article));
            var created = Mono.zip(service.createThread(auth, create, target, anchor, mention),
                    service.createThread(auth, create, target, anchor, mention)).block(DEADLINE);
            assertEquals(created.getT1().operationId(), created.getT2().operationId());
            assertEquals(Set.of(CommandDeliveryEnum.APPLIED, CommandDeliveryEnum.REPLAYED), Set.of(created.getT1().delivery(), created.getT2().delivery()));
            String thread = created.getT1().value().id();
            assertEquals(1L, countOrganizationRows("arte_article_comment", "article_id", article));
            var newEvents = queries.notices(auth, target, watermark.next()).block(DEADLINE);
            assertEquals(List.of("COMMENT"), newEvents.items().stream().map(event -> event.kind()).toList());
            assertTrue(newEvents.next() > watermark.next());
            assertEquals(new com.arte.article.contract.ArticleSearch.Notices(List.of(), newEvents.next()),
                    queries.notices(auth, target, newEvents.next()).block(DEADLINE));
            assertEquals(1L, db.sql("""
                    SELECT COUNT(*) FROM arte_article_inbox WHERE article_id = :article AND recipient = :recipient AND kind = 'MENTION'
                    """).bind("article", article).bind("recipient", other).mapValue(Long.class).one().block(DEADLINE));
            String noticeId = db.sql("""
                    SELECT id FROM arte_article_inbox WHERE article_id = :article AND recipient = :recipient AND kind = 'MENTION'
                    """).bind("article", article).bind("recipient", other).mapValue(String.class).one().block(DEADLINE);
            var markRead = new com.arte.article.contract.ArticleGovernance.MarkRead(scope, noticeId);
            assertEquals(List.of(noticeId), settings.inbox(otherAuth, scope).block(DEADLINE).stream()
                    .map(com.arte.article.contract.ArticleGovernance.NoticeView::id).toList());
            assertTrue(settings.inbox(auth, scope).block(DEADLINE).isEmpty());
            var readTime = db.sql("SELECT read_at FROM arte_article_inbox WHERE id = :id AND read_at IS NOT NULL")
                    .bind("id", noticeId).mapValue(Instant.class).one();
            assertThrows(IllegalArgumentException.class, () -> settings.markNoticeRead(otherAuth,
                    new com.arte.article.contract.ArticleGovernance.MarkRead(scope, "invalid")).block(DEADLINE));
            settings.markNoticeRead(auth, markRead).block(DEADLINE);
            assertNull(readTime.block(DEADLINE));
            assertEquals("read rollback", assertThrows(IllegalStateException.class, () -> transactions.required(() ->
                    settings.markNoticeRead(otherAuth, markRead).then(Mono.error(new IllegalStateException("read rollback"))))
                    .block(DEADLINE)).getMessage());
            assertNull(readTime.block(DEADLINE));
            settings.markNoticeRead(otherAuth, markRead).block(DEADLINE);
            var firstReadAt = readTime.block(DEADLINE);
            assertNotNull(firstReadAt);
            settings.markNoticeRead(otherAuth, markRead).block(DEADLINE);
            assertEquals(firstReadAt, readTime.block(DEADLINE));
            assertEquals(firstReadAt, settings.inbox(otherAuth, scope).block(DEADLINE).getFirst().readAt());
            String review = RUN + "-inbox-review";
            String reviewNotice = ContentDigests.sha256(review);
            scopeSql(scope, """
                    INSERT INTO arte_article_review (id, tenant_id, workspace_id, article_id, revision_no,
                        requester, reviewer, instruction, state, version, updated_at)
                    VALUES (:review, :tenant, :workspace, :article, 1, :subject, :subject, '', 'REQUESTED', 1, UTC_TIMESTAMP(6))
                    """).bind("review", review).bind("article", article).bind("subject", subject).then().then(scopeSql(scope, """
                    INSERT INTO arte_article_inbox (id, tenant_id, workspace_id, article_id, recipient, kind, reference_id, created_at)
                    VALUES (:id, :tenant, :workspace, :article, :recipient, 'REVIEW_REQUEST', :review, UTC_TIMESTAMP(6))
                    """).bind("id", reviewNotice).bind("article", article).bind("recipient", other).bind("review", review).then()).block(DEADLINE);
            db.sql("""
                    INSERT INTO arte_article_review_note (id, review_id, author, body, created_at)
                    VALUES (:id, :review, :subject, '审阅意见', UTC_TIMESTAMP(6))
                    """).bind("id", RUN + "-review-note").bind("review", review).bind("subject", subject).then().block(DEADLINE);
            assertEquals(Set.of(subject, other), Set.copyOf(settings.reviewers(auth, target, 1).block(DEADLINE)));
            assertTrue(settings.reviewers(auth, target, 2).block(DEADLINE).isEmpty());
            var ownerReview = settings.reviews(auth, target).block(DEADLINE).getFirst();
            assertTrue(ownerReview.currentRevision());
            assertTrue(ownerReview.reviewerAvailable());
            assertEquals("审阅意见", ownerReview.notes().getFirst().body());
            assertTrue(settings.reviews(otherAuth, target).block(DEADLINE).isEmpty());
            assertEquals(List.of(noticeId), settings.inbox(otherAuth, scope).block(DEADLINE).stream()
                    .map(com.arte.article.contract.ArticleGovernance.NoticeView::id).toList());
            scopeSql(scope, """
                    UPDATE arte_article_review SET reviewer = :reviewer WHERE tenant_id = :tenant AND workspace_id = :workspace AND id = :review
                    """).bind("review", review).bind("reviewer", other).then().block(DEADLINE);
            assertEquals(Set.of(noticeId, reviewNotice), settings.inbox(otherAuth, scope).block(DEADLINE).stream()
                    .map(com.arte.article.contract.ArticleGovernance.NoticeView::id).collect(java.util.stream.Collectors.toSet()));
            assertEquals(other, settings.reviews(otherAuth, target).block(DEADLINE).getFirst().review().reviewer());
            db.sql("DELETE FROM arte_article_inbox WHERE id = :id").bind("id", reviewNotice).then().block(DEADLINE);

            var reply = new CommandMeta(RUN + "-discussion-reply", RUN);
            var posted = service.replyToThread(otherAuth, reply, target, thread, 0, "回复").block(DEADLINE);
            assertEquals(0L, posted.resultVersion());
            assertEquals(1L, queries.threads(auth, target, new PageQuery(1, 10), thread).block(DEADLINE).getFirst().thread().version());
            assertEquals(CommandDeliveryEnum.REPLAYED, service.replyToThread(otherAuth, reply, target, thread, 0, "回复").block(DEADLINE).delivery());
            assertEquals(1L, db.sql("""
                    SELECT COUNT(*) FROM arte_article_inbox WHERE article_id = :article AND recipient = :recipient AND kind = 'COMMENT_REPLY'
                    """).bind("article", article).bind("recipient", subject).mapValue(Long.class).one().block(DEADLINE));

            var muted = new com.arte.article.contract.ArticleGovernance.Profile(false, "", "", "", "", "", true);
            scopeSql(scope, """
                    INSERT INTO arte_article_writing_profile (id, tenant_id, workspace_id, version, profile_json)
                    VALUES (:id, :tenant, :workspace, 1, :profile)
                    """).bind("id", com.arte.article.infrastructure.ArticleGovernanceStore.profileId(scope, other))
                    .bind("profile", json.write(muted)).then().block(DEADLINE);
            service.replyToThread(auth, new CommandMeta(RUN + "-discussion-muted", RUN), target, thread, 1, mention).block(DEADLINE);
            assertEquals(2L, countOrganizationRows("arte_article_inbox", "article_id", article));
            assertTrue(settings.inbox(otherAuth, scope).block(DEADLINE).isEmpty());
            var tail = queries.notices(auth, target, null).block(DEADLINE);
            Flux.range(0, 51).concatMap(index -> scopeSql(scope, """
                    INSERT INTO arte_article_notice (tenant_id, workspace_id, article_id, kind, created_at)
                    VALUES (:tenant, :workspace, :article, 'COMMENT', UTC_TIMESTAMP(6))
                    """).bind("article", article).then(), 1).then().block(DEADLINE);
            var eventPage = queries.notices(auth, target, tail.next()).block(DEADLINE);
            assertEquals(50, eventPage.items().size());
            assertEquals(eventPage.items().getLast().sequence(), eventPage.next());
            assertEquals(1, queries.notices(auth, target, eventPage.next()).block(DEADLINE).items().size());
            String source = service.create(auth, new ArticleContracts.Create(new CommandMeta(RUN + "-reminder-source", RUN), scope, null,
                    "引用来源", ResourceAclIntegrationTest.articleDocument("来源正文"))).block(DEADLINE).value().articleId();
            var fixedTemplate = new ArticleGovernance.Fixed(new ArticleWriting.Target(scope, source), 1, null);
            var createTemplate = new ArticleGovernance.CreateTemplate(fixedTemplate, "  固定模板  ");
            var templateMeta = new CommandMeta(RUN + "-register-template", RUN);
            assertThrows(IllegalArgumentException.class, () -> settings.registerTemplate(auth, templateMeta,
                    new ArticleGovernance.CreateTemplate(new ArticleGovernance.Fixed(fixedTemplate.target(), 1, "p1"), "锚点模板")).block(DEADLINE));
            var sourceRestriction = scopeSql(scope, """
                    UPDATE arte_article_document SET access_restriction_mode = :mode WHERE tenant_id = :tenant AND workspace_id = :workspace AND id = :source
                    """).bind("source", source);
            sourceRestriction.bind("mode", "DENY_LIST").then().block(DEADLINE);
            scopeSql(scope, """
                    INSERT INTO arte_article_access_restriction_subject (tenant_id, workspace_id, article_id, subject_id)
                    VALUES (:tenant, :workspace, :article, :subject)
                    """).bind("article", source).bind("subject", other).then().block(DEADLINE);
            var restrictionPreview = queries.restriction(auth, fixedTemplate.target()).block(DEADLINE);
            assertEquals(com.arte.article.contract.ArticleOrganization.RestrictionMode.DENY_LIST, restrictionPreview.mode());
            assertEquals(List.of(other), restrictionPreview.subjects());
            assertEquals(com.arte.article.contract.ArticleErrorCode.PROPAGATION_DENIED, assertThrows(ArticleFailure.class, () ->
                    settings.registerTemplate(auth, templateMeta, createTemplate).block(DEADLINE)).code());
            sourceRestriction.bind("mode", "UNRESTRICTED").then().block(DEADLINE);
            scopeSql(scope, """
                    DELETE FROM arte_article_access_restriction_subject
                    WHERE tenant_id = :tenant AND workspace_id = :workspace AND article_id = :source
                    """).bind("source", source).then().block(DEADLINE);
            assertEquals("template rollback", assertThrows(IllegalStateException.class, () -> transactions.required(() ->
                    settings.registerTemplate(auth, templateMeta, createTemplate).then(Mono.error(new IllegalStateException("template rollback"))))
                    .block(DEADLINE)).getMessage());
            assertTrue(settings.templates(auth, scope).block(DEADLINE).isEmpty());
            var registeredTemplate = settings.registerTemplate(auth, templateMeta, createTemplate).block(DEADLINE);
            String templateId = registeredTemplate.value().id();
            assertEquals(CommandDeliveryEnum.REPLAYED, settings.registerTemplate(auth, templateMeta, createTemplate).block(DEADLINE).delivery());
            assertEquals(1L, countOrganizationRows("arte_platform_audit", "operation_id", registeredTemplate.operationId()));
            var disabledCandidate = settings.registerTemplate(auth, new CommandMeta(RUN + "-template-to-disable", RUN),
                    new ArticleGovernance.CreateTemplate(fixedTemplate, "停用模板")).block(DEADLINE);
            String disabledId = disabledCandidate.value().id();
            var disableMeta = new CommandMeta(RUN + "-disable-template", RUN);
            assertEquals(com.arte.article.contract.ArticleErrorCode.VERSION_CONFLICT, assertThrows(ArticleFailure.class, () ->
                    settings.disableTemplate(auth, disableMeta, new ArticleGovernance.DisableTemplate(scope, disabledId, 0)).block(DEADLINE)).code());
            var disableTemplate = new ArticleGovernance.DisableTemplate(scope, disabledId, 1);
            assertEquals(2L, settings.disableTemplate(auth, disableMeta, disableTemplate).block(DEADLINE).resultVersion());
            assertEquals(CommandDeliveryEnum.REPLAYED, settings.disableTemplate(auth, disableMeta, disableTemplate).block(DEADLINE).delivery());
            assertEquals(List.of(new ArticleGovernance.Template(templateId, fixedTemplate, "固定模板", true, 1)),
                    settings.templates(auth, scope).block(DEADLINE));
            assertTrue(settings.templates(otherAuth, scope).block(DEADLINE).isEmpty());
            assertNull(settings.maintenance(auth, target).block(DEADLINE));
            var planMeta = new CommandMeta(RUN + "-maintenance", RUN);
            var plan = new ArticleGovernance.ChangeMaintenance(target, 0, subject, " 解释 ", Instant.parse("2025-06-01T00:00:00Z"), 1L);
            assertEquals(com.arte.article.contract.ArticleErrorCode.VERSION_CONFLICT, assertThrows(ArticleFailure.class, () -> settings.maintain(auth,
                    planMeta, new ArticleGovernance.ChangeMaintenance(target, 0, subject, "", null, 2L)).block(DEADLINE)).code());
            assertEquals(PlatformErrorCodeEnum.ACCESS_DENIED, assertThrows(PlatformException.class, () ->
                    settings.maintain(otherAuth, planMeta, plan).block(DEADLINE)).getCode());
            assertEquals("maintenance rollback", assertThrows(IllegalStateException.class, () -> transactions.required(() ->
                    settings.maintain(auth, planMeta, plan).then(Mono.error(new IllegalStateException("maintenance rollback"))))
                    .block(DEADLINE)).getMessage());
            assertNull(settings.maintenance(auth, target).block(DEADLINE));
            var savedPlan = settings.maintain(auth, planMeta, plan).block(DEADLINE);
            assertEquals(1L, savedPlan.resultVersion());
            assertEquals(CommandDeliveryEnum.REPLAYED, settings.maintain(auth, planMeta, plan).block(DEADLINE).delivery());
            assertEquals(1L, countOrganizationRows("arte_platform_audit", "operation_id", savedPlan.operationId()));
            assertEquals(1L, db.sql("""
                    SELECT COUNT(*) FROM arte_platform_outbox WHERE event_type = 'article:maintenance:changed'
                       AND JSON_UNQUOTE(JSON_EXTRACT(event, '$.scope.tenantId')) = :tenant
                    """).bind("tenant", scope.tenantId()).mapValue(Long.class).one().block(DEADLINE));
            assertEquals("解释", settings.maintenance(auth, target).block(DEADLINE).plan().applicability());
            var sourceTarget = new ArticleWriting.Target(scope, source);
            var linkMeta = new CommandMeta(RUN + "-reminder-reference", RUN);
            var originFixed = new ArticleGovernance.Fixed(target, 1, "p1");
            var sourceFixed = new ArticleGovernance.Fixed(sourceTarget, 1, "p1");
            var link = new ArticleGovernance.CreateLink(originFixed, sourceFixed);
            assertEquals(com.arte.article.contract.ArticleErrorCode.STALE_ANCHOR, assertThrows(ArticleFailure.class, () -> settings.link(auth,
                    linkMeta, new ArticleGovernance.CreateLink(originFixed, new ArticleGovernance.Fixed(sourceTarget, 1, "wrong-anchor")))
                    .block(DEADLINE)).code());
            assertEquals("reference rollback", assertThrows(IllegalStateException.class, () -> transactions.required(() ->
                    settings.link(auth, linkMeta, link).then(Mono.error(new IllegalStateException("reference rollback"))))
                    .block(DEADLINE)).getMessage());
            assertTrue(settings.links(auth, target).block(DEADLINE).outgoing().isEmpty());
            var linked = settings.link(auth, linkMeta, link).block(DEADLINE);
            String linkId = linked.value().id();
            assertEquals(1L, linked.resultVersion());
            assertEquals(CommandDeliveryEnum.REPLAYED, settings.link(auth, linkMeta, link).block(DEADLINE).delivery());
            assertEquals(1L, countOrganizationRows("arte_platform_audit", "operation_id", linked.operationId()));
            assertEquals(1L, db.sql("""
                    SELECT COUNT(*) FROM arte_platform_outbox WHERE event_type = 'article:reference:created'
                      AND JSON_UNQUOTE(JSON_EXTRACT(event, '$.scope.tenantId')) = :tenant
                    """).bind("tenant", scope.tenantId()).mapValue(Long.class).one().block(DEADLINE));
            assertEquals(ArticleGovernance.LinkState.CURRENT, settings.links(auth, target).block(DEADLINE).outgoing().getFirst().state());
            assertEquals("批注", settings.links(auth, sourceTarget).block(DEADLINE).incoming().getFirst().otherTitle());
            var restrictedLink = settings.links(otherAuth, target).block(DEADLINE).outgoing().getFirst();
            assertEquals(ArticleGovernance.LinkState.UNAVAILABLE, restrictedLink.state());
            assertNull(restrictedLink.source());
            assertNull(restrictedLink.otherTitle());
            service.save(auth, new ArticleContracts.Save(new CommandMeta(RUN + "-reminder-revise", RUN), scope, source, 1,
                    ArticleContracts.SaveReason.MANUAL_SAVE, "引用来源新标题", ResourceAclIntegrationTest.articleDocument("修订正文"))).block(DEADLINE);
            var revisedLink = settings.links(auth, target).block(DEADLINE).outgoing().getFirst();
            assertEquals(ArticleGovernance.LinkState.SOURCE_UPDATED, revisedLink.state());
            assertEquals("引用来源", revisedLink.otherTitle());
            var copyMeta = new CommandMeta(RUN + "-use-template", RUN);
            var copyInput = new ArticleGovernance.UseTemplate(scope, templateId, 1, null);
            assertEquals(com.arte.article.contract.ArticleErrorCode.VERSION_CONFLICT, assertThrows(ArticleFailure.class, () ->
                    settings.useTemplate(auth, copyMeta, new ArticleGovernance.UseTemplate(scope, disabledId, 2, null)).block(DEADLINE)).code());
            assertEquals(com.arte.article.contract.ArticleErrorCode.NOT_FOUND, assertThrows(ArticleFailure.class, () ->
                    settings.useTemplate(otherAuth, copyMeta, copyInput).block(DEADLINE)).code());
            assertEquals("template copy rollback", assertThrows(IllegalStateException.class, () -> transactions.required(() ->
                    settings.useTemplate(auth, copyMeta, copyInput).then(Mono.error(new IllegalStateException("template copy rollback"))))
                    .block(DEADLINE)).getMessage());
            assertEquals(0L, countOrganizationRows("arte_article_copy_decision", "template_id", templateId));
            assertEquals(2L, countOrganizationRows("arte_article_document", "tenant_id", scope.tenantId()));
            var copied = settings.useTemplate(auth, copyMeta, copyInput).block(DEADLINE);
            String copiedArticle = copied.value().articleId();
            var copyTarget = new ArticleWriting.Target(scope, copiedArticle);
            assertEquals("固定模板", queries.get(auth, copyTarget).block(DEADLINE).article().title());
            String copiedContent = queries.get(auth, copyTarget).block(DEADLINE).document().canonicalJson();
            assertTrue(copiedContent.contains("来源正文"));
            assertFalse(com.arte.article.application.ArticleAnchors.hasNode(copiedContent, "p1"));
            assertEquals(CommandDeliveryEnum.REPLAYED, settings.useTemplate(auth, copyMeta, copyInput).block(DEADLINE).delivery());
            assertEquals(1L, countOrganizationRows("arte_article_copy_decision", "template_id", templateId));
            assertEquals(1L, countOrganizationRows("arte_platform_audit", "operation_id", copied.operationId()));
            String cover = RUN + "-copy-cover";
            var copiedMetadata = new ArticleWriting.Metadata("固定摘要", null, "note", cover);
            scopeSql(scope, """
                    INSERT INTO arte_article_attachment (id, tenant_id, workspace_id, owner_id, file_name, media_type, byte_size,
                        digest, state, version, expires_at, created_at)
                    VALUES (:id, :tenant, :workspace, :owner, 'cover.png', 'image/png', 10, :digest, 'READY', 1, '2030-01-01', UTC_TIMESTAMP(6))
                    """).bind("id", cover).bind("owner", subject).bind("digest", "f".repeat(64)).then().then(scopeSql(scope, """
                    UPDATE arte_article_revision SET metadata_snapshot = :metadata WHERE tenant_id = :tenant AND workspace_id = :workspace
                      AND article_id = :source AND revision_no = 1
                    """).bind("source", source).bind("metadata", com.arte.article.infrastructure.ArticleJdbcStore
                    .writeRevisionMetadata("引用来源", copiedMetadata)).then()).then(scopeSql(scope, """
                    INSERT INTO arte_article_attachment_link (tenant_id, workspace_id, article_id, attachment_id, reference_kind,
                        reference_id, reference_version, node_id)
                    VALUES (:tenant, :workspace, :source, :attachment, 'COVER', :source, 1, 'cover')
                    """).bind("source", source).bind("attachment", cover).then()).block(DEADLINE);
            var articleCopyMeta = new CommandMeta(RUN + "-article-copy", RUN);
            sourceRestriction.bind("mode", "DENY_LIST").then().block(DEADLINE);
            assertEquals(com.arte.article.contract.ArticleErrorCode.PROPAGATION_DENIED, assertThrows(ArticleFailure.class, () ->
                    service.copyArticle(auth, articleCopyMeta, sourceTarget, 1, null, null, null).block(DEADLINE)).code());
            sourceRestriction.bind("mode", "UNRESTRICTED").then().block(DEADLINE);
            assertEquals("article copy rollback", assertThrows(IllegalStateException.class, () -> transactions.required(() ->
                    service.copyArticle(auth, articleCopyMeta, sourceTarget, 1, null, null, null)
                            .then(Mono.error(new IllegalStateException("article copy rollback")))).block(DEADLINE)).getMessage());
            assertEquals(3L, countOrganizationRows("arte_article_document", "tenant_id", scope.tenantId()));
            var articleCopy = service.copyArticle(auth, articleCopyMeta, sourceTarget, 1, null, null, null).block(DEADLINE);
            String articleCopyId = articleCopy.value().articleId();
            var copiedDetail = queries.get(auth, new ArticleWriting.Target(scope, articleCopyId)).block(DEADLINE);
            assertEquals(copiedMetadata, copiedDetail.metadata());
            assertEquals("引用来源", copiedDetail.article().title());
            assertEquals("COPY", db.sql("SELECT origin_kind FROM arte_article_revision WHERE article_id = :id")
                    .bind("id", articleCopyId).mapValue(String.class).one().block(DEADLINE));
            assertEquals(source, db.sql("SELECT JSON_UNQUOTE(JSON_EXTRACT(origin_ref, '$.articleId')) FROM arte_article_revision WHERE article_id = :id")
                    .bind("id", articleCopyId).mapValue(String.class).one().block(DEADLINE));
            assertEquals(1L, countOrganizationRows("arte_article_attachment_link", "article_id", articleCopyId));
            assertEquals(1L, countOrganizationRows("arte_article_copy_decision", "article_id", articleCopyId));
            assertEquals(CommandDeliveryEnum.REPLAYED, service.copyArticle(auth, articleCopyMeta, sourceTarget, 1,
                    null, null, null).block(DEADLINE).delivery());
            var expired = settings.maintenance(auth, target).block(DEADLINE);
            assertEquals(ArticleGovernance.MaintenanceState.EXPIRED, expired.state());
            assertTrue(expired.sourceChanged());
            assertEquals("inbox rollback", assertThrows(IllegalStateException.class, () -> transactions.required(() ->
                    settings.inbox(auth, scope).then(Mono.error(new IllegalStateException("inbox rollback")))).block(DEADLINE)).getMessage());
            assertEquals(2L, countOrganizationRows("arte_article_inbox", "article_id", article));
            var reminders = settings.inbox(auth, scope).block(DEADLINE);
            assertEquals(Set.of("MAINTENANCE_DUE", "SOURCE_CHANGED", "COMMENT_REPLY"),
                    reminders.stream().map(notice -> notice.kind().name()).collect(java.util.stream.Collectors.toSet()));
            assertTrue(reminders.stream().allMatch(notice -> "批注".equals(notice.title())));
            var updatedPlan = new ArticleGovernance.ChangeMaintenance(target, 1, other, "更新", Instant.parse("2025-07-01T00:00:00Z"), null);
            assertEquals(2L, settings.maintain(auth, new CommandMeta(RUN + "-maintenance-other", RUN), updatedPlan).block(DEADLINE).resultVersion());
            var transferred = settings.maintenance(auth, target).block(DEADLINE).plan();
            assertEquals(other, transferred.owner());
            assertEquals(expired.plan().verifiedAt(), transferred.verifiedAt());
            var returnedPlan = new ArticleGovernance.ChangeMaintenance(target, 2, subject, "更新", transferred.dueAt(), null);
            assertEquals(3L, settings.maintain(auth, new CommandMeta(RUN + "-maintenance-owner", RUN), returnedPlan).block(DEADLINE).resultVersion());
            settings.processMaintenanceReminders().block(FIXTURE_DEADLINE);
            assertEquals(5L, countOrganizationRows("arte_article_inbox", "article_id", article));
            assertEquals(4, settings.inbox(auth, scope).block(DEADLINE).size());
            var unlink = new CommandMeta(RUN + "-remove-reference", RUN);
            assertEquals(com.arte.article.contract.ArticleErrorCode.NOT_FOUND, assertThrows(ArticleFailure.class, () ->
                    settings.unlink(auth, unlink, sourceTarget, linkId).block(DEADLINE)).code());
            assertEquals("unlink rollback", assertThrows(IllegalStateException.class, () -> transactions.required(() ->
                    settings.unlink(auth, unlink, target, linkId).then(Mono.error(new IllegalStateException("unlink rollback"))))
                    .block(DEADLINE)).getMessage());
            assertEquals(linkId, settings.links(auth, target).block(DEADLINE).outgoing().getFirst().id());
            var unlinked = settings.unlink(auth, unlink, target, linkId).block(DEADLINE);
            assertEquals(2L, unlinked.resultVersion());
            assertEquals(CommandDeliveryEnum.REPLAYED, settings.unlink(auth, unlink, target, linkId).block(DEADLINE).delivery());
            assertTrue(settings.links(auth, sourceTarget).block(DEADLINE).incoming().isEmpty());

            var requestReviewMeta = new CommandMeta(RUN + "-request-review", RUN);
            var requestReview = new ArticleGovernance.RequestReview(new ArticleGovernance.Fixed(target, 1, null), other, "  校对固定修订  ");
            assertThrows(IllegalArgumentException.class, () -> settings.requestReview(auth, requestReviewMeta,
                    new ArticleGovernance.RequestReview(requestReview.fixed(), subject, "自审")).block(DEADLINE));
            assertEquals(1L, countOrganizationRows("arte_article_review", "article_id", article));
            assertEquals("review rollback", assertThrows(IllegalStateException.class, () -> transactions.required(() ->
                    settings.requestReview(auth, requestReviewMeta, requestReview).then(Mono.error(new IllegalStateException("review rollback"))))
                    .block(DEADLINE)).getMessage());
            assertEquals(1L, countOrganizationRows("arte_article_review", "article_id", article));
            settings.saveProfile(otherAuth, new ArticleGovernance.ChangeProfile(scope, 1, ArticleGovernanceService.EMPTY_PROFILE),
                    new CommandMeta(RUN + "-review-notifications-enabled", RUN)).block(DEADLINE);
            var requestedReview = settings.requestReview(auth, requestReviewMeta, requestReview).block(DEADLINE);
            String newReview = requestedReview.value().id();
            assertEquals(1L, requestedReview.resultVersion());
            assertEquals(CommandDeliveryEnum.REPLAYED, settings.requestReview(auth, requestReviewMeta, requestReview).block(DEADLINE).delivery());
            assertEquals(1L, countOrganizationRows("arte_platform_audit", "operation_id", requestedReview.operationId()));
            assertEquals(1L, countOrganizationRows("arte_article_inbox", "reference_id", newReview));
            var requestedView = settings.reviews(otherAuth, target).block(DEADLINE).stream()
                    .filter(value -> newReview.equals(value.review().id())).findFirst().orElseThrow();
            assertEquals(ArticleGovernance.ReviewState.REQUESTED, requestedView.review().state());
            assertEquals("校对固定修订", requestedView.review().instruction());
            var reassignMeta = new CommandMeta(RUN + "-reassign-review", RUN);
            assertThrows(IllegalArgumentException.class, () -> settings.updateReview(auth, reassignMeta,
                    new ArticleGovernance.UpdateReview(target, newReview, 1, ArticleGovernance.ReviewAction.REASSIGN, subject, null)).block(DEADLINE));
            var reassign = new ArticleGovernance.UpdateReview(target, newReview, 1, ArticleGovernance.ReviewAction.REASSIGN, other, null);
            assertEquals(2L, settings.updateReview(auth, reassignMeta, reassign).block(DEADLINE).resultVersion());
            assertEquals(2L, countOrganizationRows("arte_article_inbox", "reference_id", newReview));
            var approve = new CommandMeta(RUN + "-approve-review", RUN);
            assertEquals(com.arte.article.contract.ArticleErrorCode.ACCESS_DENIED, assertThrows(ArticleFailure.class, () ->
                    settings.updateReview(auth, approve, new ArticleGovernance.UpdateReview(target, newReview, 2,
                            ArticleGovernance.ReviewAction.APPROVE, null, null)).block(DEADLINE)).code());
            var requestChanges = new CommandMeta(RUN + "-change-review", RUN);
            var changes = new ArticleGovernance.UpdateReview(target, newReview, 2, ArticleGovernance.ReviewAction.REQUEST_CHANGES,
                    null, " 补充说明 ");
            assertEquals("review note rollback", assertThrows(IllegalStateException.class, () -> transactions.required(() ->
                    settings.updateReview(otherAuth, requestChanges, changes).then(Mono.error(new IllegalStateException("review note rollback"))))
                    .block(DEADLINE)).getMessage());
            assertEquals(0L, countOrganizationRows("arte_article_review_note", "review_id", newReview));
            assertEquals(2L, countOrganizationRows("arte_article_inbox", "reference_id", newReview));
            var changedReview = settings.updateReview(otherAuth, requestChanges, changes).block(DEADLINE);
            assertEquals(3L, changedReview.resultVersion());
            assertEquals(CommandDeliveryEnum.REPLAYED, settings.updateReview(otherAuth, requestChanges, changes).block(DEADLINE).delivery());
            assertEquals(1L, countOrganizationRows("arte_platform_audit", "operation_id", changedReview.operationId()));
            assertEquals(1L, countOrganizationRows("arte_article_review_note", "review_id", newReview));
            assertEquals(3L, countOrganizationRows("arte_article_inbox", "reference_id", newReview));
            assertEquals(com.arte.article.contract.ArticleErrorCode.VERSION_CONFLICT, assertThrows(ArticleFailure.class, () ->
                    settings.updateReview(otherAuth, approve, new ArticleGovernance.UpdateReview(target, newReview, 2,
                            ArticleGovernance.ReviewAction.APPROVE, null, null)).block(DEADLINE)).code());
            assertEquals(4L, settings.updateReview(otherAuth, approve, new ArticleGovernance.UpdateReview(target, newReview, 3,
                    ArticleGovernance.ReviewAction.APPROVE, null, null)).block(DEADLINE).resultVersion());
            var approved = settings.reviews(auth, target).block(DEADLINE).stream()
                    .filter(value -> newReview.equals(value.review().id())).findFirst().orElseThrow();
            assertEquals(ArticleGovernance.ReviewState.APPROVED, approved.review().state());
            assertEquals("补充说明", approved.notes().getFirst().body());
            assertEquals(2L, settings.updateReview(auth, new CommandMeta(RUN + "-cancel-review", RUN),
                    new ArticleGovernance.UpdateReview(target, review, 1, ArticleGovernance.ReviewAction.CANCEL, null, null))
                    .block(DEADLINE).resultVersion());
            var existingRules = DefaultWorkspacePolicies.conservativePersonalDefaults().personalTenant(scope.tenantId()).rules();
            var allowed = new HashSet<>(existingRules.allowedCreationTypes());
            allowed.add(com.arte.core.constant.platform.PlatformResourceTypes.ARTICLE_FOLDER);
            String folderPolicy = json.write(new PolicyRules(allowed, existingRules.extraCreationRoles(), existingRules.guestAiAllowed(),
                    existingRules.personalCredentialsAllowed(), existingRules.allowedProtocols(), existingRules.allowedProviders(),
                    existingRules.allowedDestinations(), existingRules.exportTypes(), existingRules.egressTypes(), existingRules.shareTargetKinds()));
            db.sql("UPDATE arte_platform_tenant_policy SET rules = :rules WHERE tenant_id = :tenant")
                    .bind("tenant", scope.tenantId()).bind("rules", folderPolicy).then()
                    .then(scopeSql(scope, "UPDATE arte_platform_workspace_policy SET rules = :rules WHERE tenant_id = :tenant AND workspace_id = :workspace")
                            .bind("rules", folderPolicy).then()).block(DEADLINE);
            var originalFolder = service.createFolder(auth, new CommandMeta(RUN + "-folder-to-copy", RUN), scope, "来源目录", null, 7)
                    .block(DEADLINE).value();
            String childArticle = service.create(auth, new ArticleContracts.Create(new CommandMeta(RUN + "-folder-child", RUN), scope,
                    originalFolder.id(), "选定文章", ResourceAclIntegrationTest.articleDocument("固定正文"))).block(DEADLINE).value().articleId();
            long folderVersion = queries.folder(auth, scope, originalFolder.id()).block(DEADLINE).version();
            var selected = new com.arte.article.application.ArticleOrganizationService.CopyArticle(childArticle, 1);
            var outside = new com.arte.article.application.ArticleOrganizationService.CopyArticle(article, 1);
            var folderCopyMeta = new CommandMeta(RUN + "-copy-folder", RUN);
            long articlesBeforeCopy = countOrganizationRows("arte_article_document", "tenant_id", scope.tenantId());
            assertEquals(com.arte.article.contract.ArticleErrorCode.VERSION_CONFLICT, assertThrows(ArticleFailure.class, () ->
                    service.copyFolder(auth, folderCopyMeta, scope, originalFolder.id(), folderVersion, null, "副本目录", List.of(selected, outside))
                            .block(DEADLINE)).code());
            assertEquals(1L, countOrganizationRows("arte_article_folder", "tenant_id", scope.tenantId()));
            assertEquals(articlesBeforeCopy, countOrganizationRows("arte_article_document", "tenant_id", scope.tenantId()));
            var copiedFolder = service.copyFolder(auth, folderCopyMeta, scope, originalFolder.id(), folderVersion, null,
                    "副本目录", List.of(selected)).block(DEADLINE);
            assertEquals(7L, copiedFolder.value().rank());
            assertEquals("副本目录", copiedFolder.value().name());
            String childCopy = scopeSql(scope, """
                    SELECT article_id FROM arte_article_location WHERE tenant_id = :tenant AND workspace_id = :workspace AND folder_id = :folder
                    """).bind("folder", copiedFolder.value().id()).mapValue(String.class).one().block(DEADLINE);
            assertEquals("选定文章", queries.get(auth, new ArticleWriting.Target(scope, childCopy)).block(DEADLINE).article().title());
            assertEquals(CommandDeliveryEnum.REPLAYED, service.copyFolder(auth, folderCopyMeta, scope, originalFolder.id(), folderVersion,
                    null, "副本目录", List.of(selected)).block(DEADLINE).delivery());
            assertEquals(articlesBeforeCopy + 1, countOrganizationRows("arte_article_document", "tenant_id", scope.tenantId()));
            var sharedFolder = service.createFolder(auth, new CommandMeta(RUN + "-direct-folder", RUN), scope, "单独授权目录",
                    originalFolder.id(), 0).block(DEADLINE).value();
            var folderType = com.arte.core.constant.platform.PlatformResourceTypes.ARTICLE_FOLDER;
            var articleType = com.arte.core.constant.platform.PlatformResourceTypes.ARTICLE;
            var directGrants = List.of(
                    new ResourceGrant(UUID.randomUUID().toString(), new ResourceRef(scope.tenantId(), folderType, sharedFolder.id()), grantTarget,
                            PlatformActions.ARTICLE_FOLDER_READ, GrantStateEnum.ACTIVE, null, GrantSourceEnum.MANAGEMENT, RUN, subject, clock.instant(), 0),
                    new ResourceGrant(UUID.randomUUID().toString(), new ResourceRef(scope.tenantId(), articleType, childArticle), grantTarget,
                            PlatformActions.ARTICLE_READ, GrantStateEnum.ACTIVE, null, GrantSourceEnum.MANAGEMENT, RUN, subject, clock.instant(), 0));
            Flux.fromIterable(directGrants).concatMap(grant -> db.sql("""
                    INSERT INTO arte_platform_resource_grant (id, resource_key, source_identity_digest, payload, version)
                    VALUES (:id, :key, :source, :payload, 0)
                    """).bind("id", grant.id()).bind("key", PlatformJson.resourceKey(grant.resource()))
                    .bind("source", PlatformJson.resourceGrantSourceKey(grant)).bind("payload", json.write(grant)).then(), 1).then().block(DEADLINE);
            var detachedFolder = queries.detachedCatalog(otherAuth, null, 1).block(DEADLINE);
            assertEquals(sharedFolder.id(), detachedFolder.folders().getFirst().id());
            assertNull(detachedFolder.folders().getFirst().parentId());
            assertNotNull(detachedFolder.nextCursor());
            assertThrows(IllegalArgumentException.class, () -> queries.detachedCatalog(auth, detachedFolder.nextCursor(), 30).block(DEADLINE));
            var detachedArticle = queries.detachedCatalog(otherAuth, detachedFolder.nextCursor(), 30).block(DEADLINE);
            assertEquals(List.of(childArticle), detachedArticle.articles().stream().map(ArticleWriting.Summary::articleId).toList());
            assertTrue(detachedArticle.folders().isEmpty());
            var parentGrant = new ResourceGrant(UUID.randomUUID().toString(), new ResourceRef(scope.tenantId(), folderType, originalFolder.id()),
                    grantTarget, PlatformActions.ARTICLE_FOLDER_READ, GrantStateEnum.ACTIVE, null, GrantSourceEnum.MANAGEMENT, RUN, subject, clock.instant(), 0);
            db.sql("""
                    INSERT INTO arte_platform_resource_grant (id, resource_key, source_identity_digest, payload, version)
                    VALUES (:id, :key, :source, :payload, 0)
                    """).bind("id", parentGrant.id()).bind("key", PlatformJson.resourceKey(parentGrant.resource()))
                    .bind("source", PlatformJson.resourceGrantSourceKey(parentGrant)).bind("payload", json.write(parentGrant)).then().block(DEADLINE);
            var reachable = queries.detachedCatalog(otherAuth, null, 30).block(DEADLINE);
            assertTrue(reachable.folders().isEmpty());
            assertTrue(reachable.articles().isEmpty());
            var beforeRestriction = queries.restriction(auth, target).block(DEADLINE);
            var restrictionMeta = new CommandMeta(RUN + "-restrict-article", RUN);
            var restrictionMode = com.arte.article.contract.ArticleOrganization.RestrictionMode.DENY_LIST;
            var allowList = com.arte.article.contract.ArticleOrganization.RestrictionMode.ALLOW_LIST;
            assertEquals(com.arte.article.contract.ArticleErrorCode.ACCESS_DENIED, assertThrows(ArticleFailure.class, () ->
                    service.restrict(auth, restrictionMeta, target, restrictionMode, List.of(subject),
                            beforeRestriction.articleVersion(), beforeRestriction.aclVersion()).block(DEADLINE)).code());
            assertEquals(com.arte.article.contract.ArticleErrorCode.ACCESS_DENIED, assertThrows(ArticleFailure.class, () ->
                    service.restrict(auth, restrictionMeta, target, allowList, List.of(other),
                            beforeRestriction.articleVersion(), beforeRestriction.aclVersion()).block(DEADLINE)).code());
            assertEquals(com.arte.article.contract.ArticleErrorCode.NOT_FOUND, assertThrows(ArticleFailure.class, () ->
                    service.restrict(auth, restrictionMeta, target, restrictionMode, List.of("nonexistent-restriction-subject"),
                            beforeRestriction.articleVersion(), beforeRestriction.aclVersion()).block(DEADLINE)).code());
            assertEquals("restriction rollback", assertThrows(IllegalStateException.class, () -> transactions.required(() ->
                    service.restrict(auth, restrictionMeta, target, restrictionMode, List.of(other),
                                    beforeRestriction.articleVersion(), beforeRestriction.aclVersion())
                            .then(Mono.error(new IllegalStateException("restriction rollback")))).block(DEADLINE)).getMessage());
            assertEquals(beforeRestriction, queries.restriction(auth, target).block(DEADLINE));
            var restricted = service.restrict(auth, restrictionMeta, target, restrictionMode, List.of(other, other),
                    beforeRestriction.articleVersion(), beforeRestriction.aclVersion()).block(DEADLINE);
            assertEquals(List.of(other), restricted.value().subjects());
            assertEquals(beforeRestriction.articleVersion() + 1, restricted.value().articleVersion());
            assertEquals(beforeRestriction.aclVersion() + 1, restricted.value().aclVersion());
            assertEquals(restricted.value(), queries.restriction(auth, target).block(DEADLINE));
            assertEquals(CommandDeliveryEnum.REPLAYED, service.restrict(auth, restrictionMeta, target, restrictionMode, List.of(other),
                    beforeRestriction.articleVersion(), beforeRestriction.aclVersion()).block(DEADLINE).delivery());
            assertEquals(com.arte.article.contract.ArticleErrorCode.NOT_FOUND, assertThrows(ArticleFailure.class, () ->
                    queries.get(otherAuth, target).block(DEADLINE)).code());
            var clearMode = com.arte.article.contract.ArticleOrganization.RestrictionMode.UNRESTRICTED;
            var cleared = service.restrict(auth, new CommandMeta(RUN + "-clear-article-restriction", RUN), target, clearMode, List.of(),
                    restricted.value().articleVersion(), restricted.value().aclVersion()).block(DEADLINE);
            assertTrue(cleared.value().subjects().isEmpty());
            assertEquals(article, queries.get(otherAuth, target).block(DEADLINE).article().articleId());
            var noop = service.restrict(auth, new CommandMeta(RUN + "-noop-article-restriction", RUN), target, clearMode, List.of(),
                    cleared.value().articleVersion(), cleared.value().aclVersion()).block(DEADLINE);
            assertEquals(cleared.value(), noop.value());
            assertEquals(0L, countOrganizationRows("arte_platform_audit", "operation_id", noop.operationId()));

            scopeSql(scope, """
                    UPDATE arte_platform_workspace_member SET state = 1
                    WHERE tenant_id = :tenant AND workspace_id = :workspace AND subject_id = :subject
                    """).bind("subject", other).then().block(DEADLINE);
            assertEquals(PlatformErrorCodeEnum.NOT_FOUND, assertThrows(PlatformException.class,
                    () -> service.replyToThread(otherAuth, reply, target, thread, 0, "回复").block(DEADLINE)).getCode());
            assertEquals(com.arte.article.contract.ArticleErrorCode.NOT_FOUND, assertThrows(com.arte.article.contract.ArticleFailure.class,
                    () -> queries.notices(otherAuth, target, watermark.next()).block(DEADLINE)).code());
            assertTrue(queries.feed(otherAuth, feedScope, favorites, null, null).block(DEADLINE).items().isEmpty());
            assertEquals(PlatformErrorCodeEnum.NOT_FOUND, assertThrows(PlatformException.class,
                    () -> settings.inbox(otherAuth, scope).block(DEADLINE)).getCode());
            assertEquals(PlatformErrorCodeEnum.NOT_FOUND, assertThrows(PlatformException.class,
                    () -> settings.requestAccess(otherAuth, requestAccess).block(DEADLINE)).getCode());
            assertEquals(com.arte.article.contract.ArticleErrorCode.NOT_FOUND, assertThrows(ArticleFailure.class,
                    () -> settings.maintenance(otherAuth, target).block(DEADLINE)).code());
            assertEquals(com.arte.article.contract.ArticleErrorCode.NOT_FOUND, assertThrows(ArticleFailure.class,
                    () -> settings.links(otherAuth, target).block(DEADLINE)).code());
            assertEquals(PlatformErrorCodeEnum.NOT_FOUND, assertThrows(PlatformException.class,
                    () -> settings.templates(otherAuth, scope).block(DEADLINE)).getCode());
            assertFalse(settings.reviews(auth, target).block(DEADLINE).getFirst().reviewerAvailable());
            assertEquals(List.of(subject), settings.reviewers(auth, target, 1).block(DEADLINE));
        } finally {
            db.sql("""
                    DELETE FROM arte_platform_resource_grant WHERE resource_key IN
                        (SELECT resource_key FROM arte_platform_resource_access WHERE tenant_id = :tenant)
                    """).bind("tenant", scope.tenantId()).then()
                    .then(db.sql("""
                            DELETE FROM arte_article_review_note WHERE review_id IN (SELECT id FROM arte_article_review WHERE tenant_id = :tenant)
                            """).bind("tenant", scope.tenantId()).then())
                    .thenMany(Flux.fromIterable(List.of("arte_platform_resource_access", "arte_article_inbox", "arte_article_writing_profile",
                            "arte_article_reference", "arte_article_maintenance", "arte_article_review",
                            "arte_article_comment", "arte_article_comment_thread", "arte_article_notice", "arte_article_search_work", "arte_article_search_scope",
                            "arte_article_personal", "arte_article_location", "arte_article_folder_membership",
                            "arte_article_attachment_link", "arte_article_attachment", "arte_article_access_restriction_subject"))
                            .concatMap(table -> db.sql("DELETE FROM " + table + " WHERE tenant_id = :tenant").bind("tenant", scope.tenantId()).then()))
                    .then(db.sql("""
                            DELETE FROM arte_article_copy_decision WHERE article_id IN (SELECT id FROM arte_article_document WHERE tenant_id = :tenant)
                            """).bind("tenant", scope.tenantId()).then())
                    .then(scopeSql(scope, """
                            DELETE FROM arte_article_folder WHERE tenant_id = :tenant AND workspace_id = :workspace AND parent_id IS NOT NULL
                            """).then())
                    .thenMany(Flux.fromIterable(List.of("arte_article_template", "arte_article_revision", "arte_article_document", "arte_article_folder"))
                            .concatMap(table -> db.sql("DELETE FROM " + table + " WHERE tenant_id = :tenant").bind("tenant", scope.tenantId()).then()))
                    .then(purgeWorkspaceTenant(scope.tenantId(), subject))
                    .then(db.sql("DELETE FROM arte_platform_principal_identity WHERE subject_id = :subject").bind("subject", other).then())
                    .block(FIXTURE_DEADLINE);
        }
    }

    @Test
    void articleCreationCommitsInitialAclFolderRulesAndRevisionTogether() {
        var provider = new RbacIdentityProvider(null, null, null,
                new PlatformIdentityProperties(true, 0L, List.of()), List::of, Clock.systemUTC());
        var identity = new R2dbcRbacIdentityService(db, transactions, provider);
        var json = new PlatformJson();
        var service = new R2dbcArticleRevisionCommands(db, transactions, identity, new R2dbcCommandReceiptStore(db, transactions, json),
                json, () -> UUID.randomUUID().toString(), context.getBean(PublicOutboxStore.class),
                new ArticleDocumentCodec(ArticleContentLimits.defaults()), Clock.systemUTC(), true, false, true, false, true, false, false,
                new StaticListableBeanFactory().getBeanProvider(com.arte.article.spi.ArticlePrivateObjectStore.class));
        var auth = authentication(actorCreatedAt, "user:list");
        String subject = transactions.required(() -> identity.requireCurrentActor(auth)).block(DEADLINE).actor().principal().subjectId();
        var scope = new Scope(RUN + "-create-article-tenant", RUN + "-create-article-space");
        var range = new CommandScope(scope.tenantId(), scope.workspaceId());
        String folder = RUN + "-create-article-folder";
        String rule = RUN + "-create-article-rule";
        var folderType = com.arte.core.constant.platform.PlatformResourceTypes.ARTICLE_FOLDER;
        var articleType = com.arte.core.constant.platform.PlatformResourceTypes.ARTICLE;
        var ref = new ResourceRef(scope.tenantId(), folderType, folder);
        var owner = new ResourceOwnership(ResourceOwnershipTypeEnum.WORKSPACE, scope.tenantId(), scope.workspaceId());
        var folderAcl = new ResourceAccess(ref, owner, ResourceVisibilityEnum.EXPLICIT, 0);
        var recipient = new GrantTarget.Subject(subject, range, 0);
        String folderKey = PlatformJson.resourceKey(ref);
        var meta = new CommandMeta(RUN + "-create-article-op", RUN);
        var document = ResourceAclIntegrationTest.articleDocument("新文章");
        String confirmation = com.arte.core.application.platform.DefaultCommandExecutor.digest(
                List.of(subject, scope.tenantId(), scope.workspaceId(), folderType.value(), folder, rule, "3"));
        var command = new ArticleContracts.Create(meta, scope, folder, "新文章", document, confirmation);
        try {
            seedRenameWorkspace(scope, subject, json)
                    .then(scopeSql(scope, """
                            INSERT INTO arte_article_folder (id, tenant_id, workspace_id, name, sort_rank, state, version, created_by, updated_by, created_at, updated_at)
                            VALUES (:folder, :tenant, :workspace, 'created fixture folder', 1, 'ACTIVE', 0, :subject, :subject, UTC_TIMESTAMP(6), UTC_TIMESTAMP(6))
                            """).bind("folder", folder).bind("subject", subject).then())
                    .then(scopeSql(scope, """
                            INSERT INTO arte_platform_resource_access (resource_key, tenant_id, workspace_id, resource_type, resource_id, payload, acl_version)
                            VALUES (:key, :tenant, :workspace, :type, :folder, :payload, 0)
                            """).bind("key", folderKey).bind("type", folderType.value()).bind("folder", folder).bind("payload", json.write(folderAcl)).then())
                    .thenMany(Flux.just(com.arte.core.constant.platform.PlatformActions.ARTICLE_FOLDER_READ,
                                    com.arte.core.constant.platform.PlatformActions.ARTICLE_FOLDER_EDIT,
                                    com.arte.core.constant.platform.PlatformActions.ARTICLE_FOLDER_SHARE,
                                    com.arte.core.constant.platform.PlatformActions.RESOURCE_ACCESS_MANAGE).concatMap(action -> {
                                var grant = new ResourceGrant(UUID.randomUUID().toString(), ref, recipient, action, GrantStateEnum.ACTIVE, null,
                                        GrantSourceEnum.CREATION, RUN, subject, Instant.now(), 0);
                                return db.sql("""
                                        INSERT INTO arte_platform_resource_grant (id, resource_key, source_identity_digest, payload, version)
                                        VALUES (:id, :key, :source, :payload, 0)
                                        """).bind("id", grant.id()).bind("key", folderKey).bind("source", PlatformJson.resourceGrantSourceKey(grant))
                                        .bind("payload", json.write(grant)).then();
                            }))
                    .then(scopeSql(scope, """
                            INSERT INTO arte_article_share_rule (id, tenant_id, workspace_id, container_kind, container_id, recipient_kind,
                                recipient_value, mode, version, created_by)
                            VALUES (:rule, :tenant, :workspace, :kind, :folder, 'SPACE', '', 'AUTOMATIC', 3, :subject)
                            """).bind("rule", rule).bind("kind", folderType.value()).bind("folder", folder).bind("subject", subject).then())
                    .block(FIXTURE_DEADLINE);
            var queries = new R2dbcArticleWritingQueries(db, transactions, identity, new R2dbcCommandReceiptStore(db, transactions, json), service,
                    json, false);
            var folderContainer = new com.arte.article.contract.ArticleOrganization.Container(scope, ref);
            var resourceBeans = new StaticListableBeanFactory();
            resourceBeans.addBean("articleQueries", queries);
            var resourceController = new com.arte.app.web.controller.platform.ResourceAccessController(null, null, null, null,
                    resourceBeans.getBeanProvider(com.arte.article.spi.ArticleWritingQueries.class), null, null);
            var httpTarget = new com.arte.app.web.platform.ResourceAccessPayload.Target(scope, folderType.value(), folder);
            var getAccess = new com.arte.app.web.platform.ResourceAccessPayload.GetRequest(httpTarget);
            var listGrants = new com.arte.app.web.platform.ResourceAccessPayload.ListRequest(httpTarget, 1L, 2L);
            var locale = java.util.Locale.CHINA;
            assertEquals(ref, resourceController.getResourceAccess(auth, getAccess, locale).block(DEADLINE).getData().resource());
            var folderGrants = resourceController.listResourceGrants(auth, listGrants, locale).block(DEADLINE).getData();
            assertEquals(2, folderGrants.records().size());
            assertTrue(folderGrants.total() > folderGrants.records().size());
            var join = queries.joinPreview(auth, folderContainer).block(DEADLINE);
            assertEquals(confirmation, join.confirmation());
            assertEquals(List.of(new com.arte.article.contract.ArticleOrganization.Recipient(
                    com.arte.article.contract.ArticleOrganization.RecipientKind.SPACE, "")), join.recipients());
            var missingConfirmation = assertThrows(com.arte.article.contract.ArticleFailure.class, () ->
                    service.create(auth, new ArticleContracts.Create(meta, scope, folder, "新文章", document)).block(DEADLINE));
            assertEquals(com.arte.article.contract.ArticleErrorCode.VERSION_CONFLICT, missingConfirmation.code());
            assertEquals("create article rollback", assertThrows(IllegalStateException.class,
                    () -> transactions.required(() -> service.create(auth, command)
                            .then(Mono.error(new IllegalStateException("create article rollback")))).block(DEADLINE)).getMessage());
            assertEquals(0L, countOrganizationRows("arte_article_document", "tenant_id", scope.tenantId()));
            assertEquals(0L, countOrganizationRows("arte_article_share_job", "tenant_id", scope.tenantId()));
            assertEquals(0L, countOrganizationRows("arte_platform_command", "tenant_id", scope.tenantId()));
            assertEquals(0L, countOrganizationRows("arte_platform_audit", "tenant_id", scope.tenantId()));

            var saved = service.create(auth, command).block(DEADLINE);
            assertEquals(1L, saved.value().articleVersion());
            assertEquals(CommandDeliveryEnum.REPLAYED, service.create(auth, command).block(DEADLINE).delivery());
            String article = saved.value().articleId();
            String key = PlatformJson.resourceKey(new ResourceRef(scope.tenantId(), articleType, article));
            var preview = queries.sharingPreview(auth, folderContainer, 1, null, null).block(DEADLINE);
            assertEquals(1L, preview.containerVersion());
            assertEquals(List.of(new com.arte.article.contract.ArticleOrganization.ShareItem(article, 0L, 1L, 0L, true, null, "新文章", null)),
                    preview.items());
            assertTrue(queries.sharingPreview(auth, folderContainer, 2, null, null).block(DEADLINE).items().isEmpty());
            assertThrows(IllegalArgumentException.class, () -> queries.sharingPreview(auth, folderContainer, 101, null, null));
            var selfRecipient = new com.arte.article.contract.ArticleOrganization.Recipient(
                    com.arte.article.contract.ArticleOrganization.RecipientKind.SUBJECT, subject);
            var selfItem = queries.sharingPreview(auth, folderContainer, 1, selfRecipient, null).block(DEADLINE).items().getFirst();
            assertTrue(selfItem.shareable());
            assertEquals(Boolean.TRUE, selfItem.alreadyReadable());
            assertEquals(preview.items().getFirst().generation(), selfItem.generation());
            assertEquals(preview.items().getFirst().articleVersion(), selfItem.articleVersion());
            assertEquals(preview.items().getFirst().aclVersion(), selfItem.aclVersion());
            var spaceRecipient = new com.arte.article.contract.ArticleOrganization.Recipient(
                    com.arte.article.contract.ArticleOrganization.RecipientKind.SPACE, "");
            var spaceItem = queries.sharingPreview(auth, folderContainer, 1, spaceRecipient, null).block(DEADLINE).items().getFirst();
            assertFalse(spaceItem.shareable());
            assertEquals("ACCESS_DENIED", spaceItem.reason());
            assertNull(spaceItem.alreadyReadable());
            assertEquals(PlatformErrorCodeEnum.INVALID_ARGUMENT, assertThrows(PlatformException.class, () ->
                    queries.sharingPreview(auth, folderContainer, 1, selfRecipient, Instant.EPOCH).block(DEADLINE)).getCode());
            assertEquals(2L, countOrganizationRows("arte_platform_command", "tenant_id", scope.tenantId()));
            assertEquals(2L, countOrganizationRows("arte_platform_audit", "tenant_id", scope.tenantId()));
            assertEquals(1L, countOrganizationRows("arte_article_revision", "tenant_id", scope.tenantId()));
            assertEquals(1L, countOrganizationRows("arte_article_search_work", "tenant_id", scope.tenantId()));
            assertEquals(1L, db.sql("""
                    SELECT COUNT(*) FROM arte_article_share_job WHERE article_id = :article AND rule_id = :rule
                      AND rule_version = 3 AND relation_generation = 0 AND state = 'PENDING'
                    """).bind("article", article).bind("rule", rule).mapValue(Long.class).one().block(DEADLINE));
            db.sql("""
                    INSERT INTO arte_article_share_rule_exclusion (rule_id, article_id, subject_id)
                    VALUES (:rule, :article, ''), (:rule, 'missing-article', '')
                    """).bind("rule", rule).bind("article", article).then().block(DEADLINE);
            var shareStatus = queries.sharingRuleStatus(auth, scope, rule).block(DEADLINE);
            assertEquals(3L, shareStatus.rule().version());
            assertEquals(List.of(new com.arte.article.contract.ArticleOrganization.Exclusion(article, null)), shareStatus.rule().exclusions());
            assertEquals(List.of(shareStatus.rule()), queries.sharingRules(auth, folderContainer).block(DEADLINE));
            assertEquals(List.of(article), shareStatus.attempts().stream()
                    .map(com.arte.article.application.ArticleSharingService.ShareJobStatus::articleId).toList());
            assertEquals("PENDING", shareStatus.attempts().getFirst().state());
            var currentWorkspaceState = scopeSql(scope, """
                    UPDATE arte_platform_workspace SET state = :state WHERE tenant_id = :tenant AND id = :workspace
                    """);
            currentWorkspaceState.bind("state", WorkspaceStateEnum.ARCHIVED.getValue()).then().block(DEADLINE);
            assertEquals(List.of(shareStatus.rule()), queries.sharingRules(auth, folderContainer).block(DEADLINE));
            assertEquals(ref, queries.shareAccess(auth, folderContainer).block(DEADLINE).resource());
            assertThrows(PlatformException.class, () -> resourceController.getResourceAccess(auth, getAccess, locale).block(DEADLINE));
            assertEquals(folderGrants, resourceController.listResourceGrants(auth, listGrants, locale).block(DEADLINE).getData());
            assertEquals(com.arte.article.contract.ArticleErrorCode.NOT_FOUND, assertThrows(ArticleFailure.class,
                    () -> queries.sharingPreview(auth, folderContainer, 1, selfRecipient, null).block(DEADLINE)).code());
            assertEquals(com.arte.article.contract.ArticleErrorCode.NOT_FOUND, assertThrows(ArticleFailure.class,
                    () -> queries.joinPreview(auth, folderContainer).block(DEADLINE)).code());
            currentWorkspaceState.bind("state", WorkspaceStateEnum.ACTIVE.getValue()).then().block(DEADLINE);
            db.sql("DELETE FROM arte_article_share_rule_exclusion WHERE rule_id = :rule").bind("rule", rule).then().block(DEADLINE);
            assertEquals(1L, db.sql("SELECT version FROM arte_article_folder WHERE id = :id").bind("id", folder).mapValue(Long.class).one().block(DEADLINE));
            assertEquals(5L, scopeSql(scope, "SELECT auth_epoch FROM arte_platform_workspace WHERE tenant_id = :tenant AND id = :workspace")
                    .mapValue(Long.class).one().block(DEADLINE));
            assertEquals(com.arte.core.application.access.DefaultResourceAccessService.initialActions(articleType).size(),
                    db.sql("SELECT COUNT(*) FROM arte_platform_resource_grant WHERE resource_key = :key")
                            .bind("key", key).mapValue(Integer.class).one().block(DEADLINE));
            assertTrue(service.save(auth, new ArticleContracts.Save(new CommandMeta(RUN + "-creation-confirm-read", RUN), scope, article, 1,
                    ArticleContracts.SaveReason.AUTO_SAVE, "新文章", document)).block(DEADLINE).value().noChange());
            var target = new ArticleWriting.Target(scope, article);
            scopeSql(scope, """
                    UPDATE arte_article_location SET sort_rank = 9, version = 3
                    WHERE tenant_id = :tenant AND workspace_id = :workspace AND article_id = :article
                    """).bind("article", article).then().block(DEADLINE);
            assertEquals(new com.arte.article.contract.ArticleOrganization.Position(article, folder, 9, 3), queries.position(auth, target).block(DEADLINE));
            var anchor = new com.arte.article.contract.ArticleCollaboration.Anchor(1, "p1", 0, 1, ContentDigests.sha256("新"));
            String thread = RUN + "-display-thread";
            String deleted = RUN + "-deleted-thread";
            scopeSql(scope, """
                    INSERT INTO arte_article_comment_thread (id, tenant_id, workspace_id, article_id, anchor_json, creator, state, version, created_at)
                    VALUES (:thread, :tenant, :workspace, :article, :anchor, :subject, 'OPEN', 0, '2026-01-01'),
                           (:deleted, :tenant, :workspace, :article, :anchor, :subject, 'DELETED', 1, '2026-01-01')
                    """).bind("thread", thread).bind("deleted", deleted).bind("article", article).bind("anchor", json.write(anchor))
                    .bind("subject", subject).then().then(scopeSql(scope, """
                            INSERT INTO arte_article_comment (id, tenant_id, workspace_id, article_id, thread_id, author_id, body, state, version,
                                created_at, updated_at)
                            VALUES (:first, :tenant, :workspace, :article, :thread, :subject, 'first', 'ACTIVE', 0, '2026-01-01', '2026-01-01'),
                                   (:second, :tenant, :workspace, :article, :thread, :subject, 'second', 'ACTIVE', 0, '2026-01-02', '2026-01-02'),
                                   (:third, :tenant, :workspace, :article, :thread, :subject, 'deleted', 'DELETED', 1, '2026-01-01', '2026-01-01')
                            """).bind("first", RUN + "-comment-1").bind("second", RUN + "-comment-2").bind("third", RUN + "-comment-3")
                            .bind("article", article).bind("thread", thread).bind("subject", subject).then()).block(DEADLINE);
            var threads = queries.threads(auth, target, new PageQuery(1, 20), null).block(DEADLINE);
            assertEquals(1, threads.size());
            var firstThread = threads.getFirst();
            assertEquals(thread, firstThread.thread().id());
            assertEquals(List.of(0), firstThread.validSegments());
            assertFalse(firstThread.thread().anchorNeedsConfirmation());
            assertEquals(List.of("first", "second"), firstThread.comments().stream().map(comment -> comment.body()).toList());
            assertEquals("second", queries.replies(auth, target, new PageQuery(2, 1), thread).block(DEADLINE).getFirst().body());
            assertEquals(com.arte.article.contract.ArticleErrorCode.NOT_FOUND, assertThrows(com.arte.article.contract.ArticleFailure.class,
                    () -> queries.replies(auth, target, new PageQuery(1, 20), deleted).block(DEADLINE)).code());
            service.save(auth, new ArticleContracts.Save(new CommandMeta(RUN + "-advance-discussion", RUN), scope, article, 1,
                    ArticleContracts.SaveReason.MANUAL_SAVE, "新文章", ResourceAclIntegrationTest.articleDocument("替换后的正文"))).block(DEADLINE);
            var changed = queries.threads(auth, target, new PageQuery(1, 20), thread).block(DEADLINE).getFirst();
            assertTrue(changed.thread().anchorNeedsConfirmation());
            assertEquals(2L, changed.checkedRevisionNo());
            assertTrue(changed.validSegments().isEmpty());
            var edit = new CommandMeta(RUN + "-discussion-edit", RUN);
            String commentId = RUN + "-comment-1";
            assertEquals("comment rollback", assertThrows(IllegalStateException.class, () -> transactions.required(() ->
                    service.editComment(auth, edit, target, thread, commentId, 0, " edited ", false)
                            .then(Mono.error(new IllegalStateException("comment rollback")))).block(DEADLINE)).getMessage());
            assertEquals("first", queries.replies(auth, target, new PageQuery(1, 20), thread).block(DEADLINE).getFirst().body());
            assertEquals(0L, db.sql("SELECT COUNT(*) FROM arte_article_notice WHERE article_id = :id AND kind = 'COMMENT'")
                    .bind("id", article).mapValue(Long.class).one().block(DEADLINE));
            var edited = service.editComment(auth, edit, target, thread, commentId, 0, " edited ", false).block(DEADLINE);
            assertEquals("edited", edited.value().body());
            assertEquals(1L, edited.resultVersion());
            assertEquals(CommandDeliveryEnum.REPLAYED, service.editComment(auth, edit, target, thread, commentId, 0, "edited", false).block(DEADLINE).delivery());
            assertEquals(PlatformErrorCodeEnum.IDEMPOTENCY_CONFLICT, assertThrows(PlatformException.class,
                    () -> service.editComment(auth, edit, target, thread, commentId, 0, "different", false).block(DEADLINE)).getCode());
            var deleteComment = new CommandMeta(RUN + "-discussion-delete-comment", RUN);
            assertEquals("DELETED", service.editComment(auth, deleteComment, target, thread, commentId, 1, null, true).block(DEADLINE).value().state());
            assertEquals(1, queries.replies(auth, target, new PageQuery(1, 20), thread).block(DEADLINE).size());
            var resolve = new CommandMeta(RUN + "-discussion-resolve", RUN);
            assertEquals("RESOLVED", service.changeThread(auth, resolve, target, thread, 0, "resolve", null).block(DEADLINE).value().state());
            var reopen = new CommandMeta(RUN + "-discussion-reopen", RUN);
            assertEquals("OPEN", service.changeThread(auth, reopen, target, thread, 1, "reopen", null).block(DEADLINE).value().state());
            var reanchor = new CommandMeta(RUN + "-discussion-reanchor", RUN);
            assertEquals(com.arte.article.contract.ArticleErrorCode.STALE_ANCHOR, assertThrows(com.arte.article.contract.ArticleFailure.class,
                    () -> service.changeThread(auth, reanchor, target, thread, 2, "reanchor", anchor).block(DEADLINE)).code());
            var latestAnchor = new com.arte.article.contract.ArticleCollaboration.Anchor(2, "p1", 0, 1, ContentDigests.sha256("替"));
            assertEquals(latestAnchor, service.changeThread(auth, reanchor, target, thread, 2, "reanchor", latestAnchor).block(DEADLINE).value().anchor());
            var deleteThread = new CommandMeta(RUN + "-discussion-delete-thread", RUN);
            assertEquals("DELETED", service.changeThread(auth, deleteThread, target, thread, 3, "deleteThread", null).block(DEADLINE).value().state());
            assertEquals(CommandDeliveryEnum.REPLAYED,
                    service.changeThread(auth, deleteThread, target, thread, 3, "deleteThread", null).block(DEADLINE).delivery());
            assertEquals(com.arte.article.contract.ArticleErrorCode.NOT_FOUND, assertThrows(com.arte.article.contract.ArticleFailure.class,
                    () -> service.editComment(auth, edit, target, thread, commentId, 0, "edited", false).block(DEADLINE)).code());
            assertEquals(6L, db.sql("SELECT COUNT(*) FROM arte_article_notice WHERE article_id = :id AND kind = 'COMMENT'")
                    .bind("id", article).mapValue(Long.class).one().block(DEADLINE));
            assertEquals(1L, countOrganizationRows("arte_platform_audit", "operation_id", edited.operationId()));
            assertEquals(1L, db.sql("""
                    SELECT COUNT(*) FROM arte_platform_outbox WHERE event_type = 'article:comment:edit'
                      AND JSON_UNQUOTE(JSON_EXTRACT(event, '$.attributes.resourceId')) = :article
                    """).bind("article", article).mapValue(Long.class).one().block(DEADLINE));
            var nested = queries.folders(auth, scope, folder, new PageQuery(1, 10), false).block(DEADLINE);
            assertEquals(List.of(article), nested.articles().stream().map(ArticleWriting.Summary::articleId).toList());
            assertEquals(2L, nested.articles().getFirst().revisionNo());
            String another = service.create(auth, new ArticleContracts.Create(new CommandMeta(RUN + "-another-article", RUN), scope, null,
                    "Another", ResourceAclIntegrationTest.articleDocument("另一个正文"))).block(DEADLINE).value().articleId();
            assertEquals(List.of(another), queries.folders(auth, scope, null, new PageQuery(1, 10), false).block(DEADLINE).articles().stream()
                    .map(ArticleWriting.Summary::articleId).toList());
            var collection = service.createCollection(auth, new CommandMeta(RUN + "-article-members", RUN), scope, "Members", null, null)
                    .block(DEADLINE).value().collection();
            var container = new com.arte.article.contract.ArticleOrganization.Container(scope, collection.resource());
            String collectionId = collection.resource().resourceId();
            var firstRef = new ResourceRef(scope.tenantId(), articleType, article);
            var secondRef = new ResourceRef(scope.tenantId(), articleType, another);
            String collectionRule = RUN + "-collection-share-rule";
            scopeSql(scope, """
                    INSERT INTO arte_article_share_rule (id, tenant_id, workspace_id, container_kind, container_id, recipient_kind,
                        recipient_value, mode, version, created_by)
                    VALUES (:rule, :tenant, :workspace, :kind, :container, 'SPACE', '', 'AUTOMATIC', 2, :actor)
                    """).bind("rule", collectionRule).bind("kind", collection.resource().type().value())
                    .bind("container", collectionId).bind("actor", subject).then().block(DEADLINE);
            String joinConfirmation = com.arte.core.application.platform.DefaultCommandExecutor.digest(List.of(subject, scope.tenantId(),
                    scope.workspaceId(), collection.resource().type().value(), collectionId, collectionRule, "2"));
            var add = new com.arte.core.pojo.collection.CollectionMemberChange(new CommandMeta(RUN + "-add-members", RUN), scope,
                    collection.resource(), 0, com.arte.core.enums.collection.CollectionMemberOperation.ADD, List.of(firstRef, secondRef));
            assertEquals(com.arte.article.contract.ArticleErrorCode.VERSION_CONFLICT, assertThrows(com.arte.article.contract.ArticleFailure.class,
                    () -> service.changeCollectionMembers(auth, add, null).block(DEADLINE)).code());
            assertEquals("member rollback", assertThrows(IllegalStateException.class, () -> transactions.required(() ->
                    service.changeCollectionMembers(auth, add, joinConfirmation).then(Mono.error(new IllegalStateException("member rollback"))))
                    .block(DEADLINE)).getMessage());
            assertEquals(0L, countOrganizationRows("arte_article_collection_item", "tenant_id", scope.tenantId()));
            var added = service.changeCollectionMembers(auth, add, joinConfirmation).block(DEADLINE);
            assertEquals(1L, added.resultVersion());
            assertEquals(added.operationId(), service.changeCollectionMembers(auth, add, joinConfirmation).block(DEADLINE).operationId());
            var reorder = new com.arte.core.pojo.collection.CollectionMemberChange(new CommandMeta(RUN + "-reorder-members", RUN), scope,
                    collection.resource(), 1, com.arte.core.enums.collection.CollectionMemberOperation.REORDER, List.of(secondRef, firstRef));
            assertEquals(2L, service.changeCollectionMembers(auth, reorder, null).block(DEADLINE).resultVersion());
            assertEquals(another, queries.collectionMembers(auth, container, new PageQuery(1, 1)).block(DEADLINE)
                    .members().records().getFirst().resourceId());
            var remove = new com.arte.core.pojo.collection.CollectionMemberChange(new CommandMeta(RUN + "-remove-member", RUN), scope,
                    collection.resource(), 2, com.arte.core.enums.collection.CollectionMemberOperation.REMOVE, List.of(secondRef));
            assertEquals(3L, service.changeCollectionMembers(auth, remove, null).block(DEADLINE).resultVersion());
            assertEquals(1L, db.sql("SELECT acl_version FROM arte_platform_resource_access WHERE resource_key = :key")
                    .bind("key", PlatformJson.resourceKey(collection.resource())).mapValue(Long.class).one().block(DEADLINE));
            var rejoin = new com.arte.core.pojo.collection.CollectionMemberChange(new CommandMeta(RUN + "-rejoin-member", RUN), scope,
                    collection.resource(), 3, com.arte.core.enums.collection.CollectionMemberOperation.ADD, List.of(secondRef));
            assertEquals(4L, service.changeCollectionMembers(auth, rejoin, joinConfirmation).block(DEADLINE).resultVersion());
            assertEquals(1L, db.sql("""
                    SELECT COUNT(*) FROM arte_article_share_job WHERE rule_id = :rule AND article_id = :article
                      AND relation_generation = 2 AND rule_version = 2
                    """).bind("rule", collectionRule).bind("article", another).mapValue(Long.class).one().block(DEADLINE));
            var copyMeta = new CommandMeta(RUN + "-copy-collection", RUN);
            assertEquals(com.arte.article.contract.ArticleErrorCode.VERSION_CONFLICT, assertThrows(com.arte.article.contract.ArticleFailure.class,
                    () -> service.copyCollection(auth, copyMeta, container, 0, 3, "Copy", "", null, List.of(another, article)).block(DEADLINE)).code());
            assertEquals("collection copy rollback", assertThrows(IllegalStateException.class, () -> transactions.required(() ->
                    service.copyCollection(auth, copyMeta, container, 0, 4, "Copy", "", null, List.of(another, article))
                            .then(Mono.error(new IllegalStateException("collection copy rollback")))).block(DEADLINE)).getMessage());
            assertEquals(1L, countOrganizationRows("arte_article_collection", "tenant_id", scope.tenantId()));
            var copied = service.copyCollection(auth, copyMeta, container, 0, 4, "Copy", "", null, List.of(another, article)).block(DEADLINE);
            var copyTarget = new com.arte.article.contract.ArticleOrganization.Container(scope, copied.value().collection().resource());
            var copiedMembers = queries.collectionMembers(auth, copyTarget, new PageQuery(1, 10)).block(DEADLINE);
            assertEquals(1L, copiedMembers.membershipVersion());
            assertEquals(0L, copied.resultVersion());
            assertEquals(List.of(firstRef, secondRef), copiedMembers.members().records());
            assertEquals(3L, countOrganizationRows("arte_article_share_job", "rule_id", collectionRule));
            assertEquals(copied.operationId(), service.copyCollection(auth, copyMeta, container, 0, 4, "Copy", "", null,
                    List.of(another, article)).block(DEADLINE).operationId());
            var members = queries.collectionMembers(auth, container, new PageQuery(1, 1)).block(DEADLINE);
            assertEquals(4L, members.membershipVersion());
            assertEquals(2L, members.members().total());
            assertEquals(article, members.members().records().getFirst().resourceId());
            assertEquals(Map.of(another, "Another"), queries.collectionMemberTitles(auth, container, new PageQuery(2, 1)).block(DEADLINE));
            var selections = queries.sharingPreview(auth, container, 1, selfRecipient, null).block(DEADLINE).items().stream()
                    .map(item -> new com.arte.article.application.ArticleSharingService.Selection(item.articleId(), item.generation(),
                            item.articleVersion(), item.aclVersion())).toList();
            assertEquals(2, selections.size());
            var fixed = com.arte.article.contract.ArticleOrganization.ShareMode.FIXED;
            var shareMeta = new CommandMeta(RUN + "-share-fixed", RUN);
            assertEquals(com.arte.article.contract.ArticleErrorCode.VERSION_CONFLICT, assertThrows(ArticleFailure.class, () ->
                    service.createSharingRule(auth, shareMeta, container, selfRecipient, fixed, null, 3, selections, List.of()).block(DEADLINE)).code());
            assertEquals("create rule rollback", assertThrows(IllegalStateException.class, () -> transactions.required(() ->
                    service.createSharingRule(auth, shareMeta, container, selfRecipient, fixed, null, 4, selections, List.of())
                            .then(Mono.error(new IllegalStateException("create rule rollback")))).block(DEADLINE)).getMessage());
            assertEquals(0L, countOrganizationRows("arte_article_share_rule_grant", "tenant_id", scope.tenantId()));
            var shared = service.createSharingRule(auth, shareMeta, container, selfRecipient, fixed, null, 4, selections, List.of()).block(DEADLINE);
            assertEquals(0L, shared.resultVersion());
            assertTrue(shared.value().results().stream().allMatch(com.arte.article.contract.ArticleOrganization.ShareItem::shareable));
            assertEquals(2L, countOrganizationRows("arte_article_share_rule_grant", "rule_id", shared.value().rule().id()));
            assertEquals(CommandDeliveryEnum.REPLAYED,
                    service.createSharingRule(auth, shareMeta, container, selfRecipient, fixed, null, 4, selections, List.of()).block(DEADLINE).delivery());
            var autoMode = com.arte.article.contract.ArticleOrganization.ShareMode.AUTOMATIC;
            var automatic = service.createSharingRule(auth, new CommandMeta(RUN + "-share-auto", RUN), container, selfRecipient,
                    autoMode, null, 4, List.of(), List.of()).block(DEADLINE);
            assertEquals(Set.of(article, another), automatic.value().rule().exclusions().stream()
                    .map(com.arte.article.contract.ArticleOrganization.Exclusion::articleId).collect(java.util.stream.Collectors.toSet()));
            assertTrue(automatic.value().results().isEmpty());
            String automaticId = automatic.value().rule().id();
            var containerAcl = queries.shareAccess(auth, container).block(DEADLINE).aclVersion();
            var noChangeMeta = new CommandMeta(RUN + "-share-auto-no-change", RUN);
            assertEquals(0L, service.updateSharingRule(auth, noChangeMeta, container, automaticId, 0, autoMode, null).block(DEADLINE).resultVersion());
            assertEquals(containerAcl, queries.shareAccess(auth, container).block(DEADLINE).aclVersion());
            db.sql("""
                    INSERT INTO arte_article_share_rule_exclusion (rule_id, article_id, subject_id)
                    VALUES (:rule, 'missing-article', '')
                    """).bind("rule", automaticId).then().block(DEADLINE);
            var changeExclusion = new CommandMeta(RUN + "-replace-share-exclusions", RUN);
            var requestedExclusions = List.of(new com.arte.article.contract.ArticleOrganization.Exclusion(another, null));
            assertEquals("update rule rollback", assertThrows(IllegalStateException.class, () -> transactions.required(() ->
                    service.updateSharingRule(auth, changeExclusion, container, automaticId, 0, autoMode, requestedExclusions)
                            .then(Mono.error(new IllegalStateException("update rule rollback")))).block(DEADLINE)).getMessage());
            assertEquals(containerAcl, queries.shareAccess(auth, container).block(DEADLINE).aclVersion());
            var changedRule = service.updateSharingRule(auth, changeExclusion, container, automaticId, 0, autoMode, requestedExclusions).block(DEADLINE);
            assertEquals(1L, changedRule.resultVersion());
            assertEquals(requestedExclusions, changedRule.value().rule().exclusions());
            assertEquals(2L, countOrganizationRows("arte_article_share_rule_exclusion", "rule_id", automaticId));
            assertEquals(CommandDeliveryEnum.REPLAYED,
                    service.updateSharingRule(auth, changeExclusion, container, automaticId, 0, autoMode, requestedExclusions).block(DEADLINE).delivery());
            assertEquals(com.arte.article.contract.ArticleErrorCode.VERSION_CONFLICT, assertThrows(ArticleFailure.class, () ->
                    service.updateSharingRule(auth, new CommandMeta(RUN + "-stale-share-rule", RUN), container, automaticId, 0, fixed, null)
                            .block(DEADLINE)).code());
            var revokeMode = com.arte.article.contract.ArticleOrganization.ShareMode.REVOKED;
            var retireMeta = new CommandMeta(RUN + "-revoke-share-rule", RUN);
            currentWorkspaceState.bind("state", WorkspaceStateEnum.ARCHIVED.getValue()).then().block(DEADLINE);
            var retired = service.updateSharingRule(auth, retireMeta, container, automaticId, 1, revokeMode, null).block(DEADLINE);
            assertEquals(2L, retired.resultVersion());
            assertEquals(revokeMode, retired.value().rule().mode());
            assertEquals(CommandDeliveryEnum.REPLAYED,
                    service.updateSharingRule(auth, retireMeta, container, automaticId, 1, revokeMode, null).block(DEADLINE).delivery());
            assertTrue(queries.sharingRules(auth, container).block(DEADLINE).stream().noneMatch(item -> item.id().equals(automaticId)));
            currentWorkspaceState.bind("state", WorkspaceStateEnum.ACTIVE.getValue()).then().block(DEADLINE);
            var retryMeta = new CommandMeta(RUN + "-retry-auto-sharing", RUN);
            assertThrows(IllegalArgumentException.class, () -> service.retrySharingRule(auth, retryMeta, container, automaticId, 2, another)
                    .block(DEADLINE));
            assertEquals(com.arte.article.contract.ArticleErrorCode.VERSION_CONFLICT, assertThrows(ArticleFailure.class, () ->
                    service.retrySharingRule(auth, retryMeta, container, collectionRule, 1, another).block(DEADLINE)).code());
            assertEquals("retry rule rollback", assertThrows(IllegalStateException.class, () -> transactions.required(() ->
                    service.retrySharingRule(auth, retryMeta, container, collectionRule, 2, another)
                            .then(Mono.error(new IllegalStateException("retry rule rollback")))).block(DEADLINE)).getMessage());
            assertEquals(3L, countOrganizationRows("arte_article_share_job", "rule_id", collectionRule));
            var retried = service.retrySharingRule(auth, retryMeta, container, collectionRule, 2, another).block(DEADLINE);
            assertEquals(2L, retried.resultVersion());
            assertEquals(retried.operationId(), service.retrySharingRule(auth, retryMeta, container, collectionRule, 2, another)
                    .block(DEADLINE).operationId());
            assertEquals(4L, countOrganizationRows("arte_article_share_job", "rule_id", collectionRule));
            var workerRule = service.createSharingRule(auth, new CommandMeta(RUN + "-worker-share", RUN), container, selfRecipient,
                    autoMode, null, 4, List.of(), List.of()).block(DEADLINE).value().rule();
            var enabledWorkerRule = service.updateSharingRule(auth, new CommandMeta(RUN + "-worker-share-enable", RUN),
                    container, workerRule.id(), 0, autoMode, List.of()).block(DEADLINE).value().rule();
            service.retrySharingRule(auth, new CommandMeta(RUN + "-worker-share-queue", RUN), container,
                    enabledWorkerRule.id(), 1, another).block(DEADLINE);
            Mono.when(service.processPendingSharing(), service.processPendingSharing()).block(FIXTURE_DEADLINE);
            assertEquals("SHARED", queries.sharingRuleStatus(auth, scope, enabledWorkerRule.id()).block(DEADLINE).attempts().getFirst().state());
            assertEquals(1L, countOrganizationRows("arte_article_share_rule_grant", "rule_id", enabledWorkerRule.id()));
            assertEquals(1, db.sql("SELECT attempts FROM arte_article_share_job WHERE rule_id = :rule")
                    .bind("rule", enabledWorkerRule.id()).mapValue(Integer.class).one().block(DEADLINE));
            assertTrue(queries.sharingRuleStatus(auth, scope, collectionRule).block(DEADLINE).attempts().stream()
                    .anyMatch(job -> "SKIPPED".equals(job.state()) && "SOURCE_CHANGED".equals(job.reason())));
            var rootMove = new CommandMeta(RUN + "-move-to-root", RUN);
            assertEquals("position rollback", assertThrows(IllegalStateException.class, () -> transactions.required(() ->
                    service.changePosition(auth, rootMove, target, 2, 3, null, 5, false, null, null)
                            .then(Mono.error(new IllegalStateException("position rollback")))).block(DEADLINE)).getMessage());
            assertEquals(folder, queries.position(auth, target).block(DEADLINE).folderId());
            var moved = service.changePosition(auth, rootMove, target, 2, 3, null, 5, false, null, null).block(DEADLINE);
            assertEquals(new com.arte.article.contract.ArticleOrganization.Position(article, null, 5, 4), moved.value());
            assertEquals(3L, db.sql("SELECT source_version FROM arte_article_search_work WHERE kind = 'PRIVATE' AND resource_id = :id")
                    .bind("id", article).mapValue(Long.class).one().block(DEADLINE));
            assertEquals(1L, db.sql("SELECT acl_version FROM arte_platform_resource_access WHERE resource_key = :key")
                    .bind("key", folderKey).mapValue(Long.class).one().block(DEADLINE));
            var placement = new com.arte.article.contract.ArticleOrganization.DropPlacement(scope,
                    com.arte.article.contract.ArticleOrganization.DropSide.INSIDE, null);
            var moveBack = new CommandMeta(RUN + "-move-to-folder", RUN);
            assertEquals(com.arte.article.contract.ArticleErrorCode.VERSION_CONFLICT, assertThrows(com.arte.article.contract.ArticleFailure.class,
                    () -> service.changePosition(auth, moveBack, target, 3, 4, folder, 0, false, null, placement).block(DEADLINE)).code());
            var joinedFolder = service.changePosition(auth, moveBack, target, 3, 4, folder, 0, false, confirmation, placement).block(DEADLINE);
            assertEquals(folder, joinedFolder.value().folderId());
            assertEquals(5L, joinedFolder.resultVersion());
            assertEquals(CommandDeliveryEnum.REPLAYED, service.changePosition(auth, moveBack, target, 3, 4, folder, 0, false,
                    confirmation, placement).block(DEADLINE).delivery());
            assertEquals(1L, db.sql("""
                    SELECT COUNT(*) FROM arte_article_share_job WHERE rule_id = :rule AND article_id = :article AND relation_generation = 2
                    """).bind("rule", rule).bind("article", article).mapValue(Long.class).one().block(DEADLINE));
            var reordered = service.changePosition(auth, new CommandMeta(RUN + "-reorder-article", RUN), target, 4, 5,
                    null, 10, true, null, null).block(DEADLINE);
            assertEquals(new com.arte.article.contract.ArticleOrganization.Position(article, folder, 10, 6), reordered.value());
            assertEquals(4L, db.sql("SELECT version FROM arte_article_document WHERE id = :id").bind("id", article).mapValue(Long.class).one().block(DEADLINE));
            var batchMeta = new CommandMeta(RUN + "-batch-move", RUN);
            var firstMove = new com.arte.article.application.ArticleOrganizationService.MoveItem(article, 4, 6);
            var staleMove = new com.arte.article.application.ArticleOrganizationService.MoveItem(another, 1, 1);
            assertEquals(com.arte.article.contract.ArticleErrorCode.VERSION_CONFLICT, assertThrows(com.arte.article.contract.ArticleFailure.class,
                    () -> service.moveArticles(auth, batchMeta, scope, List.of(firstMove, staleMove), folder, confirmation).block(DEADLINE)).code());
            assertEquals(reordered.value(), queries.position(auth, target).block(DEADLINE));
            var anotherTarget = new ArticleWriting.Target(scope, another);
            assertNull(queries.position(auth, anotherTarget).block(DEADLINE).folderId());
            var secondMove = new com.arte.article.application.ArticleOrganizationService.MoveItem(another, 1, 0);
            var movedBatch = service.moveArticles(auth, batchMeta, scope, List.of(firstMove, secondMove), folder, confirmation).block(DEADLINE);
            assertEquals(List.of(new com.arte.article.contract.ArticleOrganization.Position(article, folder, 0, 7),
                    new com.arte.article.contract.ArticleOrganization.Position(another, folder, 0, 1)), movedBatch.value().items());
            assertEquals(0L, movedBatch.resultVersion());
            assertEquals(CommandDeliveryEnum.REPLAYED, service.moveArticles(auth, batchMeta, scope, List.of(firstMove, secondMove), folder,
                    confirmation).block(DEADLINE).delivery());
            var childKeys = List.of(article, another).stream().map(id -> com.arte.core.application.platform.DefaultCommandExecutor.digest(
                    List.of(movedBatch.operationId(), id))).toList();
            assertEquals(2L, db.sql("""
                    SELECT COUNT(*) FROM arte_platform_command WHERE tenant_id = :tenant AND command_type = 'article:move'
                      AND operation_key IN (:keys)
                    """).bind("tenant", scope.tenantId()).bind("keys", childKeys).mapValue(Long.class).one().block(DEADLINE));
            var tagMeta = new CommandMeta(RUN + "-legacy-tags", RUN);
            var tags = List.of(" Beta ", "alpha", "beta");
            var savedTags = service.setTags(auth, tagMeta, target, 4, tags).block(DEADLINE);
            assertEquals(List.of("alpha", "Beta"), savedTags.value().names());
            assertEquals(5L, savedTags.resultVersion());
            assertEquals(savedTags.value(), queries.tags(auth, target).block(DEADLINE));
            assertEquals(CommandDeliveryEnum.REPLAYED, service.setTags(auth, tagMeta, target, 4, tags).block(DEADLINE).delivery());
            assertEquals(savedTags.value(), service.setTags(auth, new CommandMeta(RUN + "-legacy-tags-no-change", RUN), target, 5,
                    List.of("ALPHA", "BETA")).block(DEADLINE).value());
            assertEquals("tag rollback", assertThrows(IllegalStateException.class, () -> transactions.required(() ->
                    service.setTags(auth, new CommandMeta(RUN + "-legacy-tags-rollback", RUN), target, 5, List.of())
                            .then(Mono.error(new IllegalStateException("tag rollback")))).block(DEADLINE)).getMessage());
            assertEquals(savedTags.value(), queries.tags(auth, target).block(DEADLINE));
            assertEquals(5L, db.sql("SELECT source_version FROM arte_article_search_work WHERE kind = 'PRIVATE' AND resource_id = :id")
                    .bind("id", article).mapValue(Long.class).one().block(DEADLINE));
            db.sql("DELETE FROM arte_platform_resource_grant WHERE resource_key = :key").bind("key", folderKey).then().block(DEADLINE);
            assertEquals(new com.arte.article.contract.ArticleOrganization.Position(article, null, 0, 7), queries.position(auth, target).block(DEADLINE));
            assertEquals(PlatformErrorCodeEnum.ACCESS_DENIED, assertThrows(PlatformException.class,
                    () -> service.moveArticles(auth, batchMeta, scope, List.of(firstMove, secondMove), folder, confirmation).block(DEADLINE)).getCode());
            assertEquals(List.of(), queries.trashed(auth, scope, new PageQuery(1, 1)).block(DEADLINE));
            var orderedTrash = java.util.stream.Stream.of(article, another).sorted().toList();
            String publication = RUN + "-trashed-publication";
            scopeSql(scope, """
                    INSERT INTO arte_article_delivery (id, tenant_id, workspace_id, source_kind, source_id, kind, state, mode,
                        mode_epoch, version, content_generation, credential_generation, label, owner_id, published_at, updated_at)
                    VALUES (:id, :tenant, :workspace, 'article', :article, 'PUBLICATION', 'ACTIVE', 'FIXED', 1, 2, 1, 3,
                        '', :subject, UTC_TIMESTAMP(6), UTC_TIMESTAMP(6))
                    """).bind("id", publication).bind("article", article).bind("subject", subject).then().then(scopeSql(scope, """
                            INSERT INTO arte_article_delivery_item (tenant_id, workspace_id, delivery_id, content_generation, article_id,
                                revision_no, position_no, revoked)
                            VALUES (:tenant, :workspace, :id, 1, :article, 1, 0, FALSE)
                            """).bind("id", publication).bind("article", article).then()).block(DEADLINE);
            var trashMeta = new CommandMeta(RUN + "-trash-articles", RUN);
            long secondVersion = queries.get(auth, anotherTarget).block(DEADLINE).article().articleVersion();
            var firstTrash = new com.arte.article.application.ArticleCollaborationService.TrashItem(article, 5);
            var staleTrash = new com.arte.article.application.ArticleCollaborationService.TrashItem(another, secondVersion + 1);
            assertEquals(com.arte.article.contract.ArticleErrorCode.VERSION_CONFLICT, assertThrows(com.arte.article.contract.ArticleFailure.class,
                    () -> service.trashArticles(auth, trashMeta, scope, List.of(firstTrash, staleTrash)).block(DEADLINE)).code());
            assertEquals(List.of(), queries.trashed(auth, scope, new PageQuery(1, 10)).block(DEADLINE));
            assertEquals("ACTIVE", db.sql("SELECT state FROM arte_article_delivery WHERE id = :id").bind("id", publication).mapValue(String.class).one().block(DEADLINE));
            assertEquals(Boolean.FALSE, db.sql("SELECT revoked FROM arte_article_delivery_item WHERE delivery_id = :id")
                    .bind("id", publication).mapValue(Boolean.class).one().block(DEADLINE));

            var selectedTrash = List.of(firstTrash, new com.arte.article.application.ArticleCollaborationService.TrashItem(another, secondVersion));
            var discarded = service.trashArticles(auth, trashMeta, scope, selectedTrash).block(DEADLINE);
            assertEquals(List.of(article, another), discarded.value().articles().stream().map(value -> value.target().articleId()).toList());
            assertEquals(List.of(6L, secondVersion + 1), discarded.value().articles().stream().map(value -> value.articleVersion()).toList());
            assertEquals(CommandDeliveryEnum.REPLAYED, service.trashArticles(auth, trashMeta, scope, selectedTrash).block(DEADLINE).delivery());
            assertEquals("REVOKED", db.sql("SELECT state FROM arte_article_delivery WHERE id = :id").bind("id", publication).mapValue(String.class).one().block(DEADLINE));
            assertEquals(4L, db.sql("SELECT credential_generation FROM arte_article_delivery WHERE id = :id")
                    .bind("id", publication).mapValue(Long.class).one().block(DEADLINE));
            assertEquals(Boolean.TRUE, db.sql("SELECT revoked FROM arte_article_delivery_item WHERE delivery_id = :id")
                    .bind("id", publication).mapValue(Boolean.class).one().block(DEADLINE));
            assertEquals(3L, db.sql("SELECT source_version FROM arte_article_search_work WHERE kind = 'PUBLIC' AND resource_id = :id")
                    .bind("id", publication).mapValue(Long.class).one().block(DEADLINE));
            assertEquals(4L, countOrganizationRows("arte_platform_audit", "operation_id", discarded.operationId()));
            assertEquals(orderedTrash.getFirst(), queries.trashed(auth, scope, new PageQuery(1, 1)).block(DEADLINE).getFirst().articleId());
            assertEquals(orderedTrash.getLast(), queries.trashed(auth, scope, new PageQuery(2, 1)).block(DEADLINE).getFirst().articleId());
            assertEquals(List.of(), queries.trashed(auth, new Scope(RUN + "-foreign-tenant", scope.workspaceId()), new PageQuery(1, 1)).block(DEADLINE));

            var restoreMeta = new CommandMeta(RUN + "-restore-trashed-article", RUN);
            var existingRules = DefaultWorkspacePolicies.conservativePersonalDefaults().personalTenant(scope.tenantId()).rules();
            var creationTypes = new java.util.HashSet<>(existingRules.allowedCreationTypes());
            creationTypes.add(folderType);
            var destinationRules = json.write(new PolicyRules(creationTypes, existingRules.extraCreationRoles(), existingRules.guestAiAllowed(),
                    existingRules.personalCredentialsAllowed(), existingRules.allowedProtocols(), existingRules.allowedProviders(),
                    existingRules.allowedDestinations(), existingRules.exportTypes(), existingRules.egressTypes(), existingRules.shareTargetKinds()));
            db.sql("UPDATE arte_platform_tenant_policy SET rules = :rules WHERE tenant_id = :tenant")
                    .bind("rules", destinationRules).bind("tenant", scope.tenantId()).then()
                    .then(scopeSql(scope, "UPDATE arte_platform_workspace_policy SET rules = :rules WHERE tenant_id = :tenant AND workspace_id = :workspace")
                            .bind("rules", destinationRules).then()).block(DEADLINE);
            var destination = service.createFolder(auth, new CommandMeta(RUN + "-restore-destination", RUN), scope,
                    "Restored articles", null, 1).block(DEADLINE).value();
            long beforeRestoreGeneration = db.sql("SELECT generation FROM arte_article_folder_membership WHERE article_id = :id")
                    .bind("id", article).mapValue(Long.class).one().block(DEADLINE);
            assertEquals("restore rollback", assertThrows(IllegalStateException.class, () -> transactions.required(() ->
                    service.restoreArticle(auth, restoreMeta, target, 6, destination.id())
                            .then(Mono.error(new IllegalStateException("restore rollback")))).block(DEADLINE)).getMessage());
            assertEquals(List.of(orderedTrash.getFirst(), orderedTrash.getLast()), queries.trashed(auth, scope, new PageQuery(1, 10))
                    .block(DEADLINE).stream().map(ArticleWriting.Summary::articleId).toList());
            var restored = service.restoreArticle(auth, restoreMeta, target, 6, destination.id()).block(DEADLINE);
            assertEquals("ACTIVE", restored.value().state());
            assertEquals(7L, restored.resultVersion());
            assertEquals(new com.arte.article.contract.ArticleOrganization.Position(article, destination.id(), 0, 8),
                    queries.position(auth, target).block(DEADLINE));
            assertEquals(beforeRestoreGeneration + 1, db.sql("SELECT generation FROM arte_article_folder_membership WHERE article_id = :id")
                    .bind("id", article).mapValue(Long.class).one().block(DEADLINE));
            assertEquals(1L, db.sql("SELECT version FROM arte_article_folder WHERE id = :id").bind("id", destination.id()).mapValue(Long.class).one().block(DEADLINE));
            assertEquals("REVOKED", db.sql("SELECT state FROM arte_article_delivery WHERE id = :id").bind("id", publication).mapValue(String.class).one().block(DEADLINE));
            assertEquals(Boolean.TRUE, db.sql("SELECT revoked FROM arte_article_delivery_item WHERE delivery_id = :id")
                    .bind("id", publication).mapValue(Boolean.class).one().block(DEADLINE));
            assertEquals(CommandDeliveryEnum.REPLAYED, service.restoreArticle(auth, restoreMeta, target, 6, destination.id()).block(DEADLINE).delivery());
            db.sql("DELETE FROM arte_platform_resource_grant WHERE resource_key = :key").bind("key", key).then().block(DEADLINE);
            assertEquals(PlatformErrorCodeEnum.ACCESS_DENIED, assertThrows(PlatformException.class,
                    () -> service.trashArticles(auth, trashMeta, scope, selectedTrash).block(DEADLINE)).getCode());
            assertEquals(PlatformErrorCodeEnum.ACCESS_DENIED, assertThrows(PlatformException.class,
                    () -> service.restoreArticle(auth, restoreMeta, target, 6, destination.id()).block(DEADLINE)).getCode());
            assertEquals(List.of(another), queries.trashed(auth, scope, new PageQuery(1, 1)).block(DEADLINE).stream()
                    .map(ArticleWriting.Summary::articleId).toList());
            assertEquals(List.of(), queries.trashed(auth, scope, new PageQuery(2, 1)).block(DEADLINE));
            scopeSql(scope, """
                    UPDATE arte_article_document SET state = 'ACTIVE', deleted_at = NULL WHERE tenant_id = :tenant AND workspace_id = :workspace
                      AND id IN (:ids)
                    """).bind("ids", orderedTrash).then().block(DEADLINE);
            assertEquals(com.arte.article.contract.ArticleErrorCode.NOT_FOUND, assertThrows(com.arte.article.contract.ArticleFailure.class,
                    () -> queries.position(auth, target).block(DEADLINE)).code());
            assertEquals(com.arte.article.contract.ArticleErrorCode.NOT_FOUND, assertThrows(com.arte.article.contract.ArticleFailure.class,
                    () -> queries.tags(auth, target).block(DEADLINE)).code());
            var remaining = queries.collectionMembers(auth, container, new PageQuery(1, 1)).block(DEADLINE);
            assertEquals(4L, remaining.membershipVersion());
            assertEquals(1L, remaining.members().total());
            assertEquals(another, remaining.members().records().getFirst().resourceId());
            assertEquals(Map.of(another, "Another"), queries.collectionMemberTitles(auth, container, new PageQuery(1, 10)).block(DEADLINE));
            assertEquals(PlatformErrorCodeEnum.ACCESS_DENIED, assertThrows(PlatformException.class,
                    () -> service.copyCollection(auth, copyMeta, container, 0, 4, "Copy", "", null, List.of(another, article))
                            .block(DEADLINE)).getCode());
            assertEquals(com.arte.article.contract.ArticleErrorCode.NOT_FOUND, assertThrows(com.arte.article.contract.ArticleFailure.class,
                    () -> queries.threads(auth, target, new PageQuery(1, 20), null).block(DEADLINE)).code());
            assertEquals(PlatformErrorCodeEnum.ACCESS_DENIED, assertThrows(PlatformException.class, () -> service.create(auth, command).block(DEADLINE)).getCode());
        } finally {
            db.sql("""
                    DELETE FROM arte_platform_resource_grant WHERE resource_key IN
                        (SELECT resource_key FROM arte_platform_resource_access WHERE tenant_id = :tenant)
                    """).bind("tenant", scope.tenantId()).then()
                    .then(db.sql("""
                            DELETE exclusion FROM arte_article_share_rule_exclusion exclusion
                            JOIN arte_article_share_rule r ON r.id = exclusion.rule_id WHERE r.tenant_id = :tenant
                            """).bind("tenant", scope.tenantId()).then())
                    .thenMany(Flux.fromIterable(List.of("arte_platform_resource_access", "arte_article_delivery_item", "arte_article_delivery",
                            "arte_article_comment", "arte_article_comment_thread",
                            "arte_article_share_job", "arte_article_share_rule_grant", "arte_article_share_rule",
                            "arte_article_collection_item", "arte_article_collection",
                            "arte_article_notice", "arte_article_search_work", "arte_article_document_tag", "arte_article_tag", "arte_article_folder_membership",
                            "arte_article_location", "arte_article_revision",
                            "arte_article_document", "arte_article_folder"))
                           .concatMap(table -> db.sql("DELETE FROM " + table + " WHERE tenant_id = :tenant").bind("tenant", scope.tenantId()).then()))
                    .then(purgeWorkspaceTenant(scope.tenantId(), subject)).block(FIXTURE_DEADLINE);
        }
    }

    @Test
    void reactiveAttachmentPasteChecksBothSpacesAndCopiesBytesAtomically() {
        var clock = Clock.systemUTC();
        var json = new PlatformJson();
        var provider = new RbacIdentityProvider(null, null, null,
                new PlatformIdentityProperties(true, 0L, List.of()), List::of, clock);
        var identity = new R2dbcRbacIdentityService(db, transactions, provider);
        var receipts = new R2dbcCommandReceiptStore(db, transactions, json);
        var service = new R2dbcArticleRevisionCommands(db, transactions, identity, receipts, json, () -> UUID.randomUUID().toString(),
                context.getBean(PublicOutboxStore.class), new ArticleDocumentCodec(ArticleContentLimits.defaults()), clock,
                true, true, false, false, false, false, false,
                new StaticListableBeanFactory().getBeanProvider(com.arte.article.spi.ArticlePrivateObjectStore.class));
        var queries = new R2dbcArticleWritingQueries(db, transactions, identity, receipts, service, json, false);
        var auth = authentication(actorCreatedAt, "user:list");
        String subject = transactions.required(() -> identity.requireCurrentActor(auth)).block(DEADLINE).actor().principal().subjectId();
        String tenant = RUN + "-paste-tenant";
        var source = new Scope(tenant, RUN + "-paste-source");
        var destination = new Scope(tenant, RUN + "-paste-destination");
        var local = new ArticleContracts.DocumentInput(ArticleContracts.SCHEMA_VERSION,
                "{\"type\":\"doc\",\"content\":[{\"type\":\"paragraph\",\"attrs\":{\"nodeId\":\"p1\"}}]}");
        var attachmentType = com.arte.core.constant.platform.PlatformResourceTypes.ARTICLE_ATTACHMENT;
        byte[] inline = {1, 2, 3};
        byte[] chunked = new byte[com.arte.article.application.ArticleAttachmentService.INLINE_BYTES + 1];
        chunked[chunked.length - 1] = 4;
        try {
            var rules = json.write(new PolicyRules(Set.of(com.arte.core.constant.platform.PlatformResourceTypes.ARTICLE,
                    com.arte.core.constant.platform.PlatformResourceTypes.ARTICLE_ATTACHMENT), Map.of(), false, false,
                    Set.of(), Set.of(), Set.of(), Set.of(), Set.of(), Set.of()));
            seedWorkspaceTenant(tenant, subject, json)
                    .then(seedDirectoryWorkspace(source, subject, json, actorCreatedAt))
                    .then(seedDirectoryWorkspace(destination, subject, json, actorCreatedAt))
                    .then(db.sql("UPDATE arte_platform_tenant_policy SET rules = :rules WHERE tenant_id = :tenant")
                            .bind("rules", rules).bind("tenant", tenant).then())
                    .then(db.sql("UPDATE arte_platform_workspace_policy SET rules = :rules WHERE tenant_id = :tenant")
                            .bind("rules", rules).bind("tenant", tenant).then()).block(FIXTURE_DEADLINE);
            var from = new ArticleWriting.Target(source, service.create(auth, new ArticleContracts.Create(
                    new CommandMeta(RUN + "-paste-source-article", RUN), source, null, "Source", local)).block(DEADLINE).value().articleId());
            var target = new ArticleWriting.Target(destination, service.create(auth, new ArticleContracts.Create(
                    new CommandMeta(RUN + "-paste-target-article", RUN), destination, null, "Destination", local)).block(DEADLINE).value().articleId());
            var attachmentIds = new java.util.ArrayList<String>();
            for (byte[] payload : List.of(inline, chunked)) {
                var action = new CommandMeta(RUN + "-paste-upload-" + payload.length, RUN);
                var ticket = service.createAttachmentTicket(auth, action, source, "fixture.bin", "application/octet-stream", payload.length,
                        ContentDigests.sha256(payload)).block(DEADLINE).value();
                service.completeAttachment(auth, action, source, ticket.id(), new java.io.ByteArrayInputStream(payload), payload.length)
                        .block(FIXTURE_DEADLINE);
                attachmentIds.add(ticket.id());
            }
            String small = attachmentIds.getFirst();
            String large = attachmentIds.getLast();
            var meta = new CommandMeta(RUN + "-paste-copy", RUN);
            var same = service.copyAttachmentsForPaste(auth, meta, source, from, List.of(small, small)).block(DEADLINE);
            assertEquals(Set.of(small), same.attachments().keySet());
            assertEquals(small, same.attachments().get(small).id());
            assertEquals("paste rollback", assertThrows(IllegalStateException.class, () -> transactions.required(() ->
                    service.copyAttachmentsForPaste(auth, meta, source, target, List.of(small))
                            .then(Mono.error(new IllegalStateException("paste rollback")))).block(DEADLINE)).getMessage());
            assertEquals(2L, countOrganizationRows("arte_article_attachment", "tenant_id", tenant));

            var copied = service.copyAttachmentsForPaste(auth, meta, source, target, attachmentIds).block(FIXTURE_DEADLINE);
            var smallCopy = copied.attachments().get(small).id();
            var largeCopy = copied.attachments().get(large).id();
            assertNotEquals(small, smallCopy);
            assertNotEquals(large, largeCopy);
            assertArrayEquals(inline, queries.attachmentDownload(auth, destination, smallCopy, null, null, null).block(DEADLINE)
                    .bytes().apply(0L, 3L).blockLast(DEADLINE));
            assertArrayEquals(new byte[]{4}, queries.attachmentDownload(auth, destination, largeCopy, null, null, null).block(DEADLINE)
                    .bytes().apply(chunked.length - 1L, 1L).blockLast(DEADLINE));
            assertEquals(smallCopy, service.copyAttachmentsForPaste(auth, meta, source, target, List.of(small))
                    .block(DEADLINE).attachments().get(small).id());
            assertEquals(4L, countOrganizationRows("arte_article_attachment", "tenant_id", tenant));
            String key = PlatformJson.resourceKey(new ResourceRef(tenant, attachmentType, small));
            assertTrue(db.sql("""
                            DELETE FROM arte_platform_resource_grant WHERE resource_key = :key
                            AND JSON_UNQUOTE(JSON_EXTRACT(payload, '$.action')) = :action
                            """).bind("key", key).bind("action", com.arte.core.constant.platform.PlatformActions.ARTICLE_ATTACHMENT_READ.value())
                    .fetch().rowsUpdated().block(DEADLINE) > 0);
            assertThrows(PlatformException.class, () ->
                    service.copyAttachmentsForPaste(auth, meta, source, target, List.of(small)).block(DEADLINE));
            assertEquals(4L, countOrganizationRows("arte_article_attachment", "tenant_id", tenant));
        } finally {
            db.sql("DELETE FROM arte_platform_resource_grant WHERE resource_key IN (SELECT resource_key FROM arte_platform_resource_access WHERE tenant_id = :tenant)")
                    .bind("tenant", tenant).then().then(db.sql("""
                            DELETE FROM arte_article_attachment_part WHERE attachment_id IN
                                (SELECT id FROM arte_article_attachment WHERE tenant_id = :tenant)
                            """).bind("tenant", tenant).then())
                    .thenMany(Flux.fromIterable(List.of("arte_platform_resource_access", "arte_article_attachment",
                                    "arte_article_folder_membership", "arte_article_location", "arte_article_revision", "arte_article_document"))
                            .concatMap(table -> db.sql("DELETE FROM " + table + " WHERE tenant_id = :tenant").bind("tenant", tenant).then()))
                    .then(purgeWorkspaceTenant(tenant, subject)).block(FIXTURE_DEADLINE);
        }
    }

    @Test
    void reactiveRemoteImageRequiresCurrentPoliciesAndCommitsPrivateAttachment() {
        var clock = Clock.systemUTC();
        var json = new PlatformJson();
        var provider = new RbacIdentityProvider(null, null, null,
                new PlatformIdentityProperties(true, 0L, List.of()), List::of, clock);
        var identity = new R2dbcRbacIdentityService(db, transactions, provider);
        var receipts = new R2dbcCommandReceiptStore(db, transactions, json);
        var service = new R2dbcArticleRevisionCommands(db, transactions, identity, receipts, json, () -> UUID.randomUUID().toString(),
                context.getBean(PublicOutboxStore.class), new ArticleDocumentCodec(ArticleContentLimits.defaults()), clock,
                true, true, false, false, false, false, false,
                new StaticListableBeanFactory().getBeanProvider(com.arte.article.spi.ArticlePrivateObjectStore.class));
        var auth = authentication(actorCreatedAt, "user:list");
        String subject = transactions.required(() -> identity.requireCurrentActor(auth)).block(DEADLINE).actor().principal().subjectId();
        var scope = new Scope(RUN + "-remote-image-tenant", RUN + "-remote-image-space");
        var meta = new CommandMeta(RUN + "-remote-image", RUN);
        String url = "https://images.fixture/photo.png";
        var hosts = Set.of("images.fixture", "redirect.fixture");
        var png = java.util.Base64.getDecoder().decode(
                "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+jH1sAAAAASUVORK5CYII=");
        try {
            seedRenameWorkspace(scope, subject, json).block(FIXTURE_DEADLINE);
            assertEquals(com.arte.article.contract.ArticleErrorCode.REMOTE_IMAGE_ATTACHMENT_DENIED,
                    assertThrows(ArticleFailure.class, () -> service.remoteImageHosts(auth, scope).block(DEADLINE)).code());
            var attachmentType = com.arte.core.constant.platform.PlatformResourceTypes.ARTICLE_ATTACHMENT;
            var articleType = com.arte.core.constant.platform.PlatformResourceTypes.ARTICLE;
            var noEgress = new PolicyRules(Set.of(attachmentType), Map.of(), false, false, Set.of(), Set.of(), Set.of(),
                    Set.of(), Set.of(), Set.of());
            var egress = new PolicyRules(Set.of(attachmentType), Map.of(), false, false, Set.of(), Set.of(), Set.of(),
                    Set.of(), Set.of(articleType), Set.of());
            var tenantPolicy = db.sql("UPDATE arte_platform_tenant_policy SET rules = :rules WHERE tenant_id = :tenant")
                    .bind("tenant", scope.tenantId());
            var workspacePolicy = db.sql("""
                            UPDATE arte_platform_workspace_policy SET rules = :rules WHERE tenant_id = :tenant AND workspace_id = :space
                            """).bind("tenant", scope.tenantId()).bind("space", scope.workspaceId());
            tenantPolicy.bind("rules", json.write(egress)).then().then(workspacePolicy.bind("rules", json.write(noEgress)).then()).block(DEADLINE);
            assertEquals(com.arte.article.contract.ArticleErrorCode.REMOTE_IMAGE_EGRESS_DENIED,
                    assertThrows(ArticleFailure.class, () -> service.remoteImageHosts(auth, scope).block(DEADLINE)).code());
            workspacePolicy.bind("rules", json.write(egress)).then().block(DEADLINE);
            var unapproved = service.remoteImageHosts(auth, scope).block(DEADLINE);
            assertEquals(Set.of(), unapproved);
            try (var downloader = new com.arte.article.infrastructure.ArticleRemoteImages()) {
                assertEquals(com.arte.article.contract.ArticleErrorCode.REMOTE_IMAGE_HOST_DENIED,
                        assertThrows(ArticleFailure.class, () -> downloader.fetch(url, unapproved)).code());
            }
            db.sql("""
                            INSERT INTO arte_article_delivery_policy (policy_kind, tenant_id, workspace_id, version, rules_json)
                            VALUES ('TENANT', :tenant, '', 1, :rule), ('WORKSPACE', :tenant, :space, 1, :rule)
                            """).bind("tenant", scope.tenantId()).bind("space", scope.workspaceId())
                    .bind("rule", json.write(new Rule(1, false, hosts))).then().block(DEADLINE);
            assertEquals(hosts, service.remoteImageHosts(auth, scope).block(DEADLINE));
            db.sql("""
                            UPDATE arte_article_delivery_policy SET version = 2, rules_json = :rule
                            WHERE policy_kind = 'WORKSPACE' AND tenant_id = :tenant AND workspace_id = :space
                            """).bind("tenant", scope.tenantId()).bind("space", scope.workspaceId())
                    .bind("rule", json.write(new Rule(2, false, Set.of("images.fixture")))).then().block(DEADLINE);
            var stale = new com.arte.article.infrastructure.ArticleRemoteImages.Image("image/png", png, hosts);
            assertEquals(com.arte.article.contract.ArticleErrorCode.REMOTE_IMAGE_HOST_DENIED,
                    assertThrows(ArticleFailure.class, () -> service.importRemoteImage(auth, meta, scope, url, stale).block(DEADLINE)).code());
            var current = new com.arte.article.infrastructure.ArticleRemoteImages.Image("image/png", png, Set.of("images.fixture"));
            assertEquals("import rollback", assertThrows(IllegalStateException.class, () -> transactions.required(() ->
                    service.importRemoteImage(auth, meta, scope, url, current)
                            .then(Mono.error(new IllegalStateException("import rollback")))).block(DEADLINE)).getMessage());
            assertEquals(0L, countOrganizationRows("arte_article_attachment", "tenant_id", scope.tenantId()));
            assertEquals(0L, countOrganizationRows("arte_platform_command", "tenant_id", scope.tenantId()));
            var accepted = service.importRemoteImage(auth, meta, scope, url, current).block(DEADLINE);
            assertEquals("READY", accepted.value().state());
            assertEquals(ContentDigests.sha256(png), accepted.value().digest());
            assertArrayEquals(png, db.sql("SELECT payload FROM arte_article_attachment WHERE id = :id")
                    .bind("id", accepted.value().id()).mapValue(byte[].class).one().block(DEADLINE));
            assertEquals(CommandDeliveryEnum.REPLAYED, service.importRemoteImage(auth, meta, scope, url, current).block(DEADLINE).delivery());
            assertEquals(PlatformErrorCodeEnum.IDEMPOTENCY_CONFLICT, assertThrows(PlatformException.class, () ->
                    service.importRemoteImage(auth, meta, scope, url + "?other=1", current).block(DEADLINE)).getCode());
            assertEquals(List.of("article:attachment:complete", "article:attachment:remote", "article:attachment:ticket", "resource:register"),
                    db.sql("SELECT command_type FROM arte_platform_command WHERE tenant_id = :tenant ORDER BY command_type")
                            .bind("tenant", scope.tenantId()).mapValue(String.class).all().collectList().block(DEADLINE));
        } finally {
            db.sql("DELETE FROM arte_platform_resource_grant WHERE resource_key IN (SELECT resource_key FROM arte_platform_resource_access WHERE tenant_id = :tenant)")
                    .bind("tenant", scope.tenantId()).then().thenMany(Flux.fromIterable(List.of("arte_platform_resource_access",
                                    "arte_article_attachment", "arte_article_delivery_policy"))
                            .concatMap(table -> db.sql("DELETE FROM " + table + " WHERE tenant_id = :tenant")
                                    .bind("tenant", scope.tenantId()).then()))
                    .then(purgeWorkspaceTenant(scope.tenantId(), subject)).block(FIXTURE_DEADLINE);
        }
    }

    @Test
    void reactiveDeliveryReadsAndRevocationsKeepVersionsPermissionsAndProjection() {
        Instant now = Instant.parse("2026-11-20T00:00:00Z");
        var clock = Clock.fixed(now, java.time.ZoneOffset.UTC);
        var json = new PlatformJson();
        var provider = new RbacIdentityProvider(null, null, null,
                new PlatformIdentityProperties(true, 0L, List.of()), List::of, clock);
        var identity = new R2dbcRbacIdentityService(db, transactions, provider);
        var receipts = new R2dbcCommandReceiptStore(db, transactions, json);
        var service = new R2dbcArticleRevisionCommands(db, transactions, identity, receipts, json, () -> UUID.randomUUID().toString(),
                context.getBean(PublicOutboxStore.class), new ArticleDocumentCodec(ArticleContentLimits.defaults()), clock,
                true, true, true, false, false, false, true,
                new StaticListableBeanFactory().getBeanProvider(com.arte.article.spi.ArticlePrivateObjectStore.class));
        var queries = new R2dbcArticleWritingQueries(db, transactions, identity, receipts, service, json, false);
        var auth = authentication(actorCreatedAt, "user:list");
        String subject = transactions.required(() -> identity.requireCurrentActor(auth)).block(DEADLINE).actor().principal().subjectId();
        var scope = new Scope(RUN + "-delivery-list-tenant", RUN + "-delivery-list-workspace");
        String follow = RUN + "-delivery-list-follow";
        String expired = RUN + "-delivery-list-expired";
        String shared = RUN + "-delivery-list-shared";
        var link = com.arte.article.contract.ArticleCollaboration.DeliveryKind.LINK;
        var publication = com.arte.article.contract.ArticleCollaboration.DeliveryKind.PUBLICATION;
        try {
            var rules = DefaultWorkspacePolicies.conservativePersonalDefaults().personalTenant(scope.tenantId()).rules();
            var allowedCreation = new HashSet<>(rules.allowedCreationTypes());
            allowedCreation.add(com.arte.core.constant.platform.PlatformResourceTypes.ARTICLE_FOLDER);
            String policy = json.write(new PolicyRules(allowedCreation, rules.extraCreationRoles(), rules.guestAiAllowed(),
                    rules.personalCredentialsAllowed(), rules.allowedProtocols(), rules.allowedProviders(), rules.allowedDestinations(),
                    Set.of(com.arte.core.constant.platform.PlatformResourceTypes.ARTICLE), rules.egressTypes(), rules.shareTargetKinds()));
            seedRenameWorkspace(scope, subject, json)
                    .then(db.sql("UPDATE arte_platform_tenant_policy SET rules = :rules WHERE tenant_id = :tenant")
                            .bind("tenant", scope.tenantId()).bind("rules", policy).then())
                    .then(scopeSql(scope, "UPDATE arte_platform_workspace_policy SET rules = :rules WHERE tenant_id = :tenant AND workspace_id = :workspace")
                            .bind("rules", policy).then()).block(FIXTURE_DEADLINE);
            String folder = service.createFolder(auth, new CommandMeta(RUN + "-delivery-list-folder", RUN), scope, "交付目录", null, 0)
                    .block(DEADLINE).value().id();
            var input = new ArticleContracts.Create(new CommandMeta(RUN + "-delivery-list-create", RUN), scope, folder,
                    "固定修订标题", ResourceAclIntegrationTest.articleDocument("交付内容"));
            String article = service.create(auth, input).block(DEADLINE).value().articleId();
            var source = new Container(scope, new ResourceRef(scope.tenantId(),
                    com.arte.core.constant.platform.PlatformResourceTypes.ARTICLE, article));
            var folderSource = new Container(scope, new ResourceRef(scope.tenantId(),
                    com.arte.core.constant.platform.PlatformResourceTypes.ARTICLE_FOLDER, folder));
            var fixedMode = com.arte.article.contract.ArticleCollaboration.DeliveryMode.FIXED;
            var single = new com.arte.article.contract.ArticleCollaboration.ItemSelection(article, 1, null);
            assertEquals(com.arte.article.contract.ArticleErrorCode.ACCESS_DENIED, assertThrows(ArticleFailure.class, () ->
                    queries.deliveryPreview(auth, source, publication, fixedMode, null, List.of(single)).block(DEADLINE)).code());
            var links = new LinkRules(Duration.ofHours(2), false, true);
            scopeSql(scope, """
                            INSERT INTO arte_article_delivery_policy (policy_kind, tenant_id, workspace_id, version, rules_json)
                            VALUES ('TENANT', :tenant, '', 1, :top), ('WORKSPACE', :tenant, :workspace, 2, :local)
                            """).bind("top", json.write(new Rule(1, true, false, links, Set.of())))
                    .bind("local", json.write(new Rule(2, true, false, links, Set.of()))).then().block(DEADLINE);
            var options = queries.deliveryOptions(auth, folderSource, publication).block(DEADLINE);
            assertEquals(1, options.size());
            assertEquals(article, options.getFirst().articleId());
            assertEquals(1L, options.getFirst().revisionNo());
            assertTrue(options.getFirst().eligible());
            assertTrue(queries.deliveryOptions(auth, source, publication).block(DEADLINE).isEmpty());
            var selection = new com.arte.article.contract.ArticleCollaboration.ItemSelection(article, 1, options.getFirst().relationGeneration());
            var preview = queries.deliveryPreview(auth, folderSource, publication, fixedMode, null, List.of(selection)).block(DEADLINE);
            assertEquals(1L, preview.tenantPolicyVersion());
            assertEquals(2L, preview.workspacePolicyVersion());
            assertEquals("固定修订标题", preview.items().getFirst().title());
            assertTrue(preview.items().getFirst().canonicalJson().contains("交付内容"));
            assertEquals(com.arte.article.contract.ArticleErrorCode.NOT_FOUND, assertThrows(ArticleFailure.class, () ->
                    queries.deliveryPreview(auth, folderSource, link, fixedMode, now.plus(Duration.ofHours(3)), List.of(selection))
                            .block(DEADLINE)).code());
            var terms = new com.arte.article.contract.ArticleGovernance.WorkspaceTerms(true, "", "", "", true);
            scopeSql(scope, """
                            INSERT INTO arte_article_writing_profile (id, tenant_id, workspace_id, version, profile_json)
                            VALUES (:id, :tenant, :workspace, 1, :profile)
                            """).bind("id", com.arte.article.infrastructure.ArticleGovernanceStore.profileId(scope, null))
                    .bind("profile", json.write(terms)).then().block(DEADLINE);
            assertEquals(com.arte.article.contract.ArticleErrorCode.REVIEW_REQUIRED, assertThrows(ArticleFailure.class, () ->
                    queries.deliveryPreview(auth, folderSource, publication, fixedMode, null, List.of(selection)).block(DEADLINE)).code());
            assertFalse(queries.deliveryOptions(auth, folderSource, publication).block(DEADLINE).getFirst().eligible());
            assertTrue(queries.deliveryOptions(auth, folderSource, link).block(DEADLINE).getFirst().eligible());
            scopeSql(scope, """
                            INSERT INTO arte_article_review (id, tenant_id, workspace_id, article_id, revision_no,
                                requester, reviewer, instruction, state, version, updated_at)
                            VALUES (:id, :tenant, :workspace, :article, 1, :subject, :subject, '', 'APPROVED', 1, UTC_TIMESTAMP(6))
                            """).bind("id", RUN + "-delivery-approved").bind("article", article).bind("subject", subject)
                    .then().block(DEADLINE);
            assertEquals(preview, queries.deliveryPreview(auth, folderSource, publication, fixedMode, null, List.of(selection)).block(DEADLINE));
            scopeSql(scope, """
                            UPDATE arte_article_document SET current_revision = 2, title = '当前标题'
                            WHERE tenant_id = :tenant AND workspace_id = :workspace AND id = :article
                            """).bind("article", article).then()
                    .then(scopeSql(scope, """
                            INSERT INTO arte_article_delivery (id, tenant_id, workspace_id, source_kind, source_id, kind, state,
                                mode, mode_epoch, version, content_generation, credential_generation, expires_at, allow_copy,
                                label, owner_id, updated_at)
                            VALUES (:follow, :tenant, :workspace, 'article', :article, 'PUBLICATION', 'ACTIVE', 'FOLLOW',
                                        2, 5, 3, 0, NULL, TRUE, 'follow', :owner, UTC_TIMESTAMP(6)),
                                   (:expired, :tenant, :workspace, 'article', :article, 'LINK', 'ACTIVE', 'FIXED',
                                        0, 1, 1, 0, :expiry, FALSE, 'expired', :owner, UTC_TIMESTAMP(6)),
                                   (:shared, :tenant, :workspace, 'article-folder', :folder, 'LINK', 'ACTIVE', 'FIXED',
                                        0, 1, 1, 0, NULL, FALSE, 'shared', :owner, UTC_TIMESTAMP(6))
                            """).bind("follow", follow).bind("expired", expired).bind("shared", shared).bind("article", article)
                            .bind("folder", folder).bind("owner", subject).bind("expiry", now.minusSeconds(1)).then())
                    .then(scopeSql(scope, """
                            INSERT INTO arte_article_delivery_item (tenant_id, workspace_id, delivery_id, content_generation,
                                article_id, revision_no, position_no, relation_generation, revoked)
                            VALUES (:tenant, :workspace, :follow, 3, :article, 1, 0, NULL, FALSE),
                                   (:tenant, :workspace, :expired, 1, :article, 1, 0, NULL, FALSE),
                                   (:tenant, :workspace, :shared, 1, :article, 1, 0,
                                        COALESCE((SELECT generation FROM arte_article_folder_membership WHERE tenant_id = :tenant
                                            AND workspace_id = :workspace AND article_id = :article), 0), FALSE)
                            """).bind("follow", follow).bind("expired", expired).bind("shared", shared).bind("article", article).then())
                    .then(db.sql("""
                            INSERT INTO arte_article_delivery_candidate (delivery_id, mode_epoch, revision_no, state, updated_at)
                            VALUES (:id, 2, 2, 'NEEDS_CONFIRMATION', UTC_TIMESTAMP(6))
                            """).bind("id", follow).then()).block(FIXTURE_DEADLINE);

            var active = queries.deliveries(auth, source, publication).block(DEADLINE).getFirst();
            assertEquals(follow, active.id());
            assertEquals("NEEDS_CONFIRMATION", active.updateState());
            assertEquals(3L, active.contentGeneration());
            assertTrue(active.allowCopy());
            assertTrue(active.hasUnpublishedChanges());
            assertEquals("固定修订标题", active.items().getFirst().title());
            assertTrue(active.items().getFirst().deliverable());
            var ended = queries.deliveries(auth, source, link).block(DEADLINE).getFirst();
            assertEquals(expired, ended.id());
            assertEquals("EXPIRED", ended.updateState());
            assertFalse(ended.items().getFirst().deliverable());
            assertFalse(ended.hasUnpublishedChanges());
            assertTrue(queries.deliveries(auth, folderSource, link).block(DEADLINE).getFirst().items().getFirst().deliverable());
            scopeSql(scope, """
                            UPDATE arte_article_location SET folder_id = NULL
                            WHERE tenant_id = :tenant AND workspace_id = :workspace AND article_id = :article
                            """).bind("article", article).then()
                    .then(db.sql("UPDATE arte_article_delivery_candidate SET mode_epoch = 1 WHERE delivery_id = :id")
                            .bind("id", follow).then()).block(DEADLINE);
            assertFalse(queries.deliveries(auth, folderSource, link).block(DEADLINE).getFirst().items().getFirst().deliverable());
            assertTrue(queries.deliveryOptions(auth, folderSource, link).block(DEADLINE).isEmpty());
            assertEquals(com.arte.article.contract.ArticleErrorCode.VERSION_CONFLICT, assertThrows(ArticleFailure.class, () ->
                    queries.deliveryPreview(auth, folderSource, publication, fixedMode, null, List.of(selection)).block(DEADLINE)).code());
            assertNull(queries.deliveries(auth, source, publication).block(DEADLINE).getFirst().updateState());
            assertEquals(com.arte.article.contract.ArticleErrorCode.NOT_FOUND, assertThrows(ArticleFailure.class,
                    () -> queries.deliveries(authenticationFor(TARGET), source, publication).block(DEADLINE)).code());
            var revoke = new CommandMeta(RUN + "-withdraw", RUN);
            var revokeItem = new CommandMeta(RUN + "-revoke-item", RUN);
            assertEquals("withdraw rollback", assertThrows(IllegalStateException.class, () -> transactions.required(() ->
                    service.revokeDelivery(auth, revoke, source, publication, follow, 5, false, null, List.of(), null)
                            .then(Mono.error(new IllegalStateException("withdraw rollback")))).block(DEADLINE)).getMessage());
            assertEquals(5L, queries.deliveries(auth, source, publication).block(DEADLINE).getFirst().version());
            assertEquals(0L, db.sql("SELECT COUNT(*) FROM arte_article_search_work WHERE kind = 'PUBLIC' AND resource_id = :id")
                    .bind("id", follow).mapValue(Long.class).one().block(DEADLINE));
            var withdrawn = service.revokeDelivery(auth, revoke, source, publication, follow, 5, false, null, List.of(), null)
                    .block(DEADLINE);
            assertNull(withdrawn.secret());
            assertEquals("REVOKED", withdrawn.receipt().value().state());
            assertEquals(6L, withdrawn.receipt().resultVersion());
            assertTrue(queries.deliveries(auth, source, publication).block(DEADLINE).isEmpty());
            assertEquals(6L, db.sql("SELECT source_version FROM arte_article_search_work WHERE kind = 'PUBLIC' AND resource_id = :id")
                    .bind("id", follow).mapValue(Long.class).one().block(DEADLINE));
            assertEquals(1L, db.sql("SELECT credential_generation FROM arte_article_delivery WHERE id = :id")
                    .bind("id", follow).mapValue(Long.class).one().block(DEADLINE));
            assertEquals(CommandDeliveryEnum.REPLAYED, service.revokeDelivery(auth, revoke, source, publication, follow, 5, false,
                    null, List.of(), null).block(DEADLINE).receipt().delivery());
            assertEquals(PlatformErrorCodeEnum.IDEMPOTENCY_CONFLICT, assertThrows(PlatformException.class, () ->
                    service.revokeDelivery(auth, revoke, source, publication, follow, 6, false, null, List.of(), null)
                            .block(DEADLINE)).getCode());
            var removed = service.revokeDelivery(auth, revokeItem, folderSource, link, shared, 1, true, null, List.of(), article)
                    .block(DEADLINE).receipt();
            assertEquals("ACTIVE", removed.value().state());
            assertEquals(2L, removed.resultVersion());
            assertEquals(1L, removed.value().contentGeneration());
            assertEquals(1L, db.sql("SELECT COUNT(*) FROM arte_article_delivery_item WHERE delivery_id = :id AND revoked = TRUE")
                    .bind("id", shared).mapValue(Long.class).one().block(DEADLINE));
            assertEquals(CommandDeliveryEnum.REPLAYED, service.revokeDelivery(auth, revokeItem, folderSource, link, shared, 1, true,
                    null, List.of(), article).block(DEADLINE).receipt().delivery());
            assertEquals(2L, db.sql("""
                            SELECT COUNT(*) FROM arte_platform_outbox WHERE event_type IN ('article:delivery:revoke', 'article:delivery:revoke-item')
                              AND id IN (:events)
                            """).bind("events", List.copyOf(EVENT_IDS)).mapValue(Long.class).one().block(DEADLINE));
            db.sql("DELETE FROM arte_platform_resource_grant WHERE resource_key = :key")
                    .bind("key", PlatformJson.resourceKey(source.resource())).then()
                    .then(db.sql("DELETE FROM arte_platform_resource_access WHERE resource_key = :key")
                            .bind("key", PlatformJson.resourceKey(source.resource())).then()).block(DEADLINE);
            assertTrue(queries.deliveries(auth, folderSource, link).block(DEADLINE).getFirst().items().isEmpty());
        } finally {
            db.sql("DELETE FROM arte_article_delivery_candidate WHERE delivery_id = :id").bind("id", follow).then()
                    .thenMany(Flux.fromIterable(List.of("arte_article_delivery_item", "arte_article_delivery",
                            "arte_article_review", "arte_article_writing_profile", "arte_article_delivery_policy",
                            "arte_article_attachment_link", "arte_article_location", "arte_article_folder_membership", "arte_article_notice",
                            "arte_article_search_work", "arte_article_search_scope",
                            "arte_article_revision", "arte_article_document", "arte_article_folder"))
                            .concatMap(table -> db.sql("DELETE FROM " + table + " WHERE tenant_id = :tenant")
                                    .bind("tenant", scope.tenantId()).then()))
                    .then(db.sql("""
                            DELETE FROM arte_platform_resource_grant WHERE resource_key IN
                                (SELECT resource_key FROM arte_platform_resource_access WHERE tenant_id = :tenant)
                            """).bind("tenant", scope.tenantId()).then())
                    .then(db.sql("DELETE FROM arte_platform_resource_access WHERE tenant_id = :tenant")
                            .bind("tenant", scope.tenantId()).then())
                    .then(purgeWorkspaceTenant(scope.tenantId(), subject))
                    .then(db.sql("DELETE FROM arte_platform_principal_identity WHERE external_user_id IN "
                                    + "(SELECT CAST(id AS CHAR) FROM arte_rbac_user WHERE user_name = :user)")
                            .bind("user", TARGET).then()).block(FIXTURE_DEADLINE);
        }
    }

    @Test
    void reactiveArticleExportCreatesGeneratesAndReadsFixedFiles() throws java.io.IOException {
        var clock = Clock.systemUTC();
        var json = new PlatformJson();
        var provider = new RbacIdentityProvider(null, null, null,
                new PlatformIdentityProperties(true, 0L, List.of()), List::of, clock);
        var identity = new R2dbcRbacIdentityService(db, transactions, provider);
        var receipts = new R2dbcCommandReceiptStore(db, transactions, json);
        var service = new R2dbcArticleRevisionCommands(db, transactions, identity, receipts, json, () -> UUID.randomUUID().toString(),
                context.getBean(PublicOutboxStore.class), new ArticleDocumentCodec(ArticleContentLimits.defaults(), true), clock,
                true, true, false, false, false, false, false,
                new StaticListableBeanFactory().getBeanProvider(com.arte.article.spi.ArticlePrivateObjectStore.class));
        var queries = new R2dbcArticleWritingQueries(db, transactions, identity, receipts, service, json, false);
        var auth = authentication(actorCreatedAt, "user:list");
        var otherAuth = authenticationFor(TARGET);
        String subject = transactions.required(() -> identity.requireCurrentActor(auth)).block(DEADLINE).actor().principal().subjectId();
        String other = transactions.required(() -> identity.requireCurrentActor(otherAuth)).block(DEADLINE).actor().principal().subjectId();
        var scope = new Scope(RUN + "-export-tenant", RUN + "-export-workspace");
        byte[] bytes = "固定修订".getBytes(StandardCharsets.UTF_8);
        try {
            seedRenameWorkspace(scope, subject, json).block(FIXTURE_DEADLINE);
            var rules = DefaultWorkspacePolicies.conservativePersonalDefaults().personalTenant(scope.tenantId()).rules();
            var allowedCreation = new HashSet<>(rules.allowedCreationTypes());
            allowedCreation.add(com.arte.core.constant.platform.PlatformResourceTypes.ARTICLE_ATTACHMENT);
            var exportRules = json.write(new PolicyRules(allowedCreation, rules.extraCreationRoles(), rules.guestAiAllowed(),
                    rules.personalCredentialsAllowed(), rules.allowedProtocols(), rules.allowedProviders(), rules.allowedDestinations(),
                    Set.of(com.arte.core.constant.platform.PlatformResourceTypes.ARTICLE), rules.egressTypes(), rules.shareTargetKinds()));
            db.sql("UPDATE arte_platform_tenant_policy SET rules = :rules WHERE tenant_id = :tenant")
                    .bind("tenant", scope.tenantId()).bind("rules", exportRules).then()
                    .then(scopeSql(scope, "UPDATE arte_platform_workspace_policy SET rules = :rules WHERE tenant_id = :tenant AND workspace_id = :workspace")
                            .bind("rules", exportRules).then()).block(FIXTURE_DEADLINE);
            byte[] png = java.util.Base64.getDecoder().decode(
                    "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+jH1sAAAAASUVORK5CYII=");
            var fileMeta = new CommandMeta(RUN + "-export-image", RUN);
            var attachment = service.createAttachmentTicket(auth, fileMeta, scope, "tiny.png", "image/png", png.length,
                    ContentDigests.sha256(png)).block(DEADLINE).value();
            service.completeAttachment(auth, fileMeta, scope, attachment.id(), new java.io.ByteArrayInputStream(png), png.length)
                    .block(DEADLINE);
            var document = new ArticleContracts.DocumentInput(ArticleContracts.SCHEMA_VERSION, """
                    {"type":"doc","content":[{"type":"paragraph","attrs":{"nodeId":"p-image"}},
                    {"type":"image","attrs":{"nodeId":"media-image","attachmentId":"%s"}}]}
                    """.formatted(attachment.id()));
            var create = new ArticleContracts.Create(new CommandMeta(RUN + "-export-create", RUN), scope, null, "固定修订", document);
            String article = service.create(auth, create).block(DEADLINE).value().articleId();
            var target = new ArticleWriting.Target(scope, article);
            var meta = new CommandMeta(RUN + "-export-request", RUN);
            var markdown = com.arte.article.contract.ArticleCollaboration.ExportFormat.MARKDOWN;
            var text = com.arte.article.contract.ArticleCollaboration.ExportFormat.TEXT;
            long auditCount = countOrganizationRows("arte_platform_audit", "tenant_id", scope.tenantId());
            long receiptCount = countOrganizationRows("arte_platform_command", "tenant_id", scope.tenantId());
            assertEquals("export rollback", assertThrows(IllegalStateException.class, () -> transactions.required(() ->
                    service.createExport(auth, meta, target, 1, markdown).then(Mono.error(new IllegalStateException("export rollback"))))
                    .block(DEADLINE)).getMessage());
            assertEquals(0L, countOrganizationRows("arte_article_export", "tenant_id", scope.tenantId()));
            assertEquals(auditCount, countOrganizationRows("arte_platform_audit", "tenant_id", scope.tenantId()));
            assertEquals(receiptCount, countOrganizationRows("arte_platform_command", "tenant_id", scope.tenantId()));
            var created = service.createExport(auth, meta, target, 1, markdown).block(DEADLINE);
            String job = created.value().id();
            var replay = service.createExport(auth, meta, target, 1, markdown).block(DEADLINE);
            assertEquals(CommandDeliveryEnum.REPLAYED, replay.delivery());
            assertEquals(created.operationId(), replay.operationId());
            assertEquals(created.value(), replay.value());
            assertEquals(PlatformErrorCodeEnum.IDEMPOTENCY_CONFLICT, assertThrows(PlatformException.class, () ->
                    service.createExport(auth, meta, target, 1, text).block(DEADLINE)).getCode());
            assertEquals(com.arte.article.contract.ArticleErrorCode.NOT_FOUND, assertThrows(ArticleFailure.class, () ->
                    service.createExport(auth, new CommandMeta(RUN + "-missing-revision", RUN), target, 99, markdown)
                            .block(DEADLINE)).code());
            assertEquals(1L, countOrganizationRows("arte_article_export", "tenant_id", scope.tenantId()));
            assertEquals(auditCount + 1, countOrganizationRows("arte_platform_audit", "tenant_id", scope.tenantId()));
            assertEquals(receiptCount + 1, countOrganizationRows("arte_platform_command", "tenant_id", scope.tenantId()));
            assertEquals(1L, db.sql("""
                            SELECT COUNT(*) FROM arte_platform_outbox WHERE event_type = 'article:export:queued' AND id IN (:events)
                            """).bind("events", List.copyOf(EVENT_IDS)).mapValue(Long.class).one().block(DEADLINE));
            var pending = queries.exportStatus(auth, scope, job).block(DEADLINE);
            assertEquals(article, pending.target().articleId());
            assertEquals(1L, pending.revisionNo());
            assertEquals("PENDING", pending.state());
            assertEquals(com.arte.article.contract.ArticleErrorCode.NOT_FOUND, assertThrows(ArticleFailure.class,
                    () -> queries.exportDownload(auth, scope, job).block(DEADLINE)).code());
            assertEquals(com.arte.article.contract.ArticleErrorCode.NOT_FOUND, assertThrows(ArticleFailure.class,
                    () -> queries.exportStatus(otherAuth, scope, job).block(DEADLINE)).code());
            var different = new Scope(scope.tenantId(), RUN + "-another-space");
            assertEquals(com.arte.article.contract.ArticleErrorCode.NOT_FOUND, assertThrows(ArticleFailure.class,
                    () -> queries.exportStatus(auth, different, job).block(DEADLINE)).code());
            db.sql("UPDATE arte_article_export SET state = 'READY', payload = :payload WHERE id = :id")
                    .bind("id", job).bind("payload", java.nio.ByteBuffer.wrap(bytes)).then().block(DEADLINE);
            var ready = queries.exportDownload(auth, scope, job).block(DEADLINE);
            assertEquals("article-r1.md", ready.name());
            assertEquals("text/plain;charset=UTF-8", ready.mediaType());
            assertArrayEquals(bytes, ready.bytes());
            assertEquals("READY", queries.exportStatus(auth, scope, job).block(DEADLINE).state());
            var zipFormat = com.arte.article.contract.ArticleCollaboration.ExportFormat.ZIP;
            var zipJob = service.createExport(auth, new CommandMeta(RUN + "-zip-export", RUN), target, 1, zipFormat)
                    .block(DEADLINE).value();
            var deniedJob = service.createExport(auth, new CommandMeta(RUN + "-denied-export", RUN), target, 1, text)
                    .block(DEADLINE).value();
            Mono<Void> generate = ReflectionTestUtils.invokeMethod(service, "processExport", zipJob, subject);
            generate.block(DEADLINE);
            var packed = queries.exportDownload(auth, scope, zipJob.id()).block(DEADLINE);
            assertEquals("article-r1.zip", packed.name());
            assertEquals("application/zip", packed.mediaType());
            Map<String, byte[]> files = new LinkedHashMap<>();
            try (var zip = new java.util.zip.ZipInputStream(new java.io.ByteArrayInputStream(packed.bytes()))) {
                java.util.zip.ZipEntry entry;
                while ((entry = zip.getNextEntry()) != null) {
                    files.put(entry.getName(), zip.readAllBytes());
                }
            }
            assertEquals(Set.of("article.json", "manifest.json", "attachments/" + ContentDigests.sha256(png)), files.keySet());
            assertArrayEquals(png, files.get("attachments/" + ContentDigests.sha256(png)));
            assertTrue(new String(files.get("article.json"), StandardCharsets.UTF_8).contains("固定修订"));
            assertTrue(new String(files.get("manifest.json"), StandardCharsets.UTF_8).contains(attachment.id()));
            generate.block(DEADLINE);
            assertArrayEquals(packed.bytes(), queries.exportDownload(auth, scope, zipJob.id()).block(DEADLINE).bytes());
            scopeSql(scope, "UPDATE arte_platform_workspace_policy SET rules = :rules WHERE tenant_id = :tenant AND workspace_id = :workspace")
                    .bind("rules", json.write(new PolicyRules(rules.allowedCreationTypes(), rules.extraCreationRoles(), rules.guestAiAllowed(),
                            rules.personalCredentialsAllowed(), rules.allowedProtocols(), rules.allowedProviders(), rules.allowedDestinations(),
                            Set.of(), rules.egressTypes(), rules.shareTargetKinds()))).then().block(DEADLINE);
            assertEquals(com.arte.article.contract.ArticleErrorCode.ACCESS_DENIED, assertThrows(ArticleFailure.class,
                    () -> queries.exportDownload(auth, scope, job).block(DEADLINE)).code());
            assertEquals(com.arte.article.contract.ArticleErrorCode.ACCESS_DENIED, assertThrows(ArticleFailure.class,
                    () -> queries.exportStatus(auth, scope, job).block(DEADLINE)).code());
            assertEquals(PlatformErrorCodeEnum.POLICY_DENIED, assertThrows(PlatformException.class,
                    () -> service.createExport(auth, meta, target, 1, markdown).block(DEADLINE)).getCode());
            Mono<Void> refuse = ReflectionTestUtils.invokeMethod(service, "processExport", deniedJob, subject);
            refuse.block(DEADLINE);
            assertEquals("DENIED", db.sql("SELECT state FROM arte_article_export WHERE id = :id")
                    .bind("id", deniedJob.id()).mapValue(String.class).one().block(DEADLINE));
        } finally {
            db.sql("""
                    DELETE FROM arte_platform_resource_grant WHERE resource_key IN
                        (SELECT resource_key FROM arte_platform_resource_access WHERE tenant_id = :tenant)
                    """).bind("tenant", scope.tenantId()).then()
                    .thenMany(Flux.fromIterable(List.of("arte_platform_resource_access", "arte_article_export", "arte_article_attachment_link",
                            "arte_article_location", "arte_article_folder_membership", "arte_article_notice", "arte_article_revision",
                            "arte_article_attachment", "arte_article_document"))
                            .concatMap(table -> db.sql("DELETE FROM " + table + " WHERE tenant_id = :tenant")
                                    .bind("tenant", scope.tenantId()).then()))
                    .then(purgeWorkspaceTenant(scope.tenantId(), subject))
                    .then(db.sql("DELETE FROM arte_platform_principal_identity WHERE subject_id = :subject").bind("subject", other).then())
                    .block(FIXTURE_DEADLINE);
        }
    }

    @Test
    void reactiveDeliverySettingsRotateOneTimeSecretAndKeepCopyPermissionScoped() {
        Instant now = Instant.parse("2026-11-20T00:00:00Z");
        var clock = Clock.fixed(now, java.time.ZoneOffset.UTC);
        var json = new PlatformJson();
        var provider = new RbacIdentityProvider(null, null, null,
                new PlatformIdentityProperties(true, 0L, List.of()), List::of, clock);
        var identity = new R2dbcRbacIdentityService(db, transactions, provider);
        var receipts = new R2dbcCommandReceiptStore(db, transactions, json);
        var service = new R2dbcArticleRevisionCommands(db, transactions, identity, receipts, json, () -> UUID.randomUUID().toString(),
                context.getBean(PublicOutboxStore.class), new ArticleDocumentCodec(ArticleContentLimits.defaults()), clock,
                true, true, false, false, false, false, false,
                new StaticListableBeanFactory().getBeanProvider(com.arte.article.spi.ArticlePrivateObjectStore.class));
        var sessions = new R2dbcArticleReadSessionExchange(db, transactions, clock);
        var auth = authentication(actorCreatedAt, "user:list");
        String subject = transactions.required(() -> identity.requireCurrentActor(auth)).block(DEADLINE).actor().principal().subjectId();
        var scope = new Scope(RUN + "-delivery-settings", RUN + "-delivery-workspace");
        var link = com.arte.article.contract.ArticleCollaboration.DeliveryKind.LINK;
        var publication = com.arte.article.contract.ArticleCollaboration.DeliveryKind.PUBLICATION;
        String linkId = RUN + "-rotate-link";
        String publicId = RUN + "-copy-publication";
        String initial = ArticleDeliveryService.randomSecret();
        try {
            seedRenameWorkspace(scope, subject, json).block(FIXTURE_DEADLINE);
            String article = service.create(auth, new ArticleContracts.Create(new CommandMeta(RUN + "-settings-article", RUN),
                    scope, null, "外发", ResourceAclIntegrationTest.articleDocument("固定内容"))).block(DEADLINE).value().articleId();
            var source = new Container(scope, new ResourceRef(scope.tenantId(),
                    com.arte.core.constant.platform.PlatformResourceTypes.ARTICLE, article));
            var rules = new Rule(1, true, false, new LinkRules(Duration.ofHours(2), true, false), Set.of());
            scopeSql(scope, """
                            INSERT INTO arte_article_delivery_policy (policy_kind, tenant_id, workspace_id, version, rules_json)
                            VALUES ('TENANT', :tenant, '', 1, :rules), ('WORKSPACE', :tenant, :workspace, 1, :rules)
                            """).bind("rules", json.write(rules)).then()
                    .then(scopeSql(scope, """
                            INSERT INTO arte_article_delivery (id, tenant_id, workspace_id, source_kind, source_id, kind, state,
                                mode, mode_epoch, version, content_generation, credential_generation, expires_at,
                                secret_digest, label, owner_id, updated_at)
                            VALUES (:link, :tenant, :workspace, 'article', :article, 'LINK', 'ACTIVE', 'FIXED',
                                        0, 0, 1, 0, :expiry, :digest, 'link', :owner, UTC_TIMESTAMP(6)),
                                   (:public, :tenant, :workspace, 'article', :article, 'PUBLICATION', 'ACTIVE', 'FIXED',
                                        0, 0, 1, 0, NULL, NULL, 'publication', :owner, UTC_TIMESTAMP(6))
                            """).bind("link", linkId).bind("public", publicId).bind("article", article).bind("owner", subject)
                            .bind("digest", ArticleDeliveryService.digest(initial)).bind("expiry", now.plusSeconds(3600)).then())
                    .then(scopeSql(scope, """
                            INSERT INTO arte_article_delivery_item (tenant_id, workspace_id, delivery_id, content_generation,
                                article_id, revision_no, position_no, relation_generation, revoked)
                            VALUES (:tenant, :workspace, :link, 1, :article, 1, 0, NULL, FALSE),
                                   (:tenant, :workspace, :public, 1, :article, 1, 0, NULL, FALSE)
                            """).bind("link", linkId).bind("public", publicId).bind("article", article).then()).block(FIXTURE_DEADLINE);
            var firstSession = sessions.exchange(linkId, initial).block(DEADLINE);
            var rotate = new CommandMeta(RUN + "-rotation", RUN);
            var copy = new CommandMeta(RUN + "-allow-copy", RUN);
            assertEquals("rotate rollback", assertThrows(IllegalStateException.class, () -> transactions.required(() ->
                    service.changeDeliverySettings(auth, rotate, source, link, linkId, 0, "rotate", null, List.of(), null, null)
                            .then(Mono.error(new IllegalStateException("rotate rollback")))).block(DEADLINE)).getMessage());
            assertEquals(article, sessions.content(link, linkId, firstSession.value()).block(DEADLINE).items().getFirst().articleId());
            var rotated = service.changeDeliverySettings(auth, rotate, source, link, linkId, 0, "rotate", null, List.of(), null, null)
                    .block(DEADLINE);
            assertTrue(ArticleDeliveryService.validSecret(rotated.secret()) && !initial.equals(rotated.secret()));
            assertEquals(1, rotated.receipt().resultVersion());
            assertThrows(ArticleFailure.class, () -> sessions.content(link, linkId, firstSession.value()).block(DEADLINE));
            assertThrows(ArticleFailure.class, () -> sessions.exchange(linkId, initial).block(DEADLINE));
            var secondSession = sessions.exchange(linkId, rotated.secret()).block(DEADLINE);
            assertEquals(article, sessions.content(link, linkId, secondSession.value()).block(DEADLINE).items().getFirst().articleId());
            var replay = service.changeDeliverySettings(auth, rotate, source, link, linkId, 0, "rotate", null, List.of(), null, null)
                    .block(DEADLINE);
            assertNull(replay.secret());
            assertEquals(CommandDeliveryEnum.REPLAYED, replay.receipt().delivery());
            assertEquals(rotated.receipt().operationId(), replay.receipt().operationId());
            var enabled = service.changeDeliverySettings(auth, copy, source, publication, publicId, 0, "setCopy", null,
                    List.of(), null, true).block(DEADLINE);
            assertTrue(enabled.receipt().value().allowCopy());
            assertTrue(sessions.content(publication, publicId, null).block(DEADLINE).allowCopy());
            var following = com.arte.article.contract.ArticleCollaboration.DeliveryMode.FOLLOW;
            var fixed = com.arte.article.contract.ArticleCollaboration.DeliveryMode.FIXED;
            var followMeta = new CommandMeta(RUN + "-follow-mode", RUN);
            assertEquals(com.arte.article.contract.ArticleErrorCode.ACCESS_DENIED, assertThrows(ArticleFailure.class, () ->
                    service.changeDeliverySettings(auth, followMeta, source, publication, publicId, 1, "setMode", following,
                            List.of(), null, null).block(DEADLINE)).code());
            var workspaceRules = DefaultWorkspacePolicies.conservativePersonalDefaults().personalTenant(scope.tenantId()).rules();
            var exportRules = json.write(new PolicyRules(workspaceRules.allowedCreationTypes(), workspaceRules.extraCreationRoles(),
                    workspaceRules.guestAiAllowed(), workspaceRules.personalCredentialsAllowed(), workspaceRules.allowedProtocols(),
                    workspaceRules.allowedProviders(), workspaceRules.allowedDestinations(), Set.of(com.arte.core.constant.platform.PlatformResourceTypes.ARTICLE),
                    workspaceRules.egressTypes(), workspaceRules.shareTargetKinds()));
            db.sql("UPDATE arte_platform_tenant_policy SET rules = :rules WHERE tenant_id = :tenant")
                    .bind("tenant", scope.tenantId()).bind("rules", exportRules).then()
                    .then(scopeSql(scope, "UPDATE arte_platform_workspace_policy SET rules = :rules WHERE tenant_id = :tenant AND workspace_id = :workspace")
                            .bind("rules", exportRules).then())
                    .then(db.sql("UPDATE arte_article_delivery_policy SET rules_json = :rules, version = 2 WHERE tenant_id = :tenant")
                            .bind("tenant", scope.tenantId()).bind("rules", json.write(new Rule(2, true, true, rules.shareLinks(), Set.of())))
                            .then()).block(DEADLINE);
            var revokeItem = db.sql("UPDATE arte_article_delivery_item SET revoked = :revoked WHERE delivery_id = :id").bind("id", publicId);
            revokeItem.bind("revoked", true).then().block(DEADLINE);
            assertEquals(com.arte.article.contract.ArticleErrorCode.NOT_FOUND, assertThrows(ArticleFailure.class, () ->
                    service.changeDeliverySettings(auth, followMeta, source, publication, publicId, 1, "setMode", following,
                            List.of(), null, null).block(DEADLINE)).code());
            revokeItem.bind("revoked", false).then().block(DEADLINE);
            var follow = service.changeDeliverySettings(auth, followMeta, source, publication, publicId, 1, "setMode", following,
                    List.of(), null, null).block(DEADLINE).receipt();
            assertEquals(following, follow.value().mode());
            assertEquals(2L, follow.resultVersion());
            assertEquals(1L, follow.value().contentGeneration());
            assertEquals(subject, db.sql("SELECT follow_actor FROM arte_article_delivery WHERE id = :id")
                    .bind("id", publicId).mapValue(String.class).one().block(DEADLINE));
            assertEquals(CommandDeliveryEnum.REPLAYED, service.changeDeliverySettings(auth, followMeta, source, publication, publicId,
                    1, "setMode", following, List.of(), null, null).block(DEADLINE).receipt().delivery());
            var pinned = service.changeDeliverySettings(auth, new CommandMeta(RUN + "-fix-mode", RUN), source, publication,
                    publicId, 2, "setMode", fixed, List.of(), null, null).block(DEADLINE).receipt();
            assertEquals(fixed, pinned.value().mode());
            assertTrue(pinned.value().allowCopy());
            assertEquals(2L, db.sql("SELECT mode_epoch FROM arte_article_delivery WHERE id = :id AND follow_actor IS NULL")
                    .bind("id", publicId).mapValue(Long.class).one().block(DEADLINE));
            assertEquals(PlatformErrorCodeEnum.IDEMPOTENCY_CONFLICT, assertThrows(PlatformException.class, () ->
                    service.changeDeliverySettings(auth, copy, source, publication, publicId, 0, "setCopy", null,
                            List.of(), null, false).block(DEADLINE)).getCode());
            scopeSql(scope, """
                            UPDATE arte_article_delivery_policy SET rules_json = :rules, version = 3
                            WHERE tenant_id = :tenant AND workspace_id = :workspace AND policy_kind = 'WORKSPACE'
                            """).bind("rules", json.write(new Rule(3, false, false, rules.shareLinks(), Set.of())))
                    .then().block(DEADLINE);
            var disabled = service.changeDeliverySettings(auth, new CommandMeta(RUN + "-disable-copy", RUN), source,
                    publication, publicId, 3, "setCopy", null, List.of(), null, false).block(DEADLINE);
            assertFalse(disabled.receipt().value().allowCopy());
            assertEquals(1L, disabled.receipt().value().contentGeneration());
            assertNull(disabled.secret());
        } finally {
            db.sql("DELETE FROM arte_article_link_session WHERE delivery_id = :id").bind("id", linkId).then()
                    .thenMany(Flux.fromIterable(List.of("arte_article_delivery_item", "arte_article_delivery", "arte_article_delivery_policy",
                            "arte_article_attachment_link", "arte_article_location", "arte_article_folder_membership", "arte_article_notice",
                            "arte_article_revision", "arte_article_document"))
                            .concatMap(table -> db.sql("DELETE FROM " + table + " WHERE tenant_id = :tenant")
                                    .bind("tenant", scope.tenantId()).then()))
                    .then(db.sql("""
                            DELETE FROM arte_platform_resource_grant WHERE resource_key IN
                                (SELECT resource_key FROM arte_platform_resource_access WHERE tenant_id = :tenant)
                            """).bind("tenant", scope.tenantId()).then())
                    .then(db.sql("DELETE FROM arte_platform_resource_access WHERE tenant_id = :tenant")
                            .bind("tenant", scope.tenantId()).then())
                    .then(purgeWorkspaceTenant(scope.tenantId(), subject)).block(FIXTURE_DEADLINE);
        }
    }

    @Test
    void reactiveDeliveryWritesPublishAndReplaceAuthorizedSnapshots() throws java.io.IOException {
        var clock = Clock.fixed(Instant.parse("2026-11-20T00:00:00Z"), java.time.ZoneOffset.UTC);
        var json = new PlatformJson();
        var provider = new RbacIdentityProvider(null, null, null,
                new PlatformIdentityProperties(true, 0L, List.of()), List::of, clock);
        var identity = new R2dbcRbacIdentityService(db, transactions, provider);
        var receipts = new R2dbcCommandReceiptStore(db, transactions, json);
        var service = new R2dbcArticleRevisionCommands(db, transactions, identity, receipts, json, () -> UUID.randomUUID().toString(),
                context.getBean(PublicOutboxStore.class), new ArticleDocumentCodec(ArticleContentLimits.defaults(), true), clock,
                true, true, true, false, false, false, false,
                new StaticListableBeanFactory().getBeanProvider(com.arte.article.spi.ArticlePrivateObjectStore.class));
        var sessions = new R2dbcArticleReadSessionExchange(db, transactions, clock);
        var auth = authentication(actorCreatedAt, "user:list");
        String subject = transactions.required(() -> identity.requireCurrentActor(auth)).block(DEADLINE).actor().principal().subjectId();
        var scope = new Scope(RUN + "-delivery-create", RUN + "-delivery-workspace");
        var publication = com.arte.article.contract.ArticleCollaboration.DeliveryKind.PUBLICATION;
        var link = com.arte.article.contract.ArticleCollaboration.DeliveryKind.LINK;
        var fixed = com.arte.article.contract.ArticleCollaboration.DeliveryMode.FIXED;
        byte[] png = java.util.Base64.getDecoder().decode(
                "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+jH1sAAAAASUVORK5CYII=");
        try {
            var rules = DefaultWorkspacePolicies.conservativePersonalDefaults().personalTenant(scope.tenantId()).rules();
            var allowed = new HashSet<>(rules.allowedCreationTypes());
            allowed.add(com.arte.core.constant.platform.PlatformResourceTypes.ARTICLE_ATTACHMENT);
            String policy = json.write(new PolicyRules(allowed, rules.extraCreationRoles(), rules.guestAiAllowed(),
                    rules.personalCredentialsAllowed(), rules.allowedProtocols(), rules.allowedProviders(), rules.allowedDestinations(),
                    Set.of(com.arte.core.constant.platform.PlatformResourceTypes.ARTICLE), rules.egressTypes(), rules.shareTargetKinds()));
            var deliveryRules = new Rule(1, true, false, new LinkRules(Duration.ofHours(2), true, false), Set.of());
            seedRenameWorkspace(scope, subject, json)
                    .then(db.sql("UPDATE arte_platform_tenant_policy SET rules = :rules WHERE tenant_id = :tenant")
                            .bind("tenant", scope.tenantId()).bind("rules", policy).then())
                    .then(scopeSql(scope, "UPDATE arte_platform_workspace_policy SET rules = :rules WHERE tenant_id = :tenant AND workspace_id = :workspace")
                            .bind("rules", policy).then())
                    .then(scopeSql(scope, """
                            INSERT INTO arte_article_delivery_policy (policy_kind, tenant_id, workspace_id, version, rules_json)
                            VALUES ('TENANT', :tenant, '', 1, :rules), ('WORKSPACE', :tenant, :workspace, 1, :rules)
                            """).bind("rules", json.write(deliveryRules)).then()).block(FIXTURE_DEADLINE);
            var attachmentMeta = new CommandMeta(RUN + "-public-image", RUN);
            var attachment = service.createAttachmentTicket(auth, attachmentMeta, scope, "tiny.png", "image/png", png.length,
                    ContentDigests.sha256(png)).block(DEADLINE).value();
            service.completeAttachment(auth, attachmentMeta, scope, attachment.id(), new java.io.ByteArrayInputStream(png), png.length)
                    .block(DEADLINE);
            var document = new ArticleContracts.DocumentInput(ArticleContracts.SCHEMA_VERSION, """
                    {"type":"doc","content":[{"type":"paragraph","attrs":{"nodeId":"p-image"}},
                    {"type":"image","attrs":{"nodeId":"media-image","attachmentId":"%s"}}]}
                    """.formatted(attachment.id()));
            String article = service.create(auth, new ArticleContracts.Create(new CommandMeta(RUN + "-public-article", RUN),
                    scope, null, "固定交付", document)).block(DEADLINE).value().articleId();
            var source = new Container(scope, new ResourceRef(scope.tenantId(),
                    com.arte.core.constant.platform.PlatformResourceTypes.ARTICLE, article));
            var selection = List.of(new com.arte.article.contract.ArticleCollaboration.ItemSelection(article, 1, null));
            var meta = new CommandMeta(RUN + "-create-public", RUN);
            assertEquals("publication rollback", assertThrows(IllegalStateException.class, () -> transactions.required(() ->
                    service.createDelivery(auth, meta, source, publication, fixed, null, "公开", selection, true)
                            .then(Mono.error(new IllegalStateException("publication rollback")))).block(DEADLINE)).getMessage());
            assertEquals(0L, countOrganizationRows("arte_article_delivery", "tenant_id", scope.tenantId()));
            assertEquals(0L, countOrganizationRows("arte_article_delivery_item", "tenant_id", scope.tenantId()));
            var issued = service.createDelivery(auth, meta, source, publication, fixed, null, " 公开 ", selection, true)
                    .block(DEADLINE);
            var published = issued.receipt().value();
            assertNull(issued.secret());
            assertEquals("公开", published.label());
            assertTrue(published.allowCopy());
            assertEquals(1L, published.contentGeneration());
            assertEquals(0L, db.sql("SELECT source_version FROM arte_article_search_work WHERE kind = 'PUBLIC' AND resource_id = :id")
                    .bind("id", published.id()).mapValue(Long.class).one().block(DEADLINE));
            var content = sessions.content(publication, published.id(), null).block(DEADLINE);
            assertEquals("固定交付", content.items().getFirst().title());
            assertEquals(List.of(attachment.id()), content.items().getFirst().attachments());
            var asset = sessions.publicAttachment(publication, published.id(), null, 1, article, attachment.id()).block(DEADLINE);
            assertEquals("image/png", asset.mediaType());
            var image = javax.imageio.ImageIO.read(new java.io.ByteArrayInputStream(asset.bytes()));
            assertEquals(1, image.getWidth());
            assertEquals(1, image.getHeight());
            assertEquals(CommandDeliveryEnum.REPLAYED, service.createDelivery(auth, meta, source, publication,
                    fixed, null, "公开", selection, true).block(DEADLINE).receipt().delivery());
            assertEquals(PlatformErrorCodeEnum.IDEMPOTENCY_CONFLICT, assertThrows(PlatformException.class, () ->
                    service.createDelivery(auth, meta, source, publication, fixed, null, "公开", selection, false)
                            .block(DEADLINE)).getCode());
            assertEquals(com.arte.article.contract.ArticleErrorCode.VERSION_CONFLICT, assertThrows(ArticleFailure.class, () ->
                    service.createDelivery(auth, new CommandMeta(RUN + "-second-publication", RUN), source, publication, fixed,
                            null, "", selection, true).block(DEADLINE)).code());
            var linkMeta = new CommandMeta(RUN + "-create-link", RUN);
            var share = service.createDelivery(auth, linkMeta, source, link, fixed, null, "", selection, false).block(DEADLINE);
            String shareId = share.receipt().value().id();
            assertTrue(ArticleDeliveryService.validSecret(share.secret()));
            var session = sessions.exchange(shareId, share.secret()).block(DEADLINE);
            assertEquals(article, sessions.content(link, shareId, session.value()).block(DEADLINE).items().getFirst().articleId());
            assertNull(service.createDelivery(auth, linkMeta, source, link, fixed, null, "", selection, false).block(DEADLINE).secret());
            assertEquals(2L, db.sql("""
                            SELECT COUNT(*) FROM arte_platform_outbox WHERE event_type = 'article:delivery:created' AND id IN (:events)
                            """).bind("events", List.copyOf(EVENT_IDS)).mapValue(Long.class).one().block(DEADLINE));
            service.save(auth, new ArticleContracts.Save(new CommandMeta(RUN + "-revise-public-source", RUN), scope, article, 1,
                    ArticleContracts.SaveReason.MANUAL_SAVE, "新固定修订", ResourceAclIntegrationTest.articleDocument("新正文"))).block(DEADLINE);
            var replacement = List.of(new com.arte.article.contract.ArticleCollaboration.ItemSelection(article, 2, null));
            var update = new CommandMeta(RUN + "-replace-publication", RUN);
            assertEquals("replace rollback", assertThrows(IllegalStateException.class, () -> transactions.required(() ->
                    service.updateDelivery(auth, update, source, publication, published.id(), 0, null, replacement, null)
                            .then(Mono.error(new IllegalStateException("replace rollback")))).block(DEADLINE)).getMessage());
            assertEquals(1L, sessions.content(publication, published.id(), null).block(DEADLINE).contentGeneration());
            assertArrayEquals(asset.bytes(), sessions.publicAttachment(publication, published.id(), null, 1, article, attachment.id())
                    .block(DEADLINE).bytes());
            var updated = service.updateDelivery(auth, update, source, publication, published.id(), 0, null, replacement, null)
                    .block(DEADLINE).receipt();
            assertEquals(2L, updated.value().contentGeneration());
            assertTrue(updated.value().allowCopy());
            var newest = sessions.content(publication, published.id(), null).block(DEADLINE);
            assertEquals(2L, newest.items().getFirst().revisionNo());
            assertEquals("新固定修订", newest.items().getFirst().title());
            assertEquals(com.arte.article.contract.ArticleErrorCode.VERSION_CONFLICT, assertThrows(ArticleFailure.class, () ->
                    sessions.publicAttachment(publication, published.id(), null, 1, article, attachment.id()).block(DEADLINE)).code());
            assertEquals(1L, db.sql("SELECT source_version FROM arte_article_search_work WHERE kind = 'PUBLIC' AND resource_id = :id")
                    .bind("id", published.id()).mapValue(Long.class).one().block(DEADLINE));
            assertEquals(CommandDeliveryEnum.REPLAYED, service.updateDelivery(auth, update, source, publication, published.id(), 0,
                    null, replacement, null).block(DEADLINE).receipt().delivery());
            assertEquals(com.arte.article.contract.ArticleErrorCode.VERSION_CONFLICT, assertThrows(ArticleFailure.class, () ->
                    service.updateDelivery(auth, new CommandMeta(RUN + "-stale-update", RUN), source, publication,
                            published.id(), 0, null, replacement, null).block(DEADLINE)).code());
            service.updateDelivery(auth, new CommandMeta(RUN + "-replace-link", RUN), source, link, shareId, 0, null,
                    replacement, null).block(DEADLINE);
            var readWithOldSession = sessions.content(link, shareId, session.value()).block(DEADLINE);
            assertEquals(2L, readWithOldSession.contentGeneration());
            assertEquals(2L, readWithOldSession.items().getFirst().revisionNo());
        } finally {
            var tenant = scope.tenantId();
            db.sql("DELETE FROM arte_article_link_session WHERE delivery_id IN (SELECT id FROM arte_article_delivery WHERE tenant_id = :tenant)")
                    .bind("tenant", tenant).then()
                    .then(db.sql("DELETE FROM arte_article_delivery_asset WHERE delivery_id IN (SELECT id FROM arte_article_delivery WHERE tenant_id = :tenant)")
                            .bind("tenant", tenant).then())
                    .thenMany(Flux.fromIterable(List.of("arte_article_delivery_item", "arte_article_delivery", "arte_article_delivery_policy",
                            "arte_article_attachment_link", "arte_article_location", "arte_article_folder_membership", "arte_article_notice",
                            "arte_article_search_work", "arte_article_search_scope", "arte_article_revision", "arte_article_document", "arte_article_attachment"))
                            .concatMap(table -> db.sql("DELETE FROM " + table + " WHERE tenant_id = :tenant").bind("tenant", tenant).then()))
                    .then(db.sql("""
                            DELETE FROM arte_platform_resource_grant WHERE resource_key IN
                                (SELECT resource_key FROM arte_platform_resource_access WHERE tenant_id = :tenant)
                            """).bind("tenant", tenant).then())
                    .then(db.sql("DELETE FROM arte_platform_resource_access WHERE tenant_id = :tenant").bind("tenant", tenant).then())
                    .then(purgeWorkspaceTenant(tenant, subject)).block(FIXTURE_DEADLINE);
        }
    }

    @Test
    void reactiveDeliveryFollowerAppliesCurrentCandidateAndRejectsRetiredSubmitter() {
        var clock = Clock.fixed(Instant.parse("2026-11-20T00:00:00Z"), java.time.ZoneOffset.UTC);
        var json = new PlatformJson();
        var provider = new RbacIdentityProvider(null, null, null,
                new PlatformIdentityProperties(true, 0L, List.of()), List::of, clock);
        var identity = new R2dbcRbacIdentityService(db, transactions, provider);
        var receipts = new R2dbcCommandReceiptStore(db, transactions, json);
        var service = new R2dbcArticleRevisionCommands(db, transactions, identity, receipts, json, () -> UUID.randomUUID().toString(),
                context.getBean(PublicOutboxStore.class), new ArticleDocumentCodec(ArticleContentLimits.defaults()), clock,
                true, true, true, false, false, false, false,
                new StaticListableBeanFactory().getBeanProvider(com.arte.article.spi.ArticlePrivateObjectStore.class));
        var sessions = new R2dbcArticleReadSessionExchange(db, transactions, clock);
        var auth = authentication(actorCreatedAt, "user:list");
        var otherAuth = authenticationFor(TARGET);
        String subject = transactions.required(() -> identity.requireCurrentActor(auth)).block(DEADLINE).actor().principal().subjectId();
        String other = transactions.required(() -> identity.requireCurrentActor(otherAuth)).block(DEADLINE).actor().principal().subjectId();
        var scope = new Scope(RUN + "-follow-tenant", RUN + "-follow-workspace");
        var publication = com.arte.article.contract.ArticleCollaboration.DeliveryKind.PUBLICATION;
        var follow = com.arte.article.contract.ArticleCollaboration.DeliveryMode.FOLLOW;
        var fixed = com.arte.article.contract.ArticleCollaboration.DeliveryMode.FIXED;
        try {
            var rules = DefaultWorkspacePolicies.conservativePersonalDefaults().personalTenant(scope.tenantId()).rules();
            String exportRules = json.write(new PolicyRules(rules.allowedCreationTypes(), rules.extraCreationRoles(), rules.guestAiAllowed(),
                    rules.personalCredentialsAllowed(), rules.allowedProtocols(), rules.allowedProviders(), rules.allowedDestinations(),
                    Set.of(com.arte.core.constant.platform.PlatformResourceTypes.ARTICLE), rules.egressTypes(), rules.shareTargetKinds()));
            var deliveryRules = new Rule(1, true, true, null, Set.of());
            seedRenameWorkspace(scope, subject, json)
                    .then(db.sql("UPDATE arte_platform_tenant_policy SET rules = :rules WHERE tenant_id = :tenant")
                            .bind("tenant", scope.tenantId()).bind("rules", exportRules).then())
                    .then(scopeSql(scope, "UPDATE arte_platform_workspace_policy SET rules = :rules WHERE tenant_id = :tenant AND workspace_id = :workspace")
                            .bind("rules", exportRules).then())
                    .then(scopeSql(scope, """
                            INSERT INTO arte_article_delivery_policy (policy_kind, tenant_id, workspace_id, version, rules_json)
                            VALUES ('TENANT', :tenant, '', 1, :rules), ('WORKSPACE', :tenant, :workspace, 1, :rules)
                            """).bind("rules", json.write(deliveryRules)).then()).block(FIXTURE_DEADLINE);
            String article = service.create(auth, new ArticleContracts.Create(new CommandMeta(RUN + "-follow-article", RUN),
                    scope, null, "初稿", ResourceAclIntegrationTest.articleDocument("初稿"))).block(DEADLINE).value().articleId();
            var source = new Container(scope, new ResourceRef(scope.tenantId(),
                    com.arte.core.constant.platform.PlatformResourceTypes.ARTICLE, article));
            var selection = List.of(new com.arte.article.contract.ArticleCollaboration.ItemSelection(article, 1, null));
            String published = service.createDelivery(auth, new CommandMeta(RUN + "-follow-public", RUN), source,
                    publication, follow, null, "", selection, true).block(DEADLINE).receipt().value().id();
            var state = db.sql("SELECT state FROM arte_article_delivery_candidate WHERE delivery_id = :id").bind("id", published);
            service.save(auth, new ArticleContracts.Save(new CommandMeta(RUN + "-follow-revision-two", RUN), scope, article, 1,
                    ArticleContracts.SaveReason.MANUAL_SAVE, "第二版", ResourceAclIntegrationTest.articleDocument("第二版"))).block(DEADLINE);
            assertEquals("PENDING", state.mapValue(String.class).one().block(DEADLINE));
            var current = new com.arte.article.infrastructure.ArticleDeliveryStore.Candidate(published, 0, 2, "PENDING");
            Mono<Void> task = ReflectionTestUtils.invokeMethod(service, "processDeliveryCandidate", current);
            task.block(DEADLINE);
            assertEquals("APPLIED", state.mapValue(String.class).one().block(DEADLINE));
            var projection = db.sql("SELECT source_version FROM arte_article_search_work WHERE kind = 'PUBLIC' AND resource_id = :id")
                    .bind("id", published);
            assertEquals(1L, projection.mapValue(Long.class).one().block(DEADLINE));
            assertEquals(2L, sessions.content(publication, published, null).block(DEADLINE).contentGeneration());
            assertEquals("第二版", sessions.content(publication, published, null).block(DEADLINE).items().getFirst().title());

            service.save(auth, new ArticleContracts.Save(new CommandMeta(RUN + "-follow-revision-three", RUN), scope, article, 2,
                    ArticleContracts.SaveReason.MANUAL_SAVE, "第三版", ResourceAclIntegrationTest.articleDocument("第三版"))).block(DEADLINE);
            scopeSql(scope, """
                            UPDATE arte_article_revision SET created_by = :other
                            WHERE tenant_id = :tenant AND workspace_id = :workspace AND article_id = :article AND revision_no = 3
                            """).bind("other", other).bind("article", article).then()
                    .then(db.sql("DELETE FROM arte_platform_principal_identity WHERE subject_id = :subject").bind("subject", other).then())
                    .block(DEADLINE);
            var retired = new com.arte.article.infrastructure.ArticleDeliveryStore.Candidate(published, 0, 3, "PENDING");
            task = ReflectionTestUtils.invokeMethod(service, "processDeliveryCandidate", retired);
            task.block(DEADLINE);
            assertEquals("NEEDS_CONFIRMATION", state.mapValue(String.class).one().block(DEADLINE));
            assertEquals(1L, projection.mapValue(Long.class).one().block(DEADLINE));
            assertEquals(2L, sessions.content(publication, published, null).block(DEADLINE).items().getFirst().revisionNo());
            service.changeDeliverySettings(auth, new CommandMeta(RUN + "-stop-following", RUN), source, publication, published,
                    1, "setMode", fixed, List.of(), null, null).block(DEADLINE);
            db.sql("UPDATE arte_article_delivery_candidate SET state = 'PENDING' WHERE delivery_id = :id")
                    .bind("id", published).then().block(DEADLINE);
            task.block(DEADLINE);
            assertEquals("CANCELLED", state.mapValue(String.class).one().block(DEADLINE));
            assertEquals(1L, db.sql("""
                            SELECT COUNT(*) FROM arte_platform_outbox WHERE event_type = 'article:delivery:followed' AND id IN (:events)
                            """).bind("events", List.copyOf(EVENT_IDS)).mapValue(Long.class).one().block(DEADLINE));
        } finally {
            var tenant = scope.tenantId();
            db.sql("DELETE FROM arte_article_delivery_candidate WHERE delivery_id IN (SELECT id FROM arte_article_delivery WHERE tenant_id = :tenant)")
                    .bind("tenant", tenant).then()
                    .thenMany(Flux.fromIterable(List.of("arte_article_delivery_item", "arte_article_delivery", "arte_article_delivery_policy",
                            "arte_article_attachment_link", "arte_article_location", "arte_article_folder_membership", "arte_article_notice",
                            "arte_article_search_work", "arte_article_search_scope", "arte_article_revision", "arte_article_document"))
                            .concatMap(table -> db.sql("DELETE FROM " + table + " WHERE tenant_id = :tenant").bind("tenant", tenant).then()))
                    .then(db.sql("""
                            DELETE FROM arte_platform_resource_grant WHERE resource_key IN
                                (SELECT resource_key FROM arte_platform_resource_access WHERE tenant_id = :tenant)
                            """).bind("tenant", tenant).then())
                    .then(db.sql("DELETE FROM arte_platform_resource_access WHERE tenant_id = :tenant").bind("tenant", tenant).then())
                    .then(purgeWorkspaceTenant(tenant, subject))
                    .then(db.sql("DELETE FROM arte_platform_principal_identity WHERE subject_id = :subject").bind("subject", other).then())
                    .block(FIXTURE_DEADLINE);
        }
    }

    @Test
    void reactiveMarkdownBatchExportUsesRequestedOrderAndFixedRevisions() {
        var clock = Clock.systemUTC();
        var json = new PlatformJson();
        var provider = new RbacIdentityProvider(null, null, null,
                new PlatformIdentityProperties(true, 0L, List.of()), List::of, clock);
        var identity = new R2dbcRbacIdentityService(db, transactions, provider);
        var receipts = new R2dbcCommandReceiptStore(db, transactions, json);
        var service = new R2dbcArticleRevisionCommands(db, transactions, identity, receipts, json, () -> UUID.randomUUID().toString(),
                context.getBean(PublicOutboxStore.class), new ArticleDocumentCodec(ArticleContentLimits.defaults()), clock,
                true, true, false, false, false, false, false,
                new StaticListableBeanFactory().getBeanProvider(com.arte.article.spi.ArticlePrivateObjectStore.class));
        var queries = new R2dbcArticleWritingQueries(db, transactions, identity, receipts, service, json, false);
        var auth = authentication(actorCreatedAt, "user:list");
        String subject = transactions.required(() -> identity.requireCurrentActor(auth)).block(DEADLINE).actor().principal().subjectId();
        var scope = new Scope(RUN + "-markdown-batch-tenant", RUN + "-markdown-batch-space");
        try {
            var rules = DefaultWorkspacePolicies.conservativePersonalDefaults().personalTenant(scope.tenantId()).rules();
            var exportRules = json.write(new PolicyRules(rules.allowedCreationTypes(), rules.extraCreationRoles(), rules.guestAiAllowed(),
                    rules.personalCredentialsAllowed(), rules.allowedProtocols(), rules.allowedProviders(), rules.allowedDestinations(),
                    Set.of(com.arte.core.constant.platform.PlatformResourceTypes.ARTICLE), rules.egressTypes(), rules.shareTargetKinds()));
            seedRenameWorkspace(scope, subject, json)
                    .then(db.sql("UPDATE arte_platform_tenant_policy SET rules = :rules WHERE tenant_id = :tenant")
                            .bind("tenant", scope.tenantId()).bind("rules", exportRules).then())
                    .then(scopeSql(scope, "UPDATE arte_platform_workspace_policy SET rules = :rules WHERE tenant_id = :tenant AND workspace_id = :workspace")
                            .bind("rules", exportRules).then()).block(FIXTURE_DEADLINE);
            String first = service.create(auth, new ArticleContracts.Create(new CommandMeta(RUN + "-batch-first", RUN),
                    scope, null, "首篇固定标题", ResourceAclIntegrationTest.articleDocument("旧版正文"))).block(DEADLINE).value().articleId();
            String second = service.create(auth, new ArticleContracts.Create(new CommandMeta(RUN + "-batch-second", RUN),
                    scope, null, "第二篇标题", ResourceAclIntegrationTest.articleDocument("第二篇正文"))).block(DEADLINE).value().articleId();
            service.save(auth, new ArticleContracts.Save(new CommandMeta(RUN + "-batch-change-head", RUN), scope, first, 1,
                    ArticleContracts.SaveReason.MANUAL_SAVE, "首篇新标题", ResourceAclIntegrationTest.articleDocument("新版正文"))).block(DEADLINE);
            var a = new com.arte.article.application.ArticleFileExchangeService.ExportSelection(first, 1);
            var b = new com.arte.article.application.ArticleFileExchangeService.ExportSelection(second, 1);
            var file = queries.exportMarkdownBatch(auth, scope, List.of(b, a)).block(DEADLINE);
            assertEquals("articles.md", file.name());
            assertEquals("text/markdown;charset=UTF-8", file.mediaType());
            var body = new String(file.bytes(), StandardCharsets.UTF_8);
            assertTrue(body.startsWith("# 第二篇标题\n\n"));
            assertTrue(body.contains("第二篇正文"));
            assertTrue(body.contains("\n\n---\n\n# 首篇固定标题\n\n"));
            assertTrue(body.contains("旧版正文"));
            assertFalse(body.contains("新版正文"));
            assertEquals(com.arte.article.contract.ArticleErrorCode.INVALID_DOCUMENT, assertThrows(ArticleFailure.class, () ->
                    queries.exportMarkdownBatch(auth, scope, List.of(a, a))).code());
            assertEquals(com.arte.article.contract.ArticleErrorCode.NOT_FOUND, assertThrows(ArticleFailure.class, () ->
                    queries.exportMarkdownBatch(auth, scope, List.of(b,
                            new com.arte.article.application.ArticleFileExchangeService.ExportSelection(first, 99)))
                            .block(DEADLINE)).code());
            scopeSql(scope, "UPDATE arte_platform_workspace_policy SET rules = :rules WHERE tenant_id = :tenant AND workspace_id = :workspace")
                    .bind("rules", json.write(new PolicyRules(rules.allowedCreationTypes(), rules.extraCreationRoles(), rules.guestAiAllowed(),
                            rules.personalCredentialsAllowed(), rules.allowedProtocols(), rules.allowedProviders(), rules.allowedDestinations(),
                            Set.of(), rules.egressTypes(), rules.shareTargetKinds()))).then().block(DEADLINE);
            assertEquals(PlatformErrorCodeEnum.POLICY_DENIED, assertThrows(PlatformException.class, () ->
                    queries.exportMarkdownBatch(auth, scope, List.of(b, a)).block(DEADLINE)).getCode());
        } finally {
            var tenant = scope.tenantId();
            db.sql("""
                            DELETE FROM arte_platform_resource_grant WHERE resource_key IN
                                (SELECT resource_key FROM arte_platform_resource_access WHERE tenant_id = :tenant)
                            """).bind("tenant", tenant).then()
                    .thenMany(Flux.fromIterable(List.of("arte_platform_resource_access", "arte_article_attachment_link",
                            "arte_article_location", "arte_article_folder_membership", "arte_article_notice", "arte_article_revision", "arte_article_document"))
                            .concatMap(table -> db.sql("DELETE FROM " + table + " WHERE tenant_id = :tenant").bind("tenant", tenant).then()))
                    .then(purgeWorkspaceTenant(tenant, subject)).block(FIXTURE_DEADLINE);
        }
    }

    @Test
    void reactiveArticleImportRemapsPackagedAttachmentsAndRollsBackTogether() {
        var clock = Clock.systemUTC();
        var json = new PlatformJson();
        var provider = new RbacIdentityProvider(null, null, null,
                new PlatformIdentityProperties(true, 0L, List.of()), List::of, clock);
        var identity = new R2dbcRbacIdentityService(db, transactions, provider);
        var receipts = new R2dbcCommandReceiptStore(db, transactions, json);
        var service = new R2dbcArticleRevisionCommands(db, transactions, identity, receipts, json, () -> UUID.randomUUID().toString(),
                context.getBean(PublicOutboxStore.class), new ArticleDocumentCodec(ArticleContentLimits.defaults(), true), clock,
                true, true, false, false, false, false, false,
                new StaticListableBeanFactory().getBeanProvider(com.arte.article.spi.ArticlePrivateObjectStore.class));
        var queries = new R2dbcArticleWritingQueries(db, transactions, identity, receipts, service, json, false);
        var auth = authentication(actorCreatedAt, "user:list");
        String subject = transactions.required(() -> identity.requireCurrentActor(auth)).block(DEADLINE).actor().principal().subjectId();
        var scope = new Scope(RUN + "-import-tenant", RUN + "-import-workspace");
        var format = com.arte.article.contract.ArticleCollaboration.ExportFormat.ZIP;
        var fake = new com.arte.article.contract.ArticleCollaboration.Export(RUN + "-archive-image", new ArticleWriting.Target(scope, "archive-source"),
                1, format, "READY");
        String canonical = """
                {"type":"doc","content":[{"type":"paragraph","attrs":{"nodeId":"p-image"}},
                {"type":"image","attrs":{"nodeId":"media-image","attachmentId":"fixture-image"}}]}
                """;
        byte[] png = java.util.Base64.getDecoder().decode(
                "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+jH1sAAAAASUVORK5CYII=");
        byte[] archive = com.arte.article.application.ArticleFileExchangeService.renderExport(fake, "包内标题", canonical, "",
                ignored -> new com.arte.article.contract.ArticleCollaboration.Binary("tiny.png", "image/png", png));
        try {
            var rules = DefaultWorkspacePolicies.conservativePersonalDefaults().personalTenant(scope.tenantId()).rules();
            var allowed = new HashSet<>(rules.allowedCreationTypes());
            allowed.add(com.arte.core.constant.platform.PlatformResourceTypes.ARTICLE_ATTACHMENT);
            String policy = json.write(new PolicyRules(allowed, rules.extraCreationRoles(), rules.guestAiAllowed(),
                    rules.personalCredentialsAllowed(), rules.allowedProtocols(), rules.allowedProviders(), rules.allowedDestinations(),
                    rules.exportTypes(), rules.egressTypes(), rules.shareTargetKinds()));
            seedRenameWorkspace(scope, subject, json)
                    .then(db.sql("UPDATE arte_platform_tenant_policy SET rules = :rules WHERE tenant_id = :tenant")
                            .bind("tenant", scope.tenantId()).bind("rules", policy).then())
                    .then(scopeSql(scope, "UPDATE arte_platform_workspace_policy SET rules = :rules WHERE tenant_id = :tenant AND workspace_id = :workspace")
                            .bind("rules", policy).then()).block(FIXTURE_DEADLINE);
            var preview = service.previewImport(auth, scope, format, archive).block(DEADLINE);
            assertEquals(1, preview.attachmentCount());
            assertEquals("包内标题", preview.title());
            var meta = new CommandMeta(RUN + "-single-import", RUN);
            assertEquals(com.arte.article.contract.ArticleErrorCode.VERSION_CONFLICT, assertThrows(ArticleFailure.class, () ->
                    service.importArticle(auth, meta, scope, format, archive, "a".repeat(64), "导入标题", null, null)
                            .block(DEADLINE)).code());
            assertEquals("import rollback", assertThrows(IllegalStateException.class, () -> transactions.required(() ->
                    service.importArticle(auth, meta, scope, format, archive, preview.digest(), "导入标题", null, null)
                            .then(Mono.error(new IllegalStateException("import rollback")))).block(DEADLINE)).getMessage());
            assertEquals(0L, countOrganizationRows("arte_article_attachment", "tenant_id", scope.tenantId()));
            assertEquals(0L, countOrganizationRows("arte_article_attachment_link", "tenant_id", scope.tenantId()));
            assertEquals(0L, countOrganizationRows("arte_article_document", "tenant_id", scope.tenantId()));
            var saved = service.importArticle(auth, meta, scope, format, archive, preview.digest(), "导入标题", null, null).block(DEADLINE);
            String article = saved.value().articleId();
            assertEquals(1L, saved.resultVersion());
            String remapped = scopeSql(scope, """
                            SELECT attachment_id FROM arte_article_attachment_link WHERE tenant_id = :tenant AND workspace_id = :workspace
                              AND article_id = :article AND reference_kind = 'REVISION' AND reference_version = 1
                            """).bind("article", article).mapValue(String.class).one().block(DEADLINE);
            assertNotEquals("fixture-image", remapped);
            var persisted = queries.attachmentDownload(auth, scope, remapped, article, 1L, null).block(DEADLINE);
            assertArrayEquals(png, Flux.from(persisted.bytes().apply(0L, (long) png.length)).blockLast(DEADLINE));
            assertEquals("导入标题", queries.get(auth, new ArticleWriting.Target(scope, article)).block(DEADLINE).article().title());
            var replay = service.importArticle(auth, meta, scope, format, archive, preview.digest(), "导入标题", null, null).block(DEADLINE);
            assertEquals(CommandDeliveryEnum.REPLAYED, replay.delivery());
            assertEquals(saved.value(), replay.value());
            assertEquals(1L, countOrganizationRows("arte_article_attachment", "tenant_id", scope.tenantId()));
            assertEquals(1L, countOrganizationRows("arte_article_document", "tenant_id", scope.tenantId()));
            assertEquals(PlatformErrorCodeEnum.IDEMPOTENCY_CONFLICT, assertThrows(PlatformException.class, () ->
                    service.importArticle(auth, meta, scope, format, archive, preview.digest(), "另一个标题", null, null)
                            .block(DEADLINE)).getCode());
        } finally {
            var tenant = scope.tenantId();
            db.sql("""
                            DELETE FROM arte_platform_resource_grant WHERE resource_key IN
                                (SELECT resource_key FROM arte_platform_resource_access WHERE tenant_id = :tenant)
                            """).bind("tenant", tenant).then()
                    .thenMany(Flux.fromIterable(List.of("arte_platform_resource_access", "arte_article_attachment_link",
                            "arte_article_location", "arte_article_folder_membership", "arte_article_notice",
                            "arte_article_revision", "arte_article_document", "arte_article_attachment"))
                            .concatMap(table -> db.sql("DELETE FROM " + table + " WHERE tenant_id = :tenant").bind("tenant", tenant).then()))
                    .then(purgeWorkspaceTenant(tenant, subject)).block(FIXTURE_DEADLINE);
        }
    }

    @Test
    void reactiveDeliveryPolicyKeepsTenantCeilingAndAtomicAudit() {
        var clock = Clock.systemUTC();
        var json = new PlatformJson();
        var provider = new RbacIdentityProvider(null, null, null,
                new PlatformIdentityProperties(true, 0L, List.of()), List::of, clock);
        var identity = new R2dbcRbacIdentityService(db, transactions, provider);
        var receipts = new R2dbcCommandReceiptStore(db, transactions, json);
        var service = new R2dbcArticleRevisionCommands(db, transactions, identity, receipts, json, () -> UUID.randomUUID().toString(),
                context.getBean(PublicOutboxStore.class), new ArticleDocumentCodec(ArticleContentLimits.defaults()), clock,
                true, true, false, false, false, false, false,
                new StaticListableBeanFactory().getBeanProvider(com.arte.article.spi.ArticlePrivateObjectStore.class));
        var queries = new R2dbcArticleWritingQueries(db, transactions, identity, receipts, service, json, false);
        var auth = authentication(actorCreatedAt, "user:list");
        String subject = transactions.required(() -> identity.requireCurrentActor(auth)).block(DEADLINE).actor().principal().subjectId();
        var scope = new Scope(RUN + "-delivery-policy-tenant", RUN + "-delivery-policy-space");
        var tenantChange = new CommandMeta(RUN + "-tenant-delivery", RUN);
        var spaceChange = new CommandMeta(RUN + "-workspace-delivery", RUN);
        var links = new LinkRules(Duration.ofHours(4), false, true);
        try {
            seedRenameWorkspace(scope, subject, json).block(FIXTURE_DEADLINE);
            assertFalse(queries.deliveryPolicy(auth, scope).block(DEADLINE).effective().publicPublication());
            assertEquals(com.arte.article.contract.ArticleErrorCode.TENANT_DELIVERY_POLICY_REQUIRED,
                    assertThrows(ArticleFailure.class, () -> service.changeDeliveryPolicy(auth, spaceChange, scope,
                            false, 0, true, false, links, Set.of("images.fixture")).block(DEADLINE)).code());
            assertEquals("policy rollback", assertThrows(IllegalStateException.class, () -> transactions.required(() ->
                    service.changeDeliveryPolicy(auth, tenantChange, scope, true, 0, true, true, links, Set.of("images.fixture"))
                            .then(Mono.error(new IllegalStateException("policy rollback")))).block(DEADLINE)).getMessage());
            assertEquals(0L, countOrganizationRows("arte_article_delivery_policy", "tenant_id", scope.tenantId()));
            assertEquals(0L, countOrganizationRows("arte_platform_audit", "tenant_id", scope.tenantId()));
            var tenant = service.changeDeliveryPolicy(auth, tenantChange, scope, true, 0, true, true, links, Set.of("images.fixture"))
                    .block(DEADLINE);
            assertEquals(CommandDeliveryEnum.REPLAYED, service.changeDeliveryPolicy(auth, tenantChange, scope, true, 0, true, true,
                    links, Set.of("images.fixture")).block(DEADLINE).delivery());
            assertEquals(PlatformErrorCodeEnum.IDEMPOTENCY_CONFLICT, assertThrows(PlatformException.class, () ->
                    service.changeDeliveryPolicy(auth, tenantChange, scope, true, 0, true, false, links, Set.of("images.fixture"))
                            .block(DEADLINE)).getCode());
            assertEquals(com.arte.article.contract.ArticleErrorCode.DELIVERY_POLICY_EXCEEDS_TENANT,
                    assertThrows(ArticleFailure.class, () -> service.changeDeliveryPolicy(auth, spaceChange, scope,
                            false, 0, true, false, links, Set.of("other.fixture")).block(DEADLINE)).code());
            var workspace = service.changeDeliveryPolicy(auth, spaceChange, scope, false, 0, true, false, links, Set.of("images.fixture"))
                    .block(DEADLINE);
            var saved = queries.deliveryPolicy(auth, scope).block(DEADLINE);
            assertEquals(tenant.value(), saved.tenant());
            assertEquals(workspace.value(), saved.workspace());
            assertEquals(Set.of("images.fixture"), saved.effective().remoteImageHosts());
            assertFalse(saved.effective().publicFollowLatest());
            var reduced = service.changeDeliveryPolicy(auth, new CommandMeta(RUN + "-workspace-delivery-once", RUN), scope,
                    false, 1, false, false, null, Set.of()).block(DEADLINE);
            assertEquals(2L, reduced.resultVersion());
            assertFalse(queries.deliveryPolicy(auth, scope).block(DEADLINE).effective().publicPublication());
            assertEquals(com.arte.article.contract.ArticleErrorCode.VERSION_CONFLICT, assertThrows(ArticleFailure.class, () ->
                    service.changeDeliveryPolicy(auth, new CommandMeta(RUN + "-workspace-delivery-stale", RUN), scope,
                            false, 1, false, false, null, Set.of()).block(DEADLINE)).code());
            assertEquals(com.arte.article.contract.ArticleErrorCode.NOT_FOUND, assertThrows(ArticleFailure.class, () ->
                    queries.deliveryPolicy(authenticationFor(TARGET), scope).block(DEADLINE)).code());
            assertEquals(3L, countOrganizationRows("arte_platform_audit", "tenant_id", scope.tenantId()));
            assertEquals(3L, db.sql("SELECT COUNT(*) FROM arte_platform_outbox WHERE id IN (:events)")
                    .bind("events", List.copyOf(EVENT_IDS)).mapValue(Long.class).one().block(DEADLINE));
        } finally {
            db.sql("DELETE FROM arte_article_delivery_policy WHERE tenant_id = :tenant")
                    .bind("tenant", scope.tenantId()).then().then(purgeWorkspaceTenant(scope.tenantId(), subject)).block(FIXTURE_DEADLINE);
        }
    }

    @Test
    void reactiveAttachmentStorageVerifiesRetriesResumesAndDeletesPrivateObjects() {
        var clock = Clock.fixed(Instant.now(), java.time.ZoneOffset.UTC);
        var type = com.arte.article.spi.ArticlePrivateObjectStore.class;
        var objects = org.mockito.Mockito.mock(type, org.mockito.Mockito.withSettings().mockMaker(org.mockito.MockMakers.SUBCLASS));
        var worker = new com.arte.app.platform.article.R2dbcArticleAttachmentStorage(db, transactions,
                new StaticListableBeanFactory().getBeanProvider(type), clock);
        var payloads = new ConcurrentHashMap<String, byte[]>();
        var corruptRead = new AtomicBoolean(true);
        org.mockito.Mockito.doAnswer(invocation -> {
            payloads.put(invocation.getArgument(0), invocation.getArgument(1));
            return null;
        }).when(objects).write(org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.any(byte[].class));
        org.mockito.Mockito.when(objects.readAsync(org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.anyLong()))
                .thenAnswer(invocation -> Mono.fromCallable(() ->
                        corruptRead.getAndSet(false) ? new byte[]{0, 1, 0} : payloads.get(invocation.getArgument(0))));
        org.mockito.Mockito.doAnswer(invocation -> {
            payloads.remove(invocation.getArgument(0));
            return null;
        }).when(objects).delete(org.mockito.ArgumentMatchers.anyString());
        String inline = RUN + "-storage-inline";
        String parts = RUN + "-storage-parts";
        String inlineKey = com.arte.article.application.ArticleAttachmentService.objectKey(inline);
        String firstKey = com.arte.article.application.ArticleAttachmentService.partKey(parts, 0);
        String secondKey = com.arte.article.application.ArticleAttachmentService.partKey(parts, 1);
        byte[] content = {1, 2, 3};
        byte[] lastPart = {4};
        var pending = new com.arte.article.infrastructure.ArticleAttachmentStore.StorageTask(inline, "PENDING");
        var pendingParts = new com.arte.article.infrastructure.ArticleAttachmentStore.StorageTask(parts, "PENDING_PARTS");
        var insert = db.sql("""
                        INSERT INTO arte_article_attachment (id, tenant_id, workspace_id, owner_id, file_name, media_type, byte_size,
                            digest, state, version, expires_at, created_at, storage_state, payload)
                        VALUES (:id, :scope, :scope, :scope, 'fixture.bin', 'application/octet-stream', :size, :digest,
                            'READY', 1, '2030-01-01', UTC_TIMESTAMP(6), :storage, :payload)
                        """).bind("scope", RUN);
        var state = db.sql("SELECT storage_state FROM arte_article_attachment WHERE id = :id");
        try {
            insert.bind("id", inline).bind("size", content.length).bind("digest", ContentDigests.sha256(content))
                    .bind("storage", "PENDING").bind("payload", java.nio.ByteBuffer.wrap(content)).then().block(DEADLINE);
            Mono<Void> upload = ReflectionTestUtils.invokeMethod(worker, "process", pending, objects);
            upload.block(DEADLINE);
            assertEquals("PENDING", state.bind("id", inline).mapValue(String.class).one().block(DEADLINE));
            assertArrayEquals(content, db.sql("SELECT payload FROM arte_article_attachment WHERE id = :id")
                    .bind("id", inline).mapValue(byte[].class).one().block(DEADLINE));
            assertEquals(clock.instant().truncatedTo(java.time.temporal.ChronoUnit.MICROS).plusSeconds(60),
                    db.sql("SELECT storage_retry_at FROM arte_article_attachment WHERE id = :id")
                            .bind("id", inline).mapValue(Instant.class).one().block(DEADLINE));
            upload.block(DEADLINE);
            org.mockito.Mockito.verify(objects).write(inlineKey, content);
            db.sql("UPDATE arte_article_attachment SET storage_retry_at = NULL WHERE id = :id")
                    .bind("id", inline).then().block(DEADLINE);
            Mono.when(upload, upload).block(DEADLINE);
            assertEquals("EXTERNAL", state.bind("id", inline).mapValue(String.class).one().block(DEADLINE));
            assertEquals(0L, db.sql("SELECT COUNT(payload) FROM arte_article_attachment WHERE id = :id")
                    .bind("id", inline).mapValue(Long.class).one().block(DEADLINE));
            org.mockito.Mockito.verify(objects, org.mockito.Mockito.times(2)).write(inlineKey, content);

            int firstSize = com.arte.article.application.ArticleAttachmentService.PART_BYTES;
            insert.bind("id", parts).bind("size", firstSize + 1L).bind("digest", "f".repeat(64)).bind("storage", "PENDING_PARTS")
                    .bindNull("payload", java.nio.ByteBuffer.class).then().block(DEADLINE);
            db.sql("""
                            INSERT INTO arte_article_attachment_part (attachment_id, part_no, digest, payload)
                            VALUES (:id, 0, :first, NULL), (:id, 1, :last, :payload)
                            """).bind("id", parts).bind("first", "f".repeat(64)).bind("last", ContentDigests.sha256(lastPart))
                    .bind("payload", java.nio.ByteBuffer.wrap(lastPart)).then().block(DEADLINE);
            payloads.put(firstKey, new byte[firstSize]);
            Mono<Void> migrate = ReflectionTestUtils.invokeMethod(worker, "process", pendingParts, objects);
            migrate.block(DEADLINE);
            assertEquals("EXTERNAL_PARTS", state.bind("id", parts).mapValue(String.class).one().block(DEADLINE));
            assertEquals(0L, db.sql("SELECT COUNT(payload) FROM arte_article_attachment_part WHERE attachment_id = :id")
                    .bind("id", parts).mapValue(Long.class).one().block(DEADLINE));
            org.mockito.Mockito.verify(objects, org.mockito.Mockito.never()).write(
                    org.mockito.ArgumentMatchers.eq(firstKey), org.mockito.ArgumentMatchers.any(byte[].class));
            assertArrayEquals(lastPart, payloads.get(secondKey));

            for (var task : List.of(
                    new com.arte.article.infrastructure.ArticleAttachmentStore.StorageTask(inline, "DELETE_PENDING"),
                    new com.arte.article.infrastructure.ArticleAttachmentStore.StorageTask(parts, "DELETE_PARTS"))) {
                db.sql("UPDATE arte_article_attachment SET state = 'RETIRED', storage_state = :state WHERE id = :id")
                        .bind("id", task.id()).bind("state", task.state()).then().block(DEADLINE);
                Mono<Void> delete = ReflectionTestUtils.invokeMethod(worker, "process", task, objects);
                delete.block(DEADLINE);
                assertEquals("LOCAL", state.bind("id", task.id()).mapValue(String.class).one().block(DEADLINE));
            }
            assertTrue(payloads.isEmpty());
        } finally {
            db.sql("DELETE FROM arte_article_attachment_part WHERE attachment_id = :id").bind("id", parts).then()
                    .then(db.sql("DELETE FROM arte_article_attachment WHERE id IN (:ids)").bind("ids", List.of(inline, parts)).then())
                    .block(FIXTURE_DEADLINE);
        }
    }

    @Test
    void attachmentTicketAndRetirementCommitPrivateAclAndStorageEffectsTogether() {
        var clock = Clock.systemUTC();
        var json = new PlatformJson();
        var provider = new RbacIdentityProvider(null, null, null,
                new PlatformIdentityProperties(true, 0L, List.of()), List::of, clock);
        var identity = new R2dbcRbacIdentityService(db, transactions, provider);
        var receipts = new R2dbcCommandReceiptStore(db, transactions, json);
        var service = new R2dbcArticleRevisionCommands(db, transactions, identity, receipts, json, () -> UUID.randomUUID().toString(),
                context.getBean(PublicOutboxStore.class), new ArticleDocumentCodec(ArticleContentLimits.defaults()), clock,
                true, true, false, false, false, false, false,
                new StaticListableBeanFactory().getBeanProvider(com.arte.article.spi.ArticlePrivateObjectStore.class));
        var queries = new R2dbcArticleWritingQueries(db, transactions, identity, receipts, service, json, false);
        var auth = authentication(actorCreatedAt, "user:list");
        String subject = transactions.required(() -> identity.requireCurrentActor(auth)).block(DEADLINE).actor().principal().subjectId();
        var scope = new Scope(RUN + "-attachment-ticket-tenant", RUN + "-attachment-ticket-space");
        var type = com.arte.core.constant.platform.PlatformResourceTypes.ARTICLE_ATTACHMENT;
        var meta = new CommandMeta(RUN + "-attachment-ticket", RUN);
        String digest = ContentDigests.sha256("abc");
        try {
            seedRenameWorkspace(scope, subject, json).block(FIXTURE_DEADLINE);
            assertEquals(PlatformErrorCodeEnum.POLICY_DENIED, assertThrows(PlatformException.class, () -> service.createAttachmentTicket(
                    auth, meta, scope, "image.png", "image/png", 3, digest).block(DEADLINE)).getCode());
            var existingRules = DefaultWorkspacePolicies.conservativePersonalDefaults().personalTenant(scope.tenantId()).rules();
            var creationTypes = new java.util.HashSet<>(existingRules.allowedCreationTypes());
            creationTypes.add(type);
            String attachmentRules = json.write(new PolicyRules(creationTypes, existingRules.extraCreationRoles(), existingRules.guestAiAllowed(),
                    existingRules.personalCredentialsAllowed(), existingRules.allowedProtocols(), existingRules.allowedProviders(),
                    existingRules.allowedDestinations(), existingRules.exportTypes(), existingRules.egressTypes(), existingRules.shareTargetKinds()));
            db.sql("UPDATE arte_platform_tenant_policy SET rules = :rules WHERE tenant_id = :tenant")
                    .bind("rules", attachmentRules).bind("tenant", scope.tenantId()).then()
                    .then(scopeSql(scope, "UPDATE arte_platform_workspace_policy SET rules = :rules WHERE tenant_id = :tenant AND workspace_id = :workspace")
                            .bind("rules", attachmentRules).then()).block(DEADLINE);
            assertThrows(IllegalArgumentException.class, () -> service.createAttachmentTicket(auth, meta, scope, "../x",
                    "image/png", 3, digest));
            assertEquals("ticket rollback", assertThrows(IllegalStateException.class, () -> transactions.required(() ->
                    service.createAttachmentTicket(auth, meta, scope, " image.png ", "image/png", 3, digest)
                            .then(Mono.error(new IllegalStateException("ticket rollback")))).block(DEADLINE)).getMessage());
            assertEquals(0L, countOrganizationRows("arte_article_attachment", "tenant_id", scope.tenantId()));
            assertEquals(0L, countOrganizationRows("arte_platform_resource_access", "tenant_id", scope.tenantId()));
            assertEquals(0L, countOrganizationRows("arte_platform_command", "tenant_id", scope.tenantId()));
            var ticket = service.createAttachmentTicket(auth, meta, scope, " image.png ", "image/png", 3, digest).block(DEADLINE);
            assertEquals("image.png", ticket.value().name());
            assertEquals("UPLOADING", ticket.value().state());
            assertEquals(ticket.acceptedAt().plusSeconds(900), ticket.value().expiresAt());
            var key = PlatformJson.resourceKey(new ResourceRef(scope.tenantId(), type, ticket.value().id()));
            assertEquals(com.arte.core.application.access.DefaultResourceAccessService.initialActions(type).size(),
                    db.sql("SELECT COUNT(*) FROM arte_platform_resource_grant WHERE resource_key = :key")
                            .bind("key", key).mapValue(Integer.class).one().block(DEADLINE));
            var jdbc = new JdbcTemplate(context.getBean(DataSource.class));
            assertEquals("UPLOADING", jdbc.queryForObject("SELECT state FROM arte_article_attachment WHERE id = ?", String.class, ticket.value().id()));
            assertEquals(2L, countOrganizationRows("arte_platform_command", "tenant_id", scope.tenantId()));
            assertEquals(CommandDeliveryEnum.REPLAYED, service.createAttachmentTicket(auth, meta, scope, "image.png", "image/png", 3, digest)
                    .block(DEADLINE).delivery());
            assertEquals(PlatformErrorCodeEnum.IDEMPOTENCY_CONFLICT, assertThrows(PlatformException.class, () -> service.createAttachmentTicket(
                    auth, meta, scope, "different.png", "image/png", 3, digest).block(DEADLINE)).getCode());
            var large = service.createAttachmentTicket(auth, new CommandMeta(RUN + "-large-attachment-ticket", RUN), scope, "large.png", "image/png",
                    com.arte.article.application.ArticleAttachmentService.INLINE_BYTES + 1, digest).block(DEADLINE);
            assertEquals(large.acceptedAt().plusSeconds(3600), large.value().expiresAt());
            String largeId = large.value().id();
            db.sql("""
                    UPDATE arte_article_attachment SET state = 'READY', storage_state = 'EXTERNAL_PARTS', version = 1 WHERE id = :id
                    """).bind("id", largeId).then().then(db.sql("""
                            INSERT INTO arte_article_attachment_part (attachment_id, part_no, digest, payload)
                            VALUES (:id, 0, :digest, NULL)
                            """).bind("id", largeId).bind("digest", digest).then()).block(DEADLINE);
            var retire = new CommandMeta(RUN + "-retire-large-attachment", RUN);
            assertEquals(com.arte.article.contract.ArticleErrorCode.VERSION_CONFLICT, assertThrows(ArticleFailure.class, () ->
                    service.retireAttachment(auth, retire, scope, largeId, 0).block(DEADLINE)).code());
            assertEquals("retire rollback", assertThrows(IllegalStateException.class, () -> transactions.required(() ->
                    service.retireAttachment(auth, retire, scope, largeId, 1)
                            .then(Mono.error(new IllegalStateException("retire rollback")))).block(DEADLINE)).getMessage());
            assertEquals(1L, countOrganizationRows("arte_article_attachment_part", "attachment_id", largeId));
            assertEquals("READY", jdbc.queryForObject("SELECT state FROM arte_article_attachment WHERE id = ?", String.class, largeId));
            var retired = service.retireAttachment(auth, retire, scope, largeId, 1).block(DEADLINE);
            assertEquals("RETIRED", retired.value().state());
            assertEquals(2L, retired.resultVersion());
            assertEquals(0L, countOrganizationRows("arte_article_attachment_part", "attachment_id", largeId));
            assertEquals("DELETE_PARTS", jdbc.queryForObject("SELECT storage_state FROM arte_article_attachment WHERE id = ?", String.class, largeId));
            assertEquals(retired.acceptedAt().plusSeconds(120), db.sql("SELECT storage_retry_at FROM arte_article_attachment WHERE id = :id")
                    .bind("id", largeId).mapValue(Instant.class).one().block(DEADLINE));
            assertEquals(CommandDeliveryEnum.REPLAYED, service.retireAttachment(auth, retire, scope, largeId, 1).block(DEADLINE).delivery());
            assertEquals("RETIRED", service.retireAttachment(auth, new CommandMeta(RUN + "-retire-open-attachment", RUN), scope, ticket.value().id(), 0)
                    .block(DEADLINE).value().state());
            assertEquals("UPLOADING", service.createAttachmentTicket(auth, meta, scope, "image.png", "image/png", 3, digest)
                    .block(DEADLINE).value().state());
            byte[] inline = "abc".getBytes(java.nio.charset.StandardCharsets.UTF_8);
            var uploadTicket = service.createAttachmentTicket(auth, new CommandMeta(RUN + "-inline-content-ticket", RUN), scope, "inline.bin",
                    "application/octet-stream", inline.length, ContentDigests.sha256(inline)).block(DEADLINE).value();
            var completeMeta = new CommandMeta(RUN + "-inline-complete", RUN);
            assertEquals(com.arte.article.contract.ArticleErrorCode.ATTACHMENT_UPLOAD_MISMATCH, assertThrows(ArticleFailure.class,
                    () -> service.completeAttachment(auth, completeMeta, scope, uploadTicket.id(),
                            new java.io.ByteArrayInputStream(new byte[]{0, 1, 2}), 3).block(DEADLINE)).code());
            assertEquals("UPLOADING", jdbc.queryForObject("SELECT state FROM arte_article_attachment WHERE id = ?", String.class, uploadTicket.id()));
            var completed = service.completeAttachment(auth, completeMeta, scope, uploadTicket.id(),
                    new java.io.ByteArrayInputStream(inline), inline.length).block(DEADLINE);
            assertEquals("READY", completed.value().state());
            assertEquals(1L, completed.resultVersion());
            assertArrayEquals(inline, jdbc.queryForObject("SELECT payload FROM arte_article_attachment WHERE id = ?", byte[].class, uploadTicket.id()));
            assertEquals(CommandDeliveryEnum.REPLAYED, service.completeAttachment(auth, completeMeta, scope, uploadTicket.id(),
                    new java.io.ByteArrayInputStream(inline), -1).block(DEADLINE).delivery());
            byte[] chunked = new byte[com.arte.article.application.ArticleAttachmentService.INLINE_BYTES + 1];
            chunked[chunked.length - 1] = 4;
            var chunkTicket = service.createAttachmentTicket(auth, new CommandMeta(RUN + "-chunked-ticket", RUN), scope, "chunked.bin",
                    "application/octet-stream", chunked.length, ContentDigests.sha256(chunked)).block(DEADLINE).value();
            var chunkDone = service.completeAttachment(auth, new CommandMeta(RUN + "-chunked-complete", RUN), scope, chunkTicket.id(),
                    new java.io.ByteArrayInputStream(chunked), chunked.length).block(FIXTURE_DEADLINE);
            assertEquals("READY", chunkDone.value().state());
            assertEquals("LOCAL_PARTS", jdbc.queryForObject("SELECT storage_state FROM arte_article_attachment WHERE id = ?", String.class, chunkTicket.id()));
            assertEquals(com.arte.article.application.ArticleAttachmentService.partCount(chunked.length),
                    countOrganizationRows("arte_article_attachment_part", "attachment_id", chunkTicket.id()));
            assertEquals(chunked.length, db.sql("SELECT SUM(OCTET_LENGTH(payload)) FROM arte_article_attachment_part WHERE attachment_id = :id")
                    .bind("id", chunkTicket.id()).mapValue(Long.class).one().block(DEADLINE));
            var file = queries.attachmentDownload(auth, scope, chunkTicket.id(), null, null, null).block(DEADLINE);
            assertEquals("chunked.bin", file.name());
            assertEquals(chunked.length, file.size());
            var range = file.bytes().apply(chunked.length - 2L, 2L).collectList().block(DEADLINE);
            assertEquals(2, range.size());
            assertArrayEquals(new byte[]{0}, range.getFirst());
            assertArrayEquals(new byte[]{4}, range.getLast());
            assertArrayEquals(new byte[]{0}, file.bytes().apply(chunked.length - 2L, 2L).take(1).blockLast(DEADLINE));
            var small = queries.attachmentDownload(auth, scope, uploadTicket.id(), null, null, null).block(DEADLINE);
            assertArrayEquals(new byte[]{'b'}, small.bytes().apply(1L, 1L).blockLast(DEADLINE));
            assertEquals(com.arte.article.contract.ArticleErrorCode.NOT_FOUND, assertThrows(ArticleFailure.class, () ->
                    queries.attachmentDownload(authenticationFor(TARGET), scope, uploadTicket.id(), null, null, null)
                            .block(DEADLINE)).code());
        } finally {
            db.sql("""
                    DELETE FROM arte_platform_resource_grant WHERE resource_key IN
                        (SELECT resource_key FROM arte_platform_resource_access WHERE tenant_id = :tenant)
                    """).bind("tenant", scope.tenantId()).then()
                    .then(db.sql("""
                            DELETE FROM arte_article_attachment_part WHERE attachment_id IN
                                (SELECT id FROM arte_article_attachment WHERE tenant_id = :tenant)
                            """).bind("tenant", scope.tenantId()).then())
                    .thenMany(Flux.fromIterable(List.of("arte_platform_resource_access", "arte_article_attachment"))
                            .concatMap(table -> db.sql("DELETE FROM " + table + " WHERE tenant_id = :tenant").bind("tenant", scope.tenantId()).then()))
                    .then(purgeWorkspaceTenant(scope.tenantId(), subject)).block(FIXTURE_DEADLINE);
        }
    }

    @Test
    void articleFolderCreationAndDetailRecheckPolicyAndParentVisibility() {
        var rules = new RbacIdentityProvider(null, null, null,
                new PlatformIdentityProperties(true, 0L, List.of()), List::of, Clock.systemUTC());
        var identities = new R2dbcRbacIdentityService(db, transactions, rules);
        var json = new PlatformJson();
        var receipts = new R2dbcCommandReceiptStore(db, transactions, json);
        var revisions = new R2dbcArticleRevisionCommands(db, transactions, identities, receipts, json,
                () -> UUID.randomUUID().toString(), context.getBean(PublicOutboxStore.class), new ArticleDocumentCodec(ArticleContentLimits.defaults()),
                Clock.systemUTC(), true, false, false, false, false, false, false,
                new StaticListableBeanFactory().getBeanProvider(com.arte.article.spi.ArticlePrivateObjectStore.class));
        var queries = new R2dbcArticleWritingQueries(db, transactions, identities, receipts, revisions, json, false);
        var auth = authentication(actorCreatedAt, "user:list");
        String subject = transactions.required(() -> identities.requireCurrentActor(auth)).block(DEADLINE).actor().principal().subjectId();
        var scope = new Scope(RUN + "-article-folder-tenant", RUN + "-article-folder-space");
        var rootMeta = new CommandMeta(RUN + "-create-root", RUN);
        var childMeta = new CommandMeta(RUN + "-create-child", RUN);
        var type = com.arte.core.constant.platform.PlatformResourceTypes.ARTICLE_FOLDER;
        try {
            seedRenameWorkspace(scope, subject, json).block(DEADLINE);
            var original = DefaultWorkspacePolicies.conservativePersonalDefaults().personalTenant(scope.tenantId()).rules();
            assertEquals(PlatformErrorCodeEnum.POLICY_DENIED, assertThrows(PlatformException.class,
                    () -> revisions.createFolder(auth, rootMeta, scope, "Root", null, 0).block(DEADLINE)).getCode());
            var allowed = new HashSet<>(original.allowedCreationTypes());
            allowed.add(type);
            String policy = json.write(new PolicyRules(allowed, original.extraCreationRoles(), original.guestAiAllowed(),
                    original.personalCredentialsAllowed(), original.allowedProtocols(), original.allowedProviders(), original.allowedDestinations(),
                    original.exportTypes(), original.egressTypes(), original.shareTargetKinds()));
            db.sql("UPDATE arte_platform_tenant_policy SET rules = :rules WHERE tenant_id = :tenant")
                    .bind("tenant", scope.tenantId()).bind("rules", policy).then()
                    .then(scopeSql(scope, "UPDATE arte_platform_workspace_policy SET rules = :rules WHERE tenant_id = :tenant AND workspace_id = :workspace")
                            .bind("rules", policy).then()).block(DEADLINE);

            assertEquals("folder rollback", assertThrows(IllegalStateException.class, () -> transactions.required(() ->
                    revisions.createFolder(auth, rootMeta, scope, "Root", null, 0)
                            .then(Mono.error(new IllegalStateException("folder rollback")))).block(DEADLINE)).getMessage());
            for (String table : List.of("arte_article_folder", "arte_platform_resource_access", "arte_platform_command", "arte_platform_audit")) {
                assertEquals(0L, countOrganizationRows(table, "tenant_id", scope.tenantId()));
            }
            var parents = Mono.zip(revisions.createFolder(auth, rootMeta, scope, "Root", null, 0),
                    revisions.createFolder(auth, rootMeta, scope, "Root", null, 0)).block(FIXTURE_DEADLINE);
            var parent = parents.getT1();
            assertEquals(parent.operationId(), parents.getT2().operationId());
            assertEquals(Set.of(CommandDeliveryEnum.APPLIED, CommandDeliveryEnum.REPLAYED), Set.of(parent.delivery(), parents.getT2().delivery()));
            assertEquals(PlatformErrorCodeEnum.IDEMPOTENCY_CONFLICT, assertThrows(PlatformException.class,
                    () -> revisions.createFolder(auth, rootMeta, scope, "Different", null, 0).block(DEADLINE)).getCode());
            String parentId = parent.value().id();
            var child = revisions.createFolder(auth, childMeta, scope, "Child", parentId, 7).block(DEADLINE);
            String childId = child.value().id();
            assertEquals(child.value(), queries.folder(auth, scope, childId).block(DEADLINE));
            assertEquals(7L, child.value().rank());
            assertEquals(Set.of(parentId, childId), queries.folderOptions(auth, scope, null, true).block(DEADLINE).items().stream()
                    .map(ArticleWriting.FolderOption::id).collect(java.util.stream.Collectors.toSet()));
            assertEquals(4L, countOrganizationRows("arte_platform_command", "tenant_id", scope.tenantId()));
            assertEquals(4L, countOrganizationRows("arte_platform_audit", "tenant_id", scope.tenantId()));
            assertEquals(2L, db.sql("""
                    SELECT COUNT(*) FROM arte_platform_outbox WHERE event_type = 'article:folder:created'
                      AND JSON_UNQUOTE(JSON_EXTRACT(event, '$.scope.tenantId')) = :tenant
                    """).bind("tenant", scope.tenantId()).mapValue(Long.class).one().block(DEADLINE));

            db.sql("UPDATE arte_article_folder SET parent_id = id WHERE id = :id").bind("id", parentId).then().block(DEADLINE);
            assertThrows(IllegalArgumentException.class, () -> revisions.createFolder(auth, new CommandMeta(RUN + "-cycle", RUN),
                    scope, "Cycle", parentId, 0).block(DEADLINE));
            db.sql("UPDATE arte_article_folder SET parent_id = NULL WHERE id = :id").bind("id", parentId).then().block(DEADLINE);
            String parentKey = PlatformJson.resourceKey(new ResourceRef(scope.tenantId(), type, parentId));
            db.sql("DELETE FROM arte_platform_resource_grant WHERE resource_key = :key").bind("key", parentKey).then().block(DEADLINE);
            var visibleChild = queries.folder(auth, scope, childId).block(DEADLINE);
            assertNull(visibleChild.parentId());
            assertEquals(child.value().id(), visibleChild.id());
            assertEquals(com.arte.article.contract.ArticleErrorCode.NOT_FOUND, assertThrows(com.arte.article.contract.ArticleFailure.class,
                    () -> queries.folder(auth, scope, parentId).block(DEADLINE)).code());
            assertEquals(PlatformErrorCodeEnum.ACCESS_DENIED, assertThrows(PlatformException.class,
                    () -> revisions.createFolder(auth, childMeta, scope, "Child", parentId, 7).block(DEADLINE)).getCode());

            var alsoAllowed = Flux.range(1, 30).concatMap(i -> revisions.createFolder(auth, new CommandMeta(RUN + "-option-" + i, RUN),
                            scope, "Option " + i, null, 0).map(receipt -> receipt.value().id()))
                    .collect(java.util.stream.Collectors.toCollection(HashSet::new)).block(FIXTURE_DEADLINE);
            alsoAllowed.add(childId);
            scopeSql(scope, """
                    INSERT INTO arte_article_folder (id, tenant_id, workspace_id, name, sort_rank, state, version, created_by, updated_by, created_at, updated_at)
                    WITH RECURSIVE seq (n) AS (SELECT 1 UNION ALL SELECT n + 1 FROM seq WHERE n < 250)
                    SELECT CONCAT(:prefix, LPAD(n, 4, '0')), :tenant, :workspace, 'Hidden', n, 'ACTIVE', 0,
                           :subject, :subject, UTC_TIMESTAMP(6), UTC_TIMESTAMP(6) FROM seq
                    """).bind("prefix", "000-" + RUN + "-").bind("subject", subject).then().block(DEADLINE);
            var scanned = queries.folderOptions(auth, scope, null, true).block(DEADLINE);
            assertTrue(scanned.items().isEmpty());
            assertNotNull(scanned.nextCursor());
            assertThrows(IllegalArgumentException.class,
                    () -> queries.folderOptions(auth, scope, scanned.nextCursor(), false).block(DEADLINE));
            var page = queries.folderOptions(auth, scope, scanned.nextCursor(), true).block(DEADLINE);
            assertEquals(30, page.items().size());
            assertNotNull(page.nextCursor());
            var last = queries.folderOptions(auth, scope, page.nextCursor(), true).block(DEADLINE);
            assertEquals(1, last.items().size());
            assertNull(last.nextCursor());
            var ids = new HashSet<>(page.items().stream().map(ArticleWriting.FolderOption::id).toList());
            assertTrue(ids.add(last.items().getFirst().id()));
            assertEquals(alsoAllowed, ids);
            var rootFolders = queries.folders(auth, scope, null, new PageQuery(1, 5), false).block(DEADLINE);
            assertEquals(5, rootFolders.folders().size());
            assertTrue(rootFolders.articles().isEmpty());
            assertTrue(rootFolders.folders().stream().allMatch(folder -> alsoAllowed.contains(folder.id()) && folder.parentId() == null));
            assertEquals(com.arte.article.contract.ArticleErrorCode.NOT_FOUND, assertThrows(com.arte.article.contract.ArticleFailure.class,
                    () -> queries.folders(auth, scope, parentId, new PageQuery(1, 5), false).block(DEADLINE)).code());
            var rename = revisions.changeFolder(auth, new CommandMeta(RUN + "-folder-no-change", RUN), scope, childId, 0, "rename", "Child",
                    null, null, null).block(DEADLINE);
            assertEquals(0L, rename.resultVersion());
            assertNull(rename.value().parentId());
            String folderRule = RUN + "-folder-retirement-rule";
            scopeSql(scope, """
                    INSERT INTO arte_article_share_rule (id, tenant_id, workspace_id, container_kind, container_id, recipient_kind,
                        recipient_value, mode, version, created_by)
                    VALUES (:rule, :tenant, :workspace, :kind, :container, 'SPACE', '', 'AUTOMATIC', 0, :actor)
                    """).bind("rule", folderRule).bind("kind", type.value()).bind("container", childId).bind("actor", subject).then().block(DEADLINE);
            var trashedChild = revisions.changeFolder(auth, new CommandMeta(RUN + "-trash-folder", RUN), scope, childId, 0, "trash", null,
                    null, null, null).block(DEADLINE);
            assertEquals(1L, trashedChild.resultVersion());
            assertEquals("REVOKED", db.sql("SELECT mode FROM arte_article_share_rule WHERE id = :id")
                    .bind("id", folderRule).mapValue(String.class).one().block(DEADLINE));
            var trashedFolders = queries.folders(auth, scope, null, new PageQuery(1, 5), true).block(DEADLINE);
            assertEquals(List.of(childId), trashedFolders.folders().stream().map(com.arte.article.contract.ArticleOrganization.Folder::id).toList());
            assertNull(trashedFolders.folders().getFirst().parentId());
            assertTrue(trashedFolders.articles().isEmpty());
            var restoredChild = revisions.changeFolder(auth, new CommandMeta(RUN + "-restore-folder", RUN), scope, childId, 1, "restore", null,
                    null, null, null).block(DEADLINE);
            assertEquals(2L, restoredChild.resultVersion());
            assertNull(restoredChild.value().parentId());
            String newParent = rootFolders.folders().getFirst().id();
            var placement = new com.arte.article.contract.ArticleOrganization.DropPlacement(scope,
                    com.arte.article.contract.ArticleOrganization.DropSide.INSIDE, null);
            var moveMeta = new CommandMeta(RUN + "-move-folder", RUN);
            assertEquals("folder move rollback", assertThrows(IllegalStateException.class, () -> transactions.required(() ->
                    revisions.changeFolder(auth, moveMeta, scope, childId, 2, "move", null, newParent, null, placement)
                            .then(Mono.error(new IllegalStateException("folder move rollback")))).block(DEADLINE)).getMessage());
            assertNull(queries.folder(auth, scope, childId).block(DEADLINE).parentId());
            var moved = revisions.changeFolder(auth, moveMeta, scope, childId, 2, "move", null, newParent, null, placement).block(DEADLINE);
            assertEquals(newParent, moved.value().parentId());
            assertEquals(CommandDeliveryEnum.REPLAYED, revisions.changeFolder(auth, moveMeta, scope, childId, 2, "move", null,
                    newParent, null, placement).block(DEADLINE).delivery());
            assertThrows(IllegalArgumentException.class, () -> revisions.changeFolder(auth, new CommandMeta(RUN + "-move-cycle", RUN),
                    scope, newParent, 0, "move", null, childId, null, null).block(DEADLINE));
            assertEquals(com.arte.article.contract.ArticleErrorCode.VERSION_CONFLICT, assertThrows(com.arte.article.contract.ArticleFailure.class,
                    () -> revisions.changeFolder(auth, new CommandMeta(RUN + "-trash-parent", RUN), scope, newParent, 0, "trash", null, null,
                            null, null).block(DEADLINE)).code());

            var collectionMeta = new CommandMeta(RUN + "-create-collection", RUN);
            String cover = "https://example.com/cover.png";
            assertEquals("collection rollback", assertThrows(IllegalStateException.class, () -> transactions.required(() ->
                    revisions.createCollection(auth, collectionMeta, scope, "Collection", "Description", cover)
                            .then(Mono.error(new IllegalStateException("collection rollback")))).block(DEADLINE)).getMessage());
            assertEquals(0L, countOrganizationRows("arte_article_collection", "tenant_id", scope.tenantId()));
            var collections = Mono.zip(revisions.createCollection(auth, collectionMeta, scope, "Collection", "Description", cover),
                    revisions.createCollection(auth, collectionMeta, scope, "Collection", "Description", cover)).block(FIXTURE_DEADLINE);
            var collection = collections.getT1();
            assertEquals(collection.operationId(), collections.getT2().operationId());
            assertEquals(Set.of(CommandDeliveryEnum.APPLIED, CommandDeliveryEnum.REPLAYED),
                    Set.of(collection.delivery(), collections.getT2().delivery()));
            assertEquals(PlatformErrorCodeEnum.IDEMPOTENCY_CONFLICT, assertThrows(PlatformException.class,
                    () -> revisions.createCollection(auth, collectionMeta, scope, "Different", "Description", cover).block(DEADLINE)).getCode());
            var ref = collection.value().collection().resource();
            var container = new com.arte.article.contract.ArticleOrganization.Container(scope, ref);
            assertEquals(collection.value(), queries.collection(auth, container).block(DEADLINE));
            assertEquals(cover, collection.value().cover());
            assertEquals(0L, collection.value().collection().membershipVersion());
            assertEquals(1L, db.sql("""
                    SELECT COUNT(*) FROM arte_platform_outbox WHERE event_type = 'article:collection:created'
                      AND JSON_UNQUOTE(JSON_EXTRACT(event, '$.scope.tenantId')) = :tenant
                    """).bind("tenant", scope.tenantId()).mapValue(Long.class).one().block(DEADLINE));
            var secondCollection = revisions.createCollection(auth, new CommandMeta(RUN + "-create-collection-2", RUN), scope,
                    "Second collection", null, null).block(DEADLINE).value();
            scopeSql(scope, """
                    INSERT INTO arte_article_collection (id, tenant_id, workspace_id, name, description, cover_ref, state,
                        version, membership_version, created_by, updated_at)
                    WITH RECURSIVE seq (n) AS (SELECT 1 UNION ALL SELECT n + 1 FROM seq WHERE n < 105)
                    SELECT CONCAT(:prefix, LPAD(n, 4, '0')), :tenant, :workspace, 'Hidden', '', NULL, 'ACTIVE', 0, 0,
                           :subject, UTC_TIMESTAMP(6) FROM seq
                    """).bind("prefix", "000-" + RUN + "-").bind("subject", subject).then().block(DEADLINE);
            var firstCollectionPage = queries.collections(auth, scope, new PageQuery(1, 1), false).block(DEADLINE);
            var secondCollectionPage = queries.collections(auth, scope, new PageQuery(2, 1), false).block(DEADLINE);
            assertEquals(2L, firstCollectionPage.total());
            assertEquals(2L, secondCollectionPage.total());
            assertEquals(Set.of(collection.value(), secondCollection),
                    Set.of(firstCollectionPage.records().getFirst(), secondCollectionPage.records().getFirst()));
            assertEquals(0L, queries.collections(auth, scope, new PageQuery(1, 10), true).block(DEADLINE).total());
            String trashedId = secondCollection.collection().resource().resourceId();
            var trashedTarget = new com.arte.article.contract.ArticleOrganization.Container(scope, secondCollection.collection().resource());
            String automaticRule = RUN + "-auto-collection-rule";
            scopeSql(scope, """
                    INSERT INTO arte_article_share_rule (id, tenant_id, workspace_id, container_kind, container_id, recipient_kind,
                        recipient_value, mode, version, created_by)
                    VALUES (:rule, :tenant, :workspace, :kind, :collection, 'SPACE', '', 'AUTOMATIC', 0, :subject)
                    """).bind("rule", automaticRule).bind("kind", trashedTarget.resource().type().value())
                    .bind("collection", trashedId).bind("subject", subject).then().block(DEADLINE);
            var trashMeta = new CommandMeta(RUN + "-trash-collection", RUN);
            assertEquals("collection trash rollback", assertThrows(IllegalStateException.class, () -> transactions.required(() ->
                    revisions.updateCollection(auth, trashMeta, trashedTarget, 0, null, null, null, "trash")
                            .then(Mono.error(new IllegalStateException("collection trash rollback")))).block(DEADLINE)).getMessage());
            assertEquals("AUTOMATIC", db.sql("SELECT mode FROM arte_article_share_rule WHERE id = :id")
                    .bind("id", automaticRule).mapValue(String.class).one().block(DEADLINE));
            var trash = revisions.updateCollection(auth, trashMeta, trashedTarget, 0, null, null, null, "trash").block(DEADLINE);
            assertEquals(1L, trash.resultVersion());
            assertEquals(Map.of("mode", "REVOKED", "version", 1L), db.sql("SELECT mode, version FROM arte_article_share_rule WHERE id = :id")
                    .bind("id", automaticRule).fetch().one().block(DEADLINE));
            assertEquals(1L, db.sql("SELECT acl_version FROM arte_platform_resource_access WHERE resource_key = :key")
                    .bind("key", PlatformJson.resourceKey(trashedTarget.resource())).mapValue(Long.class).one().block(DEADLINE));
            var trashed = queries.collections(auth, scope, new PageQuery(1, 10), true).block(DEADLINE);
            assertEquals(1L, trashed.total());
            assertEquals(trashedId, trashed.records().getFirst().collection().resource().resourceId());
            assertEquals(1L, trashed.records().getFirst().collection().version());
            assertEquals(List.of(collection.value()), queries.collections(auth, scope, new PageQuery(1, 10), false).block(DEADLINE).records());
            var restored = revisions.updateCollection(auth, new CommandMeta(RUN + "-restore-collection", RUN), trashedTarget, 1,
                    null, null, null, "restore").block(DEADLINE);
            assertEquals(2L, restored.resultVersion());
            assertEquals(0L, queries.collections(auth, scope, new PageQuery(1, 10), true).block(DEADLINE).total());
            assertEquals("REVOKED", db.sql("SELECT mode FROM arte_article_share_rule WHERE id = :id")
                    .bind("id", automaticRule).mapValue(String.class).one().block(DEADLINE));
            var updateMeta = new CommandMeta(RUN + "-update-collection", RUN);
            var modified = revisions.updateCollection(auth, updateMeta, trashedTarget, 2, "Renamed", "New description", cover, "update").block(DEADLINE);
            assertEquals(3L, modified.resultVersion());
            assertEquals("Renamed", modified.value().collection().name());
            assertEquals(cover, modified.value().cover());
            assertEquals(CommandDeliveryEnum.REPLAYED, revisions.updateCollection(auth, updateMeta, trashedTarget, 2,
                    "Renamed", "New description", cover, "update").block(DEADLINE).delivery());
            assertEquals(3L, revisions.updateCollection(auth, new CommandMeta(RUN + "-collection-no-change", RUN), trashedTarget, 3,
                    "Renamed", "New description", cover, "update").block(DEADLINE).resultVersion());
            assertEquals(com.arte.article.contract.ArticleErrorCode.VERSION_CONFLICT, assertThrows(com.arte.article.contract.ArticleFailure.class,
                    () -> revisions.updateCollection(auth, new CommandMeta(RUN + "-collection-stale", RUN), trashedTarget, 2,
                            "Stale", "", null, "update").block(DEADLINE)).code());
            db.sql("DELETE FROM arte_platform_resource_grant WHERE resource_key = :key").bind("key", PlatformJson.resourceKey(ref))
                    .then().block(DEADLINE);
            assertEquals(List.of(modified.value()), queries.collections(auth, scope, new PageQuery(1, 10), false).block(DEADLINE).records());
            assertEquals(com.arte.article.contract.ArticleErrorCode.NOT_FOUND, assertThrows(com.arte.article.contract.ArticleFailure.class,
                    () -> queries.collection(auth, container).block(DEADLINE)).code());
            assertEquals(PlatformErrorCodeEnum.ACCESS_DENIED, assertThrows(PlatformException.class,
                    () -> revisions.createCollection(auth, collectionMeta, scope, "Collection", "Description", cover).block(DEADLINE)).getCode());
        } finally {
            db.sql("""
                    DELETE FROM arte_platform_resource_grant WHERE resource_key IN
                        (SELECT resource_key FROM arte_platform_resource_access WHERE tenant_id = :tenant)
                    """).bind("tenant", scope.tenantId()).then()
                    .then(db.sql("DELETE FROM arte_platform_resource_access WHERE tenant_id = :tenant").bind("tenant", scope.tenantId()).then())
                    .then(db.sql("UPDATE arte_article_folder SET parent_id = NULL WHERE tenant_id = :tenant").bind("tenant", scope.tenantId()).then())
                    .then(db.sql("DELETE FROM arte_article_folder WHERE tenant_id = :tenant").bind("tenant", scope.tenantId()).then())
                    .then(db.sql("DELETE FROM arte_article_share_rule WHERE tenant_id = :tenant").bind("tenant", scope.tenantId()).then())
                    .then(db.sql("DELETE FROM arte_article_collection WHERE tenant_id = :tenant").bind("tenant", scope.tenantId()).then())
                    .then(purgeWorkspaceTenant(scope.tenantId(), subject)).block(FIXTURE_DEADLINE);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void modelDispatchReadsCurrentBudgetRulesAndDefinitionsInCallerTransaction(boolean paidTool) {
        var provider = new RbacIdentityProvider(null, null, null,
                new PlatformIdentityProperties(true, 0L, List.of()), List::of, Clock.systemUTC());
        var identities = new R2dbcRbacIdentityService(db, transactions, provider);
        var json = new PlatformJson();
        var control = new R2dbcModelDispatchControl(db, transactions, identities, json, Clock.systemUTC());
        var current = transactions.required(() -> identities.requireCurrentActor(authentication(actorCreatedAt, "user:list"))).block(DEADLINE);
        var principal = ExecutionPrincipal.from(current.actor().principal(), ACTOR);
        var scope = new Scope(RUN + "-rule-tenant", RUN + "-rule-space");
        var owner = new ExecutionOwner(scope.tenantId(), scope.workspaceId(), principal.subjectId());
        var price = PlatformToolBillingIntegrationTest.PRICE;
        var rate = paidTool ? price.rate() : new DefinitionRef("rate", RUN + "-dispatch", "1");
        var money = new Money(BigDecimal.ONE, Currency.getInstance("CNY"));
        var budget = new ControlConfiguration.Budget(RUN + "-dispatch-budget", owner, money, rate);
        var actor = new ExecutionContext(RUN + "-rule-dispatch", RUN, new ExecutionAuthorization(principal, scope.tenantId(), scope.workspaceId(),
                Set.of("ai:invoke"), RUN), Instant.now().plusSeconds(600), null, budget.budgetRef(), RUN, RUN + "-dispatch-key");
        var settings = new AiControlData.WorkspaceConfiguration(scope, true, List.of(), 1, 0);
        var rules = new AiControlData.BudgetRules(scope, List.of(new AiControlData.BudgetPreset(rate, money)), 0);
        var revoked = new AiControlData.BudgetRules(scope, List.of(), 1);
        var catalog = new AiControlData.Catalog(List.of(), List.of(), List.of(),
                List.of(paidTool ? new ControlConfiguration.Rate(rate, null, null, price.perCall())
                        : new ControlConfiguration.Rate(rate, money, money, null)), List.of(), List.of(),
                new AiControlData.Preset(false, List.of(), List.of()));
        assertThrows(IllegalStateException.class, () -> control.requireBudget(actor, rate).block(DEADLINE));
        var rollback = assertThrows(IllegalStateException.class, () -> transactions.required(() ->
                seedRenameWorkspace(scope, principal.subjectId(), json)
                        .then(scopeSql(scope, """
                                INSERT INTO arte_ai_workspace_configuration (tenant_id, workspace_id, payload, version)
                                VALUES (:tenant, :workspace, :settings, 0)
                                """).bind("settings", json.write(settings)).then())
                        .then(scopeSql(scope, """
                                INSERT INTO arte_ai_workspace_budget_rule (tenant_id, workspace_id, payload, version)
                                VALUES (:tenant, :workspace, :rules, 0)
                                """).bind("rules", json.write(rules)).then())
                        .then(scopeSql(scope, """
                                INSERT INTO arte_ai_budget_definition (budget_ref, tenant_id, workspace_id, subject_id, payload, version)
                                VALUES (:budget, :tenant, :workspace, :subject, :payload, 0)
                                """).bind("budget", budget.budgetRef()).bind("subject", principal.subjectId()).bind("payload", json.write(budget)).then())
                        .then(seedDispatchCatalog(catalog, principal.subjectId(), json))
                        .then(control.requireBudget(actor, rate).doOnNext(found -> {
                            assertEquals(budget.budgetRef(), found.budgetRef());
                            assertEquals(rate, found.rate());
                            assertEquals(owner, found.owner());
                            assertEquals(money, found.limit());
                        }).switchIfEmpty(Mono.error(new AssertionError("Expected an active budget definition"))))
                        .then(paidTool ? verifyPaidToolPreflight(control, identities, json, actor, money) : Mono.empty())
                        .then(scopeSql(scope, """
                                UPDATE arte_ai_workspace_budget_rule SET payload = :rules, version = 1
                                WHERE tenant_id = :tenant AND workspace_id = :workspace
                                """).bind("rules", json.write(revoked)).then())
                        .then(control.requireBudget(actor, rate)
                                .flatMap(found -> Mono.error(new AssertionError("Revoked budget remains executable")))
                                .onErrorResume(AdmissionException.class, denied -> {
                                    assertEquals(com.arte.core.enums.ResultCodeEnum.AI_BUDGET_NOT_AVAILABLE, denied.getResultCode());
                                    return Mono.error(new IllegalStateException("rollback budget authority fixture"));
                                }))).block(FIXTURE_DEADLINE));
        assertEquals("rollback budget authority fixture", rollback.getMessage());
        assertEquals(0L, countOrganizationRows("arte_ai_workspace_budget_rule", "tenant_id", scope.tenantId()));
    }

    private Mono<Void> verifyPaidToolPreflight(R2dbcModelDispatchControl control, R2dbcRbacIdentityService identities, PlatformJson json,
                                               ExecutionContext actor, Money limit) {
        var clock = Clock.systemUTC();
        var codec = new JacksonExecutionRecordCodec();
        var contract = new PlatformToolBillingIntegrationTest.Contract(new LocalTextTools(clock));
        var nativeAccess = new R2dbcToolUseAuthorization(db, transactions, identities, json, clock);
        var budgets = new R2dbcBudgetSettlementService(db, transactions, codec, new LocalExecutionEventNotifier());
        var paid = new PlatformPaidToolAccess(null, contract.registry(), null, null);
        ReflectionTestUtils.invokeMethod(paid, "reactive", nativeAccess, control, budgets);
        var owner = com.arte.ainew.common.execution.ExecutionOwners.from(actor);
        var tool = contract.revision().tool();
        var rate = tool.price().rate();
        var account = new BudgetCommands.Account(actor.budgetRef(), owner, limit,
                new Money(BigDecimal.ZERO, limit.currency()), new Money(BigDecimal.ZERO, limit.currency()), rate, 0);
        var binding = new ToolBindingResolution(new DefinitionRef("binding", RUN, "p1-" + "a".repeat(64)), new DefinitionRef("binding", RUN, "r1"),
                owner, contract.revision(), "1".repeat(64), tool.defaultConfiguration(), ToolCatalogDigests.configuration(tool.defaultConfiguration()),
                tool.defaultPolicy(), Set.of(), Map.of());
        var arguments = new StructuredValue.ObjectValue(Map.of("text", new StructuredValue.StringValue("R2DBC paid authorization")));
        var input = new ToolAdmissionInput(binding.definition().id(), arguments, null, null, null, actor.budgetRef());
        var now = clock.instant().truncatedTo(ChronoUnit.MILLIS);
        var cutoff = now.plus(tool.defaultPolicy().timeout());
        var context = new ExecutionContext(actor.executionId(), actor.traceId(), actor.authorization(), cutoff,
                null, actor.budgetRef(), actor.releaseRef(), actor.idempotencyKey());
        var request = new InvocationRequest<>(tool.capability(), binding.definition(), CapabilityDescriptor.Kind.TOOL,
                new ToolInvocation(ToolAdmissionDigests.callId(owner, binding.definition().id(), context.idempotencyKey()), tool.definition(), arguments),
                new ExecutionOptions(cutoff, 1, tool.defaultPolicy().maxOutputBytes(), 0, 0, tool.defaultPolicy().timeout()), context);
        var snapshot = new ToolExecutionSnapshot(input, request, binding, tool.defaultPolicy(), contract.text.definitions().schemas(), now);
        return db.sql("INSERT INTO arte_ai_account (id_key, owner_key, workspace_snapshot) VALUES (:id, :owner, :snapshot)")
                .bind("id", CanonicalJson.key(account.budgetRef())).bind("owner", CanonicalJson.key(owner.tenantId(), owner.workspaceId(), owner.subjectId()))
                .bind("snapshot", codec.encode(account)).then()
                .then(db.sql("DELETE FROM arte_rbac_relation WHERE source = :actor").bind("actor", ACTOR).then())
                .then(grant(ACTOR, "user_to_operation", "aiTool:invoke"))
                .then(paid.authorize(input, context, binding)).switchIfEmpty(Mono.error(new AssertionError("Missing paid tool permit")))
                .flatMap(permit -> {
                    assertTrue(permit.supportsReactiveTransaction());
                    return permit.requireInReactiveTransaction(snapshot)
                            .then(db.sql("""
                                    INSERT INTO arte_ai_tool_price_guard (rate_key, blocked) VALUES (:rate, TRUE)
                                    ON DUPLICATE KEY UPDATE blocked = TRUE
                                    """).bind("rate", CanonicalJson.key(rate.toString())).then())
                            .then(permit.requireInReactiveTransaction(snapshot)
                                    .then(Mono.<Void>error(new AssertionError("Blocked tool rate remained executable")))
                                    .onErrorResume(AccessDeniedException.class, ignored -> Mono.empty()));
                });
    }

    @Test
    void modelDisplayAccessChecksUseOneSnapshotAndPreserveBatchOrder() {
        var clock = Clock.systemUTC();
        var json = new PlatformJson();
        var provider = new RbacIdentityProvider(null, null, null,
                new PlatformIdentityProperties(true, 0L, List.of()), List::of, clock);
        var identities = new R2dbcRbacIdentityService(db, transactions, provider);
        var auth = authentication(actorCreatedAt, "user:list");
        String subject = transactions.required(() -> identities.requireCurrentActor(auth)).block(DEADLINE).actor().principal().subjectId();
        var scope = new Scope(RUN + "-model-check-t", RUN + "-model-check-w");
        var ref = new ResourceRef(scope.tenantId(), com.arte.core.constant.platform.PlatformResourceTypes.MODEL, RUN + "-model-check");
        var ownership = new ResourceOwnership(ResourceOwnershipTypeEnum.WORKSPACE, scope.tenantId(), scope.workspaceId());
        var model = new ModelResource(ref, ownership, "Display fixture", subject, ModelResource.State.PUBLISHED, RUN + "-check-family", 1, Instant.now());
        var root = new ResourceAccess(ref, ownership, ResourceVisibilityEnum.EXPLICIT, 0);
        var use = com.arte.core.constant.platform.PlatformActions.MODEL_USE;
        var grant = new ResourceGrant(RUN + "-model-check-use", ref, new GrantTarget.Subject(subject,
                new CommandScope(scope.tenantId(), scope.workspaceId()), 0), use, GrantStateEnum.ACTIVE, null,
                GrantSourceEnum.CREATION, RUN, subject, Instant.now(), 0);
        String key = PlatformJson.resourceKey(ref);
        var acl = new com.arte.app.platform.ai.R2dbcModelAclOperations(db, transactions, identities, json, clock,
                new R2dbcCommandReceiptStore(db, transactions, json), context.getBean(PublicOutboxStore.class), () -> UUID.randomUUID().toString(), true);
        var beans = new StaticListableBeanFactory(Map.of("modelAclOperations", acl));
        var controller = new com.arte.app.web.controller.platform.ResourceAccessController(null, null, null, null, null,
                beans.getBeanProvider(com.arte.app.platform.ai.R2dbcModelAclOperations.class), null);
        var target = new com.arte.app.web.platform.ResourceAccessPayload.Target(scope, ref.type().value(), ref.resourceId());
        var missingTarget = new com.arte.app.web.platform.ResourceAccessPayload.Target(scope, ref.type().value(), RUN + "-missing-model-check");
        var allowed = new com.arte.app.web.platform.ResourceAccessPayload.CheckRequest(target, use.value());
        var unknown = new com.arte.app.web.platform.ResourceAccessPayload.CheckRequest(target, "model:unknown");
        var ungranted = new com.arte.app.web.platform.ResourceAccessPayload.CheckRequest(target, "model:edit");
        var missing = new com.arte.app.web.platform.ResourceAccessPayload.CheckRequest(missingTarget, use.value());
        var batch = new com.arte.app.web.platform.ResourceAccessPayload.BatchRequest(List.of(unknown, allowed, missing, ungranted, allowed));
        try {
            seedRenameWorkspace(scope, subject, json).then(scopeSql(scope, """
                            INSERT INTO arte_ai_model_resource (resource_key, tenant_id, resource_id, workspace_id, payload, version)
                            VALUES (:key, :tenant, :id, :workspace, :payload, 1)
                            """).bind("key", key).bind("id", ref.resourceId()).bind("payload", json.write(model)).then())
                    .then(scopeSql(scope, """
                            INSERT INTO arte_platform_resource_access (resource_key, tenant_id, workspace_id, resource_type, resource_id, payload, acl_version)
                            VALUES (:key, :tenant, :workspace, 'model', :id, :payload, 0)
                            """).bind("key", key).bind("id", ref.resourceId()).bind("payload", json.write(root)).then())
                    .then(db.sql("""
                            INSERT INTO arte_platform_resource_grant (id, resource_key, source_identity_digest, payload, version)
                            VALUES (:id, :key, :source, :payload, 0)
                            """).bind("id", grant.id()).bind("key", key).bind("source", PlatformJson.resourceGrantSourceKey(grant))
                            .bind("payload", json.write(grant)).then()).block(FIXTURE_DEADLINE);
            var locale = java.util.Locale.CHINA;
            assertTrue(controller.checkResourceAccess(auth, allowed, locale).block(DEADLINE).getData().allowed());
            var checks = controller.batchCheckResourceAccess(auth, batch, locale).block(DEADLINE).getData();
            assertEquals(List.of("UNKNOWN_ACTION", "ALLOWED", "NOT_FOUND", "ACTION_NOT_GRANTED", "ALLOWED"),
                    checks.stream().map(com.arte.app.web.platform.ResourceAccessPayload.CheckResult::reason).toList());
            db.sql("UPDATE arte_platform_resource_access SET acl_version = 1 WHERE resource_key = :key").bind("key", key).then().block(DEADLINE);
            assertEquals(PlatformErrorCodeEnum.AUTHORITY_UNAVAILABLE, assertThrows(PlatformException.class, () ->
                    controller.batchCheckResourceAccess(auth, batch, locale).block(DEADLINE)).getCode());
        } finally {
            db.sql("DELETE FROM arte_platform_resource_grant WHERE resource_key = :key").bind("key", key).then()
                    .then(db.sql("DELETE FROM arte_platform_resource_access WHERE resource_key = :key").bind("key", key).then())
                    .then(db.sql("DELETE FROM arte_ai_model_resource WHERE resource_key = :key").bind("key", key).then())
                    .then(purgeWorkspaceTenant(scope.tenantId(), subject)).block(FIXTURE_DEADLINE);
        }
    }

    @Test
    void modelDispatchRechecksPublicationCredentialAndAclInCallerTransaction() {
        var provider = new RbacIdentityProvider(null, null, null,
                new PlatformIdentityProperties(true, 0L, List.of()), List::of, Clock.systemUTC());
        var identities = new R2dbcRbacIdentityService(db, transactions, provider);
        var json = new PlatformJson();
        var control = new R2dbcModelDispatchControl(db, transactions, identities, json, Clock.systemUTC());
        var gateway = org.mockito.Mockito.mock(ModelGateway.class);
        var store = new R2dbcModelDispatchEligibility(db, transactions, control, json, Clock.systemUTC(), true,
                new StaticListableBeanFactory(Map.of("gateway", gateway)).getBeanProvider(ModelGateway.class));
        var current = transactions.required(() -> identities.requireCurrentActor(authentication(actorCreatedAt, "user:list"))).block(DEADLINE);
        var principal = ExecutionPrincipal.from(current.actor().principal(), ACTOR);
        String subject = principal.subjectId();
        var scope = new Scope(RUN + "-model-eligibility-t", RUN + "-model-eligibility-w");
        var actor = new ExecutionContext(RUN + "-eligible-model", RUN, new ExecutionAuthorization(principal, scope.tenantId(), scope.workspaceId(),
                Set.of("ai:invoke"), RUN), Instant.now().plusSeconds(90), null, RUN + "-model-budget", RUN, RUN + "-eligible-op");
        var ref = new ResourceRef(scope.tenantId(), com.arte.core.constant.platform.PlatformResourceTypes.MODEL, RUN + "-model");
        String family = DefaultModelPublicationService.family(ref);
        var template = new ConnectionDefinition(new DefinitionRef("connection", RUN + "-template", "1"), "deepseek",
                ChatCompletionsSseProtocolAdapter.DEFINITION, java.net.URI.create("https://example.com/v1"), null,
                ConnectionDefinition.State.ENABLED, Duration.ofSeconds(2), Duration.ofSeconds(30), 4096);
        var rateRef = new DefinitionRef("rate", RUN + "-model-rate", "1");
        var rate = new RateDefinition(rateRef, new Money(BigDecimal.ONE, Currency.getInstance("CNY")),
                new Money(BigDecimal.TWO, Currency.getInstance("CNY")), null);
        var at = Instant.parse("2026-01-01T00:00:00Z");
        var plan = new ReviewedModelPlan(new DefinitionRef("model-plan", RUN + "-reviewed-plan", "1"), "Fixture",
                template.definition(), "fixture-model", Set.of(CapabilityDescriptor.Feature.TEXT_INPUT, CapabilityDescriptor.Feature.STREAMING),
                4096, rateRef, at, subject, 1);
        var secret = new DefinitionRef("secret", "model-resource-" + RUN, "v1");
        var connection = new ConnectionDefinition(new DefinitionRef("connection", RUN + "-published-connection", "1"), template.providerId(),
                template.protocol(), template.endpoint(), secret, template.state(), template.connectTimeout(), template.responseTimeout(), template.maxResponseBytes());
        var binding = new ResolvedBinding(new DefinitionRef("binding", family, "v1"), ReviewedModelPlanChecks.metadata(plan).capability(),
                connection.definition(), plan.remoteModel(), plan.contextWindowTokens(), rateRef);
        var publication = new ModelPublication(ModelPublication.Source.RESOURCE, 1L, RUN, binding, connection, rate, plan.planRef(),
                ModelDrafts.CredentialKind.PERSONAL);
        var version = new ModelResourceVersion(ref, publication, subject, at);
        var release = new ModelPublications.Release(ref, scope, binding.definition(), plan.planRef(), template.definition(),
                ReviewedModelConnectionTemplates.templateDigest(template), ReviewedModelPlanChecks.digest(plan), ModelDrafts.CredentialKind.PERSONAL,
                1, 1, 1, secret, RUN + "-validation", 128, subject, at);
        var ownership = new ResourceOwnership(ResourceOwnershipTypeEnum.WORKSPACE, scope.tenantId(), scope.workspaceId());
        var resource = new ModelResource(ref, ownership, "Fixture", subject, ModelResource.State.PUBLISHED, family, 1, at);
        var credential = new ModelDrafts.Credential(ref, scope, secret, subject, "fixture", "fixture", false, 1, at);
        var revoked = new ModelDrafts.Credential(ref, scope, secret, subject, "fixture", null, true, 2, at);
        var acl = new ResourceAccess(ref, ownership, ResourceVisibilityEnum.EXPLICIT, 0);
        var grant = new ResourceGrant(RUN + "-model-grant", ref, new GrantTarget.Subject(subject, new CommandScope(scope.tenantId(), scope.workspaceId()), 0),
                com.arte.core.constant.platform.PlatformActions.MODEL_USE, GrantStateEnum.ACTIVE, null, GrantSourceEnum.CREATION, RUN, subject, at, 0);
        var manage = new ResourceGrant(RUN + "-model-manage", ref, grant.target(),
                com.arte.core.constant.platform.PlatformActions.RESOURCE_ACCESS_MANAGE, GrantStateEnum.ACTIVE, null, GrantSourceEnum.CREATION, RUN, subject, at, 0);
        var tenantRef = new ResourceRef(scope.tenantId(), ref.type(), RUN + "-tenant-model");
        var tenantOwnership = new ResourceOwnership(ResourceOwnershipTypeEnum.TENANT, scope.tenantId(), null);
        var tenantResource = new ModelResource(tenantRef, tenantOwnership, "Tenant fixture", subject, ModelResource.State.PUBLISHED,
                RUN + "-tenant-model-family", 0, at, scope);
        var tenantAcl = new ResourceAccess(tenantRef, tenantOwnership, ResourceVisibilityEnum.EXPLICIT, 0);
        var tenantManage = new ResourceGrant(RUN + "-tenant-model-manage", tenantRef,
                new GrantTarget.Subject(subject, new CommandScope(scope.tenantId(), null), 0),
                com.arte.core.constant.platform.PlatformActions.RESOURCE_ACCESS_MANAGE, GrantStateEnum.ACTIVE, null, GrantSourceEnum.CREATION, RUN, subject, at, 0);
        var tenantUse = new ResourceGrant(RUN + "-tenant-model-use", tenantRef, tenantManage.target(),
                com.arte.core.constant.platform.PlatformActions.MODEL_USE, GrantStateEnum.ACTIVE, null, GrantSourceEnum.CREATION, RUN, subject, at, 0);
        var managedQueries = new com.arte.app.platform.ai.R2dbcModelAclOperations(db, transactions, identities, json, Clock.systemUTC(),
                new R2dbcCommandReceiptStore(db, transactions, json), context.getBean(PublicOutboxStore.class), () -> UUID.randomUUID().toString(), true);
        var aclBeans = new StaticListableBeanFactory(Map.of("modelAclOperations", managedQueries));
        var http = new com.arte.app.web.controller.platform.ResourceAccessController(null, null, null, null, null,
                aclBeans.getBeanProvider(com.arte.app.platform.ai.R2dbcModelAclOperations.class), null);
        var modelTarget = new com.arte.app.web.platform.ResourceAccessPayload.Target(scope, ref.type().value(), ref.resourceId());
        var getRequest = new com.arte.app.web.platform.ResourceAccessPayload.GetRequest(modelTarget);
        var listRequest = new com.arte.app.web.platform.ResourceAccessPayload.ListRequest(modelTarget, 2L, 1L);
        var authentication = authentication(actorCreatedAt, "user:list");
        var locale = java.util.Locale.CHINA;
        var base = DefaultWorkspacePolicies.conservativePersonalDefaults().personalTenant(scope.tenantId()).rules();
        var allowed = new PolicyRules(base.allowedCreationTypes(), base.extraCreationRoles(), base.guestAiAllowed(), base.personalCredentialsAllowed(),
                Set.of(template.protocol().id()), Set.of(template.providerId()), Set.of(template.endpoint().getHost()),
                base.exportTypes(), base.egressTypes(), base.shareTargetKinds());
        var catalog = new AiControlData.Catalog(List.of(), List.of(), List.of(template),
                List.of(new ControlConfiguration.Rate(rateRef, rate.inputPerMillion(), rate.outputPerMillion(), null)), List.of(), List.of(),
                new AiControlData.Preset(false, List.of(), List.of()), Set.of(), List.of(plan));
        org.mockito.Mockito.when(gateway.supportsTextChat(binding, connection)).thenReturn(true);
        String resourceKey = PlatformJson.resourceKey(ref);
        var check = store.requireUse(actor, binding, connection);
        var approvedBudget = new AiControlData.BudgetRules(scope, List.of(new AiControlData.BudgetPreset(rateRef, rate.inputPerMillion())), 0);
        var marker = prepareModelDispatchMarker(json, control, store, actor, binding, connection, release, resource, rate);
        var shareRecipient = new com.arte.core.pojo.access.GrantRecipient.Subject(subject);
        var grantWorkspace = new com.arte.core.pojo.access.ResourceAccessCommands.GrantResource(
                new CommandMeta(RUN + "-workspace-model-grant", RUN), scope, ref, 0, shareRecipient,
                Set.of(com.arte.core.constant.platform.PlatformActions.MODEL_USE), null);
        var grantTenant = new com.arte.core.pojo.access.ResourceAccessCommands.GrantResource(
                new CommandMeta(RUN + "-tenant-model-grant", RUN), scope, tenantRef, 0, shareRecipient,
                Set.of(com.arte.core.constant.platform.PlatformActions.MODEL_USE), null);
        var tenantSharing = com.arte.ainew.pojo.model.ModelSharingPolicy.initial(tenantResource);
        var visibilityGrant = new com.arte.core.pojo.access.VisibilityGrant(new com.arte.core.pojo.access.GrantRecipient.Space(scope),
                Set.of(com.arte.core.constant.platform.PlatformActions.MODEL_USE), null);
        var visibilityMeta = new CommandMeta(RUN + "-model-visibility-shared", RUN);
        var sharedMode = new com.arte.core.pojo.access.ResourceAccessCommands.ChangeVisibility(visibilityMeta, scope, ref,
                1, ResourceVisibilityEnum.SPACE_SHARED, List.of(visibilityGrant));
        var duplicateMode = new com.arte.core.pojo.access.ResourceAccessCommands.ChangeVisibility(visibilityMeta, scope, ref,
                1, ResourceVisibilityEnum.SPACE_SHARED, List.of(visibilityGrant, visibilityGrant));
        var explicitMode = new com.arte.core.pojo.access.ResourceAccessCommands.ChangeVisibility(new CommandMeta(RUN + "-model-visibility-explicit", RUN),
                scope, ref, 2, ResourceVisibilityEnum.EXPLICIT, List.of());
        var revoke = new com.arte.core.pojo.access.ResourceAccessCommands.RevokeGrant(new CommandMeta(RUN + "-workspace-model-revoke", RUN),
                scope, ref, manage.id(), 3, 0);
        var revokeTenant = new com.arte.core.pojo.access.ResourceAccessCommands.RevokeGrant(new CommandMeta(RUN + "-tenant-model-revoke", RUN),
                scope, tenantRef, tenantManage.id(), 1, 0);
        var rollback = assertThrows(IllegalStateException.class, () -> transactions.required(() ->
                seedRenameWorkspace(scope, subject, json)
                        .then(db.sql("UPDATE arte_platform_tenant_policy SET rules = :rules WHERE tenant_id = :tenant")
                                .bind("rules", json.write(allowed)).bind("tenant", scope.tenantId()).then())
                        .then(scopeSql(scope, "UPDATE arte_platform_workspace_policy SET rules = :rules WHERE tenant_id = :tenant AND workspace_id = :workspace")
                                .bind("rules", json.write(allowed)).then())
                        .then(scopeSql(scope, """
                                INSERT INTO arte_ai_workspace_configuration (tenant_id, workspace_id, payload, version)
                                VALUES (:tenant, :workspace, :payload, 0)
                                """).bind("payload", json.write(new AiControlData.WorkspaceConfiguration(scope, true,
                                List.of(new ModelSelection(ref.resourceId(), binding.definition())), 1, 0))).then())
                        .then(scopeSql(scope, """
                                INSERT INTO arte_ai_workspace_budget_rule (tenant_id, workspace_id, payload, version)
                                VALUES (:tenant, :workspace, :payload, 0)
                                """).bind("payload", json.write(approvedBudget)).then())
                        .then(seedDispatchCatalog(catalog, subject, json))
                        .then(db.sql("UPDATE arte_ai_model_egress_policy SET payload = :payload WHERE id = 1")
                                .bind("payload", json.write(List.of("https://example.com"))).then())
                        .then(seedModelPublication(json, resource, version, release, credential))
                        .then(scopeSql(scope, """
                                INSERT INTO arte_platform_resource_access (resource_key, tenant_id, workspace_id, resource_type, resource_id, payload, acl_version)
                                VALUES (:key, :tenant, :workspace, 'model', :id, :payload, 0)
                                """).bind("key", resourceKey).bind("id", ref.resourceId()).bind("payload", json.write(acl)).then())
                        .then(db.sql("""
                                INSERT INTO arte_platform_resource_grant (id, resource_key, source_identity_digest, payload, version)
                                VALUES (:id, :key, :source, :payload, 0)
                                """).bind("id", grant.id()).bind("key", resourceKey).bind("source", PlatformJson.resourceGrantSourceKey(grant))
                                .bind("payload", json.write(grant)).then())
                        .then(http.getResourceAccess(authentication, getRequest, locale).doOnNext(unexpected -> fail("Model use cannot read ACL management"))
                                .onErrorResume(PlatformException.class, failure -> {
                                    assertEquals(PlatformErrorCodeEnum.ACCESS_DENIED, failure.getCode());
                                    return Mono.empty();
                                }))
                        .then(db.sql("""
                                INSERT INTO arte_platform_resource_grant (id, resource_key, source_identity_digest, payload, version)
                                VALUES (:id, :key, :source, :payload, 0)
                                """).bind("id", manage.id()).bind("key", resourceKey).bind("source", PlatformJson.resourceGrantSourceKey(manage))
                                .bind("payload", json.write(manage)).then())
                        .then(http.getResourceAccess(authentication, getRequest, locale).doOnNext(result -> assertEquals(ownership, result.getData().ownership())))
                        .then(http.listResourceGrants(authentication, listRequest, locale).doOnNext(result -> {
                            assertEquals(2L, result.getData().total());
                            assertEquals(manage.id(), result.getData().records().getFirst().id());
                        }))
                        .then(scopeSql(scope, """
                                INSERT INTO arte_ai_model_resource (resource_key, tenant_id, resource_id, workspace_id, payload, version)
                                VALUES (:key, :tenant, :resource, :workspace, :payload, 0)
                                """).bind("key", PlatformJson.resourceKey(tenantRef)).bind("resource", tenantRef.resourceId())
                                .bind("payload", json.write(tenantResource)).then())
                        .then(db.sql("""
                                INSERT INTO arte_platform_resource_access (resource_key, tenant_id, workspace_id, resource_type, resource_id, payload, acl_version)
                                VALUES (:key, :tenant, NULL, 'model', :id, :payload, 0)
                                """).bind("tenant", scope.tenantId()).bind("key", PlatformJson.resourceKey(tenantRef)).bind("id", tenantRef.resourceId())
                                .bind("payload", json.write(tenantAcl)).then())
                        .then(db.sql("""
                                INSERT INTO arte_platform_resource_grant (id, resource_key, source_identity_digest, payload, version)
                                VALUES (:id, :key, :source, :payload, 0)
                                """).bind("id", tenantManage.id()).bind("key", PlatformJson.resourceKey(tenantRef))
                                .bind("source", PlatformJson.resourceGrantSourceKey(tenantManage)).bind("payload", json.write(tenantManage)).then())
                        .then(managedQueries.get(authentication, scope, tenantRef).doOnNext(result -> assertEquals(tenantOwnership, result.ownership())))
                        .then(check.switchIfEmpty(Mono.error(new AssertionError("No qualified publication"))).doOnNext(value -> assertEquals(publication, value)))
                        .then(db.sql("UPDATE arte_ai_model_credential SET payload = :payload, version = 2 WHERE resource_key = :key")
                                .bind("payload", json.write(revoked)).bind("key", resourceKey).then())
                        .then(assertModelDispatchDenied(check))
                        .then(db.sql("UPDATE arte_ai_model_credential SET payload = :payload, version = 1 WHERE resource_key = :key")
                                .bind("payload", json.write(credential)).bind("key", resourceKey).then())
                        .then(db.sql("DELETE FROM arte_platform_resource_grant WHERE id = :id").bind("id", grant.id()).then())
                        .then(assertModelDispatchDenied(check))
                        .then(db.sql("""
                                INSERT INTO arte_platform_resource_grant (id, resource_key, source_identity_digest, payload, version)
                                VALUES (:id, :key, :source, :payload, 0)
                                """).bind("id", grant.id()).bind("key", resourceKey).bind("source", PlatformJson.resourceGrantSourceKey(grant))
                                .bind("payload", json.write(grant)).then())
                        .then(marker)
                        .then(managedQueries.grant(authentication, grantWorkspace).doOnNext(applied -> {
                            assertEquals(1L, applied.resultVersion());
                            assertEquals(GrantSourceEnum.MANAGEMENT, applied.value().grants().getFirst().source());
                        }))
                        .then(managedQueries.grant(authentication, grantWorkspace)
                                .doOnNext(replayed -> assertEquals(CommandDeliveryEnum.REPLAYED, replayed.delivery())))
                        .then(db.sql("""
                                INSERT INTO arte_platform_resource_grant (id, resource_key, source_identity_digest, payload, version)
                                VALUES (:id, :key, :source, :payload, 0)
                                """).bind("id", tenantUse.id()).bind("key", PlatformJson.resourceKey(tenantRef))
                                .bind("source", PlatformJson.resourceGrantSourceKey(tenantUse)).bind("payload", json.write(tenantUse)).then())
                        .then(managedQueries.grant(authentication, grantTenant).doOnNext(unexpected -> fail("Tenant model scope is required"))
                                .onErrorResume(PlatformException.class, failure -> {
                                    assertEquals(PlatformErrorCodeEnum.AUTHORITY_UNAVAILABLE, failure.getCode());
                                    return Mono.empty();
                                }))
                        .then(db.sql("""
                                INSERT INTO arte_ai_model_sharing (resource_key, tenant_id, payload, version)
                                VALUES (:key, :tenant, :payload, 0)
                                """).bind("key", PlatformJson.resourceKey(tenantRef)).bind("tenant", scope.tenantId())
                                .bind("payload", json.write(tenantSharing)).then())
                        .then(scopeSql(scope, """
                                INSERT INTO arte_ai_model_use_scope (resource_key, tenant_id, workspace_id) VALUES (:key, :tenant, :workspace)
                                """).bind("key", PlatformJson.resourceKey(tenantRef)).then())
                        .then(managedQueries.grant(authentication, grantTenant).flatMap(applied -> {
                            assertEquals(1L, applied.resultVersion());
                            return db.sql("SELECT payload FROM arte_platform_resource_grant WHERE id = :id")
                                    .bind("id", applied.value().grants().getFirst().id()).mapValue(String.class).one()
                                    .doOnNext(value -> assertEquals(tenantManage.target(), json.read(value, ResourceGrant.class).target()));
                        }))
                        .then(managedQueries.changeVisibility(authentication, duplicateMode).doOnNext(unexpected -> fail("Duplicate model share rule"))
                                .onErrorResume(PlatformException.class, failure -> {
                                    assertEquals(PlatformErrorCodeEnum.INVALID_ARGUMENT, failure.getCode());
                                    return Mono.empty();
                                }))
                        .then(managedQueries.changeVisibility(authentication, sharedMode).doOnNext(applied -> {
                            assertEquals(ResourceVisibilityEnum.SPACE_SHARED, applied.value().visibility());
                            assertEquals(2L, applied.resultVersion());
                        }))
                        .then(managedQueries.changeVisibility(authentication, sharedMode)
                                .doOnNext(replay -> assertEquals(CommandDeliveryEnum.REPLAYED, replay.delivery())))
                        .then(managedQueries.changeVisibility(authentication, explicitMode).doOnNext(applied -> {
                            assertEquals(ResourceVisibilityEnum.EXPLICIT, applied.value().visibility());
                            assertEquals(3L, applied.resultVersion());
                        }))
                        .then(managedQueries.list(authentication, scope, ref, new PageQuery(1, 100)).doOnNext(page -> {
                            assertEquals(4L, page.total());
                            assertTrue(page.records().stream().anyMatch(saved -> saved.source() == GrantSourceEnum.SHARE
                                    && saved.state() == GrantStateEnum.REVOKED));
                            assertEquals(2L, page.records().stream()
                                    .filter(saved -> saved.action().equals(com.arte.core.constant.platform.PlatformActions.MODEL_USE)
                                            && saved.state() == GrantStateEnum.ACTIVE).count());
                        }))
                        .then(managedQueries.revoke(authentication, revoke).doOnNext(applied -> assertEquals(4L, applied.resultVersion())))
                        .then(managedQueries.revoke(authentication, revoke).doOnNext(replayed -> assertEquals(CommandDeliveryEnum.REPLAYED, replayed.delivery())))
                        .then(db.sql("SELECT payload FROM arte_platform_resource_grant WHERE id = :id").bind("id", manage.id())
                                .mapValue(String.class).one().doOnNext(payload -> assertEquals(GrantStateEnum.REVOKED, json.read(payload, ResourceGrant.class).state())))
                        .then(check.doOnNext(result -> assertEquals(publication, result)))
                        .then(managedQueries.revoke(authentication, revokeTenant).doOnNext(applied -> assertEquals(2L, applied.resultVersion())))
                        .then(db.sql("SELECT acl_version FROM arte_platform_resource_access WHERE resource_key = :key")
                                .bind("key", PlatformJson.resourceKey(tenantRef)).mapValue(Long.class).one().doOnNext(saved -> assertEquals(2L, saved)))
                        .then(Mono.error(new IllegalStateException("rollback model publication fixture")))).block(FIXTURE_DEADLINE));
        assertEquals("rollback model publication fixture", rollback.getMessage());
        assertEquals(0L, countOrganizationRows("arte_ai_model_resource", "resource_key", resourceKey));
        assertEquals(0L, countOrganizationRows("arte_ai_attempt", "invocation_key", CanonicalJson.key(actor.executionId())));
    }

    private static Mono<Void> prepareModelDispatchMarker(PlatformJson json, R2dbcModelDispatchControl control, R2dbcModelDispatchEligibility models,
                                                         ExecutionContext actor, ResolvedBinding binding, ConnectionDefinition connection,
                                                         ModelPublications.Release release, ModelResource resource, RateDefinition rate) {
        var codec = new JacksonExecutionRecordCodec();
        var budgets = new R2dbcBudgetSettlementService(db, transactions, codec, new LocalExecutionEventNotifier());
        var props = newAiExecutionProperties();
        var attempts = new R2dbcExecutionAttemptStore(db, transactions, codec, new R2dbcExecutionOutboxStore(db, transactions, budgets, props), budgets, props);
        var runtime = new NewAiProperties(true, "appDataSource", actor.releaseRef(), null, null);
        var admission = new AdmissionAuthorization((name, tenant, workspace, scopes) ->
                Mono.error(new AssertionError("Expected directly locked authority")), Clock.systemUTC(),
                org.mockito.Mockito.mock(AiControlConfigurationSource.class), Schedulers.immediate(), null);
        var nativeGuard = new R2dbcGenerationDispatchAuthorization(control, models, admission, runtime, Clock.systemUTC(),
                new StaticListableBeanFactory().getBeanProvider(R2dbcAssistantDispatchAccess.class));
        var scope = release.scope();
        var owner = new ExecutionOwner(scope.tenantId(), scope.workspaceId(), actor.authorization().principal().subjectId());
        String ownerKey = CanonicalJson.key(owner.tenantId(), owner.workspaceId(), owner.subjectId());
        var proof = new ModelAccessProof(resource.resource(), resource.ownership(), new AuthorizationVersions(1, 4L, 0, 0, 0L, 0L, 0L, 1L),
                resource.version(), ModelPublication.Source.RESOURCE, release.maxOutputTokens());
        var entitlement = new AiEntitlement(owner, binding, connection, actor.releaseRef(), RUN, AiEntitlement.Source.DATABASE,
                Set.of(com.arte.core.constant.platform.PlatformActions.MODEL_USE), proof);
        var messages = List.of(new ChatMessage("user", ChatMessage.Role.USER, List.of(new ChatMessage.Text("派发事务验收")), List.of(), null));
        var now = Instant.now();
        var snapshot = new ContextSnapshot(RUN + "-native-dispatch-input", null, binding.definition(), messages, List.of(),
                new ContextBudget(4096, 1024, 128, 0), TextInputs.estimatedTokens(messages), true, TextInputs.TOKENIZER, List.of(),
                TextInputs.contentDigest(messages), now, now.plusSeconds(90));
        var input = new GenerationRequest(messages, new GenerationOptions(128, null, null, List.of()), List.of(), new GenerationRequest.TextOutput());
        var request = new InvocationRequest<>(binding.capability().definition(), binding.definition(), CapabilityDescriptor.Kind.GENERATION, input,
                new ExecutionOptions(actor.deadline(), 1, 4096, 0, 0), actor);
        var check = new AiAdmissionAuthorizationGuard.Check(request, binding, snapshot, null, AiAdmissionAuthorizationGuard.Boundary.DISPATCH);
        var attemptId = RUN + "-native-dispatch-attempt";
        var invocation = new Invocation(request, "1".repeat(64), null, snapshot.snapshotId(), null, Invocation.State.RUNNING, 1, attemptId, null, null, now, now);
        var invocationReads = org.mockito.Mockito.mock(ExecutionReadStore.class);
        org.mockito.Mockito.when(invocationReads.snapshots(owner, List.of(actor.executionId())))
                .thenReturn(Mono.just(List.of(new ExecutionReadStore.Snapshot(invocation, InvocationBudgetState.RESERVED))));
        var cipher = org.mockito.Mockito.mock(ModelCredentialCipher.class);
        org.mockito.Mockito.when(cipher.decrypt(org.mockito.ArgumentMatchers.any(ModelDrafts.Credential.class), org.mockito.ArgumentMatchers.anyString()))
                .thenReturn("fixture-token");
        var credentialResolver = new ModelPublicationCredentialResolver((secret, context) -> Mono.error(new AssertionError("Unexpected fallback")),
                () -> invocationReads, null, null, null, cipher, null, null, null, null, Schedulers.immediate(), Clock.systemUTC());
        ReflectionTestUtils.invokeMethod(credentialResolver, "reactive", nativeGuard, transactions);
        var quote = new Money(BigDecimal.ONE, rate.inputPerMillion().currency());
        var zero = new Money(BigDecimal.ZERO, quote.currency());
        var budget = new ControlConfiguration.Budget(actor.budgetRef(), owner, quote, rate.definition());
        var account = new BudgetCommands.Account(actor.budgetRef(), owner, quote, zero, zero, rate.definition(), 0);
        var attempt = new Attempt(attemptId, actor.executionId(), 1, RUN, 1, now.plusSeconds(90), 0,
                Attempt.State.CREATED, Attempt.Dispatch.NOT_STARTED, null, null, Usage.unknown(), null, now, now);
        String invocationKey = CanonicalJson.key(actor.executionId());
        return scopeSql(scope, """
                INSERT INTO arte_ai_budget_definition (budget_ref, tenant_id, workspace_id, subject_id, payload, version)
                VALUES (:budget, :tenant, :workspace, :subject, :payload, 0)
                """).bind("budget", budget.budgetRef()).bind("subject", owner.subjectId()).bind("payload", json.write(budget)).then()
                .then(db.sql("""
                        INSERT INTO arte_ai_invocation (id_key, owner_key, workspace_snapshot, next_attempt, next_fence,
                            next_sequence, retained_after, written_bytes) VALUES (:id, :owner, :data, 1, 1, 0, 0, 0)
                        """).bind("id", invocationKey).bind("owner", ownerKey).bind("data", codec.encode(invocation)).then())
                .then(db.sql("""
                        INSERT INTO arte_ai_attempt (id_key, invocation_key, attempt_number, purpose, workspace_snapshot)
                        VALUES (:id, :invocation, 1, 'EXECUTE', :data)
                        """).bind("id", CanonicalJson.key(attemptId)).bind("invocation", invocationKey).bind("data", codec.encode(attempt)).then())
                .then(db.sql("INSERT INTO arte_ai_account (id_key, owner_key, workspace_snapshot) VALUES (:id, :owner, :data)")
                        .bind("id", CanonicalJson.key(account.budgetRef())).bind("owner", ownerKey).bind("data", codec.encode(account)).then())
                .then(nativeGuard.require(new AiAdmissionAuthorizationGuard.Check(request, binding, snapshot, null,
                        AiAdmissionAuthorizationGuard.Boundary.ADMISSION), entitlement))
                .then(budgets.reserve(new BudgetCommands.Reserve(ExecutionCommands.Guard.from(owner, invocation, attempt),
                        RUN + "-native-dispatch-hold", quote, rate.definition(), Duration.ofMinutes(1))))
                .doOnNext(reserved -> assertEquals(StoreOutcome.Code.APPLIED, reserved.code()))
                .then(new R2dbcExecutionReadStore(db, transactions, codec).findAttempt(owner, actor.executionId(), attemptId))
                .flatMap(held -> attempts.markGenerationDispatch(new ExecutionCommands.Dispatch(ExecutionCommands.Guard.from(owner, invocation, held),
                        RUN + "-remote-model"), () -> nativeGuard.require(check, entitlement)))
                .switchIfEmpty(Mono.error(new AssertionError("Expected a guarded dispatch marker")))
                .doOnNext(marked -> assertEquals(Attempt.Dispatch.MAY_HAVE_EXECUTED, marked.value().dispatch()))
                .then(credentialResolver.resolve(release.secret(), actor)
                        .switchIfEmpty(Mono.error(new AssertionError("Expected a credential for the exact release")))
                        .doOnNext(credential -> assertEquals("BearerCredential[REDACTED]", credential.toString())))
                .then(credentialResolver.resolve(new DefinitionRef("secret", release.secret().id(), "v2"), actor)
                        .flatMap(credential -> Mono.<Void>error(new AssertionError("Incorrect credential version was decrypted")))
                        .onErrorResume(GenerationException.class, denied -> Mono.empty()))
                .then(Mono.fromRunnable(() -> org.mockito.Mockito.verify(cipher, org.mockito.Mockito.times(1))
                        .decrypt(org.mockito.ArgumentMatchers.any(ModelDrafts.Credential.class), org.mockito.ArgumentMatchers.anyString())));
    }

    private static Mono<Void> assertModelDispatchDenied(Mono<ModelPublication> check) {
        return check.switchIfEmpty(Mono.error(new AssertionError("Authorization must report the denial")))
                .flatMap(found -> Mono.<Void>error(new AssertionError("Revoked model remains executable")))
                .onErrorResume(AdmissionException.class, denied -> {
                    assertEquals(com.arte.core.enums.ResultCodeEnum.AI_CONFIGURATION_NOT_AVAILABLE, denied.getResultCode());
                    return Mono.empty();
                });
    }

    private static Mono<Void> seedDispatchCatalog(AiControlData.Catalog catalog, String subject, PlatformJson json) {
        return db.sql("SELECT version FROM arte_ai_control_head WHERE id = 1 FOR UPDATE").mapValue(Long.class).one()
                .switchIfEmpty(Mono.error(new AssertionError("Missing control head")))
                .flatMap(previous -> db.sql("SELECT COALESCE(MAX(version), 0) + 1 FROM arte_ai_control_revision").mapValue(Long.class).one())
                .flatMap(next -> db.sql("""
                        INSERT INTO arte_ai_control_revision (version, payload, published_by, published_at)
                        VALUES (:version, :catalog, :subject, UTC_TIMESTAMP(6))
                        """).bind("version", next).bind("catalog", json.write(catalog)).bind("subject", subject).then()
                        .then(db.sql("UPDATE arte_ai_control_head SET version = :version WHERE id = 1").bind("version", next).then()));
    }

    private static Mono<Void> seedModelPublication(PlatformJson json, ModelResource resource, ModelResourceVersion version,
                                                   ModelPublications.Release release, ModelDrafts.Credential credential) {
        String key = PlatformJson.resourceKey(resource.resource());
        var binding = release.binding();
        Scope scope = release.scope();
        String bindingKey = DefaultCommandExecutor.digest(List.of(scope.tenantId(), binding.type(), binding.id(), binding.version()));
        return scopeSql(scope, """
                INSERT INTO arte_ai_model_resource (resource_key, tenant_id, resource_id, workspace_id, payload, version)
                VALUES (:key, :tenant, :resource, :workspace, :payload, 1)
                """).bind("key", key).bind("resource", resource.resource().resourceId()).bind("payload", json.write(resource)).then()
                .then(db.sql("""
                        INSERT INTO arte_ai_model_version (binding_key, resource_key, tenant_id, binding_id, binding_version, snapshot_digest, payload)
                        VALUES (:binding, :resource, :tenant, :id, :version, :digest, :payload)
                        """).bind("binding", bindingKey).bind("resource", key).bind("tenant", scope.tenantId()).bind("id", binding.id())
                        .bind("version", binding.version()).bind("digest", PlatformJson.modelVersionDigest(version)).bind("payload", json.write(version)).then())
                .then(db.sql("""
                        INSERT INTO arte_ai_model_publication (binding_key, scope_key, resource_key, digest, payload)
                        VALUES (:binding, :scope, :resource, :digest, :payload)
                        """).bind("binding", bindingKey).bind("scope", DefaultCommandExecutor.digest(List.of(scope.tenantId(), scope.workspaceId())))
                        .bind("resource", key).bind("digest", com.arte.core.serialize.CanonicalJson.digest(release)).bind("payload", json.write(release)).then())
                .then(db.sql("INSERT INTO arte_ai_model_credential (resource_key, payload, version) VALUES (:key, :payload, 1)")
                        .bind("key", key).bind("payload", json.write(credential)).then());
    }

    @Test
    void modelDispatchArticleSourceJoinsCallerTransactionAndRejectsRevokedEgress() {
        var provider = new RbacIdentityProvider(null, null, null,
                new PlatformIdentityProperties(true, 0L, List.of()), List::of, Clock.systemUTC());
        var identities = new R2dbcRbacIdentityService(db, transactions, provider);
        var json = new PlatformJson();
        var authorization = new R2dbcArticleSourceAuthorization(db, transactions, identities, json, Clock.systemUTC(), false,
                new StaticListableBeanFactory().getBeanProvider(com.arte.article.infrastructure.ArticleCanvasAiStore.class));
        var current = transactions.required(() -> identities.requireCurrentActor(authentication(actorCreatedAt, "user:list"))).block(DEADLINE);
        var principal = ExecutionPrincipal.from(current.actor().principal(), ACTOR);
        var subject = principal.subjectId();
        var scope = new Scope(RUN + "-src-tenant", RUN + "-src-space");
        var actor = new ExecutionContext(RUN + "-src-dispatch", RUN, new ExecutionAuthorization(principal, scope.tenantId(), scope.workspaceId(),
                Set.of("ai:invoke"), RUN), Instant.now().plusSeconds(600), null, null, RUN, RUN + "-dispatch-key");
        String article = RUN + "-source-article";
        var ref = new ResourceRef(scope.tenantId(), com.arte.core.constant.platform.PlatformResourceTypes.ARTICLE, article);
        String resourceKey = PlatformJson.resourceKey(ref);
        var acl = new ResourceAccess(ref, new ResourceOwnership(ResourceOwnershipTypeEnum.WORKSPACE, scope.tenantId(), scope.workspaceId()),
                ResourceVisibilityEnum.EXPLICIT, 0);
        var recipient = new GrantTarget.Subject(subject, new CommandScope(scope.tenantId(), scope.workspaceId()), 0);
        var grantTime = Instant.parse("2026-01-01T00:00:00Z");
        var read = new ResourceGrant(RUN + "-source-read", ref, recipient, com.arte.core.constant.platform.PlatformActions.ARTICLE_READ,
                GrantStateEnum.ACTIVE, null, GrantSourceEnum.CREATION, RUN, subject, grantTime, 0);
        var egress = new ResourceGrant(RUN + "-source-egress", ref, recipient, com.arte.core.constant.platform.PlatformActions.ARTICLE_EGRESS,
                GrantStateEnum.ACTIVE, null, GrantSourceEnum.CREATION, RUN, subject, grantTime, 0);
        var original = new ArticleDocumentCodec(ArticleContentLimits.defaults(), true).validate(new ArticleContracts.DocumentInput(
                ArticleContracts.CANVAS_SCHEMA_VERSION, """
                {"type":"doc","content":[{"type":"paragraph","attrs":{"nodeId":"text"},"content":[{"type":"text","text":"固定资料"}]}]}
                """));
        var fixed = new ResourceVersionRef(ref.type().value(), article, "1", null, null, original.digest());
        var mismatched = new ResourceVersionRef(ref.type().value(), article, "1", null, null, ContentDigests.sha256("wrong version"));
        try {
            seedRenameWorkspace(scope, subject, json)
                    .then(scopeSql(scope, """
                            INSERT INTO arte_article_document (id, tenant_id, workspace_id, state, title, author_display, current_revision, version,
                                created_by, updated_by, created_at, updated_at)
                            VALUES (:article, :tenant, :workspace, 'ACTIVE', 'source', '', 1, 1, :subject, :subject, UTC_TIMESTAMP(6), UTC_TIMESTAMP(6))
                            """).bind("article", article).bind("subject", subject).then())
                    .then(scopeSql(scope, """
                            INSERT INTO arte_article_revision (tenant_id, workspace_id, article_id, revision_no, document_schema, digest_version,
                                converter_version, canonical_json, content_digest, metadata_snapshot, origin_kind, created_by, created_at)
                            VALUES (:tenant, :workspace, :article, 1, :schema, :digestVersion, :converter, :json, :digest, :metadata, 'CREATE', :subject, UTC_TIMESTAMP(6))
                            """).bind("article", article).bind("subject", subject).bind("digest", original.digest()).bind("json", original.json())
                            .bind("schema", original.schemaVersion()).bind("digestVersion", ArticleDocumentCodec.DIGEST_VERSION)
                            .bind("converter", ArticleDocumentCodec.CONVERTER_VERSION)
                            .bind("metadata", ArticleJdbcStore.writeRevisionMetadata("source", new ArticleWriting.Metadata("", null, null, null))).then())
                    .then(scopeSql(scope, """
                            INSERT INTO arte_platform_resource_access (resource_key, tenant_id, workspace_id, resource_type, resource_id, payload, acl_version)
                            VALUES (:key, :tenant, :workspace, :type, :article, :payload, 0)
                            """).bind("key", resourceKey).bind("type", ref.type().value()).bind("article", article).bind("payload", json.write(acl)).then())
                    .thenMany(Flux.just(read, egress).concatMap(grant -> db.sql("""
                            INSERT INTO arte_platform_resource_grant (id, resource_key, source_identity_digest, payload, version)
                            VALUES (:id, :key, :source, :payload, 0)
                            """).bind("id", grant.id()).bind("key", resourceKey).bind("source", PlatformJson.resourceGrantSourceKey(grant))
                            .bind("payload", json.write(grant)).then()))
                    .then().block(FIXTURE_DEADLINE);

            authorization.check(List.of(fixed), Purpose.DISPATCH, actor).block(DEADLINE);
            assertThrows(IllegalStateException.class, () ->
                    authorization.requireInReactiveTransaction(List.of(fixed), Purpose.DISPATCH, actor).block(DEADLINE));
            assertThrows(AccessDeniedException.class, () -> transactions.required(() ->
                    authorization.requireInReactiveTransaction(List.of(mismatched), Purpose.DISPATCH, actor)).block(DEADLINE));
            assertThrows(AccessDeniedException.class, () -> transactions.required(() ->
                    db.sql("DELETE FROM arte_platform_resource_grant WHERE id = :id").bind("id", egress.id()).then()
                            .then(authorization.requireInReactiveTransaction(List.of(fixed), Purpose.DISPATCH, actor))).block(DEADLINE));
            transactions.required(() -> authorization.requireInReactiveTransaction(List.of(fixed), Purpose.DISPATCH, actor)).block(DEADLINE);
        } finally {
            db.sql("DELETE FROM arte_platform_resource_grant WHERE resource_key = :resource").bind("resource", resourceKey).then()
                    .then(db.sql("DELETE FROM arte_platform_resource_access WHERE resource_key = :resource").bind("resource", resourceKey).then())
                    .then(scopeSql(scope, "DELETE FROM arte_article_revision WHERE tenant_id = :tenant AND workspace_id = :workspace").then())
                    .then(scopeSql(scope, "DELETE FROM arte_article_document WHERE tenant_id = :tenant AND workspace_id = :workspace").then())
                    .then(purgeWorkspaceTenantRows(scope.tenantId())).block(FIXTURE_DEADLINE);
        }
    }

    @Test
    void articleRevisionsKeepAclBindingsProjectionsAndReceiptsAtomic() throws Exception {
        var provider = new RbacIdentityProvider(null, null, null,
                new PlatformIdentityProperties(true, 0L, List.of()), List::of, Clock.systemUTC());
        var identity = new R2dbcRbacIdentityService(db, transactions, provider);
        var json = new PlatformJson();
        var codec = new ArticleDocumentCodec(ArticleContentLimits.defaults(), true);
        var imageBuffer = new java.io.ByteArrayOutputStream();
        javax.imageio.ImageIO.write(new java.awt.image.BufferedImage(1, 1, java.awt.image.BufferedImage.TYPE_INT_ARGB), "png", imageBuffer);
        byte[] pixels = imageBuffer.toByteArray();
        String pixelDigest = java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(pixels));
        var reads = new AtomicInteger();
        var objects = new com.arte.article.spi.ArticlePrivateObjectStore() {
            public void write(String key, byte[] data) { throw new AssertionError("unexpected object write"); }
            public byte[] read(String key, long size) { throw new AssertionError("blocking object read"); }
            public void delete(String key) { throw new AssertionError("unexpected object delete"); }

            @Override
            public Mono<byte[]> readAsync(String key, long size) {
                return transactions.isTransactionActive().map(active -> {
                    assertFalse(active, "object read cannot retain the database transaction");
                    assertEquals(pixels.length, size);
                    reads.incrementAndGet();
                    return pixels;
                });
            }
        };
        var objectBeans = new StaticListableBeanFactory(Map.of("objects", objects));
        var receipts = new R2dbcCommandReceiptStore(db, transactions, json);
        var revisions = new R2dbcArticleRevisionCommands(db, transactions, identity, receipts,
                json, () -> UUID.randomUUID().toString(), context.getBean(PublicOutboxStore.class), codec, Clock.systemUTC(), true, true, true, true, true, true, false,
                objectBeans.getBeanProvider(com.arte.article.spi.ArticlePrivateObjectStore.class));
        var queries = new R2dbcArticleWritingQueries(db, transactions, identity, receipts, revisions, json, true);
        var auth = authentication(actorCreatedAt, "user:list");
        String subject = transactions.required(() -> identity.requireCurrentActor(auth)).block(DEADLINE).actor().principal().subjectId();
        var scope = new Scope(RUN + "-checkpoint-tenant", RUN + "-checkpoint-space");
        String article = RUN + "-checkpoint-article";
        String folder = RUN + "-checkpoint-folder";
        String rule = RUN + "-checkpoint-rule";
        String attachment = RUN + "-revision-image";
        String replacement = RUN + "-revision-new-image";
        String canvas = RUN + "-revision-canvas";
        String canvasVersion = RUN + "-revision-canvas-v1";
        String delivery = RUN + "-revision-delivery";
        var target = new ArticleWriting.Target(scope, article);
        var meta = new CommandMeta(RUN + "-checkpoint", RUN);
        String oldTitle = "checkpoint fixture";
        var initialMetadata = new ArticleWriting.Metadata("", null, null, attachment);
        String content = """
                {"type":"doc","content":[{"type":"paragraph","attrs":{"nodeId":"text"},"content":[{"type":"text","text":"初版正文"}]},
                  {"type":"image","attrs":{"nodeId":"image","attachmentId":"%s"}},
                  {"type":"canvasBlock","attrs":{"nodeId":"canvas","canvasType":"drawio","canvasId":"%s","canvasVersionId":"%s"}}]}
                """.formatted(attachment, canvas, canvasVersion);
        var original = codec.validate(new ArticleContracts.DocumentInput(ArticleContracts.CANVAS_SCHEMA_VERSION, content));
        var edited = new ArticleContracts.DocumentInput(ArticleContracts.CANVAS_SCHEMA_VERSION,
                content.replace("初版正文", "更新正文").replace(attachment, replacement));
        var saveMeta = new CommandMeta(RUN + "-body-save", RUN);
        var save = new ArticleContracts.Save(saveMeta, scope, article, 1, ArticleContracts.SaveReason.MANUAL_SAVE, "updated title", edited);
        var ref = new ResourceRef(scope.tenantId(), com.arte.core.constant.platform.PlatformResourceTypes.ARTICLE, article);
        var owner = new ResourceOwnership(ResourceOwnershipTypeEnum.WORKSPACE, scope.tenantId(), scope.workspaceId());
        var acl = new ResourceAccess(ref, owner, ResourceVisibilityEnum.EXPLICIT, 0);
        var recipient = new GrantTarget.Subject(subject, new CommandScope(scope.tenantId(), scope.workspaceId()), 0);
        Instant created = Instant.parse("2026-01-01T00:00:00Z");
        var read = new ResourceGrant(RUN + "-checkpoint-read", ref, recipient, com.arte.core.constant.platform.PlatformActions.ARTICLE_READ,
                GrantStateEnum.ACTIVE, null, GrantSourceEnum.COLLECTION, rule, subject, created, 0);
        var edit = new ResourceGrant(RUN + "-checkpoint-edit", ref, recipient, com.arte.core.constant.platform.PlatformActions.ARTICLE_EDIT,
                GrantStateEnum.ACTIVE, null, GrantSourceEnum.CREATION, RUN + "-checkpoint-create", subject, created, 0);
        String key = PlatformJson.resourceKey(ref);
        var attachmentRef = new ResourceRef(scope.tenantId(), com.arte.core.constant.platform.PlatformResourceTypes.ARTICLE_ATTACHMENT, replacement);
        String attachmentKey = PlatformJson.resourceKey(attachmentRef);
        try {
            seedRenameWorkspace(scope, subject, json)
                    .then(scopeSql(scope, """
                            INSERT INTO arte_article_document (id, tenant_id, workspace_id, state, title, author_display, current_revision, version,
                                created_by, updated_by, created_at, updated_at)
                            VALUES (:article, :tenant, :workspace, 'ACTIVE', :title, '', 1, 1, :subject, :subject, UTC_TIMESTAMP(6), UTC_TIMESTAMP(6))
                            """).bind("article", article).bind("title", oldTitle).bind("subject", subject).then())
                    .then(scopeSql(scope, """
                            INSERT INTO arte_article_revision (tenant_id, workspace_id, article_id, revision_no, document_schema, digest_version,
                                converter_version, canonical_json, content_digest, metadata_snapshot, origin_kind, created_by, created_at)
                            VALUES (:tenant, :workspace, :article, 1, :schema, :digestVersion, :converter, :json, :digest, :metadata, 'CREATE', :subject, UTC_TIMESTAMP(6))
                            """).bind("article", article).bind("subject", subject).bind("digest", original.digest()).bind("json", original.json())
                            .bind("schema", original.schemaVersion()).bind("digestVersion", ArticleDocumentCodec.DIGEST_VERSION)
                            .bind("converter", ArticleDocumentCodec.CONVERTER_VERSION)
                            .bind("metadata", ArticleJdbcStore.writeRevisionMetadata(oldTitle, initialMetadata)).then())
                    .then(scopeSql(scope, """
                            INSERT INTO arte_article_folder (id, tenant_id, workspace_id, name, sort_rank, state, version, created_by, updated_by, created_at, updated_at)
                            VALUES (:folder, :tenant, :workspace, 'checkpoint source', 1, 'ACTIVE', 0, :subject, :subject, UTC_TIMESTAMP(6), UTC_TIMESTAMP(6))
                            """).bind("folder", folder).bind("subject", subject).then())
                    .then(scopeSql(scope, """
                            INSERT INTO arte_article_location (tenant_id, workspace_id, article_id, folder_id, sort_rank, version, updated_at)
                            VALUES (:tenant, :workspace, :article, :folder, 1, 0, UTC_TIMESTAMP(6))
                            """).bind("article", article).bind("folder", folder).then())
                    .then(scopeSql(scope, """
                            INSERT INTO arte_article_folder_membership (tenant_id, workspace_id, article_id, generation)
                            VALUES (:tenant, :workspace, :article, 1)
                            """).bind("article", article).then())
                    .then(scopeSql(scope, """
                            INSERT INTO arte_platform_resource_access (resource_key, tenant_id, workspace_id, resource_type, resource_id, payload, acl_version)
                            VALUES (:key, :tenant, :workspace, :type, :article, :payload, 0)
                            """).bind("key", key).bind("type", ref.type().value()).bind("article", article).bind("payload", json.write(acl)).then())
                    .thenMany(Flux.just(read, edit).concatMap(grant -> db.sql("""
                            INSERT INTO arte_platform_resource_grant (id, resource_key, source_identity_digest, payload, version)
                            VALUES (:id, :key, :source, :payload, 0)
                            """).bind("id", grant.id()).bind("key", key).bind("source", PlatformJson.resourceGrantSourceKey(grant))
                            .bind("payload", json.write(grant)).then()))
                    .then(scopeSql(scope, """
                            INSERT INTO arte_article_share_rule (id, tenant_id, workspace_id, container_kind, container_id,
                                recipient_kind, recipient_value, mode, version, created_by)
                            VALUES (:rule, :tenant, :workspace, :kind, :folder, 'SUBJECT', :subject, 'AUTOMATIC', 0, :subject)
                            """).bind("rule", rule).bind("kind", com.arte.core.constant.platform.PlatformResourceTypes.ARTICLE_FOLDER.value())
                            .bind("folder", folder).bind("subject", subject).then())
                    .then(scopeSql(scope, """
                            INSERT INTO arte_article_share_rule_grant (grant_id, tenant_id, workspace_id, rule_id, article_id, relation_generation, enabled)
                            VALUES (:grant, :tenant, :workspace, :rule, :article, 1, TRUE)
                            """).bind("grant", read.id()).bind("rule", rule).bind("article", article).then())
                    .then(scopeSql(scope, """
                            INSERT INTO arte_article_attachment (id, tenant_id, workspace_id, owner_id, file_name, media_type, byte_size,
                                digest, state, version, expires_at, created_at)
                            VALUES (:id, :tenant, :workspace, :owner, 'image.png', 'image/png', 10, :digest, 'READY', 1, '2030-01-01', UTC_TIMESTAMP(6)),
                                   (:replacement, :tenant, :workspace, :owner, 'new.png', 'image/png', 10, :digest, 'READY', 1, '2030-01-01', UTC_TIMESTAMP(6))
                            """).bind("id", attachment).bind("replacement", replacement).bind("owner", subject).bind("digest", "b".repeat(64)).then())
                    .then(scopeSql(scope, """
                            INSERT INTO arte_article_attachment_link (tenant_id, workspace_id, article_id, attachment_id, reference_kind, reference_id, reference_version, node_id)
                            VALUES (:tenant, :workspace, :article, :attachment, 'REVISION', :article, 1, 'image'),
                                   (:tenant, :workspace, :article, :attachment, 'COVER', :article, 1, 'cover')
                            """).bind("article", article).bind("attachment", attachment).then())
                    .then(scopeSql(scope, """
                            INSERT INTO arte_article_canvas (id, tenant_id, workspace_id, article_id, canvas_type, created_by, created_at)
                            VALUES (:id, :tenant, :workspace, :article, 'drawio', :owner, UTC_TIMESTAMP(6))
                            """).bind("id", canvas).bind("article", article).bind("owner", subject).then())
                    .then(db.sql("""
                            INSERT INTO arte_article_canvas_version (id, canvas_id, version_no, title, source_data, source_digest, pages, cover_page, created_at)
                            VALUES (:id, :canvas, 1, 'fixture', '<mxfile/>', :digest, '["Page"]', 1, UTC_TIMESTAMP(6))
                            """).bind("id", canvasVersion).bind("canvas", canvas).bind("digest", "c".repeat(64)).then())
                    .then(scopeSql(scope, """
                            INSERT INTO arte_article_canvas_link (tenant_id, workspace_id, article_id, branch_id, branch_revision, node_id, canvas_version_id)
                            VALUES (:tenant, :workspace, :article, '', 1, 'canvas', :canvas)
                            """).bind("article", article).bind("canvas", canvasVersion).then())
                    .then(scopeSql(scope, """
                            INSERT INTO arte_article_delivery (id, tenant_id, workspace_id, source_kind, source_id, kind, state, mode, mode_epoch,
                                version, content_generation, credential_generation, label, owner_id, follow_actor, updated_at)
                            VALUES (:id, :tenant, :workspace, 'article', :article, 'PUBLICATION', 'ACTIVE', 'FOLLOW', 3, 0, 1, 0, '', :owner, :owner, UTC_TIMESTAMP(6))
                            """).bind("id", delivery).bind("article", article).bind("owner", subject).then()).block(FIXTURE_DEADLINE);
            assertThrows(com.arte.article.contract.ArticleFailure.class, () -> revisions.checkpoint(auth, meta, target, 2, "草稿").block(DEADLINE));
            assertEquals("checkpoint rollback", assertThrows(IllegalStateException.class, () -> transactions.required(() ->
                    revisions.checkpoint(auth, meta, target, 1, "草稿").then(Mono.error(new IllegalStateException("checkpoint rollback"))))
                    .block(DEADLINE)).getMessage());
            assertEquals(0L, countOrganizationRows("arte_article_revision_checkpoint", "tenant_id", scope.tenantId()));
            assertEquals(0L, countOrganizationRows("arte_platform_audit", "tenant_id", scope.tenantId()));
            var saved = revisions.checkpoint(auth, meta, target, 1, "草稿").block(DEADLINE);
            assertEquals(article, saved.value().articleId());
            assertEquals("草稿", saved.value().name());
            var history = queries.history(auth, target, null).block(DEADLINE);
            assertEquals(List.of("草稿"), history.getFirst().revision().checkpointNames());
            assertEquals(ACTOR, history.getFirst().authorName());
            assertEquals(oldTitle, history.getFirst().revision().title());
            assertTrue(queries.history(auth, target, 1L).block(DEADLINE).isEmpty());
            assertEquals(original.digest(), codec.validate(queries.revision(auth, target, 1).block(DEADLINE).document()).digest());
            assertEquals("image.png", queries.attachmentDownload(auth, scope, attachment, article, 1L, null).block(DEADLINE).name());
            assertEquals(com.arte.article.contract.ArticleErrorCode.NOT_FOUND, assertThrows(ArticleFailure.class, () ->
                    queries.attachmentDownload(auth, scope, replacement, article, 1L, null).block(DEADLINE)).code());
            assertEquals(saved.value(), queries.receipt(auth, scope, "article:revision:checkpoint", meta.operationKey()).block(DEADLINE).value());
            assertEquals(subject, queries.session(auth).block(DEADLINE).subjectId());
            assertEquals(ACTOR, queries.session(auth).block(DEADLINE).loginName());
            var detail = queries.get(auth, target).block(DEADLINE);
            assertEquals(detail, queries.locate(auth, article).block(DEADLINE));
            assertEquals(original.digest(), codec.validate(detail.document()).digest());
            assertEquals(ACTOR, detail.updatedByLoginName());
            assertTrue(detail.editable());
            assertFalse(detail.commentable());
            assertFalse(detail.fullControl());
            assertEquals(CommandDeliveryEnum.REPLAYED, revisions.checkpoint(auth, meta, target, 1, "草稿").block(DEADLINE).delivery());
            assertEquals(PlatformErrorCodeEnum.IDEMPOTENCY_CONFLICT, assertThrows(PlatformException.class,
                    () -> revisions.checkpoint(auth, meta, target, 1, "别名").block(DEADLINE)).getCode());

            assertEquals(PlatformErrorCodeEnum.NOT_FOUND, assertThrows(PlatformException.class,
                    () -> revisions.save(auth, save).block(DEADLINE)).getCode());
            var attachmentAcl = new ResourceAccess(attachmentRef, owner, ResourceVisibilityEnum.EXPLICIT, 0);
            var attach = new ResourceGrant(RUN + "-attachment-attach", attachmentRef, recipient,
                    com.arte.core.constant.platform.PlatformActions.ARTICLE_ATTACHMENT_ATTACH,
                    GrantStateEnum.ACTIVE, null, GrantSourceEnum.CREATION, RUN + "-attachment-register", subject, created, 0);
            scopeSql(scope, """
                    INSERT INTO arte_platform_resource_access (resource_key, tenant_id, workspace_id, resource_type, resource_id, payload, acl_version)
                    VALUES (:key, :tenant, :workspace, :type, :id, :payload, 0)
                    """).bind("key", attachmentKey).bind("type", attachmentRef.type().value()).bind("id", replacement)
                    .bind("payload", json.write(attachmentAcl)).then().then(db.sql("""
                            INSERT INTO arte_platform_resource_grant (id, resource_key, source_identity_digest, payload, version)
                            VALUES (:id, :key, :source, :payload, 0)
                            """).bind("id", attach.id()).bind("key", attachmentKey).bind("source", PlatformJson.resourceGrantSourceKey(attach))
                    .bind("payload", json.write(attach)).then()).block(DEADLINE);
            assertEquals("body rollback", assertThrows(IllegalStateException.class, () -> transactions.required(() ->
                    revisions.save(auth, save).then(Mono.error(new IllegalStateException("body rollback")))).block(DEADLINE)).getMessage());
            assertEquals(1L, countOrganizationRows("arte_article_revision", "tenant_id", scope.tenantId()));
            assertEquals(0L, countOrganizationRows("arte_article_notice", "tenant_id", scope.tenantId()));
            assertEquals(0L, countOrganizationRows("arte_article_search_work", "tenant_id", scope.tenantId()));
            var updated = revisions.save(auth, save).block(DEADLINE);
            assertEquals(2L, updated.value().revisionNo());
            assertEquals(codec.validate(edited).digest(), updated.value().contentDigest());
            assertEquals(CommandDeliveryEnum.REPLAYED, revisions.save(auth, save).block(DEADLINE).delivery());
            var noChange = revisions.save(auth, new ArticleContracts.Save(new CommandMeta(RUN + "-body-noop", RUN), scope, article, 2,
                    ArticleContracts.SaveReason.AUTO_SAVE, "updated title", edited)).block(DEADLINE);
            assertTrue(noChange.value().noChange());
            assertEquals(2L, noChange.value().revisionNo());
            var metadata = revisions.updateMetadata(auth, new CommandMeta(RUN + "-metadata-save", RUN), target, 2, "summary title",
                    new ArticleWriting.Metadata("更新摘要", null, "note", attachment)).block(DEADLINE);
            assertEquals(3L, metadata.value().revisionNo());
            assertEquals(updated.value().contentDigest(), metadata.value().contentDigest());
            var restore = revisions.restore(auth, new CommandMeta(RUN + "-body-restore", RUN), target, 3, 1).block(DEADLINE);
            assertEquals(4L, restore.value().revisionNo());
            assertEquals(original.digest(), restore.value().contentDigest());
            assertEquals(8L, countOrganizationRows("arte_article_attachment_link", "tenant_id", scope.tenantId()));
            assertEquals(4L, countOrganizationRows("arte_article_canvas_link", "tenant_id", scope.tenantId()));
            assertEquals(3L, countOrganizationRows("arte_article_notice", "tenant_id", scope.tenantId()));
            assertEquals(4L, db.sql("SELECT source_version FROM arte_article_search_work WHERE kind = 'PRIVATE' AND resource_id = :id")
                    .bind("id", article).mapValue(Long.class).one().block(DEADLINE));
            assertEquals(4L, db.sql("SELECT source_version FROM arte_article_semantic_work WHERE article_id = :id")
                    .bind("id", article).mapValue(Long.class).one().block(DEADLINE));
            assertEquals(4L, db.sql("SELECT revision_no FROM arte_article_delivery_candidate WHERE delivery_id = :id AND mode_epoch = 3")
                    .bind("id", delivery).mapValue(Long.class).one().block(DEADLINE));
            var draftMeta = new CommandMeta(RUN + "-create-private-draft", RUN);
            var draft = revisions.createDraft(auth, draftMeta, target, "editor", 4, 4, edited).block(DEADLINE).value();
            assertEquals(0L, draft.draftRevision());
            assertEquals("new.png", queries.attachmentDownload(auth, scope, replacement, article, 0L, draft.draftId())
                    .block(DEADLINE).name());
            assertEquals(com.arte.article.contract.ArticleErrorCode.NOT_FOUND, assertThrows(ArticleFailure.class, () ->
                    queries.attachmentDownload(auth, scope, replacement, article, 1L, draft.draftId()).block(DEADLINE)).code());
            assertEquals(draft, queries.draft(auth, target, draft.draftId()).block(DEADLINE).draft());
            assertEquals(draft, queries.drafts(auth, target).block(DEADLINE).getFirst().draft());
            assertEquals(draft, queries.receipt(auth, scope, "article:draft:create", draftMeta.operationKey()).block(DEADLINE).value());
            assertEquals(CommandDeliveryEnum.REPLAYED, revisions.createDraft(auth, draftMeta, target, "editor", 4, 4, edited)
                    .block(DEADLINE).delivery());
            var publishable = revisions.createDraft(auth, new CommandMeta(RUN + "-create-publishable-draft", RUN), target,
                    "editor", 4, 4, edited).block(DEADLINE).value();
            db.sql("DELETE FROM arte_platform_resource_grant WHERE id = :id").bind("id", attach.id()).then().block(DEADLINE);
            var draftBody = new ArticleContracts.DocumentInput(edited.schemaVersion(), edited.canonicalJson().replace("更新正文", "草稿正文"));
            var sync = new ArticleContracts.SyncDraft(new CommandMeta(RUN + "-sync-private-draft", RUN), scope, article,
                    draft.draftId(), "editor", 0, 4, 4, draftBody);
            assertEquals("draft rollback", assertThrows(IllegalStateException.class, () -> transactions.required(() ->
                    revisions.syncDraft(auth, sync).then(Mono.error(new IllegalStateException("draft rollback")))).block(DEADLINE)).getMessage());
            assertEquals(1L, revisions.syncDraft(auth, sync).block(DEADLINE).value().draftRevision());
            var staleCanvasBranch = new ArticleCanvas.Location(scope, article, new ArticleCanvas.Branch("DRAFT", 0, draft.draftId()), null, null);
            assertEquals(com.arte.article.contract.ArticleErrorCode.DRAFT_CONFLICT,
                    assertThrows(ArticleFailure.class, () -> queries.canvasDetail(auth, staleCanvasBranch).block(DEADLINE)).code());
            assertEquals(com.arte.article.contract.ArticleErrorCode.DRAFT_CONFLICT, assertThrows(com.arte.article.contract.ArticleFailure.class,
                    () -> revisions.discardDraft(auth, new CommandMeta(RUN + "-stale-draft", RUN), target, draft.draftId(), 0).block(DEADLINE)).code());
            assertEquals("DISCARDED", revisions.discardDraft(auth, new CommandMeta(RUN + "-discard-private-draft", RUN),
                    target, draft.draftId(), 1).block(DEADLINE).value().state());
            assertEquals(List.of(publishable.draftId()), queries.drafts(auth, target).block(DEADLINE).stream()
                    .map(value -> value.draft().draftId()).toList());
            assertEquals(2L, db.sql("SELECT COUNT(*) FROM arte_article_canvas_link WHERE branch_id = :id")
                    .bind("id", draft.draftId()).mapValue(Long.class).one().block(DEADLINE));
            assertEquals(2L, db.sql("SELECT COUNT(*) FROM arte_article_attachment_link WHERE reference_kind = 'DRAFT' AND reference_id = :id")
                    .bind("id", draft.draftId()).mapValue(Long.class).one().block(DEADLINE));
            assertEquals(4L, countOrganizationRows("arte_article_revision", "tenant_id", scope.tenantId()));
            var commitMeta = new CommandMeta(RUN + "-commit-draft", RUN);
            assertEquals("publish rollback", assertThrows(IllegalStateException.class, () -> transactions.required(() ->
                    revisions.commitDraft(auth, commitMeta, target, publishable.draftId(), 0, 4)
                            .then(Mono.error(new IllegalStateException("publish rollback")))).block(DEADLINE)).getMessage());
            assertEquals(4L, countOrganizationRows("arte_article_revision", "tenant_id", scope.tenantId()));
            var committed = revisions.commitDraft(auth, commitMeta, target, publishable.draftId(), 0, 4).block(DEADLINE);
            assertEquals(5L, committed.value().revisionNo());
            assertEquals(codec.validate(edited).digest(), committed.value().contentDigest());
            assertEquals(CommandDeliveryEnum.REPLAYED, revisions.commitDraft(auth, commitMeta, target, publishable.draftId(), 0, 4)
                    .block(DEADLINE).delivery());
            var unchanged = revisions.createDraft(auth, new CommandMeta(RUN + "-create-unchanged-draft", RUN), target,
                    "editor", 5, 5, edited).block(DEADLINE).value();
            assertTrue(revisions.commitDraft(auth, new CommandMeta(RUN + "-commit-unchanged-draft", RUN), target, unchanged.draftId(), 0, 5)
                    .block(DEADLINE).value().noChange());
            assertEquals(5L, countOrganizationRows("arte_article_revision", "tenant_id", scope.tenantId()));
            assertEquals(2L, db.sql("SELECT COUNT(*) FROM arte_article_draft WHERE id IN (:ids) AND state = 'COMMITTED' AND draft_revision = 1")
                    .bind("ids", List.of(publishable.draftId(), unchanged.draftId())).mapValue(Long.class).one().block(DEADLINE));
            var canvasJson = tools.jackson.databind.json.JsonMapper.builder().build();
            String node = canvasJson.writeValueAsString(canvasJson.readTree(original.json()).path("content").get(2));
            var position = new com.arte.article.contract.ArticleCanvas.Position("INSERT_AFTER", null, null, null, null, "canvas",
                    CanonicalJson.sha256(node));
            var branch = new com.arte.article.contract.ArticleCanvas.Branch("FORMAL", 1, null);
            String drawio = """
                    <mxfile><diagram id="p" name="第一页"><mxGraphModel><root>
                    <mxCell id="0"/><mxCell id="1" parent="0"/>
                    </root></mxGraphModel></diagram></mxfile>
                    """;
            String sourceDigest = CanonicalJson.sha256(drawio);
            var source = new com.arte.article.contract.ArticleCanvas.Source("drawio", "diagram", drawio, sourceDigest, 1);
            revisions.validateCanvasSource(auth, target, branch, source).block(DEADLINE);
            var badSource = new ArticleCanvas.Source("drawio", "diagram", drawio, "0".repeat(64), 1);
            assertEquals(com.arte.article.contract.ArticleErrorCode.CANVAS_INVALID_SOURCE,
                    assertThrows(ArticleFailure.class, () -> revisions.validateCanvasSource(auth, target, branch, badSource).block(DEADLINE)).code());
            assertEquals(com.arte.article.contract.ArticleErrorCode.NOT_FOUND, assertThrows(ArticleFailure.class,
                    () -> revisions.validateCanvasSource(auth, target, staleCanvasBranch.branch(), badSource).block(DEADLINE)).code());
            var input = new com.arte.article.contract.ArticleCanvas.SaveDraft(scope, article, branch, position, "canvas-editor", null, 0, source);
            var canvasMeta = new CommandMeta(RUN + "-canvas-draft", RUN);
            var canvasDraft = revisions.saveCanvasDraft(auth, canvasMeta, input).block(DEADLINE);
            assertEquals(canvasDraft.operationId(), canvasDraft.value().canvasDraftId());
            assertEquals(1L, canvasDraft.value().canvasDraftVersion());
            var draftLocation = new ArticleCanvas.Location(scope, article, branch, null, canvasDraft.value().canvasDraftId());
            var draftDetail = queries.canvasDetail(auth, draftLocation).block(DEADLINE);
            assertTrue(draftDetail.editable());
            assertEquals("canvas-editor", draftDetail.draftEditorInstance());
            assertEquals(canvasDraft.value().sourceDigest(), draftDetail.source().sourceDigest());
            var branchLocation = new ArticleCanvas.Location(scope, article, branch, null, null);
            assertEquals(List.of(draftDetail.draft()), queries.canvasDetail(auth, branchLocation).block(DEADLINE).drafts());
            var disabledCanvasQueries = new R2dbcArticleWritingQueries(db, transactions, identity, receipts, revisions, json, false);
            var disabledCanvas = disabledCanvasQueries.canvasDetail(auth, branchLocation).block(DEADLINE);
            assertFalse(disabledCanvas.editable());
            assertTrue(disabledCanvas.drafts().isEmpty());
            assertEquals(CommandDeliveryEnum.REPLAYED, revisions.saveCanvasDraft(auth, canvasMeta, input).block(DEADLINE).delivery());
            var modified = new com.arte.article.contract.ArticleCanvas.Source("drawio", "renamed", drawio, sourceDigest, 1);
            var change = new com.arte.article.contract.ArticleCanvas.SaveDraft(scope, article, branch, position, "canvas-editor",
                    canvasDraft.value().canvasDraftId(), 1, modified);
            var changeMeta = new CommandMeta(RUN + "-canvas-update", RUN);
            assertEquals("canvas rollback", assertThrows(IllegalStateException.class, () -> transactions.required(() ->
                    revisions.saveCanvasDraft(auth, changeMeta, change).then(Mono.error(new IllegalStateException("canvas rollback"))))
                    .block(DEADLINE)).getMessage());
            assertEquals(2L, revisions.saveCanvasDraft(auth, changeMeta, change).block(DEADLINE).value().canvasDraftVersion());
            assertEquals(com.arte.article.contract.ArticleErrorCode.DRAFT_CONFLICT, assertThrows(com.arte.article.contract.ArticleFailure.class,
                    () -> revisions.saveCanvasDraft(auth, new CommandMeta(RUN + "-canvas-stale", RUN), change).block(DEADLINE)).code());
            String whiteboard = """
                    { "format": "arte-whiteboard-v1",
                      "scene": { "type": "excalidraw", "elements": [], "appState": { "viewBackgroundColor": "#ffffff" } },
                      "assets": [] }
                    """;
            var whiteboardSource = new com.arte.article.contract.ArticleCanvas.Source("whiteboard", "白板", whiteboard,
                    CanonicalJson.sha256(whiteboard), 1);
            var whiteboardInput = new com.arte.article.contract.ArticleCanvas.SaveDraft(scope, article, branch, position,
                    "whiteboard-editor", null, 0, whiteboardSource);
            var whiteboardDraft = revisions.saveCanvasDraft(auth, new CommandMeta(RUN + "-whiteboard-draft", RUN), whiteboardInput).block(DEADLINE).value();
            assertNotNull(whiteboardDraft.canonicalSource());
            assertEquals(CanonicalJson.sha256(whiteboardDraft.canonicalSource()), whiteboardDraft.sourceDigest());
            scopeSql(scope, """
                    INSERT INTO arte_article_attachment_link (tenant_id, workspace_id, article_id, attachment_id, reference_kind,
                        reference_id, reference_version, node_id)
                    VALUES (:tenant, :workspace, :article, :attachment, 'CANVAS_DRAFT', :id, 1, 'old-asset')
                    """).bind("article", article).bind("attachment", attachment).bind("id", whiteboardDraft.canvasDraftId()).then().block(DEADLINE);
            var clearAssets = new com.arte.article.contract.ArticleCanvas.SaveDraft(scope, article, branch, position, "whiteboard-editor",
                    whiteboardDraft.canvasDraftId(), 1, new com.arte.article.contract.ArticleCanvas.Source("whiteboard", "清空素材", whiteboard,
                            whiteboardSource.sourceDigest(), 1));
            assertEquals(2L, revisions.saveCanvasDraft(auth, new CommandMeta(RUN + "-whiteboard-clear", RUN), clearAssets)
                    .block(DEADLINE).value().canvasDraftVersion());
            assertEquals(0L, db.sql("SELECT COUNT(*) FROM arte_article_attachment_link WHERE reference_kind = 'CANVAS_DRAFT' AND reference_id = :id")
                    .bind("id", whiteboardDraft.canvasDraftId()).mapValue(Long.class).one().block(DEADLINE));
            var canvasCommit = new com.arte.article.contract.ArticleCanvas.Commit(scope, article, branch, position,
                    canvasDraft.value().canvasDraftId(), 2, 1L, null);
            var commitCanvasMeta = new CommandMeta(RUN + "-canvas-commit", RUN);
            assertEquals("canvas commit rollback", assertThrows(IllegalStateException.class, () -> transactions.required(() ->
                    revisions.commitCanvas(auth, commitCanvasMeta, canvasCommit).then(Mono.error(new IllegalStateException("canvas commit rollback"))))
                    .block(DEADLINE)).getMessage());
            assertEquals(5L, countOrganizationRows("arte_article_revision", "tenant_id", scope.tenantId()));
            var appliedCanvas = revisions.commitCanvas(auth, commitCanvasMeta, canvasCommit).block(DEADLINE);
            assertEquals(6L, appliedCanvas.value().revisionNo());
            assertEquals(appliedCanvas, queries.canvasReceipt(auth, scope, ArticleCanvasService.COMMIT, commitCanvasMeta.operationKey()).block(DEADLINE));
            assertEquals(com.arte.article.contract.ArticleErrorCode.NOT_FOUND, assertThrows(ArticleFailure.class,
                    () -> queries.canvasReceipt(auth, scope, ArticleCanvasService.SAVE_DRAFT, canvasMeta.operationKey()).block(DEADLINE)).code());
            assertEquals(CommandDeliveryEnum.REPLAYED, revisions.commitCanvas(auth, commitCanvasMeta, canvasCommit).block(DEADLINE).delivery());
            assertEquals(0L, db.sql("SELECT COUNT(*) FROM arte_article_canvas_draft WHERE id = :id").bind("id", canvasCommit.canvasDraftId())
                    .mapValue(Long.class).one().block(DEADLINE));
            assertEquals(1L, db.sql("""
                            SELECT COUNT(*) FROM arte_article_canvas_link
                            WHERE article_id = :article AND branch_id = '' AND branch_revision = 6 AND node_id = :node AND canvas_version_id = :version
                            """).bind("article", article).bind("node", appliedCanvas.value().nodeId())
                    .bind("version", appliedCanvas.value().version().canvasVersionId()).mapValue(Long.class).one().block(DEADLINE));
            var sourceBranch = new com.arte.article.contract.ArticleCanvas.Branch("FORMAL", 6, null);
            var location = new com.arte.article.contract.ArticleCanvas.Location(scope, article, sourceBranch, appliedCanvas.value().nodeId(), null);
            var fixedDetail = queries.canvasDetail(auth, location).block(DEADLINE);
            assertEquals(appliedCanvas.value().version(), fixedDetail.version());
            assertEquals(appliedCanvas.value().nodeId(), fixedDetail.targetNode().nodeId());
            assertNull(fixedDetail.source());
            String previewCanvas = fixedDetail.version().canvasId();
            String previewVersion = fixedDetail.version().canvasVersionId();
            var drawioDownload = queries.canvasSource(auth, location, previewCanvas, previewVersion, true).block(DEADLINE);
            assertTrue(drawioDownload.name().endsWith(".drawio"));
            assertEquals(fixedDetail.version().sourceDigest(), CanonicalJson.sha256(new String(drawioDownload.bytes(), java.nio.charset.StandardCharsets.UTF_8)));
            assertEquals("PENDING", queries.canvasPreview(auth, location, previewCanvas, previewVersion, 1, "thumbnail").block(DEADLINE).state());
            revisions.putCanvasPreview(auth, location, previewCanvas, previewVersion, 1, "thumbnail", new byte[0]).block(DEADLINE);
            var failedPreview = queries.canvasPreview(auth, location, previewCanvas, previewVersion, 1, "thumbnail").block(DEADLINE);
            assertEquals("FAILED", failedPreview.state());
            assertNull(failedPreview.png());
            Mono.when(revisions.putCanvasPreview(auth, location, previewCanvas, previewVersion, 1, "thumbnail", pixels),
                    revisions.putCanvasPreview(auth, location, previewCanvas, previewVersion, 1, "thumbnail", new byte[0])).block(DEADLINE);
            var readyPreview = queries.canvasPreview(auth, location, previewCanvas, previewVersion, 1, "thumbnail").block(DEADLINE);
            assertEquals("READY", readyPreview.state());
            assertEquals(1, javax.imageio.ImageIO.read(new java.io.ByteArrayInputStream(readyPreview.png())).getWidth());
            revisions.putCanvasPreview(auth, location, previewCanvas, previewVersion, 1, "thumbnail", new byte[0]).block(DEADLINE);
            assertArrayEquals(readyPreview.png(), queries.canvasPreview(auth, location, previewCanvas, previewVersion, 1, "thumbnail").block(DEADLINE).png());
            assertThrows(IllegalArgumentException.class,
                    () -> queries.canvasPreview(auth, location, previewCanvas, previewVersion, 2, "thumbnail").block(DEADLINE));
            var copy = new com.arte.article.contract.ArticleCanvas.Copy(location, scope, article, sourceBranch, position);
            var copyMeta = new CommandMeta(RUN + "-canvas-copy", RUN);
            var copied = revisions.copyCanvas(auth, copyMeta, copy).block(DEADLINE);
            assertEquals(7L, copied.value().revisionNo());
            assertEquals(copied, queries.canvasReceipt(auth, scope, ArticleCanvasService.COPY, copyMeta.operationKey()).block(DEADLINE));
            assertNotEquals(appliedCanvas.value().version().canvasId(), copied.value().version().canvasId());
            assertEquals(appliedCanvas.value().version().sourceDigest(), copied.value().version().sourceDigest());
            assertEquals(CommandDeliveryEnum.REPLAYED, revisions.copyCanvas(auth, copyMeta, copy).block(DEADLINE).delivery());
            scopeSql(scope, """
                            UPDATE arte_article_attachment SET storage_state = 'EXTERNAL', payload = NULL, byte_size = :size, digest = :digest
                            WHERE tenant_id = :tenant AND workspace_id = :workspace AND id = :id
                            """).bind("id", replacement).bind("size", pixels.length).bind("digest", pixelDigest).then()
                    .then(db.sql("""
                            INSERT INTO arte_platform_resource_grant (id, resource_key, source_identity_digest, payload, version)
                            VALUES (:id, :key, :source, :payload, 0)
                            """).bind("id", attach.id()).bind("key", attachmentKey).bind("source", PlatformJson.resourceGrantSourceKey(attach))
                            .bind("payload", json.write(attach)).then()).block(DEADLINE);
            String imageSource = """
                    {"format":"arte-whiteboard-v1","scene":{"type":"excalidraw","appState":{"viewBackgroundColor":"#ffffff"},
                    "elements":[{"type":"image","id":"one-image","fileId":"asset","x":0,"y":0,"width":1,"height":1,"angle":0}]},
                    "assets":[{"fileId":"asset","attachmentId":"%s","mediaType":"image/png","size":%d,"sha256":"%s"}]}
                    """.formatted(replacement, pixels.length, pixelDigest);
            var withAsset = new com.arte.article.contract.ArticleCanvas.SaveDraft(scope, article, branch, position, "asset-editor", null, 0,
                    new com.arte.article.contract.ArticleCanvas.Source("whiteboard", "带素材白板", imageSource, CanonicalJson.sha256(imageSource), 1));
            var assetMeta = new CommandMeta(RUN + "-whiteboard-with-asset", RUN);
            var assetDraft = revisions.saveCanvasDraft(auth, assetMeta, withAsset).block(DEADLINE);
            assertEquals(1, reads.get());
            assertEquals(CommandDeliveryEnum.REPLAYED, revisions.saveCanvasDraft(auth, assetMeta, withAsset).block(DEADLINE).delivery());
            assertEquals(1, reads.get());
            assertEquals(replacement, db.sql("""
                            SELECT attachment_id FROM arte_article_attachment_link WHERE reference_kind = 'CANVAS_DRAFT' AND reference_id = :id
                            """).bind("id", assetDraft.value().canvasDraftId()).mapValue(String.class).one().block(DEADLINE));
            var assetDraftLocation = new ArticleCanvas.Location(scope, article, branch, null, assetDraft.value().canvasDraftId());
            assertArrayEquals(pixels, queries.canvasAsset(auth, assetDraftLocation, null, null, "asset").block(DEADLINE).bytes());
            assertEquals(2, reads.get());
            var commitAsset = new com.arte.article.contract.ArticleCanvas.Commit(scope, article, branch, position,
                    assetDraft.value().canvasDraftId(), 1, 1L, null);
            var publishAssetMeta = new CommandMeta(RUN + "-publish-asset-canvas", RUN);
            var publishedAsset = revisions.commitCanvas(auth, publishAssetMeta, commitAsset).block(DEADLINE);
            assertEquals(8L, publishedAsset.value().revisionNo());
            assertEquals(3, reads.get());
            assertEquals(CommandDeliveryEnum.REPLAYED, revisions.commitCanvas(auth, publishAssetMeta, commitAsset).block(DEADLINE).delivery());
            db.sql("DELETE FROM arte_platform_resource_grant WHERE id = :id").bind("id", attach.id()).then().block(DEADLINE);
            var assetBranch = new com.arte.article.contract.ArticleCanvas.Branch("FORMAL", 8, null);
            var assetLocation = new com.arte.article.contract.ArticleCanvas.Location(scope, article, assetBranch, publishedAsset.value().nodeId(), null);
            var copyAsset = new com.arte.article.contract.ArticleCanvas.Copy(assetLocation, scope, article, assetBranch, position);
            var copyAssetMeta = new CommandMeta(RUN + "-copy-asset-canvas", RUN);
            var copiedAsset = revisions.copyCanvas(auth, copyAssetMeta, copyAsset).block(DEADLINE);
            assertEquals(9L, copiedAsset.value().revisionNo());
            assertEquals(CommandDeliveryEnum.REPLAYED, revisions.copyCanvas(auth, copyAssetMeta, copyAsset).block(DEADLINE).delivery());
            assertEquals(4, reads.get());
            var assetCanvas = publishedAsset.value().version();
            var canonicalWhiteboard = queries.canvasSource(auth, assetLocation, assetCanvas.canvasId(), assetCanvas.canvasVersionId(), false).block(DEADLINE);
            assertTrue(canonicalWhiteboard.name().endsWith(".json"));
            assertEquals(4, reads.get());
            var nativeWhiteboard = queries.canvasSource(auth, assetLocation, assetCanvas.canvasId(), assetCanvas.canvasVersionId(), true).block(DEADLINE);
            assertTrue(nativeWhiteboard.name().endsWith(".excalidraw"));
            String dataUrl = canvasJson.readTree(nativeWhiteboard.bytes()).path("files").path("asset").path("dataURL").asString();
            assertEquals("data:image/png;base64," + java.util.Base64.getEncoder().encodeToString(pixels), dataUrl);
            var linkedAsset = queries.canvasAsset(auth, assetLocation, assetCanvas.canvasId(), assetCanvas.canvasVersionId(), "asset").block(DEADLINE);
            assertEquals("image/png", linkedAsset.mediaType());
            assertArrayEquals(pixels, linkedAsset.bytes());
            assertEquals(6, reads.get());
            assertEquals(com.arte.article.contract.ArticleErrorCode.NOT_FOUND, assertThrows(ArticleFailure.class,
                    () -> queries.canvasAsset(auth, assetLocation, assetCanvas.canvasId(), assetCanvas.canvasVersionId(), "missing").block(DEADLINE)).code());
            var beforePersonal = queries.personal(auth, target).block(DEADLINE);
            assertNull(beforePersonal.readAt());
            assertNull(beforePersonal.favoriteAt());
            var readingMeta = new CommandMeta(RUN + "-personal-reading", RUN);
            var racingReads = Mono.zip(revisions.updatePersonal(auth, readingMeta, target, null),
                    revisions.updatePersonal(auth, readingMeta, target, null)).block(DEADLINE);
            assertEquals(Set.of(CommandDeliveryEnum.APPLIED, CommandDeliveryEnum.REPLAYED),
                    Set.of(racingReads.getT1().delivery(), racingReads.getT2().delivery()));
            assertEquals(racingReads.getT1().value(), racingReads.getT2().value());
            var reading = racingReads.getT1().value();
            assertNotNull(reading.readAt());
            assertNull(reading.favoriteAt());
            var favoriteMeta = new CommandMeta(RUN + "-personal-favorite", RUN);
            var favorite = revisions.updatePersonal(auth, favoriteMeta, target, true).block(DEADLINE).value();
            assertNotNull(favorite.favoriteAt());
            assertEquals(reading.readAt(), favorite.readAt());
            assertEquals(favorite, revisions.updatePersonal(auth, new CommandMeta(RUN + "-personal-noop", RUN), target, true).block(DEADLINE).value());
            assertEquals(PlatformErrorCodeEnum.IDEMPOTENCY_CONFLICT, assertThrows(PlatformException.class,
                    () -> revisions.updatePersonal(auth, favoriteMeta, target, false).block(DEADLINE)).getCode());
            var removeFavorite = new CommandMeta(RUN + "-personal-remove", RUN);
            assertThrows(IllegalStateException.class, () -> transactions.required(() -> revisions.updatePersonal(auth, removeFavorite, target, false)
                    .then(Mono.error(new IllegalStateException("rollback personal state")))).block(DEADLINE));
            assertEquals(favorite, queries.personal(auth, target).block(DEADLINE));
            assertEquals(reading, revisions.updatePersonal(auth, removeFavorite, target, false).block(DEADLINE).value());
            assertEquals(2L, db.sql("""
                            SELECT COUNT(*) FROM arte_article_attachment_link WHERE reference_kind = 'CANVAS_VERSION'
                             AND attachment_id = :asset AND reference_id IN (:ids)
                            """).bind("asset", replacement).bind("ids", List.of(publishedAsset.value().version().canvasVersionId(), copiedAsset.value().version().canvasVersionId()))
                    .mapValue(Long.class).one().block(DEADLINE));
            scopeSql(scope, """
                            DELETE FROM arte_article_canvas_link WHERE tenant_id = :tenant AND workspace_id = :workspace
                              AND article_id = :article AND branch_id = '' AND branch_revision = 6 AND node_id = :node
                            """).bind("article", article).bind("node", appliedCanvas.value().nodeId()).then().block(DEADLINE);
            assertEquals(com.arte.article.contract.ArticleErrorCode.NOT_FOUND,
                    assertThrows(ArticleFailure.class, () -> queries.canvasDetail(auth, location).block(DEADLINE)).code());
            assertEquals(com.arte.article.contract.ArticleErrorCode.NOT_FOUND, assertThrows(ArticleFailure.class,
                    () -> queries.canvasPreview(auth, location, previewCanvas, previewVersion, 1, "thumbnail").block(DEADLINE)).code());
            db.sql("UPDATE arte_article_folder_membership SET generation = 2 WHERE article_id = :article").bind("article", article).then().block(DEADLINE);
            assertEquals(com.arte.article.contract.ArticleErrorCode.NOT_FOUND,
                    assertThrows(ArticleFailure.class, () -> queries.personal(auth, target).block(DEADLINE)).code());
            assertEquals(PlatformErrorCodeEnum.ACCESS_DENIED, assertThrows(PlatformException.class,
                    () -> revisions.updatePersonal(auth, favoriteMeta, target, true).block(DEADLINE)).getCode());
            assertEquals(com.arte.article.contract.ArticleErrorCode.NOT_FOUND, assertThrows(ArticleFailure.class,
                    () -> queries.canvasSource(auth, assetLocation, assetCanvas.canvasId(), assetCanvas.canvasVersionId(), true).block(DEADLINE)).code());
            assertEquals(6, reads.get());
            assertEquals(com.arte.article.contract.ArticleErrorCode.NOT_FOUND, assertThrows(ArticleFailure.class,
                    () -> revisions.validateCanvasSource(auth, target, branch, badSource).block(DEADLINE)).code());
            assertEquals(com.arte.article.contract.ArticleErrorCode.NOT_FOUND, assertThrows(ArticleFailure.class,
                    () -> queries.canvasReceipt(auth, scope, ArticleCanvasService.COPY, copyMeta.operationKey()).block(DEADLINE)).code());
            assertEquals(com.arte.article.contract.ArticleErrorCode.NOT_FOUND, assertThrows(com.arte.article.contract.ArticleFailure.class,
                    () -> queries.receipt(auth, scope, "article:revision:checkpoint", meta.operationKey()).block(DEADLINE)).code());
            assertEquals(com.arte.article.contract.ArticleErrorCode.NOT_FOUND, assertThrows(com.arte.article.contract.ArticleFailure.class,
                    () -> queries.history(auth, target, null).block(DEADLINE)).code());
            assertEquals(com.arte.article.contract.ArticleErrorCode.NOT_FOUND, assertThrows(com.arte.article.contract.ArticleFailure.class,
                    () -> queries.locate(auth, article).block(DEADLINE)).code());
            assertEquals(PlatformErrorCodeEnum.ACCESS_DENIED, assertThrows(PlatformException.class,
                    () -> revisions.checkpoint(auth, meta, target, 1, "草稿").block(DEADLINE)).getCode());
            assertEquals(PlatformErrorCodeEnum.ACCESS_DENIED, assertThrows(PlatformException.class, () -> revisions.save(auth, save).block(DEADLINE)).getCode());
            assertEquals(25L, countOrganizationRows("arte_platform_command", "tenant_id", scope.tenantId()));
            assertEquals(13L, countOrganizationRows("arte_platform_audit", "tenant_id", scope.tenantId()));
            assertEquals(8L, db.sql("""
                    SELECT COUNT(*) FROM arte_platform_outbox WHERE event_type = :type
                      AND JSON_UNQUOTE(JSON_EXTRACT(event, '$.scope.tenantId')) = :tenant
                    """).bind("type", ArticleRevisionCommitted.EVENT_TYPE).bind("tenant", scope.tenantId()).mapValue(Long.class).one().block(DEADLINE));
            String expired = RUN + "-expired-temp-attachment";
            scopeSql(scope, """
                    INSERT INTO arte_article_attachment (id, tenant_id, workspace_id, owner_id, file_name, media_type, byte_size,
                        digest, state, version, expires_at, created_at)
                    VALUES (:id, :tenant, :workspace, :owner, 'expired.bin', 'application/octet-stream', 1,
                        :digest, 'UPLOADING', 0, '2020-01-01', UTC_TIMESTAMP(6))
                    """).bind("id", expired).bind("owner", subject).bind("digest", "b".repeat(64)).then()
                    .then(db.sql("UPDATE arte_article_attachment SET expires_at = '2020-01-01' WHERE id = :id")
                            .bind("id", attachment).then()).block(DEADLINE);
            Mono.when(revisions.cleanTemporaryAttachments(), revisions.cleanTemporaryAttachments()).block(FIXTURE_DEADLINE);
            var storageStates = db.sql("SELECT id, state FROM arte_article_attachment WHERE id IN (:ids)").bind("ids", List.of(expired, attachment))
                    .map((row, columns) -> Map.entry(row.get("id", String.class), row.get("state", String.class)))
                    .all().collectMap(Map.Entry::getKey, Map.Entry::getValue).block(DEADLINE);
            assertEquals(Map.of(expired, "RETIRED", attachment, "READY"), storageStates);
            assertEquals(1L, db.sql("SELECT version FROM arte_article_attachment WHERE id = :id").bind("id", expired).mapValue(Long.class)
                    .one().block(DEADLINE));
        } finally {
            db.sql("DELETE FROM arte_platform_resource_grant WHERE resource_key IN (:key, :attachment)").bind("key", key).bind("attachment", attachmentKey).then()
                    .then(db.sql("DELETE FROM arte_platform_resource_access WHERE resource_key IN (:key, :attachment)").bind("key", key)
                            .bind("attachment", attachmentKey).then())
                    .then(db.sql("DELETE FROM arte_article_delivery_candidate WHERE delivery_id = :id").bind("id", delivery).then())
                    .then(db.sql("""
                            DELETE p FROM arte_article_canvas_preview p JOIN arte_article_canvas_version v ON v.id = p.canvas_version_id
                            JOIN arte_article_canvas c ON c.id = v.canvas_id WHERE c.tenant_id = :tenant AND c.article_id = :article
                            """).bind("tenant", scope.tenantId()).bind("article", article).then())
                    .then(db.sql("DELETE FROM arte_article_canvas_link WHERE article_id = :id").bind("id", article).then())
                    .then(db.sql("""
                            DELETE v FROM arte_article_canvas_version v JOIN arte_article_canvas c ON c.id = v.canvas_id WHERE c.tenant_id = :tenant
                            """).bind("tenant", scope.tenantId()).then())
                    .thenMany(Flux.fromIterable(List.of("arte_article_share_rule_grant", "arte_article_share_rule", "arte_article_revision_checkpoint",
                            "arte_article_notice", "arte_article_search_work", "arte_article_semantic_work", "arte_article_delivery",
                            "arte_article_attachment_link", "arte_article_attachment", "arte_article_canvas_draft", "arte_article_canvas",
                            "arte_article_folder_membership", "arte_article_location", "arte_article_draft", "arte_article_personal",
                            "arte_article_revision", "arte_article_document", "arte_article_folder"))
                            .concatMap(table -> db.sql("DELETE FROM " + table + " WHERE tenant_id = :tenant").bind("tenant", scope.tenantId()).then()))
                    .then(purgeWorkspaceTenant(scope.tenantId(), subject)).block(FIXTURE_DEADLINE);
        }
    }

    @Test
    void articleWritingSettingsKeepExistingJsonAndEnforceVersionPermissionAndRollback() {
        var rules = new RbacIdentityProvider(null, null, null,
                new PlatformIdentityProperties(true, 0L, List.of()), List::of, Clock.systemUTC());
        var identity = new R2dbcRbacIdentityService(db, transactions, rules);
        var json = new PlatformJson();
        var settings = new R2dbcArticleWritingSettingsCommands(db, transactions, identity,
                new R2dbcCommandReceiptStore(db, transactions, json), json, () -> UUID.randomUUID().toString(), Clock.systemUTC(), false,
                context.getBean(PublicOutboxStore.class), new ArticleDocumentCodec(ArticleContentLimits.defaults()),
                org.mockito.Mockito.mock(R2dbcArticleRevisionCommands.class));
        var auth = authentication(actorCreatedAt, "user:list");
        String subject = transactions.required(() -> identity.requireCurrentActor(auth)).block(DEADLINE).actor().principal().subjectId();
        var scope = new Scope(RUN + "-settings-tenant", RUN + "-settings-space");
        var profile = new ArticleGovernance.Profile(true, "  清楚  ", "中文", "", "", "", false);
        var terms = new ArticleGovernance.WorkspaceTerms(true, "共用术语", "", "", true);
        var profileMeta = new CommandMeta(RUN + "-profile", RUN);
        var termsMeta = new CommandMeta(RUN + "-terms", RUN);
        try {
            seedRenameWorkspace(scope, subject, json).block(DEADLINE);
            var empty = settings.settings(auth, scope).block(DEADLINE);
            assertEquals(0L, empty.personalVersion());
            assertEquals(0L, empty.termsVersion());
            assertFalse(empty.personal().enabled());
            assertFalse(empty.terms().enabled());
            assertTrue(empty.canManageTerms());
            var input = new ArticleGovernance.ChangeProfile(scope, 0, profile);
            var results = Mono.zip(settings.saveProfile(auth, input, profileMeta), settings.saveProfile(auth, input, profileMeta)).block(DEADLINE);
            assertEquals(Set.of(CommandDeliveryEnum.APPLIED, CommandDeliveryEnum.REPLAYED),
                    Set.of(results.getT1().delivery(), results.getT2().delivery()));
            assertEquals(results.getT1().operationId(), results.getT2().operationId());
            var jdbc = new JdbcTemplate(context.getBean(DataSource.class));
            String profileId = ArticleGovernanceStore.profileId(scope, subject);
            String persisted = jdbc.queryForObject("SELECT profile_json FROM arte_article_writing_profile WHERE id = ?", String.class, profileId);
            assertEquals("清楚", ArticleGovernanceStore.readProfile(persisted, ArticleGovernance.Profile.class).tone());
            var differentProfile = new ArticleGovernance.Profile(false, "", "", "", "", "", false);
            var conflict = new ArticleGovernance.ChangeProfile(scope, 0, differentProfile);
            assertEquals(PlatformErrorCodeEnum.IDEMPOTENCY_CONFLICT, assertThrows(PlatformException.class,
                    () -> settings.saveProfile(auth, conflict, profileMeta).block(DEADLINE)).getCode());
            assertEquals(com.arte.article.contract.ArticleErrorCode.VERSION_CONFLICT, assertThrows(ArticleFailure.class,
                    () -> settings.saveProfile(auth, conflict, new CommandMeta(RUN + "-profile-stale", RUN)).block(DEADLINE)).code());
            var termInput = new ArticleGovernance.ChangeTerms(scope, 0, terms);
            assertEquals(1L, settings.saveTerms(auth, termInput, termsMeta).block(DEADLINE).resultVersion());
            var rollback = new ArticleGovernance.ChangeProfile(scope, 1, differentProfile);
            assertThrows(IllegalStateException.class, () -> transactions.required(() -> settings.saveProfile(auth, rollback,
                    new CommandMeta(RUN + "-rollback-profile", RUN)).then(Mono.error(new IllegalStateException("rollback settings")))).block(DEADLINE));
            assertEquals(persisted, jdbc.queryForObject("SELECT profile_json FROM arte_article_writing_profile WHERE id = ?", String.class, profileId));
            var expected = new ArticleGovernance.WritingSettings(1, ArticleGovernanceService.normalizeProfile(profile), 1, terms, true);
            assertEquals(expected, settings.settings(auth, scope).block(DEADLINE));
            db.sql("UPDATE arte_article_writing_profile SET profile_json = JSON_QUOTE(:profile) WHERE id = :id")
                    .bind("id", profileId).bind("profile", persisted).then().block(DEADLINE);
            assertEquals(expected, settings.settings(auth, scope).block(DEADLINE));
            assertEquals(2L, countOrganizationRows("arte_platform_command", "tenant_id", scope.tenantId()));
            scopeSql(scope, "UPDATE arte_platform_workspace_member SET role = 2 WHERE tenant_id = :tenant AND workspace_id = :workspace")
                    .then().block(DEADLINE);
            assertEquals(PlatformErrorCodeEnum.ACCESS_DENIED, assertThrows(PlatformException.class,
                    () -> settings.saveTerms(auth, termInput, termsMeta).block(DEADLINE)).getCode());
            assertEquals(CommandDeliveryEnum.REPLAYED, settings.saveProfile(auth, input, profileMeta).block(DEADLINE).delivery());
            assertEquals(new ArticleGovernance.WritingSettings(1, expected.personal(), 1, terms, false),
                    settings.settings(auth, scope).block(DEADLINE));
            scopeSql(scope, "DELETE FROM arte_platform_workspace_member WHERE tenant_id = :tenant AND workspace_id = :workspace")
                    .then().block(DEADLINE);
            assertEquals(PlatformErrorCodeEnum.NOT_FOUND, assertThrows(PlatformException.class,
                    () -> settings.settings(auth, scope).block(DEADLINE)).getCode());
        } finally {
            db.sql("DELETE FROM arte_article_writing_profile WHERE tenant_id = :tenant").bind("tenant", scope.tenantId()).then()
                    .then(purgeWorkspaceTenant(scope.tenantId(), subject)).block(DEADLINE);
        }
    }

    @Test
    void executionAndBudgetSnapshotsMatchExistingDataAndRejectMismatchedOwnership() {
        var codec = new JacksonExecutionRecordCodec();
        var reads = new R2dbcExecutionReadStore(db, transactions, codec);
        var owner = new ExecutionOwner(RUN + "-tenant", RUN + "-workspace", RUN + "-subject");
        String executionId = RUN + "-invocation";
        String attemptId = RUN + "-attempt";
        String reservationId = RUN + "-reservation";
        String invocationKey = CanonicalJson.key(executionId);
        String attemptKey = CanonicalJson.key(attemptId);
        String reservationKey = CanonicalJson.key(reservationId);
        String ownerKey = CanonicalJson.key(owner.tenantId(), owner.workspaceId(), owner.subjectId());
        var now = Instant.now();
        var executionContext = new ExecutionContext(executionId, RUN,
                new ExecutionAuthorization(new ExecutionPrincipal(owner.subjectId(), ACTOR, ExecutionPrincipal.Kind.USER),
                        owner.tenantId(), owner.workspaceId(), Set.of("ai:read"), RUN),
                now.plusSeconds(30), null, RUN + "-budget", RUN, RUN + "-operation");
        var request = new InvocationRequest<>(new DefinitionRef("capability", RUN, "1"),
                new DefinitionRef("binding", RUN, "1"), CapabilityDescriptor.Kind.TOOL,
                new ToolInvocation(RUN, new DefinitionRef("tool", RUN, "1"),
                        new StructuredValue.ObjectValue(Map.of())),
                new ExecutionOptions(executionContext.deadline(), 1, 4096, 0, 0), executionContext);
        var invocation = new Invocation(request, "1".repeat(64), null, null, null,
                Invocation.State.RUNNING, 1, attemptId, null, null, now, now);
        var attempt = new Attempt(attemptId, executionId, 1, RUN, 1, now.plusSeconds(30), 1,
                Attempt.State.RUNNING, Attempt.Dispatch.NOT_STARTED, null, reservationId, Usage.unknown(), null, now, now);
        var reservation = new BudgetReservation(reservationId, executionContext.budgetRef(), executionId, attemptId,
                new Money(new BigDecimal("1.25"), Currency.getInstance("CNY")), new DefinitionRef("rate", RUN, "1"),
                BudgetReservation.State.PENDING_RECONCILIATION, 1, now, now.plusSeconds(30));
        try {
            db.sql("""
                            INSERT INTO arte_ai_invocation (id_key, owner_key, workspace_snapshot, next_attempt, next_fence,
                                next_sequence, retained_after, written_bytes) VALUES (:id, :owner, :data, 1, 1, 0, 0, 0)
                            """).bind("id", invocationKey).bind("owner", ownerKey).bind("data", codec.encode(invocation)).then()
                    .then(db.sql("""
                                    INSERT INTO arte_ai_attempt (id_key, invocation_key, attempt_number, purpose, workspace_snapshot)
                                    VALUES (:id, :invocation, 1, 'EXECUTE', :data)
                                    """).bind("id", attemptKey).bind("invocation", invocationKey)
                            .bind("data", codec.encode(attempt)).then())
                    .then(db.sql("""
                                    INSERT INTO arte_ai_reservation (id_key, account_key, invocation_key, attempt_key, workspace_snapshot)
                                    VALUES (:id, :account, :invocation, :attempt, :data)
                                    """).bind("id", reservationKey).bind("account", CanonicalJson.key(executionContext.budgetRef()))
                            .bind("invocation", invocationKey).bind("attempt", attemptKey).bind("data", codec.encode(reservation)).then())
                    .block(DEADLINE);
            List<String> batch = List.of(executionId, RUN + "-missing", executionId);
            var legacy = new MybatisExecutionPersistence(context.getBean(DataSource.class), codec, Schedulers.boundedElastic());
            var actual = reads.snapshots(owner, batch).block(DEADLINE);
            assertNotNull(actual);
            assertEquals(legacy.snapshots(owner, batch).block(DEADLINE), actual);
            assertEquals(1, actual.size());
            assertEquals(InvocationBudgetState.PENDING_RECONCILIATION, actual.getFirst().budgetState());
            var stranger = new ExecutionOwner(owner.tenantId(), owner.workspaceId(), RUN + "-stranger");
            assertEquals(List.of(), reads.snapshots(stranger, batch).block(DEADLINE));
            assertEquals(legacy.find(owner, executionId).block(DEADLINE), reads.find(owner, executionId).block(DEADLINE));
            assertEquals(legacy.findAttempt(owner, executionId, attemptId).block(DEADLINE), reads.findAttempt(owner, executionId, attemptId).block(DEADLINE));
            assertNull(reads.find(stranger, executionId).block(DEADLINE));
            assertNull(reads.findAttempt(stranger, executionId, attemptId).block(DEADLINE));
            assertNull(reads.findAttempt(owner, RUN + "-other", attemptId).block(DEADLINE));
            assertFalse(reads.cancellationRequested(owner, executionId).block(DEADLINE));
            db.sql("""
                            INSERT INTO arte_ai_operation (invocation_key, operation_key, digest, first_sequence, event_count, result_snapshot)
                            VALUES (:id, :cancel, :digest, 0, 0, NULL)
                            """).bind("id", invocationKey).bind("cancel", CanonicalJson.key("control-cancel-requested", "v1"))
                    .bind("digest", "1".repeat(64)).then().block(DEADLINE);
            assertTrue(legacy.cancellationRequested(owner, executionId).block(DEADLINE));
            assertTrue(reads.cancellationRequested(owner, executionId).block(DEADLINE));
            assertFalse(reads.cancellationRequested(stranger, executionId).block(DEADLINE));
            assertFalse(reads.cancellationRequested(owner, RUN + "-missing").block(DEADLINE));
            assertThrows(IllegalArgumentException.class, () -> reads.snapshots(owner, java.util.Collections.nCopies(21, executionId)));

            var mismatched = new BudgetReservation(reservationId, reservation.budgetRef(), RUN + "-other", attemptId,
                    reservation.reserved(), reservation.rateVersion(), reservation.state(), reservation.version(), now, now.plusSeconds(30));
            db.sql("UPDATE arte_ai_reservation SET workspace_snapshot = :snapshot WHERE id_key = :id")
                    .bind("snapshot", codec.encode(mismatched)).bind("id", reservationKey).then().block(DEADLINE);
            assertThrows(IllegalStateException.class, () -> reads.snapshots(owner, batch).block(DEADLINE));
        } finally {
            db.sql("DELETE FROM arte_ai_operation WHERE invocation_key = :id").bind("id", invocationKey).then()
                    .then(db.sql("DELETE FROM arte_ai_reservation WHERE id_key = :id").bind("id", reservationKey).then())
                    .then(db.sql("DELETE FROM arte_ai_attempt WHERE id_key = :id").bind("id", attemptKey).then())
                    .then(db.sql("DELETE FROM arte_ai_invocation WHERE id_key = :id").bind("id", invocationKey).then())
                    .block(DEADLINE);
        }
    }

    @Test
    void eventReadChecksInheritedToolEvidenceThroughIndependentSnapshotStore() {
        var codec = new JacksonExecutionRecordCodec();
        var reads = new R2dbcExecutionReadStore(db, transactions, codec);
        var payloads = new MybatisPayloadPersistence(context.getBean(DataSource.class), codec, Schedulers.boundedElastic());
        var budgets = new R2dbcBudgetSettlementService(db, transactions, codec, new LocalExecutionEventNotifier());
        var results = new R2dbcExecutionResultStore(db, transactions, codec, budgets);
        var auth = org.mockito.Mockito.mock(AdmissionAuthorization.class);
        var props = newAiExecutionProperties();
        var attempts = new R2dbcExecutionAttemptStore(db, transactions, codec,
                new R2dbcExecutionOutboxStore(db, transactions, budgets, props), budgets, props);
        var events = new R2dbcExecutionEventStore(db, transactions, codec, budgets, attempts);
        var service = new DefaultExecutionEventService(auth, reads, events, results, null, Clock.systemUTC(), null, null, null, reads, reads);
        var owner = new ExecutionOwner(RUN + "-lineage-tenant", RUN + "-lineage-space", RUN + "-lineage-subject");
        String ownerKey = CanonicalJson.key(owner.tenantId(), owner.workspaceId(), owner.subjectId());
        String modelId = RUN + "-lineage-model";
        String runId = RUN + "-lineage-run";
        String childId = RUN + "-lineage-tool";
        var principal = new ExecutionPrincipal(owner.subjectId(), ACTOR, ExecutionPrincipal.Kind.USER);
        var authority = new ExecutionAuthorization(principal, owner.tenantId(), owner.workspaceId(), Set.of("ai:read"), RUN);
        Instant now = Instant.now();
        var model = new ExecutionContext(modelId, RUN, authority, now.plusSeconds(600), null, null, RUN, modelId);
        var child = new ExecutionContext(childId, RUN, authority, model.deadline(), runId, null, RUN, childId);
        var cap = new DefinitionRef("capability", RUN, "1");
        var binding = new DefinitionRef("binding", RUN, "1");
        var options = new ExecutionOptions(model.deadline(), 1, 4096, 0, 0);
        var childResult = new ResultRef(CanonicalJson.key(childId), "tool-result", 1, "1".repeat(64), false);
        var lineage = new ChatLineage(List.of(), 0, false, List.of(new ChatLineage.ToolOutcome(runId, childId, childResult)));
        var messages = List.of(new ChatMessage("user", ChatMessage.Role.USER, List.of(new ChatMessage.Text("tool evidence")), List.of(), null));
        var snapshot = new ContextSnapshot(RUN + "-lineage-input", null, binding, messages, List.of(), new ContextBudget(4096, 1024, 128, 0),
                10, true, TextInputs.TOKENIZER, List.of(), "1".repeat(64), now, model.deadline(), null, List.of(), lineage);
        var source = new Invocation(new InvocationRequest<>(cap, binding, CapabilityDescriptor.Kind.TOOL,
                new ToolInvocation(RUN, new DefinitionRef("tool", RUN, "1"), new StructuredValue.ObjectValue(Map.of())), options, child),
                "2".repeat(64), null, null, null, Invocation.State.SUCCEEDED, 1, RUN + "-lineage-attempt", childResult, null, now, now);
        var derived = new Invocation(new InvocationRequest<>(cap, binding, CapabilityDescriptor.Kind.GENERATION,
                new GenerationRequest(messages, new GenerationOptions(128, null, null, List.of()), List.of(), new GenerationRequest.TextOutput()),
                options.withInheritedToolEvidence(true), model), "3".repeat(64), null, snapshot.snapshotId(), null,
                Invocation.State.ACCEPTED, 0, null, null, null, now, now);
        String snapshotKey = CanonicalJson.key(ownerKey, snapshot.snapshotId());
        var keys = List.of(CanonicalJson.key(modelId), CanonicalJson.key(childId));
        try {
            assertEquals(StoreOutcome.Code.APPLIED, payloads.put(owner, snapshot).block(DEADLINE).code());
            Flux.just(derived, source).concatMap(invocation -> db.sql("""
                    INSERT INTO arte_ai_invocation (id_key, owner_key, workspace_snapshot, next_attempt, next_fence,
                        next_sequence, retained_after, written_bytes) VALUES (:id, :owner, :snapshot, 0, 0, 0, 0, 0)
                    """).bind("id", CanonicalJson.key(invocation.request().context().executionId()))
                    .bind("owner", ownerKey).bind("snapshot", codec.encode(invocation)).then()).then().block(DEADLINE);
            org.mockito.Mockito.when(auth.require(model, AdmissionAuthorization.READ)).thenReturn(Mono.just(model));
            org.mockito.Mockito.when(auth.readInvocation(derived, model)).thenReturn(Mono.just(derived));
            org.mockito.Mockito.when(auth.readInvocation(source, model)).thenReturn(Mono.just(source), Mono.error(new AccessDeniedException("tool access revoked")));
            var cursor = new ExecutionEvent.Cursor(modelId, 0);
            assertEquals(cursor, service.replay(cursor, 10, model).block(DEADLINE).value().next());
            assertThrows(AccessDeniedException.class, () -> service.replay(cursor, 10, model).block(DEADLINE));
        } finally {
            db.sql("DELETE FROM arte_ai_context_snapshot WHERE id_key = :id").bind("id", snapshotKey).then()
                    .then(db.sql("DELETE FROM arte_ai_lock WHERE lock_key = :id").bind("id", CanonicalJson.key("context-payload", snapshotKey)).then())
                    .then(db.sql("DELETE FROM arte_ai_invocation WHERE id_key IN (:ids)").bind("ids", keys).then()).block(FIXTURE_DEADLINE);
        }
    }

    @Test
    void modelContextSnapshotUsesCallerTransactionAndPreservesOwnerAndDigest() {
        var codec = new JacksonExecutionRecordCodec();
        var reads = new R2dbcExecutionReadStore(db, transactions, codec);
        var writer = new R2dbcContextSnapshotStore(db, transactions, codec);
        var payloads = new com.arte.ainew.persistence.mybatis.MybatisPayloadPersistence(context.getBean(DataSource.class), codec, Schedulers.boundedElastic());
        var owner = new ExecutionOwner(RUN + "-dispatch-context-tenant", RUN + "-dispatch-context-space", RUN + "-dispatch-context-user");
        Instant now = Instant.now();
        var snapshot = new ContextSnapshot(RUN + "-dispatch-context", null, new DefinitionRef("binding", RUN, "1"), List.of(
                new ChatMessage("user", ChatMessage.Role.USER, List.of(new ChatMessage.Text("dispatch snapshot")), List.of(), null)),
                List.of(), new ContextBudget(8192, 4096, 1024, 1024), 10, true, "fixture", List.of(), "0".repeat(64), now, now.plusSeconds(600));
        String key = CanonicalJson.key(CanonicalJson.key(owner.tenantId(), owner.workspaceId(), owner.subjectId()), snapshot.snapshotId());
        try {
            var write = writer.putInCurrentTransaction(owner, snapshot);
            assertThrows(IllegalStateException.class, () -> write.block(DEADLINE));
            assertThrows(IllegalStateException.class, () -> transactions.readOnly(() -> write).block(DEADLINE));
            assertEquals("rollback input snapshot", assertThrows(IllegalStateException.class, () -> transactions.required(() ->
                    write.doOnNext(outcome -> assertEquals(StoreOutcome.Code.APPLIED, outcome.code()))
                            .then(reads.findSnapshot(owner, snapshot.snapshotId()).doOnNext(found -> assertEquals(snapshot, found))
                                    .switchIfEmpty(Mono.error(new AssertionError("Snapshot must be visible in its caller transaction"))))
                            .then(Mono.error(new IllegalStateException("rollback input snapshot")))).block(DEADLINE)).getMessage());
            assertNull(reads.findSnapshot(owner, snapshot.snapshotId()).block(DEADLINE));
            assertEquals(StoreOutcome.Code.APPLIED, transactions.required(() -> write).block(DEADLINE).code());
            assertEquals(StoreOutcome.Code.REPLAYED, payloads.put(owner, snapshot).block(DEADLINE).code());
            assertEquals(StoreOutcome.Code.REPLAYED, transactions.required(() -> write).block(DEADLINE).code());
            var changed = new ContextSnapshot(snapshot.snapshotId(), null, snapshot.modelBinding(), snapshot.messages(), List.of(),
                    snapshot.budget(), 11, true, snapshot.tokenizerVersion(), List.of(), snapshot.contentDigest(), now, snapshot.expiresAt());
            assertEquals(StoreOutcome.Code.IDEMPOTENCY_CONFLICT,
                    transactions.required(() -> writer.putInCurrentTransaction(owner, changed)).block(DEADLINE).code());
            assertEquals(payloads.find(owner, snapshot.snapshotId()).block(DEADLINE), reads.findSnapshot(owner, snapshot.snapshotId()).block(DEADLINE));
            assertNull(reads.findSnapshot(new ExecutionOwner(owner.tenantId(), owner.workspaceId(), RUN + "-other"), snapshot.snapshotId()).block(DEADLINE));
            assertNull(reads.findSnapshot(owner, RUN + "-missing").block(DEADLINE));
            db.sql("UPDATE arte_ai_context_snapshot SET payload_digest = :digest WHERE id_key = :id")
                    .bind("id", key).bind("digest", "1".repeat(64)).then().block(DEADLINE);
            assertThrows(IllegalStateException.class, () -> reads.findSnapshot(owner, snapshot.snapshotId()).block(DEADLINE));
            assertThrows(IllegalStateException.class, () -> transactions.required(() -> write).block(DEADLINE));
        } finally {
            db.sql("DELETE FROM arte_ai_context_snapshot WHERE id_key = :id").bind("id", key).then()
                    .then(db.sql("DELETE FROM arte_ai_lock WHERE lock_key = :id").bind("id", CanonicalJson.key("context-payload", key)).then())
                    .block(DEADLINE);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"standalone", "legacy-chat", "registered-chat"})
    void generationAdmissionCommitsSnapshotReceiptEventsAndDispatchAtomically(String scenario) {
        var codec = new JacksonExecutionRecordCodec();
        var budget = new R2dbcBudgetSettlementService(db, transactions, codec, new LocalExecutionEventNotifier());
        var dispatch = new LocalDispatchNotifier();
        var outbox = new R2dbcExecutionOutboxStore(db, transactions, budget, newAiExecutionProperties());
        var store = new R2dbcGenerationAdmissionStore(db, transactions, codec, new R2dbcContextSnapshotStore(db, transactions, codec),
                budget, outbox, dispatch, true);
        var states = new R2dbcConversationStateStore(db, transactions, codec, outbox, budget);
        var reads = new R2dbcExecutionReadStore(db, transactions, codec);
        var legacy = new MybatisExecutionPersistence(context.getBean(DataSource.class), codec, Schedulers.boundedElastic());
        var owner = new ExecutionOwner(RUN + "-admit-tenant", RUN + "-admit-space", RUN + "-admit-user");
        String execution = RUN + "-native-accept-" + scenario;
        String invocationKey = CanonicalJson.key(execution);
        Instant now = Instant.now().truncatedTo(ChronoUnit.MILLIS);
        var actor = new ExecutionContext(execution, RUN, new ExecutionAuthorization(new ExecutionPrincipal(owner.subjectId(), ACTOR,
                ExecutionPrincipal.Kind.USER), owner.tenantId(), owner.workspaceId(), Set.of("ai:invoke"), RUN),
                now.plusSeconds(600), null, null, RUN, RUN + "-accept-key");
        var messages = List.of(new ChatMessage("user", ChatMessage.Role.USER, List.of(new ChatMessage.Text("atomic input")), List.of(), null));
        var capability = new DefinitionRef("capability", RUN, "1");
        var binding = new DefinitionRef("binding", RUN, "1");
        var request = new InvocationRequest<>(capability, binding, CapabilityDescriptor.Kind.GENERATION,
                new GenerationRequest(messages, new GenerationOptions(64, null, null, List.of()), List.of(), new GenerationRequest.TextOutput()),
                new ExecutionOptions(actor.deadline(), 1, 4096, 0, 0), actor);
        var snapshot = new ContextSnapshot(execution + "-input", null, binding, messages, List.of(),
                new ContextBudget(4096, 1024, 128, 0), TextInputs.estimatedTokens(messages), true, TextInputs.TOKENIZER,
                List.of(), TextInputs.contentDigest(messages), now, now.plusSeconds(600));
        boolean chat = !scenario.equals("standalone");
        boolean registered = scenario.equals("registered-chat");
        var conversation = new Conversation(execution + "-chat", owner, "Conversation fixture", 0, null, List.of(),
                Conversation.State.ACTIVE, now, now);
        var turn = new Turn(execution + "-turn", conversation.conversationId(), 1, null, null, messages.getFirst(),
                List.of(execution), null, 0, now, now);
        var link = chat ? new Invocation.ConversationLink(conversation.conversationId(), conversation.version(), turn.turnId()) : null;
        var candidate = new Invocation(request, "1".repeat(64), link, snapshot.snapshotId(), null, Invocation.State.ACCEPTED, 0, null, null, null, now, now);
        var plan = new DispatchPlan(OutboxMessage.WorkClass.GENERATION, "fixture-provider");
        var command = new ExecutionCommands.Accept(candidate, chat ? turn : null, plan);
        String ownerKey = CanonicalJson.key(owner.tenantId(), owner.workspaceId(), owner.subjectId());
        String scope = CanonicalJson.key(ownerKey, capability.id());
        String snapshotKey = CanonicalJson.key(ownerKey, snapshot.snapshotId());
        String conversationKey = CanonicalJson.key(conversation.conversationId());
        String turnKey = CanonicalJson.key(turn.turnId());
        String commandKey = CanonicalJson.key(execution, "chat-command");
        var commits = new java.util.concurrent.atomic.AtomicInteger();
        var subscriber = dispatch.commits().subscribe(ignored -> commits.incrementAndGet());
        String createOperation = execution + "-create";
        String createDigest = "3".repeat(64);
        try {
            if (chat) {
                if (registered) {
                    assertEquals("rollback conversation creation", assertThrows(IllegalStateException.class, () -> transactions.required(() ->
                            states.createConversationOnce(conversation, createOperation, createDigest)
                                    .doOnNext(saved -> assertEquals(StoreOutcome.Code.APPLIED, saved.code()))
                                    .then(Mono.error(new IllegalStateException("rollback conversation creation")))).block(DEADLINE)).getMessage());
                    assertNull(states.linkedCreation(owner, createOperation, createDigest).block(DEADLINE));
                    assertNull(states.findConversation(owner, conversation.conversationId()).block(DEADLINE));
                    assertEquals(0L, countOrganizationRows("arte_ai_conversation_metadata", "id_key", conversationKey));
                    assertEquals(StoreOutcome.Code.APPLIED, states.createConversationOnce(conversation, createOperation, createDigest).block(DEADLINE).code());
                    assertEquals(StoreOutcome.Code.REPLAYED, legacy.linkedCreation(owner, createOperation, createDigest).block(DEADLINE).code());
                    assertEquals(StoreOutcome.Code.IDEMPOTENCY_CONFLICT, states.createConversationOnce(conversation, createOperation,
                            "4".repeat(64)).block(DEADLINE).code());
                } else {
                    assertEquals(StoreOutcome.Code.APPLIED, legacy.createConversationOnce(conversation, createOperation, createDigest).block(DEADLINE).code());
                }
                assertEquals(conversation, states.linkedCreation(owner, createOperation, createDigest).block(DEADLINE).value());
                assertEquals(1L, states.nextTurnSequence(owner, conversation.conversationId()).block(DEADLINE));
                assertNull(states.conversationExecutionState(owner, conversation.conversationId()).block(DEADLINE).activeExecution());
            }
            if (registered) {
                var registration = new ChatCommands.Registered(conversation.conversationId(), AcceptedExecution.Kind.INVOCATION, null,
                        candidate.requestDigest(), execution, turn.turnId(), actor.idempotencyKey(), actor.releaseRef(), actor.deadline());
                db.sql("""
                        INSERT INTO arte_ai_chat_command (command_key, conversation_key, active_key, execution_key, operation_key,
                            expires_ms, registered_ms, state, payload)
                        VALUES (:id, :conversation, :conversation, :execution, :operation, :deadline, :time, 'PENDING', :payload)
                        """).bind("id", commandKey).bind("conversation", conversationKey).bind("execution", invocationKey).bind("operation", actor.idempotencyKey())
                        .bind("deadline", actor.deadline().toEpochMilli()).bind("time", now.toEpochMilli()).bind("payload", codec.encode(registration))
                        .then().block(DEADLINE);
            }
            assertThrows(AccessDeniedException.class, () -> store.accept(command, snapshot,
                    () -> Mono.error(new AccessDeniedException("revoked during admission"))).block(DEADLINE));
            assertEquals("rollback generation admission", assertThrows(IllegalStateException.class, () -> transactions.required(() ->
                    store.accept(command, snapshot, transactions::requireWritable)
                            .doOnNext(saved -> assertEquals(StoreOutcome.Code.APPLIED, saved.code()))
                            .then(reads.findSnapshot(owner, snapshot.snapshotId())
                                    .switchIfEmpty(Mono.error(new AssertionError("Input snapshot missing in acceptance transaction"))))
                            .then(Mono.error(new IllegalStateException("rollback generation admission")))).block(DEADLINE)).getMessage());
            assertEquals(0, commits.get());
            assertNull(store.findAccepted(owner, capability.id(), actor.idempotencyKey()).block(DEADLINE));
            assertNull(reads.findSnapshot(owner, snapshot.snapshotId()).block(DEADLINE));
            assertEquals(0L, countOrganizationRows("arte_ai_invocation", "id_key", invocationKey));
            assertEquals(0L, countOrganizationRows("arte_ai_event", "invocation_key", invocationKey));
            assertEquals(0L, countOrganizationRows("arte_ai_outbox", "invocation_key", invocationKey));
            if (chat) {
                assertNull(legacy.findTurn(owner, conversation.conversationId(), turn.turnId()).block(DEADLINE));
                assertEquals(conversation, legacy.findConversation(owner, conversation.conversationId()).block(DEADLINE));
                assertEquals(0L, countOrganizationRows("arte_ai_conversation_message_fact", "conversation_key", conversationKey));
            }
            if (registered) assertEquals("PENDING", db.sql("SELECT state FROM arte_ai_chat_command WHERE active_key = :id")
                    .bind("id", conversationKey).mapValue(String.class).one().block(DEADLINE));

            var saved = store.accept(command, snapshot, transactions::requireWritable).block(DEADLINE);
            assertEquals(StoreOutcome.Code.APPLIED, saved.code());
            assertEquals(saved.value(), legacy.findAccepted(owner, capability.id(), actor.idempotencyKey()).block(DEADLINE));
            assertEquals(snapshot, reads.findSnapshot(owner, snapshot.snapshotId()).block(DEADLINE));
            assertEquals(1L, countOrganizationRows("arte_ai_event", "invocation_key", invocationKey));
            assertEquals(List.of("DISPATCH", "EVENT"), db.sql("SELECT kind FROM arte_ai_outbox WHERE invocation_key = :id ORDER BY kind")
                    .bind("id", invocationKey).mapValue(String.class).all().collectList().block(DEADLINE));
            if (chat) {
                var updated = legacy.findConversation(owner, conversation.conversationId()).block(DEADLINE);
                assertEquals("atomic input", updated.title());
                assertEquals(1L, updated.version());
                assertEquals(updated, states.findConversation(owner, conversation.conversationId()).block(DEADLINE));
                assertEquals(updated, states.createConversationOnce(conversation, createOperation, createDigest).block(DEADLINE).value());
                assertEquals(List.of(updated), states.listConversations(owner, 1, 10).block(DEADLINE).records());
                assertEquals(turn, states.findTurn(owner, conversation.conversationId(), turn.turnId()).block(DEADLINE));
                assertEquals(List.of(turn), states.listTurns(owner, conversation.conversationId(), 1, 1, 10).block(DEADLINE).value().records());
                assertEquals(StoreOutcome.Code.VERSION_CONFLICT, states.listTurns(owner, conversation.conversationId(), 0, 1, 10).block(DEADLINE).code());
                assertEquals(2L, states.nextTurnSequence(owner, conversation.conversationId()).block(DEADLINE));
                assertEquals(new ConversationExecutionState.ActiveExecution(ConversationExecutionState.Kind.INVOCATION, execution),
                        states.conversationExecutionState(owner, conversation.conversationId()).block(DEADLINE).activeExecution());
                var other = new ExecutionOwner(owner.tenantId(), owner.workspaceId(), RUN + "-other");
                assertNull(states.findTurn(other, conversation.conversationId(), turn.turnId()).block(DEADLINE));
                assertNull(states.conversationExecutionState(other, conversation.conversationId()).block(DEADLINE));
                assertEquals(invocationKey, db.sql("SELECT active_invocation FROM arte_ai_conversation WHERE id_key = :id AND active_kind = 'INVOCATION'")
                        .bind("id", conversationKey).mapValue(String.class).one().block(DEADLINE));
                assertEquals(1L, countOrganizationRows("arte_ai_conversation_message_fact", "conversation_key", conversationKey));
            }
            if (registered) assertEquals(saved.value().acceptedAt().toEpochMilli(), db.sql("""
                    SELECT accepted_ms FROM arte_ai_chat_command WHERE command_key = :id AND state = 'ACCEPTED' AND active_key IS NULL
                    """).bind("id", commandKey).mapValue(Long.class).one().block(DEADLINE));
            assertEquals(StoreOutcome.Code.REPLAYED, store.accept(command, snapshot, transactions::requireWritable).block(DEADLINE).code());
            var conflicting = new Invocation(request, "2".repeat(64), link, snapshot.snapshotId(), null,
                    Invocation.State.ACCEPTED, 0, null, null, null, now, now);
            assertEquals(StoreOutcome.Code.IDEMPOTENCY_CONFLICT, store.accept(new ExecutionCommands.Accept(conflicting, chat ? turn : null, plan),
                    snapshot, transactions::requireWritable).block(DEADLINE).code());
            assertEquals(1, commits.get());
            if (chat) verifyGenerationReplacement(store, codec, command, snapshot, owner, conversationKey, invocationKey);
        } finally {
            subscriber.dispose();
            db.sql("DELETE FROM arte_ai_outbox WHERE invocation_key = :id").bind("id", invocationKey).then()
                    .then(db.sql("DELETE FROM arte_ai_event WHERE invocation_key = :id").bind("id", invocationKey).then())
                    .then(db.sql("DELETE FROM arte_ai_acceptance WHERE scope_key = :id").bind("id", scope).then())
                    .then(db.sql("DELETE FROM arte_ai_invocation WHERE id_key = :id").bind("id", invocationKey).then())
                    .then(db.sql("DELETE FROM arte_ai_context_snapshot WHERE id_key = :id").bind("id", snapshotKey).then())
                    .then(db.sql("DELETE FROM arte_ai_chat_command WHERE command_key = :id").bind("id", commandKey).then())
                    .then(db.sql("DELETE FROM arte_ai_conversation_message_fact WHERE conversation_key = :id").bind("id", conversationKey).then())
                    .then(db.sql("DELETE FROM arte_ai_conversation_metadata WHERE id_key = :id").bind("id", conversationKey).then())
                    .then(db.sql("DELETE FROM arte_ai_turn WHERE id_key = :id").bind("id", turnKey).then())
                    .then(db.sql("DELETE FROM arte_ai_conversation_creation WHERE conversation_key = :id").bind("id", conversationKey).then())
                    .then(db.sql("DELETE FROM arte_ai_conversation WHERE id_key = :id").bind("id", conversationKey).then())
                    .then(db.sql("DELETE FROM arte_ai_lock WHERE lock_key IN (:keys)").bind("keys", List.of(
                            CanonicalJson.key("acceptance", scope, CanonicalJson.key(actor.idempotencyKey())),
                            CanonicalJson.key("invocation-id", execution), CanonicalJson.key("context-payload", snapshotKey),
                            CanonicalJson.key("turn-id", turn.turnId()), CanonicalJson.key("conversation-creation", ownerKey, CanonicalJson.key(createOperation)))).then())
                    .block(FIXTURE_DEADLINE);
        }
    }

    private void verifyGenerationReplacement(R2dbcGenerationAdmissionStore store, JacksonExecutionRecordCodec codec, ExecutionCommands.Accept original,
                                             ContextSnapshot snapshot, ExecutionOwner owner, String conversationKey, String invocationKey) {
        var invocation = original.invocation();
        var request = invocation.request();
        var actor = request.context();
        var turn = original.turn();
        var execution = actor.executionId() + "-replacement";
        var nextActor = new ExecutionContext(execution, RUN, actor.authorization(), actor.deadline(), null, null, RUN, execution);
        var nextRequest = new InvocationRequest<>(request.capability(), request.binding(), request.kind(), request.input(), request.options(), nextActor);
        var nextTurn = Turn.typed(turn.turnId(), turn.conversationId(), turn.sequence(), null, null, turn.userMessage(),
                List.of(AnswerCandidate.invocation(actor.executionId()), AnswerCandidate.invocation(execution)),
                turn.effectiveCandidate(), 1, turn.createdAt(), turn.updatedAt());
        var link = new Invocation.ConversationLink(turn.conversationId(), 1, turn.turnId());
        var next = new Invocation(nextRequest, "3".repeat(64), link, snapshot.snapshotId(), actor.executionId(),
                Invocation.State.ACCEPTED, 0, null, null, null, invocation.acceptedAt(), invocation.updatedAt());
        var replacement = new ExecutionCommands.Accept(next, nextTurn, original.dispatchPlan());
        assertEquals(StoreOutcome.Code.CONVERSATION_BUSY, store.accept(replacement, snapshot, transactions::requireWritable).block(DEADLINE).code());

        // The committed terminal predecessor is arranged in the caller transaction. Roll back the fixture and replacement together.
        var terminal = new Invocation(request, invocation.requestDigest(), invocation.conversation(), snapshot.snapshotId(), null,
                Invocation.State.CANCELLED, 1, null, null, null, invocation.acceptedAt(), invocation.updatedAt());
        assertEquals("rollback replacement", assertThrows(IllegalStateException.class, () -> transactions.required(() ->
                db.sql("UPDATE arte_ai_invocation SET workspace_snapshot = :snapshot WHERE id_key = :id")
                        .bind("id", invocationKey).bind("snapshot", codec.encode(terminal)).then()
                        .then(db.sql("UPDATE arte_ai_conversation SET active_invocation = NULL WHERE id_key = :id").bind("id", conversationKey).then())
                        .then(store.accept(replacement, snapshot, transactions::requireWritable))
                        .doOnNext(saved -> assertEquals(StoreOutcome.Code.APPLIED, saved.code()))
                        .then(db.sql("SELECT workspace_snapshot FROM arte_ai_turn WHERE id_key = :id").bind("id", CanonicalJson.key(turn.turnId()))
                                .mapValue(String.class).one().doOnNext(value -> assertEquals(nextTurn, codec.decode(value, Turn.class))))
                        .then(Mono.error(new IllegalStateException("rollback replacement")))).block(DEADLINE)).getMessage());
        assertNull(store.findAccepted(owner, request.capability().id(), nextActor.idempotencyKey()).block(DEADLINE));
        assertEquals(1L, countOrganizationRows("arte_ai_conversation_message_fact", "conversation_key", conversationKey));
    }

    @ParameterizedTest
    @ValueSource(strings = {"free", "approval", "paid", "run-child"})
    void fixedToolBindingRechecksCurrentReleaseInCallerTransaction(String scenario) {
        boolean approvalRequired = scenario.equals("approval");
        boolean runChild = scenario.equals("run-child");
        var price = scenario.equals("paid") || runChild ? PlatformToolBillingIntegrationTest.PRICE : null;
        var codec = new JacksonExecutionRecordCodec();
        var scheduler = Schedulers.boundedElastic();
        var source = context.getBean(DataSource.class);
        var clock = Clock.systemUTC();
        var now = clock.instant().truncatedTo(ChronoUnit.MICROS);
        var catalog = new com.arte.ainew.persistence.mybatis.MybatisToolCatalogStore(source, codec, scheduler, clock);
        var releases = new com.arte.ainew.persistence.mybatis.MybatisToolReleaseStore(source, codec, scheduler, clock);
        var runtime = new NewAiProperties(true, "appDataSource", RUN, null, null);
        var limits = runtime.limits();
        var policy = new ToolExecutionPolicy(limits.maximumTimeout(), 10, Duration.ZERO, limits.maxInputBytes(),
                limits.maxOutputBytes(), ToolExecutionPolicy.ApprovalMode.NONE);
        var legacy = new com.arte.ainew.persistence.mybatis.MybatisToolBindingStore(source, codec, scheduler, clock, policy, catalog, releases);
        var current = new R2dbcToolBindingCurrentReader(db, transactions, codec, aiOutbox(newAiExecutionProperties()), clock, runtime, scheduler);
        var local = new LocalTextTools(clock);
        var base = local.revision();
        var provider = new ToolProviderDefinition(new DefinitionRef("tool-provider", RUN + "-governance", "1"),
                ToolProviderDefinition.Kind.LOCAL, local.registry().registrations().getFirst().provider().adapter(), null);
        var schemas = local.definitions().schemas().stream().map(schema -> new ToolSchemaDefinition(
                new DefinitionRef("schema", RUN + "-" + schema.definition().id(), "1"), schema.document(), schema.checksum())).toList();
        var toolRef = new DefinitionRef("tool", "fixture." + RUN + "-governance", "1");
        var mode = approvalRequired ? ToolExecutionPolicy.ApprovalMode.REQUESTER_CONFIRMATION : ToolExecutionPolicy.ApprovalMode.NONE;
        var defaults = base.tool().defaultPolicy();
        var toolPolicy = new ToolExecutionPolicy(approvalRequired ? Duration.ofMinutes(2) : defaults.timeout(),
                defaults.maxAttempts(), defaults.retryBackoff(), defaults.maxInputBytes(),
                defaults.maxOutputBytes(), mode);
        var unsigned = new ToolDefinition(toolRef, provider.definition().id(), base.tool().title(), base.tool().description(), base.tool().tags(),
                base.tool().capability(), schemas.get(0).definition(), schemas.get(1).definition(), schemas.get(2).definition(),
                base.tool().defaultConfiguration(), base.tool().capabilities(), base.tool().risk(), toolPolicy, "0".repeat(64), price);
        var tool = new ToolDefinition(toolRef, unsigned.providerId(), unsigned.title(), unsigned.description(), unsigned.tags(), unsigned.capability(),
                unsigned.inputSchema(), unsigned.outputSchema(), unsigned.configurationSchema(), unsigned.defaultConfiguration(),
                unsigned.capabilities(), unsigned.risk(), unsigned.defaultPolicy(), ToolCatalogDigests.tool(unsigned), price);
        var revision = new ToolDefinitionRevision(tool, provider.definition(), base.target());
        var owner = new ExecutionOwner(RUN + "-governance-t", RUN + "-governance-w", RUN + "-governance-u");
        var actor = new TrustedActor(new com.arte.core.pojo.platform.Principal(owner.subjectId(),
                com.arte.core.enums.platform.PrincipalKindEnum.USER, com.arte.core.enums.platform.PrincipalStatusEnum.ACTIVE), now);
        var review = new ToolReleaseCommand.Review(List.of(new ToolReleaseCommand.Example(tool.defaultConfiguration(), tool.defaultConfiguration())),
                "Verification fixture", null, mode, null, null);
        var publication = new ToolRelease.Publication(ToolReleaseDigests.contract(revision, provider, schemas), "1".repeat(64), review, owner.subjectId(), now);
        var published = new ToolRelease(toolRef, ToolRelease.State.PUBLISHED, 1, publication, null, null, now);
        String toolKey = CanonicalJson.key(toolRef.type(), toolRef.id(), toolRef.version());
        String actorKey = CanonicalJson.key("tool-binding-owner", owner.tenantId(), owner.workspaceId(), owner.subjectId());
        try {
            assertTrue(catalog.put(new ToolCatalogStore.Batch(List.of(provider), schemas, List.of(revision))).block(DEADLINE).successful());
            String encoded = CanonicalJson.normalize(codec.encode(published));
            db.sql("""
                    INSERT INTO arte_ai_tool_release (tool_key, compatible_from_key, row_version, state, payload_digest, release_snapshot, updated_micros)
                    VALUES (:id, NULL, 1, 'PUBLISHED', :digest, :snapshot, :at)
                    """).bind("id", toolKey).bind("snapshot", encoded).bind("digest", CanonicalJson.sha256(encoded))
                    .bind("at", now.getEpochSecond() * 1_000_000 + now.getNano() / 1000).then().block(DEADLINE);
            var settings = new ToolBindingSettings(toolRef, ToolBindingSettings.VersionPolicy.PINNED, "Fixture", true,
                    tool.defaultConfiguration(), Map.of(), null, null);
            var create = new ToolBindingCommand(ToolBindingCommand.Action.SAVE, null, 0, RUN + "-binding-create", "Fixture", settings, null, null, false);
            var header = legacy.execute(actor, owner, create).block(DEADLINE).value().result().value();
            var preview = legacy.inspect(owner, header.bindingId()).block(DEADLINE);
            var artifacts = new java.util.concurrent.atomic.AtomicReference<ToolCatalogStore.Batch>();
            assertEquals(preview, current.inspect(owner, header.bindingId(), artifacts::set).block(DEADLINE));
            assertEquals(schemas, artifacts.get().schemas());
            assertEquals(0L, countOrganizationRows("arte_ai_tool_binding_resolution", "tool_key", toolKey));
            if (approvalRequired) verifyToolApprovalDecisions(current, codec, preview.value(), schemas, source, scheduler, legacy, catalog);
            else if (!runChild) verifyToolAdmission(current, codec, preview.value(), schemas, false);
            assertEquals(approvalRequired ? 1L : 0L, countOrganizationRows("arte_ai_tool_binding_resolution", "tool_key", toolKey));
            var expected = legacy.resolve(owner, header.bindingId()).block(DEADLINE);
            var plan = expected.value();
            assertNotNull(plan);
            if (runChild) verifyToolAdmission(current, codec, plan, schemas, true);
            assertEquals(ToolBindingResult.Rejection.VERSION_CONFLICT, current.inspectActive(owner, plan.definition()).block(DEADLINE).rejection());
            var active = legacy.activate(owner, toolRef.id(), header.revision(), 0, RUN + "-binding-activate", () -> {}, scopes -> {})
                    .block(DEADLINE).value();
            assertEquals(plan.definition(), active.binding());
            assertEquals(expected, current.inspectActive(owner, active.binding()).block(DEADLINE));
            assertEquals(expected, current.fixed(owner, plan.definition()).block(DEADLINE));
            var wrong = new ExecutionOwner(owner.tenantId(), owner.workspaceId(), RUN + "-other");
            assertEquals(ToolBindingResult.Rejection.NOT_FOUND, current.fixed(wrong, plan.definition()).block(DEADLINE).rejection());
            assertThrows(IllegalStateException.class, () -> current.fixedInCurrentTransaction(owner, plan.definition()).block(DEADLINE));
            assertThrows(IllegalStateException.class, () -> transactions.readOnly(() ->
                    current.fixedInCurrentTransaction(owner, plan.definition())).block(DEADLINE));

            var disabled = new ToolRelease(toolRef, ToolRelease.State.DISABLED, 2, publication, ToolRelease.State.PUBLISHED, null, now);
            String payload = CanonicalJson.normalize(codec.encode(disabled));
            assertEquals("rollback release change", assertThrows(IllegalStateException.class, () -> transactions.required(() ->
                    db.sql("""
                            UPDATE arte_ai_tool_release SET state = 'DISABLED', row_version = 2, release_snapshot = :snapshot, payload_digest = :digest
                            WHERE tool_key = :id
                            """).bind("id", toolKey).bind("snapshot", payload).bind("digest", CanonicalJson.sha256(payload)).then()
                            .then(current.fixedInCurrentTransaction(owner, plan.definition()))
                            .doOnNext(value -> assertEquals(ToolBindingResult.Rejection.TOOL_UNAVAILABLE, value.rejection()))
                            .then(Mono.error(new IllegalStateException("rollback release change")))).block(DEADLINE)).getMessage());
            assertEquals(expected, current.fixed(owner, plan.definition()).block(DEADLINE));
        } finally {
            db.sql("DELETE FROM arte_ai_tool_active_binding WHERE slot_key = :id")
                    .bind("id", CanonicalJson.key("active-tool-binding", actorKey, toolRef.id())).then()
                    .then(db.sql("DELETE FROM arte_ai_tool_binding_resolution WHERE tool_key = :id").bind("id", toolKey).then())
                    .then(db.sql("DELETE FROM arte_ai_tool_binding_revision WHERE tool_key = :id").bind("id", toolKey).then())
                    .then(db.sql("DELETE FROM arte_ai_tool_binding_command WHERE owner_key = :owner").bind("owner", actorKey).then())
                    .then(db.sql("DELETE FROM arte_ai_tool_binding WHERE owner_key = :owner").bind("owner", actorKey).then())
                    .then(db.sql("DELETE FROM arte_ai_tool_release WHERE tool_key = :id").bind("id", toolKey).then())
                    .then(db.sql("DELETE FROM arte_ai_tool_definition WHERE id_key = :id").bind("id", toolKey).then())
                    .then(db.sql("DELETE FROM arte_ai_tool_provider WHERE id_key = :id").bind("id",
                            CanonicalJson.key(provider.definition().type(), provider.definition().id(), provider.definition().version())).then())
                    .then(db.sql("DELETE FROM arte_ai_tool_schema WHERE id_key IN (:ids)").bind("ids", schemas.stream()
                            .map(schema -> CanonicalJson.key(schema.definition().type(), schema.definition().id(), schema.definition().version())).toList()).then())
                    .block(FIXTURE_DEADLINE);
        }
    }

    private void verifyToolApprovalDecisions(R2dbcToolBindingCurrentReader bindings, JacksonExecutionRecordCodec codec,
                                             ToolBindingResolution binding, List<ToolSchemaDefinition> schemas, DataSource source, Scheduler scheduler,
                                             com.arte.ainew.persistence.mybatis.MybatisToolBindingStore legacyBindings,
                                             com.arte.ainew.persistence.mybatis.MybatisToolCatalogStore catalog) {
        var legacyExecution = new com.arte.ainew.persistence.mybatis.MybatisExecutionPersistence(source, codec, scheduler);
        var legacyAdmission = new com.arte.ainew.persistence.mybatis.MybatisToolAdmissionStore(source, codec, scheduler,
                legacyExecution, legacyBindings, catalog);
        var approvals = new R2dbcToolApprovalReadStore(db, codec);
        var budgets = new R2dbcBudgetSettlementService(db, transactions, codec, new LocalExecutionEventNotifier());
        var policy = new NewAiSchedulingProperties(true, new NewAiSchedulingProperties.Slots(2, 1, 1, 1),
                2, 1, 1, 1, 1, 1, 20, 0, 0, 0, 0, 0, 0, null, null, null, "a".repeat(64));
        var props = new NewAiExecutionProperties(true, false, policy.slots().total(), null, null, null, null, null, null, policy);
        var outbox = new R2dbcExecutionOutboxStore(db, transactions, budgets, props);
        var attempts = new R2dbcExecutionAttemptStore(db, transactions, codec, outbox, budgets, props);
        var completion = new R2dbcExecutionCompletionStore(db, transactions, codec, budgets, attempts, outbox,
                new R2dbcExecutionResultStore(db, transactions, codec, budgets), new StaticListableBeanFactory().getBeanProvider(R2dbcToolOutcomeRegistration.class));
        var wakeup = new LocalDispatchNotifier();
        var preparation = new R2dbcToolDispatchPreparation(db, transactions, codec, outbox, budgets, props);
        var store = new R2dbcToolApprovalDecisionStore(db, transactions, codec, budgets, approvals,
                preparation, bindings, outbox, completion, wakeup);
        var admission = new R2dbcToolAdmissionStore(db, transactions, codec, new R2dbcExecutionReadStore(db, transactions, codec),
                bindings, approvals, budgets, outbox, preparation, wakeup, scheduler, Clock.systemUTC());
        var owner = binding.owner();
        var now = Instant.now().truncatedTo(ChronoUnit.MILLIS);
        var tool = binding.tool().tool();
        String execution = RUN + "-native-tool-approval", id = CanonicalJson.key(execution);
        var deadline = now.plus(binding.effectivePolicy().timeout());
        var actor = new ExecutionContext(execution, RUN, new ExecutionAuthorization(new ExecutionPrincipal(owner.subjectId(), ACTOR,
                ExecutionPrincipal.Kind.USER), owner.tenantId(), owner.workspaceId(), Set.of("ai:invoke"), RUN), deadline, null, null, RUN, execution);
        var values = new StructuredValue.ObjectValue(Map.of("text", new StructuredValue.StringValue("R2DBC tool decision")));
        var input = new ToolAdmissionInput(binding.definition().id(), values, null, null, null);
        var request = new InvocationRequest<>(tool.capability(), binding.definition(), CapabilityDescriptor.Kind.TOOL,
                new ToolInvocation(ToolAdmissionDigests.callId(owner, input.bindingId(), actor.idempotencyKey()), tool.definition(), values),
                new ExecutionOptions(deadline, 1, binding.effectivePolicy().maxOutputBytes(), 0, 0, binding.effectivePolicy().timeout()), actor);
        var snapshot = new ToolExecutionSnapshot(input, request, binding, binding.effectivePolicy(), schemas, now);
        var pending = new ToolApproval.Plan(binding.effectivePolicy().approvalMode(), Set.of(), deadline.minusSeconds(30), Duration.ofSeconds(30));
        var approval = ToolApproval.pending(snapshot, pending);
        var notifications = new AtomicInteger();
        var listener = wakeup.commits().subscribe(ignored -> notifications.incrementAndGet());
        try {
            assertEquals("rollback waiting admission", assertThrows(IllegalStateException.class, () -> transactions.required(() ->
                    admission.awaitApproval(snapshot, pending, ignored -> transactions.requireWritable())
                            .doOnNext(result -> assertEquals(StoreOutcome.Code.APPLIED, result.code()))
                            .then(approvals.inbox(owner, null, 5)).doOnNext(inbox -> assertEquals(List.of(approval), inbox.records()))
                            .then(Mono.error(new IllegalStateException("rollback waiting admission")))).block(DEADLINE)).getMessage());
            assertNull(approvals.find(owner, execution).block(DEADLINE));
            var accepted = admission.awaitApproval(snapshot, pending, ignored -> transactions.requireWritable()).block(DEADLINE);
            assertEquals(StoreOutcome.Code.APPLIED, accepted.code());
            assertEquals(Invocation.State.WAITING_APPROVAL, accepted.value().invocation().state());
            assertEquals(accepted.value(), legacyAdmission.findAccepted(owner, input.bindingId(), actor.idempotencyKey()).block(DEADLINE));
            assertEquals(StoreOutcome.Code.REPLAYED,
                    admission.awaitApproval(snapshot, pending, ignored -> transactions.requireWritable()).block(DEADLINE).code());
            var differentWindow = new ToolApproval.Plan(pending.mode(), pending.approverSubjectIds(), pending.expiresAt().minusSeconds(1), pending.executionMargin());
            assertEquals(StoreOutcome.Code.IDEMPOTENCY_CONFLICT,
                    admission.awaitApproval(snapshot, differentWindow, ignored -> transactions.requireWritable()).block(DEADLINE).code());
            assertThrows(AccessDeniedException.class, () -> admission.awaitApproval(snapshot, pending,
                    ignored -> Mono.error(new AccessDeniedException("approval plan authorization revoked"))).block(DEADLINE));
            assertEquals(List.of("EVENT", "EVENT"), db.sql("SELECT kind FROM arte_ai_outbox WHERE invocation_key = :id ORDER BY sequence_no")
                    .bind("id", id).mapValue(String.class).all().collectList().block(DEADLINE));
            for (var decision : ToolApprovalCommand.Decision.values()) {
                var command = new ToolApprovalCommand(owner, execution, approval.approvalId(), 0, approval.subjectDigest(), decision, execution);
                boolean approved = decision == ToolApprovalCommand.Decision.APPROVE;
                var denied = new ExecutionOwner(owner.tenantId(), owner.workspaceId(), RUN + "-other");
                assertThrows(AccessDeniedException.class, () -> store.decide(command, denied, (current, fixed) -> Mono.empty()).block(DEADLINE));
                assertEquals("rollback tool decision", assertThrows(IllegalStateException.class, () -> transactions.required(() ->
                        db.sql("DELETE FROM arte_ai_dispatch_pool WHERE pool_key = 'default'").then()
                                .then(store.decide(command, owner, (current, fixed) -> transactions.requireWritable()
                                        .then(Mono.fromRunnable(() -> assertEquals(snapshot, fixed)))))
                                .doOnNext(saved -> {
                                    assertEquals(StoreOutcome.Code.APPLIED, saved.code());
                                    assertEquals(approved ? Invocation.State.QUEUED : Invocation.State.FAILED, saved.value().invocation().state());
                                    assertEquals(approved ? ToolApproval.State.APPROVED : ToolApproval.State.REJECTED, saved.value().approval().state());
                                }).flatMap(saved -> store.decide(command, owner, (current, fixed) -> transactions.requireWritable())
                                        .doOnNext(replay -> {
                                            assertEquals(StoreOutcome.Code.REPLAYED, replay.code());
                                            assertEquals(saved.value(), replay.value());
                                        }))
                                .then(db.sql("SELECT kind FROM arte_ai_outbox WHERE invocation_key = :id AND kind = 'DISPATCH'")
                                        .bind("id", id).mapValue(String.class).all().collectList()
                                        .doOnNext(kinds -> assertEquals(approved ? List.of("DISPATCH") : List.of(), kinds)))
                                .then(approvals.inbox(owner, null, 5)).doOnNext(inbox -> assertTrue(inbox.records().isEmpty()))
                                .then(Mono.error(new IllegalStateException("rollback tool decision")))).block(DEADLINE)).getMessage());
                assertEquals(ToolApproval.State.PENDING, approvals.find(owner, execution).block(DEADLINE).state());
            }
            var reject = new ToolApprovalCommand(owner, execution, approval.approvalId(), 0, approval.subjectDigest(),
                    ToolApprovalCommand.Decision.REJECT, execution);
            var result = Mono.zip(store.decide(reject, owner, (current, fixed) -> transactions.requireWritable()),
                    store.decide(reject, owner, (current, fixed) -> transactions.requireWritable())).block(DEADLINE);
            assertEquals(Set.of(StoreOutcome.Code.APPLIED, StoreOutcome.Code.REPLAYED), Set.of(result.getT1().code(), result.getT2().code()));
            assertEquals(result.getT1().value(), result.getT2().value());
            assertEquals(ToolApproval.State.REJECTED, approvals.find(owner, execution).block(DEADLINE).state());
            assertThrows(AccessDeniedException.class, () -> store.decide(reject, owner,
                    (current, fixed) -> Mono.error(new AccessDeniedException("approval operation revoked"))).block(DEADLINE));
            assertEquals(0, notifications.get());
        } finally {
            listener.dispose();
            db.sql("DELETE FROM arte_ai_tool_approval_audience WHERE invocation_key = :id").bind("id", id).then()
                    .then(db.sql("DELETE FROM arte_ai_tool_approval WHERE invocation_key = :id").bind("id", id).then())
                    .then(db.sql("DELETE FROM arte_ai_tool_execution_snapshot WHERE invocation_key = :id").bind("id", id).then())
                    .then(db.sql("DELETE FROM arte_ai_acceptance WHERE invocation_key = :id").bind("id", id).then())
                    .then(db.sql("DELETE FROM arte_ai_outbox WHERE invocation_key = :id").bind("id", id).then())
                    .then(db.sql("DELETE FROM arte_ai_event WHERE invocation_key = :id").bind("id", id).then())
                    .then(db.sql("DELETE FROM arte_ai_operation WHERE invocation_key = :id").bind("id", id).then())
                    .then(db.sql("DELETE FROM arte_ai_invocation WHERE id_key = :id").bind("id", id).then()).block(FIXTURE_DEADLINE);
        }
    }

    private void verifyToolAdmission(R2dbcToolBindingCurrentReader bindings, JacksonExecutionRecordCodec codec,
                                     ToolBindingResolution binding, List<ToolSchemaDefinition> schemas, boolean runChild) {
        var budgets = new R2dbcBudgetSettlementService(db, transactions, codec, new LocalExecutionEventNotifier());
        var policy = new NewAiSchedulingProperties(true, new NewAiSchedulingProperties.Slots(2, 1, 1, 1),
                2, 1, 1, 1, 1, 1, 20, 0, 0, 0, 0, 0, 0, null, null, null, "a".repeat(64));
        var properties = new NewAiExecutionProperties(true, false, policy.slots().total(), null, null, null, null, null, null, policy);
        var dispatch = new LocalDispatchNotifier();
        var subscriptions = new AtomicInteger();
        var observer = dispatch.commits().subscribe(ignored -> subscriptions.incrementAndGet());
        var outbox = new R2dbcExecutionOutboxStore(db, transactions, budgets, properties);
        var preparation = new R2dbcToolDispatchPreparation(db, transactions, codec, outbox, budgets, properties);
        var store = new R2dbcToolAdmissionStore(db, transactions, codec, new R2dbcExecutionReadStore(db, transactions, codec), bindings,
                new R2dbcToolApprovalReadStore(db, codec), budgets, outbox, preparation,
                dispatch, Schedulers.boundedElastic(), Clock.systemUTC());
        var owner = binding.owner();
        var now = Instant.now().truncatedTo(ChronoUnit.MILLIS);
        var tool = binding.tool().tool();
        var values = new StructuredValue.ObjectValue(Map.of("text", new StructuredValue.StringValue("R2DBC tool acceptance")));
        String parent = runChild ? RUN + "-native-tool-parent" : null;
        var step = runChild ? ToolChatStep.planned(parent, new ToolChatStep.Plan(0,
                new ToolChatStep.Tool(new ToolCall(RUN + "-native-tool-call", tool.definition(), values))), now) : null;
        String execution = runChild ? step.childExecutionId() : RUN + "-native-tool-admission";
        String id = CanonicalJson.key(execution);
        var permission = new ExecutionAuthorization(new ExecutionPrincipal(owner.subjectId(), ACTOR, ExecutionPrincipal.Kind.USER),
                owner.tenantId(), owner.workspaceId(), Set.of("ai:invoke"), RUN);
        var deadline = now.plus(binding.effectivePolicy().timeout());
        String budget = tool.price() == null ? null : RUN + "-native-tool-budget";
        var actor = new ExecutionContext(execution, RUN, permission, deadline, parent, budget, RUN, runChild ? step.operationKey() : execution);
        var input = new ToolAdmissionInput(binding.definition().id(), values, null, null, null, budget);
        var request = new InvocationRequest<>(tool.capability(), binding.definition(), CapabilityDescriptor.Kind.TOOL,
                new ToolInvocation(runChild ? ((ToolChatStep.Tool) step.input()).call().callId()
                        : ToolAdmissionDigests.callId(owner, input.bindingId(), actor.idempotencyKey()), tool.definition(), values),
                new ExecutionOptions(deadline, 1, binding.effectivePolicy().maxOutputBytes(), 0, 0, binding.effectivePolicy().timeout()), actor);
        var snapshot = new ToolExecutionSnapshot(input, request, binding, binding.effectivePolicy(), schemas, now);
        Mono<Void> seedRun = runChild ? seedToolRun(codec, snapshot, step, tool.price().perCall(), now) : Mono.empty();
        try {
            assertThrows(AccessDeniedException.class, () -> store.accept(snapshot,
                    ignored -> Mono.error(new AccessDeniedException("current authorization revoked"))).block(DEADLINE));
            assertEquals("rollback tool admission", assertThrows(IllegalStateException.class, () -> transactions.required(() ->
                    seedRun.then(db.sql("DELETE FROM arte_ai_dispatch_pool WHERE pool_key = 'default'").then())
                            .then(store.accept(snapshot, ignored -> transactions.requireWritable())).doOnNext(outcome -> assertEquals(StoreOutcome.Code.APPLIED, outcome.code()))
                            .then(store.accept(snapshot, ignored -> transactions.requireWritable())).doOnNext(outcome -> assertEquals(StoreOutcome.Code.REPLAYED, outcome.code()))
                            .then(store.findAccepted(owner, input.bindingId(), actor.idempotencyKey()).single().doOnNext(receipt -> assertEquals(snapshot, receipt.snapshot())))
                            .then(db.sql("SELECT kind FROM arte_ai_outbox WHERE invocation_key = :id ORDER BY kind")
                                    .bind("id", id).mapValue(String.class).all().collectList().doOnNext(kinds -> assertEquals(List.of("DISPATCH", "EVENT"), kinds)))
                            .then(db.sql("SELECT work_class FROM arte_ai_outbox WHERE invocation_key = :id AND queue_pending = 1 AND queue_reserved = 1")
                                    .bind("id", id).mapValue(String.class).one().single().doOnNext(value -> assertEquals("TOOL_LONG", value)))
                            .then(db.sql("SELECT COUNT(*) FROM arte_ai_reservation WHERE invocation_key = :id").bind("id", id)
                                    .mapValue(Long.class).one().single().doOnNext(count -> assertEquals(0L, count)))
                            .then(Mono.error(new IllegalStateException("rollback tool admission")))).block(DEADLINE)).getMessage());
            assertNull(store.findAccepted(owner, input.bindingId(), actor.idempotencyKey()).block(DEADLINE));
            assertEquals(0L, countOrganizationRows("arte_ai_invocation", "id_key", id));
            assertEquals(0L, countOrganizationRows("arte_ai_outbox", "invocation_key", id));
            assertEquals(0, subscriptions.get());
            if (runChild) {
                String runKey = CanonicalJson.key(parent);
                assertEquals("rollback stopped parent", assertThrows(IllegalStateException.class, () -> transactions.required(() ->
                        seedRun.then(db.sql("""
                                    INSERT INTO arte_ai_tool_chat_run_command (run_key, command_key, request_digest, payload_digest, snapshot)
                                    VALUES (:run, :cancel, :run, :run, '{}')
                                    """).bind("run", runKey).bind("cancel", ToolChatCommands.CANCEL_MARKER).then())
                                .then(store.accept(snapshot, ignored -> transactions.requireWritable()))
                                .doOnNext(result -> assertEquals(StoreOutcome.Code.INVALID_STATE, result.code()))
                                .then(Mono.error(new IllegalStateException("rollback stopped parent")))).block(DEADLINE)).getMessage());
                assertEquals(0L, countOrganizationRows("arte_ai_invocation", "id_key", id));
                assertEquals(0L, countOrganizationRows("arte_ai_tool_chat_run", "run_key", runKey));
            }
        } finally {
            observer.dispose();
        }
    }

    @Test
    void toolApprovalExpiryClosesAudienceAndCommitsOnlyAProvenUnsentTerminal() {
        var codec = new JacksonExecutionRecordCodec();
        var budgets = new R2dbcBudgetSettlementService(db, transactions, codec, new LocalExecutionEventNotifier());
        var props = newAiExecutionProperties();
        var outbox = new R2dbcExecutionOutboxStore(db, transactions, budgets, props);
        var attempts = new R2dbcExecutionAttemptStore(db, transactions, codec, outbox, budgets, props);
        var completions = new R2dbcExecutionCompletionStore(db, transactions, codec, budgets, attempts, outbox,
                new R2dbcExecutionResultStore(db, transactions, codec, budgets), new StaticListableBeanFactory().getBeanProvider(R2dbcToolOutcomeRegistration.class));
        var preparation = new R2dbcToolDispatchPreparation(db, transactions, codec, outbox, budgets, props);
        var approvals = new R2dbcToolApprovalReadStore(db, codec);
        var expiry = new R2dbcToolApprovalExpiryStore(db, transactions, approvals, budgets, preparation, completions);
        var records = new R2dbcExecutionReadStore(db, transactions, codec);
        String execution = RUN + "-expiry-approval";
        String id = CanonicalJson.key(execution);
        var owner = new ExecutionOwner(RUN + "-expiry-approval-t", RUN + "-expiry-approval-w", RUN + "-expiry-approval-u");
        String ownerKey = CanonicalJson.key(owner.tenantId(), owner.workspaceId(), owner.subjectId());
        var received = Instant.now().truncatedTo(ChronoUnit.MILLIS).minusSeconds(60);
        var local = new LocalTextTools(Clock.systemUTC());
        var original = local.revision().tool().defaultPolicy();
        var policy = new ToolExecutionPolicy(Duration.ofMinutes(10), original.maxAttempts(), original.retryBackoff(), original.maxInputBytes(),
                original.maxOutputBytes(), ToolExecutionPolicy.ApprovalMode.REQUESTER_CONFIRMATION);
        var revision = PlatformToolBillingIntegrationTest.Contract.fixtureRevision(local, null, policy);
        var tool = revision.tool();
        var values = new StructuredValue.ObjectValue(Map.of("text", new StructuredValue.StringValue("approval expiry")));
        var actor = new ExecutionContext(execution, RUN, new ExecutionAuthorization(new ExecutionPrincipal(owner.subjectId(), ACTOR,
                ExecutionPrincipal.Kind.USER), owner.tenantId(), owner.workspaceId(), Set.of("ai:invoke"), RUN),
                received.plus(policy.timeout()), null, null, RUN, execution);
        var configuration = tool.defaultConfiguration();
        var binding = new ToolBindingResolution(new DefinitionRef("binding", execution, "p1-" + "a".repeat(64)),
                new DefinitionRef("binding", execution, "r1"), owner, revision, "b".repeat(64), configuration,
                ToolCatalogDigests.configuration(configuration), policy, Set.of(), Map.of());
        var input = new ToolAdmissionInput(execution, values, null, null, null, null);
        var request = new InvocationRequest<>(tool.capability(), binding.definition(), CapabilityDescriptor.Kind.TOOL,
                new ToolInvocation(ToolAdmissionDigests.callId(owner, input.bindingId(), actor.idempotencyKey()), tool.definition(), values),
                new ExecutionOptions(actor.deadline(), 1, 1024, 0, 0, policy.timeout()), actor);
        var snapshot = new ToolExecutionSnapshot(input, request, binding, policy, local.definitions().schemas(), received);
        var plan = new ToolApproval.Plan(policy.approvalMode(), Set.of(), received.plusSeconds(30), Duration.ofSeconds(30));
        var approval = ToolApproval.pending(snapshot, plan);
        var invocation = new Invocation(request, snapshot.requestDigest(), null, null, null, Invocation.State.WAITING_APPROVAL, 0,
                null, null, null, received, received);
        String fixedPayload = codec.encode(snapshot);
        String approvalPayload = CanonicalJson.normalize(codec.encode(approval));
        var rollback = assertThrows(IllegalStateException.class, () -> transactions.required(() -> db.sql("""
                                INSERT INTO arte_ai_invocation (id_key, owner_key, workspace_snapshot, next_attempt, next_fence,
                                    next_sequence, retained_after, written_bytes) VALUES (:id, :owner, :payload, 0, 0, 0, 0, 0)
                                """).bind("id", id).bind("owner", ownerKey).bind("payload", codec.encode(invocation)).then()
                        .then(db.sql("""
                                INSERT INTO arte_ai_tool_execution_snapshot (invocation_key, owner_key, binding_key, idempotency_key,
                                    submission_digest, request_digest, payload_digest, snapshot)
                                VALUES (:id, :owner, :binding, :operation, :submission, :request, :digest, :snapshot)
                                """).bind("id", id).bind("owner", ownerKey).bind("binding", CanonicalJson.key(input.bindingId()))
                                .bind("operation", CanonicalJson.key(actor.idempotencyKey())).bind("submission", snapshot.submissionDigest())
                                .bind("request", snapshot.requestDigest()).bind("digest", CanonicalJson.sha256(fixedPayload)).bind("snapshot", fixedPayload).then())
                        .then(db.sql("""
                                INSERT INTO arte_ai_tool_approval (invocation_key, owner_key, approval_key, state, version_no, expires_at, payload_digest, snapshot)
                                VALUES (:id, :owner, :approval, 'PENDING', 0, :expiry, :digest, :snapshot)
                                """).bind("id", id).bind("owner", ownerKey).bind("approval", CanonicalJson.key(approval.approvalId()))
                                .bind("expiry", plan.expiresAt().toEpochMilli()).bind("digest", CanonicalJson.sha256(approvalPayload))
                                .bind("snapshot", approvalPayload).then())
                        .then(db.sql("INSERT INTO arte_ai_tool_approval_audience (actor_key, invocation_key, pending) VALUES (:actor, :id, 1)")
                                .bind("actor", ownerKey).bind("id", id).then())
                        .then(records.snapshot(owner, execution).single().doOnNext(value -> assertEquals(snapshot, value)))
                        .then(records.snapshot(new ExecutionOwner(owner.tenantId(), owner.workspaceId(), RUN + "-other"), execution)
                                .hasElement().doOnNext(found -> assertFalse(found)))
                        .then(expiry.expire(10)).doOnNext(count -> assertEquals(1, count))
                        .then(approvals.find(owner, execution).single().doOnNext(current -> assertEquals(ToolApproval.State.EXPIRED, current.state())))
                        .then(records.find(owner, execution).single().doOnNext(current -> {
                            assertEquals(Invocation.State.TIMED_OUT, current.state());
                            assertEquals("TOOL_APPROVAL_EXPIRED", current.error().code());
                            assertNull(current.activeAttemptId());
                        }))
                        .then(db.sql("SELECT pending FROM arte_ai_tool_approval_audience WHERE invocation_key = :id")
                                .bind("id", id).mapValue(Integer.class).one().single().doOnNext(pending -> assertEquals(0, pending)))
                        .then(db.sql("SELECT kind FROM arte_ai_outbox WHERE invocation_key = :id")
                                .bind("id", id).mapValue(String.class).all().collectList().doOnNext(kinds -> assertEquals(List.of("EVENT"), kinds)))
                        .then(expiry.expire(10)).doOnNext(count -> assertEquals(0, count))
                        .then(db.sql("UPDATE arte_ai_tool_execution_snapshot SET binding_key = :binding WHERE invocation_key = :id")
                                .bind("binding", "f".repeat(64)).bind("id", id).then())
                        .then(records.snapshot(owner, execution).then(Mono.<Void>error(new AssertionError("Corrupt tool snapshot remained readable")))
                                .onErrorResume(IllegalStateException.class, error -> {
                                    assertEquals("Tool snapshot metadata mismatch", error.getMessage());
                                    return Mono.empty();
                                }))
                        .then(Mono.error(new IllegalStateException("rollback approval expiry fixture")))).block(FIXTURE_DEADLINE));
        assertEquals("rollback approval expiry fixture", rollback.getMessage());
        assertNull(approvals.find(owner, execution).block(DEADLINE));
        assertEquals(0L, countOrganizationRows("arte_ai_outbox", "invocation_key", id));
    }

    @Test
    void toolApprovalReadsScopeAudienceAndPendingCursor() {
        var codec = new JacksonExecutionRecordCodec();
        var store = new R2dbcToolApprovalReadStore(db, codec);
        var owner = new ExecutionOwner(RUN + "-approval-tenant", RUN + "-approval-workspace", RUN + "-requester");
        var approver = new ExecutionOwner(owner.tenantId(), owner.workspaceId(), RUN + "-approver");
        var outsider = new ExecutionOwner(owner.tenantId(), RUN + "-outside", approver.subjectId());
        String ownerKey = CanonicalJson.key(owner.tenantId(), owner.workspaceId(), owner.subjectId());
        String actorKey = CanonicalJson.key(approver.tenantId(), approver.workspaceId(), approver.subjectId());
        var now = Instant.now().truncatedTo(ChronoUnit.MILLIS);
        var plan = new ToolApproval.Plan(ToolExecutionPolicy.ApprovalMode.INDEPENDENT_APPROVAL, Set.of(approver.subjectId()),
                now.plusSeconds(120), Duration.ofSeconds(30));
        var records = List.of("a", "b", "c").stream().map(suffix -> {
            String execution = RUN + "-approval-" + suffix;
            var pending = new ToolApproval(execution + "-approval", execution, owner, plan, "1".repeat(64), ToolApproval.State.PENDING, 0, null, now, null);
            return suffix.equals("c") ? pending.decided(ToolApproval.State.REJECTED, approver.subjectId(), now.plusMillis(1)) : pending;
        }).sorted(java.util.Comparator.comparing(approval -> CanonicalJson.key(approval.invocationId()))).toList();
        var pending = records.stream().filter(approval -> approval.state() == ToolApproval.State.PENDING).toList();
        var closed = records.stream().filter(approval -> approval.state() != ToolApproval.State.PENDING).findFirst().orElseThrow();
        var rollback = assertThrows(IllegalStateException.class, () -> transactions.required(() -> Flux.fromIterable(records).concatMap(approval -> {
                    String key = CanonicalJson.key(approval.invocationId());
                    var context = new ExecutionContext(approval.invocationId(), RUN, new ExecutionAuthorization(new ExecutionPrincipal(owner.subjectId(), ACTOR,
                            ExecutionPrincipal.Kind.USER), owner.tenantId(), owner.workspaceId(), Set.of("ai:invoke"), RUN),
                            now.plusSeconds(600), null, null, RUN, approval.invocationId());
                    var request = new InvocationRequest<>(new DefinitionRef("capability", RUN, "1"), new DefinitionRef("binding", RUN, "1"),
                            CapabilityDescriptor.Kind.TOOL, new ToolInvocation(RUN, new DefinitionRef("tool", RUN, "1"), new StructuredValue.ObjectValue(Map.of())),
                            new ExecutionOptions(context.deadline(), 1, 4096, 0, 0), context);
                    boolean waiting = approval.state() == ToolApproval.State.PENDING;
                    var error = waiting ? null : new ExecutionError("TOOL_APPROVAL_REJECTED", ExecutionError.Phase.INVOCATION, false,
                            ExecutionError.SideEffect.NONE, ExecutionError.Certainty.KNOWN, RUN);
                    var invocation = new Invocation(request, "1".repeat(64), null, null, null,
                            waiting ? Invocation.State.WAITING_APPROVAL : Invocation.State.FAILED, 0, null, null, error, now, now);
                    String snapshot = CanonicalJson.normalize(codec.encode(approval));
                    return db.sql("""
                                    INSERT INTO arte_ai_invocation (id_key, owner_key, workspace_snapshot, next_attempt, next_fence,
                                        next_sequence, retained_after, written_bytes) VALUES (:id, :owner, :payload, 0, 0, 0, 0, 0)
                                    """).bind("id", key).bind("owner", ownerKey).bind("payload", codec.encode(invocation)).then()
                            .then(db.sql("""
                                    INSERT INTO arte_ai_tool_approval (invocation_key, owner_key, approval_key, state, version_no, expires_at, payload_digest, snapshot)
                                    VALUES (:id, :owner, :approval, :state, :version, :expiry, :digest, :snapshot)
                                    """).bind("id", key).bind("owner", ownerKey).bind("approval", CanonicalJson.key(approval.approvalId()))
                                    .bind("state", approval.state().name()).bind("version", approval.version()).bind("expiry", plan.expiresAt().toEpochMilli())
                                    .bind("digest", CanonicalJson.sha256(snapshot)).bind("snapshot", snapshot).then())
                            .then(db.sql("INSERT INTO arte_ai_tool_approval_audience (actor_key, invocation_key, pending) VALUES (:actor, :id, 1)")
                                    .bind("actor", actorKey).bind("id", key).then());
                }).then(store.find(owner, closed.invocationId()).single().doOnNext(value -> assertEquals(closed, value)))
                .then(store.find(approver, closed.invocationId()).hasElement().doOnNext(found -> assertFalse(found)))
                .then(store.visible(approver, closed.approvalId(), null).single().doOnNext(value -> assertEquals(closed, value)))
                .then(store.visible(outsider, null, closed.invocationId()).hasElement().doOnNext(found -> assertFalse(found)))
                .then(store.inbox(approver, null, 1)).flatMap(first -> {
                    assertEquals(List.of(pending.getFirst()), first.records());
                    assertFalse(first.exhausted());
                    return store.inbox(approver, first.nextCursor(), 1).doOnNext(last -> {
                        assertEquals(List.of(pending.getLast()), last.records());
                        assertTrue(last.exhausted());
                        assertNull(last.nextCursor());
                    });
                }).then(db.sql("UPDATE arte_ai_tool_approval SET payload_digest = :digest WHERE invocation_key = :id")
                        .bind("id", CanonicalJson.key(closed.invocationId())).bind("digest", "f".repeat(64)).then())
                .then(store.visible(approver, null, closed.invocationId()).then(Mono.<Void>error(new AssertionError("Corrupt approval remained visible")))
                        .onErrorResume(IllegalStateException.class, error -> {
                            assertEquals("Approval snapshot bytes are corrupt", error.getMessage());
                            return Mono.empty();
                        }))
                .then(Mono.error(new IllegalStateException("rollback approval query fixture")))).block(FIXTURE_DEADLINE));
        assertEquals("rollback approval query fixture", rollback.getMessage());
    }

    @Test
    void assistantTrialFreezesDraftSnapshotAndIdempotencyInTheSameTransaction() {
        var provider = new RbacIdentityProvider(null, null, null, new PlatformIdentityProperties(true, 0L, List.of()),
                List::of, Clock.systemUTC());
        var identities = new R2dbcRbacIdentityService(db, transactions, provider);
        var current = transactions.required(() -> identities.requireCurrentActor(authentication(actorCreatedAt, "user:list"))).block(DEADLINE);
        var principal = ExecutionPrincipal.from(current.actor().principal(), ACTOR);
        var scope = new Scope(RUN + "-trial-tenant", RUN + "-trial-space");
        var owner = new ExecutionOwner(scope.tenantId(), scope.workspaceId(), principal.subjectId());
        var json = new PlatformJson();
        var codec = new JacksonExecutionRecordCodec();
        var reads = new R2dbcExecutionReadStore(db, transactions, codec);
        var store = new R2dbcAssistantTrialStore(db, transactions, identities, json, Clock.systemUTC(),
                new R2dbcContextSnapshotStore(db, transactions, codec), reads, reads);
        var executionAccess = new PlatformAssistantExecutionAccess(null, null, null, null, null, null, null, null, Clock.systemUTC(),
                new StaticListableBeanFactory(Map.of("trials", store)).getBeanProvider(R2dbcAssistantTrialStore.class));
        var now = Instant.now().truncatedTo(ChronoUnit.MILLIS);
        var context = new ExecutionContext(RUN + "-trial-execution", RUN, new ExecutionAuthorization(principal, scope.tenantId(), scope.workspaceId(),
                Set.of("ai:invoke"), RUN), now.plusSeconds(120), null, null, RUN, RUN + "-trial-command");
        String assistant = java.util.UUID.randomUUID().toString();
        var profile = new DefinitionRef("chat-profile", UUID.randomUUID().toString(), "1");
        String trial = java.util.UUID.randomUUID().toString();
        var content = new Content("Trial fixture", "Exercises frozen inputs", "Apply the instruction", "Provide text", List.of("Example"));
        var source = new AssistantSource(assistant, null, trial, 1, DefaultAssistantManager.contentDigest(content), content.displayName(), context.deadline());
        var messages = List.of(new ChatMessage("system", ChatMessage.Role.SYSTEM,
                        List.of(new ChatMessage.Text(content.systemInstruction() + "\n\n预期输出\n" + content.expectedOutput())), List.of(), null),
                new ChatMessage("user", ChatMessage.Role.USER, List.of(new ChatMessage.Text("Trial question")), List.of(), null));
        var snapshot = new ContextSnapshot(RUN + "-trial-context", null, new DefinitionRef("binding", RUN, "1"), messages, List.of(),
                new ContextBudget(4096, 1024, 128, 0), TextInputs.estimatedTokens(messages), true, TextInputs.TOKENIZER,
                List.of(), TextInputs.contentDigest(messages), now, now.plusSeconds(120), source);
        String key = CanonicalJson.key("assistant-trial-v1", owner.tenantId(), owner.workspaceId(), owner.subjectId(), context.idempotencyKey());
        String digest = "1".repeat(64);
        var ref = new ResourceRef(scope.tenantId(), com.arte.core.constant.platform.PlatformResourceTypes.ASSISTANT, assistant);
        String resourceKey = PlatformJson.resourceKey(ref);
        var acl = new ResourceAccess(ref, new ResourceOwnership(ResourceOwnershipTypeEnum.WORKSPACE, scope.tenantId(), scope.workspaceId()),
                ResourceVisibilityEnum.EXPLICIT, 0);
        var permits = List.of(com.arte.core.constant.platform.PlatformActions.ASSISTANT_EDIT,
                com.arte.core.constant.platform.PlatformActions.ASSISTANT_USE, com.arte.core.constant.platform.PlatformActions.ASSISTANT_READ);
        String useGrantId = UUID.randomUUID().toString();
        String ownOtherTrial = UUID.randomUUID().toString();
        String otherActorTrial = UUID.randomUUID().toString();
        var ownTrials = java.util.stream.Stream.of(trial, ownOtherTrial).sorted().toList();
        var extraTrials = Flux.fromIterable(List.of(ownOtherTrial, otherActorTrial)).concatMap(trialId -> db.sql("""
                        INSERT INTO arte_ai_assistant_trial (trial_id, assistant_id, draft_revision, actor_id, idempotency_digest,
                            request_digest, content_digest, context_snapshot_id, invocation_id, created_at)
                        VALUES (:id, :assistant, 1, :subject, :key, :digest, :content, :id, :id, UTC_TIMESTAMP(6))
                        """).bind("id", trialId).bind("assistant", assistant)
                .bind("subject", trialId.equals(ownOtherTrial) ? owner.subjectId() : RUN + "-different-actor")
                .bind("key", CanonicalJson.key(trialId)).bind("digest", digest).bind("content", source.contentDigest()).then()).then();
        Mono<?> prepare = ReflectionTestUtils.invokeMethod(store, "prepare", context, assistant, 1L, key, digest);
        var rollback = assertThrows(IllegalStateException.class, () -> transactions.required(() ->
                seedRenameWorkspace(scope, principal.subjectId(), json)
                        .then(scopeSql(scope, """
                                INSERT INTO arte_ai_assistant_resource (assistant_id, tenant_id, workspace_id, chat_profile_id, state,
                                    version, created_by, created_at, updated_by, updated_at)
                                VALUES (:id, :tenant, :workspace, :profile, 0, 0, :subject, UTC_TIMESTAMP(6), :subject, UTC_TIMESTAMP(6))
                                """).bind("id", assistant).bind("profile", profile.id()).bind("subject", owner.subjectId()).then())
                        .then(db.sql("""
                                INSERT INTO arte_ai_assistant_draft (assistant_id, draft_revision, display_name, description, system_instruction,
                                    expected_output, example_prompts, updated_by, updated_at)
                                VALUES (:id, 1, :name, :description, :instruction, :output, :prompts, :subject, UTC_TIMESTAMP(6))
                                """).bind("id", assistant).bind("name", content.displayName()).bind("description", content.description())
                                .bind("instruction", content.systemInstruction()).bind("output", content.expectedOutput())
                                .bind("prompts", json.write(content.examplePrompts())).bind("subject", owner.subjectId()).then())
                        .then(scopeSql(scope, """
                                INSERT INTO arte_platform_resource_access (resource_key, tenant_id, workspace_id, resource_type, resource_id, payload, acl_version)
                                VALUES (:key, :tenant, :workspace, 'assistant', :id, :payload, 0)
                                """).bind("key", resourceKey).bind("id", assistant).bind("payload", json.write(acl)).then())
                        .thenMany(Flux.fromIterable(permits).concatMap(action -> {
                            String id = action.equals(com.arte.core.constant.platform.PlatformActions.ASSISTANT_USE) ? useGrantId : UUID.randomUUID().toString();
                            var grant = new ResourceGrant(id, ref,
                                    new GrantTarget.Subject(owner.subjectId(), new CommandScope(scope.tenantId(), scope.workspaceId()), 0),
                                    action, GrantStateEnum.ACTIVE, null, GrantSourceEnum.CREATION, RUN, owner.subjectId(), now, 0);
                            return db.sql("""
                                    INSERT INTO arte_platform_resource_grant (id, resource_key, source_identity_digest, payload, version)
                                    VALUES (:id, :key, :source, :payload, 0)
                                    """).bind("id", grant.id()).bind("key", resourceKey).bind("source", PlatformJson.resourceGrantSourceKey(grant))
                                    .bind("payload", json.write(grant)).then();
                        })).then(prepare).switchIfEmpty(Mono.error(new AssertionError("Draft was not prepared")))
                        .flatMap(prepared -> {
                            Draft draft = ReflectionTestUtils.invokeMethod(prepared, "draft");
                            assertEquals(content, draft.content());
                            Mono<?> freeze = ReflectionTestUtils.invokeMethod(store, "freeze", context, draft, snapshot, key, digest);
                            return freeze.switchIfEmpty(Mono.error(new AssertionError("Trial was not frozen")))
                                    .flatMap(frozen -> prepare.doOnNext(retry -> assertEquals(frozen, ReflectionTestUtils.invokeMethod(retry, "existing"))))
                                    .then(reads.findSnapshot(owner, snapshot.snapshotId()).doOnNext(saved -> assertEquals(snapshot, saved)));
                        }).switchIfEmpty(Mono.error(new AssertionError("Frozen trial snapshot was not stored")))
                        .then(extraTrials).then(store.trialHistory(context, assistant, null, 1)).flatMap(first -> {
                            assertEquals(ownTrials.getFirst(), first.items().getFirst().trialId());
                            assertEquals(ownTrials.getFirst(), first.nextCursor());
                            return store.trialHistory(context, assistant, first.nextCursor(), 1).doOnNext(second -> {
                                assertEquals(List.of(ownTrials.getLast()), second.items().stream().map(item -> item.trialId()).toList());
                                assertNull(second.nextCursor());
                            });
                        }).switchIfEmpty(Mono.error(new AssertionError("Trial history page was not returned")))
                        .then(db.sql("""
                                INSERT INTO arte_ai_assistant_release (assistant_id, release_version, source_draft_revision, trial_id,
                                    schema_version, content_digest, published_by, published_at, display_name, description, system_instruction,
                                    expected_output, example_prompts)
                                VALUES (:id, 1, 1, :trial, 1, :digest, :subject, UTC_TIMESTAMP(6), :name, :description, :instruction, :output, :prompts)
                                """).bind("id", assistant).bind("trial", trial).bind("digest", source.contentDigest()).bind("subject", owner.subjectId())
                                .bind("name", content.displayName()).bind("description", content.description()).bind("instruction", content.systemInstruction())
                                .bind("output", content.expectedOutput()).bind("prompts", json.write(content.examplePrompts())).then())
                        .then(db.sql("UPDATE arte_ai_assistant_resource SET state = 1, current_release_version = 1 WHERE assistant_id = :id")
                                .bind("id", assistant).then())
                        .then(store.conversationAssistant(context, profile)).flatMap(published -> {
                            assertEquals(profile, published.summary().chatProfile());
                            assertEquals(content.displayName(), published.summary().displayName());
                            assertTrue(published.available());
                            assertFalse(published.disabled());
                            return executionAccess.resolve(context, profile).doOnNext(prompt -> {
                                        assertEquals(profile, prompt.source().profile());
                                        assertEquals(source.contentDigest(), prompt.source().contentDigest());
                                        assertTrue(prompt.instruction().contains(content.systemInstruction()));
                                        assertTrue(prompt.instruction().contains(content.expectedOutput()));
                                    }).switchIfEmpty(Mono.error(new AssertionError("The fixed assistant prompt was not resolved")))
                                    .then(db.sql("DELETE FROM arte_platform_resource_grant WHERE id = :id").bind("id", useGrantId).then())
                                    .then(store.conversationAssistant(context, profile)).doOnNext(revoked -> {
                                        assertFalse(revoked.available());
                                        assertFalse(revoked.disabled());
                                        assertEquals(published.summary(), revoked.summary());
                                    }).switchIfEmpty(Mono.error(new AssertionError("The published summary must survive removal of assistant use")))
                                    .then(db.sql("UPDATE arte_ai_assistant_resource SET state = 2 WHERE assistant_id = :id").bind("id", assistant).then())
                                    .then(store.conversationAssistant(context, profile)).doOnNext(disabled -> {
                                        assertFalse(disabled.available());
                                        assertTrue(disabled.disabled());
                                        assertEquals(published.summary(), disabled.summary());
                                    }).then(executionAccess.resolve(context, profile).map(prompt -> false)
                                            .onErrorResume(AdmissionException.class, denied -> {
                                                assertEquals(ResultCodeEnum.AI_CONFIGURATION_NOT_AVAILABLE, denied.getResultCode());
                                                return Mono.just(true);
                                            })).doOnNext(denied -> assertTrue(denied, "A disabled assistant cannot resolve its execution prompt"));
                        }).switchIfEmpty(Mono.error(new AssertionError("The historical assistant summary was not returned")))
                        .then(Mono.error(new IllegalStateException("rollback trial fixture")))).block(FIXTURE_DEADLINE));
        assertEquals("rollback trial fixture", rollback.getMessage());
        assertNull(reads.findSnapshot(owner, snapshot.snapshotId()).block(DEADLINE));
        assertEquals(0L, countOrganizationRows("arte_ai_assistant_trial", "trial_id", trial));
    }

    @Test
    void toolCancellationRechecksWorkspaceAndCurrentPermissionInCallerTransaction() {
        var provider = new RbacIdentityProvider(null, null, null, new PlatformIdentityProperties(true, 0L, List.of()),
                List::of, Clock.systemUTC());
        var identities = new R2dbcRbacIdentityService(db, transactions, provider);
        var json = new PlatformJson();
        var clock = Clock.systemUTC();
        var workspaces = new R2dbcWorkspaceAccessStore(db, transactions, json, clock);
        var access = new PlatformToolInvocationAccess(null, null, null, null, Schedulers.immediate(), clock);
        ReflectionTestUtils.invokeMethod(access, "reactive", transactions, identities, workspaces, new R2dbcCurrentOperations(db));
        var scope = new Scope(RUN + "-tool-stop-tenant", RUN + "-tool-stop-space");
        var current = transactions.required(() -> identities.requireCurrentActor(authentication(actorCreatedAt, "user:list"))).block(DEADLINE);
        var principal = ExecutionPrincipal.from(current.actor().principal(), ACTOR);
        var owner = new ExecutionOwner(scope.tenantId(), scope.workspaceId(), principal.subjectId());
        var actor = new ExecutionContext(RUN + "-tool-stop", RUN,
                new ExecutionAuthorization(principal, scope.tenantId(), scope.workspaceId(), Set.of("ai:read"), RUN),
                clock.instant().plusSeconds(120), null, null, RUN, RUN + "-tool-stop-key");
        var admissionContext = new ExecutionContext(RUN + "-tool-admit", RUN,
                new ExecutionAuthorization(principal, scope.tenantId(), scope.workspaceId(), Set.of("ai:invoke"), RUN),
                actor.deadline(), null, null, RUN, RUN + "-tool-admit-key");
        var admission = new R2dbcToolUseAuthorization(db, transactions, identities, json, clock);
        var management = new PlatformToolManagementAccess(null, null, null, null, null, null, json, Schedulers.immediate(), clock);
        ReflectionTestUtils.invokeMethod(management, "reactive", admission);
        var reviewSession = management.capture(authentication(actorCreatedAt, "aiTool:reconcile"));
        Mono<Set<String>> verifyToolUse = ReflectionTestUtils.invokeMethod(admission, "require", admissionContext, LocalTextTools.TOOL, Set.of("ai:invoke"));
        Mono<Void> verifyConfirmation = ReflectionTestUtils.invokeMethod(admission, "requireApproval", actor, true, true, Set.of("ai:invoke"));
        Mono<Void> verifyReviewer = ReflectionTestUtils.invokeMethod(admission, "requireApproval", actor, false, true, Set.of());
        var revoke = db.sql("DELETE FROM arte_rbac_relation WHERE source = :actor AND binding_type = 'user_to_operation' AND target = 'aiTool:invoke'")
                .bind("actor", ACTOR).then();
        var rollback = assertThrows(IllegalStateException.class, () -> transactions.required(() ->
                seedRenameWorkspace(scope, principal.subjectId(), json)
                        .then(scopeSql(scope, """
                                INSERT INTO arte_ai_workspace_configuration (tenant_id, workspace_id, payload, version)
                                VALUES (:tenant, :workspace, :payload, 0)
                                """).bind("payload", json.write(new AiControlData.WorkspaceConfiguration(scope, true, List.of(), 1, 0))).then())
                        .then(db.sql("DELETE FROM arte_rbac_relation WHERE source = :actor").bind("actor", ACTOR).then())
                        .then(grant(ACTOR, "user_to_operation", "aiTool:invoke"))
                        .then(verifyToolUse.single().doOnNext(scopes -> assertEquals(Set.of("ai:invoke", "ai:read"), scopes)))
                        .then(verifyConfirmation)
                        .then(verifyReviewer.then(Mono.<Void>error(new AssertionError("Independent approval admitted without explicit operation")))
                                .onErrorResume(AccessDeniedException.class, denied -> Mono.empty()))
                        .then(grant(ACTOR, "user_to_operation", "aiTool:approve")).then(verifyReviewer)
                        .then(grant(ACTOR, "user_to_operation", "aiTool:reconcile"))
                        .then(reviewSession.authorize(scope, ToolManagementAccess.Operation.RECONCILE)).flatMap(permit -> {
                            assertEquals(owner, permit.owner());
                            return permit.requireInReactiveTransaction(Set.of("ai:read"))
                                    .then(db.sql("""
                                            DELETE FROM arte_rbac_relation WHERE source = :actor AND binding_type = 'user_to_operation'
                                              AND target = 'aiTool:reconcile'
                                            """).bind("actor", ACTOR).then())
                                    .then(permit.requireInReactiveTransaction(Set.of("ai:read"))
                                            .then(Mono.<Void>error(new AssertionError("Revoked reconciliation permission passed")))
                                            .onErrorResume(AccessDeniedException.class, denied -> Mono.empty()));
                        })
                        .then(access.authorizeOwner(owner, actor, ToolInvocationAccess.Operation.CANCEL))
                        .switchIfEmpty(Mono.error(new AssertionError("Tool cancellation permit was not issued")))
                        .doOnNext(permit -> assertTrue(permit.supportsReactiveTransaction()))
                        .flatMap(permit -> permit.requireInReactiveTransaction().then(revoke)
                                .then(permit.requireInReactiveTransaction().then(Mono.<Void>error(new AssertionError("Revoked tool permission passed")))
                                        .onErrorResume(AccessDeniedException.class, denied -> Mono.empty())))
                        .then(verifyToolUse.then(Mono.<Void>error(new AssertionError("Revoked tool admission permission passed")))
                                .onErrorResume(AccessDeniedException.class, denied -> Mono.empty()))
                        .then(verifyConfirmation.then(Mono.<Void>error(new AssertionError("Revoked confirmation permission passed")))
                                .onErrorResume(AccessDeniedException.class, denied -> Mono.empty()))
                        .then(Mono.error(new IllegalStateException("rollback tool cancellation permission fixture"))))
                .block(FIXTURE_DEADLINE));
        assertEquals("rollback tool cancellation permission fixture", rollback.getMessage());
    }

    @ParameterizedTest
    @ValueSource(strings = {"accepted", "attempt-created", "may-have-executed"})
    void invocationControlCommitsCancellationReceiptEventsAndFencing(String path) {
        var codec = new JacksonExecutionRecordCodec();
        var budget = new R2dbcBudgetSettlementService(db, transactions, codec, new LocalExecutionEventNotifier());
        var props = newAiExecutionProperties();
        var outbox = new R2dbcExecutionOutboxStore(db, transactions, budget, props);
        var attempts = new R2dbcExecutionAttemptStore(db, transactions, codec, outbox, budget, props);
        var completions = new R2dbcExecutionCompletionStore(db, transactions, codec, budget, attempts, outbox,
                new R2dbcExecutionResultStore(db, transactions, codec, budget), new StaticListableBeanFactory().getBeanProvider(R2dbcToolOutcomeRegistration.class));
        var control = new R2dbcInvocationControlStore(db, transactions, codec, budget, outbox, completions);
        var reads = new R2dbcExecutionReadStore(db, transactions, codec);
        var legacy = new MybatisExecutionPersistence(context.getBean(DataSource.class), codec, Schedulers.boundedElastic());
        var owner = new ExecutionOwner(RUN + "-control-tenant", RUN + "-control-workspace", RUN + "-control-subject");
        var other = new ExecutionOwner(owner.tenantId(), owner.workspaceId(), RUN + "-control-other");
        String execution = RUN + "-control-" + path;
        String invocationKey = CanonicalJson.key(execution);
        String attemptId = execution + "-attempt";
        String attemptKey = CanonicalJson.key(attemptId);
        var now = Instant.now().truncatedTo(ChronoUnit.MILLIS);
        boolean active = !path.equals("accepted");
        boolean external = path.equals("may-have-executed");
        var actor = new ExecutionContext(execution, RUN, new ExecutionAuthorization(new ExecutionPrincipal(owner.subjectId(), ACTOR,
                ExecutionPrincipal.Kind.USER), owner.tenantId(), owner.workspaceId(), Set.of("ai:invoke"), RUN),
                now.plusSeconds(600), null, null, RUN, execution);
        var user = new ChatMessage("user", ChatMessage.Role.USER, List.of(new ChatMessage.Text("cancel fixture")), List.of(), null);
        var input = new InvocationRequest<>(new DefinitionRef("capability", RUN, "1"), new DefinitionRef("binding", RUN, "1"),
                CapabilityDescriptor.Kind.GENERATION, new GenerationRequest(List.of(user), new GenerationOptions(64, null, null, List.of()),
                List.of(), new GenerationRequest.TextOutput()), new ExecutionOptions(actor.deadline(), 1, 4096, 0, 0), actor);
        var invocation = new Invocation(input, "a".repeat(64), null, execution + "-input", null,
                active ? Invocation.State.RUNNING : Invocation.State.ACCEPTED, active ? 1 : 0, active ? attemptId : null, null, null, now, now);
        var attempt = new Attempt(attemptId, execution, 1, RUN, 1, now.plusSeconds(600), 0,
                external ? Attempt.State.RUNNING : Attempt.State.CREATED,
                external ? Attempt.Dispatch.MAY_HAVE_EXECUTED : Attempt.Dispatch.NOT_STARTED,
                external ? execution + "-remote" : null, null, Usage.unknown(), null, now, now);
        var request = new ExecutionControlRequest(execution + "-cancel", execution, "cancel-key", ControlReceipt.Command.CANCEL);
        try {
            db.sql("""
                            INSERT INTO arte_ai_invocation (id_key, owner_key, workspace_snapshot, next_attempt, next_fence,
                                next_sequence, retained_after, written_bytes) VALUES (:id, :owner, :data, :count, :count, 0, 0, 0)
                            """).bind("id", invocationKey).bind("owner", CanonicalJson.key(owner.tenantId(), owner.workspaceId(), owner.subjectId()))
                    .bind("data", codec.encode(invocation)).bind("count", active ? 1 : 0).then()
                    .then(active ? db.sql("""
                            INSERT INTO arte_ai_attempt (id_key, invocation_key, attempt_number, purpose, workspace_snapshot)
                            VALUES (:id, :invocation, 1, 'EXECUTE', :data)
                            """).bind("id", attemptKey).bind("invocation", invocationKey).bind("data", codec.encode(attempt)).then() : Mono.empty())
                    .block(FIXTURE_DEADLINE);
            assertEquals(StoreOutcome.Code.NOT_FOUND, control.requestControl(other, request, transactions::requireWritable).block(DEADLINE).code());
            assertEquals("rollback control", assertThrows(IllegalStateException.class, () -> transactions.required(() ->
                    control.requestControl(owner, request, transactions::requireWritable)
                            .doOnNext(saved -> assertEquals(StoreOutcome.Code.APPLIED, saved.code()))
                            .then(Mono.error(new IllegalStateException("rollback control")))).block(DEADLINE)).getMessage());
            assertFalse(reads.cancellationRequested(owner, execution).block(DEADLINE));
            assertEquals(0L, countOrganizationRows("arte_ai_operation", "invocation_key", invocationKey));
            assertEquals(0L, countOrganizationRows("arte_ai_event", "invocation_key", invocationKey));

            var applied = control.requestControl(owner, request, transactions::requireWritable).block(DEADLINE);
            assertEquals(ControlReceipt.Outcome.ACCEPTED, applied.value().outcome());
            assertTrue(reads.cancellationRequested(owner, execution).block(DEADLINE));
            assertEquals(applied.value(), legacy.requestControl(owner, request).block(DEADLINE).value());
            assertEquals(StoreOutcome.Code.REPLAYED, control.requestControl(owner, request, transactions::requireWritable).block(DEADLINE).code());
            assertThrows(AccessDeniedException.class, () -> control.requestControl(owner, request,
                    () -> Mono.error(new AccessDeniedException("revoked after cancellation"))).block(DEADLINE));
            assertEquals(external ? Invocation.State.RUNNING : Invocation.State.CANCELLED, reads.find(owner, execution).block(DEADLINE).state());
            assertEquals(external ? 1L : 2L, countOrganizationRows("arte_ai_event", "invocation_key", invocationKey));
            assertEquals(external ? 1L : 2L, countOrganizationRows("arte_ai_outbox", "invocation_key", invocationKey));
            if (active) {
                var current = reads.findAttempt(owner, execution, attemptId).block(DEADLINE);
                assertEquals(external ? Attempt.State.RUNNING : Attempt.State.CANCELLED, current.state());
                assertEquals(external ? 1 : 2, current.fencingToken());
            }
            if (!external) {
                var late = new ExecutionControlRequest(execution + "-late", execution, "late-key", ControlReceipt.Command.CANCEL);
                assertEquals(ControlReceipt.Outcome.ALREADY_TERMINAL, control.requestControl(owner, late, transactions::requireWritable).block(DEADLINE).value().outcome());
            }
        } finally {
            db.sql("DELETE FROM arte_ai_outbox WHERE invocation_key = :id").bind("id", invocationKey).then()
                    .then(db.sql("DELETE FROM arte_ai_event WHERE invocation_key = :id").bind("id", invocationKey).then())
                    .then(db.sql("DELETE FROM arte_ai_operation WHERE invocation_key = :id").bind("id", invocationKey).then())
                    .then(db.sql("DELETE FROM arte_ai_attempt WHERE id_key = :id").bind("id", attemptKey).then())
                    .then(db.sql("DELETE FROM arte_ai_invocation WHERE id_key = :id").bind("id", invocationKey).then()).block(FIXTURE_DEADLINE);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"before", "unknown", "partial", "success"})
    void modelCompletionPreservesDurableEvidenceConversationAndReplay(String path) {
        var codec = new JacksonExecutionRecordCodec();
        var budget = new R2dbcBudgetSettlementService(db, transactions, codec, new LocalExecutionEventNotifier());
        var props = newAiExecutionProperties();
        var outbox = new R2dbcExecutionOutboxStore(db, transactions, budget, props);
        var attempts = new R2dbcExecutionAttemptStore(db, transactions, codec, outbox, budget, props);
        var legacy = new MybatisExecutionPersistence(context.getBean(DataSource.class), codec, Schedulers.boundedElastic());
        var results = new MybatisPayloadPersistence(context.getBean(DataSource.class), codec, Schedulers.boundedElastic());
        var reactiveResults = new R2dbcExecutionResultStore(db, transactions, codec, budget);
        var events = new R2dbcExecutionEventStore(db, transactions, codec, budget, attempts);
        var completions = new R2dbcExecutionCompletionStore(db, transactions, codec, budget, attempts, outbox, reactiveResults,
                new StaticListableBeanFactory().getBeanProvider(R2dbcToolOutcomeRegistration.class));
        var owner = new ExecutionOwner(RUN + "-complete-tenant", RUN + "-complete-space", RUN + "-complete-user");
        String execution = RUN + "-complete-" + path;
        String executionKey = CanonicalJson.key(execution);
        String ownerKey = CanonicalJson.key(owner.tenantId(), owner.workspaceId(), owner.subjectId());
        boolean before = path.equals("before");
        boolean success = path.equals("success");
        boolean partial = path.equals("partial");
        Instant now = Instant.now().truncatedTo(ChronoUnit.MILLIS);
        var actor = new ExecutionContext(execution, RUN, new ExecutionAuthorization(new ExecutionPrincipal(owner.subjectId(), ACTOR,
                ExecutionPrincipal.Kind.USER), owner.tenantId(), owner.workspaceId(), Set.of("ai:invoke"), RUN),
                now.plusSeconds(600), null, null, RUN, RUN + "-complete-key");
        var user = new ChatMessage("user", ChatMessage.Role.USER, List.of(new ChatMessage.Text("terminal evidence")), List.of(), null);
        var request = new InvocationRequest<>(new DefinitionRef("capability", RUN, "1"), new DefinitionRef("binding", RUN, "1"),
                CapabilityDescriptor.Kind.GENERATION, new GenerationRequest(List.of(user), new GenerationOptions(64, null, null, List.of()),
                List.of(), new GenerationRequest.TextOutput()), new ExecutionOptions(actor.deadline(), 2, 4096, 0, 0), actor);
        String attemptId = execution + "-attempt";
        String previous = execution + "-old";
        var conversation = new Conversation(execution + "-conversation", owner, "terminal fixture", 4L, null, List.of(), Conversation.State.ACTIVE, now, now);
        var turn = new Turn(execution + "-turn", conversation.conversationId(), 1, null, null, user,
                success ? List.of(previous, execution) : List.of(execution), success ? previous : execution, 2, now, now);
        String conversationKey = CanonicalJson.key(conversation.conversationId());
        String turnKey = CanonicalJson.key(turn.turnId());
        var invocation = new Invocation(request, "a".repeat(64), new Invocation.ConversationLink(conversation.conversationId(), conversation.version(), turn.turnId()),
                execution + "-input", success ? previous : null, before ? Invocation.State.ACCEPTED : Invocation.State.RUNNING, 1L,
                before ? null : attemptId, null, null, now, now);
        var attempt = new Attempt(attemptId, execution, 1, RUN, 1L, now.plusSeconds(600), 0L, Attempt.State.RUNNING,
                Attempt.Dispatch.MAY_HAVE_EXECUTED, execution + "-remote", null, Usage.unknown(), null, now, now);
        var guard = ExecutionCommands.Guard.from(owner, invocation, attempt);
        var append = new ExecutionCommands.Append(guard, "first-batch", List.of(
                new ExecutionPayload.OutputBatch(List.of(new GenerationEvent.TextDelta("已完成"))),
                new ExecutionPayload.OutputBatch(List.of(new GenerationEvent.TextDelta("。")))));
        try {
            db.sql("""
                            INSERT INTO arte_ai_invocation (id_key, owner_key, workspace_snapshot, next_attempt, next_fence,
                                next_sequence, retained_after, written_bytes) VALUES (:id, :owner, :snapshot, :count, :count, 0, 0, 0)
                            """).bind("id", executionKey).bind("owner", ownerKey).bind("snapshot", codec.encode(invocation)).bind("count", before ? 0 : 1).then()
                    .then(before ? Mono.empty() : db.sql("""
                            INSERT INTO arte_ai_attempt (id_key, invocation_key, attempt_number, purpose, workspace_snapshot)
                            VALUES (:id, :invocation, 1, 'EXECUTE', :snapshot)
                            """).bind("id", CanonicalJson.key(attemptId)).bind("invocation", executionKey).bind("snapshot", codec.encode(attempt)).then())
                    .then(db.sql("""
                            INSERT INTO arte_ai_conversation (id_key, owner_key, version_no, active_invocation, active_kind, workspace_snapshot)
                            VALUES (:key, :owner, 4, :active, 'INVOCATION', :snapshot)
                            """).bind("key", conversationKey).bind("owner", ownerKey).bind("active", executionKey)
                            .bind("snapshot", codec.encode(conversation)).then())
                    .then(db.sql("""
                            INSERT INTO arte_ai_turn (id_key, conversation_key, sequence_no, workspace_snapshot)
                            VALUES (:key, :conversation, 1, :snapshot)
                            """).bind("key", turnKey).bind("conversation", conversationKey).bind("snapshot", codec.encode(turn)).then())
                    .then(success ? db.sql("""
                            INSERT INTO arte_ai_conversation_metadata (id_key, owner_key, conversation_id, title, active, metadata_version,
                                pinned, title_manually_edited, auto_title_resolved, user_message_count, sort_micros, created_micros, statistics_ready)
                            VALUES (:key, :owner, :conversation, 'fixture', TRUE, 0, FALSE, TRUE, TRUE, 1, 1, 1, TRUE)
                            """).bind("key", conversationKey).bind("owner", ownerKey).bind("conversation", conversation.conversationId()).then() : Mono.empty())
                    .block(FIXTURE_DEADLINE);
            if (success) assertDurableOutputBatch(events, legacy, owner, append, conversationKey);
            var state = success ? Invocation.State.SUCCEEDED : before || partial ? Invocation.State.FAILED : Invocation.State.UNKNOWN;
            var error = success ? null : new ExecutionError(partial ? "MODEL_OUTPUT_INCOMPLETE" : before ? "BEFORE_DISPATCH" : "UNKNOWN_EXECUTION",
                    partial ? ExecutionError.Phase.OUTPUT : ExecutionError.Phase.DISPATCH, false,
                    partial ? ExecutionError.SideEffect.CONFIRMED : before ? ExecutionError.SideEffect.NONE : ExecutionError.SideEffect.POSSIBLE,
                    before || partial ? ExecutionError.Certainty.KNOWN : ExecutionError.Certainty.UNKNOWN, RUN);
            ResultRef ref = null;
            if (success || partial) {
                var model = new ModelResult(execution + "-result", new ModelResult.ModelIdentity("deepseek", "fixture-model", null),
                        List.of(new ChatMessage("answer", ChatMessage.Role.ASSISTANT, List.of(new ChatMessage.Text("fixture output")), List.of(), null)),
                        success ? ModelResult.FinishReason.STOP : ModelResult.FinishReason.LENGTH, success, null, Usage.unknown(), List.of());
                var value = new InvocationResult.Generation(model);
                var reactiveWrite = reactiveResults.put(owner, execution, attemptId, "generation-result", value);
                if (success) {
                    assertEquals("rollback result bytes", assertThrows(IllegalStateException.class, () -> transactions.required(() -> reactiveWrite
                            .doOnNext(result -> assertEquals(StoreOutcome.Code.APPLIED, result.code()))
                            .then(Mono.error(new IllegalStateException("rollback result bytes")))).block(DEADLINE)).getMessage());
                    assertNull(reactiveResults.staged(owner, execution, attemptId, "generation-result").block(DEADLINE));
                    ref = reactiveWrite.block(DEADLINE).value();
                    assertEquals(StoreOutcome.Code.REPLAYED, results.put(owner, execution, attemptId, "generation-result", value).block(DEADLINE).code());
                    assertEquals(value, results.find(owner, execution, ref).block(DEADLINE));
                } else {
                    ref = results.put(owner, execution, attemptId, "generation-result", value).block(DEADLINE).value();
                    assertEquals(StoreOutcome.Code.REPLAYED, reactiveWrite.block(DEADLINE).code());
                }
                assertEquals(value, reactiveResults.staged(owner, execution, attemptId, "generation-result").block(DEADLINE).result());
                assertEquals(Map.of(execution, value), reactiveResults.findAll(owner, Map.of(execution, ref)).block(DEADLINE));
                var other = new ExecutionOwner(owner.tenantId(), owner.workspaceId(), RUN + "-other");
                assertNull(reactiveResults.find(other, execution, ref).block(DEADLINE));
                assertEquals(StoreOutcome.Code.IDEMPOTENCY_CONFLICT, reactiveResults.put(owner, execution, attemptId, "generation-result",
                        new InvocationResult.Generation(new ModelResult(execution + "-changed", model.model(), model.outputs(),
                                model.finishReason(), model.complete(), null, model.usage(), List.of()))).block(DEADLINE).code());
            }
            var terminal = new ExecutionPayload.Terminal(state, ref, error);
            var completeBefore = before ? new ExecutionCommands.CompleteBeforeAttempt(new ExecutionCommands.Version(owner, execution, invocation.version()),
                    "model-completion", terminal) : null;
            var complete = before ? null : new ExecutionCommands.Complete(guard, "model-completion",
                    terminal, Usage.unknown(), partial ? "model-result:" + ref.resultId() : null);
            if (partial) {
                assertEquals(StoreOutcome.Code.RECONCILIATION_REQUIRED, completions.commitCompletion(new ExecutionCommands.Complete(complete.guard(),
                        complete.completionKey(), terminal, Usage.unknown(), "model-result:wrong")).block(DEADLINE).code());
            }
            var write = before ? completions.commitCompletion(completeBefore) : completions.commitCompletion(complete);
            assertEquals("terminal rollback", assertThrows(IllegalStateException.class, () -> transactions.required(() -> write
                    .doOnNext(outcome -> assertEquals(StoreOutcome.Code.APPLIED, outcome.code()))
                    .then(Mono.error(new IllegalStateException("terminal rollback")))).block(DEADLINE)).getMessage());
            assertEquals(invocation, legacy.find(owner, execution).block(DEADLINE));
            assertEquals(success ? 2L : 0L, countOrganizationRows("arte_ai_event", "invocation_key", executionKey));
            assertEquals(executionKey, db.sql("SELECT active_invocation FROM arte_ai_conversation WHERE id_key = :id")
                    .bind("id", conversationKey).mapValue(String.class).one().block(DEADLINE));
            var completed = write.block(DEADLINE).value();
            assertEquals(state, completed.state());
            assertEquals(ref, completed.result());
            assertEquals(completed, legacy.find(owner, execution).block(DEADLINE));
            assertEquals(StoreOutcome.Code.REPLAYED, write.block(DEADLINE).code());
            var oldReplay = before ? legacy.commitCompletion(completeBefore) : legacy.commitCompletion(complete);
            assertEquals(StoreOutcome.Code.REPLAYED, oldReplay.block(DEADLINE).code());
            assertEquals(success ? 3L : 1L, countOrganizationRows("arte_ai_event", "invocation_key", executionKey));
            assertEquals(success ? 3L : 1L, countOrganizationRows("arte_ai_outbox", "invocation_key", executionKey));
            assertEquals(1L, db.sql("SELECT COUNT(*) FROM arte_ai_conversation WHERE id_key = :id AND active_invocation IS NULL")
                    .bind("id", conversationKey).mapValue(Long.class).one().block(DEADLINE));
            if (success) {
                assertEquals(Attempt.Dispatch.CONFIRMED, legacy.findAttempt(owner, execution, attemptId).block(DEADLINE).dispatch());
                assertEquals(execution, legacy.findTurn(owner, conversation.conversationId(), turn.turnId()).block(DEADLINE).selectedInvocationId());
                assertEquals(StoreOutcome.Code.INVALID_STATE, events.discardThrough(owner, execution, 2).block(DEADLINE).code());
                db.sql("""
                        UPDATE arte_ai_outbox SET delivered = 1 WHERE invocation_key = :id AND kind = 'EVENT' AND sequence_no <= 2
                        """).bind("id", executionKey).then().block(DEADLINE);
                assertEquals(new ExecutionEvent.Cursor(execution, 2), events.discardThrough(owner, execution, 2).block(DEADLINE).value());
                assertEquals(StoreOutcome.Code.CURSOR_EXPIRED, events.replay(owner, new ExecutionEvent.Cursor(execution, 1), 4).block(DEADLINE).code());
                assertEquals(StoreOutcome.Code.CURSOR_EXPIRED, events.appendBatch(append).block(DEADLINE).code());
                assertEquals(3L, events.replay(owner, new ExecutionEvent.Cursor(execution, 2), 4).block(DEADLINE).value().events().getFirst().sequence());
            }
        } finally {
            Flux.fromIterable(List.of("arte_ai_result", "arte_ai_outbox", "arte_ai_event", "arte_ai_operation", "arte_ai_attempt"))
                    .concatMap(table -> db.sql("DELETE FROM " + table + " WHERE invocation_key = :id").bind("id", executionKey).then())
                    .then(db.sql("DELETE FROM arte_ai_invocation WHERE id_key = :id").bind("id", executionKey).then())
                    .then(db.sql("DELETE FROM arte_ai_lock WHERE lock_key = :id")
                            .bind("id", CanonicalJson.key("result-payload", CanonicalJson.key(ownerKey, execution, attemptId, "generation-result"))).then())
                    .then(db.sql("DELETE FROM arte_ai_turn WHERE id_key = :id").bind("id", turnKey).then())
                    .then(db.sql("DELETE FROM arte_ai_conversation_message_fact WHERE conversation_key = :id").bind("id", conversationKey).then())
                    .then(db.sql("DELETE FROM arte_ai_conversation_metadata WHERE id_key = :id").bind("id", conversationKey).then())
                    .then(db.sql("DELETE FROM arte_ai_conversation WHERE id_key = :id").bind("id", conversationKey).then()).block(FIXTURE_DEADLINE);
        }
    }

    private static void assertDurableOutputBatch(R2dbcExecutionEventStore events, MybatisExecutionPersistence legacy, ExecutionOwner owner,
                                                  ExecutionCommands.Append command, String conversationKey) {
        String execution = command.guard().invocation().invocationId();
        String invocationKey = CanonicalJson.key(execution);
        assertEquals("rollback model output", assertThrows(IllegalStateException.class, () -> transactions.required(() ->
                        events.appendBatch(command).doOnNext(value -> assertEquals(StoreOutcome.Code.APPLIED, value.code()))
                                .then(Mono.error(new IllegalStateException("rollback model output")))).block(DEADLINE)).getMessage());
        assertEquals(0L, countOrganizationRows("arte_ai_event", "invocation_key", invocationKey));
        assertEquals(0L, countOrganizationRows("arte_ai_conversation_message_fact", "conversation_key", conversationKey));
        var saved = events.appendBatch(command).block(DEADLINE).value();
        assertEquals(List.of(1L, 2L), saved.stream().map(ExecutionEvent::sequence).toList());
        assertEquals(saved, legacy.appendBatch(command).block(DEADLINE).value());
        assertEquals(StoreOutcome.Code.REPLAYED, events.appendBatch(command).block(DEADLINE).code());
        assertEquals(saved, legacy.replay(owner, new ExecutionEvent.Cursor(execution, 0), 5).block(DEADLINE).value().events());
        var page = events.replay(owner, new ExecutionEvent.Cursor(execution, 0), 1).block(DEADLINE).value();
        assertEquals(new ExecutionEvent.Cursor(execution, 1), page.next());
        var other = new ExecutionOwner(owner.tenantId(), owner.workspaceId(), RUN + "-other");
        assertEquals(StoreOutcome.Code.OWNER_MISMATCH, events.replay(other, page.next(), 5).block(DEADLINE).code());
        assertEquals(1L, countOrganizationRows("arte_ai_conversation_message_fact", "conversation_key", conversationKey));
        var conflict = new ExecutionCommands.Append(command.guard(), command.batchKey(),
                List.of(new ExecutionPayload.OutputBatch(List.of(new GenerationEvent.TextDelta("changed")))));
        assertEquals(StoreOutcome.Code.IDEMPOTENCY_CONFLICT, events.appendBatch(conflict).block(DEADLINE).code());
        var overLimit = new ExecutionCommands.Append(command.guard(), "oversize",
                List.of(new ExecutionPayload.OutputBatch(List.of(new GenerationEvent.TextDelta("x".repeat(4100))))));
        assertEquals(StoreOutcome.Code.INVALID_STATE, events.appendBatch(overLimit).block(DEADLINE).code());
        assertEquals(2L, countOrganizationRows("arte_ai_outbox", "invocation_key", invocationKey));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void modelAttemptCreationBindsVersionFencingAndRetryEvidence(boolean expired) {
        var codec = new JacksonExecutionRecordCodec();
        var budget = new R2dbcBudgetSettlementService(db, transactions, codec, new LocalExecutionEventNotifier());
        var props = newAiExecutionProperties();
        var outbox = new R2dbcExecutionOutboxStore(db, transactions, budget, props);
        var service = new R2dbcExecutionAttemptStore(db, transactions, codec, outbox, budget, props);
        var legacy = new MybatisExecutionPersistence(context.getBean(DataSource.class), codec, Schedulers.boundedElastic());
        var owner = new ExecutionOwner(RUN + "-model-start-tenant", RUN + "-model-start-space", RUN + "-model-start-user");
        String id = RUN + "-model-start";
        String attemptId = RUN + "-model-attempt-1";
        String retryId = RUN + "-model-attempt-2";
        String key = CanonicalJson.key(id);
        Instant now = Instant.now();
        var executionContext = new ExecutionContext(id, RUN, new ExecutionAuthorization(
                new ExecutionPrincipal(owner.subjectId(), ACTOR, ExecutionPrincipal.Kind.USER), owner.tenantId(), owner.workspaceId(),
                Set.of("ai:invoke"), RUN), now.plusSeconds(600), null, RUN + "-model-budget", RUN, RUN + "-model-operation");
        var request = new InvocationRequest<>(new DefinitionRef("capability", RUN, "1"), new DefinitionRef("binding", RUN, "1"),
                CapabilityDescriptor.Kind.GENERATION, new GenerationRequest(List.of(new ChatMessage("user", ChatMessage.Role.USER,
                List.of(new ChatMessage.Text("model attempt evidence")), List.of(), null)), new GenerationOptions(64, null, null, List.of()),
                List.of(), new GenerationRequest.TextOutput()), new ExecutionOptions(executionContext.deadline(), 2, 4096, 0, 0), executionContext);
        var accepted = new Invocation(request, "1".repeat(64), null, RUN + "-model-context", null,
                Invocation.State.ACCEPTED, 0, null, null, null, now, now);
        var initial = new ExecutionCommands.Version(owner, id, 0);
        var create = new ExecutionCommands.CreateAttempt(new ExecutionCommands.Version(owner, id, 1), attemptId, RUN, Duration.ofMinutes(1));
        try {
            db.sql("""
                            INSERT INTO arte_ai_invocation (id_key, owner_key, workspace_snapshot, next_attempt, next_fence,
                                next_sequence, retained_after, written_bytes) VALUES (:id, :owner, :data, 0, 0, 0, 0, 0)
                            """).bind("id", key).bind("owner", CanonicalJson.key(owner.tenantId(), owner.workspaceId(), owner.subjectId()))
                    .bind("data", codec.encode(accepted)).then().block(DEADLINE);
            assertEquals("model queue rollback", assertThrows(IllegalStateException.class, () -> transactions.required(() ->
                    service.queue(initial).then(Mono.error(new IllegalStateException("model queue rollback")))).block(DEADLINE)).getMessage());
            assertEquals(0L, countOrganizationRows("arte_ai_event", "invocation_key", key));
            assertEquals(Invocation.State.QUEUED, service.queue(initial).block(DEADLINE).value().state());
            assertEquals(StoreOutcome.Code.REPLAYED, service.queue(create.invocation()).block(DEADLINE).code());
            assertEquals("model attempt rollback", assertThrows(IllegalStateException.class, () -> transactions.required(() ->
                    service.createAttempt(create).doOnNext(result -> assertEquals(StoreOutcome.Code.APPLIED, result.code()))
                            .then(Mono.error(new IllegalStateException("model attempt rollback")))).block(DEADLINE)).getMessage());
            assertEquals(0L, countOrganizationRows("arte_ai_attempt", "invocation_key", key));
            assertEquals(1L, countOrganizationRows("arte_ai_event", "invocation_key", key));
            var started = service.createAttempt(create).block(DEADLINE).value();
            assertEquals(Attempt.Dispatch.NOT_STARTED, started.dispatch());
            assertEquals(1L, started.fencingToken());
            assertEquals(started, legacy.findAttempt(owner, id, attemptId).block(DEADLINE));
            assertEquals(StoreOutcome.Code.VERSION_CONFLICT, service.createAttempt(create).block(DEADLINE).code());
            var running = legacy.find(owner, id).block(DEADLINE);
            var guard = ExecutionCommands.Guard.from(owner, running, started);
            assertEquals(StoreOutcome.Code.INVALID_STATE, service.queue(guard.invocation()).block(DEADLINE).code());
            assertEquals(StoreOutcome.Code.LEASE_LOST, service.renewLease(new ExecutionCommands.Guard(guard.invocation(),
                    guard.attemptId(), guard.expectedAttemptVersion(), guard.workerId(), guard.fencingToken() + 1), Duration.ofMinutes(2))
                    .block(DEADLINE).code());
            assertEquals("model lease rollback", assertThrows(IllegalStateException.class, () -> transactions.required(() ->
                    service.renewLease(guard, Duration.ofMinutes(2)).doOnNext(result -> assertEquals(StoreOutcome.Code.APPLIED, result.code()))
                            .then(Mono.error(new IllegalStateException("model lease rollback")))).block(DEADLINE)).getMessage());
            assertEquals(started, legacy.findAttempt(owner, id, attemptId).block(DEADLINE));
            var renewed = service.renewLease(guard, Duration.ofMinutes(2)).block(DEADLINE).value();
            assertEquals(1L, renewed.version());
            assertEquals(started.fencingToken(), renewed.fencingToken());
            assertTrue(renewed.leaseExpiresAt().isAfter(started.leaseExpiresAt()));
            assertEquals(StoreOutcome.Code.VERSION_CONFLICT, service.renewLease(guard, Duration.ofMinutes(2)).block(DEADLINE).code());
            var possible = new ExecutionError("MODEL_RETRY_UNSAFE", ExecutionError.Phase.DISPATCH, true,
                    ExecutionError.SideEffect.POSSIBLE, ExecutionError.Certainty.KNOWN, RUN);
            var renewedGuard = ExecutionCommands.Guard.from(owner, running, renewed);
            assertEquals(StoreOutcome.Code.RECONCILIATION_REQUIRED, service.queueRetry(
                    new ExecutionCommands.FailAttempt(renewedGuard, Attempt.State.FAILED, possible, Usage.unknown()), Duration.ZERO).block(DEADLINE).code());
            assertEquals(StoreOutcome.Code.LEASE_LOST, service.queueExpiredRetry(renewedGuard.invocation(), Duration.ZERO).block(DEADLINE).code());
            var safe = new ExecutionError("MODEL_RETRY_SAFE", ExecutionError.Phase.DISPATCH, true,
                    ExecutionError.SideEffect.NONE, ExecutionError.Certainty.KNOWN, RUN);
            var backoff = Duration.ofMillis(500);
            Mono<StoreOutcome<Invocation>> requeue;
            if (expired) {
                var elapsed = new Attempt(attemptId, id, 1, RUN, renewed.fencingToken(), renewed.createdAt().plusMillis(1),
                        renewed.version(), renewed.state(), renewed.dispatch(), null, null, Usage.unknown(), null, renewed.createdAt(), renewed.updatedAt());
                db.sql("UPDATE arte_ai_attempt SET workspace_snapshot = :value WHERE id_key = :id")
                        .bind("value", codec.encode(elapsed)).bind("id", CanonicalJson.key(attemptId)).then().block(DEADLINE);
                requeue = service.queueExpiredRetry(renewedGuard.invocation(), backoff);
            } else {
                requeue = service.queueRetry(new ExecutionCommands.FailAttempt(renewedGuard, Attempt.State.FAILED, safe, Usage.unknown()), backoff);
            }
            assertEquals("model retry rollback", assertThrows(IllegalStateException.class, () -> transactions.required(() ->
                    requeue.doOnNext(result -> assertEquals(StoreOutcome.Code.APPLIED, result.code()))
                            .then(Mono.error(new IllegalStateException("model retry rollback")))).block(DEADLINE)).getMessage());
            assertNull(service.retryNotBefore(owner, id, attemptId).block(DEADLINE));
            var queued = requeue.block(DEADLINE).value();
            assertEquals(Invocation.State.QUEUED, queued.state());
            assertEquals(legacy.retryNotBefore(owner, id, attemptId).block(DEADLINE), service.retryNotBefore(owner, id, attemptId).block(DEADLINE));
            assertEquals(queued.updatedAt().plus(backoff), service.retryNotBefore(owner, id, attemptId).block(DEADLINE));
            var retryable = legacy.findAttempt(owner, id, attemptId).block(DEADLINE);
            var unsafePrevious = new Attempt(attemptId, id, 1, RUN, retryable.fencingToken(), retryable.leaseExpiresAt(),
                    retryable.version(), Attempt.State.FAILED, Attempt.Dispatch.MAY_HAVE_EXECUTED, RUN + "-remote", null, Usage.unknown(),
                    possible, retryable.createdAt(), retryable.updatedAt());
            db.sql("UPDATE arte_ai_attempt SET workspace_snapshot = :value WHERE id_key = :id")
                    .bind("value", codec.encode(unsafePrevious)).bind("id", CanonicalJson.key(attemptId)).then().block(DEADLINE);
            var retry = new ExecutionCommands.CreateAttempt(new ExecutionCommands.Version(owner, id, queued.version()), retryId, RUN, Duration.ofMinutes(1));
            assertEquals(StoreOutcome.Code.RECONCILIATION_REQUIRED, service.createAttempt(retry).block(DEADLINE).code());
            db.sql("UPDATE arte_ai_attempt SET workspace_snapshot = :value WHERE id_key = :id")
                    .bind("value", codec.encode(retryable)).bind("id", CanonicalJson.key(attemptId)).then().block(DEADLINE);
            var retried = service.createAttempt(retry).block(DEADLINE).value();
            assertEquals(2, retried.attemptNumber());
            assertEquals(expired ? 3L : 2L, retried.fencingToken());
            assertEquals(Attempt.Dispatch.NOT_STARTED, retried.dispatch());
            assertEquals(4L, countOrganizationRows("arte_ai_event", "invocation_key", key));
            assertEquals(4L, countOrganizationRows("arte_ai_outbox", "invocation_key", key));
        } finally {
            db.sql("DELETE FROM arte_ai_outbox WHERE invocation_key = :id").bind("id", key).then()
                    .then(db.sql("DELETE FROM arte_ai_event WHERE invocation_key = :id").bind("id", key).then())
                    .then(db.sql("DELETE FROM arte_ai_operation WHERE invocation_key = :id").bind("id", key).then())
                    .then(db.sql("DELETE FROM arte_ai_attempt WHERE invocation_key = :id").bind("id", key).then())
                    .then(db.sql("DELETE FROM arte_ai_invocation WHERE id_key = :id").bind("id", key).then())
                    .then(db.sql("DELETE FROM arte_ai_lock WHERE lock_key IN (:keys)")
                            .bind("keys", List.of(CanonicalJson.key("attempt-id", attemptId), CanonicalJson.key("attempt-id", retryId))).then())
                    .block(DEADLINE);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aiBudgetReservationPreservesFencingReplayAndAtomicLedgerWithLegacyReaders(boolean generation) {
        var codec = new JacksonExecutionRecordCodec();
        var legacy = new MybatisExecutionPersistence(context.getBean(DataSource.class), codec, Schedulers.boundedElastic());
        var notifier = new LocalExecutionEventNotifier();
        var service = new R2dbcBudgetSettlementService(db, transactions, codec, notifier);
        var owner = new ExecutionOwner(RUN + "-reserve-tenant", RUN + "-reserve-space", RUN + "-reserve-subject");
        String executionId = RUN + "-reserve-execution";
        String attemptId = RUN + "-reserve-attempt";
        String budgetRef = RUN + "-reserve-account";
        String reservationId = RUN + "-reserve-budget";
        String ownerKey = CanonicalJson.key(owner.tenantId(), owner.workspaceId(), owner.subjectId());
        String invocationKey = CanonicalJson.key(executionId);
        String accountKey = CanonicalJson.key(budgetRef);
        var rate = new DefinitionRef("rate", RUN + "-reserve-rate", "1");
        var cny = Currency.getInstance("CNY");
        var zero = new Money(BigDecimal.ZERO, cny);
        var quote = new Money(new BigDecimal("0.123456789012345678"), cny);
        var account = new BudgetCommands.Account(budgetRef, owner, new Money(BigDecimal.ONE, cny), zero, zero, rate, 0);
        var now = db.sql("SELECT TIMESTAMPDIFF(MICROSECOND, '1970-01-01 00:00:00', UTC_TIMESTAMP(3)) DIV 1000")
                .mapValue(Long.class).one().map(Instant::ofEpochMilli).block(DEADLINE);
        var scope = new ExecutionContext(executionId, RUN,
                new ExecutionAuthorization(new ExecutionPrincipal(owner.subjectId(), ACTOR, ExecutionPrincipal.Kind.USER),
                        owner.tenantId(), owner.workspaceId(), Set.of("ai:read"), RUN), now.plusSeconds(600),
                null, budgetRef, RUN, RUN + "-reserve-operation");
        var capability = new DefinitionRef("capability", RUN, "1");
        var binding = new DefinitionRef("binding", RUN, "1");
        var options = new ExecutionOptions(scope.deadline(), 1, 4096, 0, 0);
        var request = generation ? new InvocationRequest<>(capability, binding, CapabilityDescriptor.Kind.GENERATION,
                new GenerationRequest(List.of(new ChatMessage("user", ChatMessage.Role.USER,
                        List.of(new ChatMessage.Text("reservation dispatch")), List.of(), null)), new GenerationOptions(64, null, null, List.of()),
                        List.of(), new GenerationRequest.TextOutput()), options, scope)
                : new InvocationRequest<>(capability, binding, CapabilityDescriptor.Kind.TOOL,
                        new ToolInvocation(RUN, new DefinitionRef("tool", RUN, "1"), new StructuredValue.ObjectValue(Map.of())), options, scope);
        var invocation = new Invocation(request, "1".repeat(64), null, generation ? RUN + "-reserve-input" : null, null,
                Invocation.State.RUNNING, 1, attemptId, null, null, now, now);
        var attempt = new Attempt(attemptId, executionId, 1, RUN, 1, now.plusSeconds(600), 0,
                Attempt.State.RUNNING, Attempt.Dispatch.NOT_STARTED, null, null, Usage.unknown(), null, now, now);
        var guard = ExecutionCommands.Guard.from(owner, invocation, attempt);
        var retention = Duration.ofMinutes(5);
        var command = new BudgetCommands.Reserve(guard, reservationId, quote, rate, retention);
        var wakeups = new AtomicInteger();
        var subscription = notifier.wakeups().skip(1).subscribe(ignored -> wakeups.incrementAndGet());
        try {
            db.sql("""
                            INSERT INTO arte_ai_invocation (id_key, owner_key, workspace_snapshot, next_attempt, next_fence,
                                next_sequence, retained_after, written_bytes) VALUES (:id, :owner, :data, 1, 1, 0, 0, 0)
                            """).bind("id", invocationKey).bind("owner", ownerKey).bind("data", codec.encode(invocation)).then()
                    .then(db.sql("""
                            INSERT INTO arte_ai_attempt (id_key, invocation_key, attempt_number, purpose, workspace_snapshot)
                            VALUES (:id, :invocation, 1, 'EXECUTE', :data)
                            """).bind("id", CanonicalJson.key(attemptId)).bind("invocation", invocationKey)
                            .bind("data", codec.encode(attempt)).then())
                    .then(db.sql("INSERT INTO arte_ai_account (id_key, owner_key, workspace_snapshot) VALUES (:id, :owner, :data)")
                            .bind("id", accountKey).bind("owner", ownerKey).bind("data", codec.encode(account)).then()).block(DEADLINE);

            var props = newAiExecutionProperties();
            var attempts = new R2dbcExecutionAttemptStore(db, transactions, codec,
                    new R2dbcExecutionOutboxStore(db, transactions, service, props), service, props);
            if (generation) {
                assertEquals(StoreOutcome.Code.INSUFFICIENT_BUDGET, attempts.markGenerationDispatch(
                        new ExecutionCommands.Dispatch(guard, RUN + "-remote"), transactions::requireWritable).block(DEADLINE).code());
            }
            var stale = new ExecutionCommands.Guard(guard.invocation(), attemptId, 0, RUN, 2);
            assertEquals(StoreOutcome.Code.LEASE_LOST, service.reserve(new BudgetCommands.Reserve(stale, reservationId,
                    quote, rate, retention)).block(DEADLINE).code());
            assertEquals(StoreOutcome.Code.RATE_MISMATCH, service.reserve(new BudgetCommands.Reserve(guard, reservationId,
                    quote, new DefinitionRef("rate", RUN + "-wrong-rate", "1"), retention)).block(DEADLINE).code());
            assertEquals(StoreOutcome.Code.CURRENCY_MISMATCH, service.reserve(new BudgetCommands.Reserve(guard, reservationId,
                    new Money(BigDecimal.ONE, Currency.getInstance("USD")), rate, retention)).block(DEADLINE).code());
            assertEquals(StoreOutcome.Code.INSUFFICIENT_BUDGET, service.reserve(new BudgetCommands.Reserve(guard, reservationId,
                    new Money(BigDecimal.TEN, cny), rate, retention)).block(DEADLINE).code());
            var rollback = assertThrows(IllegalStateException.class, () -> transactions.required(() -> service.reserve(command)
                    .doOnNext(result -> assertEquals(StoreOutcome.Code.APPLIED, result.code()))
                    .then(Mono.error(new IllegalStateException("rollback budget reserve fixture")))).block(DEADLINE));
            assertEquals("rollback budget reserve fixture", rollback.getMessage());
            assertEquals(account, legacy.account(owner, budgetRef).block(DEADLINE));
            assertEquals(attempt, legacy.findAttempt(owner, executionId, attemptId).block(DEADLINE));
            assertEquals(0L, countOrganizationRows("arte_ai_reservation", "invocation_key", invocationKey));
            assertEquals(0L, countOrganizationRows("arte_ai_outbox", "invocation_key", invocationKey));
            assertEquals(0, wakeups.get());

            var results = Mono.zip(service.reserve(command), service.reserve(command)).block(DEADLINE);
            assertEquals(Set.of(StoreOutcome.Code.APPLIED, StoreOutcome.Code.REPLAYED), Set.of(results.getT1().code(), results.getT2().code()));
            assertEquals(results.getT1().value(), results.getT2().value());
            assertEquals(results.getT1().value(), legacy.reserve(command).block(DEADLINE).value());
            assertEquals(StoreOutcome.Code.IDEMPOTENCY_CONFLICT, service.reserve(new BudgetCommands.Reserve(guard, reservationId,
                    quote, rate, retention.plusSeconds(1))).block(DEADLINE).code());
            var updatedAttempt = legacy.findAttempt(owner, executionId, attemptId).block(DEADLINE);
            assertEquals(reservationId, updatedAttempt.budgetReservationId());
            assertEquals(1L, updatedAttempt.version());
            var updatedAccount = legacy.account(owner, budgetRef).block(DEADLINE);
            assertEquals(quote, updatedAccount.held());
            assertEquals(1L, updatedAccount.version());
            assertEquals(1L, countOrganizationRows("arte_ai_reservation", "invocation_key", invocationKey));
            assertEquals(1L, countOrganizationRows("arte_ai_event", "invocation_key", invocationKey));
            assertEquals(1L, countOrganizationRows("arte_ai_outbox", "invocation_key", invocationKey));
            assertEquals(1, wakeups.get());
            if (generation) {
                assertModelDispatchTransaction(attempts, legacy, owner, invocation, attempt, updatedAttempt);
            }
        } finally {
            subscription.dispose();
            db.sql("DELETE FROM arte_ai_reservation WHERE invocation_key = :id").bind("id", invocationKey).then()
                    .then(db.sql("DELETE FROM arte_ai_attempt WHERE invocation_key = :id").bind("id", invocationKey).then())
                    .then(db.sql("DELETE FROM arte_ai_outbox WHERE invocation_key = :id").bind("id", invocationKey).then())
                    .then(db.sql("DELETE FROM arte_ai_event WHERE invocation_key = :id").bind("id", invocationKey).then())
                    .then(db.sql("DELETE FROM arte_ai_invocation WHERE id_key = :id").bind("id", invocationKey).then())
                    .then(db.sql("DELETE FROM arte_ai_account WHERE id_key = :id").bind("id", accountKey).then())
                    .then(db.sql("DELETE FROM arte_ai_lock WHERE lock_key = :id").bind("id", CanonicalJson.key("reservation-id", reservationId)).then())
                    .block(DEADLINE);
        }
    }

    private static void assertModelDispatchTransaction(R2dbcExecutionAttemptStore attempts, MybatisExecutionPersistence legacy,
                                                       ExecutionOwner owner, Invocation invocation, Attempt beforeReserve, Attempt held) {
        String invocationId = invocation.request().context().executionId();
        String invocationKey = CanonicalJson.key(invocationId);
        var stale = new ExecutionCommands.Dispatch(ExecutionCommands.Guard.from(owner, invocation, beforeReserve), RUN + "-remote");
        var command = new ExecutionCommands.Dispatch(ExecutionCommands.Guard.from(owner, invocation, held), RUN + "-remote");
        assertEquals(StoreOutcome.Code.VERSION_CONFLICT, attempts.markGenerationDispatch(stale, transactions::requireWritable).block(DEADLINE).code());
        assertThrows(AccessDeniedException.class, () -> attempts.markGenerationDispatch(command, () -> transactions.requireWritable()
                .then(Mono.error(new AccessDeniedException("revoked before dispatch")))).block(DEADLINE));
        assertEquals(held, legacy.findAttempt(owner, invocationId, held.attemptId()).block(DEADLINE));
        String cancel = CanonicalJson.key("control-cancel-requested", "v1");
        var cancellation = db.sql("""
                INSERT INTO arte_ai_operation (invocation_key, operation_key, digest, first_sequence, event_count)
                VALUES (:execution, :cancel, :digest, 1, 0)
                """).bind("execution", invocationKey).bind("cancel", cancel).bind("digest", "1".repeat(64)).then();
        // Marker reads a cancellation visible only to the same physical transaction.
        assertEquals(StoreOutcome.Code.INVALID_STATE, attempts.markGenerationDispatch(command, () -> cancellation).block(DEADLINE).code());
        assertEquals(0L, countOrganizationRows("arte_ai_operation", "invocation_key", invocationKey));
        assertEquals("marker rollback", assertThrows(IllegalStateException.class, () -> transactions.required(() ->
                attempts.markGenerationDispatch(command, transactions::requireWritable)
                        .doOnNext(value -> assertEquals(Attempt.Dispatch.MAY_HAVE_EXECUTED, value.value().dispatch()))
                        .then(Mono.error(new IllegalStateException("marker rollback")))).block(DEADLINE)).getMessage());
        assertEquals(held, legacy.findAttempt(owner, invocationId, held.attemptId()).block(DEADLINE));
        var dispatched = attempts.markGenerationDispatch(command, transactions::requireWritable).block(DEADLINE).value();
        assertEquals(Attempt.Dispatch.MAY_HAVE_EXECUTED, dispatched.dispatch());
        assertEquals(command.remoteRequestId(), dispatched.remoteRequestId());
        assertEquals(held.budgetReservationId(), dispatched.budgetReservationId());
        assertEquals(held.fencingToken(), dispatched.fencingToken());
        assertEquals(held.version() + 1, dispatched.version());
        assertEquals(dispatched, legacy.findAttempt(owner, invocationId, held.attemptId()).block(DEADLINE));
        var duplicate = new ExecutionCommands.Dispatch(ExecutionCommands.Guard.from(owner, invocation, dispatched), command.remoteRequestId());
        assertEquals(StoreOutcome.Code.INVALID_STATE, attempts.markGenerationDispatch(duplicate, transactions::requireWritable).block(DEADLINE).code());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aiReconciliationCommitsBudgetAndAuditOnlyWithCurrentAccountPermission(boolean generation) {
        var codec = new JacksonExecutionRecordCodec();
        var legacy = new MybatisExecutionPersistence(context.getBean(DataSource.class), codec, Schedulers.boundedElastic());
        var budgets = new R2dbcBudgetSettlementService(db, transactions, codec, new LocalExecutionEventNotifier());
        var clock = Clock.systemUTC();
        var rules = new RbacIdentityProvider(null, null, null, new PlatformIdentityProperties(true, 0L, List.of()), List::of, clock);
        var identity = new R2dbcRbacIdentityService(db, transactions, rules);
        var components = new StaticListableBeanFactory();
        var authorization = new R2dbcBudgetReviewAuthorization(db, transactions, identity, budgets, clock,
                new R2dbcCommandReceiptStore(db, transactions, new PlatformJson()), context.getBean(PublicOutboxStore.class),
                () -> UUID.randomUUID().toString());
        components.addBean("budgetReviewAuthorization", authorization);
        var store = new R2dbcReconciliationStore(db, transactions, codec, budgets, legacy, components.getBeanProvider(R2dbcBudgetReviewAuthorization.class));
        var current = transactions.required(() -> identity.requireCurrentActor(authentication(actorCreatedAt, "user:list"))).block(DEADLINE);
        var reviewer = ExecutionPrincipal.from(current.actor().principal(), ACTOR);
        var owner = new ExecutionOwner(RUN + "-reconcile-tenant", RUN + "-reconcile-space", RUN + "-reconcile-subject");
        var outsider = new ExecutionOwner(owner.tenantId(), owner.workspaceId(), RUN + "-reconcile-outsider");
        var principal = new ExecutionPrincipal(owner.subjectId(), ACTOR, ExecutionPrincipal.Kind.USER);
        var workspace = new Scope(owner.tenantId(), owner.workspaceId());
        String ownerKey = CanonicalJson.key(owner.tenantId(), owner.workspaceId(), owner.subjectId());
        String execution = RUN + "-reconcile-invocation";
        String invocationKey = CanonicalJson.key(execution);
        String attemptId = RUN + "-reconcile-attempt";
        String budgetRef = RUN + "-reconcile-budget";
        String accountKey = CanonicalJson.key(budgetRef);
        String reservationId = RUN + "-reconcile-reservation";
        String reservationKey = CanonicalJson.key(reservationId);
        var rate = new DefinitionRef("rate", RUN + "-reconciliation", "1");
        var cny = Currency.getInstance("CNY");
        var zero = new Money(BigDecimal.ZERO, cny);
        var quote = new Money(BigDecimal.ONE, cny);
        var now = db.sql("SELECT TIMESTAMPDIFF(MICROSECOND, '1970-01-01 00:00:00', UTC_TIMESTAMP(3)) DIV 1000")
                .mapValue(Long.class).one().map(Instant::ofEpochMilli).block(DEADLINE);
        var start = now.minusSeconds(40);
        var earliest = now.minusSeconds(15);
        var scope = new ExecutionContext(execution, RUN, new ExecutionAuthorization(principal, owner.tenantId(), owner.workspaceId(),
                Set.of("ai:invoke", "ai:budget:admin"), RUN), now.plusSeconds(600), null, budgetRef, RUN, RUN + "-reconcile-command");
        var capability = new DefinitionRef("capability", RUN, "1");
        var binding = new DefinitionRef("binding", RUN, "1");
        var options = new ExecutionOptions(scope.deadline(), 1, 4096, 0, 0);
        var request = generation
                ? new InvocationRequest<>(capability, binding, CapabilityDescriptor.Kind.GENERATION,
                new GenerationRequest(List.of(new ChatMessage("user", ChatMessage.Role.USER, List.of(new ChatMessage.Text("Recover invoice")),
                        List.of(), null)), new GenerationOptions(64, null, null, List.of()), List.of(), new GenerationRequest.TextOutput()), options, scope)
                : new InvocationRequest<>(capability, binding, CapabilityDescriptor.Kind.TOOL,
                new ToolInvocation(RUN, new DefinitionRef("tool", RUN, "1"), new StructuredValue.ObjectValue(Map.of())), options, scope);
        var unknown = new ExecutionError(generation ? "GENERATION_RESULT_UNKNOWN" : "TOOL_UNKNOWN", ExecutionError.Phase.DISPATCH, false, ExecutionError.SideEffect.POSSIBLE,
                ExecutionError.Certainty.UNKNOWN, RUN);
        var invocation = new Invocation(request, "a".repeat(64), null, generation ? RUN + "-input-snapshot" : null, null, Invocation.State.UNKNOWN, 2, attemptId,
                null, unknown, start, now.minusSeconds(20));
        var attempt = new Attempt(attemptId, execution, 1, RUN, 4, now.minusSeconds(25), 4, Attempt.State.UNKNOWN,
                Attempt.Dispatch.MAY_HAVE_EXECUTED, RUN + "-remote", reservationId, Usage.unknown(), unknown, start, invocation.updatedAt());
        var reservation = new BudgetReservation(reservationId, budgetRef, execution, attemptId, quote, rate,
                BudgetReservation.State.PENDING_RECONCILIATION, 1, start, start.plusSeconds(120));
        var account = new BudgetCommands.Account(budgetRef, owner, quote, quote, zero, rate, 1);
        var ref = BudgetAccountQueryService.accountRef(account);
        var reviewScope = new ExecutionContext(RUN + "-review", RUN, new ExecutionAuthorization(reviewer, workspace.tenantId(), workspace.workspaceId(),
                Set.of("ai:read", "ai:budget:admin"), RUN), clock.instant().plusSeconds(600), null, null, RUN, RUN + "-review-key");
        var json = new PlatformJson();
        String resourceKey = PlatformJson.resourceKey(ref);
        var handlingOwner = new ExecutionOwner(workspace.tenantId(), workspace.workspaceId(), reviewer.subjectId());
        var handlingAccount = new BudgetCommands.Account(RUN + "-handling-budget", handlingOwner, quote, zero, zero, rate, 0);
        var handlingRef = BudgetAccountQueryService.accountRef(handlingAccount);
        String handlingKey = PlatformJson.resourceKey(handlingRef);
        String handlingAccountKey = CanonicalJson.key(handlingAccount.budgetRef());
        var acl = new ResourceAccess(ref, new ResourceOwnership(ResourceOwnershipTypeEnum.WORKSPACE, workspace.tenantId(), workspace.workspaceId()),
                ResourceVisibilityEnum.EXPLICIT, 0);
        var handlingAcl = new ResourceAccess(handlingRef, acl.ownership(), ResourceVisibilityEnum.EXPLICIT, 0);
        var grant = new ResourceGrant(RUN + "-ai-reconcile-grant", ref,
                new GrantTarget.Subject(reviewer.subjectId(), new CommandScope(workspace.tenantId(), workspace.workspaceId()), 0),
                com.arte.core.constant.platform.PlatformActions.BUDGET_ACCOUNT_RECONCILE, GrantStateEnum.ACTIVE, null,
                GrantSourceEnum.MANAGEMENT, RUN, reviewer.subjectId(), now, 0);
        var handlingGrant = new ResourceGrant(RUN + "-handling-primary", handlingRef, grant.target(), grant.action(),
                GrantStateEnum.ACTIVE, null, GrantSourceEnum.MANAGEMENT, RUN, reviewer.subjectId(), now, 0);
        var duplicate = new ResourceGrant(RUN + "-handling-duplicate", handlingRef, grant.target(), grant.action(),
                GrantStateEnum.ACTIVE, null, GrantSourceEnum.MANAGEMENT, RUN + "-duplicate", reviewer.subjectId(), now, 0);
        var manager = new ResourceGrant(RUN + "-budget-acl-manager", ref, grant.target(),
                com.arte.core.constant.platform.PlatformActions.BUDGET_ACCOUNT_ASSIGN_RECONCILER,
                GrantStateEnum.ACTIVE, null, GrantSourceEnum.MANAGEMENT, RUN, reviewer.subjectId(), now, 0);
        var directPermission = db.sql("""
                SELECT COUNT(*) FROM arte_rbac_relation WHERE source = :actor AND binding_type = 'user_to_operation' AND target = 'ai:budget:admin'
                """).bind("actor", ACTOR).mapValue(Long.class).one().block(DEADLINE);
        Mono<Void> seedPermission = directPermission == 0 ? db.sql("""
                        INSERT INTO arte_rbac_relation (source, binding_type, target, create_time)
                        VALUES (:actor, 'user_to_operation', 'ai:budget:admin', CURRENT_TIMESTAMP)
                        """).bind("actor", ACTOR).then() : Mono.empty();
        try {
            db.sql("""
                            INSERT INTO arte_ai_invocation (id_key, owner_key, workspace_snapshot, next_attempt, next_fence,
                                next_sequence, retained_after, written_bytes) VALUES (:id, :owner, :snapshot, 1, 4, 0, 0, 0)
                            """).bind("id", invocationKey).bind("owner", ownerKey).bind("snapshot", codec.encode(invocation)).then()
                    .then(db.sql("""
                            INSERT INTO arte_ai_account (id_key, owner_key, workspace_snapshot) VALUES (:id, :owner, :snapshot)
                            """).bind("id", accountKey).bind("owner", ownerKey).bind("snapshot", codec.encode(account)).then())
                    .then(db.sql("""
                            INSERT INTO arte_ai_attempt (id_key, invocation_key, attempt_number, purpose, workspace_snapshot)
                            VALUES (:id, :invocation, 1, 'EXECUTE', :snapshot)
                            """).bind("id", CanonicalJson.key(attemptId)).bind("invocation", invocationKey)
                            .bind("snapshot", codec.encode(attempt)).then())
                    .then(db.sql("""
                            INSERT INTO arte_ai_reservation (id_key, account_key, invocation_key, attempt_key, workspace_snapshot)
                            VALUES (:id, :account, :invocation, :attempt, :snapshot)
                            """).bind("id", reservationKey).bind("account", accountKey).bind("invocation", invocationKey)
                            .bind("attempt", CanonicalJson.key(attemptId)).bind("snapshot", codec.encode(reservation)).then())
                    .thenMany(Flux.fromIterable(List.of(earliest.plusSeconds(10), earliest)).concatMap(at -> {
                        var hold = new BudgetSettlement(CanonicalJson.key(at.toString()), reservationId,
                                BudgetSettlement.State.PENDING_RECONCILIATION, attempt.usage(), null, at);
                        String snapshot = codec.encode(hold);
                        return db.sql("""
                                        INSERT INTO arte_ai_settlement (reservation_key, settlement_key, digest, workspace_snapshot,
                                            result_snapshot, evidence_kind) VALUES (:id, :key, :digest, :snapshot, :result, 'UNKNOWN_COST')
                                        """).bind("id", reservationKey).bind("key", CanonicalJson.key(hold.settlementKey()))
                                .bind("digest", CanonicalJson.sha256(snapshot)).bind("snapshot", snapshot).bind("result", codec.encode(reservation)).then();
                    })).then(seedRenameWorkspace(workspace, reviewer.subjectId(), json))
                    .then(scopeSql(workspace, "UPDATE arte_platform_workspace SET state = :state WHERE tenant_id = :tenant AND id = :workspace")
                            .bind("state", WorkspaceStateEnum.CLOSING.getValue()).then())
                    .then(scopeSql(workspace, """
                            INSERT INTO arte_platform_resource_access (resource_key, tenant_id, workspace_id, resource_type, resource_id, payload, acl_version)
                            VALUES (:key, :tenant, :workspace, :type, :resource, :payload, 0)
                            """).bind("key", resourceKey).bind("type", ref.type().value()).bind("resource", ref.resourceId()).bind("payload", json.write(acl)).then())
                    .then(db.sql("""
                            INSERT INTO arte_platform_resource_grant (id, resource_key, source_identity_digest, payload, version)
                            VALUES (:id, :key, :source, :payload, 0)
                            """).bind("id", grant.id()).bind("key", resourceKey).bind("source", PlatformJson.resourceGrantSourceKey(grant))
                            .bind("payload", json.write(grant)).then())
                    .then(seedPermission).block(DEADLINE);
            db.sql("""
                            INSERT INTO arte_ai_account (id_key, owner_key, workspace_snapshot) VALUES (:id, :owner, :snapshot)
                            """).bind("id", handlingAccountKey).bind("owner", CanonicalJson.key(workspace.tenantId(), workspace.workspaceId(), reviewer.subjectId()))
                    .bind("snapshot", codec.encode(handlingAccount)).then()
                    .then(scopeSql(workspace, """
                            INSERT INTO arte_platform_resource_access (resource_key, tenant_id, workspace_id, resource_type, resource_id, payload, acl_version)
                            VALUES (:key, :tenant, :workspace, :type, :resource, :payload, 0)
                            """).bind("key", handlingKey).bind("type", handlingRef.type().value()).bind("resource", handlingRef.resourceId())
                            .bind("payload", json.write(handlingAcl)).then())
                    .then(db.sql("""
                            INSERT INTO arte_platform_resource_grant (id, resource_key, source_identity_digest, payload, version)
                            VALUES (:id, :key, :source, :payload, 0)
                            """).bind("id", handlingGrant.id()).bind("key", handlingKey)
                            .bind("source", PlatformJson.resourceGrantSourceKey(handlingGrant)).bind("payload", json.write(handlingGrant)).then())
                    .block(DEADLINE);
            assertEquals("SELF_SERVICE", authorization.handling(handlingAccount, reviewScope, true).block(DEADLINE).status());
            var assigned = authorization.handling(handlingAccount, reviewScope, false).block(DEADLINE);
            assertEquals("ASSIGNED", assigned.status());
            assertEquals(reviewer.subjectId(), assigned.responsible().subjectId());
            assertNull(assigned.responsible().displayName());
            assertThrows(AccessDeniedException.class, () -> authorization.handling(account, reviewScope, true).block(DEADLINE));
            db.sql("""
                            INSERT INTO arte_platform_resource_grant (id, resource_key, source_identity_digest, payload, version)
                            VALUES (:id, :key, :source, :payload, 0)
                            """).bind("id", duplicate.id()).bind("key", handlingKey).bind("source", PlatformJson.resourceGrantSourceKey(duplicate))
                    .bind("payload", json.write(duplicate)).then().block(DEADLINE);
            assertEquals("UNASSIGNED", authorization.handling(handlingAccount, reviewScope, false).block(DEADLINE).status());
            var workspaceState = scopeSql(workspace, "UPDATE arte_platform_workspace SET state = :state WHERE tenant_id = :tenant AND id = :workspace");
            workspaceState.bind("state", WorkspaceStateEnum.ACTIVE.getValue()).then().block(DEADLINE);
            var managedController = new com.arte.app.web.controller.platform.ResourceAccessController(null, null, null, null, null, null,
                    components.getBeanProvider(R2dbcBudgetReviewAuthorization.class));
            var manageAuth = authentication(actorCreatedAt, "user:list");
            var httpTarget = new com.arte.app.web.platform.ResourceAccessPayload.Target(workspace, ref.type().value(), ref.resourceId());
            var getAccess = new com.arte.app.web.platform.ResourceAccessPayload.GetRequest(httpTarget);
            var locale = java.util.Locale.CHINA;
            assertEquals(PlatformErrorCodeEnum.ACCESS_DENIED, assertThrows(PlatformException.class, () ->
                    managedController.getResourceAccess(manageAuth, getAccess, locale).block(DEADLINE)).getCode());
            db.sql("""
                            INSERT INTO arte_platform_resource_grant (id, resource_key, source_identity_digest, payload, version)
                            VALUES (:id, :key, :source, :payload, 0)
                            """).bind("id", manager.id()).bind("key", resourceKey).bind("source", PlatformJson.resourceGrantSourceKey(manager))
                    .bind("payload", json.write(manager)).then().block(DEADLINE);
            assertEquals(ref, managedController.getResourceAccess(manageAuth, getAccess, locale).block(DEADLINE).getData().resource());
            var requestGrants = new com.arte.app.web.platform.ResourceAccessPayload.ListRequest(httpTarget, 1L, 1L);
            var pageGrants = managedController.listResourceGrants(manageAuth, requestGrants, locale).block(DEADLINE).getData();
            assertEquals(2L, pageGrants.total());
            assertEquals(1, pageGrants.records().size());
            var assignMeta = new CommandMeta(RUN + "-budget-assign-primary", RUN);
            var assign = new com.arte.core.pojo.access.ResourceAccessCommands.GrantResource(assignMeta, workspace, ref, 0,
                    new com.arte.core.pojo.access.GrantRecipient.Subject(reviewer.subjectId()), Set.of(grant.action()), null);
            assertEquals(PlatformErrorCodeEnum.ACCESS_DENIED, assertThrows(PlatformException.class, () -> authorization.grant(manageAuth,
                    new com.arte.core.pojo.access.ResourceAccessCommands.GrantResource(assignMeta, workspace, ref, 0,
                            new com.arte.core.pojo.access.GrantRecipient.Space(workspace), Set.of(grant.action()), null)).block(DEADLINE)).getCode());
            assertEquals("assignment rollback", assertThrows(IllegalStateException.class, () -> transactions.required(() ->
                    authorization.grant(manageAuth, assign).then(Mono.error(new IllegalStateException("assignment rollback"))))
                    .block(DEADLINE)).getMessage());
            assertEquals(0L, authorization.managedAccess(manageAuth, workspace, ref).block(DEADLINE).aclVersion());
            var assignedReceipt = authorization.grant(manageAuth, assign).block(DEADLINE);
            assertEquals(1L, assignedReceipt.resultVersion());
            String currentReviewerGrant = assignedReceipt.value().grants().getFirst().id();
            assertEquals(CommandDeliveryEnum.REPLAYED, authorization.grant(manageAuth, assign).block(DEADLINE).delivery());
            var updatedGrants = authorization.managedGrants(manageAuth, workspace, ref, new PageQuery(1, 10)).block(DEADLINE);
            assertEquals(3L, updatedGrants.total());
            assertTrue(updatedGrants.records().stream().anyMatch(saved -> saved.id().equals(grant.id()) && saved.state() == GrantStateEnum.REVOKED));
            assertEquals(List.of(currentReviewerGrant), updatedGrants.records().stream()
                    .filter(saved -> saved.action().equals(grant.action()) && saved.state() == GrantStateEnum.ACTIVE)
                    .map(com.arte.core.pojo.access.ResourceAccessViews.GrantView::id).toList());
            assertEquals(1L, countOrganizationRows("arte_platform_audit", "operation_id", assignedReceipt.operationId()));
            workspaceState.bind("state", WorkspaceStateEnum.CLOSING.getValue()).then().block(DEADLINE);
            var page = store.pendingReconciliations(owner, budgetRef, 1, 1).block(DEADLINE);
            assertEquals(legacy.pendingReconciliations(owner, budgetRef, 1, 1).block(DEADLINE), page);
            assertEquals(1L, page.total());
            assertEquals(earliest, page.records().getFirst().pendingSince());
            var later = store.pendingReconciliations(owner, budgetRef, 2, 1).block(DEADLINE);
            assertEquals(1L, later.total());
            assertTrue(later.records().isEmpty());
            assertThrows(RuntimeException.class, () -> store.pendingReconciliations(outsider, budgetRef, 1, 1).block(DEADLINE));
            assertThrows(IllegalArgumentException.class, () -> store.pendingReconciliations(owner, budgetRef, Long.MAX_VALUE, 100));

            String receiptKey = RUN + "-manual-bill";
            var confirm = new Reconciliation.Confirm(owner, reviewer, RUN, receiptKey, budgetRef, execution, invocation.version(),
                    reservationId, reservation.version(), quote, RUN + "-invoice", "Verified invoice", true);
            assertNull(store.reconciliationReceipt(owner, execution, receiptKey).block(DEADLINE));
            var readPermit = authorization.authorize(ref, reviewScope, false).block(DEADLINE);
            assertEquals(page, store.pendingReconciliations(readPermit, 1, 1).block(DEADLINE));
            assertEquals(StoreOutcome.Code.INVALID_STATE, store.confirmReconciliation(confirm, readPermit).block(DEADLINE).code());
            var permit = authorization.authorize(ref, reviewScope, true).block(DEADLINE);
            assertTrue(permit.allowsConfirmation());
            assertEquals(owner, permit.account().owner());
            var rollback = assertThrows(IllegalStateException.class, () -> transactions.required(() -> store.confirmReconciliation(confirm, permit)
                    .doOnNext(result -> assertEquals(StoreOutcome.Code.APPLIED, result.code()))
                    .then(Mono.error(new IllegalStateException("rollback account review")))).block(DEADLINE));
            assertEquals("rollback account review", rollback.getMessage());
            assertEquals(account, legacy.account(owner, budgetRef).block(DEADLINE));
            assertEquals(invocation, legacy.find(owner, execution).block(DEADLINE));
            assertEquals(0, countOrganizationRows("arte_platform_audit", "operation_id", execution));
            var settled = store.confirmReconciliation(confirm, permit).block(DEADLINE);
            assertEquals(StoreOutcome.Code.APPLIED, settled.code());
            assertEquals(reviewer, settled.value().reviewer());
            assertEquals(owner, settled.value().targetOwner());
            assertEquals(generation ? Invocation.State.FAILED : Invocation.State.UNKNOWN, settled.value().state());
            assertEquals(generation ? 5L : 4L, legacy.findAttempt(owner, execution, attemptId).block(DEADLINE).fencingToken());
            assertEquals(generation ? 2L : 1L, countOrganizationRows("arte_ai_event", "invocation_key", invocationKey));
            assertEquals(1, countOrganizationRows("arte_platform_audit", "operation_id", execution));
            assertEquals(settled.value(), legacy.reconciliationReceipt(owner, execution, receiptKey).block(DEADLINE));
            assertEquals(settled.value(), store.reconciliationReceipt(owner, execution, receiptKey).block(DEADLINE));
            assertEquals(settled.value(), store.reconciliationReceipt(permit, execution, receiptKey).block(DEADLINE));
            assertEquals(StoreOutcome.Code.REPLAYED, store.confirmReconciliation(confirm, permit).block(DEADLINE).code());
            assertNull(store.reconciliationReceipt(outsider, execution, receiptKey).block(DEADLINE));
            assertEquals(0L, store.pendingReconciliations(owner, budgetRef, 1, 1).block(DEADLINE).total());
            var revokeMeta = new CommandMeta(RUN + "-budget-remove-primary", RUN);
            var revoke = new com.arte.core.pojo.access.ResourceAccessCommands.RevokeGrant(revokeMeta, workspace, ref, currentReviewerGrant, 1, 0);
            assertEquals(PlatformErrorCodeEnum.SPACE_READ_ONLY, assertThrows(PlatformException.class, () ->
                    authorization.revoke(manageAuth, revoke).block(DEADLINE)).getCode());
            workspaceState.bind("state", WorkspaceStateEnum.ACTIVE.getValue()).then().block(DEADLINE);
            assertEquals("revoke assignment rollback", assertThrows(IllegalStateException.class, () -> transactions.required(() ->
                    authorization.revoke(manageAuth, revoke).then(Mono.error(new IllegalStateException("revoke assignment rollback"))))
                    .block(DEADLINE)).getMessage());
            assertTrue(authorization.authorize(ref, reviewScope, true).block(DEADLINE).allowsConfirmation());
            var revoked = authorization.revoke(manageAuth, revoke).block(DEADLINE);
            assertEquals(2L, revoked.resultVersion());
            assertEquals(CommandDeliveryEnum.REPLAYED, authorization.revoke(manageAuth, revoke).block(DEADLINE).delivery());
            assertEquals("budget-account:responsibility-revoked", db.sql("SELECT action FROM arte_platform_audit WHERE operation_id = :operation")
                    .bind("operation", revoked.operationId()).mapValue(String.class).one().block(DEADLINE));
            workspaceState.bind("state", WorkspaceStateEnum.CLOSING.getValue()).then().block(DEADLINE);
            assertThrows(AccessDeniedException.class, () -> authorization.authorize(ref, reviewScope, true).block(DEADLINE));
            assertThrows(AccessDeniedException.class, () -> store.confirmReconciliation(confirm, permit).block(DEADLINE));
            assertThrows(AccessDeniedException.class, () -> store.reconciliationReceipt(permit, execution, receiptKey).block(DEADLINE));
            assertEquals(1, countOrganizationRows("arte_platform_audit", "operation_id", execution));
        } finally {
            db.sql("DELETE FROM arte_ai_operation WHERE invocation_key = :id").bind("id", invocationKey).then()
                    .then(db.sql("DELETE FROM arte_ai_settlement WHERE reservation_key = :id").bind("id", reservationKey).then())
                    .then(db.sql("DELETE FROM arte_ai_reservation WHERE id_key = :id").bind("id", reservationKey).then())
                    .then(db.sql("DELETE FROM arte_ai_attempt WHERE invocation_key = :id").bind("id", invocationKey).then())
                    .then(db.sql("DELETE FROM arte_ai_outbox WHERE invocation_key = :id").bind("id", invocationKey).then())
                    .then(db.sql("DELETE FROM arte_ai_event WHERE invocation_key = :id").bind("id", invocationKey).then())
                    .then(db.sql("DELETE FROM arte_ai_invocation WHERE id_key = :id").bind("id", invocationKey).then())
                    .then(db.sql("DELETE FROM arte_ai_tool_price_guard WHERE rate_key = :key").bind("key", CanonicalJson.key(rate.toString())).then())
                    .then(db.sql("DELETE FROM arte_ai_account WHERE id_key = :id").bind("id", accountKey).then())
                    .then(db.sql("DELETE FROM arte_ai_account WHERE id_key = :id").bind("id", handlingAccountKey).then())
                    .then(db.sql("DELETE FROM arte_platform_audit WHERE tenant_id = :tenant").bind("tenant", workspace.tenantId()).then())
                    .then(db.sql("DELETE FROM arte_platform_command WHERE tenant_id = :tenant").bind("tenant", workspace.tenantId()).then())
                    .then(db.sql("DELETE FROM arte_platform_resource_grant WHERE resource_key = :key").bind("key", resourceKey).then())
                    .then(db.sql("DELETE FROM arte_platform_resource_grant WHERE resource_key = :key").bind("key", handlingKey).then())
                    .then(db.sql("DELETE FROM arte_platform_resource_access WHERE resource_key = :id").bind("id", resourceKey).then())
                    .then(db.sql("DELETE FROM arte_platform_resource_access WHERE resource_key = :id").bind("id", handlingKey).then())
                    .then(scopeSql(workspace, "DELETE FROM arte_platform_workspace_policy WHERE tenant_id = :tenant AND workspace_id = :workspace").then())
                    .then(scopeSql(workspace, "DELETE FROM arte_platform_workspace_member WHERE tenant_id = :tenant AND workspace_id = :workspace").then())
                    .then(scopeSql(workspace, "DELETE FROM arte_platform_workspace WHERE tenant_id = :tenant AND id = :workspace").then())
                    .then(db.sql("DELETE FROM arte_platform_tenant_policy WHERE tenant_id = :id").bind("id", workspace.tenantId()).then())
                    .then(db.sql("DELETE FROM arte_platform_tenant_member WHERE tenant_id = :id").bind("id", workspace.tenantId()).then())
                    .then(db.sql("DELETE FROM arte_platform_tenant WHERE id = :id").bind("id", workspace.tenantId()).then())
                    .then(directPermission == 0 ? db.sql("""
                            DELETE FROM arte_rbac_relation WHERE source = :actor AND binding_type = 'user_to_operation' AND target = 'ai:budget:admin'
                            """).bind("actor", ACTOR).then() : Mono.empty()).then(purgeEvents()).block(DEADLINE);
        }
    }

    @Test
    void aiBudgetSettlementPreservesUnknownHoldAndCommitsFinalRunLedgerAndOutboxTogether() {
        var codec = new JacksonExecutionRecordCodec();
        var legacy = new MybatisExecutionPersistence(context.getBean(DataSource.class), codec, Schedulers.boundedElastic());
        var notifier = new LocalExecutionEventNotifier();
        var settlements = new R2dbcBudgetSettlementService(db, transactions, codec, notifier);
        var owner = new ExecutionOwner(RUN + "-bill-tenant", RUN + "-bill-space", RUN + "-bill-subject");
        String ownerKey = CanonicalJson.key(owner.tenantId(), owner.workspaceId(), owner.subjectId());
        String execution = RUN + "-bill-execution";
        String attempt = RUN + "-bill-attempt";
        String budget = RUN + "-bill-account";
        String reservation = RUN + "-bill-reservation";
        String run = RUN + "-bill-run";
        String runKey = CanonicalJson.key(run);
        String invocationKey = CanonicalJson.key(execution);
        String reservationKey = CanonicalJson.key(reservation);
        var rate = new DefinitionRef("rate", RUN + "-bill-rate", "1");
        var currency = Currency.getInstance("CNY");
        var zero = new Money(BigDecimal.ZERO, currency);
        var cap = new Money(BigDecimal.TEN, currency);
        var quote = new Money(BigDecimal.ONE, currency);
        var charge = new Money(BigDecimal.valueOf(2), currency);
        var now = Instant.now().truncatedTo(ChronoUnit.MILLIS);
        var executionContext = new ExecutionContext(execution, RUN,
                new ExecutionAuthorization(new ExecutionPrincipal(owner.subjectId(), ACTOR, ExecutionPrincipal.Kind.USER),
                        owner.tenantId(), owner.workspaceId(), Set.of("ai:read"), RUN),
                now.plusSeconds(90), run, budget, RUN, RUN + "-bill-operation");
        var request = new InvocationRequest<>(new DefinitionRef("capability", RUN, "1"),
                new DefinitionRef("binding", RUN, "1"), CapabilityDescriptor.Kind.TOOL,
                new ToolInvocation(RUN, new DefinitionRef("tool", RUN, "1"), new StructuredValue.ObjectValue(Map.of())),
                new ExecutionOptions(executionContext.deadline(), 1, 4096, 0, 0), executionContext);
        var invocation = new Invocation(request, "1".repeat(64), null, null, null, Invocation.State.RUNNING, 1, attempt, null, null, now, now);
        var account = new BudgetCommands.Account(budget, owner, cap, quote, zero, rate, 0);
        var held = new BudgetReservation(reservation, budget, execution, attempt, quote, rate, BudgetReservation.State.RESERVED, 0,
                now, now.plusSeconds(300));
        String runBudget = codec.encode(new ToolChatBudget(run, cap, zero, quote, false, 0));
        String allocation = codec.encode(new ToolChatBudgetAllocation(run, execution, attempt, 1, "TOOL", budget, rate, reservation,
                quote, BudgetReservation.State.RESERVED, null, 0));
        var wakeups = new AtomicInteger();
        var subscription = notifier.wakeups().skip(1).subscribe(ignored -> wakeups.incrementAndGet());
        Duration deadline = Duration.ofSeconds(45);
        try {
            db.sql("""
                            INSERT INTO arte_ai_invocation (id_key, owner_key, workspace_snapshot, next_attempt, next_fence,
                                next_sequence, retained_after, written_bytes) VALUES (:id, :owner, :snapshot, 1, 1, 0, 0, 0)
                            """).bind("id", invocationKey).bind("owner", ownerKey).bind("snapshot", codec.encode(invocation)).then()
                    .then(db.sql("INSERT INTO arte_ai_account (id_key, owner_key, workspace_snapshot) VALUES (:id, :owner, :snapshot)")
                            .bind("id", CanonicalJson.key(budget)).bind("owner", ownerKey).bind("snapshot", codec.encode(account)).then())
                    .then(db.sql("""
                            INSERT INTO arte_ai_reservation (id_key, account_key, invocation_key, attempt_key, workspace_snapshot)
                            VALUES (:id, :account, :invocation, :attempt, :snapshot)
                            """).bind("id", reservationKey).bind("account", CanonicalJson.key(budget)).bind("invocation", invocationKey)
                            .bind("attempt", CanonicalJson.key(attempt)).bind("snapshot", codec.encode(held)).then())
                    .then(db.sql("""
                            INSERT INTO arte_ai_tool_chat_run (run_key, owner_key, idempotency_key, submission_digest,
                                input_digest, input_snapshot, state_digest, state_snapshot, version, deadline)
                            VALUES (:id, :owner, :id, :id, :id, '{}', :id, '{}', 0, :deadline)
                            """).bind("id", runKey).bind("owner", ownerKey).bind("deadline", now.plusSeconds(90).toEpochMilli()).then())
                    .then(db.sql("""
                            INSERT INTO arte_ai_tool_chat_budget (run_key, currency, version, digest, snapshot)
                            VALUES (:run, 'CNY', 0, :digest, :snapshot)
                            """).bind("run", runKey).bind("digest", CanonicalJson.sha256(runBudget)).bind("snapshot", runBudget).then())
                    .then(db.sql("""
                            INSERT INTO arte_ai_tool_chat_budget_allocation (run_key, invocation_key, attempt_key, attempt_number,
                                charge_kind, reservation_key, digest, snapshot)
                            VALUES (:run, :invocation, :attempt, 1, 'TOOL', :reservation, :digest, :snapshot)
                            """).bind("run", runKey).bind("invocation", invocationKey).bind("attempt", CanonicalJson.key(attempt))
                            .bind("reservation", reservationKey).bind("digest", CanonicalJson.sha256(allocation)).bind("snapshot", allocation).then())
                    .block(deadline);
            var unsafeRelease = new BudgetSettlement("unsafe-release", reservation, BudgetSettlement.State.RELEASED, Usage.unknown(), zero, now);
            assertEquals(StoreOutcome.Code.RECONCILIATION_REQUIRED,
                    settlements.settle(new BudgetCommands.Settle(owner, 0, unsafeRelease, BudgetCommands.Evidence.PROVEN_NOT_DISPATCHED,
                            "no-evidence")).block(deadline).code());
            var unknown = new BudgetSettlement("unknown", reservation, BudgetSettlement.State.PENDING_RECONCILIATION, Usage.unknown(), null, now);
            var command = new BudgetCommands.Settle(owner, 0, unknown, BudgetCommands.Evidence.UNKNOWN_COST, null);
            var pending = Mono.zip(settlements.settle(command), settlements.settle(command)).block(deadline);
            assertEquals(Set.of(StoreOutcome.Code.APPLIED, StoreOutcome.Code.REPLAYED), Set.of(pending.getT1().code(), pending.getT2().code()));
            assertEquals(BudgetReservation.State.PENDING_RECONCILIATION, pending.getT1().value().state());
            assertEquals(account, legacy.account(owner, budget).block(deadline));
            assertEquals(account, settlements.account(owner, budget).block(deadline));
            assertEquals(pending.getT1().value(), settlements.reservation(owner, reservation).block(deadline));
            assertNull(settlements.finalSettlement(owner, reservation).block(deadline));
            var outsider = new ExecutionOwner(owner.tenantId(), owner.workspaceId(), RUN + "-other-owner");
            assertNull(settlements.account(outsider, budget).block(deadline));
            assertNull(settlements.reservation(outsider, reservation).block(deadline));
            assertEquals(1, wakeups.get());

            var finalBill = new BudgetSettlement("final", reservation, BudgetSettlement.State.SETTLED, Usage.unknown(), charge, now.plusSeconds(1));
            var finalCommand = new BudgetCommands.Settle(owner, 1, finalBill, BudgetCommands.Evidence.PROVIDER_BILL, "verified-bill");
            assertThrows(IllegalStateException.class, () -> transactions.required(() -> settlements.settle(finalCommand)
                    .doOnNext(outcome -> assertEquals(StoreOutcome.Code.APPLIED, outcome.code()))
                    .then(settlements.finalSettlement(owner, reservation))
                    .switchIfEmpty(Mono.error(new AssertionError("Expected to read the settlement in its own transaction")))
                    .doOnNext(value -> assertEquals(finalBill, value))
                    .then(Mono.error(new IllegalStateException("rollback settlement fixture")))).block(deadline));
            assertEquals(account, legacy.account(owner, budget).block(deadline));
            assertEquals(1, wakeups.get());
            assertNull(legacy.finalSettlement(owner, reservation).block(deadline));
            assertEquals(StoreOutcome.Code.APPLIED, settlements.settle(finalCommand).block(deadline).code());
            assertEquals(StoreOutcome.Code.REPLAYED, settlements.settle(finalCommand).block(deadline).code());
            assertEquals(2, wakeups.get());
            var updated = legacy.account(owner, budget).block(deadline);
            assertEquals(zero, updated.held());
            assertEquals(charge, updated.charged());
            assertEquals(finalBill, legacy.finalSettlement(owner, reservation).block(deadline));
            assertEquals(updated, settlements.account(owner, budget).block(deadline));
            assertEquals(finalBill, settlements.finalSettlement(owner, reservation).block(deadline));
            assertNull(settlements.finalSettlement(outsider, reservation).block(deadline));
            assertEquals(2L, countOrganizationRows("arte_ai_event", "invocation_key", invocationKey));
            assertEquals(2L, countOrganizationRows("arte_ai_outbox", "invocation_key", invocationKey));
            assertEquals(2L, countOrganizationRows("arte_ai_settlement", "reservation_key", reservationKey));
            assertTrue(legacy.toolPriceBlocked(rate).block(deadline));
            var updatedRun = db.sql("SELECT snapshot FROM arte_ai_tool_chat_budget WHERE run_key = :run AND currency = 'CNY'")
                    .bind("run", runKey).mapValue(String.class).one().map(bytes -> codec.decode(bytes, ToolChatBudget.class)).block(deadline);
            assertEquals(new ToolChatBudget(run, cap, charge, zero, true, 1), updatedRun);
            var updatedAllocation = db.sql("SELECT snapshot FROM arte_ai_tool_chat_budget_allocation WHERE reservation_key = :id")
                    .bind("id", reservationKey).mapValue(String.class).one().map(bytes -> codec.decode(bytes, ToolChatBudgetAllocation.class)).block(deadline);
            assertEquals(BudgetReservation.State.SETTLED, updatedAllocation.state());
            assertEquals(2L, updatedAllocation.version());
            assertEquals(charge, updatedAllocation.charge());
        } finally {
            subscription.dispose();
            db.sql("DELETE FROM arte_ai_tool_chat_budget_allocation WHERE reservation_key = :id").bind("id", reservationKey).then()
                    .then(db.sql("DELETE FROM arte_ai_tool_chat_budget WHERE run_key = :id").bind("id", runKey).then())
                    .then(db.sql("DELETE FROM arte_ai_tool_chat_run WHERE run_key = :id").bind("id", runKey).then())
                    .then(db.sql("DELETE FROM arte_ai_settlement WHERE reservation_key = :id").bind("id", reservationKey).then())
                    .then(db.sql("DELETE FROM arte_ai_reservation WHERE id_key = :id").bind("id", reservationKey).then())
                    .then(db.sql("DELETE FROM arte_ai_tool_price_guard WHERE rate_key = :id").bind("id", CanonicalJson.key(rate.toString())).then())
                    .then(db.sql("DELETE FROM arte_ai_outbox WHERE invocation_key = :id").bind("id", invocationKey).then())
                    .then(db.sql("DELETE FROM arte_ai_event WHERE invocation_key = :id").bind("id", invocationKey).then())
                    .then(db.sql("DELETE FROM arte_ai_invocation WHERE id_key = :id").bind("id", invocationKey).then())
                    .then(db.sql("DELETE FROM arte_ai_account WHERE id_key = :id").bind("id", CanonicalJson.key(budget)).then()).block(deadline);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"free", "paid", "insufficient"})
    void aiStandaloneToolPreparationCommitsAttemptBudgetAndSendMarkerAtomically(String scenario) {
        verifyToolPreparation(scenario);
    }

    @ParameterizedTest
    @ValueSource(strings = {"run-paid", "run-limited"})
    void aiRunToolPreparationChecksCancellationAndSharesRunCurrencyHold(String scenario) {
        verifyToolPreparation(scenario);
    }

    private void verifyToolPreparation(String scenario) {
        var codec = new JacksonExecutionRecordCodec();
        var legacy = new MybatisExecutionPersistence(context.getBean(DataSource.class), codec, Schedulers.boundedElastic());
        var properties = newAiExecutionProperties();
        var notifier = new LocalExecutionEventNotifier();
        var budgets = new R2dbcBudgetSettlementService(db, transactions, codec, notifier);
        var nativeOutbox = new R2dbcExecutionOutboxStore(db, transactions, budgets, properties);
        var service = new R2dbcToolDispatchPreparation(db, transactions, codec, nativeOutbox, budgets, properties);
        String suffix = RUN + "-prepare-" + scenario;
        var owner = new ExecutionOwner(suffix + "-tenant", suffix + "-space", suffix + "-subject");
        String ownerKey = CanonicalJson.key(owner.tenantId(), owner.workspaceId(), owner.subjectId());
        boolean runChild = scenario.startsWith("run-");
        String runId = runChild ? suffix + "-parent" : null;
        boolean free = scenario.equals("free");
        boolean ready = !scenario.equals("insufficient") && !scenario.equals("run-limited");
        String budgetRef = free ? null : suffix + "-budget";
        var rate = new DefinitionRef("rate", suffix, "1");
        var cny = Currency.getInstance("CNY");
        var zero = new Money(BigDecimal.ZERO, cny);
        var quote = new Money(new BigDecimal("0.25"), cny);
        var now = db.sql("SELECT TIMESTAMPDIFF(MICROSECOND, '1970-01-01 00:00:00', UTC_TIMESTAMP(3)) DIV 1000")
                .mapValue(Long.class).one().map(Instant::ofEpochMilli).block(DEADLINE);
        var local = new LocalTextTools(Clock.systemUTC());
        var originalPolicy = local.revision().tool().defaultPolicy();
        var policy = new ToolExecutionPolicy(Duration.ofMinutes(10), originalPolicy.maxAttempts(), originalPolicy.retryBackoff(),
                originalPolicy.maxInputBytes(), originalPolicy.maxOutputBytes(), originalPolicy.approvalMode());
        var revision = PlatformToolBillingIntegrationTest.Contract.fixtureRevision(local, free ? null : new ToolPrice(rate, quote), policy);
        var tool = revision.tool();
        var args = new StructuredValue.ObjectValue(Map.of("text", new StructuredValue.StringValue("arte")));
        var step = runChild ? ToolChatStep.planned(runId, new ToolChatStep.Plan(0,
                new ToolChatStep.Tool(new ToolCall(suffix + "-call", tool.definition(), args))), now) : null;
        String execution = runChild ? step.childExecutionId() : suffix + "-execution";
        String invocationKey = CanonicalJson.key(execution);
        String attemptId = suffix + "-attempt";
        String messageId = CanonicalJson.key(execution, "DISPATCH", "0");
        String reservationId = CanonicalJson.key(attemptId, "reservation");
        var scope = new ExecutionContext(execution, suffix,
                new ExecutionAuthorization(new ExecutionPrincipal(owner.subjectId(), ACTOR, ExecutionPrincipal.Kind.USER),
                        owner.tenantId(), owner.workspaceId(), Set.of("ai:invoke", "ai:read"), suffix),
                now.plus(policy.timeout()), runId, budgetRef, suffix, runChild ? step.operationKey() : suffix + "-operation");
        var config = tool.defaultConfiguration();
        var binding = new ToolBindingResolution(new DefinitionRef("binding", suffix, "p1-" + "a".repeat(64)),
                new DefinitionRef("binding", suffix, "r1"), owner, revision, "b".repeat(64), config,
                ToolCatalogDigests.configuration(config), policy, Set.of(), Map.of());
        var input = new ToolAdmissionInput(suffix, args, null, null, null, budgetRef);
        String callId = runChild ? ((ToolChatStep.Tool) step.input()).call().callId()
                : ToolAdmissionDigests.callId(owner, input.bindingId(), scope.idempotencyKey());
        var request = new InvocationRequest<>(tool.capability(), binding.definition(), CapabilityDescriptor.Kind.TOOL,
                new ToolInvocation(callId, tool.definition(), args),
                new ExecutionOptions(scope.deadline(), 1, 1024, 0, 0, policy.timeout()), scope);
        var snapshot = new ToolExecutionSnapshot(input, request, binding, policy, local.definitions().schemas(), now);
        var accepted = new Invocation(request, snapshot.requestDigest(), null, null, null, Invocation.State.ACCEPTED, 0, null,
                null, null, now, now);
        var claim = new OutboxMessage(messageId, execution, owner, OutboxMessage.Kind.DISPATCH, 0,
                suffix + "-worker", 2, now.plusSeconds(600));
        var expected = new ExecutionCommands.Version(owner, execution, 0);
        DispatchPreparationStore.BillingPlan plan = free ? new DispatchPreparationStore.Free()
                : new DispatchPreparationStore.Charge(quote, rate, Duration.ofMinutes(5));
        var command = new DispatchPreparationStore.Command(expected, claim, attemptId, Duration.ofSeconds(60), plan);
        var wakeups = new AtomicInteger();
        var registration = notifier.wakeups().skip(1).subscribe(ignored -> wakeups.incrementAndGet());
        try {
            String encoded = codec.encode(snapshot);
            Mono<Void> seedAccount = free ? Mono.empty() : db.sql("""
                            INSERT INTO arte_ai_account(id_key, owner_key, workspace_snapshot) VALUES (:id, :owner, :data)
                            """).bind("id", CanonicalJson.key(budgetRef)).bind("owner", ownerKey)
                    .bind("data", codec.encode(new BudgetCommands.Account(budgetRef, owner, ready || runChild ? quote : zero, zero, zero, rate, 0))).then();
            db.sql("""
                            INSERT INTO arte_ai_invocation (id_key, owner_key, workspace_snapshot, next_attempt, next_fence,
                                next_sequence, retained_after, written_bytes) VALUES (:id, :owner, :data, 0, 0, 0, 0, 0)
                            """).bind("id", invocationKey).bind("owner", ownerKey).bind("data", codec.encode(accepted)).then()
                    .then(seedAiOutboxNotification(owner, execution, messageId, OutboxMessage.Kind.DISPATCH))
                    .then(db.sql("UPDATE arte_ai_outbox SET worker_id = :worker, token = :token, lease_until = :lease WHERE message_key = :id")
                            .bind("worker", claim.workerId()).bind("token", claim.fencingToken())
                            .bind("lease", claim.leaseExpiresAt().toEpochMilli()).bind("id", messageId).then())
                    .then(db.sql("""
                            INSERT INTO arte_ai_tool_execution_snapshot (invocation_key, owner_key, binding_key, idempotency_key,
                                submission_digest, request_digest, payload_digest, snapshot)
                            VALUES (:id, :owner, :binding, :operation, :submission, :request, :digest, :snapshot)
                            """).bind("id", invocationKey).bind("owner", ownerKey).bind("binding", CanonicalJson.key(snapshot.input().bindingId()))
                            .bind("operation", CanonicalJson.key(scope.idempotencyKey())).bind("submission", snapshot.submissionDigest())
                            .bind("request", snapshot.requestDigest()).bind("digest", CanonicalJson.sha256(encoded)).bind("snapshot", encoded).then())
                    .then(seedAccount).block(DEADLINE);
            if (runChild) {
                seedToolRun(codec, snapshot, step, ready ? quote : zero, now).block(DEADLINE);
                String runKey = CanonicalJson.key(runId);
                db.sql("""
                        INSERT INTO arte_ai_tool_chat_run_command (run_key, command_key, request_digest, payload_digest, snapshot)
                        VALUES (:key, :cancel, :key, :key, '{}')
                        """).bind("key", runKey).bind("cancel", ToolChatCommands.CANCEL_MARKER).then().block(DEADLINE);
                assertEquals(StoreOutcome.Code.INVALID_STATE, service.prepareDispatch(command).block(DEADLINE).code());
                assertEquals(0L, countOrganizationRows("arte_ai_attempt", "invocation_key", invocationKey));
                db.sql("DELETE FROM arte_ai_tool_chat_run_command WHERE run_key = :key")
                        .bind("key", runKey).then().block(DEADLINE);
            }
            var stale = new OutboxMessage(messageId, execution, owner, claim.kind(), 0, claim.workerId(), 1, claim.leaseExpiresAt());
            assertEquals(StoreOutcome.Code.LEASE_LOST, service.prepareDispatch(new DispatchPreparationStore.Command(expected, stale,
                    attemptId, command.attemptLease(), plan)).block(DEADLINE).code());
            var rolledBack = assertThrows(IllegalStateException.class, () -> transactions.required(() -> service.prepareDispatch(command)
                    .doOnNext(result -> {
                        assertEquals(StoreOutcome.Code.APPLIED, result.code());
                        assertEquals(ready, result.value().ready());
                    }).then(Mono.error(new IllegalStateException("rollback tool preparation")))).block(DEADLINE));
            assertEquals("rollback tool preparation", rolledBack.getMessage());
            assertEquals(accepted, legacy.find(owner, execution).block(DEADLINE));
            assertEquals(0L, countOrganizationRows("arte_ai_event", "invocation_key", invocationKey));
            assertEquals(0L, countOrganizationRows("arte_ai_reservation", "invocation_key", invocationKey));
            assertEquals(0, wakeups.get());

            var result = service.prepareDispatch(command).block(DEADLINE);
            assertEquals(StoreOutcome.Code.APPLIED, result.code());
            var prepared = result.value();
            assertEquals(ready, prepared.ready());
            assertEquals(plan.mode(), prepared.billingMode());
            assertEquals(ready ? Attempt.Dispatch.MAY_HAVE_EXECUTED : Attempt.Dispatch.NOT_STARTED, prepared.attempt().dispatch());
            assertEquals(prepared.invocation(), legacy.find(owner, execution).block(DEADLINE));
            assertEquals(prepared.attempt(), legacy.findAttempt(owner, execution, attemptId).block(DEADLINE));
            assertEquals(StoreOutcome.Code.VERSION_CONFLICT, service.prepareDispatch(command).block(DEADLINE).code());
            int committedEvents = !free && ready ? 2 : 1;
            assertEquals(committedEvents, countOrganizationRows("arte_ai_event", "invocation_key", invocationKey));
            assertEquals(committedEvents + 1, countOrganizationRows("arte_ai_outbox", "invocation_key", invocationKey));
            assertEquals(committedEvents, wakeups.get());
            if (!free) {
                assertEquals(ready ? quote : zero, legacy.account(owner, budgetRef).block(DEADLINE).held());
                assertEquals(ready ? reservationId : null, prepared.attempt().budgetReservationId());
            }
            if (runChild) {
                var balances = db.sql("SELECT snapshot FROM arte_ai_tool_chat_budget WHERE run_key = :id ORDER BY currency")
                        .bind("id", CanonicalJson.key(runId)).mapValue(String.class).all()
                        .map(encodedBalance -> codec.decode(encodedBalance, ToolChatBudget.class)).collectList().block(DEADLINE);
                assertEquals(2, balances.size());
                assertEquals(ready ? quote : zero, balances.getFirst().held());
                assertEquals(ready ? 1 : 0, balances.getFirst().version());
                assertEquals(0L, balances.getLast().version());
                var allocation = db.sql("SELECT snapshot FROM arte_ai_tool_chat_budget_allocation WHERE reservation_key = :id")
                        .bind("id", CanonicalJson.key(reservationId)).mapValue(String.class).one()
                        .map(encodedAllocation -> codec.decode(encodedAllocation, ToolChatBudgetAllocation.class)).block(DEADLINE);
                if (ready) {
                    assertEquals(execution, allocation.invocationId());
                    assertEquals("TOOL", allocation.chargeKind());
                    assertEquals(quote, allocation.quote());
                } else {
                    assertNull(allocation);
                }
            }
        } finally {
            registration.dispose();
            Mono<Void> clearBudget = free ? Mono.empty() : db.sql("DELETE FROM arte_ai_account WHERE id_key = :id")
                    .bind("id", CanonicalJson.key(budgetRef)).then();
            (runChild ? clearToolRun(runId) : Mono.<Void>empty())
                    .then(db.sql("DELETE FROM arte_ai_tool_execution_snapshot WHERE invocation_key = :id").bind("id", invocationKey).then())
                    .then(db.sql("DELETE FROM arte_ai_reservation WHERE invocation_key = :id").bind("id", invocationKey).then())
                    .then(db.sql("DELETE FROM arte_ai_attempt WHERE invocation_key = :id").bind("id", invocationKey).then())
                    .then(db.sql("DELETE FROM arte_ai_event WHERE invocation_key = :id").bind("id", invocationKey).then())
                    .then(db.sql("DELETE FROM arte_ai_outbox WHERE invocation_key = :id").bind("id", invocationKey).then())
                    .then(db.sql("DELETE FROM arte_ai_invocation WHERE id_key = :id").bind("id", invocationKey).then())
                    .then(db.sql("DELETE FROM arte_ai_tool_price_guard WHERE rate_key = :key").bind("key", CanonicalJson.key(rate.toString())).then())
                    .then(db.sql("DELETE FROM arte_ai_lock WHERE lock_key IN (:keys)").bind("keys", List.of(
                            CanonicalJson.key("reservation-id", reservationId), CanonicalJson.key("attempt-id", attemptId))).then())
                    .then(clearBudget).block(DEADLINE);
        }
    }

    private Mono<Void> seedToolRun(JacksonExecutionRecordCodec codec, ToolExecutionSnapshot child,
                                   ToolChatStep step, Money limit, Instant now) {
        var parent = new ExecutionContext(step.runId(), child.request().context().traceId(), child.request().context().authorization(),
                child.request().context().deadline(), null, null, child.request().context().releaseRef(), step.runId());
        var owner = child.binding().owner();
        var tool = child.binding().tool().tool();
        var capability = new CapabilityDescriptor(new DefinitionRef("capability", "fixture-generation", "1"),
                CapabilityDescriptor.Kind.GENERATION, new DefinitionRef("schema", "generation-request", "1"),
                new DefinitionRef("schema", "model-result", "1"),
                Set.of(CapabilityDescriptor.Feature.TEXT_INPUT, CapabilityDescriptor.Feature.STREAMING, CapabilityDescriptor.Feature.TOOL_CALLS),
                CapabilityDescriptor.SideEffect.READ_ONLY, CapabilityDescriptor.Availability.EXECUTABLE);
        var model = new ResolvedBinding(new DefinitionRef("binding", "fixture-generation", "1"), capability,
                new DefinitionRef("connection", "fixture-generation", "1"), "fixture", 8192L, new DefinitionRef("rate", "fixture-generation", "1"));
        var schema = child.schemas().stream().filter(value -> value.definition().equals(tool.inputSchema())).findFirst().orElseThrow();
        var tools = new ToolSetSnapshot(owner, List.of(new ToolSetSnapshot.Entry("tool_0", child.binding(), child.policy(), schema)));
        var initial = new ContextSnapshot(step.runId() + "-context", null, model.definition(), List.of(new ChatMessage("user", ChatMessage.Role.USER,
                List.of(new ChatMessage.Text("Tool input")), List.of(), null)), List.of(), new ContextBudget(8192, 4096, 1024, 1024),
                10, true, "fixture", List.of(), "0".repeat(64), now, parent.deadline());
        var usd = new Money(BigDecimal.ONE, Currency.getInstance("USD"));
        var zero = new Money(BigDecimal.ZERO, limit.currency());
        var plan = new ToolChatBudgetPlan(List.of(limit, usd), List.of(
                new ToolChatBudgetPlan.Selection(model.definition(), model.capability().definition(), CapabilityDescriptor.Kind.GENERATION,
                        DispatchPreparationStore.BillingMode.CHARGE, "fixture-generation-budget", model.rate(),
                        new ToolChatBudgetPlan.ModelPrice(zero, zero)),
                new ToolChatBudgetPlan.Selection(child.binding().definition(), tool.capability(), CapabilityDescriptor.Kind.TOOL,
                        DispatchPreparationStore.BillingMode.CHARGE, child.input().budgetRef(), tool.price().rate(), null, tool.price())));
        var input = new ToolChatRunSnapshot(parent, initial, model, new GenerationOptions(128, null, null, List.of()), tools,
                new ToolChatRunSnapshot.Limits(Duration.between(now, parent.deadline()), 3, 5, 1), now, plan);
        var run = new ToolChatRun(parent.executionId(), owner, ToolChatRun.State.WAITING_TOOL, 1,
                new ToolChatRun.Checkpoint(0, ToolChatRun.Phase.WAITING_TOOLS, List.of(step.childExecutionId())), 1, 0, null, null, now, now);
        String key = CanonicalJson.key(run.runId());
        String inputJson = codec.encode(input);
        String runJson = codec.encode(run);
        String stepJson = codec.encode(step);
        return db.sql("""
                        INSERT INTO arte_ai_tool_chat_run (run_key, owner_key, idempotency_key, submission_digest,
                            input_digest, input_snapshot, state_digest, state_snapshot, version, deadline)
                        VALUES (:id, :owner, :id, :submission, :inputDigest, :input, :stateDigest, :state, :version, :deadline)
                        """).bind("id", key).bind("owner", CanonicalJson.key(owner.tenantId(), owner.workspaceId(), owner.subjectId()))
                .bind("submission", ToolChatRunDigests.submission(input)).bind("inputDigest", CanonicalJson.sha256(inputJson)).bind("input", inputJson)
                .bind("stateDigest", CanonicalJson.sha256(runJson)).bind("state", runJson).bind("version", run.version())
                .bind("deadline", parent.deadline().toEpochMilli()).then()
                .then(db.sql("""
                        INSERT INTO arte_ai_tool_chat_run_step (child_key, run_key, payload_digest, snapshot)
                        VALUES (:child, :run, :digest, :snapshot)
                        """).bind("child", CanonicalJson.key(step.childExecutionId())).bind("run", key)
                        .bind("digest", CanonicalJson.sha256(stepJson)).bind("snapshot", stepJson).then())
                .thenMany(Flux.fromIterable(plan.limits()).concatMap(value -> {
                    var empty = new Money(BigDecimal.ZERO, value.currency());
                    String balance = codec.encode(new ToolChatBudget(run.runId(), value, empty, empty, false, 0));
                    return db.sql("""
                            INSERT INTO arte_ai_tool_chat_budget (run_key, currency, version, digest, snapshot)
                            VALUES (:run, :currency, 0, :digest, :snapshot)
                            """).bind("run", key).bind("currency", value.currency().getCurrencyCode())
                            .bind("digest", CanonicalJson.sha256(balance)).bind("snapshot", balance).then();
                })).then();
    }

    private Mono<Void> clearToolRun(String runId) {
        String key = CanonicalJson.key(runId);
        return db.sql("DELETE FROM arte_ai_tool_chat_budget_allocation WHERE run_key = :id").bind("id", key).then()
                .then(db.sql("DELETE FROM arte_ai_tool_chat_run_step WHERE run_key = :id").bind("id", key).then())
                .then(db.sql("DELETE FROM arte_ai_tool_chat_run_command WHERE run_key = :id").bind("id", key).then())
                .then(db.sql("DELETE FROM arte_ai_tool_chat_budget WHERE run_key = :id").bind("id", key).then())
                .then(db.sql("DELETE FROM arte_ai_tool_chat_run WHERE run_key = :id").bind("id", key).then());
    }

    @Test
    void aiEventOutboxSharesClaimFencingWithJdbcAndCommitsOnlyValidAcknowledgments() {
        var legacy = new MybatisExecutionPersistence(context.getBean(DataSource.class),
                new JacksonExecutionRecordCodec(), Schedulers.boundedElastic());
        var nativeOutbox = aiOutbox(newAiExecutionProperties());
        var owner = new ExecutionOwner(RUN + "-event-tenant", RUN + "-event-workspace", RUN + "-event-subject");
        String execution = RUN + "-event-execution";
        String eventKey = CanonicalJson.key(execution, "EVENT", "1");
        String runKey = CanonicalJson.key(execution, "RUN_EVENT", "1");
        Duration lease = Duration.ofSeconds(30);
        assertEquals(0L, db.sql("""
                SELECT COUNT(*) FROM arte_ai_outbox WHERE kind IN ('EVENT', 'RUN_EVENT') AND delivered = 0
                  AND lease_until <= TIMESTAMPDIFF(MICROSECOND, '1970-01-01 00:00:00', UTC_TIMESTAMP(3)) DIV 1000
                """).mapValue(Long.class).one().block(DEADLINE), "Use an isolated AI Outbox with no unrelated pending messages");
        try {
            seedAiOutboxNotification(owner, execution, eventKey, OutboxMessage.Kind.EVENT)
                    .then(seedAiOutboxNotification(owner, execution, runKey, OutboxMessage.Kind.RUN_EVENT)).block(DEADLINE);
            var competing = Mono.zip(nativeOutbox.claim(OutboxMessage.Kind.EVENT, "reactive-worker", lease, 1),
                    legacy.claim(OutboxMessage.Kind.EVENT, "jdbc-worker", lease, 1)).block(DEADLINE);
            assertNotNull(competing);
            var claims = java.util.stream.Stream.concat(competing.getT1().stream(), competing.getT2().stream()).toList();
            assertEquals(1, claims.size());
            var event = claims.getFirst();
            assertEquals(eventKey, event.messageId());
            assertEquals(1L, event.fencingToken());
            assertEquals(StoreOutcome.Code.APPLIED, nativeOutbox.validateClaim(event).block(DEADLINE).code());
            var renewed = nativeOutbox.renewClaim(event, lease.plusSeconds(30)).block(DEADLINE);
            assertEquals(StoreOutcome.Code.APPLIED, renewed.code());
            assertTrue(renewed.value().leaseExpiresAt().isAfter(event.leaseExpiresAt()));
            assertEquals(StoreOutcome.Code.APPLIED, legacy.validateClaim(event).block(DEADLINE).code());

            var wrongOwner = new OutboxMessage(eventKey, execution, new ExecutionOwner(owner.tenantId(), owner.workspaceId(), RUN + "-wrong"),
                    event.kind(), event.eventSequence(), event.workerId(), event.fencingToken(), event.leaseExpiresAt());
            assertEquals(StoreOutcome.Code.LEASE_LOST, nativeOutbox.acknowledge(wrongOwner).block(DEADLINE).code());
            assertThrows(IllegalStateException.class, () -> transactions.required(() -> nativeOutbox.acknowledge(event)
                    .then(Mono.error(new IllegalStateException("rollback after ack")))).block(DEADLINE));
            assertEquals(StoreOutcome.Code.APPLIED, legacy.validateClaim(event).block(DEADLINE).code());
            assertEquals(StoreOutcome.Code.APPLIED, nativeOutbox.defer(event, Duration.ZERO).block(DEADLINE).code());
            assertEquals(StoreOutcome.Code.LEASE_LOST, legacy.validateClaim(event).block(DEADLINE).code());
            var reclaimed = nativeOutbox.claim(OutboxMessage.Kind.EVENT, "new-worker", lease, 1).block(DEADLINE).getFirst();
            assertEquals(event.fencingToken() + 1, reclaimed.fencingToken());
            assertEquals(StoreOutcome.Code.LEASE_LOST, nativeOutbox.acknowledge(event).block(DEADLINE).code());
            assertEquals(StoreOutcome.Code.APPLIED, nativeOutbox.acknowledge(reclaimed).block(DEADLINE).code());
            assertEquals(StoreOutcome.Code.REPLAYED, legacy.acknowledge(reclaimed).block(DEADLINE).code());
            assertEquals(StoreOutcome.Code.REPLAYED, nativeOutbox.acknowledge(reclaimed).block(DEADLINE).code());
            assertEquals(List.of(), nativeOutbox.claim(OutboxMessage.Kind.EVENT, "new-worker", lease, 1).block(DEADLINE));

            var runEvent = nativeOutbox.claim(OutboxMessage.Kind.RUN_EVENT, "run-worker", lease, 1).block(DEADLINE).getFirst();
            assertEquals(runKey, runEvent.messageId());
            db.sql("UPDATE arte_ai_outbox SET lease_until = 0 WHERE message_key = :key").bind("key", runKey).then().block(DEADLINE);
            assertEquals(StoreOutcome.Code.LEASE_LOST, nativeOutbox.acknowledge(runEvent).block(DEADLINE).code());
            var runRetry = nativeOutbox.claim(OutboxMessage.Kind.RUN_EVENT, "run-retry", lease, 1).block(DEADLINE).getFirst();
            assertEquals(2L, runRetry.fencingToken());
            assertEquals(StoreOutcome.Code.APPLIED, nativeOutbox.acknowledge(runRetry).block(DEADLINE).code());
        } finally {
            db.sql("DELETE FROM arte_ai_outbox WHERE message_key IN (:event, :run)")
                    .bind("event", eventKey).bind("run", runKey).then().block(DEADLINE);
        }
    }

    private static Mono<Void> seedAiOutboxNotification(ExecutionOwner owner, String execution, String key, OutboxMessage.Kind kind) {
        return db.sql("""
                        INSERT INTO arte_ai_outbox (message_key, invocation_key, invocation_id, owner_tenant, owner_workspace,
                            owner_subject, kind, sequence_no, worker_id, token, lease_until, delivered)
                        VALUES (:key, :invocation, :execution, :tenant, :workspace, :subject, :kind, :sequence, NULL, 0, 0, 0)
                        """).bind("key", key).bind("invocation", CanonicalJson.key(execution)).bind("execution", execution)
                .bind("tenant", owner.tenantId()).bind("workspace", owner.workspaceId()).bind("subject", owner.subjectId())
                .bind("kind", kind.name()).bind("sequence", kind == OutboxMessage.Kind.DISPATCH ? 0 : 1).then();
    }

    private static NewAiExecutionProperties newAiExecutionProperties() {
        return new NewAiExecutionProperties(true, false, 0, null, null, null, null);
    }

    private static R2dbcExecutionOutboxStore aiOutbox(NewAiExecutionProperties properties) {
        var codec = new JacksonExecutionRecordCodec();
        var budgets = new R2dbcBudgetSettlementService(db, transactions, codec, new LocalExecutionEventNotifier());
        return new R2dbcExecutionOutboxStore(db, transactions, budgets, properties);
    }

    @ParameterizedTest
    @ValueSource(strings = {"unsent", "cancelled", "model-unknown"})
    void aiLeaseExpiryPreservesDispatchEvidenceAndDoesNotCreateNewAttempt(String scenario) {
        var owner = new ExecutionOwner(RUN + "-expiry-tenant", RUN + "-expiry-space", RUN + "-expiry-user");
        var codec = new JacksonExecutionRecordCodec();
        var notifier = new LocalExecutionEventNotifier();
        var budget = new R2dbcBudgetSettlementService(db, transactions, codec, notifier);
        var legacy = new MybatisExecutionPersistence(context.getBean(DataSource.class), codec, Schedulers.boundedElastic());
        var outbox = new R2dbcExecutionOutboxStore(db, transactions, budget, newAiExecutionProperties());
        var recovery = new R2dbcExecutionRecoveryStore(db, transactions, budget, outbox, codec,
                new StaticListableBeanFactory().getBeanProvider(R2dbcToolOutcomeRegistration.class));
        String suffix = RUN + "-expiry-" + scenario;
        String execution = suffix + "-execution";
        String attemptId = suffix + "-attempt";
        String conversationId = suffix + "-conversation";
        String budgetRef = suffix + "-budget";
        String reservationId = suffix + "-reservation";
        String ownerKey = CanonicalJson.key(owner.tenantId(), owner.workspaceId(), owner.subjectId());
        String invocationKey = CanonicalJson.key(execution);
        String conversationKey = CanonicalJson.key(conversationId);
        var now = db.sql("SELECT TIMESTAMPDIFF(MICROSECOND, '1970-01-01 00:00:00', UTC_TIMESTAMP(3)) DIV 1000")
                .mapValue(Long.class).one().map(Instant::ofEpochMilli).block(DEADLINE);
        var created = now.minusSeconds(60);
        boolean cancelled = scenario.equals("cancelled");
        boolean uncertain = scenario.equals("model-unknown");
        var expected = uncertain ? Invocation.State.UNKNOWN : cancelled ? Invocation.State.CANCELLED : Invocation.State.INTERRUPTED;
        var context = new ExecutionContext(execution, suffix,
                new ExecutionAuthorization(new ExecutionPrincipal(owner.subjectId(), ACTOR, ExecutionPrincipal.Kind.USER),
                        owner.tenantId(), owner.workspaceId(), Set.of("ai:invoke"), RUN),
                now.plusSeconds(600), null, budgetRef, RUN, suffix + "-operation");
        var cap = new DefinitionRef("capability", RUN, "1");
        var binding = new DefinitionRef("binding", RUN, "1");
        var options = new ExecutionOptions(context.deadline(), 2, 4096, 0, 0);
        var request = uncertain ? new InvocationRequest<>(cap, binding, CapabilityDescriptor.Kind.GENERATION,
                new GenerationRequest(List.of(new ChatMessage("user", ChatMessage.Role.USER, List.of(new ChatMessage.Text("Review expiry")),
                        List.of(), null)), new GenerationOptions(64, null, null, List.of()), List.of(), new GenerationRequest.TextOutput()), options, context)
                : new InvocationRequest<>(cap, binding, CapabilityDescriptor.Kind.TOOL,
                new ToolInvocation(suffix, new DefinitionRef("tool", RUN, "1"), new StructuredValue.ObjectValue(Map.of())), options, context);
        var invocation = new Invocation(request, "1".repeat(64), new Invocation.ConversationLink(conversationId, 1, suffix + "-turn"),
                uncertain ? suffix + "-input" : null, null, Invocation.State.RUNNING, 2, attemptId, null, null, created, created);
        var attempt = new Attempt(attemptId, execution, 1, RUN, 5, now.minusSeconds(1), 3, Attempt.State.RUNNING,
                uncertain ? Attempt.Dispatch.MAY_HAVE_EXECUTED : Attempt.Dispatch.NOT_STARTED,
                uncertain ? suffix + "-remote" : null, reservationId, Usage.unknown(), null, created, created);
        var held = new BudgetReservation(reservationId, budgetRef, execution, attemptId,
                new Money(BigDecimal.ONE, Currency.getInstance("CNY")), new DefinitionRef("rate", RUN, "1"),
                BudgetReservation.State.RESERVED, 0, created, now.plusSeconds(600));
        var conversation = new Conversation(conversationId, owner, "Lease recovery", 1, null, List.of(), Conversation.State.ACTIVE, created, created);
        var target = new ExecutionCommands.Version(owner, execution, invocation.version());
        var wakeups = new AtomicInteger();
        var subscription = notifier.wakeups().skip(1).subscribe(ignored -> wakeups.incrementAndGet());
        try {
            Mono<Void> marker = cancelled ? db.sql("""
                            INSERT INTO arte_ai_operation (invocation_key, operation_key, digest, first_sequence, event_count, result_snapshot)
                            VALUES (:id, :cancel, :cancel, 0, 0, '{}')
                            """).bind("id", invocationKey).bind("cancel", CanonicalJson.key("control-cancel-requested", "v1")).then() : Mono.empty();
            db.sql("""
                            INSERT INTO arte_ai_invocation (id_key, owner_key, workspace_snapshot, next_attempt, next_fence,
                                next_sequence, retained_after, written_bytes) VALUES (:id, :owner, :data, 1, 5, 0, 0, 0)
                            """).bind("id", invocationKey).bind("owner", ownerKey).bind("data", codec.encode(invocation)).then()
                    .then(db.sql("""
                            INSERT INTO arte_ai_attempt (id_key, invocation_key, attempt_number, purpose, workspace_snapshot)
                            VALUES (:id, :invocation, 1, 'EXECUTE', :snapshot)
                            """).bind("id", CanonicalJson.key(attemptId)).bind("invocation", invocationKey)
                            .bind("snapshot", codec.encode(attempt)).then())
                    .then(db.sql("""
                            INSERT INTO arte_ai_reservation (id_key, account_key, invocation_key, attempt_key, workspace_snapshot)
                            VALUES (:id, :account, :invocation, :attempt, :snapshot)
                            """).bind("id", CanonicalJson.key(reservationId)).bind("account", CanonicalJson.key(budgetRef))
                            .bind("invocation", invocationKey).bind("attempt", CanonicalJson.key(attemptId))
                            .bind("snapshot", codec.encode(held)).then())
                    .then(db.sql("""
                            INSERT INTO arte_ai_conversation (id_key, owner_key, version_no, active_invocation, active_kind, workspace_snapshot)
                            VALUES (:id, :owner, 1, :execution, 'INVOCATION', :snapshot)
                            """).bind("id", conversationKey).bind("owner", ownerKey).bind("execution", invocationKey)
                            .bind("snapshot", codec.encode(conversation)).then())
                    .then(marker).block(DEADLINE);
            var rolledBack = assertThrows(IllegalStateException.class, () -> transactions.required(() -> recovery.stopExpired(target)
                    .doOnNext(result -> {
                        assertEquals(StoreOutcome.Code.APPLIED, result.code());
                        assertEquals(expected, result.value().state());
                    }).then(Mono.error(new IllegalStateException("rollback expired attempt")))).block(DEADLINE));
            assertEquals("rollback expired attempt", rolledBack.getMessage());
            assertEquals(invocation, legacy.find(owner, execution).block(DEADLINE));
            assertEquals(attempt, legacy.findAttempt(owner, execution, attemptId).block(DEADLINE));
            assertEquals(0, wakeups.get());
            var done = recovery.stopExpired(target).block(DEADLINE);
            assertEquals(StoreOutcome.Code.APPLIED, done.code());
            assertEquals(expected, done.value().state());
            assertEquals(uncertain ? ExecutionError.Certainty.UNKNOWN : ExecutionError.Certainty.KNOWN, done.value().error().certainty());
            assertEquals(1L, countOrganizationRows("arte_ai_attempt", "invocation_key", invocationKey));
            var stopped = legacy.findAttempt(owner, execution, attemptId).block(DEADLINE);
            assertEquals(6L, stopped.fencingToken());
            assertEquals(attempt.dispatch(), stopped.dispatch());
            assertEquals(held, legacy.reservation(owner, reservationId).block(DEADLINE));
            assertEquals(1L, countOrganizationRows("arte_ai_event", "invocation_key", invocationKey));
            assertEquals(1L, countOrganizationRows("arte_ai_outbox", "invocation_key", invocationKey));
            assertEquals(1, wakeups.get());
            assertEquals(StoreOutcome.Code.VERSION_CONFLICT, recovery.stopExpired(target).block(DEADLINE).code());
            assertEquals(uncertain ? 1L : 0L, db.sql("""
                    SELECT COUNT(*) FROM arte_ai_conversation WHERE id_key = :id AND active_invocation = :execution
                    """).bind("id", conversationKey).bind("execution", invocationKey).mapValue(Long.class).one().block(DEADLINE));
        } finally {
            subscription.dispose();
            db.sql("DELETE FROM arte_ai_operation WHERE invocation_key = :id").bind("id", invocationKey).then()
                    .then(db.sql("DELETE FROM arte_ai_reservation WHERE invocation_key = :id").bind("id", invocationKey).then())
                    .then(db.sql("DELETE FROM arte_ai_attempt WHERE invocation_key = :id").bind("id", invocationKey).then())
                    .then(db.sql("DELETE FROM arte_ai_event WHERE invocation_key = :id").bind("id", invocationKey).then())
                    .then(db.sql("DELETE FROM arte_ai_outbox WHERE invocation_key = :id").bind("id", invocationKey).then())
                    .then(db.sql("DELETE FROM arte_ai_invocation WHERE id_key = :id").bind("id", invocationKey).then())
                    .then(db.sql("DELETE FROM arte_ai_conversation WHERE id_key = :id").bind("id", conversationKey).then()).block(DEADLINE);
        }
    }

    @ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({"false,false", "true,false", "false,true", "true,true"})
    void aiToolCompletionAndRecoveryCheckResultIdentityAndFencing(boolean uncertain, boolean ordinary) {
        var codec = new JacksonExecutionRecordCodec();
        var notifier = new LocalExecutionEventNotifier();
        var budgets = new R2dbcBudgetSettlementService(db, transactions, codec, notifier);
        var legacy = new MybatisExecutionPersistence(context.getBean(DataSource.class), codec, Schedulers.boundedElastic());
        var properties = newAiExecutionProperties();
        var outbox = new R2dbcExecutionOutboxStore(db, transactions, budgets, properties);
        var preparation = new R2dbcToolDispatchPreparation(db, transactions, codec, outbox, budgets, properties);
        var reviewStorage = new R2dbcToolOutcomeRegistration(db, preparation, new ToolOutcomeQueryRegistry(List.of()));
        var reviews = new StaticListableBeanFactory(Map.of("reviewStorage", reviewStorage)).getBeanProvider(R2dbcToolOutcomeRegistration.class);
        var resultStore = new R2dbcExecutionResultStore(db, transactions, codec, budgets);
        var service = new R2dbcToolRecovery(db, transactions, budgets, outbox, codec, resultStore, reviews);
        var noResult = new R2dbcExecutionRecoveryStore(db, transactions, budgets, outbox, codec, reviews);
        var attempts = new R2dbcExecutionAttemptStore(db, transactions, codec, outbox, budgets, properties);
        var completions = new R2dbcExecutionCompletionStore(db, transactions, codec, budgets, attempts, outbox, resultStore, reviews);
        var owner = new ExecutionOwner(RUN + "-tool-recovery-tenant", RUN + "-tool-recovery-space", RUN + "-tool-recovery-subject");
        String executionId = RUN + "-stored-tool-execution";
        String attemptId = RUN + "-stored-tool-attempt";
        String claimId = CanonicalJson.key(executionId, "DISPATCH", "0");
        String ownerKey = CanonicalJson.key(owner.tenantId(), owner.workspaceId(), owner.subjectId());
        String invocationKey = CanonicalJson.key(executionId);
        String resultId = CanonicalJson.key(ownerKey, executionId, attemptId, "tool-result");
        var now = db.sql("SELECT TIMESTAMPDIFF(MICROSECOND, '1970-01-01 00:00:00', UTC_TIMESTAMP(3)) DIV 1000")
                .mapValue(Long.class).one().map(Instant::ofEpochMilli).block(DEADLINE);
        var created = now.minusSeconds(ordinary ? 1 : 60);
        var local = new LocalTextTools(Clock.systemUTC());
        var toolDefinition = local.revision().tool();
        var policy = toolDefinition.defaultPolicy();
        var scope = new ExecutionContext(executionId, RUN,
                new ExecutionAuthorization(new ExecutionPrincipal(owner.subjectId(), ACTOR, ExecutionPrincipal.Kind.USER),
                        owner.tenantId(), owner.workspaceId(), Set.of("ai:invoke"), RUN),
                created.plus(policy.timeout()), null, null, RUN, RUN + "-stored-tool-command");
        var args = new StructuredValue.ObjectValue(Map.of("text", new StructuredValue.StringValue("recovery")));
        var input = new ToolAdmissionInput(RUN + "-tool-binding", args, null, null, null);
        var tool = new ToolInvocation(ToolAdmissionDigests.callId(owner, input.bindingId(), scope.idempotencyKey()),
                toolDefinition.definition(), args);
        var config = toolDefinition.defaultConfiguration();
        var binding = new ToolBindingResolution(new DefinitionRef("binding", input.bindingId(), "p1-" + "a".repeat(64)),
                new DefinitionRef("binding", input.bindingId(), "r1"), owner, local.revision(), "b".repeat(64),
                config, ToolCatalogDigests.configuration(config), policy, Set.of(), Map.of());
        var request = new InvocationRequest<>(toolDefinition.capability(), binding.definition(), CapabilityDescriptor.Kind.TOOL,
                tool, new ExecutionOptions(scope.deadline(), 1, 4096, 0, 0, policy.timeout()), scope);
        var fixed = new ToolExecutionSnapshot(input, request, binding, policy, local.definitions().schemas(), created);
        var invocation = new Invocation(request, fixed.requestDigest(), null, null, null, Invocation.State.RUNNING, 1,
                attemptId, null, null, created, created);
        var attempt = new Attempt(attemptId, executionId, 1, RUN + "-previous-worker", 4, ordinary ? now.plusSeconds(90) : now.minusSeconds(1), 1,
                Attempt.State.RUNNING, Attempt.Dispatch.MAY_HAVE_EXECUTED, RUN + "-request", null, Usage.unknown(), null, created, created);
        var error = uncertain ? new ExecutionError("TOOL_RESULT_UNKNOWN", ExecutionError.Phase.DISPATCH, false,
                ExecutionError.SideEffect.POSSIBLE, ExecutionError.Certainty.UNKNOWN, RUN) : null;
        var saved = new InvocationResult.Tool(new ToolResult(tool.callId(),
                uncertain ? ToolResult.Outcome.UNKNOWN : ToolResult.Outcome.SUCCEEDED,
                uncertain ? null : new StructuredValue.ObjectValue(Map.of("codePoints", new StructuredValue.NumberValue(BigDecimal.ONE))),
                List.of(), List.of(), uncertain ? ExecutionError.SideEffect.POSSIBLE : ExecutionError.SideEffect.NONE, error));
        String result = CanonicalJson.normalize(codec.encode(saved));
        var ref = new ResultRef(resultId, "tool-result", 1, CanonicalJson.sha256(result), uncertain);
        var claim = new OutboxMessage(claimId, executionId, owner, OutboxMessage.Kind.DISPATCH, 0,
                RUN + "-recovery-worker", 4, now.plusSeconds(600));
        var command = new ToolRecoveryStore.CompleteStored(new ExecutionCommands.Version(owner, executionId, 1), claim,
                new ExecutionPayload.Terminal(uncertain ? Invocation.State.UNKNOWN : Invocation.State.SUCCEEDED, ref, error));
        var wakeups = new AtomicInteger();
        var registration = notifier.wakeups().skip(1).subscribe(ignored -> wakeups.incrementAndGet());
        try {
            String frozen = codec.encode(fixed);
            db.sql("""
                            INSERT INTO arte_ai_invocation (id_key, owner_key, workspace_snapshot, next_attempt, next_fence,
                                next_sequence, retained_after, written_bytes) VALUES (:id, :owner, :data, 1, 4, 0, 0, 0)
                            """).bind("id", invocationKey).bind("owner", ownerKey).bind("data", codec.encode(invocation)).then()
                    .then(db.sql("""
                            INSERT INTO arte_ai_attempt (id_key, invocation_key, attempt_number, purpose, workspace_snapshot)
                            VALUES (:id, :invocation, 1, 'EXECUTE', :snapshot)
                            """).bind("id", CanonicalJson.key(attemptId)).bind("invocation", invocationKey)
                            .bind("snapshot", codec.encode(attempt)).then())
                    .then(seedAiOutboxNotification(owner, executionId, claimId, OutboxMessage.Kind.DISPATCH))
                    .then(db.sql("UPDATE arte_ai_outbox SET token = 4, worker_id = :worker, lease_until = :lease WHERE message_key = :id")
                            .bind("worker", claim.workerId()).bind("lease", claim.leaseExpiresAt().toEpochMilli()).bind("id", claimId).then())
                    .then(db.sql("""
                            INSERT INTO arte_ai_tool_execution_snapshot (invocation_key, owner_key, binding_key, idempotency_key,
                                submission_digest, request_digest, payload_digest, snapshot)
                            VALUES (:id, :owner, :binding, :operation, :submission, :request, :digest, :snapshot)
                            """).bind("id", invocationKey).bind("owner", ownerKey).bind("binding", CanonicalJson.key(input.bindingId()))
                            .bind("operation", CanonicalJson.key(scope.idempotencyKey())).bind("submission", fixed.submissionDigest())
                            .bind("request", fixed.requestDigest()).bind("digest", CanonicalJson.sha256(frozen)).bind("snapshot", frozen).then())
                    .then(db.sql("""
                            INSERT INTO arte_ai_result (id_key, owner_key, invocation_key, attempt_key, result_key, result_type,
                                schema_version, partial, payload_digest, workspace_snapshot)
                            VALUES (:id, :owner, :invocation, :attempt, :operation, 'tool-result', 1, :partial, :digest, :snapshot)
                            """).bind("id", resultId).bind("owner", ownerKey).bind("invocation", invocationKey)
                            .bind("attempt", CanonicalJson.key(attemptId)).bind("operation", CanonicalJson.key("tool-result"))
                            .bind("partial", uncertain ? 1 : 0).bind("digest", ref.contentDigest()).bind("snapshot", result).then()).block(DEADLINE);
            assertEquals(StoreOutcome.Code.REPLAYED, resultStore.put(owner, executionId, attemptId, "tool-result", saved).block(DEADLINE).code());
            assertEquals(saved, resultStore.find(owner, executionId, ref).block(DEADLINE));
            var invalid = new ResultRef(resultId, ref.resultType(), 1, "e".repeat(64), uncertain);
            var withoutProof = new ExecutionPayload.Terminal(command.terminal().state(), invalid, error);
            Mono<StoreOutcome<Invocation>> completion;
            if (ordinary) {
                var guard = ExecutionCommands.Guard.from(owner, invocation, attempt);
                var stale = new ExecutionCommands.Guard(guard.invocation(), attemptId, attempt.version(), attempt.workerId(), 3);
                assertEquals(StoreOutcome.Code.LEASE_LOST, completions.commitCompletion(new ExecutionCommands.Complete(stale,
                        "tool-completion", command.terminal(), Usage.unknown(), null)).block(DEADLINE).code());
                assertEquals(StoreOutcome.Code.INVALID_STATE, completions.commitCompletion(new ExecutionCommands.Complete(guard,
                        "tool-completion", withoutProof, Usage.unknown(), null)).block(DEADLINE).code());
                completion = completions.commitCompletion(new ExecutionCommands.Complete(guard, "tool-completion", command.terminal(), Usage.unknown(), null));
            } else {
                assertEquals(StoreOutcome.Code.VERSION_CONFLICT, noResult.stopExpired(command.invocation()).block(DEADLINE).code());
                assertEquals(StoreOutcome.Code.LEASE_LOST, resultStore.put(owner, executionId, attemptId, "new-tool-result", saved).block(DEADLINE).code());
                var stale = new OutboxMessage(claimId, executionId, owner, claim.kind(), 0, claim.workerId(), 3, claim.leaseExpiresAt());
                assertEquals(StoreOutcome.Code.LEASE_LOST, service.completeStoredToolResult(new ToolRecoveryStore.CompleteStored(
                        command.invocation(), stale, command.terminal())).block(DEADLINE).code());
                assertEquals(StoreOutcome.Code.INVALID_STATE, service.completeStoredToolResult(new ToolRecoveryStore.CompleteStored(
                        command.invocation(), claim, withoutProof)).block(DEADLINE).code());
                completion = service.completeStoredToolResult(command);
            }
            var rolledBack = assertThrows(IllegalStateException.class, () -> transactions.required(() -> completion
                    .doOnNext(value -> assertEquals(StoreOutcome.Code.APPLIED, value.code()))
                    .then(Mono.error(new IllegalStateException("rollback stored tool recovery")))).block(DEADLINE));
            assertEquals("rollback stored tool recovery", rolledBack.getMessage());
            assertEquals(invocation, legacy.find(owner, executionId).block(DEADLINE));
            assertEquals(attempt, legacy.findAttempt(owner, executionId, attemptId).block(DEADLINE));
            assertEquals(0L, countOrganizationRows("arte_ai_operation", "invocation_key", invocationKey));
            assertEquals(0L, countOrganizationRows("arte_ai_tool_outcome_check", "invocation_key", invocationKey));
            assertEquals(0, wakeups.get());
            var outcome = completion.block(DEADLINE);
            assertEquals(StoreOutcome.Code.APPLIED, outcome.code());
            assertEquals(ref, outcome.value().result());
            assertEquals(outcome.value(), legacy.find(owner, executionId).block(DEADLINE));
            var recovered = legacy.findAttempt(owner, executionId, attemptId).block(DEADLINE);
            assertEquals(ordinary ? 4L : 5L, recovered.fencingToken());
            assertEquals(ordinary ? attempt.workerId() : claim.workerId(), recovered.workerId());
            assertEquals(uncertain ? Attempt.Dispatch.MAY_HAVE_EXECUTED : Attempt.Dispatch.CONFIRMED, recovered.dispatch());
            assertEquals(ordinary ? StoreOutcome.Code.REPLAYED : StoreOutcome.Code.VERSION_CONFLICT, completion.block(DEADLINE).code());
            assertEquals(1L, countOrganizationRows("arte_ai_operation", "invocation_key", invocationKey));
            assertEquals(1L, countOrganizationRows("arte_ai_event", "invocation_key", invocationKey));
            assertEquals(2L, countOrganizationRows("arte_ai_outbox", "invocation_key", invocationKey));
            assertEquals(uncertain ? 1L : 0L, countOrganizationRows("arte_ai_tool_outcome_check", "invocation_key", invocationKey));
            if (uncertain) {
                var readJob = db.sql("""
                        SELECT state, attempt_id, created_at, valid_until FROM arte_ai_tool_outcome_check WHERE invocation_key = :id
                        """).bind("id", invocationKey).fetch().one();
                var job = readJob.block(DEADLINE);
                assertEquals("NEEDS_REVIEW", job.get("state"));
                assertEquals(attemptId, job.get("attempt_id"));
                assertEquals(recovered.updatedAt().toEpochMilli(), ((Number) job.get("created_at")).longValue());
                assertEquals(recovered.updatedAt().plus(com.arte.ainew.pojo.tool.ToolOutcomeCheck.WINDOW).toEpochMilli(),
                        ((Number) job.get("valid_until")).longValue());
                var backfill = new R2dbcToolOutcomeRecoveryStore(db, transactions, codec, budgets, reviewStorage);
                assertEquals("rollback outcome scan", assertThrows(IllegalStateException.class, () -> transactions.required(() ->
                        db.sql("DELETE FROM arte_ai_tool_outcome_check WHERE invocation_key = :id").bind("id", invocationKey).then()
                                .then(db.sql("""
                                        INSERT INTO arte_ai_tool_outcome_scan (scan_key, after_key, completed) VALUES ('v1', :after, FALSE)
                                        ON DUPLICATE KEY UPDATE after_key = :after, completed = FALSE
                                        """).bind("after", invocationKey.substring(0, 63)).then())
                                .then(backfill.recoverUnknownBatch()).doOnNext(count -> assertEquals(1, count))
                                .then(readJob.single().doOnNext(restored -> assertEquals(job, restored)))
                                .then(db.sql("SELECT after_key FROM arte_ai_tool_outcome_scan WHERE scan_key = 'v1'").mapValue(String.class).one()
                                        .single().doOnNext(cursor -> assertTrue(cursor.compareTo(invocationKey) >= 0)))
                                .then(backfill.recoverUnknownBatch()).doOnNext(count -> assertEquals(0, count))
                                .then(Mono.error(new IllegalStateException("rollback outcome scan")))).block(FIXTURE_DEADLINE)).getMessage());
                assertEquals(job, readJob.block(DEADLINE));
                verifyToolOutcomeClaims(codec, budgets, fixed, recovered);
            }
            assertEquals(1, wakeups.get());
        } finally {
            registration.dispose();
            db.sql("DELETE FROM arte_ai_operation WHERE invocation_key = :id").bind("id", invocationKey).then()
                    .then(db.sql("DELETE FROM arte_ai_tool_outcome_check WHERE invocation_key = :id").bind("id", invocationKey).then())
                    .then(db.sql("DELETE FROM arte_ai_tool_execution_snapshot WHERE invocation_key = :id").bind("id", invocationKey).then())
                    .then(db.sql("DELETE FROM arte_ai_result WHERE id_key = :id").bind("id", resultId).then())
                    .then(db.sql("DELETE FROM arte_ai_lock WHERE lock_key = :id").bind("id", CanonicalJson.key("result-payload", resultId)).then())
                    .then(db.sql("DELETE FROM arte_ai_attempt WHERE invocation_key = :id").bind("id", invocationKey).then())
                    .then(db.sql("DELETE FROM arte_ai_event WHERE invocation_key = :id").bind("id", invocationKey).then())
                    .then(db.sql("DELETE FROM arte_ai_outbox WHERE invocation_key = :id").bind("id", invocationKey).then())
                    .then(db.sql("DELETE FROM arte_ai_invocation WHERE id_key = :id").bind("id", invocationKey).then()).block(DEADLINE);
        }
    }

    private void verifyToolOutcomeClaims(JacksonExecutionRecordCodec codec, R2dbcBudgetSettlementService budgets,
                                         ToolExecutionSnapshot snapshot, Attempt original) {
        var owner = snapshot.binding().owner();
        String execution = original.invocationId(), id = CanonicalJson.key(execution);
        String operation = CanonicalJson.key("tool-outcome-fixture", execution);
        var adapter = new ToolOutcomeQueryAdapter() {
            public DefinitionRef tool() { return snapshot.binding().tool().tool().definition(); }
            public boolean supports(ToolExecutionSnapshot candidate) { return snapshot.equals(candidate); }
            public String operationKey(ToolExecutionSnapshot candidate) { return operation; }
            public Mono<ToolOutcomeEvidence> query(ToolOutcomeCheck.Claim claim) { return Mono.just(ToolOutcomeEvidence.unknown(claim)); }
            public Mono<ToolOutcomeEvidence> readEvidenceInReactiveTransaction(ToolOutcomeCheck.Claim claim) {
                return transactions.requireWritable().thenReturn(confirmedToolEvidence(claim));
            }
        };
        var policy = new NewAiSchedulingProperties(true, new NewAiSchedulingProperties.Slots(2, 1, 1, 1),
                2, 1, 1, 1, 1, 1, 20, 0, 0, 0, 0, 0, 0, null, null, null, "b".repeat(64));
        var properties = new NewAiExecutionProperties(true, false, policy.slots().total(), null, null, null, null, null, null, policy);
        var registry = new ToolOutcomeQueryRegistry(List.of(adapter));
        var outbox = new R2dbcExecutionOutboxStore(db, transactions, budgets, properties);
        var registration = new R2dbcToolOutcomeRegistration(db, new R2dbcToolDispatchPreparation(db, transactions, codec, outbox, budgets, properties), registry);
        var claims = new R2dbcToolOutcomeClaimStore(db, transactions, budgets, outbox, registration, registry, properties);
        var results = new R2dbcExecutionResultStore(db, transactions, codec, budgets);
        var completion = new R2dbcExecutionCompletionStore(db, transactions, codec, budgets,
                new R2dbcExecutionAttemptStore(db, transactions, codec, outbox, budgets, properties), outbox, results,
                new StaticListableBeanFactory(Map.of("registration", registration)).getBeanProvider(R2dbcToolOutcomeRegistration.class));
        var evidenceStore = new R2dbcToolOutcomeEvidenceStore(db, transactions, budgets, claims, registration, results, completion,
                codec, Schedulers.boundedElastic());
        var originalJob = claims.find(owner, execution).block(DEADLINE);
        var outsider = new ExecutionOwner(owner.tenantId(), owner.workspaceId(), RUN + "-outcome-outsider");
        assertNull(claims.find(outsider, execution).block(DEADLINE));
        String blocker = CanonicalJson.key("outcome-capacity-fixture", execution);
        String permitKey = CanonicalJson.key("tool-outcome-permit", execution);
        assertEquals("rollback outcome claim", assertThrows(IllegalStateException.class, () -> transactions.required(() ->
                db.sql("""
                        INSERT INTO arte_ai_dispatch_pool (pool_key, policy_digest, manifest_digest) VALUES ('default', :policy, :manifest)
                        ON DUPLICATE KEY UPDATE policy_digest = :policy, manifest_digest = :manifest
                        """).bind("policy", CanonicalJson.key(policy.toString())).bind("manifest", policy.toolManifest()).then()
                        .then(db.sql("""
                                UPDATE arte_ai_tool_outcome_check SET state = 'CHECKING', next_check = 0, operation_key = :operation
                                WHERE invocation_key = :id
                                """).bind("id", id).bind("operation", operation).then())
                        .then(db.sql("""
                                INSERT INTO arte_ai_scheduling_permit(message_key, token, work_class, space_key, provider_key, lease_until)
                                VALUES (:id, 1, 'OUTCOME_CHECK', :space, :provider, :until)
                                """).bind("id", blocker).bind("space", originalJob.spaceKey()).bind("provider", originalJob.providerKey())
                                .bind("until", originalJob.validUntil()).then())
                        .then(claims.claim("capacity-limited", 1)).doOnNext(jobs -> assertTrue(jobs.isEmpty()))
                        .then(db.sql("DELETE FROM arte_ai_scheduling_permit WHERE message_key = :id").bind("id", blocker).then())
                        .then(claims.claim("r2dbc-outcome-worker", 1)).flatMap(jobs -> {
                            assertEquals(1, jobs.size());
                            var first = jobs.getFirst();
                            assertEquals(original.attemptId(), first.attempt().attemptId());
                            assertEquals(original.fencingToken() + 1, first.attempt().fencingToken());
                            assertEquals(1, first.work().checks());
                            assertEquals(operation, first.work().operationKey());
                            var attempt = first.attempt();
                            var expired = new Attempt(attempt.attemptId(), attempt.invocationId(), attempt.attemptNumber(), attempt.workerId(),
                                    attempt.fencingToken(), attempt.updatedAt().minusMillis(1), attempt.version(), attempt.state(), attempt.dispatch(),
                                    attempt.remoteRequestId(), attempt.budgetReservationId(), attempt.usage(), attempt.error(), attempt.createdAt(), attempt.updatedAt());
                            return claims.claim("early-reclaim", 1).doOnNext(early -> assertTrue(early.isEmpty()))
                                    .then(db.sql("UPDATE arte_ai_tool_outcome_check SET lease_until = 0 WHERE invocation_key = :id").bind("id", id).then())
                                    .then(db.sql("UPDATE arte_ai_scheduling_permit SET lease_until = 0 WHERE message_key = :id").bind("id", permitKey).then())
                                    .then(db.sql("UPDATE arte_ai_attempt SET workspace_snapshot = :snapshot WHERE id_key = :id")
                                            .bind("id", CanonicalJson.key(original.attemptId())).bind("snapshot", codec.encode(expired)).then())
                                    .then(claims.claim("r2dbc-outcome-recovery", 1)).flatMap(found -> {
                                        assertEquals(1, found.size());
                                        var second = found.getFirst();
                                        assertEquals(first.checkId(), second.checkId());
                                        assertEquals(first.work().queryDeadline(), second.work().queryDeadline());
                                        assertEquals(first.work().fence() + 1, second.work().fence());
                                        assertEquals(first.attempt().fencingToken() + 1, second.attempt().fencingToken());
                                        return verifyToolOutcomeEvidence(codec, claims, evidenceStore, second, original.fencingToken() == 4);
                                    });
                        }).then(Mono.error(new IllegalStateException("rollback outcome claim")))).block(FIXTURE_DEADLINE)).getMessage());
        assertEquals(originalJob, claims.find(owner, execution).block(DEADLINE));
        assertEquals(0L, countOrganizationRows("arte_ai_scheduling_permit", "message_key", permitKey));
        assertEquals(0L, countOrganizationRows("arte_ai_tool_outcome_evidence", "invocation_key", id));
        assertEquals(1L, countOrganizationRows("arte_ai_result", "invocation_key", id));
        var manual = new R2dbcToolReconciliationStore(db, transactions, budgets, outbox, claims, registration, evidenceStore, results, registry);
        verifyManualToolOutcome(manual, originalJob, owner, operation);
    }

    private void verifyManualToolOutcome(R2dbcToolReconciliationStore store, ToolOutcomeCheck.Case original, ExecutionOwner owner, String operation) {
        var reviewer = new ExecutionOwner(owner.tenantId(), owner.workspaceId(), RUN + "-reviewer");
        var permit = fixtureReviewPermit(reviewer);
        String id = original.invocationKey(), invocation = original.invocationId();
        assertEquals("rollback manual outcome", assertThrows(IllegalStateException.class, () -> transactions.required(() ->
                db.sql("UPDATE arte_ai_tool_outcome_check SET operation_key = :key WHERE invocation_key = :id")
                        .bind("id", id).bind("key", operation).then()
                        .then(store.alertReviews()).doOnNext(alerts -> assertEquals(1, alerts))
                        .then(store.alertReviews()).doOnNext(alerts -> assertEquals(0, alerts))
                        .then(store.reconciliations(permit, null, 5)).doOnNext(page -> assertEquals(1, page.records().size()))
                        .then(store.reconciliation(permit, invocation, true)).flatMap(detail -> {
                            assertTrue(detail.mayClaim());
                            assertFalse(detail.mayConfirm());
                            var claim = new ToolReconciliation.Command(invocation, original.attemptId(), operation, detail.work().version(),
                                    detail.invocation().version(), ToolReconciliation.Action.CLAIM, "独立认领", "核验领域回执", null);
                            return store.reviewCommand(fixtureReviewPermit(owner), RUN + "-self", claim)
                                    .then(Mono.<Void>error(new AssertionError("Requester claimed own case")))
                                    .onErrorResume(AccessDeniedException.class, ignored -> Mono.empty())
                                    .then(store.reviewCommand(permit, RUN + "-manual-claim", claim)).doOnNext(receipt -> assertEquals("APPLIED", receipt.outcome()));
                        }).then(store.reconciliation(permit, invocation, true)).flatMap(detail -> {
                            assertTrue(detail.mayConfirm());
                            assertEquals(reviewer.subjectId(), detail.review().assignee());
                            return store.reviewEvidence(permit, invocation).flatMap(evidence -> {
                                var proposal = new ToolReconciliation.Proposal(ToolReconciliation.Source.DOMAIN_RECEIPT, evidence.decision(),
                                        evidence.reference(), evidence.digest(), evidence.result().sideEffect(), evidence.result().output(), "权威回执一致");
                                var confirm = new ToolReconciliation.Command(invocation, original.attemptId(), operation, detail.work().version(),
                                        detail.invocation().version(), ToolReconciliation.Action.CONFIRM, "确认", "完成核对", proposal);
                                return store.reviewCommand(permit, RUN + "-manual-confirm", confirm).flatMap(stored -> {
                                    assertEquals("APPLIED", stored.outcome());
                                    assertEquals("SUCCEEDED", stored.invocationState());
                                    return store.reviewCommand(permit, RUN + "-manual-confirm", confirm).doOnNext(replay -> assertEquals(stored, replay));
                                });
                            });
                        }).then(store.reconciliation(permit, invocation, true)).doOnNext(detail -> {
                            assertEquals(2, detail.history().size());
                            assertEquals(ToolOutcomeCheck.State.RESOLVED, detail.work().state());
                            assertFalse(detail.mayClaim());
                        }).then(Mono.error(new IllegalStateException("rollback manual outcome")))).block(FIXTURE_DEADLINE)).getMessage());
        assertEquals(0L, countOrganizationRows("arte_ai_tool_outcome_review", "invocation_key", id));
        assertEquals(0L, countOrganizationRows("arte_ai_tool_outcome_review_command", "invocation_key", id));
    }

    private ToolManagementAccess.Permit fixtureReviewPermit(ExecutionOwner owner) {
        return new ToolManagementAccess.Permit() {
            public TrustedActor actor() {
                return new TrustedActor(new com.arte.core.pojo.platform.Principal(owner.subjectId(),
                        com.arte.core.enums.platform.PrincipalKindEnum.USER, com.arte.core.enums.platform.PrincipalStatusEnum.ACTIVE), Instant.now());
            }
            public ExecutionOwner owner() { return owner; }
            public ToolManagementAccess.Operation operation() { return ToolManagementAccess.Operation.RECONCILE; }
            public Set<String> executionScopes() { return Set.of("ai:read"); }
            public void requireInCurrentTransaction(Set<String> required) { throw new AssertionError("JDBC permit invoked"); }
            public Mono<Void> requireInReactiveTransaction(Set<String> required) { return transactions.requireWritable(); }
        };
    }

    private Mono<Void> verifyToolOutcomeEvidence(JacksonExecutionRecordCodec codec, R2dbcToolOutcomeClaimStore claims,
                                                 R2dbcToolOutcomeEvidenceStore store, ToolOutcomeCheck.Claim claim, boolean confirmed) {
        var job = claim.work();
        var expected = confirmed ? confirmedToolEvidence(claim) : ToolOutcomeEvidence.unknown(claim);
        return store.query(claim, () -> transactions.requireWritable().thenReturn(expected))
                .doOnNext(found -> assertEquals(expected, found))
                .flatMap(found -> store.finish(claim, found, found.decision().name(), false))
                .doOnNext(finished -> assertTrue(finished))
                .then(claims.find(claim.owner(), job.invocationId()).single().doOnNext(updated -> {
                    assertEquals(confirmed ? ToolOutcomeCheck.State.RESOLVED : ToolOutcomeCheck.State.CHECKING, updated.state());
                    assertEquals("", updated.workerId());
                    assertEquals(0, updated.leaseUntil());
                }))
                .then(new R2dbcExecutionReadStore(db, transactions, codec).find(claim.owner(), job.invocationId()).single().doOnNext(invocation ->
                        assertEquals(confirmed ? Invocation.State.SUCCEEDED : Invocation.State.UNKNOWN, invocation.state())))
                .then(db.sql("SELECT COUNT(*) FROM arte_ai_tool_outcome_evidence WHERE invocation_key = :id")
                        .bind("id", job.invocationKey()).mapValue(Long.class).one().single().doOnNext(count -> assertEquals(confirmed ? 1L : 0L, count)))
                .then(db.sql("SELECT COUNT(*) FROM arte_ai_scheduling_permit WHERE message_key = :id")
                        .bind("id", CanonicalJson.key("tool-outcome-permit", job.invocationId())).mapValue(Long.class).one().single()
                        .doOnNext(count -> assertEquals(0L, count))).then();
    }

    private static ToolOutcomeEvidence confirmedToolEvidence(ToolOutcomeCheck.Claim claim) {
        var value = new ToolResult(claim.snapshot().request().input().callId(), ToolResult.Outcome.SUCCEEDED,
                new StructuredValue.ObjectValue(Map.of("codePoints", new StructuredValue.NumberValue(BigDecimal.ONE))),
                List.of(), List.of(), ExecutionError.SideEffect.NONE, null);
        var job = claim.work();
        return new ToolOutcomeEvidence(claim.owner(), job.invocationId(), job.attemptId(), job.operationKey(),
                ToolOutcomeEvidence.Decision.CONFIRMED_SUCCEEDED, "fixture-evidence", "e".repeat(64), value);
    }

    @Test
    void aiExpiredQueueFencesKnownAttemptsAndReleasesCapacityAndConversationAtomically() {
        var policy = new NewAiSchedulingProperties(true, new NewAiSchedulingProperties.Slots(2, 1, 1, 1),
                2, 1, 1, 1, 1, 1, 20, 0, 0, 0, 0, 0, 0, null, null, null, "a".repeat(64));
        var properties = new NewAiExecutionProperties(true, false, policy.slots().total(), null, null, null, null, null, null, policy);
        var owner = new ExecutionOwner(RUN + "-expire-tenant", RUN + "-expire-space", RUN + "-expire-actor");
        var outbox = aiOutbox(properties);
        var codec = new JacksonExecutionRecordCodec();
        var legacy = new MybatisExecutionPersistence(context.getBean(DataSource.class), codec, Schedulers.boundedElastic());
        String first = RUN + "-expire-initial";
        String second = RUN + "-expire-retry";
        String attemptId = RUN + "-expire-attempt";
        String conversationId = RUN + "-expire-conversation";
        String activeId = CanonicalJson.key(first);
        String conversationKey = CanonicalJson.key(conversationId);
        String ownerKey = CanonicalJson.key(owner.tenantId(), owner.workspaceId(), owner.subjectId());
        var now = db.sql("SELECT TIMESTAMPDIFF(MICROSECOND, '1970-01-01 00:00:00', UTC_TIMESTAMP(3)) DIV 1000")
                .mapValue(Long.class).one().map(Instant::ofEpochMilli).block(DEADLINE);
        var workspaces = List.of(first, second);
        var spaceKey = CanonicalJson.key(owner.tenantId(), owner.workspaceId());
        var subjectKey = CanonicalJson.key(owner.tenantId(), owner.subjectId());
        var counters = List.of(CanonicalJson.key("queue-count", "global"), CanonicalJson.key("queue-count", "class", "TOOL_SHORT"),
                CanonicalJson.key("queue-count", "space", spaceKey), CanonicalJson.key("queue-count", "subject", subjectKey));
        assertEquals(0L, db.sql("""
                SELECT COUNT(*) FROM arte_ai_outbox WHERE kind = 'DISPATCH' AND delivered = 0 AND queue_pending = 1 AND queue_deadline <= :now
                """).bind("now", now.toEpochMilli()).mapValue(Long.class).one().block(DEADLINE));
        var originalCounters = db.sql("SELECT counter_key, reservations FROM arte_ai_queue_capacity WHERE counter_key IN (:keys)")
                .bind("keys", counters).map((row, metadata) ->
                        Map.entry(row.get("counter_key", String.class), row.get("reservations", Long.class)))
                .all().collectMap(Map.Entry::getKey, Map.Entry::getValue).block(DEADLINE);
        var before = now.minusSeconds(30);
        var error = new ExecutionError("SAFE_REJECTED", ExecutionError.Phase.DISPATCH, true, ExecutionError.SideEffect.NONE,
                ExecutionError.Certainty.KNOWN, RUN);
        var attempt = new Attempt(attemptId, second, 1, RUN, 3, now.minusSeconds(1), 1, Attempt.State.FAILED,
                Attempt.Dispatch.MAY_HAVE_EXECUTED, RUN + "-safe-rejection", null, Usage.unknown(), error, before, before);
        var conversation = new Conversation(conversationId, owner, "Queue timeout", 1,
                null, List.of(), Conversation.State.ACTIVE, before, before);
        try {
            Flux.fromIterable(workspaces).concatMap(execution -> {
                boolean initial = first.equals(execution);
                var scope = new ExecutionContext(execution, RUN,
                        new ExecutionAuthorization(new ExecutionPrincipal(owner.subjectId(), ACTOR, ExecutionPrincipal.Kind.USER),
                                owner.tenantId(), owner.workspaceId(), Set.of("ai:invoke"), RUN),
                        now.plusSeconds(600), null, null, RUN, execution);
                var request = new InvocationRequest<>(new DefinitionRef("capability", RUN, "1"), new DefinitionRef("binding", RUN, "1"),
                        CapabilityDescriptor.Kind.TOOL, new ToolInvocation(RUN, new DefinitionRef("tool", RUN, "1"),
                        new StructuredValue.ObjectValue(Map.of())), new ExecutionOptions(scope.deadline(), 2, 4096, 0, 0), scope);
                var invocation = new Invocation(request, "a".repeat(64),
                        initial ? new Invocation.ConversationLink(conversationId, 1, RUN + "-turn") : null, null, null,
                        initial ? Invocation.State.ACCEPTED : Invocation.State.QUEUED, initial ? 0 : 2, initial ? null : attemptId,
                        null, null, before, before);
                String key = CanonicalJson.key(execution);
                String messageId = CanonicalJson.key(execution, "DISPATCH", "0");
                return db.sql("""
                                INSERT INTO arte_ai_invocation (id_key, owner_key, workspace_snapshot, next_attempt, next_fence,
                                    next_sequence, retained_after, written_bytes) VALUES (:id, :owner, :snapshot, :attempts, :fence, 0, 0, 0)
                                """).bind("id", key).bind("owner", ownerKey).bind("snapshot", codec.encode(invocation))
                        .bind("attempts", initial ? 0 : 1).bind("fence", initial ? 0 : 3).then()
                        .then(seedAiOutboxNotification(owner, execution, messageId, OutboxMessage.Kind.DISPATCH))
                        .then(db.sql("""
                                UPDATE arte_ai_outbox SET work_class = 'TOOL_SHORT', space_key = :space, subject_key = :subject,
                                    queue_pending = 1, queue_reserved = 1, queue_deadline = :deadline WHERE message_key = :id
                                """).bind("space", spaceKey).bind("subject", subjectKey)
                                .bind("deadline", now.minusSeconds(10).toEpochMilli()).bind("id", messageId).then());
            }).then(db.sql("""
                            INSERT INTO arte_ai_attempt (id_key, invocation_key, attempt_number, purpose, workspace_snapshot)
                            VALUES (:id, :invocation, 1, 'EXECUTE', :snapshot)
                            """).bind("id", CanonicalJson.key(attemptId)).bind("invocation", CanonicalJson.key(second))
                    .bind("snapshot", codec.encode(attempt)).then())
                    .then(db.sql("""
                            INSERT INTO arte_ai_conversation (id_key, owner_key, version_no, active_invocation, active_kind, workspace_snapshot)
                            VALUES (:key, :owner, 1, :active, 'INVOCATION', :snapshot)
                            """).bind("key", conversationKey).bind("owner", ownerKey).bind("active", activeId)
                            .bind("snapshot", codec.encode(conversation)).then())
                    .thenMany(Flux.fromIterable(counters).concatMap(counter -> db.sql("""
                            INSERT INTO arte_ai_queue_capacity (counter_key, reservations) VALUES (:key, 2)
                            ON DUPLICATE KEY UPDATE reservations = reservations + 2
                            """).bind("key", counter).then()))
                    .then().block(DEADLINE);
            var rollback = assertThrows(IllegalStateException.class, () -> transactions.required(() -> outbox.expireQueued(2)
                    .doOnNext(count -> assertEquals(2, count)).then(Mono.error(new IllegalStateException("rollback queue expiry")))).block(DEADLINE));
            assertEquals("rollback queue expiry", rollback.getMessage());
            assertEquals(Invocation.State.ACCEPTED, legacy.find(owner, first).block(DEADLINE).state());
            assertEquals(attempt, legacy.findAttempt(owner, second, attemptId).block(DEADLINE));
            assertEquals(0, countOrganizationRows("arte_ai_event", "invocation_key", activeId));
            assertEquals(activeId, db.sql("SELECT active_invocation FROM arte_ai_conversation WHERE id_key = :id")
                    .bind("id", conversationKey).mapValue(String.class).one().block(DEADLINE));
            assertEquals(2, outbox.expireQueued(2).block(DEADLINE));
            assertEquals(0, outbox.expireQueued(2).block(DEADLINE));
            for (String execution : workspaces) {
                var ended = legacy.find(owner, execution).block(DEADLINE);
                assertEquals(Invocation.State.TIMED_OUT, ended.state());
                assertEquals("DISPATCH_QUEUE_TIMEOUT", ended.error().code());
                String key = CanonicalJson.key(execution);
                assertEquals(1, countOrganizationRows("arte_ai_event", "invocation_key", key));
                assertEquals(2, countOrganizationRows("arte_ai_outbox", "invocation_key", key));
            }
            var expired = legacy.findAttempt(owner, second, attemptId).block(DEADLINE);
            assertEquals(4L, expired.fencingToken());
            assertEquals(Attempt.State.TIMED_OUT, expired.state());
            assertEquals(1L, db.sql("SELECT COUNT(*) FROM arte_ai_conversation WHERE id_key = :id AND active_invocation IS NULL")
                    .bind("id", conversationKey).mapValue(Long.class).one().block(DEADLINE));
            for (String counter : counters) {
                assertEquals(originalCounters.getOrDefault(counter, 0L),
                        db.sql("SELECT reservations FROM arte_ai_queue_capacity WHERE counter_key = :key")
                                .bind("key", counter).mapValue(Long.class).one().block(DEADLINE));
            }
        } finally {
            var keys = workspaces.stream().map(CanonicalJson::key).toList();
            db.sql("DELETE FROM arte_ai_attempt WHERE invocation_key IN (:keys)").bind("keys", keys).then()
                    .then(db.sql("DELETE FROM arte_ai_event WHERE invocation_key IN (:keys)").bind("keys", keys).then())
                    .then(db.sql("DELETE FROM arte_ai_outbox WHERE invocation_key IN (:keys)").bind("keys", keys).then())
                    .then(db.sql("DELETE FROM arte_ai_invocation WHERE id_key IN (:keys)").bind("keys", keys).then())
                    .then(db.sql("DELETE FROM arte_ai_conversation WHERE id_key = :id").bind("id", conversationKey).then())
                    .thenMany(Flux.fromIterable(counters).concatMap(counter -> originalCounters.containsKey(counter)
                            ? db.sql("UPDATE arte_ai_queue_capacity SET reservations = :value WHERE counter_key = :key")
                            .bind("value", originalCounters.get(counter)).bind("key", counter).then()
                            : db.sql("DELETE FROM arte_ai_queue_capacity WHERE counter_key = :key").bind("key", counter).then()))
                    .then().block(DEADLINE);
        }
    }

    @Test
    void aiClassifiedDispatchSharesCapacityCursorAndFencingAcrossAdapters() {
        String manifest = "a".repeat(64);
        var policy = new NewAiSchedulingProperties(true, new NewAiSchedulingProperties.Slots(2, 1, 1, 1),
                2, 1, 1, 1, 1, 1, 20, 0, 0, 0, 0, 0, 0, null, null, null, manifest);
        var properties = new NewAiExecutionProperties(true, false, policy.slots().total(), null, null, null, null, null, null, policy);
        var legacy = new MybatisExecutionPersistence(context.getBean(DataSource.class), new JacksonExecutionRecordCodec(), Schedulers.boundedElastic(),
                () -> {}, () -> {}, policy, true);
        var nativeStore = aiOutbox(properties);
        var kind = OutboxMessage.WorkClass.GENERATION;
        var spaces = java.util.stream.IntStream.range(0, 3).mapToObj(index -> new ExecutionOwner(RUN + "-classified",
                        RUN + "-classified-" + index, RUN + "-classifier"))
                .sorted(java.util.Comparator.comparing(owner -> CanonicalJson.key(owner.tenantId(), owner.workspaceId()))).toList();
        String first = RUN + "-classified-first";
        String sameSpace = RUN + "-classified-space-cap";
        String sameProvider = RUN + "-classified-provider-cap";
        String second = RUN + "-classified-second";
        String finished = RUN + "-classified-cleanup";
        var lease = Duration.ofMinutes(4);
        assertEquals(0L, db.sql("SELECT COUNT(*) FROM arte_ai_dispatch_pool").mapValue(Long.class).one().block(DEADLINE));
        assertEquals(0L, db.sql("SELECT COUNT(*) FROM arte_ai_dispatch_cursor WHERE work_class = 'GENERATION'").mapValue(Long.class).one().block(DEADLINE));
        assertEquals(0L, db.sql("SELECT COUNT(*) FROM arte_ai_outbox WHERE kind = 'DISPATCH' AND delivered = 0 AND work_class = 'GENERATION'")
                .mapValue(Long.class).one().block(DEADLINE), "Use isolated classified-dispatch fixtures");
        try {
            seedClassifiedDispatch(spaces.get(0), first, "shared", 1, false)
                    .then(seedClassifiedDispatch(spaces.get(0), sameSpace, "unused", 2, false))
                    .then(seedClassifiedDispatch(spaces.get(1), sameProvider, "shared", 3, false))
                    .then(seedClassifiedDispatch(spaces.get(1), second, "different", 4, false))
                    .then(seedClassifiedDispatch(spaces.get(2), finished, "shared", 5, true)).block(FIXTURE_DEADLINE);
            var denied = assertThrows(DispatchSchedulingException.class, () -> nativeStore.claimClass(
                    OutboxMessage.WorkClass.TOOL_SHORT, "worker", lease, 1, "b".repeat(64)).block(DEADLINE));
            assertEquals(DispatchSchedulingException.Reason.NODE_NOT_READY, denied.reason());
            assertThrows(IllegalStateException.class, () -> nativeStore.claim(OutboxMessage.Kind.DISPATCH, "worker", lease, 1).block(DEADLINE));
            assertEquals("classified rollback", assertThrows(IllegalStateException.class, () -> transactions.required(() ->
                    nativeStore.claimClass(kind, "worker", lease, 4, null).then(Mono.error(new IllegalStateException("classified rollback"))))
                    .block(DEADLINE)).getMessage());
            assertEquals(0L, db.sql("SELECT COUNT(*) FROM arte_ai_outbox WHERE owner_tenant = :owner AND token <> 0")
                    .bind("owner", spaces.getFirst().tenantId()).mapValue(Long.class).one().block(DEADLINE));
            assertEquals(0L, db.sql("SELECT COUNT(*) FROM arte_ai_dispatch_cursor WHERE work_class = 'GENERATION'").mapValue(Long.class).one().block(DEADLINE));

            var batch = nativeStore.claimClass(kind, "worker", lease, 4, null).block(DEADLINE);
            assertEquals(List.of(first, second, finished), batch.stream().map(OutboxMessage::executionId).toList());
            var running = batch.getFirst();
            var cleanup = batch.getLast();
            assertEquals(StoreOutcome.Code.APPLIED, legacy.validateClaim(running).block(DEADLINE).code());
            assertEquals(StoreOutcome.Code.APPLIED, nativeStore.acknowledge(cleanup).block(DEADLINE).code());
            var wrongClass = new OutboxMessage(running.messageId(), running.executionId(), running.owner(), running.kind(), running.eventSequence(),
                    running.workerId(), running.fencingToken(), running.leaseExpiresAt(), OutboxMessage.WorkClass.TOOL_LONG);
            assertEquals(StoreOutcome.Code.LEASE_LOST, nativeStore.validateClaim(wrongClass).block(DEADLINE).code());
            var renewed = nativeStore.renewClaim(running, lease.plusSeconds(30)).block(DEADLINE);
            assertEquals(StoreOutcome.Code.APPLIED, renewed.code());
            assertTrue(renewed.value().leaseExpiresAt().isAfter(running.leaseExpiresAt()));
            assertEquals(renewed.value().leaseExpiresAt().toEpochMilli(), db.sql("SELECT lease_until FROM arte_ai_scheduling_permit WHERE message_key = :key")
                    .bind("key", running.messageId()).mapValue(Long.class).one().block(DEADLINE));
            assertEquals(StoreOutcome.Code.APPLIED, nativeStore.defer(running, Duration.ZERO).block(DEADLINE).code());
            var reclaimed = legacy.claimClass(kind, "legacy-worker", lease, 1, null).block(DEADLINE).getFirst();
            assertEquals(first, reclaimed.executionId());
            assertEquals(running.fencingToken() + 1, reclaimed.fencingToken());
            assertEquals(StoreOutcome.Code.LEASE_LOST, nativeStore.validateClaim(running).block(DEADLINE).code());
            assertEquals(StoreOutcome.Code.APPLIED, nativeStore.acknowledge(reclaimed).block(DEADLINE).code());
            assertEquals(StoreOutcome.Code.REPLAYED, nativeStore.acknowledge(reclaimed).block(DEADLINE).code());
            assertEquals(0L, db.sql("SELECT COUNT(*) FROM arte_ai_scheduling_permit WHERE message_key = :key")
                    .bind("key", reclaimed.messageId()).mapValue(Long.class).one().block(DEADLINE));
            assertEquals(CanonicalJson.key(spaces.getFirst().tenantId(), spaces.getFirst().workspaceId()),
                    db.sql("SELECT last_space FROM arte_ai_dispatch_cursor WHERE work_class = 'GENERATION'")
                            .mapValue(String.class).one().block(DEADLINE));
        } finally {
            db.sql("""
                    DELETE FROM arte_ai_scheduling_permit WHERE message_key IN
                        (SELECT message_key FROM arte_ai_outbox WHERE owner_tenant = :owner)
                    """).bind("owner", spaces.getFirst().tenantId()).then()
                    .then(db.sql("DELETE FROM arte_ai_outbox WHERE owner_tenant = :owner").bind("owner", spaces.getFirst().tenantId()).then())
                    .then(db.sql("DELETE FROM arte_ai_dispatch_cursor WHERE work_class = 'GENERATION'").then())
                    .then(db.sql("DELETE FROM arte_ai_dispatch_pool WHERE pool_key = 'default' AND policy_digest = :digest")
                            .bind("digest", CanonicalJson.key(policy.toString())).then()).block(FIXTURE_DEADLINE);
        }
    }

    private static Mono<Void> seedClassifiedDispatch(ExecutionOwner owner, String execution, String provider, long queuedAt, boolean finished) {
        var kind = OutboxMessage.Kind.DISPATCH;
        String key = CanonicalJson.key(execution, kind.name(), "0");
        return seedAiOutboxNotification(owner, execution, key, kind).then(db.sql("""
                UPDATE arte_ai_outbox SET work_class = 'GENERATION', provider_key = :provider, space_key = :space, queued_at = :queued, finished = :finished
                WHERE message_key = :key
                """).bind("provider", CanonicalJson.key(provider)).bind("space", CanonicalJson.key(owner.tenantId(), owner.workspaceId()))
                .bind("queued", queuedAt).bind("finished", finished ? 1 : 0).bind("key", key).then());
    }

    @Test
    void aiOrdinaryDispatchSharesFencingAndUpdatesFixedWindowAndPermitAtomically() {
        var legacy = new MybatisExecutionPersistence(context.getBean(DataSource.class), new JacksonExecutionRecordCodec(), Schedulers.boundedElastic());
        var outbox = aiOutbox(newAiExecutionProperties());
        var owner = new ExecutionOwner(RUN + "-dispatch-tenant", RUN + "-dispatch-space", RUN + "-dispatch-user");
        String firstExecution = RUN + "-dispatch-1";
        String secondExecution = RUN + "-dispatch-2";
        var kind = OutboxMessage.Kind.DISPATCH;
        String firstKey = CanonicalJson.key(firstExecution, kind.name(), "0");
        String secondKey = CanonicalJson.key(secondExecution, kind.name(), "0");
        String model = RUN + "-dispatch-model";
        Duration lease = Duration.ofMinutes(2);
        var limits = new NewAiExecutionProperties.DispatchLimits(true, 10000, 10, 1, 10, 10000, 10, 10, 10, Duration.ofMinutes(1));
        assertEquals(0L, db.sql("""
                SELECT COUNT(*) FROM arte_ai_outbox WHERE kind = 'DISPATCH' AND delivered = 0
                  AND lease_until <= TIMESTAMPDIFF(MICROSECOND, '1970-01-01 00:00:00', UTC_TIMESTAMP(3)) DIV 1000
                """).mapValue(Long.class).one().block(DEADLINE), "Use an isolated AI Outbox with no unrelated pending messages");
        try {
            seedAiOutboxNotification(owner, firstExecution, firstKey, kind)
                    .then(seedAiOutboxNotification(owner, secondExecution, secondKey, kind)).block(DEADLINE);
            var competing = Mono.zip(outbox.claim(kind, "reactive-dispatch", lease, 1), legacy.claim(kind, "jdbc-dispatch", lease, 1)).block(DEADLINE);
            var first = competing.getT1().getFirst();
            var second = competing.getT2().getFirst();
            assertEquals(Set.of(firstKey, secondKey), Set.of(first.messageId(), second.messageId()));
            assertEquals(StoreOutcome.Code.APPLIED, outbox.validateClaim(second).block(DEADLINE).code());
            assertEquals(StoreOutcome.Code.APPLIED, legacy.validateClaim(first).block(DEADLINE).code());
            var userWindow = db.sql("SELECT requests FROM arte_ai_dispatch_rate WHERE bucket_key = :bucket")
                    .bind("bucket", CanonicalJson.key("dispatch-rate", "user", CanonicalJson.key(owner.tenantId(), owner.subjectId())))
                    .mapValue(Integer.class).one();
            var permits = db.sql("SELECT COUNT(*) FROM arte_ai_dispatch_permit WHERE message_key IN (:first, :second)")
                    .bind("first", firstKey).bind("second", secondKey).mapValue(Long.class).one();
            var rollback = assertThrows(IllegalStateException.class, () -> transactions.required(() ->
                    outbox.acquireDispatchPermit(first, model, limits).doOnNext(decision -> assertTrue(decision.granted()))
                            .then(outbox.acquireDispatchPermit(first, model, limits)).doOnNext(decision -> assertTrue(decision.granted()))
                            .then(userWindow).doOnNext(requests -> assertEquals(1, requests))
                            .then(outbox.acquireDispatchPermit(second, model, limits)).doOnNext(decision -> {
                                assertFalse(decision.granted());
                                assertTrue(decision.retryAfter().isPositive());
                            }).then(outbox.renewClaim(first, lease.plusSeconds(30))).flatMap(renewed -> {
                                assertEquals(StoreOutcome.Code.APPLIED, renewed.code());
                                return db.sql("SELECT lease_until FROM arte_ai_dispatch_permit WHERE message_key = :key")
                                        .bind("key", first.messageId()).mapValue(Long.class).one()
                                        .doOnNext(expiry -> assertEquals(renewed.value().leaseExpiresAt().toEpochMilli(), expiry));
                            }).then(outbox.releaseDispatchPermit(first))
                            .then(outbox.acquireDispatchPermit(second, model, limits)).doOnNext(decision -> assertTrue(decision.granted()))
                            .then(userWindow).doOnNext(requests -> assertEquals(2, requests))
                            .then(Mono.error(new IllegalStateException("rollback permit fixture")))).block(Duration.ofSeconds(45)));
            assertEquals("rollback permit fixture", rollback.getMessage());
            assertEquals(0L, permits.block(DEADLINE));
            assertNull(userWindow.block(DEADLINE));
            assertEquals(StoreOutcome.Code.APPLIED, outbox.defer(first, Duration.ZERO).block(DEADLINE).code());
            var next = outbox.claim(kind, "dispatch-retry", lease, 1).block(DEADLINE).getFirst();
            assertEquals(first.messageId(), next.messageId());
            assertEquals(first.fencingToken() + 1, next.fencingToken());
            assertEquals(StoreOutcome.Code.LEASE_LOST, outbox.acknowledge(first).block(DEADLINE).code());
            assertEquals(StoreOutcome.Code.APPLIED, outbox.acknowledge(next).block(DEADLINE).code());
            assertEquals(StoreOutcome.Code.REPLAYED, legacy.acknowledge(next).block(DEADLINE).code());
        } finally {
            db.sql("DELETE FROM arte_ai_outbox WHERE message_key IN (:first, :second)")
                    .bind("first", firstKey).bind("second", secondKey).then().block(DEADLINE);
        }
    }

    @Test
    void workspaceListAndCountScanMultipleBatchesAndCountOnlyCurrentMembers() {
        var json = new PlatformJson();
        var clock = Clock.systemUTC();
        var rules = new RbacIdentityProvider(null, null, null,
                new PlatformIdentityProperties(true, 0L, List.of()), List::of, clock);
        var identity = new R2dbcRbacIdentityService(db, transactions, rules);
        var directory = new R2dbcWorkspaceDirectoryService(db, transactions, identity, json, clock,
                new PlatformWorkspaceProperties(true, new WorkspaceDirectoryProperties(2, 2, 1, Duration.ofSeconds(1))));
        var auth = authentication(actorCreatedAt, "user:list");
        String subject = directory.directoryActor(auth).block(DEADLINE).principal().subjectId();
        var tenant = RUN + "-workspace-list";
        var scopes = IntStream.range(0, 104).mapToObj(index -> new Scope(tenant, RUN + "-list-%03d".formatted(index))).toList();
        try {
            seedWorkspaceTenant(tenant, subject, json).thenMany(Flux.fromIterable(scopes))
                    .concatMap(scope -> seedDirectoryWorkspace(scope, subject, json, LocalDateTime.of(2025, 1, 1, 0, 0)))
                    .then(db.sql("""
                            UPDATE arte_platform_workspace_member SET state = 1
                            WHERE tenant_id = :tenant AND workspace_id IN (:invisible)
                            """).bind("tenant", tenant)
                            .bind("invisible", List.of(scopes.getFirst().workspaceId(), scopes.get(99).workspaceId(), scopes.get(100).workspaceId())).then())
                    .block(FIXTURE_DEADLINE);
            assertEquals(101L, directory.countAccessible(auth).block(DEADLINE));
            var page = directory.listAccessible(auth, new PageQuery(50, 2)).block(DEADLINE);
            assertEquals(101L, page.total());
            assertEquals(List.of(scopes.get(101), scopes.get(102)), page.records().stream().map(WorkspaceSummary::scope).toList());
            var next = directory.listAccessible(auth, new PageQuery(51, 2)).block(DEADLINE);
            assertEquals(List.of(scopes.getLast()), next.records().stream().map(WorkspaceSummary::scope).toList());
            scopeSql(scopes.getLast(), "DELETE FROM arte_platform_workspace_policy WHERE tenant_id = :tenant AND workspace_id = :workspace")
                    .then().block(DEADLINE);
            assertEquals(PlatformErrorCodeEnum.AUTHORITY_UNAVAILABLE, assertThrows(PlatformException.class,
                    () -> directory.countAccessible(auth).block(DEADLINE)).getCode());
            assertEquals(PlatformErrorCodeEnum.AUTHORITY_UNAVAILABLE, assertThrows(PlatformException.class,
                    () -> directory.listAccessible(auth, new PageQuery(1, 1)).block(DEADLINE)).getCode());
        } finally {
            purgeWorkspaceTenant(tenant, subject).block(FIXTURE_DEADLINE);
        }
    }

    @Test
    void workspaceDirectoryUsesCompositeKeysAndCurrentCapabilitiesBetweenPages() {
        String redisUrl = System.getenv("ARTE_R3_TEST_REDIS_URL");
        assumeTrue(redisUrl != null, "Requires the isolated Redis instance");
        assertTrue(Set.of("127.0.0.1", "localhost").contains(URI.create(redisUrl).getHost()));
        var config = new Config();
        config.useSingleServer().setAddress(redisUrl).setConnectionMinimumIdleSize(1).setConnectionPoolSize(4);
        var redis = Redisson.create(config);
        var json = new PlatformJson();
        var clock = Clock.systemUTC();
        var rules = new RbacIdentityProvider(null, null, null,
                new PlatformIdentityProperties(true, 0L, List.of()), List::of, clock);
        var identity = new R2dbcRbacIdentityService(db, transactions, rules);
        var properties = new PlatformWorkspaceProperties(true, new WorkspaceDirectoryProperties(2, 2, 1, Duration.ofSeconds(1)));
        var directory = new R2dbcWorkspaceDirectoryService(db, transactions, identity, json, clock, properties);
        var cursorPrefix = RUN + ":workspace-directory:";
        var browser = new WorkspaceDirectoryBrowser(directory, new RedisWorkspaceCursorStore(redis.reactive(), json, Duration.ofMinutes(2), cursorPrefix));
        var auth = authentication(actorCreatedAt, "user:list");
        String subject = directory.directoryActor(auth).block(DEADLINE).principal().subjectId();
        var tenant = RUN + "-workspace-directory";
        var scopes = List.of("a", "b", "c", "d").stream().map(suffix -> new Scope(tenant, RUN + "-wd-" + suffix)).toList();
        var other = new Scope(RUN + "-workspace-other", RUN + "-wd-other");
        var query = new WorkspaceBrowseQuery(1, " WORK ", tenant);
        try {
            seedWorkspaceTenant(tenant, subject, json).then(seedWorkspaceTenant(other.tenantId(), subject, json))
                    .thenMany(Flux.concat(Flux.fromIterable(scopes), Mono.just(other)))
                    .concatMap(scope -> seedDirectoryWorkspace(scope, subject, json,
                            LocalDateTime.of(scope.equals(other) ? 2026 : 2025, 1, 1, 0, 0))).then()
                    .then(db.sql("""
                            INSERT INTO arte_platform_workspace_preference (subject_id, default_tenant_id, default_workspace_id, favorites, version)
                            VALUES (:subject, :tenant, :workspace, '{"scopes":[]}', 0)
                            """).bind("subject", subject).bind("tenant", tenant)
                            .bind("workspace", scopes.getFirst().workspaceId()).then()).block(FIXTURE_DEADLINE);
            var first = browser.browse(auth, null, query).block(DEADLINE);
            assertEquals(List.of(scopes.getFirst()), first.records().stream().map(WorkspaceSummary::scope).toList());
            assertTrue(first.records().getFirst().defaultWorkspace());
            assertTrue(first.records().getFirst().identity().createdByMe());
            assertEquals("fixture tenant", first.records().getFirst().identity().tenantName());
            assertThrows(IllegalArgumentException.class, () -> browser.browse(auth, first.nextCursor(),
                    new WorkspaceBrowseQuery(1, "work", other.tenantId())).block(DEADLINE));
            scopeSql(scopes.get(1), "UPDATE arte_platform_workspace_member SET state = 1 WHERE tenant_id = :tenant AND workspace_id = :workspace")
                    .then().block(DEADLINE);
            scopeSql(scopes.get(2), "UPDATE arte_platform_workspace SET state = :state WHERE tenant_id = :tenant AND id = :workspace")
                    .bind("state", WorkspaceStateEnum.CLOSING.getValue()).then().block(DEADLINE);
            scopeSql(scopes.get(3), "UPDATE arte_platform_workspace SET state = :state WHERE tenant_id = :tenant AND id = :workspace")
                    .bind("state", WorkspaceStateEnum.ARCHIVED.getValue()).then().block(DEADLINE);
            var hidden = browser.browse(auth, first.nextCursor(), query).block(DEADLINE);
            assertTrue(hidden.records().isEmpty());
            assertFalse(hidden.exhausted());
            var last = browser.browse(auth, hidden.nextCursor(), query).block(DEADLINE);
            assertEquals(scopes.getLast(), last.records().getFirst().scope());
            assertEquals(WorkspaceStateEnum.ARCHIVED, last.records().getFirst().state());
            assertTrue(last.exhausted());
            scopeSql(scopes.get(3), "DELETE FROM arte_platform_workspace_policy WHERE tenant_id = :tenant AND workspace_id = :workspace")
                    .then().block(DEADLINE);
            assertEquals(PlatformErrorCodeEnum.AUTHORITY_UNAVAILABLE, assertThrows(PlatformException.class,
                    () -> browser.browse(auth, hidden.nextCursor(), query).block(DEADLINE)).getCode());
        } finally {
            try {
                db.sql("DELETE FROM arte_platform_workspace_preference WHERE subject_id = :subject").bind("subject", subject).then()
                        .then(purgeWorkspaceTenantRows(other.tenantId())).then(purgeWorkspaceTenant(tenant, subject)).block(FIXTURE_DEADLINE);
            } finally {
                redis.shutdown();
            }
        }
    }

    @Test
    void workspaceDisplayChecksPreserveBatchOrderAndCurrentAuthority() {
        var clock = Clock.systemUTC();
        var json = new PlatformJson();
        var rules = new RbacIdentityProvider(null, null, null,
                new PlatformIdentityProperties(true, 0L, List.of()), List::of, clock);
        var identity = new R2dbcRbacIdentityService(db, transactions, rules);
        var display = new R2dbcWorkspaceDisplayAccess(db, transactions, json, identity, clock);
        var auth = authentication(actorCreatedAt, "EnvironmentTenants:update");
        String subject = transactions.required(() -> identity.requireCurrentActor(auth))
                .block(DEADLINE).actor().principal().subjectId();
        var scope = new Scope(RUN + "-display-space", RUN + "-display-workspace");
        var personal = new Scope(RUN + "-display-personal", RUN + "-display-default");
        var absent = new Scope(RUN + "-display-absent", scope.workspaceId());
        var read = DefaultAuthorizationService.workspaceRequest(scope, PlatformActions.WORKSPACE_READ, "http-display");
        var update = DefaultAuthorizationService.tenantRequest(scope.tenantId(), PlatformActions.TENANT_UPDATE, "http-display");
        var invalid = DefaultAuthorizationService.workspaceRequest(scope, new Action("unknown:display"), "http-display");
        var wrongType = DefaultAuthorizationService.workspaceRequest(scope, PlatformActions.TENANT_READ, "http-display");
        var archive = DefaultAuthorizationService.workspaceRequest(personal, PlatformActions.WORKSPACE_ARCHIVE, "http-display");
        var missing = DefaultAuthorizationService.workspaceRequest(absent, PlatformActions.WORKSPACE_READ, "http-display");
        var reconcile = DefaultAuthorizationService.workspaceRequest(scope, PlatformActions.WORKSPACE_RECONCILE, "http-display");
        try {
            seedWorkspaceTenant(scope.tenantId(), subject, json)
                    .then(seedWorkspaceTenant(personal.tenantId(), subject, json))
                    .then(db.sql("""
                            UPDATE arte_platform_tenant SET type = 0, personal_subject_id = :subject WHERE id = :tenant
                            """).bind("subject", subject).bind("tenant", personal.tenantId()).then())
                    .then(seedDirectoryWorkspace(scope, subject, json, actorCreatedAt))
                    .then(seedDirectoryWorkspace(personal, subject, json, actorCreatedAt))
                    .then(scopeSql(personal, """
                            INSERT INTO arte_platform_workspace_preference (subject_id, default_tenant_id, default_workspace_id, favorites, version)
                            VALUES (:subject, :tenant, :workspace, '{"scopes":[]}', 0)
                            """).bind("subject", subject).then()).block(FIXTURE_DEADLINE);

            var batch = display.batchCheck(auth, List.of(archive, read, update, missing, invalid, wrongType, read)).block(DEADLINE);
            assertEquals(List.of(AccessReasonEnum.POLICY_DENIED, AccessReasonEnum.ALLOWED, AccessReasonEnum.ACTION_NOT_GRANTED,
                            AccessReasonEnum.NOT_FOUND, AccessReasonEnum.UNKNOWN_ACTION, AccessReasonEnum.ACTION_NOT_GRANTED, AccessReasonEnum.ALLOWED),
                    batch.stream().map(AccessDecision::reason).toList());
            assertEquals(4L, batch.get(1).versions().workspaceEpoch());
            assertNull(batch.getFirst().versions());

            grant(ACTOR, "user_to_operation", "EnvironmentTenants:update").block(DEADLINE);
            assertTrue(display.check(auth, update).block(DEADLINE).allowed());
            scopeSql(scope, "UPDATE arte_platform_workspace SET state = :state WHERE tenant_id = :tenant AND id = :workspace")
                    .bind("state", WorkspaceStateEnum.CLOSING.getValue()).then().block(DEADLINE);
            var closing = display.batchCheck(auth, List.of(read, reconcile)).block(DEADLINE);
            assertEquals(List.of(AccessReasonEnum.LIFECYCLE_DENIED, AccessReasonEnum.ALLOWED), closing.stream().map(AccessDecision::reason).toList());
            scopeSql(scope, "UPDATE arte_platform_workspace_member SET state = 1 WHERE tenant_id = :tenant AND workspace_id = :workspace")
                    .then().block(DEADLINE);
            assertEquals(AccessReasonEnum.NOT_FOUND, display.check(auth, reconcile).block(DEADLINE).reason());

            db.sql("DELETE FROM arte_platform_tenant_policy WHERE tenant_id = :tenant").bind("tenant", personal.tenantId()).then().block(DEADLINE);
            assertEquals(AccessReasonEnum.AUTHORITY_UNAVAILABLE, display.check(auth, archive).block(DEADLINE).reason());
            assertEquals(PlatformErrorCodeEnum.UNAUTHENTICATED, assertThrows(PlatformException.class,
                    () -> display.check(authentication(actorCreatedAt.plusSeconds(1), "EnvironmentTenants:update"), update).block(DEADLINE)).getCode());
        } finally {
            db.sql("DELETE FROM arte_platform_workspace_preference WHERE subject_id = :subject").bind("subject", subject).then()
                    .then(purgeWorkspaceTenantRows(scope.tenantId())).then(purgeWorkspaceTenant(personal.tenantId(), subject))
                    .block(FIXTURE_DEADLINE);
        }
    }

    private static Mono<Void> seedDirectoryWorkspace(Scope scope, String subject, PlatformJson json, LocalDateTime createdAt) {
        String rules = json.write(DefaultWorkspacePolicies.conservativePersonalDefaults().personalTenant(scope.tenantId()).rules());
        return scopeSql(scope, """
                        INSERT INTO arte_platform_workspace (tenant_id, id, name, description, state, created_by, version, auth_epoch, created_at, updated_at)
                        VALUES (:tenant, :workspace, 'work fixture', '', 0, :subject, 0, 4, :createdAt, :createdAt)
                        """).bind("subject", subject).bind("createdAt", createdAt).then()
                .then(scopeSql(scope, """
                        INSERT INTO arte_platform_workspace_member (id, tenant_id, workspace_id, subject_id, subject_digest,
                            workspace_created_at, role, state, generation, version)
                        VALUES (:id, :tenant, :workspace, :subject, :digest, :createdAt, 0, 0, 0, 0)
                        """).bind("id", scope.tenantId() + "-" + scope.workspaceId()).bind("subject", subject)
                        .bind("digest", ContentDigests.sha256(subject)).bind("createdAt", createdAt).then())
                .then(scopeSql(scope, """
                        INSERT INTO arte_platform_workspace_policy (tenant_id, workspace_id, rules, policy_schema_version, role_preset_version, version)
                        VALUES (:tenant, :workspace, :rules, 1, 1, 0)
                        """).bind("rules", rules).then());
    }

    @Test
    void tenantDirectoryResumesPastRevokedMembershipAndEnforcesTheOriginalBudget() {
        String redisUrl = System.getenv("ARTE_R3_TEST_REDIS_URL");
        assumeTrue(redisUrl != null, "Requires the isolated Redis instance");
        assertTrue(Set.of("127.0.0.1", "localhost").contains(URI.create(redisUrl).getHost()));
        var config = new Config();
        config.useSingleServer().setAddress(redisUrl).setConnectionMinimumIdleSize(1).setConnectionPoolSize(4);
        var redis = Redisson.create(config);
        var json = new PlatformJson();
        var clock = Clock.systemUTC();
        var rules = new RbacIdentityProvider(null, null, null,
                new PlatformIdentityProperties(true, 0L, List.of()), List::of, clock);
        var identity = new R2dbcRbacIdentityService(db, transactions, rules);
        var governance = new R2dbcTenantGovernanceService(db, transactions, identity,
                new R2dbcCommandReceiptStore(db, transactions, json), context.getBean(PublicOutboxStore.class), json,
                () -> UUID.randomUUID().toString(), clock, false, null);
        var cursorPrefix = RUN + ":tenant-directory:";
        var browser = new TenantDirectoryBrowser(governance, new RedisWorkspaceCursorStore(redis.reactive(), json, Duration.ofMinutes(2), cursorPrefix),
                new WorkspaceBrowseBudget(2, 2, 1, Duration.ofSeconds(1)));
        var auth = authentication(actorCreatedAt, "user:list");
        String subject = governance.directoryActor(auth).block(DEADLINE).principal().subjectId();
        var tenants = List.of(RUN + "-dir-a", RUN + "-dir-b", RUN + "-dir-c", RUN + "-dir-d");
        var query = new TenantBrowseQuery(1, " FIXTURE ", TenantTypeEnum.ORGANIZATION);
        try {
            Flux.fromIterable(tenants).concatMap(tenant -> seedWorkspaceTenant(tenant, subject, json)).then().block(FIXTURE_DEADLINE);
            db.sql("UPDATE arte_platform_tenant_member SET role = :guest WHERE tenant_id = :id")
                    .bind("guest", TenantRoleEnum.GUEST.getValue()).bind("id", tenants.get(1)).then().block(DEADLINE);
            var first = browser.browse(auth, null, query).block(DEADLINE);
            assertEquals(List.of(tenants.getFirst()), first.records().stream().map(TenantDirectoryViews.Summary::id).toList());
            assertFalse(first.exhausted());
            assertThrows(IllegalArgumentException.class, () -> browser.browse(auth, first.nextCursor(),
                    new TenantBrowseQuery(1, "fixture", TenantTypeEnum.PERSONAL)).block(DEADLINE));
            db.sql("UPDATE arte_platform_tenant_member SET state = 1 WHERE tenant_id = :id")
                    .bind("id", tenants.get(2)).then().block(DEADLINE);
            var hidden = browser.browse(auth, first.nextCursor(), query).block(DEADLINE);
            assertTrue(hidden.records().isEmpty());
            assertFalse(hidden.exhausted());
            var last = browser.browse(auth, hidden.nextCursor(), query).block(DEADLINE);
            assertEquals(List.of(tenants.getLast()), last.records().stream().map(TenantDirectoryViews.Summary::id).toList());
            assertTrue(last.exhausted());
            assertNull(last.nextCursor());
            db.sql("DELETE FROM arte_platform_tenant_policy WHERE tenant_id = :id").bind("id", tenants.getLast()).then().block(DEADLINE);
            assertEquals(PlatformErrorCodeEnum.AUTHORITY_UNAVAILABLE, assertThrows(PlatformException.class,
                    () -> browser.browse(auth, hidden.nextCursor(), query).block(DEADLINE)).getCode());
        } finally {
            try {
                Flux.fromIterable(tenants).concatMap(R2dbcMySqlIT::purgeWorkspaceTenantRows).then()
                        .then(db.sql("DELETE FROM arte_platform_principal_identity WHERE subject_id = :subject").bind("subject", subject).then())
                        .block(FIXTURE_DEADLINE);
            } finally {
                redis.shutdown();
            }
        }
    }

    @Test
    void resourceTagTreeReadsPathsAndRevalidatesArchiveAuthorization() {
        var rules = new RbacIdentityProvider(null, null, null,
                new PlatformIdentityProperties(true, 0L, List.of()), List::of, Clock.systemUTC());
        var identities = new R2dbcRbacIdentityService(db, transactions, rules);
        var json = new PlatformJson();
        var tags = new com.arte.app.platform.tag.R2dbcResourceTagQueries(db, transactions, identities, json, Clock.systemUTC());
        var environment = new org.springframework.mock.env.MockEnvironment().withProperty("arte.article.writing.enabled", "true")
                .withProperty("arte.platform.identity.enabled", "true").withProperty("arte.platform.persistence.enabled", "true")
                .withProperty("arte.platform.workspace.enabled", "true")
                .withProperty("arte.article.organization.enabled", "true").withProperty("arte.article.search.enabled", "true");
        var receipts = new R2dbcCommandReceiptStore(db, transactions, json);
        var outbox = context.getBean(PublicOutboxStore.class);
        PlatformIdGenerator ids = () -> UUID.randomUUID().toString();
        var tagWrites = new com.arte.app.platform.tag.R2dbcResourceTagCommands(db, tags, new R2dbcCommandReceiptStore(db, transactions, json),
                outbox, ids, Clock.systemUTC(), environment);
        var bindings = new com.arte.app.platform.article.R2dbcArticleTagBindings(db, transactions, tags, receipts, json, ids,
                outbox, Clock.systemUTC(), environment);
        var articleWrites = new R2dbcArticleRevisionCommands(db, transactions, identities, receipts, json, ids, outbox,
                new ArticleDocumentCodec(ArticleContentLimits.defaults()), Clock.systemUTC(), true, false, true, false, false, false, false,
                new StaticListableBeanFactory().getBeanProvider(com.arte.article.spi.ArticlePrivateObjectStore.class));
        var auth = authentication(actorCreatedAt, "user:list");
        String subject = transactions.required(() -> identities.requireCurrentActor(auth)).block(DEADLINE).actor().principal().subjectId();
        var scope = new Scope(RUN + "-tag-tenant", RUN + "-tag-space");
        String root = RUN + "-tag-root";
        String plain = RUN + "-tag-plain";
        String child = RUN + "-tag-child";
        String archive = RUN + "-tag-archive";
        var page = new PageQuery(1, 10);
        try {
            seedRenameWorkspace(scope, subject, json).then(scopeSql(scope, """
                    INSERT INTO arte_platform_tag (tenant_id, workspace_id, id, parent_id, sort_rank, name, normalized_name, state,
                        version, created_by, created_at, archived_at)
                    VALUES (:tenant, :workspace, :root, NULL, 2, 'Root', 'root', 'ACTIVE', 1, :actor, '2026-01-01', NULL),
                           (:tenant, :workspace, :plain, NULL, 1, 'Other', 'other', 'ACTIVE', 0, :actor, '2026-01-01', NULL),
                           (:tenant, :workspace, :child, :root, 1, 'Budget_%', 'budget_%', 'ACTIVE', 1, :actor, '2026-01-01', NULL),
                           (:tenant, :workspace, :archive, :root, 3, 'Past', 'past', 'ARCHIVED', 2, :actor, '2026-01-01', '2026-02-01')
                    """).bind("root", root).bind("plain", plain).bind("child", child).bind("archive", archive).bind("actor", subject).then())
                    .block(DEADLINE);
            var roots = tags.list(auth, scope, null, new PageQuery(2, 1)).block(DEADLINE);
            assertEquals(2L, roots.total());
            assertEquals(root, roots.records().getFirst().id());
            assertTrue(roots.records().getFirst().hasChildren());
            var childView = tags.list(auth, scope, root, page).block(DEADLINE).records().getFirst();
            assertEquals(child, childView.id());
            assertEquals(List.of(root), childView.path().stream().map(com.arte.core.pojo.tag.ResourceTags.PathItem::id).toList());
            assertEquals(List.of(childView), tags.search(auth, scope, "_%", false, page).block(DEADLINE).records());
            assertEquals(childView, tags.get(auth, scope, child).block(DEADLINE));
            assertEquals(3L, tags.search(auth, scope, null, false, page).block(DEADLINE).total());
            assertEquals(4L, tags.search(auth, scope, null, true, page).block(DEADLINE).total());
            assertEquals(archive, tags.listArchived(auth, scope, "ＰＡＳＴ", page).block(DEADLINE).records().getFirst().id());
            assertEquals(PlatformErrorCodeEnum.NOT_FOUND, assertThrows(PlatformException.class, () -> tags.list(auth, scope, archive, page)
                    .block(DEADLINE)).getCode());
            var createMeta = new CommandMeta(RUN + "-tag-create", RUN);
            assertEquals(PlatformErrorCodeEnum.TAG_NAME_CONFLICT, assertThrows(PlatformException.class, () ->
                    tagWrites.create(auth, scope, root, "ＢＵＤＧＥＴ＿％", createMeta).block(DEADLINE)).getCode());
            var created = Mono.zip(tagWrites.create(auth, scope, plain, "New", createMeta), tagWrites.create(auth, scope, plain, "New", createMeta))
                    .block(FIXTURE_DEADLINE);
            var tag = created.getT1().value();
            assertEquals(Set.of(CommandDeliveryEnum.APPLIED, CommandDeliveryEnum.REPLAYED),
                    Set.of(created.getT1().delivery(), created.getT2().delivery()));
            assertEquals(created.getT1().operationId(), created.getT2().operationId());
            assertEquals(List.of(new com.arte.core.pojo.tag.ResourceTags.BranchChange(plain, 1, 0, true)), tag.branchChanges());
            assertEquals(0L, tag.rank());
            var archiveMeta = new CommandMeta(RUN + "-tag-archive-new", RUN);
            assertEquals(PlatformErrorCodeEnum.TAG_HAS_ACTIVE_CHILDREN, assertThrows(PlatformException.class, () ->
                    tagWrites.archive(auth, scope, plain, 0, archiveMeta).block(DEADLINE)).getCode());
            assertEquals("tag archive rollback", assertThrows(IllegalStateException.class, () -> transactions.required(() ->
                    tagWrites.archive(auth, scope, tag.id(), 0, archiveMeta).then(Mono.error(new IllegalStateException("tag archive rollback"))))
                    .block(DEADLINE)).getMessage());
            assertTrue(tags.get(auth, scope, plain).block(DEADLINE).hasChildren());
            var archived = tagWrites.archive(auth, scope, tag.id(), 0, archiveMeta).block(DEADLINE);
            assertEquals(1L, archived.resultVersion());
            assertNotNull(archived.value().archivedAt());
            assertFalse(archived.value().branchChanges().getFirst().hasChildren());
            var restoreMeta = new CommandMeta(RUN + "-tag-restore-new", RUN);
            assertEquals(PlatformErrorCodeEnum.TAG_INVALID_PARENT, assertThrows(PlatformException.class, () ->
                    tagWrites.restore(auth, scope, tag.id(), tag.id(), 1, restoreMeta).block(DEADLINE)).getCode());
            var restored = tagWrites.restore(auth, scope, tag.id(), root, 1, restoreMeta).block(DEADLINE);
            assertEquals(2L, restored.resultVersion());
            assertEquals(root, restored.value().parentId());
            assertNull(restored.value().archivedAt());
            assertEquals(3L, countOrganizationRows("arte_platform_command", "tenant_id", scope.tenantId()));
            assertEquals(3L, countOrganizationRows("arte_platform_audit", "tenant_id", scope.tenantId()));
            assertEquals(3L, db.sql("""
                    SELECT COUNT(*) FROM arte_platform_outbox WHERE event_type IN ('tag:tree:create', 'tag:tree:archive', 'tag:tree:restore')
                      AND JSON_UNQUOTE(JSON_EXTRACT(event, '$.scope.tenantId')) = :tenant
                    """).bind("tenant", scope.tenantId()).mapValue(Long.class).one().block(DEADLINE));
            var tagMove = new com.arte.core.pojo.tag.ResourceTags.Move(child, 1, root, com.arte.core.pojo.tag.ResourceTags.Placement.AFTER, tag.id(), 2L);
            var moveMeta = new CommandMeta(RUN + "-tag-move", RUN);
            assertEquals("tag move rollback", assertThrows(IllegalStateException.class, () -> transactions.required(() ->
                    tagWrites.move(auth, scope, tagMove, moveMeta).then(Mono.error(new IllegalStateException("tag move rollback"))))
                    .block(DEADLINE)).getMessage());
            var moved = tagWrites.move(auth, scope, tagMove, moveMeta).block(DEADLINE);
            assertEquals(2L, moved.resultVersion());
            assertEquals(List.of(tag.id(), child), tags.list(auth, scope, root, page).block(DEADLINE).records().stream()
                    .map(com.arte.core.pojo.tag.ResourceTags.Node::id).toList());
            assertEquals(List.of(new com.arte.core.pojo.tag.ResourceTags.BranchChange(tag.id(), 0, 3, false),
                    new com.arte.core.pojo.tag.ResourceTags.BranchChange(root, 2, 1, true)), moved.value().branchChanges());
            assertEquals(CommandDeliveryEnum.REPLAYED, tagWrites.move(auth, scope, tagMove, moveMeta).block(DEADLINE).delivery());
            assertEquals(PlatformErrorCodeEnum.VERSION_CONFLICT, assertThrows(PlatformException.class, () ->
                    tagWrites.move(auth, scope, new com.arte.core.pojo.tag.ResourceTags.Move(child, 2, root,
                            com.arte.core.pojo.tag.ResourceTags.Placement.BEFORE, tag.id(), 2L), new CommandMeta(RUN + "-tag-stale-sibling", RUN))
                            .block(DEADLINE)).getCode());

            String article = RUN + "-tag-search-article";
            scopeSql(scope, """
                    INSERT INTO arte_article_document (id, tenant_id, workspace_id, state, title, author_display, current_revision, version,
                        created_by, updated_by, created_at, updated_at)
                    VALUES (:article, :tenant, :workspace, 'ACTIVE', 'Tag scope', :actor, 1, 2, :actor, :actor, '2026-01-01', '2026-01-01')
                    """).bind("article", article).bind("actor", subject).then().then(scopeSql(scope, """
                            INSERT INTO arte_platform_resource_tag (binding_key, tenant_id, workspace_id, resource_type, resource_id, tag_id, bound_by, bound_at)
                            VALUES (:key, :tenant, :workspace, 'article', :article, :tag, :actor, '2026-01-01')
                            """).bind("key", ContentDigests.sha256(article)).bind("article", article).bind("tag", tag.id()).bind("actor", subject).then())
                    .then(scopeSql(scope, """
                            INSERT INTO arte_article_search_work (kind, resource_id, tenant_id, workspace_id, source_version, state,
                                attempts, run_at, lease_until, fencing)
                            VALUES ('PRIVATE', :article, :tenant, :workspace, 2, 'RUNNING', 1, '2026-01-01', '2030-01-01', 5)
                            """).bind("article", article).then()).block(DEADLINE);
            var renameMeta = new CommandMeta(RUN + "-tag-rename", RUN);
            assertEquals("tag rename rollback", assertThrows(IllegalStateException.class, () -> transactions.required(() ->
                    tagWrites.rename(auth, scope, tag.id(), "Renamed", 3, renameMeta).then(Mono.error(new IllegalStateException("tag rename rollback"))))
                    .block(DEADLINE)).getMessage());
            assertEquals("New", tags.get(auth, scope, tag.id()).block(DEADLINE).name());
            assertEquals(5L, db.sql("SELECT fencing FROM arte_article_search_work WHERE kind = 'PRIVATE' AND resource_id = :article")
                    .bind("article", article).mapValue(Long.class).one().block(DEADLINE));
            var renamed = tagWrites.rename(auth, scope, tag.id(), "Renamed", 3, renameMeta).block(DEADLINE);
            assertEquals("Renamed", renamed.value().name());
            assertEquals(4L, renamed.resultVersion());
            assertEquals(Map.of("state", "PENDING", "fencing", 6L, "source_version", 2L), db.sql("""
                    SELECT state, fencing, source_version FROM arte_article_search_work WHERE kind = 'PRIVATE' AND resource_id = :article
                    """).bind("article", article).fetch().one().block(DEADLINE));
            assertEquals(CommandDeliveryEnum.REPLAYED, tagWrites.rename(auth, scope, tag.id(), "Renamed", 3, renameMeta).block(DEADLINE).delivery());
            String visibleArticle = articleWrites.create(auth, new ArticleContracts.Create(new CommandMeta(RUN + "-tag-visible-article", RUN), scope, null,
                    "Visible", ResourceAclIntegrationTest.articleDocument("标签"))).block(DEADLINE).value().articleId();
            var articleType = com.arte.core.constant.platform.PlatformResourceTypes.ARTICLE;
            var taggedResource = new ResourceRef(scope.tenantId(), articleType, visibleArticle);
            var target = new com.arte.core.pojo.tag.ResourceTags.Target(scope, taggedResource);
            var bindMeta = new CommandMeta(RUN + "-bind-tag", RUN);
            assertEquals(PlatformErrorCodeEnum.TAG_ARCHIVED, assertThrows(PlatformException.class, () ->
                    bindings.set(auth, target, List.of(archive), 1, bindMeta).block(DEADLINE)).getCode());
            assertEquals("tag binding rollback", assertThrows(IllegalStateException.class, () -> transactions.required(() ->
                    bindings.set(auth, target, List.of(tag.id()), 1, bindMeta).then(Mono.error(new IllegalStateException("tag binding rollback"))))
                    .block(DEADLINE)).getMessage());
            assertEquals(1L, bindings.get(auth, target).block(DEADLINE).resourceVersion());
            assertTrue(bindings.get(auth, target).block(DEADLINE).tags().isEmpty());
            var bound = bindings.set(auth, target, List.of(tag.id(), tag.id()), 1, bindMeta).block(DEADLINE);
            assertEquals(2L, bound.resultVersion());
            assertEquals(bound.value(), bindings.get(auth, target).block(DEADLINE));
            assertEquals("Renamed", bound.value().tags().getFirst().name());
            assertEquals(List.of(root), bound.value().tags().getFirst().path().stream()
                    .map(com.arte.core.pojo.tag.ResourceTags.PathItem::id).toList());
            var tagged = bindings.resources(auth, scope, tag.id(), null, page).block(DEADLINE);
            assertEquals(1L, tagged.total());
            assertEquals(List.of(taggedResource), tagged.records());
            var feed = new R2dbcArticleWritingQueries(db, transactions, identities, receipts, articleWrites, json, false, environment);
            var home = new ArticleContracts.HomeQuery(List.of(scope), null, 1);
            var all = com.arte.article.contract.ArticleOrganization.FeedView.ALL;
            var selection = new com.arte.article.contract.ArticleSearch.TagSelection(scope, tag.id());
            var taggedFeed = feed.feed(auth, home, all, "renamed", selection).block(DEADLINE);
            assertEquals(List.of(visibleArticle), taggedFeed.items().stream().map(ArticleWriting.Summary::articleId).toList());
            assertNotNull(taggedFeed.nextCursor());
            var next = new ArticleContracts.HomeQuery(List.of(scope), taggedFeed.nextCursor(), 1);
            assertEquals(new ArticleWriting.Feed(List.of(), null), feed.feed(auth, next, all, "renamed", selection).block(DEADLINE));
            assertThrows(IllegalArgumentException.class, () -> feed.feed(auth, next, all, null, selection).block(DEADLINE));
            assertEquals(com.arte.article.contract.ArticleErrorCode.NOT_FOUND,
                    assertThrows(com.arte.article.contract.ArticleFailure.class, () -> feed.feed(auth, home, all, null,
                            new com.arte.article.contract.ArticleSearch.TagSelection(scope, "missing-tag")).block(DEADLINE)).code());
            assertEquals(2L, db.sql("SELECT source_version FROM arte_article_search_work WHERE kind = 'PRIVATE' AND resource_id = :id")
                    .bind("id", visibleArticle).mapValue(Long.class).one().block(DEADLINE));
            db.sql("""
                    DELETE FROM arte_platform_resource_grant WHERE resource_key = :key AND JSON_UNQUOTE(JSON_EXTRACT(payload, '$.action')) = 'article:edit'
                    """).bind("key", PlatformJson.resourceKey(taggedResource)).then().block(DEADLINE);
            assertEquals(CommandDeliveryEnum.REPLAYED, bindings.set(auth, target, List.of(tag.id()), 1, bindMeta).block(DEADLINE).delivery());
            assertEquals(PlatformErrorCodeEnum.ACCESS_DENIED, assertThrows(PlatformException.class, () ->
                    bindings.set(auth, target, List.of(), 2, new CommandMeta(RUN + "-denied-binding", RUN)).block(DEADLINE)).getCode());
            scopeSql(scope, "UPDATE arte_platform_workspace_member SET role = :member WHERE tenant_id = :tenant AND workspace_id = :workspace")
                    .bind("member", WorkspaceRoleEnum.MEMBER.getValue()).then().block(DEADLINE);
            assertEquals(PlatformErrorCodeEnum.ACCESS_DENIED, assertThrows(PlatformException.class, () -> tags.listArchived(auth, scope, null, page)
                    .block(DEADLINE)).getCode());
            assertEquals(5L, tags.search(auth, scope, null, true, page).block(DEADLINE).total());
            assertEquals(PlatformErrorCodeEnum.ACCESS_DENIED, assertThrows(PlatformException.class, () ->
                    tagWrites.restore(auth, scope, tag.id(), root, 1, restoreMeta).block(DEADLINE)).getCode());
            scopeSql(scope, "UPDATE arte_platform_workspace_member SET state = 1 WHERE tenant_id = :tenant AND workspace_id = :workspace")
                    .then().block(DEADLINE);
            assertEquals(PlatformErrorCodeEnum.NOT_FOUND, assertThrows(PlatformException.class, () -> tags.get(auth, scope, child).block(DEADLINE)).getCode());
        } finally {
            db.sql("""
                    DELETE FROM arte_platform_resource_grant WHERE resource_key IN
                        (SELECT resource_key FROM arte_platform_resource_access WHERE tenant_id = :tenant)
                    """).bind("tenant", scope.tenantId()).then()
                    .then(scopeSql(scope, "DELETE FROM arte_platform_resource_access WHERE tenant_id = :tenant AND workspace_id = :workspace").then())
                    .then(scopeSql(scope, "DELETE FROM arte_platform_resource_tag WHERE tenant_id = :tenant AND workspace_id = :workspace").then())
                    .then(scopeSql(scope, "DELETE FROM arte_article_search_work WHERE tenant_id = :tenant AND workspace_id = :workspace").then())
                    .then(scopeSql(scope, "DELETE FROM arte_article_notice WHERE tenant_id = :tenant AND workspace_id = :workspace").then())
                    .then(scopeSql(scope, "DELETE FROM arte_article_location WHERE tenant_id = :tenant AND workspace_id = :workspace").then())
                    .then(scopeSql(scope, "DELETE FROM arte_article_revision WHERE tenant_id = :tenant AND workspace_id = :workspace").then())
                    .then(scopeSql(scope, "DELETE FROM arte_article_document WHERE tenant_id = :tenant AND workspace_id = :workspace").then())
                    .then(scopeSql(scope, "UPDATE arte_platform_tag SET parent_id = NULL WHERE tenant_id = :tenant AND workspace_id = :workspace").then())
                    .then(scopeSql(scope, "DELETE FROM arte_platform_tag WHERE tenant_id = :tenant AND workspace_id = :workspace").then())
                    .then(purgeWorkspaceTenant(scope.tenantId(), subject)).block(FIXTURE_DEADLINE);
        }
    }

    @Test
    void tenantGovernanceLocksPermissionsAndCommitsTenantAuditOutboxAndReceiptTogether() {
        var source = context.getBean(DataSource.class);
        var accounts = new RbacAccountReader(source, new RbacAccountMapperConfiguration().identityUserMapper(source));
        var legacy = new RbacIdentityProvider(accounts, new JdbcPrincipalIdentityStore(source, accounts),
                new TransactionTemplate(new DataSourceTransactionManager(source)),
                new PlatformIdentityProperties(true, 0L, List.of()), List::of, Clock.systemUTC());
        var json = new PlatformJson();
        var identity = new R2dbcRbacIdentityService(db, transactions, legacy);
        var receipts = new R2dbcCommandReceiptStore(db, transactions, json);
        var outbox = context.getBean(PublicOutboxStore.class);
        var template = new OrganizationTenantPolicyTemplate(7L,
                new PolicyRules(Set.of(), Map.of(), false, false, Set.of(), Set.of(), Set.of(), Set.of(), Set.of(), Set.of()), false, 1, 1);
        PlatformIdGenerator ids = () -> UUID.randomUUID().toString();
        var service = new R2dbcTenantGovernanceService(db, transactions, identity, receipts, outbox, json, ids,
                Clock.systemUTC(), true, template);
        var auth = authentication(actorCreatedAt, "EnvironmentTenants:create");
        var command = new TenantCommands.CreateOrganization(new CommandMeta(RUN + "-org", RUN), RUN + "-org");
        try {
            assertEquals(PlatformErrorCodeEnum.UNAUTHENTICATED, assertThrows(PlatformException.class, () ->
                    service.creationOptions(authentication(actorCreatedAt.plusSeconds(1), "EnvironmentTenants:create"))
                            .block(DEADLINE)).getCode());
            assertFalse(service.creationOptions(auth).block(DEADLINE).organizationAllowed(),
                    "Authorities in the Servlet principal cannot grant organization creation");
            assertEquals(PlatformErrorCodeEnum.ACCESS_DENIED,
                    assertThrows(PlatformException.class, () -> service.create(auth, command).block(DEADLINE)).getCode());
            db.sql("""
                            INSERT INTO arte_rbac_role (role_code, role_name, status, create_by, update_by)
                            VALUES (:role, :role, '1', :audit, :audit)
                            """).bind("role", ROLE).bind("audit", RUN).then()
                    .then(grant(ACTOR, "user_to_role", ROLE))
                    .then(grant(ROLE, "role_to_operation", "EnvironmentTenants:create")).block(DEADLINE);
            assertTrue(service.creationOptions(auth).block(DEADLINE).organizationAllowed());

            var concurrent = Mono.zip(service.create(auth, command), service.create(auth, command)).block(DEADLINE);
            assertNotNull(concurrent);
            var first = concurrent.getT1();
            var second = concurrent.getT2();
            assertEquals(Set.of(CommandDeliveryEnum.APPLIED, CommandDeliveryEnum.REPLAYED), Set.of(first.delivery(), second.delivery()));
            assertEquals(first.operationId(), second.operationId());
            assertEquals(first.value(), second.value());
            assertEquals(first.acceptedAt(), second.acceptedAt());
            var creationReceipt = service.receipt(auth, first.operationId()).block(DEADLINE);
            assertEquals(CommandDeliveryEnum.REPLAYED, creationReceipt.delivery());
            assertEquals(first.value(), creationReceipt.value());
            assertEquals(first.acceptedAt(), creationReceipt.acceptedAt());
            String subject = legacy.actor(auth).principal().subjectId();
            assertEquals(subject, db.sql("SELECT created_by FROM arte_platform_tenant WHERE id = :tenant")
                    .bind("tenant", first.value().id()).mapValue(String.class).one().block(DEADLINE));
            assertEquals(1L, countOrganizationRows("arte_platform_tenant", "created_by", subject));
            assertEquals(1L, countOrganizationRows("arte_platform_tenant_member", "tenant_id", first.value().id()));
            assertEquals(1L, countOrganizationRows("arte_platform_tenant_policy", "tenant_id", first.value().id()));
            assertEquals(1L, countOrganizationRows("arte_platform_command", "operation_id", first.operationId()));
            assertEquals(1L, countOrganizationRows("arte_platform_audit", "operation_id", first.operationId()));
            assertEquals(1L, countOrganizationEvents(first.operationId()));
            assertEquals(PlatformErrorCodeEnum.IDEMPOTENCY_CONFLICT, assertThrows(PlatformException.class,
                    () -> service.create(auth, new TenantCommands.CreateOrganization(command.meta(), RUN + "-different"))
                            .block(DEADLINE)).getCode());

            var failAtReceipt = new AtomicInteger();
            var failing = new R2dbcTenantGovernanceService(db, transactions, identity, receipts, outbox, json,
                    () -> failAtReceipt.getAndIncrement() == 0 ? first.operationId() : ids.nextId(), Clock.systemUTC(), true, template);
            var rejected = new TenantCommands.CreateOrganization(new CommandMeta(RUN + "-rollback", RUN), RUN + "-rollback");
            assertThrows(IllegalStateException.class, () -> failing.create(auth, rejected).block(DEADLINE));
            assertEquals(1L, countOrganizationRows("arte_platform_tenant", "created_by", subject));
            assertEquals(1L, countOrganizationRows("arte_platform_audit", "actor_subject_id", subject));
            assertEquals(1L, countOrganizationEvents(first.operationId()));
            assertEquals(1L, countOrganizationRows("arte_platform_command", "actor_id", subject));

            String tenant = first.value().id();
            var details = service.detail(auth, tenant).block(DEADLINE);
            assertEquals(first.value().name(), details.name());
            assertEquals(com.arte.core.pojo.workspace.TenantDirectoryViews.ViewLevel.GOVERNANCE, details.viewLevel());
            assertTrue(details.actions().contains(com.arte.core.constant.platform.PlatformActions.TENANT_POLICY_WRITE.value()));
            assertFalse(details.actions().contains(com.arte.core.constant.platform.PlatformActions.TENANT_UPDATE.value()));
            var update = new TenantCommands.UpdateTenant(new CommandMeta(RUN + "-update-tenant", RUN), tenant, 0, "updated tenant");
            assertEquals(PlatformErrorCodeEnum.ACCESS_DENIED,
                    assertThrows(PlatformException.class, () -> service.update(auth, update).block(DEADLINE)).getCode());
            grant(ROLE, "role_to_operation", "EnvironmentTenants:update").block(DEADLINE);
            assertTrue(service.detail(auth, tenant).block(DEADLINE).actions()
                    .contains(com.arte.core.constant.platform.PlatformActions.TENANT_UPDATE.value()));
            var updates = Mono.zip(service.update(auth, update), service.update(auth, update)).block(DEADLINE);
            assertNotNull(updates);
            var updated = updates.getT1();
            assertEquals(Set.of(CommandDeliveryEnum.APPLIED, CommandDeliveryEnum.REPLAYED),
                    Set.of(updated.delivery(), updates.getT2().delivery()));
            assertEquals(updated.operationId(), updates.getT2().operationId());
            assertEquals(updated.value(), updates.getT2().value());
            assertEquals(1L, updated.resultVersion());
            var updateReceipt = service.receipt(auth, updated.operationId()).block(DEADLINE);
            assertEquals(updated.value(), updateReceipt.value());
            assertEquals(updated.resultVersion(), updateReceipt.resultVersion());
            assertEquals(first.value(), service.receipt(auth, first.operationId()).block(DEADLINE).value());
            var conflict = new TenantCommands.UpdateTenant(update.meta(), tenant, 0, "different name");
            assertEquals(PlatformErrorCodeEnum.IDEMPOTENCY_CONFLICT,
                    assertThrows(PlatformException.class, () -> service.update(auth, conflict).block(DEADLINE)).getCode());
            var stale = new TenantCommands.UpdateTenant(new CommandMeta(RUN + "-stale-tenant", RUN), tenant, 0, "stale");
            assertEquals(PlatformErrorCodeEnum.VERSION_CONFLICT,
                    assertThrows(PlatformException.class, () -> service.update(auth, stale).block(DEADLINE)).getCode());

            var rollback = new TenantCommands.UpdateTenant(new CommandMeta(RUN + "-rollback-tenant-update", RUN), tenant, 1, "rolled back");
            failAtReceipt.set(0);
            assertThrows(IllegalStateException.class, () -> failing.update(auth, rollback).block(DEADLINE));
            var tenantRow = db.sql("SELECT name, version, auth_epoch FROM arte_platform_tenant WHERE id = :tenant")
                    .bind("tenant", tenant).fetch().one().block(DEADLINE);
            assertNotNull(tenantRow);
            assertEquals("updated tenant", tenantRow.get("name"));
            assertEquals(1L, tenantRow.get("version"));
            assertEquals(0L, tenantRow.get("auth_epoch"));
            assertEquals(2L, countOrganizationRows("arte_platform_audit", "actor_subject_id", subject));
            assertEquals(2L, countOrganizationRows("arte_platform_command", "actor_id", subject));
            assertEquals(1L, db.sql("""
                    SELECT COUNT(*) FROM arte_platform_outbox WHERE event_type = 'tenant:updated'
                      AND JSON_UNQUOTE(JSON_EXTRACT(event, '$.scope.tenantId')) = :tenant
                    """).bind("tenant", tenant).mapValue(Long.class).one().block(DEADLINE));

            db.sql("UPDATE arte_rbac_role SET status = '3' WHERE role_code = :role").bind("role", ROLE).then().block(DEADLINE);
            var revokedView = service.detail(auth, tenant).block(DEADLINE);
            assertEquals("updated tenant", revokedView.name());
            assertFalse(revokedView.actions().contains(com.arte.core.constant.platform.PlatformActions.TENANT_UPDATE.value()));
            assertEquals(PlatformErrorCodeEnum.ACCESS_DENIED,
                    assertThrows(PlatformException.class, () -> service.create(auth, command).block(DEADLINE)).getCode());
            assertEquals(PlatformErrorCodeEnum.ACCESS_DENIED,
                    assertThrows(PlatformException.class, () -> service.update(auth, update).block(DEADLINE)).getCode());
            assertEquals(PlatformErrorCodeEnum.ACCESS_DENIED, assertThrows(PlatformException.class,
                    () -> service.receipt(auth, first.operationId()).block(DEADLINE)).getCode());
            assertEquals(PlatformErrorCodeEnum.ACCESS_DENIED, assertThrows(PlatformException.class,
                    () -> service.receipt(auth, updated.operationId()).block(DEADLINE)).getCode());
            db.sql("UPDATE arte_platform_tenant_member SET role = :guest WHERE tenant_id = :tenant AND subject_id = :subject")
                    .bind("guest", TenantRoleEnum.GUEST.getValue()).bind("tenant", tenant).bind("subject", subject).then().block(DEADLINE);
            assertEquals(PlatformErrorCodeEnum.NOT_FOUND, assertThrows(PlatformException.class, () -> service.detail(auth, tenant).block(DEADLINE)).getCode());
        } finally {
            db.sql("""
                            SELECT subject_id FROM arte_platform_principal_identity
                            WHERE provider = 'arte-rbac' AND external_user_id = :accountId
                            """).bind("accountId", Long.toString(actorId)).mapValue(String.class).one()
                    .flatMap(subject -> db.sql("""
                                    DELETE policy FROM arte_platform_tenant_policy policy JOIN arte_platform_tenant tenant
                                      ON policy.tenant_id = tenant.id WHERE tenant.created_by = :subject
                                    """).bind("subject", subject).then()
                            .then(db.sql("DELETE FROM arte_platform_tenant_member WHERE subject_id = :subject")
                                    .bind("subject", subject).then())
                            .then(db.sql("DELETE FROM arte_platform_tenant WHERE created_by = :subject")
                                    .bind("subject", subject).then())
                            .then(db.sql("DELETE FROM arte_platform_audit WHERE actor_subject_id = :subject")
                                    .bind("subject", subject).then())
                            .then(db.sql("DELETE FROM arte_platform_command WHERE actor_id = :subject")
                                    .bind("subject", subject).then())
                            .then(db.sql("DELETE FROM arte_platform_principal_identity WHERE subject_id = :subject")
                                    .bind("subject", subject).then()))
                    .then(purgeEvents()).block(DEADLINE);
        }
    }

    private static long countOrganizationRows(String table, String column, String value) {
        return db.sql("SELECT COUNT(*) FROM " + table + " WHERE " + column + " = :value")
                .bind("value", value).mapValue(Long.class).one().block(DEADLINE);
    }

    private static long countOrganizationEvents(String operationId) {
        return db.sql("""
                        SELECT COUNT(*) FROM arte_platform_outbox
                        WHERE event_type = 'tenant:organization:created'
                          AND JSON_UNQUOTE(JSON_EXTRACT(event, '$.attributes.operationId')) = :operation
                        """).bind("operation", operationId).mapValue(Long.class).one().block(DEADLINE);
    }

    @Test
    void personalInitializationCommitsDefaultScopeAndRechecksSavedPreferenceReferences() {
        var rules = new RbacIdentityProvider(null, null, null,
                new PlatformIdentityProperties(true, 0L, List.of()), List::of, Clock.systemUTC());
        var identity = new R2dbcRbacIdentityService(db, transactions, rules);
        var json = new PlatformJson();
        var receipts = new R2dbcCommandReceiptStore(db, transactions, json);
        var outbox = context.getBean(PublicOutboxStore.class);
        var defaults = DefaultWorkspacePolicies.conservativePersonalDefaults();
        PlatformIdGenerator ids = () -> UUID.randomUUID().toString();
        var clock = Clock.systemUTC();
        var auth = authentication(actorCreatedAt, "user:list");
        String subject = transactions.required(() -> identity.requireCurrentActor(auth)).block(DEADLINE).actor().principal().subjectId();
        var extra = new Scope(RUN + "-personal-other-tenant", RUN + "-personal-other-space");
        var failProvisioning = new AtomicBoolean(true);
        var observed = new AtomicInteger();
        var participant = new WorkspaceProvisioningParticipant() {
            @Override
            public void provision(TrustedActor actor, Scope scope, String operationId) {
                fail("Personal initialization must use its reactive participant");
            }

            @Override
            public Mono<Void> provisionReactive(TrustedActor actor, Scope scope, String operationId) {
                return transactions.requireWritable().then(db.sql("""
                        SELECT default_workspace_id FROM arte_platform_workspace_preference WHERE subject_id = :subject
                        """).bind("subject", subject).mapValue(String.class).one()).map(id -> {
                    assertEquals(scope.workspaceId(), id);
                    observed.incrementAndGet();
                    if (failProvisioning.get()) throw new IllegalStateException("fixture provision failure");
                    return id;
                }).then();
            }
        };
        var writes = new R2dbcWorkspaceWriteService(db, transactions, identity, receipts, outbox, json, ids, clock, defaults, List.of(participant));
        var personal = new R2dbcPersonalWorkspaceService(db, transactions, identity, receipts, writes, outbox, defaults, json, ids, clock);
        var management = new R2dbcMembershipManagementService(db, transactions, identity, receipts, writes, outbox, json, ids, clock);
        var meta = new CommandMeta(RUN + "-personal-init", RUN);
        var personalId = db.sql("SELECT id FROM arte_platform_tenant WHERE personal_subject_id = :subject").bind("subject", subject).mapValue(String.class).one();
        try {
            assertEquals("fixture provision failure", assertThrows(IllegalStateException.class,
                    () -> personal.initialize(auth, meta).block(DEADLINE)).getMessage());
            assertEquals(1, observed.get());
            assertNull(personalId.block(DEADLINE));
            assertEquals(0L, countOrganizationRows("arte_platform_workspace_preference", "subject_id", subject));
            assertEquals(0L, countOrganizationRows("arte_platform_command", "actor_id", subject));
            assertEquals(0L, countOrganizationRows("arte_platform_audit", "actor_subject_id", subject));

            failProvisioning.set(false);
            var results = Mono.zip(personal.initialize(auth, meta), personal.initialize(auth, meta)).block(DEADLINE);
            assertNotNull(results);
            assertEquals(Set.of(CommandDeliveryEnum.APPLIED, CommandDeliveryEnum.REPLAYED), Set.of(results.getT1().delivery(), results.getT2().delivery()));
            assertEquals(results.getT1().operationId(), results.getT2().operationId());
            var initialized = results.getT1().value();
            var scope = initialized.workspace().scope();
            assertEquals(initialized, results.getT2().value());
            assertEquals(scope, initialized.preference().defaultScope());
            assertEquals(scope.tenantId(), personalId.block(DEADLINE));
            assertEquals(2, observed.get());
            assertEquals(1L, db.sql("""
                    SELECT COUNT(*) FROM arte_platform_tenant_policy policy JOIN arte_platform_personal_policy_template_head head
                      ON policy.personal_template_version = head.version AND head.id = 1 WHERE policy.tenant_id = :tenant
                    """).bind("tenant", scope.tenantId()).mapValue(Long.class).one().block(DEADLINE));
            assertEquals(1L, countOrganizationRows("arte_platform_workspace_member", "tenant_id", scope.tenantId()));

            seedRenameWorkspace(extra, subject, json).block(DEADLINE);
            assertEquals(initialized.preference(), personal.getPreference(auth).block(DEADLINE));
            var personalWorkspaceCaps = management.capabilities(auth, scope.tenantId(), scope).block(DEADLINE);
            assertTrue(personalWorkspaceCaps.invite());
            assertFalse(personalWorkspaceCaps.transferOwner());
            assertFalse(management.capabilities(auth, scope.tenantId(), null).block(DEADLINE).manage());
            var mutableLogin = authentication(actorCreatedAt, "user:list");
            var capturedRead = personal.getPreference(mutableLogin);
            ((JwtUserDto) mutableLogin.getPrincipal()).userOnlineInfo().setUserName("changed-after-capture");
            assertEquals(initialized.preference(), capturedRead.block(DEADLINE));
            var change = new UpdatePreference(new CommandMeta(RUN + "-pref-update", RUN), 0, extra, extra, Set.of(extra));
            assertEquals("rollback preference", assertThrows(IllegalStateException.class, () -> transactions.required(() ->
                    personal.updatePreference(auth, change).then(Mono.error(new IllegalStateException("rollback preference")))).block(DEADLINE)).getMessage());
            assertEquals(initialized.preference(), personal.getPreference(auth).block(DEADLINE));
            var changed = Mono.zip(personal.updatePreference(auth, change), personal.updatePreference(auth, change)).block(DEADLINE);
            assertEquals(Set.of(CommandDeliveryEnum.APPLIED, CommandDeliveryEnum.REPLAYED),
                    Set.of(changed.getT1().delivery(), changed.getT2().delivery()));
            assertEquals(changed.getT1().operationId(), changed.getT2().operationId());
            assertEquals(changed.getT1().value(), personal.getPreference(auth).block(DEADLINE));
            var initialReceipt = personal.receipt(auth, results.getT1().operationId()).block(DEADLINE);
            assertEquals(CommandDeliveryEnum.REPLAYED, initialReceipt.delivery());
            assertEquals(initialized, initialReceipt.value());
            assertEquals(changed.getT1().value(), personal.receipt(auth, changed.getT1().operationId()).block(DEADLINE).value());
            assertEquals(PlatformErrorCodeEnum.IDEMPOTENCY_CONFLICT, assertThrows(PlatformException.class, () ->
                    personal.updatePreference(auth, new UpdatePreference(change.meta(), 0, null, null, Set.of())).block(DEADLINE)).getCode());
            assertEquals(PlatformErrorCodeEnum.VERSION_CONFLICT, assertThrows(PlatformException.class, () ->
                    personal.updatePreference(auth, new UpdatePreference(new CommandMeta(RUN + "-pref-old", RUN), 0, null, null, Set.of()))
                            .block(DEADLINE)).getCode());
            var withReferences = new CommandMeta(RUN + "-with-references", RUN);
            var with = personal.initialize(auth, withReferences).block(DEADLINE);
            assertEquals(1L, with.resultVersion());
            assertEquals(extra, with.value().preference().startupScope());
            assertEquals(Set.of(extra), with.value().preference().favorites());
            assertEquals(with.value(), personal.receipt(auth, with.operationId()).block(DEADLINE).value());

            scopeSql(extra, "UPDATE arte_platform_workspace_member SET state = 1 WHERE tenant_id = :tenant AND workspace_id = :workspace")
                    .then().block(DEADLINE);
            assertEquals(PlatformErrorCodeEnum.NOT_FOUND, assertThrows(PlatformException.class,
                    () -> personal.initialize(auth, withReferences).block(DEADLINE)).getCode());
            assertEquals(PlatformErrorCodeEnum.NOT_FOUND, assertThrows(PlatformException.class,
                    () -> personal.updatePreference(auth, change).block(DEADLINE)).getCode());
            assertEquals(PlatformErrorCodeEnum.NOT_FOUND, assertThrows(PlatformException.class,
                    () -> personal.receipt(auth, with.operationId()).block(DEADLINE)).getCode());
            assertEquals(PlatformErrorCodeEnum.NOT_FOUND, assertThrows(PlatformException.class,
                    () -> personal.receipt(auth, changed.getT1().operationId()).block(DEADLINE)).getCode());
            assertEquals(initialized, personal.receipt(auth, results.getT1().operationId()).block(DEADLINE).value());
            var filtered = personal.initialize(auth, new CommandMeta(RUN + "-filtered-preferences", RUN)).block(DEADLINE);
            assertEquals(scope, filtered.value().preference().startupScope());
            assertNull(filtered.value().preference().lastScope());
            assertTrue(filtered.value().preference().favorites().isEmpty());
            assertEquals(filtered.value().preference(), personal.getPreference(auth).block(DEADLINE));
            assertEquals(2L, countOrganizationRows("arte_platform_audit", "actor_subject_id", subject));
            assertEquals(1L, db.sql("""
                    SELECT COUNT(*) FROM arte_platform_outbox WHERE event_type = 'preference:updated'
                    AND JSON_UNQUOTE(JSON_EXTRACT(event, '$.attributes.operationId')) = :id
                    """).bind("id", changed.getT1().operationId()).mapValue(Long.class).one().block(DEADLINE));
            assertEquals(1L, db.sql("""
                    SELECT COUNT(*) FROM arte_platform_outbox WHERE event_type = 'personal:initialized'
                    AND JSON_UNQUOTE(JSON_EXTRACT(event, '$.scope.tenantId')) = :tenant
                    """).bind("tenant", scope.tenantId()).mapValue(Long.class).one().block(DEADLINE));
        } finally {
            db.sql("DELETE FROM arte_platform_workspace_preference WHERE subject_id = :subject").bind("subject", subject).then()
                    .then(personalId.flatMap(R2dbcMySqlIT::purgeWorkspaceTenantRows))
                    .then(purgeWorkspaceTenantRows(extra.tenantId()))
                    .then(db.sql("DELETE FROM arte_platform_command WHERE actor_id = :subject").bind("subject", subject).then())
                    .then(db.sql("DELETE FROM arte_platform_principal_identity WHERE subject_id = :subject").bind("subject", subject).then())
                    .then(purgeEvents()).block(FIXTURE_DEADLINE);
        }
    }

    @Test
    void workspacePolicyUpdatesCeilingVersionsAndReceiptInTheSameTransaction() {
        var rules = new RbacIdentityProvider(null, null, null,
                new PlatformIdentityProperties(true, 0L, List.of()), List::of, Clock.systemUTC());
        var identity = new R2dbcRbacIdentityService(db, transactions, rules);
        var json = new PlatformJson();
        var receipts = new R2dbcCommandReceiptStore(db, transactions, json);
        var outbox = context.getBean(PublicOutboxStore.class);
        var defaults = DefaultWorkspacePolicies.conservativePersonalDefaults();
        PlatformIdGenerator ids = () -> UUID.randomUUID().toString();
        var clock = Clock.systemUTC();
        var writes = new R2dbcWorkspaceWriteService(db, transactions, identity, receipts, outbox, json, ids, clock, defaults, List.of());
        var service = new R2dbcWorkspacePolicyService(db, transactions, identity, receipts, writes, outbox, json, ids, clock);
        var auth = authentication(actorCreatedAt, "user:list");
        String subject = transactions.required(() -> identity.requireCurrentActor(auth)).block(DEADLINE).actor().principal().subjectId();
        var scope = new Scope(RUN + "-policy-tenant", RUN + "-policy-space");
        try {
            seedRenameWorkspace(scope, subject, json).block(DEADLINE);
            var tenant = service.getTenantPolicy(auth, scope.tenantId()).block(DEADLINE);
            var workspace = service.getWorkspacePolicy(auth, scope).block(DEADLINE);
            var original = workspace.policy().rules();
            var destination = new PolicyRules(original.allowedCreationTypes(), original.extraCreationRoles(), original.guestAiAllowed(),
                    original.personalCredentialsAllowed(), original.allowedProtocols(), original.allowedProviders(), Set.of("new.example.test"),
                    original.exportTypes(), original.egressTypes(), original.shareTargetKinds());
            var preview = service.previewWorkspacePolicy(auth, scope, workspace.workspaceVersion(), workspace.policy().version(),
                    tenant.policy().version(), destination).block(DEADLINE);
            assertTrue(preview.proposed().limitedFields().contains("allowedDestinations"));
            var meta = new CommandMeta(RUN + "-workspace-policy", RUN);
            var denied = new UpdateWorkspacePolicy(meta, scope, workspace.workspaceVersion(), workspace.policy().version(), destination,
                    tenant.policy().version());
            assertEquals(PlatformErrorCodeEnum.POLICY_DENIED, assertThrows(PlatformException.class,
                    () -> service.updateWorkspacePolicy(auth, denied).block(DEADLINE)).getCode());
            var parentChange = new TenantCommands.UpdateTenantPolicy(new CommandMeta(RUN + "-tenant-policy", RUN), scope.tenantId(),
                    tenant.tenantVersion(), tenant.policy().version(), destination, true);
            assertEquals("rollback tenant policy", assertThrows(IllegalStateException.class, () -> transactions.required(() ->
                    service.updateTenantPolicy(auth, parentChange).then(Mono.error(new IllegalStateException("rollback tenant policy")))).block(DEADLINE)).getMessage());
            assertEquals(tenant, service.getTenantPolicy(auth, scope.tenantId()).block(DEADLINE));
            var parent = Mono.zip(service.updateTenantPolicy(auth, parentChange), service.updateTenantPolicy(auth, parentChange)).block(DEADLINE);
            assertEquals(Set.of(CommandDeliveryEnum.APPLIED, CommandDeliveryEnum.REPLAYED), Set.of(parent.getT1().delivery(), parent.getT2().delivery()));
            assertEquals(parent.getT1().operationId(), parent.getT2().operationId());
            assertEquals(parent.getT1().value(), service.receipt(auth, parent.getT1().operationId()).block(DEADLINE).value());
            assertEquals(tenant.tenantEpoch() + 1, service.getTenantPolicy(auth, scope.tenantId()).block(DEADLINE).tenantEpoch());
            assertEquals(PlatformErrorCodeEnum.VERSION_CONFLICT, assertThrows(PlatformException.class,
                    () -> service.updateWorkspacePolicy(auth, denied).block(DEADLINE)).getCode());
            var update = new UpdateWorkspacePolicy(meta, scope, workspace.workspaceVersion(), workspace.policy().version(), destination,
                    parent.getT1().value().version());
            var current = service.updateWorkspacePolicy(auth, update).block(DEADLINE);
            assertEquals(destination, current.value().rules());
            var policyHistory = service.receipt(auth, current.operationId()).block(DEADLINE);
            assertEquals(current.value(), policyHistory.value());
            assertEquals(CommandDeliveryEnum.REPLAYED, policyHistory.delivery());
            assertEquals(workspace.workspaceEpoch() + 1, service.getWorkspacePolicy(auth, scope).block(DEADLINE).workspaceEpoch());
            assertEquals(CommandDeliveryEnum.REPLAYED, service.updateWorkspacePolicy(auth, update).block(DEADLINE).delivery());
            assertEquals(2L, countOrganizationRows("arte_platform_audit", "tenant_id", scope.tenantId()));
            scopeSql(scope, "UPDATE arte_platform_workspace_member SET role = :role WHERE tenant_id = :tenant AND workspace_id = :workspace")
                    .bind("role", com.arte.core.enums.workspace.WorkspaceRoleEnum.ADMIN.getValue()).then().block(DEADLINE);
            assertEquals(PlatformErrorCodeEnum.ACCESS_DENIED, assertThrows(PlatformException.class,
                    () -> service.updateWorkspacePolicy(auth, update).block(DEADLINE)).getCode());
            assertEquals(PlatformErrorCodeEnum.ACCESS_DENIED, assertThrows(PlatformException.class,
                    () -> service.receipt(auth, current.operationId()).block(DEADLINE)).getCode());
            assertEquals(CommandDeliveryEnum.REPLAYED, service.receipt(auth, parent.getT1().operationId()).block(DEADLINE).delivery());
            db.sql("UPDATE arte_platform_tenant_member SET role = 2 WHERE tenant_id = :tenant AND subject_id = :subject")
                    .bind("tenant", scope.tenantId()).bind("subject", subject).then().block(DEADLINE);
            assertEquals(PlatformErrorCodeEnum.ACCESS_DENIED, assertThrows(PlatformException.class,
                    () -> service.receipt(auth, parent.getT1().operationId()).block(DEADLINE)).getCode());
        } finally {
            purgeWorkspaceTenant(scope.tenantId(), subject).block(FIXTURE_DEADLINE);
        }
    }

    @Test
    void workspaceCreationCommitsOwnerInheritedPolicyAndProvisioningTogether() {
        var rules = new RbacIdentityProvider(null, null, null,
                new PlatformIdentityProperties(true, 0L, List.of()), List::of, Clock.systemUTC());
        var identity = new R2dbcRbacIdentityService(db, transactions, rules);
        var json = new PlatformJson();
        var receipts = new R2dbcCommandReceiptStore(db, transactions, json);
        var outbox = context.getBean(PublicOutboxStore.class);
        var defaults = DefaultWorkspacePolicies.conservativePersonalDefaults();
        PlatformIdGenerator ids = () -> UUID.randomUUID().toString();
        var auth = authentication(actorCreatedAt, "user:list");
        String subject = transactions.required(() -> identity.requireCurrentActor(auth)).block(DEADLINE).actor().principal().subjectId();
        String tenant = RUN + "-creation-tenant";
        var calls = new AtomicInteger();
        var failProvisioning = new AtomicBoolean();
        var participant = new WorkspaceProvisioningParticipant() {
            @Override
            public void provision(TrustedActor actor, Scope scope, String operationId) {
                fail("Creation must call reactive provisioning");
            }

            @Override
            public Mono<Void> provisionReactive(TrustedActor actor, Scope scope, String operationId) {
                return transactions.requireWritable().then(scopeSql(scope, """
                        SELECT COUNT(*) FROM arte_platform_workspace_member WHERE tenant_id = :tenant AND workspace_id = :workspace
                        """).mapValue(Long.class).one()).flatMap(rows -> {
                    assertEquals(1L, rows);
                    calls.incrementAndGet();
                    return failProvisioning.get() ? Mono.error(new IllegalStateException("provisioning failed")) : Mono.empty();
                });
            }
        };
        var service = new R2dbcWorkspaceWriteService(db, transactions, identity, receipts, outbox, json, ids, Clock.systemUTC(),
                defaults, List.of(participant));
        var command = new CreateWorkspace(new CommandMeta(RUN + "-create-space", RUN), tenant, "space", "description");
        try {
            seedWorkspaceTenant(tenant, subject, json).block(DEADLINE);
            db.sql("UPDATE arte_platform_tenant_member SET role = 2 WHERE tenant_id = :tenant").bind("tenant", tenant).then().block(DEADLINE);
            assertEquals(PlatformErrorCodeEnum.ACCESS_DENIED,
                    assertThrows(PlatformException.class, () -> service.create(auth, command).block(DEADLINE)).getCode());
            db.sql("UPDATE arte_platform_tenant_policy SET members_may_create_workspace = 1 WHERE tenant_id = :tenant")
                    .bind("tenant", tenant).then().block(DEADLINE);
            var results = Mono.zip(service.create(auth, command), service.create(auth, command)).block(DEADLINE);
            var first = results.getT1();
            assertEquals(Set.of(CommandDeliveryEnum.APPLIED, CommandDeliveryEnum.REPLAYED), Set.of(first.delivery(), results.getT2().delivery()));
            assertEquals(first.operationId(), results.getT2().operationId());
            assertEquals(first.value(), results.getT2().value());
            assertEquals(1, calls.get());
            var scope = first.value().scope();
            assertEquals(tenant, scope.tenantId());
            assertEquals(first.value(), service.get(auth, scope).block(DEADLINE));
            var history = service.receipt(auth, first.operationId()).block(DEADLINE);
            assertEquals(CommandDeliveryEnum.REPLAYED, history.delivery());
            assertEquals(first.value(), history.value());
            assertEquals(scope, service.verifyScope(auth, scope).block(DEADLINE).scope());
            var inherited = scopeSql(scope, """
                    SELECT policy.rules AS workspace_rules, parent.rules AS tenant_rules,
                           policy.policy_schema_version, policy.role_preset_version FROM arte_platform_workspace_member member
                    JOIN arte_platform_workspace space ON member.tenant_id = space.tenant_id AND member.workspace_id = space.id
                    JOIN arte_platform_workspace_policy policy ON policy.tenant_id = space.tenant_id AND policy.workspace_id = space.id
                    JOIN arte_platform_tenant_policy parent ON parent.tenant_id = space.tenant_id
                    WHERE member.tenant_id = :tenant AND member.workspace_id = :workspace AND member.role = 0
                      AND member.workspace_created_at = space.created_at
                    """).fetch().one().block(DEADLINE);
            assertNotNull(inherited);
            assertEquals(json.read((String) inherited.get("tenant_rules"), PolicyRules.class),
                    json.read((String) inherited.get("workspace_rules"), PolicyRules.class));
            assertEquals(1, inherited.get("policy_schema_version"));
            assertEquals(1, inherited.get("role_preset_version"));
            var conflict = new CreateWorkspace(command.meta(), tenant, "different", "");
            assertEquals(PlatformErrorCodeEnum.IDEMPOTENCY_CONFLICT,
                    assertThrows(PlatformException.class, () -> service.create(auth, conflict).block(DEADLINE)).getCode());

            failProvisioning.set(true);
            var failing = new CreateWorkspace(new CommandMeta(RUN + "-creation-rollback", RUN), tenant, "rollback", "");
            assertThrows(IllegalStateException.class, () -> service.create(auth, failing).block(DEADLINE));
            assertEquals(2, calls.get());
            assertEquals(1L, countOrganizationRows("arte_platform_workspace", "tenant_id", tenant));
            assertEquals(1L, countOrganizationRows("arte_platform_workspace_member", "tenant_id", tenant));
            assertEquals(1L, countOrganizationRows("arte_platform_workspace_policy", "tenant_id", tenant));
            assertEquals(1L, countOrganizationRows("arte_platform_command", "tenant_id", tenant));
            assertEquals(1L, countOrganizationRows("arte_platform_audit", "tenant_id", tenant));
            var parent = db.sql("SELECT version, auth_epoch FROM arte_platform_tenant WHERE id = :tenant").bind("tenant", tenant)
                    .fetch().one().block(DEADLINE);
            assertEquals(1L, parent.get("version"));
            assertEquals(2L, parent.get("auth_epoch"));
            assertEquals(1L, db.sql("""
                    SELECT COUNT(*) FROM arte_platform_outbox WHERE event_type = 'workspace:created'
                      AND JSON_UNQUOTE(JSON_EXTRACT(event, '$.scope.tenantId')) = :tenant
                    """).bind("tenant", tenant).mapValue(Long.class).one().block(DEADLINE));

            scopeSql(scope, "UPDATE arte_platform_workspace_member SET state = 1 WHERE tenant_id = :tenant AND workspace_id = :workspace")
                    .then().block(DEADLINE);
            assertEquals(PlatformErrorCodeEnum.NOT_FOUND, assertThrows(PlatformException.class, () -> service.get(auth, scope).block(DEADLINE)).getCode());
            assertEquals(PlatformErrorCodeEnum.NOT_FOUND,
                    assertThrows(PlatformException.class, () -> service.verifyScope(auth, scope).block(DEADLINE)).getCode());
            assertEquals(PlatformErrorCodeEnum.NOT_FOUND,
                    assertThrows(PlatformException.class, () -> service.create(auth, command).block(DEADLINE)).getCode());
        } finally {
            purgeWorkspaceTenant(tenant, subject).block(DEADLINE);
        }
    }

    @Test
    void invitedSubjectCanDeclineBothScopesWithoutMembershipAndFailuresRollback() {
        var provider = new RbacIdentityProvider(null, null, null,
                new PlatformIdentityProperties(true, 0L, List.of()), List::of, Clock.systemUTC());
        var identity = new R2dbcRbacIdentityService(db, transactions, provider);
        var json = new PlatformJson();
        var writes = new R2dbcWorkspaceWriteService(db, transactions, identity, new R2dbcCommandReceiptStore(db, transactions, json),
                context.getBean(PublicOutboxStore.class), json, () -> UUID.randomUUID().toString(), Clock.systemUTC(),
                DefaultWorkspacePolicies.conservativePersonalDefaults(), List.of());
        var auth = authentication(actorCreatedAt, "user:list");
        String subject = transactions.required(() -> identity.requireCurrentActor(auth)).block(DEADLINE).actor().principal().subjectId();
        var scope = new Scope(RUN + "-decline-tenant", RUN + "-decline-workspace");
        String tenantId = RUN + "-tenant-invitation";
        String spaceId = RUN + "-workspace-invitation";
        String expiredId = RUN + "-expired-invitation";
        var tenant = new TenantCommands.DeclineTenantInvitation(new CommandMeta(RUN + "-decline-tenant", RUN), tenantId, 0);
        var workspace = new DeclineInvitation(new CommandMeta(RUN + "-decline-workspace", RUN), spaceId, 0);
        try {
            seedRenameWorkspace(scope, subject, json)
                    .then(scopeSql(scope, "DELETE FROM arte_platform_workspace_member WHERE tenant_id = :tenant AND workspace_id = :workspace").then())
                    .then(db.sql("DELETE FROM arte_platform_tenant_member WHERE tenant_id = :tenant").bind("tenant", scope.tenantId()).then())
                    .then(scopeSql(scope, """
                            INSERT INTO arte_platform_membership_invitation (id, tenant_id, workspace_id, target_subject_id, issued_by, role,
                                state, expires_at, version) VALUES (:tenantInvite, :tenant, NULL, :subject, :subject, 2, 0, '2030-01-01', 0),
                                (:workspaceInvite, :tenant, :workspace, :subject, :subject, 3, 0, '2030-01-01', 0),
                                (:expiredInvite, :tenant, :workspace, :subject, :subject, 2, 0, '2020-01-01', 0)
                            """).bind("subject", subject).bind("tenantInvite", tenantId).bind("workspaceInvite", spaceId).bind("expiredInvite", expiredId).then())
                    .block(DEADLINE);
            var result = Mono.zip(writes.declineTenantInvitation(auth, tenant), writes.declineTenantInvitation(auth, tenant)).block(DEADLINE);
            assertEquals(Set.of(CommandDeliveryEnum.APPLIED, CommandDeliveryEnum.REPLAYED), Set.of(result.getT1().delivery(), result.getT2().delivery()));
            assertEquals(result.getT1().operationId(), result.getT2().operationId());
            assertEquals(InvitationStateEnum.DECLINED, result.getT1().value().state());
            assertEquals(result.getT1().value(), writes.receipt(auth, result.getT1().operationId()).block(DEADLINE).value());
            assertEquals(PlatformErrorCodeEnum.NOT_FOUND, assertThrows(PlatformException.class, () -> writes.declineInvitation(auth,
                    new DeclineInvitation(workspace.meta(), tenantId, 0)).block(DEADLINE)).getCode());
            assertEquals(PlatformErrorCodeEnum.VERSION_CONFLICT, assertThrows(PlatformException.class, () -> writes.declineInvitation(auth,
                    new DeclineInvitation(workspace.meta(), expiredId, 0)).block(DEADLINE)).getCode());
            assertThrows(IllegalStateException.class, () -> transactions.required(() -> writes.declineInvitation(auth, workspace)
                    .then(Mono.error(new IllegalStateException("rollback invitation")))).block(DEADLINE));
            assertEquals(0, db.sql("SELECT state FROM arte_platform_membership_invitation WHERE id = :id").bind("id", spaceId)
                    .mapValue(Integer.class).one().block(DEADLINE));
            assertEquals(1L, countOrganizationRows("arte_platform_command", "tenant_id", scope.tenantId()));
            assertEquals(1L, countOrganizationRows("arte_platform_audit", "tenant_id", scope.tenantId()));
            var declined = writes.declineInvitation(auth, workspace).block(DEADLINE);
            assertEquals(CommandDeliveryEnum.APPLIED, declined.delivery());
            assertEquals(CommandDeliveryEnum.REPLAYED, writes.declineInvitation(auth, workspace).block(DEADLINE).delivery());
            var declinedReceipt = writes.receipt(auth, declined.operationId()).block(DEADLINE);
            assertEquals(CommandDeliveryEnum.REPLAYED, declinedReceipt.delivery());
            assertEquals(declined.value(), declinedReceipt.value());
            assertEquals(2L, countOrganizationRows("arte_platform_command", "tenant_id", scope.tenantId()));
            assertEquals(2L, db.sql("""
                    SELECT COUNT(*) FROM arte_platform_outbox WHERE event_type IN ('tenant:invitation:decline', 'workspace:invitation:decline')
                      AND JSON_UNQUOTE(JSON_EXTRACT(event, '$.scope.tenantId')) = :tenant
                    """).bind("tenant", scope.tenantId()).mapValue(Long.class).one().block(DEADLINE));
        } finally {
            purgeWorkspaceTenant(scope.tenantId(), subject).block(DEADLINE);
        }
    }

    @Test
    void ownershipTransfersAndMembershipRemovalsPreserveScopeAndAtomicity() {
        var provider = new RbacIdentityProvider(null, null, null,
                new PlatformIdentityProperties(true, 0L, List.of()), List::of, Clock.systemUTC());
        var identity = new R2dbcRbacIdentityService(db, transactions, provider);
        var json = new PlatformJson();
        var receipts = new R2dbcCommandReceiptStore(db, transactions, json);
        var outbox = context.getBean(PublicOutboxStore.class);
        PlatformIdGenerator ids = () -> UUID.randomUUID().toString();
        var clock = Clock.systemUTC();
        var writes = new R2dbcWorkspaceWriteService(db, transactions, identity, receipts, outbox, json, ids, clock,
                DefaultWorkspacePolicies.conservativePersonalDefaults(), List.of());
        var service = new R2dbcMembershipManagementService(db, transactions, identity, receipts, writes, outbox, json, ids, clock);
        var auth = authentication(actorCreatedAt, "user:list");
        var nextAuth = authenticationFor(TARGET);
        String owner = transactions.required(() -> identity.requireCurrentActor(auth)).block(DEADLINE).actor().principal().subjectId();
        String next = transactions.required(() -> identity.requireCurrentActor(nextAuth)).block(DEADLINE).actor().principal().subjectId();
        var scope = new Scope(RUN + "-transfer-tenant", RUN + "-transfer-space");
        String other = RUN + "-transfer-other";
        String ownerTenantMember = scope.tenantId() + "-tm";
        String ownerWorkspaceMember = RUN + "-rename-wm";
        String nextTenantMember = RUN + "-transfer-tm";
        String nextWorkspaceMember = RUN + "-transfer-wm";
        var tenant = new TenantCommands.TransferTenantOwner(new CommandMeta(RUN + "-tenant-transfer", RUN), scope.tenantId(), nextTenantMember, 0, 0, 0);
        var workspace = new TransferOwner(new CommandMeta(RUN + "-space-transfer", RUN), scope, nextWorkspaceMember, 0, 0, 0);
        var removeTenant = new TenantCommands.RemoveTenantMember(new CommandMeta(RUN + "-remove-tenant-member", RUN), scope.tenantId(), ownerTenantMember, 1, 1);
        var removeSpace = new RemoveMember(new CommandMeta(RUN + "-remove-space-member", RUN), scope, ownerWorkspaceMember, 1, 1);
        try {
            seedRenameWorkspace(scope, owner, json).then(db.sql("""
                    INSERT INTO arte_platform_tenant_member (id, tenant_id, subject_id, role, state, generation, version)
                    VALUES (:id, :tenant, :subject, 2, 0, 0, 0)
                    """).bind("id", nextTenantMember).bind("tenant", scope.tenantId()).bind("subject", next).then())
                    .then(scopeSql(scope, """
                            INSERT INTO arte_platform_workspace (tenant_id, id, name, description, state, created_by, version, auth_epoch, created_at, updated_at)
                            SELECT tenant_id, :other, 'separate workspace', description, state, :creator, version, auth_epoch, created_at, updated_at
                            FROM arte_platform_workspace WHERE tenant_id = :tenant AND id = :workspace
                            """).bind("other", other).bind("creator", next).then())
                    .then(db.sql("""
                            INSERT INTO arte_platform_workspace_member (id, tenant_id, workspace_id, subject_id, subject_digest,
                                workspace_created_at, role, state, generation, version)
                            SELECT :nextId, tenant_id, id, :next, :nextDigest, created_at, 2, 0, 0, 0
                            FROM arte_platform_workspace WHERE tenant_id = :tenant AND id = :space
                            UNION ALL
                            SELECT :oldId, tenant_id, id, :owner, :ownerDigest, created_at, 2, 0, 2, 2
                            FROM arte_platform_workspace WHERE tenant_id = :tenant AND id = :other
                            """).bind("tenant", scope.tenantId()).bind("space", scope.workspaceId()).bind("other", other)
                            .bind("nextId", nextWorkspaceMember).bind("next", next).bind("nextDigest", ContentDigests.sha256(next))
                            .bind("oldId", RUN + "-other-wm").bind("owner", owner).bind("ownerDigest", ContentDigests.sha256(owner)).then())
                    .then(scopeSql(scope, """
                            INSERT INTO arte_platform_membership_invitation (id, tenant_id, workspace_id, target_subject_id, issued_by, role, state, expires_at, version)
                            VALUES (:tenantInvite, :tenant, NULL, :owner, :next, 2, 0, '2030-01-01', 0),
                                   (:spaceInvite, :tenant, :workspace, :owner, :next, 2, 0, '2030-01-01', 0),
                                   (:otherInvite, :tenant, :other, :owner, :next, 2, 0, '2030-01-01', 0)
                            """).bind("tenantInvite", RUN + "-tenant-transfer-invite").bind("spaceInvite", RUN + "-space-transfer-invite")
                            .bind("otherInvite", RUN + "-other-transfer-invite").bind("other", other).bind("owner", owner).bind("next", next).then())
                    .block(FIXTURE_DEADLINE);
            var transferredTenant = service.transferTenant(auth, tenant).block(DEADLINE);
            assertEquals(TenantRoleEnum.ADMIN, transferredTenant.value().currentRole());
            assertEquals(1L, transferredTenant.resultVersion());
            assertEquals(transferredTenant.value(), service.receipt(auth, transferredTenant.operationId()).block(DEADLINE).value());
            assertEquals(PlatformErrorCodeEnum.ACCESS_DENIED, assertThrows(PlatformException.class,
                    () -> service.removeTenant(nextAuth, removeTenant).block(DEADLINE)).getCode());

            assertEquals("rollback owner transfer", assertThrows(IllegalStateException.class,
                    () -> transactions.required(() -> service.transferWorkspace(auth, workspace)
                            .then(Mono.error(new IllegalStateException("rollback owner transfer")))).block(DEADLINE)).getMessage());
            assertEquals(1L, countOrganizationRows("arte_platform_command", "tenant_id", scope.tenantId()));
            var transferredSpace = service.transferWorkspace(auth, workspace).block(DEADLINE);
            assertEquals(WorkspaceRoleEnum.ADMIN, transferredSpace.value().currentRole());
            assertEquals(1L, transferredSpace.resultVersion());
            assertEquals(CommandDeliveryEnum.REPLAYED, service.transferWorkspace(auth, workspace).block(DEADLINE).delivery());
            assertEquals(transferredSpace.value(), service.receipt(auth, transferredSpace.operationId()).block(DEADLINE).value());

            var removedSpace = service.removeWorkspace(nextAuth, removeSpace).block(DEADLINE);
            assertEquals(2L, removedSpace.resultVersion());
            var removedSpaceReceipt = service.receipt(nextAuth, removedSpace.operationId()).block(DEADLINE);
            assertNull(removedSpaceReceipt.value());
            assertEquals(CommandDeliveryEnum.REPLAYED, removedSpaceReceipt.delivery());
            assertEquals(removedSpace.resultVersion(), removedSpaceReceipt.resultVersion());
            assertEquals(2L, db.sql("""
                    SELECT COUNT(*) FROM arte_platform_membership_invitation WHERE tenant_id = :tenant AND state = 0
                    """).bind("tenant", scope.tenantId()).mapValue(Long.class).one().block(DEADLINE));
            var removedTenant = service.removeTenant(nextAuth, removeTenant).block(DEADLINE);
            assertEquals(2L, removedTenant.resultVersion());
            assertEquals(removedTenant.resultVersion(), service.receipt(nextAuth, removedTenant.operationId()).block(DEADLINE).resultVersion());
            assertEquals(PlatformErrorCodeEnum.NOT_FOUND, assertThrows(PlatformException.class,
                    () -> service.receipt(nextAuth, transferredTenant.operationId()).block(DEADLINE)).getCode());
            assertEquals(CommandDeliveryEnum.REPLAYED, service.removeTenant(nextAuth, removeTenant).block(DEADLINE).delivery());
            assertEquals(3L, db.sql("""
                    SELECT COUNT(*) FROM arte_platform_membership_invitation WHERE tenant_id = :tenant AND state = 2 AND version = 1
                    """).bind("tenant", scope.tenantId()).mapValue(Long.class).one().block(DEADLINE));
            assertEquals(1L, db.sql("""
                    SELECT COUNT(*) FROM arte_platform_workspace_member WHERE tenant_id = :tenant AND workspace_id = :other
                      AND subject_id = :owner AND state = 1 AND version = 3 AND generation = 2
                    """).bind("tenant", scope.tenantId()).bind("other", other).bind("owner", owner).mapValue(Long.class).one().block(DEADLINE));
            assertEquals(1L, db.sql("""
                    SELECT COUNT(*) FROM arte_platform_tenant_member WHERE id = :id AND state = 1 AND version = 2
                    """).bind("id", ownerTenantMember).mapValue(Long.class).one().block(DEADLINE));
            assertEquals(4L, countOrganizationRows("arte_platform_audit", "tenant_id", scope.tenantId()));
        } finally {
            purgeWorkspaceTenant(scope.tenantId(), owner)
                    .then(db.sql("DELETE FROM arte_platform_principal_identity WHERE subject_id = :subject").bind("subject", next).then())
                    .block(FIXTURE_DEADLINE);
        }
    }

    @Test
    void memberRoleChangesPreserveGenerationsAndEnforceCurrentGovernance() {
        var provider = new RbacIdentityProvider(null, null, null,
                new PlatformIdentityProperties(true, 0L, List.of()), List::of, Clock.systemUTC());
        var identity = new R2dbcRbacIdentityService(db, transactions, provider);
        var json = new PlatformJson();
        var receipts = new R2dbcCommandReceiptStore(db, transactions, json);
        var outbox = context.getBean(PublicOutboxStore.class);
        PlatformIdGenerator ids = () -> UUID.randomUUID().toString();
        var clock = Clock.systemUTC();
        var writes = new R2dbcWorkspaceWriteService(db, transactions, identity, receipts, outbox, json, ids, clock,
                DefaultWorkspacePolicies.conservativePersonalDefaults(), List.of());
        var service = new R2dbcMembershipManagementService(db, transactions, identity, receipts, writes, outbox, json, ids, clock);
        var auth = authentication(actorCreatedAt, "user:list");
        var targetAuth = authenticationFor(TARGET);
        String subject = transactions.required(() -> identity.requireCurrentActor(auth)).block(DEADLINE).actor().principal().subjectId();
        String target = transactions.required(() -> identity.requireCurrentActor(targetAuth)).block(DEADLINE).actor().principal().subjectId();
        var scope = new Scope(RUN + "-role-tenant", RUN + "-role-space");
        String tenantMember = RUN + "-target-tm";
        String spaceMember = RUN + "-target-wm";
        var tenantMeta = new CommandMeta(RUN + "-change-tenant-role", RUN);
        var spaceMeta = new CommandMeta(RUN + "-change-space-role", RUN);
        var promote = new TenantCommands.ChangeTenantMemberRole(tenantMeta, scope.tenantId(), tenantMember, 4, 0, TenantRoleEnum.ADMIN);
        var upgrade = new ChangeMemberRole(spaceMeta, scope, spaceMember, 6, 0, WorkspaceRoleEnum.MEMBER);
        try {
            seedRenameWorkspace(scope, subject, json).then(db.sql("""
                    INSERT INTO arte_platform_tenant_member (id, tenant_id, subject_id, role, state, generation, version)
                    VALUES (:id, :tenant, :subject, 2, 0, 2, 4)
                    """).bind("id", tenantMember).bind("tenant", scope.tenantId()).bind("subject", target).then())
                    .then(scopeSql(scope, """
                            INSERT INTO arte_platform_workspace_member (id, tenant_id, workspace_id, subject_id, subject_digest,
                                workspace_created_at, role, state, generation, version)
                            SELECT :id, tenant_id, id, :subject, :digest, created_at, 3, 0, 3, 6 FROM arte_platform_workspace
                            WHERE tenant_id = :tenant AND id = :workspace
                            """).bind("id", spaceMember).bind("subject", target).bind("digest", ContentDigests.sha256(target)).then())
                    .block(FIXTURE_DEADLINE);
            var second = new PageQuery(2, 1);
            var tenantMembers = service.listTenantMembers(auth, scope.tenantId(), second).block(DEADLINE);
            assertEquals(2L, tenantMembers.total());
            assertEquals(tenantMember, tenantMembers.records().getFirst().memberId());
            assertEquals(TARGET, tenantMembers.records().getFirst().displayName());
            assertEquals(PlatformErrorCodeEnum.ACCESS_DENIED, assertThrows(PlatformException.class, () ->
                    service.listTenantMembers(targetAuth, scope.tenantId(), second).block(DEADLINE)).getCode());
            var workspaceMembers = service.listWorkspaceMembers(auth, scope, second).block(DEADLINE);
            assertEquals(2L, workspaceMembers.total());
            assertEquals(spaceMember, workspaceMembers.records().getFirst().memberId());
            assertEquals(TARGET, workspaceMembers.records().getFirst().displayName());
            var ownerCapabilities = service.capabilities(auth, scope.tenantId(), scope).block(DEADLINE);
            assertTrue(ownerCapabilities.transferOwner());
            assertTrue(ownerCapabilities.invite());
            var guestCapabilities = service.capabilities(targetAuth, scope.tenantId(), scope).block(DEADLINE);
            assertFalse(guestCapabilities.manage());
            assertTrue(guestCapabilities.leave());
            assertEquals(PlatformErrorCodeEnum.ACCESS_DENIED, assertThrows(PlatformException.class, () -> service.changeTenantRole(auth,
                    new TenantCommands.ChangeTenantMemberRole(tenantMeta, scope.tenantId(), tenantMember, 4, 0, TenantRoleEnum.GUEST))
                    .block(DEADLINE)).getCode());
            assertEquals(PlatformErrorCodeEnum.VERSION_CONFLICT, assertThrows(PlatformException.class, () -> service.changeTenantRole(auth,
                    new TenantCommands.ChangeTenantMemberRole(tenantMeta, scope.tenantId(), tenantMember, 4, 1, TenantRoleEnum.ADMIN))
                    .block(DEADLINE)).getCode());
            var organization = service.changeTenantRole(auth, promote).block(DEADLINE);
            assertEquals(TenantRoleEnum.ADMIN, organization.value().role());
            assertEquals(5L, organization.resultVersion());
            assertEquals(organization.value(), service.receipt(auth, organization.operationId()).block(DEADLINE).value());
            assertEquals(TenantRoleEnum.ADMIN.getValue(), service.listTenantMembers(targetAuth, scope.tenantId(), second)
                    .block(DEADLINE).records().getFirst().role());
            assertEquals(PlatformErrorCodeEnum.ACCESS_DENIED, assertThrows(PlatformException.class, () ->
                    service.listWorkspaceMembers(targetAuth, scope, second).block(DEADLINE)).getCode());
            assertEquals(CommandDeliveryEnum.REPLAYED, service.changeTenantRole(auth, promote).block(DEADLINE).delivery());
            assertEquals("rollback role update", assertThrows(IllegalStateException.class,
                    () -> transactions.required(() -> service.changeWorkspaceRole(auth, upgrade)
                            .then(Mono.error(new IllegalStateException("rollback role update")))).block(DEADLINE)).getMessage());
            assertEquals(1L, countOrganizationRows("arte_platform_command", "tenant_id", scope.tenantId()));
            assertEquals(1L, countOrganizationRows("arte_platform_audit", "tenant_id", scope.tenantId()));

            var workspace = service.changeWorkspaceRole(auth, upgrade).block(DEADLINE);
            assertEquals(WorkspaceRoleEnum.MEMBER, workspace.value().role());
            assertEquals(7L, workspace.resultVersion());
            assertEquals(workspace.value(), service.receipt(auth, workspace.operationId()).block(DEADLINE).value());
            assertEquals(CommandDeliveryEnum.REPLAYED, service.changeWorkspaceRole(auth, upgrade).block(DEADLINE).delivery());
            assertEquals(2L, db.sql("SELECT generation FROM arte_platform_tenant_member WHERE id = :id")
                    .bind("id", tenantMember).mapValue(Long.class).one().block(DEADLINE));
            assertEquals(3L, db.sql("SELECT generation FROM arte_platform_workspace_member WHERE id = :id")
                    .bind("id", spaceMember).mapValue(Long.class).one().block(DEADLINE));
            assertEquals(2L, db.sql("SELECT auth_epoch FROM arte_platform_tenant WHERE id = :tenant")
                    .bind("tenant", scope.tenantId()).mapValue(Long.class).one().block(DEADLINE));
            assertEquals(5L, scopeSql(scope, "SELECT auth_epoch FROM arte_platform_workspace WHERE tenant_id = :tenant AND id = :workspace")
                    .mapValue(Long.class).one().block(DEADLINE));
            assertEquals(2L, countOrganizationRows("arte_platform_command", "tenant_id", scope.tenantId()));
            assertEquals(2L, countOrganizationRows("arte_platform_audit", "tenant_id", scope.tenantId()));
            assertEquals(2L, db.sql("""
                    SELECT COUNT(*) FROM arte_platform_outbox WHERE event_type IN ('tenant:member:role','workspace:member:role')
                      AND JSON_UNQUOTE(JSON_EXTRACT(event, '$.scope.tenantId')) = :tenant
                    """).bind("tenant", scope.tenantId()).mapValue(Long.class).one().block(DEADLINE));

            scopeSql(scope, """
                    UPDATE arte_platform_workspace_member SET role = 1 WHERE tenant_id = :tenant AND workspace_id = :workspace AND subject_id = :subject
                    """).bind("subject", subject).then().block(DEADLINE);
            assertEquals(PlatformErrorCodeEnum.ACCESS_DENIED, assertThrows(PlatformException.class, () -> service.changeWorkspaceRole(auth,
                    new ChangeMemberRole(new CommandMeta(RUN + "-role-admin", RUN), scope, spaceMember, 7, 1, WorkspaceRoleEnum.ADMIN))
                    .block(DEADLINE)).getCode());
            db.sql("UPDATE arte_platform_workspace_member SET version = 8 WHERE id = :id").bind("id", spaceMember).then().block(DEADLINE);
            assertEquals(8L, service.listWorkspaceMembers(auth, scope, second).block(DEADLINE).records().getFirst().version());
            assertEquals(PlatformErrorCodeEnum.ACCESS_DENIED, assertThrows(PlatformException.class,
                    () -> service.receipt(auth, workspace.operationId()).block(DEADLINE)).getCode());
            assertEquals(PlatformErrorCodeEnum.ACCESS_DENIED, assertThrows(PlatformException.class,
                    () -> service.changeWorkspaceRole(auth, upgrade).block(DEADLINE)).getCode());
            scopeSql(scope, "UPDATE arte_platform_workspace SET state = :state WHERE tenant_id = :tenant AND id = :workspace")
                    .bind("state", WorkspaceStateEnum.ARCHIVED.getValue()).then().block(DEADLINE);
            var archived = service.capabilities(auth, scope.tenantId(), scope).block(DEADLINE);
            assertTrue(archived.manage());
            assertTrue(archived.readOnly());
            assertFalse(archived.invite());
        } finally {
            purgeWorkspaceTenant(scope.tenantId(), subject)
                    .then(db.sql("DELETE FROM arte_platform_principal_identity WHERE subject_id = :subject").bind("subject", target).then())
                    .block(FIXTURE_DEADLINE);
        }
    }

    @Test
    void invitationAcceptanceKeepsMembershipVersionsAndRevalidatesTheIssuer() {
        var provider = new RbacIdentityProvider(null, null, null,
                new PlatformIdentityProperties(true, 0L, List.of()), List::of, Clock.systemUTC());
        var identity = new R2dbcRbacIdentityService(db, transactions, provider);
        var json = new PlatformJson();
        var receipts = new R2dbcCommandReceiptStore(db, transactions, json);
        var outbox = context.getBean(PublicOutboxStore.class);
        PlatformIdGenerator ids = () -> UUID.randomUUID().toString();
        var clock = Clock.systemUTC();
        var writes = new R2dbcWorkspaceWriteService(db, transactions, identity, receipts, outbox, json, ids, clock,
                DefaultWorkspacePolicies.conservativePersonalDefaults(), List.of());
        var service = new R2dbcMembershipAcceptanceService(db, transactions, identity, receipts, writes, outbox, json, ids, clock);
        var management = new R2dbcMembershipManagementService(db, transactions, identity, receipts, writes, outbox, json, ids, clock);
        var auth = authentication(actorCreatedAt, "user:list");
        var targetAuth = authenticationFor(TARGET);
        String subject = transactions.required(() -> identity.requireCurrentActor(auth)).block(DEADLINE).actor().principal().subjectId();
        String target = transactions.required(() -> identity.requireCurrentActor(targetAuth)).block(DEADLINE).actor().principal().subjectId();
        var scope = new Scope(RUN + "-accept-tenant", RUN + "-accept-space");
        var tenantInvite = new TenantCommands.AcceptTenantInvitation(new CommandMeta(RUN + "-tenant-accept", RUN), RUN + "-tenant-invite", 0);
        var spaceInvite = new AcceptInvitation(new CommandMeta(RUN + "-space-accept", RUN), RUN + "-space-invite", 0);
        var alreadyInvite = new AcceptInvitation(new CommandMeta(RUN + "-already-accept", RUN), RUN + "-already-invite", 0);
        var deniedInvite = new AcceptInvitation(new CommandMeta(RUN + "-denied-accept", RUN), RUN + "-denied-invite", 0);
        try {
            seedRenameWorkspace(scope, subject, json).then(scopeSql(scope, """
                    INSERT INTO arte_platform_membership_invitation (id, tenant_id, workspace_id, target_subject_id, issued_by, role, state, expires_at, version)
                    VALUES (:tenantInvite, :tenant, NULL, :target, :issuer, 2, 0, '2030-01-01', 0),
                           (:spaceInvite, :tenant, :workspace, :target, :issuer, 3, 0, '2030-01-01', 0),
                           (:alreadyInvite, :tenant, :workspace, :target, :issuer, 2, 0, '2030-01-01', 0),
                           (:deniedInvite, :tenant, :workspace, :target, :issuer, 2, 0, '2030-01-01', 0)
                    """).bind("target", target).bind("issuer", subject).bind("tenantInvite", tenantInvite.invitationId())
                    .bind("spaceInvite", spaceInvite.invitationId()).bind("alreadyInvite", alreadyInvite.invitationId())
                    .bind("deniedInvite", deniedInvite.invitationId()).then()).block(FIXTURE_DEADLINE);
            var pending = management.pendingInvitationCounts(targetAuth).block(DEADLINE);
            assertEquals(1L, pending.tenant());
            assertEquals(3L, pending.workspace());
            assertEquals(0L, management.pendingInvitationCounts(auth).block(DEADLINE).workspace());
            var invitationPage = new PageQuery(1, 1);
            var tenantRange = new CommandScope(scope.tenantId(), null);
            var workspaceRange = new CommandScope(scope.tenantId(), scope.workspaceId());
            var tenantInbox = management.listMyInvitations(targetAuth, false, invitationPage, InvitationStateEnum.PENDING).block(DEADLINE);
            assertEquals(1L, tenantInbox.total());
            var tenantRow = tenantInbox.records().getFirst();
            assertEquals(tenantInvite.invitationId(), tenantRow.invitationId());
            assertEquals("fixture tenant", tenantRow.targetName());
            assertEquals(ACTOR, tenantRow.inviterDisplayName());
            assertNull(tenantRow.targetDisplayName());
            assertNull(tenantRow.role());
            var tenantManagement = management.listInvitations(auth, tenantRange, invitationPage, null).block(DEADLINE);
            assertEquals(TARGET, tenantManagement.records().getFirst().targetDisplayName());
            var spaceInbox = management.listMyInvitations(targetAuth, true, invitationPage, InvitationStateEnum.PENDING).block(DEADLINE);
            assertEquals(3L, spaceInbox.total());
            assertEquals(alreadyInvite.invitationId(), spaceInbox.records().getFirst().invitationId());
            assertEquals(scope, spaceInbox.records().getFirst().scope());
            assertEquals("old name", spaceInbox.records().getFirst().targetName());
            var workspaceManagement = management.listInvitations(auth, workspaceRange, new PageQuery(2, 1), InvitationStateEnum.PENDING).block(DEADLINE);
            assertEquals(deniedInvite.invitationId(), workspaceManagement.records().getFirst().invitationId());
            assertEquals(TARGET, workspaceManagement.records().getFirst().targetDisplayName());
            assertEquals(0L, management.listMyInvitations(auth, true, invitationPage, null).block(DEADLINE).total());
            assertEquals(PlatformErrorCodeEnum.NOT_FOUND, assertThrows(PlatformException.class,
                    () -> service.acceptWorkspace(auth, spaceInvite).block(DEADLINE)).getCode());
            assertEquals("rollback invitation acceptance", assertThrows(IllegalStateException.class,
                    () -> transactions.required(() -> service.acceptWorkspace(targetAuth, spaceInvite)
                            .then(Mono.error(new IllegalStateException("rollback invitation acceptance")))).block(DEADLINE)).getMessage());
            assertEquals(1L, countOrganizationRows("arte_platform_workspace_member", "tenant_id", scope.tenantId()));
            assertEquals(0L, countOrganizationRows("arte_platform_command", "tenant_id", scope.tenantId()));
            assertEquals(0, db.sql("SELECT state FROM arte_platform_membership_invitation WHERE id = :id")
                    .bind("id", spaceInvite.invitationId()).mapValue(Integer.class).one().block(DEADLINE));

            var joined = service.acceptWorkspace(targetAuth, spaceInvite).block(DEADLINE);
            assertEquals(JoinOutcomeEnum.JOINED, joined.value().outcome());
            assertEquals(WorkspaceRoleEnum.GUEST, joined.value().member().role());
            assertEquals(0L, joined.resultVersion());
            assertEquals(joined.value().member().memberId(), db.sql("SELECT accepted_member_id FROM arte_platform_membership_invitation WHERE id = :id")
                    .bind("id", spaceInvite.invitationId()).mapValue(String.class).one().block(DEADLINE));
            assertEquals(TenantRoleEnum.GUEST.getValue(), db.sql("""
                    SELECT role FROM arte_platform_tenant_member WHERE tenant_id = :tenant AND subject_id = :subject
                    """).bind("tenant", scope.tenantId()).bind("subject", target).mapValue(Integer.class).one().block(DEADLINE));

            var upgraded = service.acceptTenant(targetAuth, tenantInvite).block(DEADLINE);
            assertEquals(JoinOutcomeEnum.JOINED, upgraded.value().outcome());
            assertEquals(TenantRoleEnum.MEMBER, upgraded.value().member().role());
            assertEquals(1L, upgraded.resultVersion());
            assertEquals(0L, db.sql("""
                    SELECT generation FROM arte_platform_tenant_member WHERE tenant_id = :tenant AND subject_id = :subject
                    """).bind("tenant", scope.tenantId()).bind("subject", target).mapValue(Long.class).one().block(DEADLINE));
            var already = service.acceptWorkspace(targetAuth, alreadyInvite).block(DEADLINE);
            assertEquals(JoinOutcomeEnum.ALREADY_MEMBER, already.value().outcome());
            assertEquals(joined.value().member(), already.value().member());
            assertEquals(1L, scopeSql(scope, "SELECT version FROM arte_platform_workspace WHERE tenant_id = :tenant AND id = :workspace")
                    .mapValue(Long.class).one().block(DEADLINE));
            assertEquals(2L, db.sql("SELECT version FROM arte_platform_tenant WHERE id = :tenant").bind("tenant", scope.tenantId())
                    .mapValue(Long.class).one().block(DEADLINE));
            assertEquals(3L, countOrganizationRows("arte_platform_audit", "tenant_id", scope.tenantId()));

            scopeSql(scope, """
                    UPDATE arte_platform_workspace_member SET role = 2 WHERE tenant_id = :tenant AND workspace_id = :workspace AND subject_id = :subject
                    """).bind("subject", subject).then().block(DEADLINE);
            assertEquals(PlatformErrorCodeEnum.ACCESS_DENIED, assertThrows(PlatformException.class,
                    () -> service.acceptWorkspace(targetAuth, deniedInvite).block(DEADLINE)).getCode());
            assertEquals(CommandDeliveryEnum.REPLAYED, service.acceptWorkspace(targetAuth, spaceInvite).block(DEADLINE).delivery());
            assertEquals(CommandDeliveryEnum.REPLAYED, service.acceptTenant(targetAuth, tenantInvite).block(DEADLINE).delivery());
            var joinedReceipt = service.receipt(targetAuth, joined.operationId()).block(DEADLINE);
            assertEquals(joined.value(), joinedReceipt.value());
            assertEquals(CommandDeliveryEnum.REPLAYED, joinedReceipt.delivery());
            assertEquals(upgraded.value(), service.receipt(targetAuth, upgraded.operationId()).block(DEADLINE).value());
            assertEquals(already.value(), service.receipt(targetAuth, already.operationId()).block(DEADLINE).value());
            assertEquals(PlatformErrorCodeEnum.NOT_FOUND, assertThrows(PlatformException.class,
                    () -> service.receipt(auth, joined.operationId()).block(DEADLINE)).getCode());
            var remaining = management.pendingInvitationCounts(targetAuth).block(DEADLINE);
            assertEquals(0L, remaining.tenant());
            assertEquals(1L, remaining.workspace());
            db.sql("UPDATE arte_platform_membership_invitation SET expires_at = '2000-01-01' WHERE id = :id")
                    .bind("id", deniedInvite.invitationId()).then().block(DEADLINE);
            assertEquals(0L, management.pendingInvitationCounts(targetAuth).block(DEADLINE).workspace());
            var expired = management.listMyInvitations(targetAuth, true, invitationPage, InvitationStateEnum.EXPIRED).block(DEADLINE);
            assertEquals(1L, expired.total());
            assertEquals(deniedInvite.invitationId(), expired.records().getFirst().invitationId());
            assertEquals(InvitationStateEnum.EXPIRED.getValue(), expired.records().getFirst().state());
            assertEquals(2L, management.listMyInvitations(targetAuth, true, invitationPage, InvitationStateEnum.ACCEPTED).block(DEADLINE).total());
            assertEquals(PlatformErrorCodeEnum.ACCESS_DENIED, assertThrows(PlatformException.class,
                    () -> management.listInvitations(targetAuth, workspaceRange, invitationPage, null).block(DEADLINE)).getCode());
            scopeSql(scope, """
                    UPDATE arte_platform_workspace_member SET version = version + 1
                    WHERE tenant_id = :tenant AND workspace_id = :workspace AND subject_id = :subject
                    """).bind("subject", target).then().block(DEADLINE);
            assertEquals(PlatformErrorCodeEnum.ACCESS_DENIED, assertThrows(PlatformException.class,
                    () -> service.receipt(targetAuth, joined.operationId()).block(DEADLINE)).getCode());
        } finally {
            purgeWorkspaceTenant(scope.tenantId(), subject)
                    .then(db.sql("DELETE FROM arte_platform_principal_identity WHERE subject_id = :subject").bind("subject", target).then())
                    .block(FIXTURE_DEADLINE);
        }
    }

    @Test
    void invitationIssueLocksBothSubjectsAndPreservesExpiryAndReplayRules() {
        var provider = new RbacIdentityProvider(null, null, null,
                new PlatformIdentityProperties(true, 0L, List.of()), List::of, Clock.systemUTC());
        var identity = new R2dbcRbacIdentityService(db, transactions, provider);
        var json = new PlatformJson();
        var receipts = new R2dbcCommandReceiptStore(db, transactions, json);
        var outbox = context.getBean(PublicOutboxStore.class);
        var defaults = DefaultWorkspacePolicies.conservativePersonalDefaults();
        Instant now = Instant.parse("2027-01-01T00:00:00Z");
        var writes = new R2dbcWorkspaceWriteService(db, transactions, identity, receipts, outbox, json,
                () -> UUID.randomUUID().toString(), Clock.fixed(now, java.time.ZoneOffset.UTC), defaults, List.of());
        var management = new R2dbcMembershipManagementService(db, transactions, identity, receipts, writes, outbox, json,
                () -> UUID.randomUUID().toString(), Clock.fixed(now, java.time.ZoneOffset.UTC));
        var auth = authentication(actorCreatedAt, "user:list");
        var targetAuth = authenticationFor(TARGET);
        String subject = transactions.required(() -> identity.requireCurrentActor(auth)).block(DEADLINE).actor().principal().subjectId();
        String target = transactions.required(() -> identity.requireCurrentActor(targetAuth)).block(DEADLINE).actor().principal().subjectId();
        var scope = new Scope(RUN + "-issue-tenant", RUN + "-issue-workspace");
        String reverseTenant = RUN + "-issue-reverse";
        var workspaceMeta = new CommandMeta(RUN + "-issue-workspace", RUN);
        var tenantMeta = new CommandMeta(RUN + "-issue-tenant", RUN);
        var reverseMeta = new CommandMeta(RUN + "-issue-reverse", RUN);
        Instant suppliedExpiry = now.plus(1, ChronoUnit.DAYS).plusNanos(789);
        var workspace = new InviteMember(workspaceMeta, scope, 0, target, WorkspaceRoleEnum.GUEST, suppliedExpiry);
        var tenant = new TenantCommands.InviteTenantMember(tenantMeta, scope.tenantId(), 0, target, null);
        var reverse = new TenantCommands.InviteTenantMember(reverseMeta, reverseTenant, 0, subject, null);
        try {
            seedRenameWorkspace(scope, subject, json).then(seedWorkspaceTenant(reverseTenant, target, json)).block(FIXTURE_DEADLINE);
            var exact = management.invitationTarget(auth, scope.tenantId(), scope, " " + TARGET + " ").block(DEADLINE);
            assertEquals(target, exact.subjectId());
            assertEquals(TARGET, exact.displayName());
            assertEquals(exact, management.invitationTarget(auth, scope.tenantId(), null, TARGET).block(DEADLINE));
            assertEquals(PlatformErrorCodeEnum.NOT_FOUND, assertThrows(PlatformException.class, () ->
                    management.invitationTarget(auth, scope.tenantId(), null, TARGET.toUpperCase(java.util.Locale.ROOT)).block(DEADLINE)).getCode());
            assertEquals(PlatformErrorCodeEnum.NOT_FOUND, assertThrows(PlatformException.class, () ->
                    management.invitationTarget(targetAuth, scope.tenantId(), scope, ACTOR).block(DEADLINE)).getCode());
            assertEquals(PlatformErrorCodeEnum.INVALID_ARGUMENT, assertThrows(PlatformException.class, () -> writes.inviteTenantMember(auth,
                    new TenantCommands.InviteTenantMember(tenantMeta, scope.tenantId(), 0, target, now.plus(31, ChronoUnit.DAYS)))
                    .block(DEADLINE)).getCode());
            assertEquals(PlatformErrorCodeEnum.ACCESS_DENIED, assertThrows(PlatformException.class, () -> writes.inviteMember(auth,
                    new InviteMember(workspaceMeta, scope, 0, subject, WorkspaceRoleEnum.MEMBER, null)).block(DEADLINE)).getCode());
            assertThrows(IllegalStateException.class, () -> transactions.required(() -> writes.inviteTenantMember(auth, tenant)
                    .then(Mono.error(new IllegalStateException("rollback invitation issue")))).block(DEADLINE));
            assertEquals(0L, countOrganizationRows("arte_platform_membership_invitation", "tenant_id", scope.tenantId()));
            assertEquals(0L, countOrganizationRows("arte_platform_command", "tenant_id", scope.tenantId()));
            assertEquals(0L, countOrganizationRows("arte_platform_audit", "tenant_id", scope.tenantId()));

            var issued = Mono.zip(writes.inviteMember(auth, workspace), writes.inviteTenantMember(targetAuth, reverse)).block(FIXTURE_DEADLINE);
            assertEquals(target, issued.getT1().value().targetSubjectId());
            assertEquals(subject, issued.getT2().value().targetSubjectId());
            assertEquals(WorkspaceRoleEnum.GUEST, issued.getT1().value().role());
            assertEquals(suppliedExpiry.truncatedTo(ChronoUnit.MICROS), issued.getT1().value().expiresAt());
            assertEquals(CommandDeliveryEnum.REPLAYED, writes.inviteMember(auth, workspace).block(DEADLINE).delivery());
            var defaultExpiry = writes.inviteTenantMember(auth, tenant).block(DEADLINE);
            assertEquals(now.plus(7, ChronoUnit.DAYS), defaultExpiry.value().expiresAt());
            assertEquals(defaultExpiry.value(), writes.receipt(auth, defaultExpiry.operationId()).block(DEADLINE).value());
            assertEquals(issued.getT1().value(), writes.receipt(auth, issued.getT1().operationId()).block(DEADLINE).value());
            assertEquals(PlatformErrorCodeEnum.NOT_FOUND, assertThrows(PlatformException.class,
                    () -> writes.receipt(targetAuth, issued.getT1().operationId()).block(DEADLINE)).getCode());
            assertEquals(PlatformErrorCodeEnum.IDEMPOTENCY_CONFLICT, assertThrows(PlatformException.class, () -> writes.inviteMember(auth,
                    new InviteMember(workspaceMeta, scope, 0, target, WorkspaceRoleEnum.MEMBER, suppliedExpiry)).block(DEADLINE)).getCode());
            assertEquals(PlatformErrorCodeEnum.INVITATION_PENDING, assertThrows(PlatformException.class, () -> writes.inviteTenantMember(auth,
                    new TenantCommands.InviteTenantMember(new CommandMeta(RUN + "-issue-duplicate", RUN), scope.tenantId(), 0, target, null))
                    .block(DEADLINE)).getCode());
            assertEquals(2L, countOrganizationRows("arte_platform_membership_invitation", "tenant_id", scope.tenantId()));
            assertEquals(2L, countOrganizationRows("arte_platform_command", "tenant_id", scope.tenantId()));
            assertEquals(2L, countOrganizationRows("arte_platform_audit", "tenant_id", scope.tenantId()));

            var afterExpiry = new R2dbcWorkspaceWriteService(db, transactions, identity, receipts, outbox, json,
                    () -> UUID.randomUUID().toString(), Clock.fixed(suppliedExpiry, java.time.ZoneOffset.UTC), defaults, List.of());
            assertEquals(PlatformErrorCodeEnum.ACCESS_DENIED, assertThrows(PlatformException.class,
                    () -> afterExpiry.inviteMember(auth, workspace).block(DEADLINE)).getCode());
            assertEquals(PlatformErrorCodeEnum.ACCESS_DENIED, assertThrows(PlatformException.class,
                    () -> afterExpiry.receipt(auth, issued.getT1().operationId()).block(DEADLINE)).getCode());
            scopeSql(scope, "UPDATE arte_platform_workspace SET state = 1 WHERE tenant_id = :tenant AND id = :workspace").then().block(DEADLINE);
            assertEquals(PlatformErrorCodeEnum.SPACE_READ_ONLY, assertThrows(PlatformException.class,
                    () -> writes.inviteMember(auth, workspace).block(DEADLINE)).getCode());
        } finally {
            purgeWorkspaceTenantRows(reverseTenant).then(purgeWorkspaceTenant(scope.tenantId(), subject))
                    .then(db.sql("DELETE FROM arte_platform_principal_identity WHERE subject_id = :subject").bind("subject", target).then())
                    .block(FIXTURE_DEADLINE);
        }
    }

    @Test
    void invitationRevocationRechecksCurrentManagersAndRollsBackWithCaller() {
        var provider = new RbacIdentityProvider(null, null, null,
                new PlatformIdentityProperties(true, 0L, List.of()), List::of, Clock.systemUTC());
        var identity = new R2dbcRbacIdentityService(db, transactions, provider);
        var json = new PlatformJson();
        var writes = new R2dbcWorkspaceWriteService(db, transactions, identity, new R2dbcCommandReceiptStore(db, transactions, json),
                context.getBean(PublicOutboxStore.class), json, () -> UUID.randomUUID().toString(), Clock.systemUTC(),
                DefaultWorkspacePolicies.conservativePersonalDefaults(), List.of());
        var auth = authentication(actorCreatedAt, "user:list");
        String subject = transactions.required(() -> identity.requireCurrentActor(auth)).block(DEADLINE).actor().principal().subjectId();
        var targetAuth = authenticationFor(TARGET);
        String target = transactions.required(() -> identity.requireCurrentActor(targetAuth)).block(DEADLINE).actor().principal().subjectId();
        var scope = new Scope(RUN + "-revoke-tenant", RUN + "-revoke-space");
        String tenantId = RUN + "-tenant-revoke";
        String spaceId = RUN + "-space-revoke";
        String expiredId = RUN + "-expired-revoke";
        var tenantMeta = new CommandMeta(RUN + "-revoke-tenant", RUN);
        var spaceMeta = new CommandMeta(RUN + "-revoke-space", RUN);
        var tenant = new TenantCommands.RevokeTenantInvitation(tenantMeta, scope.tenantId(), 0, tenantId, 0);
        var workspace = new RevokeInvitation(spaceMeta, scope, spaceId, 0, 1);
        try {
            seedRenameWorkspace(scope, subject, json)
                    .then(scopeSql(scope, """
                            INSERT INTO arte_platform_membership_invitation (id, tenant_id, workspace_id, target_subject_id, issued_by, role,
                                state, expires_at, version) VALUES (:tenantInvite, :tenant, NULL, :target, :actor, 2, 0, '2030-01-01', 0),
                                (:workspaceInvite, :tenant, :workspace, :target, :actor, 3, 0, '2030-01-01', 0),
                                (:expiredInvite, :tenant, :workspace, :target, :actor, 2, 0, '2020-01-01', 0)
                            """).bind("actor", subject).bind("target", target).bind("tenantInvite", tenantId)
                            .bind("workspaceInvite", spaceId).bind("expiredInvite", expiredId).then())
                    .then(scopeSql(scope, "UPDATE arte_platform_workspace SET state = 1, version = 1 WHERE tenant_id = :tenant AND id = :workspace").then())
                    .block(FIXTURE_DEADLINE);
            assertEquals(PlatformErrorCodeEnum.VERSION_CONFLICT, assertThrows(PlatformException.class, () -> writes.revokeInvitation(auth,
                    new RevokeInvitation(spaceMeta, scope, spaceId, 0, 0)).block(DEADLINE)).getCode());
            assertEquals(PlatformErrorCodeEnum.NOT_FOUND, assertThrows(PlatformException.class, () -> writes.revokeInvitation(auth,
                    new RevokeInvitation(spaceMeta, scope, tenantId, 0, 1)).block(DEADLINE)).getCode());
            assertEquals(PlatformErrorCodeEnum.VERSION_CONFLICT, assertThrows(PlatformException.class, () -> writes.revokeInvitation(auth,
                    new RevokeInvitation(spaceMeta, scope, expiredId, 0, 1)).block(DEADLINE)).getCode());
            var result = Mono.zip(writes.revokeTenantInvitation(auth, tenant), writes.revokeTenantInvitation(auth, tenant)).block(FIXTURE_DEADLINE);
            assertEquals(Set.of(CommandDeliveryEnum.APPLIED, CommandDeliveryEnum.REPLAYED), Set.of(result.getT1().delivery(), result.getT2().delivery()));
            assertEquals(result.getT1().operationId(), result.getT2().operationId());
            assertEquals(InvitationStateEnum.REVOKED, result.getT1().value().state());
            assertEquals(target, result.getT1().value().targetSubjectId());
            assertEquals(1L, result.getT1().resultVersion());
            assertEquals(PlatformErrorCodeEnum.IDEMPOTENCY_CONFLICT, assertThrows(PlatformException.class, () -> writes.revokeTenantInvitation(auth,
                    new TenantCommands.RevokeTenantInvitation(tenantMeta, scope.tenantId(), 0, spaceId, 0)).block(DEADLINE)).getCode());

            assertThrows(IllegalStateException.class, () -> transactions.required(() -> writes.revokeInvitation(auth, workspace)
                    .then(Mono.error(new IllegalStateException("rollback invitation revocation")))).block(DEADLINE));
            assertEquals(0, db.sql("SELECT state FROM arte_platform_membership_invitation WHERE id = :id").bind("id", spaceId)
                    .mapValue(Integer.class).one().block(DEADLINE));
            assertEquals(1L, countOrganizationRows("arte_platform_command", "tenant_id", scope.tenantId()));
            assertEquals(1L, countOrganizationRows("arte_platform_audit", "tenant_id", scope.tenantId()));
            var revoked = writes.revokeInvitation(auth, workspace).block(DEADLINE);
            assertEquals(CommandDeliveryEnum.APPLIED, revoked.delivery());
            assertEquals(InvitationStateEnum.REVOKED, revoked.value().state());
            assertEquals(result.getT1().value(), writes.receipt(auth, result.getT1().operationId()).block(DEADLINE).value());
            assertEquals(revoked.value(), writes.receipt(auth, revoked.operationId()).block(DEADLINE).value());
            assertEquals(1L, scopeSql(scope, "SELECT version FROM arte_platform_workspace WHERE tenant_id = :tenant AND id = :workspace")
                    .mapValue(Long.class).one().block(DEADLINE));
            assertEquals(0L, db.sql("SELECT version FROM arte_platform_tenant WHERE id = :tenant").bind("tenant", scope.tenantId())
                    .mapValue(Long.class).one().block(DEADLINE));
            assertEquals(2L, db.sql("""
                    SELECT COUNT(*) FROM arte_platform_audit WHERE tenant_id = :tenant AND actor_subject_id = :actor
                      AND operation_id IN (:tenantOperation, :workspaceOperation)
                    """).bind("tenant", scope.tenantId()).bind("actor", subject).bind("tenantOperation", result.getT1().operationId())
                    .bind("workspaceOperation", revoked.operationId()).mapValue(Long.class).one().block(DEADLINE));
            assertEquals(2L, db.sql("""
                    SELECT COUNT(*) FROM arte_platform_outbox WHERE event_type IN ('tenant:invitation:revoke', 'workspace:invitation:revoke')
                      AND JSON_UNQUOTE(JSON_EXTRACT(event, '$.scope.tenantId')) = :tenant
                      AND JSON_UNQUOTE(JSON_EXTRACT(event, '$.attributes.recordId')) IN (:tenantInvite, :workspaceInvite)
                    """).bind("tenant", scope.tenantId()).bind("tenantInvite", tenantId).bind("workspaceInvite", spaceId)
                    .mapValue(Long.class).one().block(DEADLINE));
            assertEquals(CommandDeliveryEnum.REPLAYED, writes.revokeInvitation(auth, workspace).block(DEADLINE).delivery());
            scopeSql(scope, "UPDATE arte_platform_workspace_member SET role = 2 WHERE tenant_id = :tenant AND workspace_id = :workspace").then()
                    .then(db.sql("UPDATE arte_platform_tenant_member SET role = 2 WHERE tenant_id = :tenant").bind("tenant", scope.tenantId()).then())
                    .block(DEADLINE);
            assertEquals(PlatformErrorCodeEnum.ACCESS_DENIED,
                    assertThrows(PlatformException.class, () -> writes.revokeTenantInvitation(auth, tenant).block(DEADLINE)).getCode());
            assertEquals(PlatformErrorCodeEnum.ACCESS_DENIED,
                    assertThrows(PlatformException.class, () -> writes.revokeInvitation(auth, workspace).block(DEADLINE)).getCode());
            assertEquals(PlatformErrorCodeEnum.ACCESS_DENIED, assertThrows(PlatformException.class,
                    () -> writes.receipt(auth, result.getT1().operationId()).block(DEADLINE)).getCode());
            assertEquals(PlatformErrorCodeEnum.ACCESS_DENIED, assertThrows(PlatformException.class,
                    () -> writes.receipt(auth, revoked.operationId()).block(DEADLINE)).getCode());
        } finally {
            purgeWorkspaceTenant(scope.tenantId(), subject)
                    .then(db.sql("DELETE FROM arte_platform_principal_identity WHERE subject_id = :subject").bind("subject", target).then())
                    .block(FIXTURE_DEADLINE);
        }
    }

    @Test
    void workspaceLeaveRevokesPendingInvitationsAndReplaysOnlyWhileMembershipRemainsRevoked() {
        var rules = new RbacIdentityProvider(null, null, null,
                new PlatformIdentityProperties(true, 0L, List.of()), List::of, Clock.systemUTC());
        var identity = new R2dbcRbacIdentityService(db, transactions, rules);
        var json = new PlatformJson();
        var service = new R2dbcWorkspaceWriteService(db, transactions, identity, new R2dbcCommandReceiptStore(db, transactions, json),
                context.getBean(PublicOutboxStore.class), json, () -> UUID.randomUUID().toString(), Clock.systemUTC(),
                DefaultWorkspacePolicies.conservativePersonalDefaults(), List.of());
        var auth = authentication(actorCreatedAt, "user:list");
        String subject = transactions.required(() -> identity.requireCurrentActor(auth)).block(DEADLINE).actor().principal().subjectId();
        var scope = new Scope(RUN + "-leave-tenant", RUN + "-leave-space");
        var command = new LeaveWorkspace(new CommandMeta(RUN + "-leave", RUN), scope, 0, 0);
        String invitation = RUN + "-leave-invitation";
        try {
            seedRenameWorkspace(scope, subject, json).block(DEADLINE);
            assertEquals(PlatformErrorCodeEnum.ACCESS_DENIED,
                    assertThrows(PlatformException.class, () -> service.leave(auth, command).block(DEADLINE)).getCode());
            scopeSql(scope, "UPDATE arte_platform_workspace_member SET role = 2 WHERE tenant_id = :tenant AND workspace_id = :workspace").then()
                    .then(scopeSql(scope, "UPDATE arte_platform_workspace SET state = 1 WHERE tenant_id = :tenant AND id = :workspace").then())
                    .then(scopeSql(scope, """
                            INSERT INTO arte_platform_membership_invitation (id, tenant_id, workspace_id, target_subject_id, issued_by, role,
                                state, expires_at, version) VALUES (:id, :tenant, :workspace, :subject, :subject, 2, 0, '2030-01-01', 0)
                            """).bind("id", invitation).bind("subject", subject).then()).block(DEADLINE);
            var invitationState = db.sql("SELECT state FROM arte_platform_membership_invitation WHERE id = :id")
                    .bind("id", invitation).mapValue(Integer.class).one();
            assertThrows(IllegalStateException.class, () -> transactions.required(() -> service.leave(auth, command)
                    .then(Mono.error(new IllegalStateException("rollback after leave")))).block(DEADLINE));
            assertEquals(0, invitationState.block(DEADLINE));
            assertEquals(0L, countOrganizationRows("arte_platform_command", "tenant_id", scope.tenantId()));
            assertEquals(0L, countOrganizationRows("arte_platform_audit", "tenant_id", scope.tenantId()));

            var concurrent = Mono.zip(service.leave(auth, command), service.leave(auth, command)).block(DEADLINE);
            var first = concurrent.getT1();
            assertEquals(Set.of(CommandDeliveryEnum.APPLIED, CommandDeliveryEnum.REPLAYED), Set.of(first.delivery(), concurrent.getT2().delivery()));
            assertEquals(first.operationId(), concurrent.getT2().operationId());
            assertEquals(1L, first.resultVersion());
            assertEquals(2, invitationState.block(DEADLINE));
            var leaveReceipt = service.receipt(auth, first.operationId()).block(DEADLINE);
            assertEquals(CommandDeliveryEnum.REPLAYED, leaveReceipt.delivery());
            assertEquals(first.resultVersion(), leaveReceipt.resultVersion());
            assertNull(leaveReceipt.value());
            var persisted = scopeSql(scope, """
                    SELECT space.version, space.auth_epoch, member.state, member.version AS member_version, member.generation
                    FROM arte_platform_workspace space JOIN arte_platform_workspace_member member
                      ON member.tenant_id = space.tenant_id AND member.workspace_id = space.id
                    WHERE space.tenant_id = :tenant AND space.id = :workspace
                    """).fetch().one().block(DEADLINE);
            assertEquals(Map.of("version", 1L, "auth_epoch", 5L, "state", 1, "member_version", 1L, "generation", 0L), persisted);
            assertEquals(1L, db.sql("""
                    SELECT COUNT(*) FROM arte_platform_outbox WHERE event_type = 'workspace:member:leave'
                      AND JSON_UNQUOTE(JSON_EXTRACT(event, '$.scope.tenantId')) = :tenant
                    """).bind("tenant", scope.tenantId()).mapValue(Long.class).one().block(DEADLINE));
            scopeSql(scope, """
                    UPDATE arte_platform_workspace_member SET state = 0, version = 2, generation = 1
                    WHERE tenant_id = :tenant AND workspace_id = :workspace
                    """).then().block(DEADLINE);
            assertEquals(PlatformErrorCodeEnum.ACCESS_DENIED,
                    assertThrows(PlatformException.class, () -> service.leave(auth, command).block(DEADLINE)).getCode());
            assertEquals(PlatformErrorCodeEnum.ACCESS_DENIED, assertThrows(PlatformException.class,
                    () -> service.receipt(auth, first.operationId()).block(DEADLINE)).getCode());
        } finally {
            purgeWorkspaceTenant(scope.tenantId(), subject).block(DEADLINE);
        }
    }

    @Test
    void workspaceRenameReauthorizesReplayAndCommitsOrRollsBackAllWrites() {
        var rules = new RbacIdentityProvider(null, null, null,
                new PlatformIdentityProperties(true, 0L, List.of()), List::of, Clock.systemUTC());
        var identity = new R2dbcRbacIdentityService(db, transactions, rules);
        var json = new PlatformJson();
        var receipts = new R2dbcCommandReceiptStore(db, transactions, json);
        var outbox = context.getBean(PublicOutboxStore.class);
        PlatformIdGenerator ids = () -> UUID.randomUUID().toString();
        var defaults = DefaultWorkspacePolicies.conservativePersonalDefaults();
        var service = new R2dbcWorkspaceWriteService(db, transactions, identity, receipts, outbox, json, ids, Clock.systemUTC(),
                defaults, List.of());
        var auth = authentication(actorCreatedAt, "user:list");
        String subject = transactions.required(() -> identity.requireCurrentActor(auth)).block(DEADLINE).actor().principal().subjectId();
        var otherAuth = authenticationFor(TARGET);
        String otherSubject = transactions.required(() -> identity.requireCurrentActor(otherAuth)).block(DEADLINE).actor().principal().subjectId();
        var scope = new Scope(RUN + "-rename-tenant", RUN + "-rename-space");
        var command = new RenameWorkspace(new CommandMeta(RUN + "-rename", RUN), scope, 0, "new name", "new description");
        try {
            seedRenameWorkspace(scope, subject, json).block(DEADLINE);
            var results = Mono.zip(service.rename(auth, command), service.rename(auth, command)).block(DEADLINE);
            assertNotNull(results);
            var first = results.getT1();
            var second = results.getT2();
            assertEquals(Set.of(CommandDeliveryEnum.APPLIED, CommandDeliveryEnum.REPLAYED), Set.of(first.delivery(), second.delivery()));
            assertEquals(first.operationId(), second.operationId());
            assertEquals(first.value(), second.value());
            assertEquals(first.acceptedAt(), second.acceptedAt());
            assertEquals(1L, first.resultVersion());
            assertWorkspaceRenameWrites(scope, subject, first.operationId());
            var history = service.receipt(auth, first.operationId()).block(DEADLINE);
            assertEquals(CommandDeliveryEnum.REPLAYED, history.delivery());
            assertEquals(first.value(), history.value());
            assertEquals(first.completedAt(), history.completedAt());
            assertNull(service.receipt(auth, UUID.randomUUID().toString()).block(DEADLINE));
            assertEquals(PlatformErrorCodeEnum.NOT_FOUND, assertThrows(PlatformException.class,
                    () -> service.receipt(otherAuth, first.operationId()).block(DEADLINE)).getCode());

            var conflict = new RenameWorkspace(command.meta(), scope, 0, "different", "new description");
            assertEquals(PlatformErrorCodeEnum.IDEMPOTENCY_CONFLICT,
                    assertThrows(PlatformException.class, () -> service.rename(auth, conflict).block(DEADLINE)).getCode());
            var stale = new RenameWorkspace(new CommandMeta(RUN + "-stale", RUN), scope, 0, "stale", "");
            assertEquals(PlatformErrorCodeEnum.VERSION_CONFLICT,
                    assertThrows(PlatformException.class, () -> service.rename(auth, stale).block(DEADLINE)).getCode());

            var updateRole = scopeSql(scope, """
                    UPDATE arte_platform_workspace_member SET role = :role
                    WHERE tenant_id = :tenant AND workspace_id = :workspace
                    """);
            updateRole.bind("role", 2).then().block(DEADLINE);
            assertEquals(CommandDeliveryEnum.REPLAYED, service.rename(auth, command).block(DEADLINE).delivery());
            var rejected = new RenameWorkspace(new CommandMeta(RUN + "-rejected", RUN), scope, 1, "rejected", "");
            assertEquals(PlatformErrorCodeEnum.ACCESS_DENIED,
                    assertThrows(PlatformException.class, () -> service.rename(auth, rejected).block(DEADLINE)).getCode());
            updateRole.bind("role", 0).then().block(DEADLINE);

            var failAtReceipt = new AtomicInteger();
            var failing = new R2dbcWorkspaceWriteService(db, transactions, identity, receipts, outbox, json,
                    () -> failAtReceipt.getAndIncrement() == 0 ? first.operationId() : ids.nextId(), Clock.systemUTC(), defaults, List.of());
            assertThrows(IllegalStateException.class, () -> failing.rename(auth, rejected).block(DEADLINE));
            assertWorkspaceRenameWrites(scope, subject, first.operationId());

            scopeSql(scope, "UPDATE arte_platform_workspace SET state = 1 WHERE tenant_id = :tenant AND id = :workspace")
                    .then().block(DEADLINE);
            assertEquals(PlatformErrorCodeEnum.SPACE_READ_ONLY,
                    assertThrows(PlatformException.class, () -> service.rename(auth, rejected).block(DEADLINE)).getCode());
            assertEquals(history, service.receipt(auth, first.operationId()).block(DEADLINE));
            scopeSql(scope, "UPDATE arte_platform_workspace_member SET state = 1 WHERE tenant_id = :tenant AND workspace_id = :workspace")
                    .then().block(DEADLINE);
            assertEquals(PlatformErrorCodeEnum.NOT_FOUND,
                    assertThrows(PlatformException.class, () -> service.rename(auth, command).block(DEADLINE)).getCode());
            assertEquals(PlatformErrorCodeEnum.NOT_FOUND, assertThrows(PlatformException.class,
                    () -> service.receipt(auth, first.operationId()).block(DEADLINE)).getCode());
        } finally {
            purgeWorkspaceTenant(scope.tenantId(), subject)
                    .then(db.sql("DELETE FROM arte_platform_principal_identity WHERE subject_id = :subject").bind("subject", otherSubject).then())
                    .block(FIXTURE_DEADLINE);
        }
    }

    private static Mono<Void> purgeWorkspaceTenant(String tenant, String subject) {
        return purgeWorkspaceTenantRows(tenant)
                .then(db.sql("DELETE FROM arte_platform_principal_identity WHERE subject_id = :subject").bind("subject", subject).then())
                .then(purgeEvents());
    }

    @Test
    void workspaceArchiveAndRestoreValidateGovernanceAndCommitStateEpochAndReceiptTogether() {
        var clock = Clock.systemUTC();
        var rules = new RbacIdentityProvider(null, null, null,
                new PlatformIdentityProperties(true, 0L, List.of()), List::of, clock);
        var identity = new R2dbcRbacIdentityService(db, transactions, rules);
        var json = new PlatformJson();
        var receipts = new R2dbcCommandReceiptStore(db, transactions, json);
        var outbox = context.getBean(PublicOutboxStore.class);
        var service = new R2dbcWorkspaceWriteService(db, transactions, identity, receipts, outbox, json,
                () -> UUID.randomUUID().toString(), clock, DefaultWorkspacePolicies.conservativePersonalDefaults(), List.of());
        var auth = authentication(actorCreatedAt, "user:list");
        String subject = transactions.required(() -> identity.requireCurrentActor(auth)).block(DEADLINE).actor().principal().subjectId();
        var scope = new Scope(RUN + "-archive-tenant", RUN + "-archive-space");
        var lifecycle = workspaceClosureService(identity, json, clock,
                new R2dbcWorkspaceRetentionChecks(db, json, new MockEnvironment(), new StaticListableBeanFactory(), List.of()));
        var archive = new com.arte.core.pojo.workspace.WorkspaceCommands.ChangeWorkspaceState(
                new CommandMeta(RUN + "-archive", RUN), scope, 0, "maintenance");
        var restore = new com.arte.core.pojo.workspace.WorkspaceCommands.ChangeWorkspaceState(
                new CommandMeta(RUN + "-restore", RUN), scope, 1, "");
        try {
            seedRenameWorkspace(scope, subject, json).block(DEADLINE);
            // 租户负责人即使没有工作区成员关系，仍可治理该空间。
            scopeSql(scope, "DELETE FROM arte_platform_workspace_member WHERE tenant_id = :tenant AND workspace_id = :workspace")
                    .then().block(DEADLINE);
            var applied = service.archive(auth, archive).block(DEADLINE);
            assertEquals(WorkspaceStateEnum.ARCHIVED, applied.value().state());
            assertEquals(WorkspaceRoleEnum.OWNER, applied.value().currentRole());
            assertEquals(1L, applied.resultVersion());
            assertEquals(CommandDeliveryEnum.REPLAYED, service.archive(auth, archive).block(DEADLINE).delivery());
            var lookup = lifecycle.receipt(auth, applied.operationId()).block(DEADLINE);
            assertEquals(CommandDeliveryEnum.REPLAYED, lookup.delivery());
            assertEquals(applied.value(), lookup.value());
            assertEquals(PlatformErrorCodeEnum.NOT_FOUND, assertThrows(PlatformException.class,
                    () -> lifecycle.receipt(authenticationFor(TARGET), applied.operationId()).block(DEADLINE)).getCode());
            var different = new com.arte.core.pojo.workspace.WorkspaceCommands.ChangeWorkspaceState(archive.meta(), scope, 0, "changed");
            assertEquals(PlatformErrorCodeEnum.IDEMPOTENCY_CONFLICT,
                    assertThrows(PlatformException.class, () -> service.archive(auth, different).block(DEADLINE)).getCode());
            assertThrows(IllegalStateException.class, () -> transactions.required(() -> service.unarchive(auth, restore)
                    .doOnNext(value -> assertEquals(WorkspaceStateEnum.ACTIVE, value.value().state()))
                    .then(Mono.error(new IllegalStateException("rollback restore")))).block(DEADLINE));
            assertEquals(1L, countOrganizationRows("arte_platform_command", "tenant_id", scope.tenantId()));
            assertEquals(1L, countOrganizationRows("arte_platform_audit", "tenant_id", scope.tenantId()));
            assertEquals(1L, workspaceLifecycleEvents(scope));
            assertEquals(2L, service.unarchive(auth, restore).block(DEADLINE).resultVersion());
            assertEquals(6L, scopeSql(scope, "SELECT auth_epoch FROM arte_platform_workspace WHERE tenant_id = :tenant AND id = :workspace")
                    .mapValue(Long.class).one().block(DEADLINE));
            assertEquals(2L, countOrganizationRows("arte_platform_command", "tenant_id", scope.tenantId()));
            assertEquals(2L, countOrganizationRows("arte_platform_audit", "tenant_id", scope.tenantId()));
            assertEquals(2L, workspaceLifecycleEvents(scope));

            db.sql("UPDATE arte_platform_tenant SET type = 0, personal_subject_id = :actor WHERE id = :tenant")
                    .bind("actor", subject).bind("tenant", scope.tenantId()).then()
                    .then(scopeSql(scope, """
                            INSERT INTO arte_platform_workspace_preference (subject_id, default_tenant_id, default_workspace_id, favorites, version)
                            VALUES (:actor, :tenant, :workspace, '{"scopes":[]}', 0)
                            """).bind("actor", subject).then()).block(DEADLINE);
            var protect = new com.arte.core.pojo.workspace.WorkspaceCommands.ChangeWorkspaceState(new CommandMeta(RUN + "-default", RUN), scope, 2, "");
            assertEquals(PlatformErrorCodeEnum.POLICY_DENIED,
                    assertThrows(PlatformException.class, () -> service.archive(auth, protect).block(DEADLINE)).getCode());
            db.sql("UPDATE arte_platform_tenant_member SET role = 2 WHERE tenant_id = :tenant").bind("tenant", scope.tenantId()).then().block(DEADLINE);
            assertEquals(PlatformErrorCodeEnum.NOT_FOUND,
                    assertThrows(PlatformException.class, () -> service.archive(auth, archive).block(DEADLINE)).getCode());
            assertEquals(PlatformErrorCodeEnum.NOT_FOUND, assertThrows(PlatformException.class,
                    () -> lifecycle.receipt(auth, applied.operationId()).block(DEADLINE)).getCode());
        } finally {
            db.sql("DELETE FROM arte_platform_workspace_preference WHERE default_tenant_id = :tenant").bind("tenant", scope.tenantId()).then()
                    .then(purgeWorkspaceTenant(scope.tenantId(), subject)).block(DEADLINE);
        }
    }

    @Test
    void workspaceClosureReadsPersistedWorkAndAppliesCurrentScopeAndPagination() {
        var clock = Clock.systemUTC();
        var identity = new R2dbcRbacIdentityService(db, transactions, new RbacIdentityProvider(null, null, null,
                new PlatformIdentityProperties(true, 0L, List.of()), List::of, clock));
        var json = new PlatformJson();
        var retention = new R2dbcWorkspaceRetentionChecks(db, json, new MockEnvironment(), new StaticListableBeanFactory(), List.of());
        var service = workspaceClosureService(identity, json, clock, retention);
        var auth = authentication(actorCreatedAt, "user:list");
        String subject = transactions.required(() -> identity.requireCurrentActor(auth)).block(DEADLINE).actor().principal().subjectId();
        var scope = new Scope(RUN + "-closure-read-tenant", RUN + "-closure-read-space");
        String id = RUN + "-closure-read-operation";
        var now = com.arte.core.application.platform.PlatformTimes.businessNow(clock);
        var operation = new ClosureOperation(id, scope, subject, "retention", ClosureWorkStateEnum.WAITING_EVIDENCE, 1, now, now);
        var blocker = new ClosureBlocker("ai", "retention", "BUDGET_HELD", true);
        var item = new ClosureWorkItem(id, scope, "ai", "retention", Set.of(scope.workspaceId()), ClosureWorkStateEnum.WAITING_EVIDENCE,
                2, null, null, null);
        try {
            seedRenameWorkspace(scope, subject, json).block(DEADLINE);
            var allowed = service.capabilities(auth, scope).block(DEADLINE);
            assertTrue(allowed.archive());
            assertTrue(allowed.close());
            assertFalse(allowed.restore());
            scopeSql(scope, "UPDATE arte_platform_workspace SET state = 2 WHERE tenant_id = :tenant AND id = :workspace").then()
                    .then(scopeSql(scope, """
                            INSERT INTO arte_platform_workspace_closure (id, tenant_id, workspace_id, state, version, updated_at, payload)
                            VALUES (:id, :tenant, :workspace, :state, :version, UTC_TIMESTAMP(6), :payload)
                            """).bind("id", id).bind("state", operation.state().getValue()).bind("version", operation.version())
                            .bind("payload", json.write(operation)).then())
                    .then(db.sql("""
                            INSERT INTO arte_platform_workspace_closure_work (operation_id, domain, work_key, version, fencing, lease_until, payload)
                            VALUES (:id, 'ai', 'retention', :version, 1, NULL, :payload)
                            """).bind("id", id).bind("version", item.version())
                            .bind("payload", json.write(new JdbcWorkspaceClosureStore.Work(item, List.of(blocker)))).then()).block(DEADLINE);
            assertFalse(service.capabilities(auth, scope).block(DEADLINE).close());
            var progress = service.progress(auth, scope, id).block(DEADLINE);
            assertEquals(ClosureWorkStateEnum.WAITING_EVIDENCE, progress.state());
            assertEquals(List.of(blocker), progress.blockers());
            var page = service.list(auth, new PageQuery(1, 1)).block(DEADLINE);
            assertEquals(1L, page.total());
            assertEquals("old name", page.records().getFirst().workspaceName());
            assertEquals(progress, page.records().getFirst().closure());
            assertTrue(service.list(auth, new PageQuery(2, 1)).block(DEADLINE).records().isEmpty());
            var other = authenticationFor(TARGET);
            assertEquals(0L, service.list(other, new PageQuery(1, 1)).block(DEADLINE).total());
            assertEquals(PlatformErrorCodeEnum.NOT_FOUND, assertThrows(PlatformException.class,
                    () -> service.progress(other, scope, id).block(DEADLINE)).getCode());
        } finally {
            db.sql("DELETE FROM arte_platform_workspace_closure_work WHERE operation_id = :id").bind("id", id).then()
                    .then(db.sql("DELETE FROM arte_platform_workspace_closure WHERE id = :id").bind("id", id).then())
                    .then(purgeWorkspaceTenant(scope.tenantId(), subject)).block(DEADLINE);
        }
    }

    @Test
    void workspaceClosurePreviewReadsRetentionAndFailsClosedWhenArticleAuthorityIsMissing() {
        var clock = Clock.systemUTC();
        var identity = new R2dbcRbacIdentityService(db, transactions, new RbacIdentityProvider(null, null, null,
                new PlatformIdentityProperties(true, 0L, List.of()), List::of, clock));
        var json = new PlatformJson();
        var environment = new MockEnvironment().withProperty("arte.article.writing.enabled", "true");
        var article = org.mockito.Mockito.mock(com.arte.core.spi.workspace.WorkspaceClosureInspector.class);
        org.mockito.Mockito.when(article.domain()).thenReturn("article");
        var retention = new R2dbcWorkspaceRetentionChecks(db, json, environment, new StaticListableBeanFactory(), List.of(article));
        var service = workspaceClosureService(identity, json, clock, retention);
        var missing = new R2dbcWorkspaceRetentionChecks(db, json, environment, new StaticListableBeanFactory(), List.of());
        var withoutArticle = workspaceClosureService(identity, json, clock, missing);
        var auth = authentication(actorCreatedAt, "user:list");
        String subject = transactions.required(() -> identity.requireCurrentActor(auth)).block(DEADLINE).actor().principal().subjectId();
        var scope = new Scope(RUN + "-closure-preview-tenant", RUN + "-closure-preview-space");
        var owner = new ExecutionOwner(scope.tenantId(), scope.workspaceId(), subject);
        String budget = RUN + "-closure-preview-budget";
        var currency = Currency.getInstance("CNY");
        var held = new Money(BigDecimal.ONE, currency);
        var account = new BudgetCommands.Account(budget, owner, held, held, new Money(BigDecimal.ZERO, currency),
                new DefinitionRef("rate", RUN + "-closure-rate", "1"), 0);
        String accountKey = CanonicalJson.key(budget);
        try {
            seedRenameWorkspace(scope, subject, json)
                    .then(db.sql("INSERT INTO arte_ai_account (id_key, owner_key, workspace_snapshot) VALUES (:id, :owner, :data)")
                            .bind("id", accountKey).bind("owner", CanonicalJson.key(owner.tenantId(), owner.workspaceId(), owner.subjectId()))
                            .bind("data", new JacksonExecutionRecordCodec().encode(account)).then()).block(DEADLINE);

            var preview = service.preview(auth, scope).block(DEADLINE);
            assertEquals(scope, preview.scope());
            assertEquals(0L, preview.workspaceVersion());
            assertEquals(0L, preview.retainedResources().get("article:articles"), () -> preview.blockers().toString());
            assertEquals(1L, preview.retainedResources().get("ai:accounts"), () -> preview.blockers().toString());
            assertTrue(preview.blockers().contains(new ClosureBlocker("ai", "retention", "BUDGET_HELD", true)));
            org.mockito.Mockito.verify(article, org.mockito.Mockito.never()).inspect(scope);
            assertTrue(withoutArticle.preview(auth, scope).block(DEADLINE).blockers()
                    .contains(new ClosureBlocker("article", "retention", "PARTICIPANT_UNAVAILABLE", false)));
            assertEquals(PlatformErrorCodeEnum.NOT_FOUND, assertThrows(PlatformException.class,
                    () -> service.preview(authenticationFor(TARGET), scope).block(DEADLINE)).getCode());
            scopeSql(scope, "UPDATE arte_platform_workspace SET state = 2 WHERE tenant_id = :tenant AND id = :workspace").then().block(DEADLINE);
            assertEquals(PlatformErrorCodeEnum.SPACE_CLOSING, assertThrows(PlatformException.class,
                    () -> service.preview(auth, scope).block(DEADLINE)).getCode());
        } finally {
            db.sql("DELETE FROM arte_ai_account WHERE id_key = :id").bind("id", accountKey).then()
                    .then(purgeWorkspaceTenant(scope.tenantId(), subject)).block(DEADLINE);
        }
    }

    @Test
    void workspaceClosureSubmissionCommitsInvitationsWorkItemsAndReceiptTogether() {
        var clock = Clock.systemUTC();
        var identity = new R2dbcRbacIdentityService(db, transactions, new RbacIdentityProvider(null, null, null,
                new PlatformIdentityProperties(true, 0L, List.of()), List::of, clock));
        var json = new PlatformJson();
        var service = workspaceClosureService(identity, json, clock,
                new R2dbcWorkspaceRetentionChecks(db, json, new MockEnvironment(), new StaticListableBeanFactory(), List.of()));
        var withoutArticle = workspaceClosureService(identity, json, clock, new R2dbcWorkspaceRetentionChecks(db, json,
                new MockEnvironment().withProperty("arte.article.writing.enabled", "true"), new StaticListableBeanFactory(), List.of()));
        var auth = authentication(actorCreatedAt, "user:list");
        String subject = transactions.required(() -> identity.requireCurrentActor(auth)).block(DEADLINE).actor().principal().subjectId();
        var scope = new Scope(RUN + "-close-tenant", RUN + "-close-space");
        String invitation = RUN + "-close-invitation";
        var command = new com.arte.core.pojo.workspace.WorkspaceCommands.CloseWorkspace(new CommandMeta(RUN + "-close", RUN), scope, 0, "retention");
        var invitationState = db.sql("SELECT state FROM arte_platform_membership_invitation WHERE id = :id")
                .bind("id", invitation).mapValue(Integer.class).one();
        try {
            seedRenameWorkspace(scope, subject, json).then(scopeSql(scope, """
                            INSERT INTO arte_platform_membership_invitation (id, tenant_id, workspace_id, target_subject_id, issued_by, role,
                                state, expires_at, version) VALUES (:id, :tenant, :workspace, :subject, :subject, 2, 0, '2030-01-01', 0)
                            """).bind("id", invitation).bind("subject", subject).then()).block(DEADLINE);
            assertEquals(PlatformErrorCodeEnum.POLICY_DENIED, assertThrows(PlatformException.class,
                    () -> withoutArticle.close(auth, command).block(DEADLINE)).getCode());
            assertThrows(IllegalStateException.class, () -> transactions.required(() -> service.close(auth, command)
                    .doOnNext(receipt -> assertEquals(ClosureWorkStateEnum.PENDING, receipt.value().state()))
                    .then(Mono.error(new IllegalStateException("rollback close")))).block(DEADLINE));
            assertEquals(0, invitationState.block(DEADLINE));
            for (String table : List.of("arte_platform_workspace_closure", "arte_platform_command", "arte_platform_audit"))
                assertEquals(0L, countOrganizationRows(table, "tenant_id", scope.tenantId()), table);

            var applied = service.close(auth, command).block(DEADLINE);
            assertEquals(CommandDeliveryEnum.APPLIED, applied.delivery());
            assertEquals(ClosureWorkStateEnum.PENDING, applied.value().state());
            assertEquals(2, invitationState.block(DEADLINE));
            assertEquals(1L, db.sql("SELECT version FROM arte_platform_membership_invitation WHERE id = :id")
                    .bind("id", invitation).mapValue(Long.class).one().block(DEADLINE));
            var space = scopeSql(scope, "SELECT state, version, auth_epoch FROM arte_platform_workspace WHERE tenant_id = :tenant AND id = :workspace")
                    .fetch().one().block(DEADLINE);
            assertEquals(WorkspaceStateEnum.CLOSING.getValue(), space.get("state"));
            assertEquals(1L, space.get("version"));
            assertEquals(5L, space.get("auth_epoch"));
            assertEquals(applied.value(), service.progress(auth, scope, applied.operationId()).block(DEADLINE));
            assertEquals(List.of("ai", "resources"), db.sql("""
                            SELECT domain FROM arte_platform_workspace_closure_work
                            WHERE operation_id = :id AND work_key = 'retention' AND version = 0 AND fencing = 0 ORDER BY domain
                            """).bind("id", applied.operationId()).mapValue(String.class).all().collectList().block(DEADLINE));
            var replay = service.close(auth, command).block(DEADLINE);
            assertEquals(CommandDeliveryEnum.REPLAYED, replay.delivery());
            assertEquals(applied.value(), replay.value());
            var lookup = service.receipt(auth, applied.operationId()).block(DEADLINE);
            assertEquals(CommandDeliveryEnum.REPLAYED, lookup.delivery());
            assertEquals(applied.value(), lookup.value());
            assertNull(service.receipt(auth, RUN + "-unknown-closure").block(DEADLINE));
            var different = new com.arte.core.pojo.workspace.WorkspaceCommands.CloseWorkspace(command.meta(), scope, 0, "changed");
            assertEquals(PlatformErrorCodeEnum.IDEMPOTENCY_CONFLICT, assertThrows(PlatformException.class,
                    () -> service.close(auth, different).block(DEADLINE)).getCode());
            assertEquals(1L, countOrganizationRows("arte_platform_audit", "operation_id", applied.operationId()));
            assertEquals(1L, db.sql("""
                            SELECT COUNT(*) FROM arte_platform_outbox WHERE event_type = 'workspace:close'
                            AND JSON_UNQUOTE(JSON_EXTRACT(event, '$.attributes.operationId')) = :id
                            """).bind("id", applied.operationId()).mapValue(Long.class).one().block(DEADLINE));
        } finally {
            scopeSql(scope, """
                            DELETE work FROM arte_platform_workspace_closure_work work JOIN arte_platform_workspace_closure op ON op.id = work.operation_id
                            WHERE op.tenant_id = :tenant AND op.workspace_id = :workspace
                            """).then().then(scopeSql(scope, """
                            DELETE FROM arte_platform_workspace_closure WHERE tenant_id = :tenant AND workspace_id = :workspace
                            """).then()).then(purgeWorkspaceTenant(scope.tenantId(), subject)).block(DEADLINE);
        }
    }

    @Test
    void workspaceClosureWorkerRetainsObjectsWaitsForBudgetAndFencesPreviousLease() {
        Instant now = Instant.parse("2026-11-19T12:30:00Z");
        var clock = Clock.fixed(now, java.time.ZoneOffset.UTC);
        var later = Clock.offset(clock, Duration.ofMinutes(1));
        var identity = new R2dbcRbacIdentityService(db, transactions, new RbacIdentityProvider(null, null, null,
                new PlatformIdentityProperties(true, 0L, List.of()), List::of, clock));
        var json = new PlatformJson();
        var article = org.mockito.Mockito.mock(com.arte.core.spi.workspace.WorkspaceClosureInspector.class);
        org.mockito.Mockito.when(article.domain()).thenReturn("article");
        var retention = new R2dbcWorkspaceRetentionChecks(db, json, new MockEnvironment().withProperty("arte.article.writing.enabled", "true"),
                new StaticListableBeanFactory(), List.of(article));
        var original = workspaceClosureService(identity, json, clock, retention);
        var replacement = workspaceClosureService(identity, json, later, retention);
        var auth = authentication(actorCreatedAt, "user:list");
        String subject = transactions.required(() -> identity.requireCurrentActor(auth)).block(DEADLINE).actor().principal().subjectId();
        var scope = new Scope(RUN + "-advance-tenant", RUN + "-advance-space");
        String id = RUN + "-advance-operation";
        String attachment = RUN + "-advance-local";
        String retained = RUN + "-advance-retained";
        String budget = RUN + "-advance-budget";
        String accountKey = CanonicalJson.key(budget);
        var owner = new ExecutionOwner(scope.tenantId(), scope.workspaceId(), subject);
        var currency = Currency.getInstance("CNY");
        var held = new Money(BigDecimal.ONE, currency);
        var account = new BudgetCommands.Account(budget, owner, held, held, new Money(BigDecimal.ZERO, currency),
                new DefinitionRef("rate", RUN + "-advance-rate", "1"), 0);
        var operation = new ClosureOperation(id, scope, subject, "retention", ClosureWorkStateEnum.PENDING, 0, now, now);
        var claim = new ClosureWorkItem(id, scope, "ai", "retention", Set.of(scope.workspaceId()), ClosureWorkStateEnum.RUNNING,
                1, "previous-worker", 5L, now.plusSeconds(30));
        var fence = db.sql("SELECT fencing FROM arte_platform_workspace_closure_work WHERE operation_id = :id AND domain = 'ai'")
                .bind("id", id).mapValue(Long.class).one();
        var attachmentStates = db.sql("SELECT id, state FROM arte_article_attachment WHERE id IN (:ids)")
                .bind("ids", List.of(attachment, retained)).map((row, metadata) -> Map.entry(row.get("id", String.class), row.get("state", String.class)))
                .all().collectMap(Map.Entry::getKey, Map.Entry::getValue);
        try {
            seedRenameWorkspace(scope, subject, json)
                    .then(scopeSql(scope, "UPDATE arte_platform_workspace SET state = 2, version = 1, auth_epoch = 5 WHERE tenant_id = :tenant AND id = :workspace").then())
                    .then(scopeSql(scope, """
                            INSERT INTO arte_platform_workspace_closure (id, tenant_id, workspace_id, state, version, updated_at, payload)
                            VALUES (:id, :tenant, :workspace, 0, 0, :updated, :payload)
                            """).bind("id", id).bind("updated", com.arte.app.service.platform.PlatformUtcTimes.encode(now))
                            .bind("payload", json.write(operation)).then())
                    .then(db.sql("""
                            INSERT INTO arte_platform_workspace_closure_work (operation_id, domain, work_key, version, fencing, lease_until, payload)
                            VALUES (:id, 'ai', 'retention', 1, 5, :until, :payload)
                            """).bind("id", id).bind("until", com.arte.app.service.platform.PlatformUtcTimes.encode(claim.leaseUntil()))
                            .bind("payload", json.write(new JdbcWorkspaceClosureStore.Work(claim, List.of()))).then())
                    .then(scopeSql(scope, """
                            INSERT INTO arte_article_attachment (id, tenant_id, workspace_id, owner_id, file_name, media_type, byte_size,
                                digest, state, storage_state, version, expires_at, created_at)
                            VALUES (:id, :tenant, :workspace, :owner, 'draft.png', 'image/png', 10, :digest, 'UPLOADING', 'LOCAL', 0, '2030-01-01', UTC_TIMESTAMP(6)),
                                   (:retained, :tenant, :workspace, :owner, 'ready.png', 'image/png', 10, :digest, 'READY', 'LOCAL', 1, '2030-01-01', UTC_TIMESTAMP(6))
                            """).bind("id", attachment).bind("retained", retained).bind("owner", subject).bind("digest", "c".repeat(64)).then())
                    .then(db.sql("INSERT INTO arte_ai_account (id_key, owner_key, workspace_snapshot) VALUES (:id, :owner, :data)")
                            .bind("id", accountKey).bind("owner", CanonicalJson.key(owner.tenantId(), owner.workspaceId(), owner.subjectId()))
                            .bind("data", new JacksonExecutionRecordCodec().encode(account)).then()).block(DEADLINE);

            original.advance(scope, id).block(DEADLINE);
            assertEquals(ClosureWorkStateEnum.WAITING_EVIDENCE, original.progress(auth, scope, id).block(DEADLINE).state());
            assertEquals(5L, fence.block(DEADLINE));
            assertEquals(Map.of(attachment, "RETIRED", retained, "READY"), attachmentStates.block(DEADLINE));
            replacement.advance(scope, id).block(DEADLINE);
            var waiting = replacement.progress(auth, scope, id).block(DEADLINE);
            assertEquals(ClosureWorkStateEnum.WAITING_EVIDENCE, waiting.state());
            assertTrue(waiting.blockers().contains(new ClosureBlocker("ai", "retention", "BUDGET_HELD", true)));
            assertEquals(6L, fence.block(DEADLINE));

            db.sql("DELETE FROM arte_ai_account WHERE id_key = :id").bind("id", accountKey).then().block(DEADLINE);
            replacement.advance(scope, id).then(replacement.advance(scope, id)).block(DEADLINE);
            var done = replacement.progress(auth, scope, id).block(DEADLINE);
            assertEquals(ClosureWorkStateEnum.DONE, done.state());
            assertTrue(done.blockers().isEmpty());
            assertEquals(3L, done.version());
            assertEquals(7L, fence.block(DEADLINE));
            assertEquals(Map.of(attachment, "RETIRED", retained, "READY"), attachmentStates.block(DEADLINE));
            var space = scopeSql(scope, "SELECT state, version, auth_epoch FROM arte_platform_workspace WHERE tenant_id = :tenant AND id = :workspace")
                    .fetch().one().block(DEADLINE);
            assertEquals(WorkspaceStateEnum.DELETED.getValue(), space.get("state"));
            assertEquals(2L, space.get("version"));
            assertEquals(6L, space.get("auth_epoch"));
            assertEquals("system:workspace-closure", db.sql("""
                            SELECT actor_subject_id FROM arte_platform_audit WHERE operation_id = :id AND action = 'workspace:deleted'
                            """).bind("id", id).mapValue(String.class).one().block(DEADLINE));
        } finally {
            db.sql("DELETE FROM arte_ai_account WHERE id_key = :id").bind("id", accountKey).then()
                    .then(db.sql("DELETE FROM arte_article_attachment WHERE id IN (:ids)").bind("ids", List.of(attachment, retained)).then())
                    .then(db.sql("DELETE FROM arte_platform_workspace_closure_work WHERE operation_id = :id").bind("id", id).then())
                    .then(db.sql("DELETE FROM arte_platform_workspace_closure WHERE id = :id").bind("id", id).then())
                    .then(purgeWorkspaceTenant(scope.tenantId(), subject)).block(DEADLINE);
        }
    }

    private static R2dbcWorkspaceClosureService workspaceClosureService(R2dbcRbacIdentityService identity, PlatformJson json, Clock clock,
                                                                        R2dbcWorkspaceRetentionChecks retention) {
        var receipts = new R2dbcCommandReceiptStore(db, transactions, json);
        var outbox = context.getBean(PublicOutboxStore.class);
        com.arte.core.spi.platform.PlatformIdGenerator ids = () -> UUID.randomUUID().toString();
        var writes = new R2dbcWorkspaceWriteService(db, transactions, identity, receipts, outbox, json, ids,
                clock, DefaultWorkspacePolicies.conservativePersonalDefaults(), List.of());
        return new R2dbcWorkspaceClosureService(db, transactions, identity, writes, json, clock, retention, receipts, outbox, ids);
    }

    private static long workspaceLifecycleEvents(Scope scope) {
        return db.sql("""
                        SELECT COUNT(*) FROM arte_platform_outbox
                        WHERE event_type IN ('workspace:archive', 'workspace:restore')
                          AND JSON_UNQUOTE(JSON_EXTRACT(event, '$.scope.tenantId')) = :tenant
                          AND JSON_UNQUOTE(JSON_EXTRACT(event, '$.scope.workspaceId')) = :workspace
                        """).bind("tenant", scope.tenantId()).bind("workspace", scope.workspaceId())
                .mapValue(Long.class).one().block(DEADLINE);
    }

    private static Mono<Void> purgeWorkspaceTenantRows(String tenant) {
        return Flux.fromIterable(List.of("arte_platform_membership_invitation", "arte_platform_workspace_member", "arte_platform_workspace_policy", "arte_platform_workspace",
                        "arte_platform_tenant_member", "arte_platform_tenant_policy", "arte_platform_audit", "arte_platform_command"))
                .concatMap(table -> db.sql("DELETE FROM " + table + " WHERE tenant_id = :tenant").bind("tenant", tenant).then())
                .then(db.sql("DELETE FROM arte_platform_tenant WHERE id = :tenant").bind("tenant", tenant).then());
    }

    private static Mono<Void> seedRenameWorkspace(Scope scope, String subject, PlatformJson json) {
        String rules = json.write(DefaultWorkspacePolicies.conservativePersonalDefaults().personalTenant(scope.tenantId()).rules());
        return seedWorkspaceTenant(scope.tenantId(), subject, json)
                .then(scopeSql(scope, """
                        INSERT INTO arte_platform_workspace (tenant_id, id, name, description, state, created_by, version, auth_epoch, created_at, updated_at)
                        VALUES (:tenant, :workspace, 'old name', '', 0, :subject, 0, 4, '2025-01-01', '2025-01-01')
                        """).bind("subject", subject).then())
                .then(scopeSql(scope, """
                        INSERT INTO arte_platform_workspace_member (id, tenant_id, workspace_id, subject_id, subject_digest,
                            workspace_created_at, role, state, generation, version)
                        SELECT :id, tenant_id, id, :subject, :digest, created_at, 0, 0, 0, 0
                        FROM arte_platform_workspace WHERE tenant_id = :tenant AND id = :workspace
                        """).bind("id", RUN + "-rename-wm").bind("subject", subject).bind("digest", ContentDigests.sha256(subject)).then())
                .then(scopeSql(scope, """
                        INSERT INTO arte_platform_workspace_policy (tenant_id, workspace_id, rules, policy_schema_version, role_preset_version, version)
                        VALUES (:tenant, :workspace, :rules, 1, 1, 0)
                        """).bind("rules", rules).then());
    }

    private static Mono<Void> seedWorkspaceTenant(String tenant, String subject, PlatformJson json) {
        String rules = json.write(DefaultWorkspacePolicies.conservativePersonalDefaults().personalTenant(tenant).rules());
        return db.sql("""
                        INSERT INTO arte_platform_tenant (id, name, type, state, created_by, version, auth_epoch, created_at, updated_at)
                        VALUES (:tenant, 'fixture tenant', 1, 0, :subject, 0, 1, '2025-01-01', '2025-01-01')
                        """).bind("tenant", tenant).bind("subject", subject).then()
                .then(db.sql("""
                        INSERT INTO arte_platform_tenant_member (id, tenant_id, subject_id, role, state, generation, version)
                        VALUES (:id, :tenant, :subject, 0, 0, 0, 0)
                        """).bind("id", tenant + "-tm").bind("tenant", tenant).bind("subject", subject).then())
                .then(db.sql("""
                        INSERT INTO arte_platform_tenant_policy (tenant_id, rules, members_may_create_workspace, policy_schema_version,
                            role_preset_version, version) VALUES (:tenant, :rules, 0, 1, 1, 0)
                        """).bind("tenant", tenant).bind("rules", rules).then());
    }

    private static void assertWorkspaceRenameWrites(Scope scope, String subject, String operation) {
        var changed = scopeSql(scope, """
                SELECT name, description, version, auth_epoch FROM arte_platform_workspace WHERE tenant_id = :tenant AND id = :workspace
                """).fetch().one().block(DEADLINE);
        assertNotNull(changed);
        assertEquals("new name", changed.get("name"));
        assertEquals("new description", changed.get("description"));
        assertEquals(1L, changed.get("version"));
        assertEquals(4L, changed.get("auth_epoch"));
        assertEquals(1L, countOrganizationRows("arte_platform_audit", "actor_subject_id", subject));
        assertEquals(1L, countOrganizationRows("arte_platform_command", "actor_id", subject));
        assertEquals(1L, db.sql("""
                SELECT COUNT(*) FROM arte_platform_outbox WHERE event_type = 'workspace:renamed'
                  AND JSON_UNQUOTE(JSON_EXTRACT(event, '$.attributes.operationId')) = :operation
                """).bind("operation", operation).mapValue(Long.class).one().block(DEADLINE));
    }

    @Test
    void summarySavePreservesNaturalKeyChecksAndRollsBackWithCaller() {
        var service = new SummaryServiceImpl();
        ReflectionTestUtils.setField(service, "databaseClient", db);
        ReflectionTestUtils.setField(service, "transactions", transactions);
        String type = RUN + "-sum";
        // The current schema limits the type to 16 characters.
        int targetId = 10;
        var summary = new SummaryDto();
        summary.setTargetId(targetId).setType(type);
        try {
            assertNull(service.getSummaryByTargetIdAndType(targetId, type).block(DEADLINE));
            assertThrows(IllegalArgumentException.class, () -> service.saveSummary(summary).block(DEADLINE));
            summary.setContent("first");
            assertTrue(service.saveSummary(summary).block(DEADLINE));
            var first = service.getSummaryByTargetIdAndType(targetId, type).block(DEADLINE);
            assertNotNull(first);
            assertEquals("first", first.getContent());

            summary.setId(first.getId() + 1).setContent("incorrect id");
            assertThrows(DuplicateKeyException.class, () -> service.saveSummary(summary).block(DEADLINE));
            assertEquals("first", service.getSummaryByTargetIdAndType(targetId, type).block(DEADLINE).getContent());

            summary.setId(first.getId()).setContent(null);
            assertTrue(service.saveSummary(summary).block(DEADLINE));
            assertTrue(service.saveSummary(summary).block(DEADLINE));
            assertEquals("", service.getSummaryByTargetIdAndType(targetId, type).block(DEADLINE).getContent());

            summary.setContent("rollback");
            assertThrows(IllegalStateException.class, () -> transactions.required(() -> service.saveSummary(summary)
                    .then(Mono.error(new IllegalStateException("rollback fixture")))).block(DEADLINE));
            var finalRow = service.getSummaryByTargetIdAndType(targetId, type).block(DEADLINE);
            assertNotNull(finalRow);
            assertEquals(first.getId(), finalRow.getId());
            assertEquals("", finalRow.getContent());
        } finally {
            db.sql("DELETE FROM arte_base_summary WHERE target_id = :targetId AND type = :type")
                    .bind("targetId", targetId).bind("type", type).then().block(DEADLINE);
        }
    }

    @Test
    void websiteLogoLookupFetchesCurrentUrlThroughR2dbcOnCacheMiss() {
        String redisUrl = System.getenv("ARTE_R3_TEST_REDIS_URL");
        assumeTrue(redisUrl != null, "Requires the isolated Redis instance");
        String host = URI.create(redisUrl).getHost();
        assertTrue("127.0.0.1".equals(host) || "localhost".equals(host));
        var config = new Config();
        config.useSingleServer().setAddress(redisUrl).setConnectionMinimumIdleSize(1).setConnectionPoolSize(4);
        var redis = Redisson.create(config);
        String name = RUN + "-website";
        String currentUrl = "https://example.invalid/" + name + ".png";
        var logo = redis.reactive().<byte[]>getBucket(
                WebsiteNewsParamHandler.WEBSITE_LOGO_PREFIX + Sm3Util.digest(currentUrl), ByteArrayCodec.INSTANCE);
        var service = new WebsiteInfoServiceImpl();
        ReflectionTestUtils.setField(service, "redis", redis.reactive());
        ReflectionTestUtils.setField(service, "databaseClient", db);
        try {
            db.sql("""
                            INSERT INTO arte_home_website_info (name, website_status, logo_url, request_type, resolve_type, proxy)
                            VALUES (:name, 1, :url, 'GET', 'escape', 0)
                            """)
                    .bind("name", name).bind("url", currentUrl).then().block(DEADLINE);
            Integer id = db.sql("SELECT id FROM arte_home_website_info WHERE name = :name")
                    .bind("name", name).mapValue(Integer.class).one().block(DEADLINE);
            byte[] bytes = {3, 2, 1};
            logo.set(bytes, Duration.ofMinutes(1)).block(DEADLINE);
            var request = new WebsiteInfoDto();
            request.setId(id).setLogoUrl(currentUrl + "-stale");
            assertArrayEquals(bytes, service.getLogoImg(request).block(DEADLINE));
            assertEquals(currentUrl, request.getLogoUrl());
        } finally {
            try {
                logo.delete().block(DEADLINE);
                db.sql("DELETE FROM arte_home_website_info WHERE name = :name")
                        .bind("name", name).then().block(DEADLINE);
            } finally {
                redis.shutdown();
            }
        }
    }

    @Test
    void redisDeliveryRunsAfterMySqlClaimCommitAndRetriesAFailedClear() {
        String redisUrl = System.getenv("ARTE_R3_TEST_REDIS_URL");
        assumeTrue(redisUrl != null, "Requires the isolated Redis instance");
        String host = URI.create(redisUrl).getHost();
        assertTrue("127.0.0.1".equals(host) || "localhost".equals(host));
        assertEquals(0L, db.sql("SELECT COUNT(*) FROM arte_platform_outbox WHERE available_at <= CURRENT_TIMESTAMP")
                .mapValue(Long.class).one().block(DEADLINE), "Requires a dedicated outbox ledger");
        var config = new Config();
        config.useSingleServer().setAddress(redisUrl).setConnectionMinimumIdleSize(1).setConnectionPoolSize(4);
        var redis = Redisson.create(config);
        var cacheConfig = new CacheConfig();
        cacheConfig.setKeyPrefix(RUN);
        var event = PublicEvent.cacheInvalidation(RUN + "-relay", CacheTypeEnum.USER.getCacheName(), 0,
                Instant.parse("2026-11-19T00:00:00Z"));
        var shouldFail = new AtomicBoolean(true);
        var caches = new RedissonCacheManager(redis, cacheConfig) {
            @Override
            public Mono<Long> clear(CacheTypeEnum type) {
                return transactions.isTransactionActive()
                        .doOnNext(active -> assertFalse(active))
                        .then(db.sql("SELECT state FROM arte_platform_outbox WHERE id = :id")
                                .bind("id", event.id()).mapValue(Integer.class).one())
                        .flatMap(state -> {
                            assertEquals(1, state);
                            if (shouldFail.getAndSet(false)) return Mono.error(new IllegalStateException("failure fixture"));
                            return super.clear(type);
                        });
            }
        };
        var cache = caches.getCache(CacheTypeEnum.USER.getCacheName(), String.class);
        var settings = new PlatformPersistenceProperties(true, 1, 8, 5, 15, 2,
                Duration.ofSeconds(5), Duration.ofSeconds(1), Duration.ZERO, Duration.ofMinutes(1), RUN + ":", true);
        try (var relay = new RedisOutboxPublisher(redis, new R2dbcPublicOutboxStore(db, transactions),
                new PlatformJson(), settings, caches)) {
            cache.put("profile", "stale").block(DEADLINE);
            transactions.required(() -> context.getBean(PublicOutboxStore.class).append(event)).block(DEADLINE);
            assertEquals(0, relay.drainOnce().block(DEADLINE));
            assertEquals("stale", cache.get("profile").block(DEADLINE));
            assertEquals(1, relay.drainOnce().block(DEADLINE));
            assertNull(cache.get("profile").block(DEADLINE));
            assertEquals(2, db.sql("SELECT attempts FROM arte_platform_outbox WHERE id = :id")
                    .bind("id", event.id()).mapValue(Integer.class).one().block(DEADLINE));
            assertEquals(0, relay.drainOnce().block(DEADLINE));
        } finally {
            try {
                cache.clear().block(DEADLINE);
            } finally {
                redis.shutdown();
            }
        }
    }

    @Test
    void measuresBatchRefillAmplificationAgainstActualMySqlRows() {
        String redisUrl = System.getenv("ARTE_R3_TEST_REDIS_URL");
        assumeTrue(redisUrl != null, "Requires the isolated R3 Redis instance");
        String host = URI.create(redisUrl).getHost();
        assertTrue("127.0.0.1".equals(host) || "localhost".equals(host));
        var redisConfig = new Config();
        redisConfig.useSingleServer().setAddress(redisUrl).setConnectionMinimumIdleSize(1).setConnectionPoolSize(4);
        var client = Redisson.create(redisConfig);
        var config = new CacheConfig();
        config.setKeyPrefix(RUN);
        var cache = new RedissonReactiveCache<>(client, "mysql-refill", String.class, Long.class, config);
        var suffixes = IntStream.range(0, 128).mapToObj(index -> "%03d".formatted(index)).toList();
        var names = suffixes.stream().map(suffix -> RUN + "-" + suffix).toList();
        var calls = new AtomicInteger();
        var misses = new AtomicInteger();
        java.util.function.Function<java.util.Collection<String>, Mono<Map<String, Long>>> loader = keys -> {
            calls.incrementAndGet();
            misses.addAndGet(keys.size());
            return db.sql("SELECT id, user_name FROM arte_rbac_user WHERE user_name IN (:names)")
                    .bind("names", keys).map((row, metadata) ->
                            Map.entry(row.get("user_name", String.class), row.get("id", Long.class)))
                    .all().collectMap(Map.Entry::getKey, Map.Entry::getValue);
        };
        try {
            Flux.fromIterable(suffixes).concatMap(suffix -> insert(RUN + "-" + suffix, suffix)).then().block(DEADLINE);
            var initial = cache.multiGet(names, loader).block(DEADLINE);
            assertEquals(names.size(), initial.size());
            assertEquals(initial, cache.multiGet(names, loader).block(DEADLINE));
            assertEquals(1, calls.get());

            long start = System.nanoTime();
            assertEquals(names.size(), cache.clear().block(DEADLINE));
            assertEquals(initial, cache.multiGet(names, loader).block(DEADLINE));
            long elapsedMillis = Duration.ofNanos(System.nanoTime() - start).toMillis();
            assertEquals(2, calls.get());
            assertEquals(2 * names.size(), misses.get());
            assertEquals(initial, cache.multiGet(names, loader).block(DEADLINE));
            assertEquals(2, calls.get());
            System.out.printf("R3 MySQL + Redis clear/refill: coldKeys=%d, extraDbQueries=%d, elapsedMs=%d%n",
                    names.size(), calls.get() - 1, elapsedMillis);
        } finally {
            try {
                db.sql("DELETE FROM arte_rbac_user WHERE user_name IN (:names)")
                        .bind("names", names).then().block(DEADLINE);
                cache.clear().block(DEADLINE);
            } finally {
                client.shutdown();
            }
        }
    }

    private static Mono<List<PublicEvent>> storedEvents() {
        var json = new PlatformJson();
        return Flux.fromIterable(List.copyOf(EVENT_IDS))
                .concatMap(id -> db.sql("SELECT event FROM arte_platform_outbox WHERE id = :id")
                        .bind("id", id).mapValue(String.class).one().map(value -> json.read(value, PublicEvent.class)))
                .collectList();
    }

    private static Mono<Void> purgeEvents() {
        var ids = List.copyOf(EVENT_IDS);
        if (ids.isEmpty()) return Mono.empty();
        return db.sql("DELETE FROM arte_platform_outbox WHERE id IN (:ids)").bind("ids", ids).then()
                .doOnSuccess(ignored -> EVENT_IDS.removeAll(ids));
    }

    @Test
    void requiredJoinsThePhysicalConnectionAcrossThreadsAndSharesResourcesUntilCompletion() {
        var peer = new R2dbcPublicTransactionRunner(manager, 10);
        Object key = new Object();
        Object first = new Object();
        var called = new AtomicBoolean();
        Mono<Boolean> invocation = transactions.required(() -> {
            called.set(true);
            return connectionId().flatMap(id -> transactions.resource(key, () -> first)
                    .publishOn(Schedulers.parallel())
                    .flatMap(state -> peer.required(() -> connectionId().flatMap(nestedId -> {
                        assertEquals(id, nestedId);
                        return peer.resource(key, Object::new).map(nestedState -> state == nestedState);
                    }))));
        });
        assertFalse(called.get());
        assertFalse(transactions.isTransactionActive().block(DEADLINE));
        assertTrue(invocation.block(DEADLINE));
        assertNotSame(first, transactions.required(() -> transactions.resource(key, Object::new)).block(DEADLINE));
        assertThrows(IllegalStateException.class, () -> transactions.requireActive().block(DEADLINE));
    }

    @Test
    void readOnlyIsRepeatableAndRejectsNestedWorkWithoutTakingAnotherConnection() {
        transactions.readOnly(() -> {
            ConnectionPool pool = (ConnectionPool) factory;
            var metrics = pool.getMetrics().orElseThrow();
            int allocated = metrics.allocatedSize();
            return transactions.isReadOnly().doOnNext(value -> assertTrue(value))
                    .then(connectionId())
                    .flatMap(id -> transactions.readOnly(() -> Mono.error(new AssertionError("nested work ran")))
                            .onErrorResume(IllegalStateException.class, error -> {
                                assertEquals(allocated, metrics.allocatedSize());
                                return Mono.empty();
                            })
                            .then(transactions.required(() -> Mono.error(new AssertionError("write work ran")))
                                    .onErrorResume(IllegalStateException.class, error -> Mono.empty()))
                            .then(connectionId()).doOnNext(current -> assertEquals(id, current)))
                    .then(status())
                    .flatMap(before -> separately(UPDATE_TARGET).then(status())
                            .doOnNext(after -> assertEquals(before, after)));
        }).block(DEADLINE);
        assertEquals("3", status().block(DEADLINE));
        assertThrows(RuntimeException.class, () -> transactions.readOnly(() -> db.sql(UPDATE_TARGET).then())
                .block(DEADLINE), "MySQL itself should reject the write");
    }

    @Test
    void resourcesFollowSuspendAndResume() {
        var definition = new DefaultTransactionDefinition(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        var independent = TransactionalOperator.create(manager, definition);
        Object key = new Object();
        transactions.required(() -> transactions.resource(key, Object::new)
                .flatMap(original -> independent.transactional(transactions.resource(key, Object::new))
                        .doOnNext(inner -> assertNotSame(original, inner))
                        .then(transactions.resource(key, Object::new))
                        .doOnNext(resumed -> assertSame(original, resumed))))
                .block(DEADLINE);
    }

    @Test
    void refusesForeignTransactionsEvenAfterSpringSynchronizesANonTransactionalConnection() {
        var options = ConnectionFactoryOptions.parse(System.getenv("ARTE_R2_TEST_R2DBC_URL")).mutate()
                .option(ConnectionFactoryOptions.USER, System.getenv("ARTE_R2_TEST_MYSQL_USER"))
                .option(ConnectionFactoryOptions.PASSWORD, System.getenv("ARTE_R2_TEST_MYSQL_PASSWORD"))
                .build();
        var foreign = TransactionalOperator.create(new R2dbcTransactionManager(ConnectionFactories.get(options)));
        foreign.transactional(connectionId().then(transactions.isTransactionActive())
                .doOnNext(active -> assertFalse(active))
                .then(transactions.required(() -> Mono.error(new AssertionError("joined a foreign transaction")))
                        .onErrorResume(IllegalStateException.class, error -> Mono.empty()))
                .then(transactions.readOnly(() -> Mono.error(new AssertionError("opened a nested read")))
                        .onErrorResume(IllegalStateException.class, error -> Mono.empty()))).block(DEADLINE);
    }

    @Test
    void authorizedWriteRollsBackWithAnOuterErrorOrExplicitRollbackOnly() {
        var operator = authentication(actorCreatedAt, "user:delete");
        assertThrows(IllegalArgumentException.class, () -> transactions.required(() ->
                accounts.deactivate(operator, TARGET).then(Mono.error(new IllegalArgumentException("abort"))))
                .block(DEADLINE));
        assertThrows(IllegalStateException.class, () -> transactions.required(() ->
                accounts.deactivate(operator, TARGET).then(transactions.markRollbackOnly()).thenReturn(true))
                .block(DEADLINE));
        assertThrows(IllegalStateException.class, () -> transactions.required(() ->
                transactions.required(() -> accounts.deactivate(operator, TARGET)
                                .then(Mono.<Boolean>error(new IllegalArgumentException("inner failure"))))
                        .onErrorReturn(IllegalArgumentException.class, true)).block(DEADLINE));
        assertEquals("1", status().block(DEADLINE));
        assertEquals(RUN, auditActor().block(DEADLINE));
    }

    @Test
    void validatesAuthorityAndLifecycleAndCommitsStatusAndAuditBeforeEmittingSuccess() {
        clearGrants().block(DEADLINE);
        assertThrows(AccessDeniedException.class,
                () -> accounts.deactivate(authentication(actorCreatedAt, "admin"), TARGET).block(DEADLINE));
        grant(ACTOR, "user_to_operation", "user:delete").block(DEADLINE);
        assertThrows(AccessDeniedException.class,
                () -> accounts.deactivate(authentication(actorCreatedAt.minusSeconds(1), "admin"), TARGET).block(DEADLINE));
        assertEquals("1", status().block(DEADLINE));
        assertTrue(accounts.deactivate(authentication(actorCreatedAt, "user:delete"), TARGET)
                .flatMap(updated -> status().doOnNext(status -> assertEquals("3", status))
                        .then(auditActor()).doOnNext(name -> assertEquals(ACTOR, name)).thenReturn(updated))
                .block(DEADLINE));
        assertFalse(accounts.deactivate(authentication(actorCreatedAt, "admin"), RUN + "-missing").block(DEADLINE));
    }

    @Test
    void readsCurrentRoleGrantsAndRejectsStaleSessionAuthorityWhenTheRoleIsDisabled() {
        clearGrants().then(db.sql("""
                        INSERT INTO arte_rbac_role (role_code, role_name, status, create_by, update_by)
                        VALUES (:role, :role, '1', :audit, :audit)
                        """).bind("role", ROLE).bind("audit", RUN).then())
                .then(grant(ACTOR, "user_to_role", ROLE))
                .then(grant(ROLE, "role_to_operation", "admin"))
                .block(DEADLINE);
        assertTrue(accounts.deactivate(authentication(actorCreatedAt, "user:list"), TARGET).block(DEADLINE));
        db.sql("UPDATE arte_rbac_role SET status = '3' WHERE role_code = :role").bind("role", ROLE).then().block(DEADLINE);
        assertThrows(AccessDeniedException.class, () ->
                accounts.deactivate(authentication(actorCreatedAt, "admin"), TARGET).block(DEADLINE));
    }

    @Test
    void cancelRollsBackAndReleasesTheRowLockBeforeTheNextWrite() {
        var held = Sinks.<Boolean>one();
        var publisher = transactions.required(() ->
                accounts.deactivate(authentication(actorCreatedAt, "admin"), TARGET)
                        .doOnNext(held::tryEmitValue).then(Mono.never()));
        var waiting = publisher.subscribe();
        try {
            assertTrue(held.asMono().block(DEADLINE));
            assertEquals("1", status().block(DEADLINE));
            assertThrows(RuntimeException.class,
                    () -> transactions.required(() -> db.sql("""
                            SELECT status FROM arte_rbac_user WHERE user_name = :name FOR UPDATE NOWAIT
                            """).bind("name", TARGET).mapValue(String.class).one()).block(DEADLINE));
        } finally {
            waiting.dispose();
        }
        assertEquals("1", transactions.required(() -> db.sql("""
                        SELECT status FROM arte_rbac_user WHERE user_name = :name FOR UPDATE
                        """).bind("name", TARGET).mapValue(String.class).one()).block(DEADLINE));
        assertEquals(RUN, auditActor().block(DEADLINE));
        assertTrue(accounts.deactivate(authentication(actorCreatedAt, "admin"), TARGET).block(DEADLINE));
    }

    @Test
    void killedConnectionPreventsACommitResultFromEscapingTheAuthorizedChain() {
        var emitted = new AtomicBoolean();
        var killing = new AtomicBoolean();
        var result = transactions.required(() -> accounts.deactivate(authentication(actorCreatedAt, "admin"), TARGET)
                        .flatMap(updated -> connectionId()
                                .flatMap(id -> separately("KILL CONNECTION " + id))
                                .doOnSuccess(ignored -> killing.set(true)).thenReturn(updated)))
                .doOnNext(ignored -> emitted.set(true));
        assertThrows(RuntimeException.class, () -> result.block(DEADLINE));
        assertTrue(killing.get(), "the authorized write reached the commit boundary");
        assertFalse(emitted.get());
        assertEquals("1", status().block(DEADLINE));
        assertEquals(RUN, auditActor().block(DEADLINE));
    }

    private static final String UPDATE_TARGET = "UPDATE arte_rbac_user SET status = '3' WHERE user_name = '" + TARGET + "'";

    private static Mono<Void> insert(String name, String suffix) {
        return db.sql("""
                INSERT INTO arte_rbac_user
                  (user_name, status, mobile, email, password, create_by, update_by)
                VALUES (:name, '1', :mobile, :email, 'unused', :audit, :audit)
                """).bind("name", name).bind("mobile", RUN.substring(3) + suffix)
                .bind("email", name + "@test.invalid").bind("audit", RUN).then();
    }

    private static Mono<Void> clearGrants() {
        return db.sql("DELETE FROM arte_rbac_relation WHERE source IN (:actor, :role)")
                .bind("actor", ACTOR).bind("role", ROLE).then()
                .then(db.sql("DELETE FROM arte_rbac_role WHERE role_code = :role").bind("role", ROLE).then());
    }

    private static Mono<Void> grant(String source, String type, String target) {
        return db.sql("""
                INSERT INTO arte_rbac_relation (source, binding_type, target, create_time)
                VALUES (:source, :type, :target, CURRENT_TIMESTAMP)
                """).bind("source", source).bind("type", type).bind("target", target).then();
    }

    private static Authentication authentication(LocalDateTime createdAt, String authority) {
        var online = new UserOnlineInfo().setId(actorId).setUserName(ACTOR).setAccountCreatedAt(createdAt);
        return UsernamePasswordAuthenticationToken.authenticated(
                new JwtUserDto(online), null, List.of(new SimpleGrantedAuthority(authority)));
    }

    private static Authentication authenticationFor(String name) {
        return db.sql("SELECT id, create_time FROM arte_rbac_user WHERE user_name = :name").bind("name", name)
                .map((row, metadata) -> UsernamePasswordAuthenticationToken.authenticated(
                        new JwtUserDto(new UserOnlineInfo().setId(row.get("id", Long.class)).setUserName(name)
                                .setAccountCreatedAt(row.get("create_time", LocalDateTime.class))), null, List.of()))
                .one().block(DEADLINE);
    }

    private static Mono<String> status() {
        return db.sql("SELECT status FROM arte_rbac_user WHERE user_name = :name").bind("name", TARGET)
                .mapValue(String.class).one();
    }

    private static Mono<String> auditActor() {
        return db.sql("SELECT update_by FROM arte_rbac_user WHERE user_name = :name").bind("name", TARGET)
                .mapValue(String.class).one();
    }

    private static Mono<Long> connectionId() {
        return db.sql("SELECT CONNECTION_ID()").mapValue(Long.class).one();
    }

    private static Mono<Void> separately(String sql) {
        return Mono.usingWhen(Mono.from(factory.create()),
                connection -> Mono.from(connection.createStatement(sql).execute())
                        .flatMap(result -> Mono.from(result.getRowsUpdated())).then(), connection -> Mono.from(connection.close()));
    }
}
