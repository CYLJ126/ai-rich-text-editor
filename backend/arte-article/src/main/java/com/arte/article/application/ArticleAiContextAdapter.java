package com.arte.article.application;

import com.arte.ainew.application.support.AdmissionException;
import com.arte.ainew.common.execution.ExecutionContext;
import com.arte.ainew.common.execution.ExecutionPrincipal;
import com.arte.ainew.common.reference.SourceRef;
import com.arte.ainew.common.validation.ContractChecks;
import com.arte.ainew.pojo.context.ContextBudget;
import com.arte.ainew.pojo.context.ContextSnapshot;
import com.arte.ainew.pojo.context.ResourceSelection;
import com.arte.ainew.spi.adapter.ResourceContextAdapter;
import com.arte.article.contract.ArticleAi;
import com.arte.article.contract.ArticleCanvasAi;
import com.arte.article.contract.ArticleCanvas.Branch;
import com.arte.article.contract.ArticleCanvasAi;
import com.arte.article.contract.ArticleContracts.DocumentInput;
import com.arte.article.contract.ArticleWriting;
import com.arte.article.contract.ArticleWriting.Target;
import com.arte.article.infrastructure.ArticleCanvasAiStore;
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
import com.arte.core.spi.platform.JdbcTransactionRunner;
import com.arte.core.utils.ContentDigests;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.Authentication;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.time.Clock;
import java.util.List;
import java.util.function.Supplier;
import java.util.stream.Stream;

import static com.arte.core.constant.platform.PlatformActions.*;
import static com.arte.core.constant.platform.PlatformResourceTypes.ARTICLE;
import static com.arte.core.constant.platform.PlatformResourceTypes.COLLECTION;

/**
 * 为 AI 调用读取经授权的固定文章修订和个人草稿。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/12 15:38 ✾
 */
public final class ArticleAiContextAdapter implements ResourceContextAdapter {

    private final ArticleJdbcStore store;
    private final AuthorizationService authorization;
    private final WorkspaceWriteGuard guard;
    private final IdentityProvider identities;
    private final JdbcTransactionRunner tx;
    private final Clock clock;
    private Supplier<ArticleCanvasAiStore> canvasMaterials = () -> null;
    private ReactiveSources reactiveSources;

    public ArticleAiContextAdapter canvasMaterials(Supplier<ArticleCanvasAiStore> source) {
        this.canvasMaterials = source;
        return this;
    }

    public ArticleAiContextAdapter reactiveSources(ReactiveSources source) {
        this.reactiveSources = source;
        return this;
    }

    boolean hasReactiveSources() {
        return reactiveSources != null;
    }

    Mono<Void> requireCurrentTarget(ArticleAi.Submit request, ResourceVersionRef target, ExecutionContext context) {
        return reactiveSources.requireCurrentTarget(request, target, context);
    }

    Mono<Void> requireCanvasTarget(ArticleCanvasAi.TargetRef target, ArticleCanvasAi.DraftRef draft, String turnId,
                                  ArticleCanvasAiStore.Work lease, ExecutionContext context) {
        return reactiveSources.requireCanvasTarget(target, draft, turnId, lease, context);
    }

    /**
     * 固定资料的选择、解析、预览和同源事务校验。
     *
     * @author CYLJ126 ≧◔◡◔≦
     * @since 2026/11/20 20:22 ✾
     */
    public interface ReactiveSources {
        Mono<Excerpt> preview(Authentication authentication, Scope scope, ResourceVersionRef reference);

        Mono<ResourceVersionRef> pin(ResourceSelection selection, ExecutionContext context);

        Mono<String> content(ResourceVersionRef ref, ExecutionContext context);

        Mono<Void> check(List<ResourceVersionRef> refs, Purpose purpose, ExecutionContext context);

        Mono<Void> requireInReactiveTransaction(List<ResourceVersionRef> refs, Purpose purpose, ExecutionContext context);

        Mono<Void> requireCurrentTarget(ArticleAi.Submit request, ResourceVersionRef target, ExecutionContext context);

        Mono<Void> requireCanvasTarget(ArticleCanvasAi.TargetRef target, ArticleCanvasAi.DraftRef draft, String turnId,
                                      ArticleCanvasAiStore.Work lease, ExecutionContext context);
    }

