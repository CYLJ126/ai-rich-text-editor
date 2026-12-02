package com.arte.app.platform.article;

import com.arte.article.contract.ArticleErrorCode;
import com.arte.article.application.ArticleSharingService.JoinPreview;
import com.arte.article.application.ArticleSharingService.RuleStatus;
import com.arte.article.application.ArticleSharingService.ShareJobStatus;
import com.arte.article.contract.ArticleOrganization.Container;
import com.arte.article.contract.ArticleOrganization.Exclusion;
import com.arte.article.contract.ArticleFailure;
import com.arte.article.contract.ArticleOrganization.Recipient;
import com.arte.article.contract.ArticleOrganization.RecipientKind;
import com.arte.article.contract.ArticleOrganization.ShareMode;
import com.arte.article.contract.ArticleOrganization.ShareRule;
import com.arte.article.contract.ArticleWriting.Target;
import com.arte.article.infrastructure.ArticleOrganizationStore.Relation;
import com.arte.article.infrastructure.ArticleSharingStore.Job;
import com.arte.article.infrastructure.ArticleSharingStore.Source;
import com.arte.core.application.platform.DefaultCommandExecutor;
import com.arte.core.application.platform.PlatformTimes;
import com.arte.core.pojo.access.ResourceType;
import com.arte.core.pojo.access.ResourceRef;
import com.arte.core.pojo.platform.Scope;
import com.arte.core.spi.platform.PlatformIdGenerator;
import io.r2dbc.spi.Row;
import org.springframework.r2dbc.core.DatabaseClient;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;

