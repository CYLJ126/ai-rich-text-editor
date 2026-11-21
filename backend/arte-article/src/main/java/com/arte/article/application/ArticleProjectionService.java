package com.arte.article.application;

import com.arte.article.contract.ArticleCollaboration.Delivery;
import com.arte.article.contract.ArticleFailure;
import com.arte.article.contract.ArticleSearch.Kind;
import com.arte.article.contract.ArticleSearch.Rebuild;
import com.arte.article.contract.ArticleSearch.Status;
import com.arte.article.contract.ArticleWriting.Target;
import com.arte.article.infrastructure.ArticleDeliveryStore;
import com.arte.article.infrastructure.ArticleJdbcStore;
import com.arte.article.infrastructure.ArticleSearchStore;
import com.arte.article.infrastructure.ArticleSearchStore.Build;
import com.arte.article.infrastructure.ArticleSearchStore.Work;
import com.arte.article.spi.ArticleSearchIndex;
import com.arte.article.spi.ArticleSearchIndex.Facets;
import com.arte.article.spi.ArticleSearchIndex.Projection;
import com.arte.article.spi.ArticleSearchIndex.Text;
import com.arte.core.application.platform.DefaultCommandExecutor.Result;
import com.arte.core.enums.workspace.WorkspaceStateEnum;
import com.arte.core.pojo.access.ResourceRef;
import com.arte.core.pojo.platform.CommandMeta;
import com.arte.core.pojo.platform.CommandReceipt;
import com.arte.core.pojo.platform.Scope;
import com.arte.core.pojo.platform.TrustedActor;
import com.arte.core.spi.platform.JdbcTransactionRunner;
import com.arte.core.spi.workspace.WorkspaceStore;
import org.springframework.scheduling.annotation.Scheduled;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

import static com.arte.article.application.ArticleOrganizationCommands.expect;
import static com.arte.article.application.ArticleOrganizationCommands.request;
import static com.arte.article.contract.ArticleCollaboration.DeliveryKind.PUBLICATION;
import static com.arte.article.contract.ArticleErrorCode.*;
import static com.arte.article.contract.ArticleSearch.REBUILD_RESULT;
import static com.arte.core.constant.platform.PlatformActions.WORKSPACE_RESOURCE_GOVERN;
import static com.arte.core.constant.platform.PlatformResourceTypes.WORKSPACE;

/**
 * 将文章修订同步到搜索索引并管理索引重建。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/12 14:50 ✾
 */
public final class ArticleProjectionService {

    /**
     * 从权威数据库领取索引工作并提交增量及重建进度。
     *
     * @author CYLJ126 ≧◔◡◔≦
     * @since 2026/11/21 10:42 ✾
     */
    public interface ReactiveWork {
        Mono<Void> poll(ArticleSearchIndex index, boolean includePrivateBody);

        Mono<Void> rebuild(ArticleSearchIndex index, boolean includePrivateBody, String semanticModel);
    }

    private static final int BUILD_BATCH = 20;
    private final ArticleSearchStore store;
    private final ArticleJdbcStore articles;
    private final ArticleDeliveryStore deliveries;
    private final ArticleOrganizationCommands commands;
    private final JdbcTransactionRunner tx;
    private final WorkspaceStore workspaces;
    private final ArticleSearchIndex index;
    private final ArticleSemanticProjection semantic;
    private final ReactiveWork reactiveWork;

    public ArticleProjectionService(ArticleSearchIndex index, ArticleSemanticProjection semantic, ReactiveWork reactiveWork) {
        this(null, null, null, null, null, null, index, semantic,
                index == null ? reactiveWork : java.util.Objects.requireNonNull(reactiveWork));
    }

    public ArticleProjectionService(ArticleSearchStore store, ArticleJdbcStore articles, ArticleDeliveryStore deliveries,
                                    ArticleOrganizationCommands commands, JdbcTransactionRunner tx, WorkspaceStore workspaces,
                                    ArticleSearchIndex index) {
        this(store, articles, deliveries, commands, tx, workspaces, index, null);
    }

    public ArticleProjectionService(ArticleSearchStore store, ArticleJdbcStore articles, ArticleDeliveryStore deliveries,
                                    ArticleOrganizationCommands commands, JdbcTransactionRunner tx, WorkspaceStore workspaces,
                                    ArticleSearchIndex index, ArticleSemanticProjection semantic) {
        this(store, articles, deliveries, commands, tx, workspaces, index, semantic, null);
    }

