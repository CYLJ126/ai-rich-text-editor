package com.arte.app.platform.workspace;

import com.arte.ainew.common.execution.ExecutionOwners;
import com.arte.ainew.persistence.codec.JacksonExecutionRecordCodec;
import com.arte.ainew.pojo.budget.BudgetCommands;
import com.arte.ainew.pojo.budget.BudgetReservation;
import com.arte.ainew.pojo.execution.Invocation;
import com.arte.ainew.pojo.model.ModelResource;
import com.arte.ainew.pojo.tool.ToolChatBudget;
import com.arte.ainew.pojo.tool.ToolChatRun;
import com.arte.ainew.serialization.CanonicalJson;
import com.arte.app.platform.persistence.PlatformJson;
import com.arte.app.service.platform.PlatformUtcTimes;
import com.arte.core.pojo.platform.ExecutionOwner;
import com.arte.core.pojo.platform.Scope;
import com.arte.core.pojo.workspace.ClosureBlocker;
import com.arte.core.spi.workspace.WorkspaceClosureInspector;
import com.arte.core.spi.workspace.WorkspaceClosureInspector.Inspection;
import org.springframework.beans.factory.ListableBeanFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.env.Environment;
import org.springframework.dao.DataAccessException;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.util.ArrayList;
import java.time.Instant;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.function.Consumer;

/**
 * 在调用方持有治理锁的事务内检查各领域的保留事实，只返回计数和阻塞原因。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/19 20:06 ✾
 */
@Component
@ConditionalOnProperty(prefix = "arte.platform.workspace", name = "enabled", havingValue = "true")
public final class R2dbcWorkspaceRetentionChecks {
    private static final int AI_SCAN_LIMIT = 10_000;
    private static final Set<String> AI_CORE = Set.of("arte_ai_invocation", "arte_ai_account", "arte_ai_reservation");
    private static final List<String> ARTICLE_REQUIRED = List.of("folder", "location", "revision_checkpoint", "collection", "collection_item",
            "tag", "document_tag", "access_restriction_subject", "share_rule", "share_rule_exclusion", "share_rule_grant", "folder_membership",
            "personal", "attachment_link", "comment_thread", "delivery_item", "delivery_asset", "delivery_policy", "link_session", "search_work", "notice");
    private final DatabaseClient database;
    private final PlatformJson json;
    private final JacksonExecutionRecordCodec codec = new JacksonExecutionRecordCodec();
    private final Set<String> installedDomains;
    private final List<String> domains;
    private final boolean articleRequired;
    private final boolean aiEnabled;
    private final String aiSourceBlocker;

    public R2dbcWorkspaceRetentionChecks(DatabaseClient database, PlatformJson json, Environment environment,
                                         ListableBeanFactory beans, List<WorkspaceClosureInspector> installed) {
        this.database = database;
        this.json = json;
        this.articleRequired = environment.getProperty("arte.article.writing.enabled", Boolean.class, false);
        var configured = new HashSet<String>();
        if (articleRequired && List.of("organization", "collaboration", "search").stream()
                .allMatch(feature -> environment.getProperty("arte.article." + feature + ".enabled", Boolean.class, false))) {
            configured.add("article");
        }
        for (var inspector : installed) {
            if (!configured.add(inspector.domain())) throw new IllegalArgumentException("Duplicate closure domain");
        }
        this.installedDomains = Set.copyOf(configured);
        this.aiEnabled = environment.getProperty("arte.ai-new.enabled", Boolean.class, false);
        String aiSource = environment.getProperty("arte.ai-new.data-source-bean", "appDataSource");
        this.aiSourceBlocker = "appDataSource".equals(aiSource) ? null
                : beans.containsBean(aiSource) ? "AI_SEPARATE_DATASOURCE" : "AI_DATASOURCE_UNAVAILABLE";
        var all = new TreeSet<>(configured);
        all.addAll(List.of("ai", "resources"));
        if (articleRequired) all.add("article");
        this.domains = List.copyOf(all);
    }

    List<String> domains() {
        return domains;
    }

    Mono<Map<String, Inspection>> inspect(Scope scope) {
        return database.sql("""
                        SELECT table_name FROM information_schema.tables
                        WHERE table_schema = DATABASE() AND table_type = 'BASE TABLE'
                        """).mapValue(String.class).all().map(name -> name.toLowerCase(Locale.ROOT))
                .collect(HashSet<String>::new, Set::add)
                .flatMap(tables -> Flux.fromIterable(domains)
                        .concatMap(domain -> inspect(domain, scope, tables).map(value -> Map.entry(domain, value)), 1)
                        .<Map<String, Inspection>>collect(TreeMap::new, (result, entry) ->
                                result.put(entry.getKey(), entry.getValue())))
                .onErrorResume(DataAccessException.class, failure -> {
                    Map<String, Inspection> result = new TreeMap<>();
                    domains.forEach(domain -> result.put(domain, unavailable(domain, "AUTHORITY_UNAVAILABLE")));
                    return Mono.just(result);
                });
    }