    public ArticleAiContextAdapter(ArticleJdbcStore store, AuthorizationService authorization, WorkspaceWriteGuard guard,
                                   IdentityProvider identities, JdbcTransactionRunner tx, Clock clock) {
        this.store = store;
        this.authorization = authorization;
        this.guard = guard;
        this.identities = identities;
        this.tx = tx;
        this.clock = clock;
    }

    public ArticleAiContextAdapter(ReactiveSources source) {
        this(null, null, null, null, null, null);
        this.reactiveSources = java.util.Objects.requireNonNull(source);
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

    public static String collectionRange(ArticleAi.CollectionInput collection) {
        return ArticleCollectionQa.PREFIX + collection.collectionId() + ":" + collection.membershipVersion();
    }

    /**
     * 从固定文章内容中取出的文本和来源摘要。
     *
     * @param title     文章标题或目标副本标题
     * @param reference 本次引用的固定文章资料
     * @param text      正文、选区或模型输出的文本
     * @param truncated 内容是否超出当前返回上限
     */
    public record Excerpt(String title, ResourceVersionRef reference, String text, boolean truncated) {
    }

    /** 使用响应式资料端口读取已固定的文章来源。 */
    public Mono<Excerpt> preview(Authentication authentication, Scope scope, ResourceVersionRef reference) {
        return reactiveSources == null ? Mono.error(unavailable()) : reactiveSources.preview(authentication, scope, reference);
    }

    Excerpt preview(TrustedActor actor, Scope scope, ResourceVersionRef reference) {
        return tx.readOnly(() -> previewInCurrentTransaction(actor, scope, reference));
    }

    /**
     * 复用资料准备或采纳的原事务，保持来源鉴权和固定修订读取在同一边界内。
     */
    Excerpt previewInCurrentTransaction(TrustedActor actor, Scope scope, ResourceVersionRef reference) {
        tx.requireActive();
        if (!tx.isReadOnly()) {
            return guard.inCurrentTransaction(actor, requests(scope, List.of(reference), Purpose.REPLAY), () -> {
                requireFixed(actor, scope, reference, true);
                return excerpt(actor, scope, reference);
            });
        }
        check(actor, scope, List.of(reference), Purpose.REPLAY);
        return excerpt(actor, scope, reference);
    }

    private Excerpt excerpt(TrustedActor actor, Scope scope, ResourceVersionRef reference) {
        String text = content(actor, scope, reference);
        Target target = new Target(scope, reference.resourceId());
        ArticleJdbcStore.RevisionData revision = store.revision(target, fixedVersion(reference.version()))
                .orElseThrow(ArticleAiContextAdapter::unavailable);
        return excerpt(revision.view().summary().title(), reference, revision.plainText(), text);
    }

    /** 使用固定修订标题和原有字符上限构造资料预览。 */
    public static Excerpt excerpt(String title, ResourceVersionRef reference, String plainText, String text) {
        if (reference.draftId() == null && (reference.rangeRef() == null || ArticleCollectionQa.qualifier(reference.rangeRef()) != null)) {
            text = plainText;
        }
        int end = text.offsetByCodePoints(0, Math.min(8_192, text.codePointCount(0, text.length())));
        return new Excerpt(title, reference, text.substring(0, end), end < text.length());
    }

    @Override
    public Mono<ResourceVersionRef> pin(ResourceSelection selection, ExecutionContext context) {
        if (reactiveSources != null) return reactiveSources.pin(selection, context);
        return Mono.fromCallable(() -> tx.readOnly(() -> {
            TrustedActor actor = actor(context);
            Scope scope = scope(context);
            Target target = new Target(scope, selection.resourceId());
            // Authorize before resolving version or range, including collection qualifiers.
            var probe = new ResourceVersionRef(resourceType(), selection.resourceId(), selection.version(), selection.draftId(),
                    selection.rangeRef(), selection.draftId() == null ? null : "0".repeat(64), selection.draftRevision());
            check(actor, scope, List.of(probe), Purpose.PREPARE);
            long version = fixedVersion(selection.version());
            String digest;
            if (selection.draftId() == null) {
                digest = store.revision(target, version).orElseThrow(ArticleAiContextAdapter::unavailable).digest();
            } else {
                digest = store.draft(target, selection.draftId(), actor.principal().subjectId(), false)
                        .filter(saved -> "EDITING".equals(saved.draft().state()) && saved.draft().baseRevision() == version
                                && saved.draft().draftRevision() == selection.draftRevision())
                        .map(saved -> ContentDigests.sha256(saved.document().canonicalJson()))
                        .orElseThrow(ArticleAiContextAdapter::unavailable);
            }
            return new ResourceVersionRef(resourceType(), selection.resourceId(), selection.version(), selection.draftId(),
                    selection.rangeRef(), digest, selection.draftRevision());
        })).subscribeOn(Schedulers.boundedElastic());
    }

    @Override
    public Mono<ContextSnapshot.Fragment> resolve(ResourceVersionRef ref, ContextBudget budget, ExecutionContext context) {
        if (reactiveSources != null) return reactiveSources.content(ref, context).map(excerpt -> fragment(ref, excerpt));
        return Mono.fromCallable(() -> tx.readOnly(() -> {
            TrustedActor actor = actor(context);
            Scope scope = scope(context);
            check(actor, scope, List.of(ref), Purpose.PREPARE);
            return fragment(ref, content(actor, scope, ref));
        })).subscribeOn(Schedulers.boundedElastic());
    }

    private static ContextSnapshot.Fragment fragment(ResourceVersionRef ref, String excerpt) {
        if (excerpt.length() > ContractChecks.MAX_TEXT_CHARS) {
            throw new AdmissionException(ResultCodeEnum.AI_CONTEXT_CAPACITY_EXCEEDED);
        }
        String digest = ContentDigests.sha256(excerpt);
        String citation = ArticleCollectionQa.qualifier(ref.rangeRef()) == null ? ContentDigests.key(ref.resourceId(), digest)
                : ContentDigests.key(ref.resourceId(), ref.version(), ref.rangeRef(), digest);
        return new ContextSnapshot.Fragment(ContextSnapshot.Origin.USER_SELECTED, new SourceRef(citation, ref, digest), excerpt, excerpt.length());
    }

    @Override
    public Mono<Void> authorize(List<ResourceVersionRef> refs, Purpose purpose, ExecutionContext context) {
        if (reactiveSources != null) {
            return reactiveSources.check(refs, purpose, context);
        }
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
    public Mono<Void> requireInReactiveTransaction(List<ResourceVersionRef> refs, Purpose purpose, ExecutionContext context) {
        return reactiveSources == null ? Mono.error(unavailable()) : reactiveSources.requireInReactiveTransaction(refs, purpose, context);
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
            throw new AccessDeniedException("AI source unavailable", failure);
        }
    }

    private void requireFixed(TrustedActor actor, Scope scope, ResourceVersionRef ref, boolean current) {
        try {
            ArticleCanvasAiStore.Material material = canvasMaterial(actor, scope, ref);
            if (material != null) {
                // 所属文章已由外层门控校验；无附加来源时不提交空的依赖权限请求。
                if (current && !material.references().isEmpty()) {
                    guard.inCurrentTransaction(actor, requests(scope, material.references(), Purpose.EXTERNAL_SEND), () -> {
                        material.references().forEach(source -> requireFixed(actor, scope, source, true));
                        return null;
                    });
                } else if (!current) {
                    check(actor, scope, material.references(), Purpose.REPLAY);
                    material.references().forEach(source -> requireFixed(actor, scope, source, false));
                }
                return;
            }
            Target target = new Target(scope, ref.resourceId());
            Long version = ref.version() == null ? null : fixedVersion(ref.version());
            boolean available = ref.contentDigest() != null && (ref.draftId() == null
                    ? store.matchesRevision(target, version, ref.contentDigest(), current)
                    : store.matchesDraft(target, ref.draftId(), actor.principal().subjectId(), version, ref.contentDigest(), ref.draftRevision(), current));
            if (!available) {
                throw unavailable();
            }
        } catch (IllegalArgumentException failure) {
            throw unavailable();
        }
    }

    private String content(TrustedActor actor, Scope scope, ResourceVersionRef ref) {
        try {
            ArticleCanvasAiStore.Material material = canvasMaterial(actor, scope, ref);
            if (material != null) {
                requireFixed(actor, scope, ref, false);
                return material.inputJson();
            }
            Target target = new Target(scope, ref.resourceId());
            DocumentInput document;
            if (ref.draftId() == null) {
                document = store.revision(target, fixedVersion(ref.version()))
                        .orElseThrow(ArticleAiContextAdapter::unavailable).view().document();
            } else {
                ArticleWriting.Draft draft = store.draft(target, ref.draftId(), actor.principal().subjectId(), false)
                        .filter(saved -> "EDITING".equals(saved.draft().state()))
                        .filter(saved -> ref.draftRevision() == null || ref.draftRevision() == saved.draft().draftRevision())
                        .filter(saved -> ref.version() == null || ref.version().equals(Long.toString(saved.draft().baseRevision())))
                        .orElseThrow(ArticleAiContextAdapter::unavailable);
                document = draft.document();
            }
            return fixedText(ref, document.canonicalJson());
        } catch (IllegalArgumentException failure) {
            throw unavailable();
        }
    }

    /** 复核正文摘要并解析文章节点、选区或集合限定。 */
    public static String fixedText(ResourceVersionRef ref, String canonical) {
        if (ref.contentDigest() == null || !ref.contentDigest().equals(ContentDigests.sha256(canonical))) {
            throw unavailable();
        }
        String text = ref.rangeRef() == null || ArticleCollectionQa.qualifier(ref.rangeRef()) != null
                ? canonical : rangeText(canonical, ref.rangeRef());
        if (text == null || text.isBlank()) throw unavailable();
        return text;
    }

    private ArticleCanvasAiStore.Material canvasMaterial(TrustedActor actor, Scope scope, ResourceVersionRef ref) {
        if (ref.rangeRef() == null || !ref.rangeRef().startsWith("canvas-material-")) {
            return null;
        }
        ArticleCanvasAiStore records = canvasMaterials.get();
        if (records == null) {
            throw unavailable();
        }
        String id = ref.rangeRef().substring("canvas-material-".length());
        ArticleCanvasAi.TargetRef target = new ArticleCanvasAi.TargetRef(scope, ref.resourceId(), new Branch("FORMAL", 1, null));
        ArticleCanvasAiStore.Material material = records.material(target, actor.principal().subjectId(), id).orElseThrow(ArticleAiContextAdapter::unavailable);
        if (!material.reference().equals(ref) || !material.inputDigest().equals(ContentDigests.sha256(material.inputJson()))) {
            throw unavailable();
        }
        return material;
    }

    public static long fixedVersion(String raw) {
        long version = Long.parseLong(raw);
        if (version <= 0 || !Long.toString(version).equals(raw)) {
            throw unavailable();
        }
        return version;
    }

    private static String rangeText(String canonical, String range) {
        if (range.startsWith("insert:") || range.startsWith("complete:")) {
            String[] anchor = range.split(":", -1);
            if (anchor.length != 3) throw unavailable();
            return ArticleAiDocument.insertionMaterial(canonical,
                    new ArticleAi.Insertion(anchor[1], Integer.parseInt(anchor[2])), anchor[0].equals("complete"));
        }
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

    public static List<AccessRequest> requests(Scope scope, List<ResourceVersionRef> refs, Purpose purpose) {
        return refs.stream().flatMap(ref -> {
            if (!ARTICLE.value().equals(ref.resourceType())) {
                throw unavailable();
            }
            ResourceRef article = new ResourceRef(scope.tenantId(), ARTICLE, ref.resourceId());
            ArticleAi.CollectionInput collection = ArticleCollectionQa.qualifier(ref.rangeRef());
            Stream.Builder<AccessRequest> requests = Stream.builder();
            requests.add(new AccessRequest(scope, article, ARTICLE_READ, "article-ai"));
            if (purpose != Purpose.REPLAY) {
                requests.add(new AccessRequest(scope, article, ARTICLE_EGRESS, "article-ai"));
                if (ref.rangeRef() != null && ref.rangeRef().startsWith("canvas-material-")) {
                    requests.add(new AccessRequest(scope, article, ARTICLE_EDIT, "article-canvas-ai"));
                }
            }
            if (collection != null) {
                if (ref.draftId() != null) {
                    throw unavailable();
                }
                ResourceRef origin = new ResourceRef(scope.tenantId(), COLLECTION, collection.collectionId());
                requests.add(new AccessRequest(scope, origin, COLLECTION_READ, "article-collection-qa"));
                if (purpose != Purpose.REPLAY) {
                    requests.add(new AccessRequest(scope, origin, COLLECTION_AI_USE, "article-collection-qa"));
                }
            }
            return requests.build();
        }).distinct().toList();
    }

    TrustedActor actor(ExecutionContext context) {
        ExecutionPrincipal execution = context.authorization().principal();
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
