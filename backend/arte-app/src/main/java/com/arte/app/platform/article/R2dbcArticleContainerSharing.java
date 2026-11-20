package com.arte.app.platform.article;

import com.arte.article.contract.ArticleErrorCode;
import com.arte.article.application.ArticleSharingService.JoinPreview;
import com.arte.article.contract.ArticleFailure;
import com.arte.article.contract.ArticleOrganization.Recipient;
import com.arte.article.contract.ArticleOrganization.RecipientKind;
import com.arte.article.contract.ArticleWriting.Target;
import com.arte.core.application.platform.DefaultCommandExecutor;
import com.arte.core.application.platform.PlatformTimes;
import com.arte.core.pojo.access.ResourceType;
import com.arte.core.pojo.platform.Scope;
import com.arte.core.spi.platform.PlatformIdGenerator;
import org.springframework.r2dbc.core.DatabaseClient;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

/**
 * 复核目录或集合的自动共享确认值，并在成员写入事务登记共享任务。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/20 10:25 ✾
 */
final class R2dbcArticleContainerSharing {
    private final DatabaseClient database;
    private final PlatformIdGenerator ids;
    private final Clock clock;
    private final boolean enabled;

    R2dbcArticleContainerSharing(DatabaseClient database, PlatformIdGenerator ids, Clock clock, boolean enabled) {
        this.database = database;
        this.ids = ids;
        this.clock = clock;
        this.enabled = enabled;
    }

    Mono<List<Rule>> confirm(Scope scope, ResourceType kind, String container, String subject, String confirmation) {
        if (!enabled || container == null) return Mono.just(List.of());
        return automaticRules(scope, kind, container, true).flatMap(rules ->
                rules.isEmpty() || confirmation(scope, kind, container, subject, rules).equals(confirmation)
                        ? Mono.just(rules) : Mono.error(new ArticleFailure(ArticleErrorCode.VERSION_CONFLICT)));
    }

    Mono<JoinPreview> joinPreview(Scope scope, ResourceType kind, String container, String subject) {
        return automaticRules(scope, kind, container, false).map(rules ->
                new JoinPreview(rules.stream().map(Rule::recipient).distinct().toList(), confirmation(scope, kind, container, subject, rules)));
    }

    private Mono<List<Rule>> automaticRules(Scope scope, ResourceType kind, String container, boolean lock) {
        return database.sql("""
                SELECT id, version, expires_at, recipient_kind, recipient_value FROM arte_article_share_rule
                WHERE tenant_id = :tenant AND workspace_id = :space AND container_kind = :kind AND container_id = :container
                  AND mode = 'AUTOMATIC' ORDER BY id
                """ + (lock ? " FOR UPDATE" : "")).bind("tenant", scope.tenantId()).bind("space", scope.workspaceId())
                .bind("kind", kind.value()).bind("container", container).map((row, metadata) -> new Rule(row.get("id", String.class),
                        row.get("version", Long.class), row.get("expires_at", Instant.class),
                        new Recipient(RecipientKind.valueOf(row.get("recipient_kind", String.class)), row.get("recipient_value", String.class))))
                .all().filter(rule -> rule.expiresAt() == null || rule.expiresAt().isAfter(clock.instant())).collectList();
    }

    private static String confirmation(Scope scope, ResourceType kind, String container, String subject, List<Rule> rules) {
        var fields = new ArrayList<>(List.of(subject, scope.tenantId(), scope.workspaceId(), kind.value(), container));
        for (Rule rule : rules) {
            fields.add(rule.id());
            fields.add(Long.toString(rule.version()));
        }
        return DefaultCommandExecutor.digest(fields);
    }

    Mono<Void> addedToFolder(Target target, String folder, String subject, List<Rule> rules) {
        if (!enabled || folder == null) return Mono.empty();
        return advanceFolder(target.scope(), folder).then(Mono.defer(() -> enqueue(target, subject, 0, rules)));
    }

    Mono<Void> advanceFolder(Scope scope, String folder) {
        return database.sql("""
                UPDATE arte_article_folder SET version = version + 1 WHERE tenant_id = :tenant AND workspace_id = :space AND id = :folder
                """).bind("tenant", scope.tenantId()).bind("space", scope.workspaceId()).bind("folder", folder)
                .fetch().rowsUpdated().filter(rows -> rows == 1)
                .switchIfEmpty(Mono.error(() -> new ArticleFailure(ArticleErrorCode.VERSION_CONFLICT)))
                .then();
    }

    Mono<Void> enqueue(Target target, String subject, long generation, List<Rule> rules) {
        return Flux.fromIterable(rules).concatMap(rule -> enqueue(target, subject, generation, rule), 1).then();
    }

    private Mono<Void> enqueue(Target target, String subject, long generation, Rule rule) {
        Instant now = PlatformTimes.businessNow(clock);
        if (rule.expiresAt() != null && !rule.expiresAt().isAfter(now)) return Mono.empty();
        return database.sql("""
                SELECT rule_id FROM arte_article_share_rule_exclusion
                WHERE rule_id = :rule AND subject_id = '' AND article_id IN ('', :article) LIMIT 1 FOR UPDATE
                """).bind("rule", rule.id()).bind("article", target.articleId()).mapValue(String.class).one().hasElement()
                .flatMap(excluded -> excluded ? Mono.empty() : database.sql("""
                        SELECT grant_id FROM arte_article_share_rule_grant WHERE tenant_id = :tenant AND workspace_id = :space
                          AND rule_id = :rule AND article_id = :article AND relation_generation = :generation LIMIT 1 FOR UPDATE
                        """).bind("tenant", target.scope().tenantId()).bind("space", target.scope().workspaceId())
                        .bind("rule", rule.id()).bind("article", target.articleId()).bind("generation", generation)
                        .mapValue(String.class).one().hasElement().flatMap(existing -> existing ? Mono.empty() : database.sql("""
                        INSERT INTO arte_article_share_job (id, tenant_id, workspace_id, rule_id, article_id, relation_generation,
                            rule_version, actor_id, accepted_at, next_attempt, attempts, state)
                        VALUES (:id, :tenant, :space, :rule, :article, :generation, :version, :subject, :now, :now, 0, 'PENDING')
                        """).bind("id", ids.nextId()).bind("tenant", target.scope().tenantId()).bind("space", target.scope().workspaceId())
                        .bind("rule", rule.id()).bind("article", target.articleId()).bind("version", rule.version())
                        .bind("subject", subject).bind("generation", generation).bind("now", now).then()));
    }

    /**
     * 参与创建确认和自动共享任务的规则版本。
     *
     * @author CYLJ126 ≧◔◡◔≦
     * @since 2026/11/19 18:02 ✾
     */
    record Rule(String id, long version, Instant expiresAt, Recipient recipient) {
    }
}
