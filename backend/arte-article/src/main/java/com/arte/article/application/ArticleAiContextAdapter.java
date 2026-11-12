package com.arte.article.application;

import com.arte.ainew.application.support.AdmissionException;
import com.arte.ainew.common.execution.ExecutionContext;
import com.arte.ainew.common.reference.SourceRef;
import com.arte.ainew.common.validation.ContractChecks;
import com.arte.ainew.pojo.context.ContextBudget;
import com.arte.ainew.pojo.context.ContextSnapshot;
import com.arte.ainew.spi.adapter.ResourceContextAdapter;
import com.arte.article.contract.ArticleContracts.DocumentInput;
import com.arte.article.contract.ArticleWriting.Target;
import com.arte.article.infrastructure.ArticleJdbcStore;
import com.arte.core.api.access.AuthorizationService;
import com.arte.core.enums.ResultCodeEnum;
import com.arte.core.enums.platform.PrincipalStatusEnum;
import com.arte.core.exception.platform.PlatformException;
import com.arte.core.pojo.access.AccessRequest;
import com.arte.core.pojo.access.ResourceRef;
import com.arte.core.pojo.platform.Principal;
import com.arte.core.pojo.platform.Scope;
import com.arte.core.pojo.platform.TrustedActor;
import com.arte.core.pojo.reference.ResourceVersionRef;
import com.arte.core.spi.access.WorkspaceWriteGuard;
import com.arte.core.spi.platform.IdentityProvider;
import com.arte.core.spi.platform.PublicTransactionRunner;
import com.arte.core.utils.ContentDigests;
import org.springframework.security.access.AccessDeniedException;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.time.Clock;
import java.util.List;
import java.util.stream.Stream;

import static com.arte.core.constant.platform.PlatformActions.ARTICLE_EGRESS;
import static com.arte.core.constant.platform.PlatformActions.ARTICLE_READ;
import static com.arte.core.constant.platform.PlatformResourceTypes.ARTICLE;

/**
 * 只读取执行空间中经授权的文章正式版本或本人已保存草稿。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/12 15:38 ✾
 */
public final class ArticleAiContextAdapter implements ResourceContextAdapter {

    private final ArticleJdbcStore store;
    private final AuthorizationService authorization;
    private final WorkspaceWriteGuard guard;
    private final IdentityProvider identities;
    private final PublicTransactionRunner tx;
    private final Clock clock;

    public ArticleAiContextAdapter(ArticleJdbcStore store, AuthorizationService authorization, WorkspaceWriteGuard guard,
                                   IdentityProvider identities, PublicTransactionRunner tx, Clock clock) {
        this.store = store;
        this.authorization = authorization;
        this.guard = guard;
        this.identities = identities;
        this.tx = tx;
        this.clock = clock;
    }

    @Override
    public String resourceType() {
        return ARTICLE.value();
    }

    /**
     * 节点内 UTF-16 半开区间，正式版本和草稿均使用同一范围规则。
     */
    public static String range(String nodeId, int from, int to) {
        if (nodeId == null || nodeId.isBlank() || nodeId.contains(":") || from < 0 || to <= from) {
            throw new IllegalArgumentException("Invalid article range");
        }
        return nodeId + ":" + from + ":" + to;
    }

    @Override
    public Mono<ContextSnapshot.Fragment> resolve(ResourceVersionRef ref, ContextBudget budget, ExecutionContext context) {
        return Mono.fromCallable(() -> tx.readOnly(() -> {
            TrustedActor actor = actor(context);
            Scope scope = scope(context);
            check(actor, scope, List.of(ref), Purpose.PREPARE);
            String excerpt = content(actor, scope, ref);
            if (excerpt.length() > ContractChecks.MAX_TEXT_CHARS) {
                throw new AdmissionException(ResultCodeEnum.AI_CONTEXT_CAPACITY_EXCEEDED);
            }
            return new ContextSnapshot.Fragment(ContextSnapshot.Origin.USER_SELECTED,
                    new SourceRef(ContentDigests.key(ref.resourceId(), ContentDigests.sha256(excerpt)), ref, ContentDigests.sha256(excerpt)),
                    excerpt, excerpt.length());
        })).subscribeOn(Schedulers.boundedElastic());
    }

    @Override
    public Mono<Void> authorize(List<ResourceVersionRef> refs, Purpose purpose, ExecutionContext context) {
        if (purpose == Purpose.EXTERNAL_SEND) {
            return Mono.<Void>fromCallable(() -> tx.required(() -> {
                requireInCurrentTransaction(refs, purpose, context);
                return null;
            })).subscribeOn(Schedulers.boundedElastic());
        }
        return Mono.<Void>fromCallable(() -> tx.readOnly(() -> {
            TrustedActor actor = actor(context);
            Scope scope = scope(context);
            check(actor, scope, refs, purpose);
            refs.forEach(ref -> {
                if (purpose == Purpose.CONVERSATION) {
                    content(actor, scope, ref);
                } else {
                    requireFixed(actor, scope, ref, false);
                }
            });
            return null;
        })).subscribeOn(Schedulers.boundedElastic());
    }