import static com.arte.core.constant.platform.PlatformResourceTypes.ARTICLE_FOLDER;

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

    Mono<Long> containerVersion(Container container, boolean lock) {
        String sql = ARTICLE_FOLDER.equals(container.resource().type())
                ? "SELECT version FROM arte_article_folder WHERE tenant_id = :tenant AND workspace_id = :space AND id = :id"
                : "SELECT membership_version FROM arte_article_collection WHERE tenant_id = :tenant AND workspace_id = :space AND id = :id";
        return scoped(container.scope(), sql + (lock ? " FOR UPDATE" : ""))
                .bind("id", container.resource().resourceId()).mapValue(Long.class).one()
                .switchIfEmpty(Mono.error(() -> new ArticleFailure(ArticleErrorCode.NOT_FOUND)));
    }

    Mono<List<Relation>> relations(Container container, boolean lock) {
        return relations(container, lock, 10001)
                .filter(relations -> relations.size() <= 10000)
                .switchIfEmpty(Mono.error(() -> new ArticleFailure(ArticleErrorCode.LIMIT_EXCEEDED)));
    }

    Mono<List<Relation>> relations(Container container, boolean lock, int limit) {
        String sql = ARTICLE_FOLDER.equals(container.resource().type()) ? """
                SELECT l.article_id, l.membership_generation AS generation, l.sort_rank
                FROM arte_article_location l
                JOIN arte_article_document d ON d.tenant_id = l.tenant_id AND d.workspace_id = l.workspace_id AND d.id = l.article_id
                WHERE l.tenant_id = :tenant AND l.workspace_id = :space AND l.folder_id = :id AND d.state = 'ACTIVE'
                ORDER BY l.sort_rank, l.article_id LIMIT :limit
                """ : """
                SELECT article_id, relation_generation AS generation, sort_rank FROM arte_article_collection_item
                WHERE tenant_id = :tenant AND workspace_id = :space AND collection_id = :id AND active_slot = 1
                ORDER BY sort_rank, article_id LIMIT :limit
                """;
        return scoped(container.scope(), sql + (lock ? " FOR UPDATE" : "")).bind("id", container.resource().resourceId()).bind("limit", limit)
                .map((row, metadata) -> new Relation(row.get("article_id", String.class), row.get("generation", Long.class),
                        row.get("sort_rank", Long.class))).all().collectList();
    }

    Mono<Long> relationGeneration(Container container, String article) {
        return relationGeneration(container, article, true);
    }

    Mono<Long> relationGeneration(Container container, String article, boolean lock) {
        String sql = ARTICLE_FOLDER.equals(container.resource().type()) ? """
                SELECT l.membership_generation FROM arte_article_location l
                JOIN arte_article_folder f ON f.tenant_id = l.tenant_id AND f.workspace_id = l.workspace_id AND f.id = l.folder_id
                WHERE l.tenant_id = :tenant AND l.workspace_id = :space AND l.folder_id = :id AND l.article_id = :article
                  AND f.state = 'ACTIVE'
                """ : """
                SELECT i.relation_generation FROM arte_article_collection_item i
                JOIN arte_article_collection c ON c.tenant_id = i.tenant_id AND c.workspace_id = i.workspace_id AND c.id = i.collection_id
                WHERE i.tenant_id = :tenant AND i.workspace_id = :space AND i.collection_id = :id AND i.article_id = :article
                  AND i.active_slot = 1 AND c.state = 'ACTIVE'
                """;
        return scoped(container.scope(), sql + (lock ? " FOR UPDATE" : "")).bind("id", container.resource().resourceId())
                .bind("article", article).mapValue(Long.class).one();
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

    Mono<List<ShareRule>> rules(Container container, Function<String, Mono<Boolean>> articleReadable) {
        var scope = container.scope();
        return scoped(scope, """
                        SELECT id, container_kind, container_id, recipient_kind, recipient_value, mode, expires_at, version
                        FROM arte_article_share_rule WHERE tenant_id = :tenant AND workspace_id = :space
                          AND container_kind = :kind AND container_id = :container AND mode <> 'REVOKED'
                        ORDER BY id FOR UPDATE
                        """).bind("kind", container.resource().type().value()).bind("container", container.resource().resourceId())
                .map((row, metadata) -> shareRule(scope, row)).all().collectList().flatMapMany(Flux::fromIterable)
                .concatMap(rule -> visibleRule(rule, articleReadable), 1).collectList().map(List::copyOf);
    }

    Mono<Long> activeRuleCount(Container container) {
        return scoped(container.scope(), """
                        SELECT id FROM arte_article_share_rule WHERE tenant_id = :tenant AND workspace_id = :space
                          AND container_kind = :kind AND container_id = :container AND mode <> 'REVOKED'
                        LIMIT 100 FOR UPDATE
                        """).bind("kind", container.resource().type().value()).bind("container", container.resource().resourceId())
                .mapValue(String.class).all().count();
    }

    Mono<Void> insertRule(ShareRule rule, String actor) {
        var container = rule.container();
        var insert = scoped(container.scope(), """
                        INSERT INTO arte_article_share_rule (id, tenant_id, workspace_id, container_kind, container_id, recipient_kind,
                            recipient_value, mode, expires_at, version, created_by)
                        VALUES (:id, :tenant, :space, :kind, :container, :recipientKind, :recipient, :mode, :expiry, 0, :actor)
                        """).bind("id", rule.id()).bind("kind", container.resource().type().value())
                .bind("container", container.resource().resourceId()).bind("recipientKind", rule.recipient().kind().name())
                .bind("recipient", rule.recipient().value()).bind("mode", rule.mode().name()).bind("actor", actor);
        insert = rule.expiresAt() == null ? insert.bindNull("expiry", Instant.class) : insert.bind("expiry", rule.expiresAt());
        return insert.then().then(Mono.defer(() -> insertExclusions(rule)));
    }

    private Mono<Void> insertExclusions(ShareRule rule) {
        return Flux.fromIterable(rule.exclusions()).concatMap(exclusion -> database.sql("""
                        INSERT INTO arte_article_share_rule_exclusion (rule_id, article_id, subject_id) VALUES (:rule, :article, :subject)
                        """).bind("rule", rule.id()).bind("article", exclusion.articleId() == null ? "" : exclusion.articleId())
                .bind("subject", exclusion.subjectId() == null ? "" : exclusion.subjectId()).then(), 1).then();
    }

    Mono<Void> updateRule(ShareRule rule, long previous) {
        return scoped(rule.container().scope(), """
                        UPDATE arte_article_share_rule SET mode = :mode, version = :version
                        WHERE tenant_id = :tenant AND workspace_id = :space AND id = :id AND version = :previous
                        """).bind("id", rule.id()).bind("mode", rule.mode().name()).bind("version", rule.version()).bind("previous", previous)
                .fetch().rowsUpdated().filter(updated -> updated == 1)
                .switchIfEmpty(Mono.error(() -> new ArticleFailure(ArticleErrorCode.VERSION_CONFLICT)))
                .then(database.sql("DELETE FROM arte_article_share_rule_exclusion WHERE rule_id = :rule").bind("rule", rule.id()).then())
                .then(Mono.defer(() -> insertExclusions(rule)));
    }

    Mono<Void> disableDetachedSources(ShareRule rule) {
        var container = rule.container();
        return scoped(container.scope(), """
                        SELECT grant_id, article_id, relation_generation FROM arte_article_share_rule_grant
                        WHERE tenant_id = :tenant AND workspace_id = :space AND rule_id = :rule AND enabled = TRUE
                        ORDER BY article_id, relation_generation FOR UPDATE
                        """).bind("rule", rule.id()).map((row, metadata) -> new Source(row.get("grant_id", String.class),
                        row.get("article_id", String.class), row.get("relation_generation", Long.class), true)).all().collectList()
                .flatMapMany(Flux::fromIterable).concatMap(source ->
                        relationGeneration(container, source.articleId()).filter(generation -> generation == source.generation()).hasElement()
                                .flatMap(current -> current ? Mono.empty() : database.sql("""
                                                UPDATE arte_article_share_rule_grant SET enabled = FALSE WHERE grant_id = :grant
                                                """).bind("grant", source.grantId()).then()), 1).then();
    }

    Mono<Void> insertSource(ShareRule rule, String grant, String article, long generation) {
        return scoped(rule.container().scope(), """
                        INSERT INTO arte_article_share_rule_grant (grant_id, tenant_id, workspace_id, rule_id, article_id,
                            relation_generation, enabled)
                        VALUES (:grant, :tenant, :space, :rule, :article, :generation, TRUE)
                        """).bind("grant", grant).bind("rule", rule.id()).bind("article", article).bind("generation", generation).then();
    }

    Mono<ShareRule> rule(Scope scope, String id, boolean lock) {
        return findRule(scope, id, lock).switchIfEmpty(Mono.error(() -> new ArticleFailure(ArticleErrorCode.NOT_FOUND)));
    }

    Mono<ShareRule> findRule(Scope scope, String id, boolean lock) {
        return scoped(scope, """
                        SELECT id, container_kind, container_id, recipient_kind, recipient_value, mode, expires_at, version
                        FROM arte_article_share_rule WHERE tenant_id = :tenant AND workspace_id = :space AND id = :id
                        """ + (lock ? " FOR UPDATE" : "")).bind("id", id).map((row, metadata) -> shareRule(scope, row)).one();
    }

    Mono<RuleStatus> status(ShareRule observed, Function<String, Mono<Boolean>> articleReadable) {
        var scope = observed.container().scope();
        return rule(scope, observed.id(), true).filter(current -> current.container().equals(observed.container()))
                .switchIfEmpty(Mono.error(() -> new ArticleFailure(ArticleErrorCode.NOT_FOUND)))
                .flatMap(current -> visibleRule(current, articleReadable).flatMap(visible -> scoped(scope, """
                                SELECT article_id, state, reason, accepted_at FROM arte_article_share_job
                                WHERE tenant_id = :tenant AND workspace_id = :space AND rule_id = :rule
                                ORDER BY accepted_at DESC, id DESC LIMIT 100
                                """).bind("rule", visible.id()).map((row, metadata) -> new ShareJobStatus(row.get("article_id", String.class),
                                row.get("state", String.class), row.get("reason", String.class), row.get("accepted_at", Instant.class)))
                        .all().collectList().flatMapMany(Flux::fromIterable).concatMap(job -> articleReadable.apply(job.articleId())
                                .filter(Boolean::booleanValue).map(allowed -> job), 1).collectList()
                        .map(jobs -> new RuleStatus(visible, List.copyOf(jobs)))));
    }

    Mono<ShareRule> ruleWithExclusions(ShareRule rule) {
        return database.sql("""
                        SELECT article_id, subject_id FROM arte_article_share_rule_exclusion
                        WHERE rule_id = :rule ORDER BY article_id, subject_id FOR UPDATE
                        """).bind("rule", rule.id()).map((row, metadata) ->
                        new Exclusion(optionalSlot(row.get("article_id", String.class)), optionalSlot(row.get("subject_id", String.class))))
                .all().collectList().map(exclusions -> new ShareRule(rule.id(), rule.container(), rule.recipient(), rule.mode(),
                        rule.expiresAt(), rule.version(), List.copyOf(exclusions)));
    }

    private Mono<ShareRule> visibleRule(ShareRule rule, Function<String, Mono<Boolean>> articleReadable) {
        return ruleWithExclusions(rule).flatMap(current -> filterRuleExclusions(current, articleReadable));
    }

    Mono<ShareRule> filterRuleExclusions(ShareRule rule, Function<String, Mono<Boolean>> articleReadable) {
        return Flux.fromIterable(rule.exclusions()).concatMap(exclusion ->
                        exclusion.articleId() == null ? Mono.just(exclusion)
                                : articleReadable.apply(exclusion.articleId()).filter(Boolean::booleanValue).map(allowed -> exclusion), 1)
                .collectList().map(visible -> new ShareRule(rule.id(), rule.container(), rule.recipient(), rule.mode(), rule.expiresAt(),
                        rule.version(), List.copyOf(visible)));
    }

    private static ShareRule shareRule(Scope scope, Row row) {
        var ref = new ResourceRef(scope.tenantId(), new ResourceType(row.get("container_kind", String.class)), row.get("container_id", String.class));
        return new ShareRule(row.get("id", String.class), new Container(scope, ref),
                new Recipient(RecipientKind.valueOf(row.get("recipient_kind", String.class)), row.get("recipient_value", String.class)),
                ShareMode.valueOf(row.get("mode", String.class)), row.get("expires_at", Instant.class), row.get("version", Long.class), List.of());
    }

    private static String optionalSlot(String value) {
        return value.isEmpty() ? null : value;
    }

    Mono<Long> retireAutomaticRules(Scope scope, ResourceRef ref) {
        return scoped(scope, """
                        UPDATE arte_article_share_rule SET mode = 'REVOKED', version = version + 1
                        WHERE tenant_id = :tenant AND workspace_id = :space AND container_kind = :kind AND container_id = :container
                          AND mode = 'AUTOMATIC'
                        """).bind("kind", ref.type().value()).bind("container", ref.resourceId()).fetch().rowsUpdated().filter(count -> count > 0);
    }

    Mono<String> lockAutomaticRule(Scope scope, ResourceRef ref) {
        return scoped(scope, """
                        SELECT id FROM arte_article_share_rule WHERE tenant_id = :tenant AND workspace_id = :space
                          AND container_kind = :kind AND container_id = :container AND mode = 'AUTOMATIC' LIMIT 1 FOR UPDATE
                        """).bind("kind", ref.type().value()).bind("container", ref.resourceId()).mapValue(String.class).one();
    }

    private DatabaseClient.GenericExecuteSpec scoped(Scope scope, String sql) {
        return database.sql(sql).bind("tenant", scope.tenantId()).bind("space", scope.workspaceId());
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
                .flatMap(excluded -> excluded ? Mono.empty() : enqueueWithoutSource(target, subject, generation, rule, now));
    }

    Mono<Void> retry(ShareRule rule, String actor, String article, long generation, Instant acceptedAt) {
        return enqueueWithoutSource(new Target(rule.container().scope(), article), actor, generation,
                new Rule(rule.id(), rule.version(), rule.expiresAt(), rule.recipient()), acceptedAt);
    }

    Mono<Boolean> hasSource(Target target, String rule, long generation) {
        return scoped(target.scope(), """
                        SELECT grant_id FROM arte_article_share_rule_grant WHERE tenant_id = :tenant AND workspace_id = :space
                          AND rule_id = :rule AND article_id = :article AND relation_generation = :generation LIMIT 1 FOR UPDATE
                        """).bind("rule", rule).bind("article", target.articleId()).bind("generation", generation)
                .mapValue(String.class).one().hasElement();
    }

    private Mono<Void> enqueueWithoutSource(Target target, String subject, long generation, Rule rule, Instant now) {
        return hasSource(target, rule.id(), generation).flatMap(existing -> existing ? Mono.empty() : scoped(target.scope(), """
                        INSERT INTO arte_article_share_job (id, tenant_id, workspace_id, rule_id, article_id, relation_generation,
                            rule_version, actor_id, accepted_at, next_attempt, attempts, state)
                        VALUES (:id, :tenant, :space, :rule, :article, :generation, :version, :subject, :now, :now, 0, 'PENDING')
                        """).bind("id", ids.nextId()).bind("rule", rule.id()).bind("article", target.articleId()).bind("version", rule.version())
                .bind("subject", subject).bind("generation", generation).bind("now", now).then());
    }

    Mono<List<Job>> readyJobs(Instant now) {
        if (!enabled) return Mono.just(List.of());
        return database.sql("""
                        SELECT id, tenant_id, workspace_id, rule_id, article_id, relation_generation, rule_version, actor_id,
                            accepted_at, attempts, state, reason
                        FROM arte_article_share_job WHERE state = 'PENDING' AND next_attempt <= :now ORDER BY next_attempt, id LIMIT 20
                        """).bind("now", now).map((row, metadata) -> job(row)).all().collectList();
    }

    Mono<Job> currentJob(Job candidate) {
        return scoped(candidate.scope(), """
                        SELECT id, tenant_id, workspace_id, rule_id, article_id, relation_generation, rule_version, actor_id,
                            accepted_at, attempts, state, reason
                        FROM arte_article_share_job WHERE tenant_id = :tenant AND workspace_id = :space AND id = :id FOR UPDATE
                        """).bind("id", candidate.id()).map((row, metadata) -> job(row)).one()
                .filter(current -> "PENDING".equals(current.state()) && current.attempts() == candidate.attempts());
    }

    Mono<Void> finish(Job job, String state, String reason, Instant nextAttempt) {
        var update = scoped(job.scope(), """
                        UPDATE arte_article_share_job SET state = :state, reason = :reason, next_attempt = :next, attempts = attempts + 1
                        WHERE tenant_id = :tenant AND workspace_id = :space AND id = :id AND state = 'PENDING' AND attempts = :attempts
                        """).bind("id", job.id()).bind("state", state).bind("next", nextAttempt).bind("attempts", job.attempts());
        return reason == null ? update.bindNull("reason", String.class).then() : update.bind("reason", reason).then();
    }

    private static Job job(Row row) {
        return new Job(row.get("id", String.class), new Scope(row.get("tenant_id", String.class), row.get("workspace_id", String.class)),
                row.get("rule_id", String.class), row.get("article_id", String.class), row.get("relation_generation", Long.class),
                row.get("rule_version", Long.class), row.get("actor_id", String.class), row.get("accepted_at", Instant.class),
                row.get("attempts", Integer.class), row.get("state", String.class), row.get("reason", String.class));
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
