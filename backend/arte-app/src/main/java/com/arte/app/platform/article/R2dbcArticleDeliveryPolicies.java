package com.arte.app.platform.article;

import com.arte.article.application.ArticleDeliveryService.PolicyView;
import com.arte.article.contract.ArticleFailure;
import com.arte.article.spi.ArticleDeliveryPolicy.EffectiveRules;
import com.arte.article.spi.ArticleDeliveryPolicy.Rule;
import com.arte.core.pojo.platform.Scope;
import org.springframework.r2dbc.core.DatabaseClient;
import reactor.core.publisher.Mono;
import tools.jackson.databind.json.JsonMapper;

import java.util.Map;

import static com.arte.article.contract.ArticleErrorCode.AUTHORITY_UNAVAILABLE;
import static com.arte.article.contract.ArticleErrorCode.VERSION_CONFLICT;

/**
 * 文章交付政策的租户上限、空间规则及条件写入。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/20 16:35 ✾
 */
final class R2dbcArticleDeliveryPolicies {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private final DatabaseClient database;

    R2dbcArticleDeliveryPolicies(DatabaseClient database) {
        this.database = database;
    }

    Mono<PolicyView> read(Scope scope, boolean lock) {
        return database.sql("""
                        SELECT policy_kind, version, rules_json FROM arte_article_delivery_policy WHERE tenant_id = :tenant
                        AND ((policy_kind = 'TENANT' AND workspace_id = '')
                            OR (policy_kind = 'WORKSPACE' AND workspace_id = :workspace))
                        ORDER BY policy_kind
                        """ + (lock ? " FOR UPDATE" : "")).bind("tenant", scope.tenantId()).bind("workspace", scope.workspaceId())
                .map((row, metadata) -> {
                    var rule = JSON.readValue(row.get("rules_json", String.class), Rule.class);
                    if (rule.version() != row.get("version", Long.class)) throw new ArticleFailure(AUTHORITY_UNAVAILABLE);
                    return Map.entry(row.get("policy_kind", String.class), rule);
                }).all().collectMap(Map.Entry::getKey, Map.Entry::getValue).map(policies -> {
                    var tenant = policies.get("TENANT");
                    var workspace = policies.get("WORKSPACE");
                    return new PolicyView(tenant, workspace, EffectiveRules.intersect(tenant, workspace));
                });
    }

    Mono<Void> write(Scope scope, boolean tenant, Rule previous, Rule next) {
        var change = previous == null ? database.sql("""
                        INSERT INTO arte_article_delivery_policy (policy_kind, tenant_id, workspace_id, version, rules_json)
                        VALUES (:kind, :tenant, :workspace, :version, :rule)
                        """) : database.sql("""
                        UPDATE arte_article_delivery_policy SET version = :version, rules_json = :rule
                        WHERE policy_kind = :kind AND tenant_id = :tenant AND workspace_id = :workspace AND version = :expected
                        """).bind("expected", previous.version());
        return change.bind("kind", tenant ? "TENANT" : "WORKSPACE").bind("tenant", scope.tenantId())
                .bind("workspace", tenant ? "" : scope.workspaceId()).bind("version", next.version())
                .bind("rule", JSON.writeValueAsString(next)).fetch().rowsUpdated().filter(count -> count == 1)
                .switchIfEmpty(Mono.error(() -> new ArticleFailure(VERSION_CONFLICT))).then();
    }
}