    @Override
    public void requireInCurrentTransaction(List<ResourceVersionRef> refs, Purpose purpose, ExecutionContext context) {
        try {
            tx.requireWritable();
            TrustedActor actor = actor(context);
            Scope scope = scope(context);
            guard.inCurrentTransaction(actor, requests(scope, refs, purpose), () -> {
                refs.stream().sorted(java.util.Comparator.comparing(ResourceVersionRef::resourceId)
                                .thenComparing(ref -> java.util.Objects.toString(ref.draftId(), "")))
                        .forEach(ref -> requireFixed(actor, scope, ref, true));
                return null;
            });
        } catch (PlatformException failure) {
            throw unavailable();
        }
    }

    private void requireFixed(TrustedActor actor, Scope scope, ResourceVersionRef ref, boolean current) {
        try {
            Target target = new Target(scope, ref.resourceId());
            Long version = ref.version() == null ? null : fixedVersion(ref.version());
            boolean available = ref.contentDigest() != null && (ref.draftId() == null
                    ? store.matchesRevision(target, version, ref.contentDigest(), current)
                    : store.matchesDraft(target, ref.draftId(), actor.principal().subjectId(), version, ref.contentDigest(), current));
            if (!available) {
                throw unavailable();
            }
        } catch (IllegalArgumentException failure) {
            throw unavailable();
        }
    }

    private String content(TrustedActor actor, Scope scope, ResourceVersionRef ref) {
        try {
            Target target = new Target(scope, ref.resourceId());
            DocumentInput document;
            if (ref.draftId() == null) {
                document = store.revision(target, fixedVersion(ref.version()))
                        .orElseThrow(ArticleAiContextAdapter::unavailable).view().document();
            } else {
                var draft = store.draft(target, ref.draftId(), actor.principal().subjectId(), false)
                        .filter(saved -> "EDITING".equals(saved.draft().state()))
                        .filter(saved -> ref.version() == null || ref.version().equals(Long.toString(saved.draft().baseRevision())))
                        .orElseThrow(ArticleAiContextAdapter::unavailable);
                document = draft.document();
            }
            String canonical = document.canonicalJson();
            if (ref.contentDigest() == null || !ref.contentDigest().equals(ContentDigests.sha256(canonical))) {
                throw unavailable();
            }
            String excerpt = ref.rangeRef() == null ? canonical : rangeText(canonical, ref.rangeRef());
            if (excerpt == null || excerpt.isBlank()) {
                throw unavailable();
            }
            return excerpt;
        } catch (IllegalArgumentException failure) {
            throw unavailable();
        }
    }

    private static long fixedVersion(String raw) {
        long version = Long.parseLong(raw);
        if (version <= 0 || !Long.toString(version).equals(raw)) {
            throw unavailable();
        }
        return version;
    }

    private static String rangeText(String canonical, String range) {
        String chapter = ArticleSections.heading(range);
        if (chapter != null) {
            return ArticleSections.canonical(canonical, chapter);
        }
        String[] parts = range.split(":", -1);
        if (parts.length != 3) {
            throw unavailable();
        }
        int from = Integer.parseInt(parts[1]);
        int to = Integer.parseInt(parts[2]);
        if (!range.equals(range(parts[0], from, to))) {
            throw unavailable();
        }
        return ArticleAnchors.rangeText(canonical, parts[0], from, to);
    }

    private void check(TrustedActor actor, Scope scope, List<ResourceVersionRef> refs, Purpose purpose) {
        List<AccessRequest> requests = requests(scope, refs, purpose);
        for (int start = 0; start < requests.size(); start += 100) {
            if (authorization.batchCheck(actor, requests.subList(start, Math.min(start + 100, requests.size())))
                    .stream().anyMatch(decision -> !decision.allowed())) {
                throw unavailable();
            }
        }
    }

    private static List<AccessRequest> requests(Scope scope, List<ResourceVersionRef> refs, Purpose purpose) {
        return refs.stream().map(ref -> {
            if (!ARTICLE.value().equals(ref.resourceType())) {
                throw unavailable();
            }
            return new ResourceRef(scope.tenantId(), ARTICLE, ref.resourceId());
        }).distinct().flatMap(ref -> purpose == Purpose.REPLAY ? Stream.of(new AccessRequest(scope, ref, ARTICLE_READ, "article-ai"))
                : Stream.of(new AccessRequest(scope, ref, ARTICLE_READ, "article-ai"),
                new AccessRequest(scope, ref, ARTICLE_EGRESS, "article-ai"))).toList();
    }

    TrustedActor actor(ExecutionContext context) {
        var execution = context.authorization().principal();
        Principal principal = identities.findBySubjectId(execution.subjectId())
                .filter(value -> value.kind() == execution.kind().platformKind() && value.status() == PrincipalStatusEnum.ACTIVE)
                .orElseThrow(ArticleAiContextAdapter::unavailable);
        return new TrustedActor(principal, clock.instant());
    }

    static Scope scope(ExecutionContext context) {
        return new Scope(context.authorization().tenantId(), context.authorization().workspaceId());
    }

    private static AccessDeniedException unavailable() {
        return new AccessDeniedException("AI source unavailable");
    }
}
