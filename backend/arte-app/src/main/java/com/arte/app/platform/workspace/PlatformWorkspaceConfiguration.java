package com.arte.app.platform.workspace;

import com.arte.app.platform.identity.RbacIdentityProvider;
import com.arte.app.platform.identity.RbacToolPermissionReader;
import com.arte.app.platform.persistence.PlatformJson;
import com.arte.app.platform.persistence.PlatformPersistenceExecutor;
import com.arte.app.platform.persistence.WorkspaceCursorStore;
import com.arte.core.application.access.DefaultActionRegistry;
import com.arte.core.application.access.DefaultAuthorizationService;
import com.arte.core.application.access.DefaultResourceAccessService;
import com.arte.core.application.access.DefaultWorkspaceWriteGuard;
import com.arte.core.application.platform.CurrentPrincipalResolver;
import com.arte.core.application.platform.DefaultCommandExecutor;
import com.arte.core.application.workspace.DefaultWorkspacePolicies;
import com.arte.core.application.workspace.WorkspaceAccessSupport;
import com.arte.core.application.workspace.WorkspaceGovernanceLocks;
import com.arte.core.application.workspace.WorkspaceMutationEffects;
import com.arte.core.pojo.workspace.OrganizationTenantPolicyTemplate;
import com.arte.core.spi.access.DomainAccessConditionProvider;
import com.arte.core.spi.access.ResourceDescriptorProvider;
import com.arte.core.spi.access.ResourceGrantStore;
import com.arte.core.spi.access.WorkspaceWriteGuard;
import com.arte.core.spi.platform.*;
import com.arte.core.spi.workspace.*;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;

import javax.sql.DataSource;
import java.time.Clock;
import java.util.List;