    public ArticleProjectionService(ArticleSearchStore store, ArticleJdbcStore articles, ArticleDeliveryStore deliveries,
                                    ArticleOrganizationCommands commands, JdbcTransactionRunner tx, WorkspaceStore workspaces,
                                    ArticleSearchIndex index, ArticleSemanticProjection semantic, ReactiveWork reactiveWork) {
        this.store = store;
        this.articles = articles;
        this.deliveries = deliveries;
        this.commands = commands;
        this.tx = tx;
        this.workspaces = workspaces;
        this.index = index;
        this.semantic = semantic;
        this.reactiveWork = reactiveWork;
    }

    public boolean available() {
        return index != null;
    }

    public boolean semanticAvailable() {
        return semantic != null && semantic.semanticAvailable();
    }

    public Status status(TrustedActor actor, Scope scope) {
        return tx.readOnly(() -> {
            if (!commands.allows(actor, scope, workspace(scope), WORKSPACE_RESOURCE_GOVERN)) {
                throw new ArticleFailure(ACCESS_DENIED);
            }
            return store.status(scope, available());
        });
    }

    public CommandReceipt<Rebuild> manage(TrustedActor actor, Scope scope, CommandMeta meta, String action, long expected) {
        if (index == null) {
            throw new ArticleFailure(INDEX_NOT_READY);
        }
        String state = switch (action) {
            case "start" -> null;
            case "pause" -> "PAUSED";
            case "resume" -> "BUILDING";
            case "cancel" -> "CANCELLED";
            default -> throw new IllegalArgumentException("unknown rebuild action");
        };
        return commands.execute(actor, scope, meta, "article:search:rebuild:" + action, REBUILD_RESULT, Rebuild.class,
                List.of(Long.toString(expected)), List.of(request(scope, workspace(scope), WORKSPACE_RESOURCE_GOVERN)),
                ignored -> {
                }, operation -> {
                    if (state == null || state.equals("BUILDING")) {
                        expect(state(scope) == WorkspaceStateEnum.ACTIVE);
                    }
                    Rebuild result = state == null ? store.start(scope, commands.id(), expected, commands.now())
                            : store.manage(scope, state, expected, commands.now());
                    expect(result != null);
                    commands.changed(actor, scope, "article:search:rebuild:" + action, operation, scope.workspaceId(), result.version());
                    return new Result<>(result, result.version());
                });
    }

    @Scheduled(fixedDelayString = "${arte.article.search.poll-ms:3000}")
    public Mono<Void> scheduledPoll() {
        if (index == null) return Mono.empty();
        if (reactiveWork == null) return Mono.fromRunnable(this::poll).subscribeOn(Schedulers.boundedElastic()).then();
        return Mono.defer(() -> reactiveWork.poll(index, semantic == null))
                .then(Mono.defer(() -> reactiveWork.rebuild(index, semantic == null, semantic == null ? null : semantic.model().key())));
    }

    public void poll() {
        if (index == null) {
            return;
        }
        for (Work due : tx.readOnly(() -> store.due(commands.now()))) {
            tx.required(() -> store.claim(due, commands.now())).ifPresent(this::project);
        }
        pollBuilds();
    }

    private void pollBuilds() {
        for (Build due : tx.readOnly(() -> store.dueBuilds(commands.now()))) {
            tx.required(() -> store.claimBuild(due, commands.now())).ifPresent(this::build);
        }
    }

    private void project(Work work) {
        Long completed = null;
        try {
            Build generation = tx.readOnly(() -> store.generation(work.scope(), false));
            Projection current = tx.readOnly(() -> read(work.scope(), work.kind(), work.id(), work.sourceVersion()));
            index.put(generation.view().activeGeneration(), current);
            if (generation.view().buildGeneration() != null) {
                index.put(generation.view().buildGeneration(), current);
            }
            completed = current.sourceVersion();
        } catch (RuntimeException failure) {
            // 权威或 ES 暂不可用时按租约退避，保留可检查的任务状态。
        }
        Long result = completed;
        tx.required(() -> {
            store.finish(work, result, commands.now());
            return null;
        });
    }

    private void build(Build build) {
        try {
            if (tx.readOnly(() -> state(build.view().scope())) != WorkspaceStateEnum.ACTIVE) {
                fail(build, "WORKSPACE_NOT_ACTIVE");
                return;
            }
            if (build.view().phase().equals("VERIFY")) {
                verify(build);
                return;
            }
            Scope scope = build.view().scope();
            Kind kind = Kind.valueOf(build.view().phase());
            List<Projection> page = tx.readOnly(() -> ids(scope, kind, build.after()).stream()
                    .map(id -> read(scope, kind, id, 0)).toList());
            for (Projection document : page) {
                index.put(build.view().buildGeneration(), document);
            }
            String phase = page.size() == BUILD_BATCH ? kind.name() : kind == Kind.PRIVATE ? "PUBLIC" : "VERIFY";
            String after = page.size() == BUILD_BATCH ? page.getLast().id() : "";
            tx.required(() -> {
                if (store.checkpoint(build, phase, after, page.size(), false, commands.now()) && semantic != null && kind == Kind.PRIVATE) {
                    for (Projection document : page) semantic.backfill(new Target(scope, document.id()));
                }
                return null;
            });
        } catch (RuntimeException failure) {
            fail(build, "INDEX_UNAVAILABLE");
        }
    }