    private Mono<Inspection> inspect(String domain, Scope scope, Set<String> tables) {
        return Mono.defer(() -> switch (domain) {
            case "resources" -> resources(scope, tables);
            case "ai" -> ai(scope, tables);
            case "article" -> installedDomains.contains("article") ? article(scope, tables)
                    : Mono.just(unavailable(domain, "PARTICIPANT_UNAVAILABLE"));
            default -> Mono.just(unavailable(domain, "PARTICIPANT_UNAVAILABLE"));
        }).onErrorResume(RuntimeException.class, failure -> Mono.just(unavailable(domain, "AUTHORITY_UNAVAILABLE")));
    }

    Inspection unavailable(String domain, String code) {
        return new Inspection(List.of(new ClosureBlocker(domain, "retention", code, !domain.equals("article") || !articleRequired)), Map.of());
    }

    boolean articleInstalled() {
        return installedDomains.contains("article");
    }

    Mono<Void> cancelArticleWork(Scope scope, Instant now) {
        return scoped(scope, """
                        UPDATE arte_article_attachment SET state = 'RETIRED', version = version + 1,
                            retired_at = :time, retired_by = 'system:workspace-closure'
                        WHERE tenant_id = :tenant AND workspace_id = :space AND state = 'UPLOADING' AND storage_state = 'LOCAL'
                        """).bind("time", PlatformUtcTimes.encode(now)).then()
                .thenMany(Flux.just("export", "share_job").concatMap(table -> scoped(scope, "UPDATE arte_article_" + table
                        + " SET state = 'CANCELLED' WHERE tenant_id = :tenant AND workspace_id = :space AND state = 'PENDING'").then(), 1))
                .then(scoped(scope, """
                        UPDATE arte_article_delivery_candidate SET state = 'CANCELLED'
                        WHERE state = 'PENDING' AND delivery_id IN
                          (SELECT id FROM arte_article_delivery WHERE tenant_id = :tenant AND workspace_id = :space)
                        """).then())
                .then(scoped(scope, """
                        UPDATE arte_article_search_work SET state = 'CANCELLED', lease_until = NULL
                        WHERE tenant_id = :tenant AND workspace_id = :space AND state IN ('PENDING', 'RUNNING', 'FAILED')
                        """).then())
                .then(scoped(scope, """
                        UPDATE arte_article_search_scope SET state = 'CANCELLED', version = version + 1, build_generation = NULL, lease_until = NULL
                        WHERE tenant_id = :tenant AND workspace_id = :space AND state IN ('BUILDING', 'PAUSED', 'FAILED')
                        """).then());
    }

    private Mono<Inspection> resources(Scope scope, Set<String> tables) {
        Mono<Map<String, Long>> counts = tables.contains("arte_platform_resource_access") ? scoped(scope, """
                        SELECT resource_type, COUNT(*) AS resource_count FROM arte_platform_resource_access
                        WHERE tenant_id = :tenant AND workspace_id = :space GROUP BY resource_type
                        """).map((row, metadata) -> Map.entry(row.get("resource_type", String.class), row.get("resource_count", Long.class)))
                .all().collectMap(Map.Entry::getKey, Map.Entry::getValue) : Mono.just(Map.of());
        return counts.flatMap(retained -> {
            if (!tables.contains("arte_ai_model_resource")) return Mono.just(new Inspection(List.of(), retained));
            return scoped(scope, "SELECT payload FROM arte_ai_model_resource WHERE tenant_id = :tenant AND workspace_id = :space LIMIT 1001")
                    .mapValue(String.class).all().collectList().map(payloads -> {
                        var blockers = new ArrayList<ClosureBlocker>();
                        if (payloads.size() > 1000) blockers.add(new ClosureBlocker("resources", "retention", "SCAN_LIMIT_REACHED", true));
                        for (String input : payloads) {
                            var model = json.read(input, ModelResource.class);
                            if (model.ownership().workspaceId() == null && model.state() != ModelResource.State.DISABLED) {
                                blockers.add(new ClosureBlocker("resources", "retention", "TENANT_MODEL_DEPENDENCY", false));
                                break;
                            }
                        }
                        return new Inspection(blockers, retained);
                    });
        });
    }