/**
 * 公共应用服务装配
 * <p>
 * 身份和数据库为显式前置条件，不注册 HTTP、不执行 DDL 或启动回填。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/10/10 18:22 ✾
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(prefix = "arte.platform.workspace", name = "enabled", havingValue = "true")
@EnableConfigurationProperties({PlatformWorkspaceProperties.class, TenantGovernanceProperties.class})
public class PlatformWorkspaceConfiguration {
    static final String UPDATE_TENANT_PERMISSION = "EnvironmentTenants:update";

    public PlatformWorkspaceConfiguration(Environment environment) {
        if (!environment.getProperty("arte.platform.identity.enabled", Boolean.class, false)
                || !environment.getProperty("arte.platform.persistence.enabled", Boolean.class, false)) {
            throw new IllegalStateException("Workspace services require arte.platform.identity.enabled=true and arte.platform.persistence.enabled=true");
        }
    }

    /**
     * 提供空间服务使用的 UTC 系统时钟，用于业务时间、回执及变更事件的时间记录。
     * 该时钟通过限定名称注入，不作为其他 Clock 依赖的默认候选；目录浏览的耗时预算另用单调时钟计量。
     *
     * @return 空间服务专用的 UTC 系统时钟
     */
    @Bean(defaultCandidate = false)
    Clock platformWorkspaceClock() {
        return Clock.systemUTC();
    }

    /**
     * 装配租户和空间的初始政策工厂。
     * 新建个人租户时读取当前数据库模板，新建空间时继承所属租户政策；模板不在启动时缓存。
     *
     * @param templates 版本化个人租户政策模板存储
     * @return 初始政策工厂
     */
    @Bean
    DefaultWorkspacePolicies platformWorkspacePolicies(PersonalTenantPolicyTemplateStore templates) {
        return new DefaultWorkspacePolicies(templates);
    }

    public static OrganizationTenantPolicyTemplate organizationTemplate(TenantGovernanceProperties configuration, PlatformJson json) {
        String value = configuration.organizationPolicyTemplate();
        if (!configuration.organizationCreationEnabled() || value == null || value.isBlank()) {
            return null;
        }
        try {
            return json.read(value, OrganizationTenantPolicyTemplate.class);
        } catch (RuntimeException invalid) {
            org.slf4j.LoggerFactory.getLogger(PlatformWorkspaceConfiguration.class)
                    .warn("Organization creation is disabled because the configured policy template is invalid");
            return null;
        }
    }

    @Bean
    WorkspaceAccessSupport platformWorkspaceAccessSupport(IdentityProvider identity,
            @Qualifier("platformTransactionRunner") JdbcTransactionRunner transactions,
            TenantStore tenants, WorkspaceStore workspaces, TenantMembershipStore tenantMembers,
            WorkspaceMembershipStore workspaceMembers, PolicyStore policies, PreferenceStore preferences,
            @Qualifier("platformWorkspaceClock") Clock clock, WorkspaceAccessFactsStore facts) {
        return new WorkspaceAccessSupport(new CurrentPrincipalResolver(identity), tenants, workspaces, tenantMembers,
                workspaceMembers, policies, preferences, clock, transactions, facts);
    }

    @Bean
    WorkspaceGovernanceLocks platformWorkspaceGovernanceLocks(
            @Qualifier("platformTransactionRunner") JdbcTransactionRunner transactions,
            TenantStore tenants, WorkspaceStore workspaces, TenantMembershipStore tenantMembers,
            WorkspaceMembershipStore workspaceMembers, PreferenceStore preferences) {
        return new WorkspaceGovernanceLocks(transactions, tenants, workspaces, tenantMembers, workspaceMembers, preferences);
    }

    @Bean
    DefaultAuthorizationService platformAuthorizationService(WorkspaceAccessSupport access,
            ResourceGrantStore grants, List<ResourceDescriptorProvider> descriptors, List<DomainAccessConditionProvider> conditions,
            RbacIdentityProvider identities, @Qualifier("appDataSource") DataSource dataSource,
            @Qualifier("platformWorkspaceClock") Clock clock) {
        RbacToolPermissionReader permissions = new RbacToolPermissionReader(dataSource);
        TenantUpdatePolicy update = (actor, tenantId, current) -> {
            String subject = actor.principal().subjectId();
            return (current ? identities.currentSubjectName(subject) : identities.subjectName(subject))
                    .map(name -> (current ? permissions.current(name) : permissions.snapshot(name)).contains(UPDATE_TENANT_PERMISSION))
                    .orElse(false);
        };
        return new DefaultAuthorizationService(access, DefaultActionRegistry.standard(), clock, grants, descriptors, conditions, update);
    }

    @Bean
    DefaultResourceAccessService platformResourceAccessService(ResourceGrantStore grants,
            List<ResourceDescriptorProvider> descriptors, List<DomainAccessConditionProvider> conditions,
            WorkspaceAccessSupport access, DefaultAuthorizationService authorization, WorkspaceGovernanceLocks locks,
            @Qualifier("platformTransactionRunner") JdbcTransactionRunner transactions, TenantStore tenants, WorkspaceStore workspaces,
            IdentityProvider identity, CommandReceiptStore receipts, JdbcOutboxStore outbox, AuditSink audit, PlatformIdGenerator ids,
            @Qualifier("platformWorkspaceClock") Clock clock) {
        var commands = new DefaultCommandExecutor(transactions, new CurrentPrincipalResolver(identity), receipts, ids, clock);
        var effects = new WorkspaceMutationEffects(outbox, audit, ids, clock);
        return new DefaultResourceAccessService(grants, descriptors, conditions, access, authorization, locks, commands, effects,
                transactions, tenants, workspaces, identity, ids, clock);
    }

    @Bean
    WorkspaceWriteGuard workspaceWriteGuard(IdentityProvider identity, WorkspaceGovernanceLocks locks,
            DefaultAuthorizationService authorization, @Qualifier("platformTransactionRunner") JdbcTransactionRunner transactions) {
        return new DefaultWorkspaceWriteGuard(transactions, new CurrentPrincipalResolver(identity), locks, authorization, true);
    }

    /**
     * 装配空间目录浏览适配器，将核心扫描边界转换为绑定主体及查询条件的不透明游标。
     * 每次继续浏览均重新调用核心授权检查，游标仅保存导航状态。
     *
     * @param workspaces 负责预算扫描和当前访问资格验证的空间服务
     * @param cursors    保存有有效期、可跨实例读取的公开游标状态的存储
     * @return 面向客户端的空间目录浏览适配器
     */
    @Bean
    WorkspaceDirectoryBrowser workspaceDirectoryBrowser(R2dbcWorkspaceDirectoryService workspaces, WorkspaceCursorStore cursors) {
        return new WorkspaceDirectoryBrowser(workspaces, cursors);
    }

    @Bean
    TenantDirectoryBrowser tenantDirectoryBrowser(R2dbcTenantGovernanceService tenants, WorkspaceCursorStore cursors,
                                                  PlatformWorkspaceProperties properties) {
        return new TenantDirectoryBrowser(tenants, cursors, properties.directory().budget());
    }

    @Bean
    ReactiveTenantQueries reactiveTenantQueries(TenantDirectoryBrowser browser,
                                                R2dbcTenantGovernanceService governance) {
        return new ReactiveTenantQueries(browser, governance);
    }

    /**
     * 装配可信会话到空间公共服务的响应式适配器，供 HTTP 和其他响应式调用方使用。
     * 调用时复制最小会话身份，空间回执通过各命令所属服务重查当前权限。
     *
     * @param personal 个人租户及默认空间的响应式初始化服务
     * @param tenants 组织租户治理及回执查询
     * @param directory 空间目录与显式计数的响应式查询
     * @param policies 租户及空间政策服务
     * @param browser 公开游标与核心目录浏览之间的适配器
     * @param writes 工作区创建和改名的响应式事务
     * @param lifecycle 工作区生命周期的响应式回执查询
     * @param acceptance 接受邀请的响应式回执查询
     * @param membership 成员治理的响应式回执查询
     * @return 空间公共服务的响应式调用入口
     */
    @Bean
    ReactiveWorkspaceOperations reactiveWorkspaceOperations(R2dbcPersonalWorkspaceService personal,
                                                            R2dbcTenantGovernanceService tenants,
                                                            R2dbcWorkspaceDirectoryService directory,
                                                            R2dbcWorkspacePolicyService policies,
                                                            WorkspaceDirectoryBrowser browser,
                                                            R2dbcWorkspaceWriteService writes, R2dbcWorkspaceClosureService lifecycle,
                                                            R2dbcMembershipAcceptanceService acceptance, R2dbcMembershipManagementService membership) {
        return new ReactiveWorkspaceOperations(personal, tenants, directory, policies, browser,
                writes, lifecycle, acceptance, membership);
    }

    /**
     * 复用当前会话核验与有界数据库调度，供公共资源及模型 HTTP 使用。
     */
    @Bean
    com.arte.app.platform.identity.PlatformAuthenticatedExecutor platformAuthenticatedExecutor(
            RbacIdentityProvider identities, PlatformPersistenceExecutor executor) {
        return new com.arte.app.platform.identity.PlatformAuthenticatedExecutor(identities, executor);
    }

}
