package com.arte.app.platform.workspace;

import com.arte.app.platform.persistence.PlatformJson;
import com.arte.app.service.platform.PlatformUtcTimes;
import com.arte.core.enums.workspace.MembershipStateEnum;
import com.arte.core.enums.workspace.TenantRoleEnum;
import com.arte.core.enums.workspace.TenantStateEnum;
import com.arte.core.enums.workspace.TenantTypeEnum;
import com.arte.core.pojo.workspace.Tenant;
import com.arte.core.pojo.workspace.TenantPolicy;
import org.springframework.r2dbc.core.DatabaseClient;
import reactor.core.publisher.Mono;

import java.time.Instant;

/**
 * 写入租户初始化记录，并按已锁定的租户版本更新核心字段。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/12/02 11:15 ✾
 */
final class R2dbcTenantCoreWriteStore {
    private final DatabaseClient database;
    private final PlatformJson json;

    R2dbcTenantCoreWriteStore(DatabaseClient database, PlatformJson json) {
        this.database = database;
        this.json = json;
    }

    /** 插入当前主体的个人租户。 */
    Mono<Long> insertPersonal(String tenant, String subject, Instant createdAt) {
        return database.sql("""
                        INSERT INTO arte_platform_tenant (id, name, type, personal_subject_id, state, created_by, version, auth_epoch, created_at, updated_at)
                        VALUES (:tenant, '个人', :type, :subject, :state, :subject, 0, 0, :now, :now)
                        """).bind("tenant", tenant).bind("type", TenantTypeEnum.PERSONAL.getValue()).bind("subject", subject)
                .bind("state", TenantStateEnum.ACTIVE.getValue()).bind("now", PlatformUtcTimes.encode(createdAt))
                .fetch().rowsUpdated();
    }

    /** 插入组织租户及初始生命周期状态。 */
    Mono<Long> insertOrganization(String tenant, String subject, String name, Instant createdAt) {
        return database.sql("""
                        INSERT INTO arte_platform_tenant
                            (id, name, type, personal_subject_id, state, created_by, version, auth_epoch, created_at, updated_at)
                        VALUES (:tenant, :name, :type, NULL, :state, :subject, 0, 0, :now, :now)
                        """).bind("tenant", tenant).bind("name", name).bind("subject", subject)
                .bind("type", TenantTypeEnum.ORGANIZATION.getValue()).bind("state", TenantStateEnum.ACTIVE.getValue())
                .bind("now", PlatformUtcTimes.encode(createdAt)).fetch().rowsUpdated();
    }

    /** 插入新建租户的初始负责人。 */
    Mono<Long> insertOwner(String tenant, String subject, String memberId) {
        return database.sql("""
                        INSERT INTO arte_platform_tenant_member (id, tenant_id, subject_id, role, state, generation, version)
                        VALUES (:id, :tenant, :subject, :role, :state, 0, 0)
                        """).bind("id", memberId).bind("tenant", tenant).bind("subject", subject)
                .bind("role", TenantRoleEnum.OWNER.getValue()).bind("state", MembershipStateEnum.ACTIVE.getValue())
                .fetch().rowsUpdated();
    }

    /** 插入个人租户策略和创建时的模板版本。 */
    Mono<Long> insertPersonalPolicy(String tenant, TenantPolicy policy, long templateVersion) {
        return database.sql("""
                        INSERT INTO arte_platform_tenant_policy (tenant_id, rules, members_may_create_workspace, policy_schema_version,
                            role_preset_version, version, personal_template_version)
                        VALUES (:tenant, :rules, :creation, :schema, :preset, 0, :template)
                        """).bind("tenant", tenant).bind("rules", json.write(policy.rules()))
                .bind("creation", policy.membersMayCreateWorkspace()).bind("schema", policy.policySchemaVersion())
                .bind("preset", policy.rolePresetVersion()).bind("template", templateVersion).fetch().rowsUpdated();
    }

    /** 插入组织创建时的初始租户策略。 */
    Mono<Long> insertOrganizationPolicy(String tenant, TenantPolicy policy) {
        return database.sql("""
                        INSERT INTO arte_platform_tenant_policy
                            (tenant_id, rules, members_may_create_workspace, policy_schema_version, role_preset_version, version)
                        VALUES (:tenant, :rules, :creation, :schema, :preset, 0)
                        """).bind("tenant", tenant).bind("rules", json.write(policy.rules()))
                .bind("creation", policy.membersMayCreateWorkspace()).bind("schema", policy.policySchemaVersion())
                .bind("preset", policy.rolePresetVersion()).fetch().rowsUpdated();
    }

    /** 按当前版本修改租户名称。 */
    Mono<Long> updateName(Tenant tenant, String name, long version, Instant updatedAt) {
        return database.sql("""
                        UPDATE arte_platform_tenant SET name = :name, version = :version, updated_at = :time
                        WHERE id = :id AND version = :expected
                        """).bind("id", tenant.id()).bind("name", name).bind("version", version)
                .bind("time", PlatformUtcTimes.encode(updatedAt)).bind("expected", tenant.version()).fetch().rowsUpdated();
    }

    /** 建立空间时按已锁定版本推进父租户版本与授权代次。 */
    Mono<Long> advanceForWorkspaceCreation(Tenant tenant, long version, long epoch, Instant updatedAt) {
        return database.sql("""
                        UPDATE arte_platform_tenant SET version = :version, auth_epoch = :epoch, updated_at = :time
                        WHERE id = :tenant AND version = :expected
                        """).bind("tenant", tenant.id()).bind("version", version).bind("epoch", epoch)
                .bind("time", PlatformUtcTimes.encode(updatedAt)).bind("expected", tenant.version()).fetch().rowsUpdated();
    }
}