    private Mono<Inspection> ai(Scope scope, Set<String> tables) {
        if (aiSourceBlocker != null) return Mono.just(unavailable("ai", aiSourceBlocker));
        if (Collections.disjoint(AI_CORE, tables) && !aiEnabled) return Mono.just(new Inspection(List.of(), Map.of("invocations", 0L)));
        if (!tables.containsAll(AI_CORE)) return Mono.just(unavailable("ai", "AI_SCHEMA_UNAVAILABLE"));
        var facts = new AiFacts();
        return scan("arte_ai_account", "workspace_snapshot", null, BudgetCommands.Account.class, facts, account -> {
            facts.allAccounts.add(account.budgetRef());
            if (owns(scope, account.owner())) {
                facts.accounts.add(account.budgetRef());
                facts.count("accounts");
                if (account.held().amount().signum() != 0) facts.block("BUDGET_HELD");
            }
        }).then(scan("arte_ai_invocation", "workspace_snapshot", null, Invocation.class, facts, invocation -> {
            if (owns(scope, ExecutionOwners.from(invocation.request().context()))) {
                facts.count("invocations");
                if (invocation.state() == Invocation.State.UNKNOWN) facts.block("EXECUTION_UNKNOWN");
                else if (!invocation.state().terminal()) facts.block("EXECUTION_ACTIVE");
            }
        })).then(scan("arte_ai_reservation", "workspace_snapshot", null, BudgetReservation.class, facts, reservation -> {
            if (!facts.allAccounts.contains(reservation.budgetRef())) facts.block("ORPHAN_RESERVATION");
            if (facts.accounts.contains(reservation.budgetRef()) && (reservation.state() == BudgetReservation.State.RESERVED
                    || reservation.state() == BudgetReservation.State.PENDING_RECONCILIATION)) facts.block("RESERVATION_UNSETTLED");
        })).then(Mono.defer(() -> inspectRunBudgets(scope, tables, facts))).then(Mono.fromSupplier(facts::inspection));
    }

    private Mono<Void> inspectRunBudgets(Scope scope, Set<String> tables, AiFacts facts) {
        if (!tables.contains("arte_ai_tool_chat_run")) return Mono.empty();
        var runs = new HashSet<String>();
        return scan("arte_ai_tool_chat_run", "state_snapshot", "state_digest", ToolChatRun.class, facts, run -> {
            if (owns(scope, run.owner())) {
                runs.add(run.runId());
                facts.count("toolRuns");
                if (!run.state().terminal()) facts.block("TOOL_RUN_ACTIVE");
            }
        }).then(Mono.defer(() -> {
            if (!tables.contains("arte_ai_tool_chat_budget")) {
                facts.block("TOOL_BUDGET_SCHEMA_UNAVAILABLE");
                return Mono.empty();
            }
            return scan("arte_ai_tool_chat_budget", "snapshot", "digest", ToolChatBudget.class, facts, budget -> {
                if (runs.contains(budget.runId()) && budget.held().amount().signum() != 0) facts.block("TOOL_BUDGET_HELD");
            });
        }));
    }

    private <T> Mono<Void> scan(String table, String column, String checksum, Class<T> type, AiFacts facts, Consumer<T> consumer) {
        return database.sql("SELECT " + column + (checksum == null ? "" : ", " + checksum) + " FROM " + table + " LIMIT " + (AI_SCAN_LIMIT + 1))
                .map((row, metadata) -> {
                    String payload = row.get(0, String.class);
                    return Map.entry(payload, checksum == null ? "" : row.get(1, String.class));
                }).all().index().doOnNext(entry -> {
                    if (entry.getT1() >= AI_SCAN_LIMIT) {
                        facts.block("SCAN_LIMIT_REACHED");
                        return;
                    }
                    var payload = entry.getT2();
                    if (checksum != null && !CanonicalJson.sha256(payload.getKey()).equals(payload.getValue()))
                        throw new IllegalStateException("Invalid AI retention snapshot");
                    consumer.accept(codec.decode(payload.getKey(), type));
                }).then();
    }

