package com.arte.app.platform.ai;

import com.arte.ai.pojo.control.ConnectionDefinition;
import com.arte.ai.pojo.model.ModelDrafts.Credential;
import com.arte.ai.pojo.model.ModelDrafts.CredentialKind;
import com.arte.ai.pojo.model.ModelResource;
import com.arte.core.application.workspace.WorkspaceAccessSupport.WorkspaceSnapshot;
import com.arte.core.enums.workspace.TenantRoleEnum;
import com.arte.core.enums.workspace.WorkspaceRoleEnum;
import org.springframework.r2dbc.core.DatabaseClient;
import reactor.core.publisher.Mono;

/** Credential purpose remains separate from model ACL and connection route policy. */
final class WorkspaceModelCredentials {
    private WorkspaceModelCredentials() {
    }

    static boolean matches(ModelResource model, CredentialKind kind) {
        return model.ownership().workspaceId() == null ? kind == CredentialKind.TENANT : kind != CredentialKind.TENANT;
    }

    static boolean allowsConnection(WorkspaceSnapshot workspace, ConnectionDefinition connection, CredentialKind kind) {
        return ReviewedModelConnectionTemplates.allowed(workspace.tenant().policy().rules(), connection, kind == CredentialKind.WORKSPACE)
                && ReviewedModelConnectionTemplates.allowed(workspace.policy().rules(), connection, kind == CredentialKind.WORKSPACE);
    }

    static boolean formalMember(WorkspaceSnapshot snapshot) {
        return snapshot.tenant().member().role() != TenantRoleEnum.GUEST && snapshot.member().role() != WorkspaceRoleEnum.GUEST;
    }

    static boolean custodianApproval(WorkspaceSnapshot snapshot, Credential credential) {
        if (credential.kind() != CredentialKind.WORKSPACE) return true;
        var use = credential.workspaceUse();
        return use != null && use.approved() && credential.scope().equals(snapshot.workspace().scope()) && formalMember(snapshot)
                && credential.responsibleSubjectId().equals(snapshot.tenant().principal().subjectId())
                && use.tenantGeneration() == snapshot.tenant().member().generation()
                && use.workspaceGeneration() == snapshot.member().generation();
    }

    static Mono<Boolean> mayUse(DatabaseClient database, WorkspaceSnapshot snapshot, Credential credential) {
        var use = credential.workspaceUse();
        var scope = snapshot.workspace().scope();
        if (use == null || !use.approved() || !scope.equals(credential.scope()) || !formalMember(snapshot)) {
            return Mono.just(false);
        }
        if (credential.responsibleSubjectId().equals(snapshot.tenant().principal().subjectId())) {
            return Mono.just(custodianApproval(snapshot, credential));
        }
        return database.sql("""
                        SELECT 1 FROM arte_platform_tenant_member t
                        JOIN arte_platform_workspace_member w ON w.tenant_id = t.tenant_id AND w.subject_id = t.subject_id
                        WHERE t.tenant_id = :tenant AND w.workspace_id = :workspace AND t.subject_id = :subject
                          AND t.state = 0 AND w.state = 0 AND t.role <> 3 AND w.role <> 3
                          AND t.generation = :tenantGeneration AND w.generation = :workspaceGeneration
                        FOR SHARE OF t, w
                        """).bind("tenant", scope.tenantId()).bind("workspace", scope.workspaceId())
                .bind("subject", credential.responsibleSubjectId()).bind("tenantGeneration", use.tenantGeneration())
                .bind("workspaceGeneration", use.workspaceGeneration()).mapValue(Integer.class).one().hasElement();
    }
}