    private void verify(Build build) {
        Scope scope = build.view().scope();
        if (tx.readOnly(() -> store.hasFailed(scope))) {
            fail(build, "LIVE_PROJECTION_FAILED");
            return;
        }
        BigDecimal watermark = tx.required(() -> store.hasUnfinished(scope) ? null : store.workWatermark(scope));
        if (watermark == null) {
            tx.required(() -> store.checkpoint(build, "VERIFY", "", 0, false, commands.now()));
            return;
        }
        index.refresh(build.view().buildGeneration());
        tx.required(() -> {
            Build current = store.generation(scope, true);
            if (current.fence() == build.fence() && current.view().version() == build.view().version()) {
                boolean quiet = !store.hasUnfinished(scope) && watermark.compareTo(store.workWatermark(scope)) == 0;
                if (state(scope) == WorkspaceStateEnum.ACTIVE) {
                    store.checkpoint(build, "VERIFY", "", 0, quiet, commands.now());
                }
            }
            return null;
        });
    }

    private void fail(Build build, String code) {
        tx.required(() -> {
            store.buildFailed(build, code, commands.now());
            return null;
        });
    }

    private List<String> ids(Scope scope, Kind kind, String after) {
        if (kind == Kind.PRIVATE) {
            return articles.ids(scope, after, BUILD_BATCH);
        }
        return deliveries.publications(scope, after, BUILD_BATCH).stream().map(row -> row.view().id()).toList();
    }

    private Projection read(Scope scope, Kind kind, String id, long minimumVersion) {
        WorkspaceStateEnum state = state(scope);
        boolean readable = state == WorkspaceStateEnum.ACTIVE || state == WorkspaceStateEnum.ARCHIVED;
        if (kind == Kind.PRIVATE) {
            Target target = new Target(scope, id);
            ArticleJdbcStore.Head head = articles.head(scope.tenantId(), id, false).filter(row -> row.view().scope().equals(scope))
                    .orElseThrow(() -> new ArticleFailure(NOT_FOUND));
            long version = head.view().articleVersion();
            expect(version >= minimumVersion);
            long revision = head.view().revisionNo();
            if (!readable || !head.state().equals("ACTIVE")) {
                return new Projection(scope, kind, id, version, revision, List.of(), null, articles.publicTags());
            }
            ArticleJdbcStore.RevisionData data = articles.revision(target, revision).orElseThrow(() -> new ArticleFailure(NOT_FOUND));
            Facets facets = articles.facets(target, data.characterCount());
            return new Projection(scope, kind, id, version, revision,
                    List.of(text(data, head.view().title(), semantic == null)), facets, articles.publicTags());
        }
        Delivery publication = deliveries.get(id, false).map(ArticleDeliveryStore.Row::view)
                .filter(row -> row.source().scope().equals(scope) && row.kind() == PUBLICATION)
                .orElseThrow(() -> new ArticleFailure(NOT_FOUND));
        expect(publication.version() >= minimumVersion);
        List<Text> content = new ArrayList<>();
        if (readable && publication.state().equals("ACTIVE")) {
            for (ArticleDeliveryStore.Item item : deliveries.items(publication)) {
                if (!item.revoked()) {
                    Target target = new Target(scope, item.articleId());
                    ArticleJdbcStore.RevisionData data = articles.revision(target, item.revisionNo())
                            .orElseThrow(() -> new ArticleFailure(NOT_FOUND));
                    content.add(text(data, null, true));
                }
            }
        }
        return new Projection(scope, kind, id, publication.version(), publication.contentGeneration(), List.copyOf(content));
    }

    private Text text(ArticleJdbcStore.RevisionData revision, String title, boolean includeBody) {
        return new Text(Objects.requireNonNullElse(title, revision.view().summary().title()),
                includeBody ? Objects.toString(revision.plainText(), "") : "",
                revision.view().metadata().summary());
    }

    private WorkspaceStateEnum state(Scope scope) {
        return workspaces.find(scope).map(workspace -> workspace.state())
                .orElseThrow(() -> new ArticleFailure(AUTHORITY_UNAVAILABLE));
    }

    private static ResourceRef workspace(Scope scope) {
        return new ResourceRef(scope.tenantId(), WORKSPACE, scope.workspaceId());
    }
}