    private Mono<Inspection> article(Scope scope, Set<String> tables) {
        if (ARTICLE_REQUIRED.stream().anyMatch(suffix -> !tables.contains("arte_article_" + suffix)))
            return Mono.just(articleUnavailable());
        return articleCounts(scope, Map.of("articles", articleCount("document", ""), "revisions", articleCount("revision", ""),
                        "drafts", articleCount("draft", ""), "comments", articleCount("comment", ""),
                        "attachments", articleCount("attachment", " AND state = 'READY'"), "deliveries", articleCount("delivery", "")))
                .flatMap(retained -> articleCounts(scope, Map.of(
                        "uploads", articleCount("attachment", " AND state = 'UPLOADING'"),
                        "storage", articleCount("attachment", " AND storage_state IN ('PENDING','DELETE_PENDING')"),
                        "exports", articleCount("export", " AND state = 'PENDING'"),
                        "shares", articleCount("share_job", " AND state = 'PENDING'"),
                        "scopes", articleCount("search_scope", " AND state = 'BUILDING'"),
                        "work", articleCount("search_work", " AND state IN ('PENDING','RUNNING')"),
                        "candidates", candidateCount(" AND c.state = 'PENDING'")))
                        .flatMap(pending -> hasUnknownArticleState(scope).map(unknown -> {
                            var blockers = new ArrayList<ClosureBlocker>();
                            if (pending.get("uploads") > 0) blockers.add(new ClosureBlocker("article", "retention", "UPLOAD_IN_PROGRESS", true));
                            if (pending.get("storage") > 0) blockers.add(new ClosureBlocker("article", "retention", "ATTACHMENT_STORAGE_PENDING", true));
                            if (List.of("exports", "shares", "scopes", "work", "candidates").stream().anyMatch(key -> pending.get(key) > 0))
                                blockers.add(new ClosureBlocker("article", "retention", "ARTICLE_TASK_PENDING", true));
                            if (unknown) blockers.add(new ClosureBlocker("article", "retention", "ARTICLE_TASK_STATE_UNKNOWN", false));
                            return new Inspection(blockers, retained);
                        }))).onErrorReturn(DataAccessException.class, articleUnavailable());
    }

    private Mono<Boolean> hasUnknownArticleState(Scope scope) {
        return Flux.fromIterable(List.of(articleCount("attachment", " AND state NOT IN ('UPLOADING','READY','RETIRED')"),
                        articleCount("attachment", " AND storage_state NOT IN ('LOCAL','PENDING','EXTERNAL','DELETE_PENDING')"),
                        articleCount("export", " AND state NOT IN ('PENDING','READY','DENIED','FAILED','CANCELLED')"),
                        articleCount("share_job", " AND state NOT IN ('PENDING','SHARED','SKIPPED','FAILED','CANCELLED')"),
                        articleCount("search_scope", " AND state NOT IN ('READY','BUILDING','PAUSED','FAILED','CANCELLED')"),
                        articleCount("search_work", " AND state NOT IN ('PENDING','RUNNING','DONE','FAILED','CANCELLED')"),
                        candidateCount(" AND c.state NOT IN ('PENDING','APPLIED','NEEDS_CONFIRMATION','FAILED','CANCELLED')")))
                .concatMap(sql -> scoped(scope, sql).mapValue(Long.class).one(), 1).any(value -> value > 0);
    }

    private Mono<Map<String, Long>> articleCounts(Scope scope, Map<String, String> queries) {
        return Flux.fromIterable(queries.entrySet())
                .concatMap(entry -> scoped(scope, entry.getValue()).mapValue(Long.class).one().map(count -> Map.entry(entry.getKey(), count)), 1)
                .collectMap(Map.Entry::getKey, Map.Entry::getValue);
    }

    private static Inspection articleUnavailable() {
        return new Inspection(List.of(new ClosureBlocker("article", "retention", "ARTICLE_AUTHORITY_UNAVAILABLE", false)), Map.of());
    }

    private static String articleCount(String table, String predicate) {
        return "SELECT COUNT(*) FROM arte_article_" + table + " WHERE tenant_id = :tenant AND workspace_id = :space" + predicate;
    }

    private static String candidateCount(String predicate) {
        return """
                SELECT COUNT(*) FROM arte_article_delivery_candidate c JOIN arte_article_delivery d ON d.id = c.delivery_id
                WHERE d.tenant_id = :tenant AND d.workspace_id = :space
                """ + predicate;
    }

    private DatabaseClient.GenericExecuteSpec scoped(Scope scope, String sql) {
        return database.sql(sql).bind("tenant", scope.tenantId()).bind("space", scope.workspaceId());
    }

    private static boolean owns(Scope scope, ExecutionOwner owner) {
        return scope.tenantId().equals(owner.tenantId()) && scope.workspaceId().equals(owner.workspaceId());
    }

    /**
     * 单次 AI 保留扫描的账户关系、计数和阻塞原因。
     *
     * @author CYLJ126 ≧◔◡◔≦
     * @since 2026/11/19 20:06 ✾
     */
    private static final class AiFacts {
        private final Set<String> allAccounts = new HashSet<>();
        private final Set<String> accounts = new HashSet<>();
        private final Map<String, Long> retained = new TreeMap<>();
        private final List<ClosureBlocker> blockers = new ArrayList<>();

        private void count(String key) {
            retained.merge(key, 1L, Long::sum);
        }

        private void block(String code) {
            if (blockers.stream().noneMatch(existing -> existing.code().equals(code)))
                blockers.add(new ClosureBlocker("ai", "retention", code, true));
        }

        private Inspection inspection() {
            return new Inspection(blockers, retained);
        }
    }
}
