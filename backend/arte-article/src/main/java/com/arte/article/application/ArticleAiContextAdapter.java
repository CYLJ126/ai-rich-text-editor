package com.arte.article.application;

import com.arte.ai.application.support.AdmissionException;
import com.arte.ai.common.execution.ExecutionContext;
import com.arte.ai.common.reference.SourceRef;
import com.arte.ai.common.validation.ContractChecks;
import com.arte.ai.pojo.context.ContextBudget;
import com.arte.ai.pojo.context.ContextSnapshot;
import com.arte.ai.pojo.context.ResourceSelection;
import com.arte.ai.spi.adapter.ResourceContextAdapter;
import com.arte.article.contract.ArticleAi;
import com.arte.article.contract.ArticleCanvasAi;
import com.arte.article.infrastructure.ArticleCanvasAiStore;
import com.arte.core.enums.ResultCodeEnum;
import com.arte.core.pojo.access.AccessRequest;
import com.arte.core.pojo.access.ResourceRef;
import com.arte.core.pojo.platform.Scope;
import com.arte.core.pojo.reference.ResourceVersionRef;
import com.arte.core.utils.ContentDigests;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.Authentication;
import reactor.core.publisher.Mono;

import java.util.List;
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

    private static final String COLLECTION_PREFIX = "@collection:";

    private final ReactiveSources reactiveSources;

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

    public ArticleAiContextAdapter(ReactiveSources source) {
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
        return COLLECTION_PREFIX + collection.collectionId() + ":" + collection.membershipVersion();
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
        return reactiveSources.preview(authentication, scope, reference);
    }

    /** 使用固定修订标题和原有字符上限构造资料预览。 */
    public static Excerpt excerpt(String title, ResourceVersionRef reference, String plainText, String text) {
        if (reference.draftId() == null && (reference.rangeRef() == null || collectionQualifier(reference.rangeRef()) != null)) {
            text = plainText;
        }
        int end = text.offsetByCodePoints(0, Math.min(8_192, text.codePointCount(0, text.length())));
        return new Excerpt(title, reference, text.substring(0, end), end < text.length());
    }

    @Override
    public Mono<ResourceVersionRef> pin(ResourceSelection selection, ExecutionContext context) {
        return reactiveSources.pin(selection, context);
    }

    @Override
    public Mono<ContextSnapshot.Fragment> resolve(ResourceVersionRef ref, ContextBudget budget, ExecutionContext context) {
        return reactiveSources.content(ref, context).map(excerpt -> fragment(ref, excerpt));
    }

    private static ContextSnapshot.Fragment fragment(ResourceVersionRef ref, String excerpt) {
        if (excerpt.length() > ContractChecks.MAX_TEXT_CHARS) {
            throw new AdmissionException(ResultCodeEnum.AI_CONTEXT_CAPACITY_EXCEEDED);
        }
        String digest = ContentDigests.sha256(excerpt);
        String citation = collectionQualifier(ref.rangeRef()) == null ? ContentDigests.key(ref.resourceId(), digest)
                : ContentDigests.key(ref.resourceId(), ref.version(), ref.rangeRef(), digest);
        return new ContextSnapshot.Fragment(ContextSnapshot.Origin.USER_SELECTED, new SourceRef(citation, ref, digest), excerpt, excerpt.length());
    }

    @Override
    public Mono<Void> authorize(List<ResourceVersionRef> refs, Purpose purpose, ExecutionContext context) {
        return reactiveSources.check(refs, purpose, context);
    }

    @Override
    public Mono<Void> requireInReactiveTransaction(List<ResourceVersionRef> refs, Purpose purpose, ExecutionContext context) {
        return reactiveSources.requireInReactiveTransaction(refs, purpose, context);
    }

    @Override
    public void requireInCurrentTransaction(List<ResourceVersionRef> refs, Purpose purpose, ExecutionContext context) {
        throw unavailable();
    }

    /** 复核正文摘要并解析文章节点、选区或集合限定。 */
    public static String fixedText(ResourceVersionRef ref, String canonical) {
        if (ref.contentDigest() == null || !ref.contentDigest().equals(ContentDigests.sha256(canonical))) {
            throw unavailable();
        }
        String text = ref.rangeRef() == null || collectionQualifier(ref.rangeRef()) != null
                ? canonical : rangeText(canonical, ref.rangeRef());
        if (text == null || text.isBlank()) throw unavailable();
        return text;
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

    public static List<AccessRequest> requests(Scope scope, List<ResourceVersionRef> refs, Purpose purpose) {
        return refs.stream().flatMap(ref -> {
            if (!ARTICLE.value().equals(ref.resourceType())) {
                throw unavailable();
            }
            ResourceRef article = new ResourceRef(scope.tenantId(), ARTICLE, ref.resourceId());
            ArticleAi.CollectionInput collection = collectionQualifier(ref.rangeRef());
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

    static ArticleAi.CollectionInput collectionQualifier(String range) {
        if (range == null || !range.startsWith(COLLECTION_PREFIX)) {
            return null;
        }
        String[] parts = range.substring(COLLECTION_PREFIX.length()).split(":", -1);
        if (parts.length != 2) {
            throw new IllegalArgumentException("Invalid collection qualification");
        }
        long version = Long.parseLong(parts[1]);
        if (!parts[1].equals(Long.toString(version))) {
            throw new IllegalArgumentException("Invalid collection member version");
        }
        return new ArticleAi.CollectionInput(parts[0], version);
    }

    private static AccessDeniedException unavailable() {
        return new AccessDeniedException("AI source unavailable");
    }
}
