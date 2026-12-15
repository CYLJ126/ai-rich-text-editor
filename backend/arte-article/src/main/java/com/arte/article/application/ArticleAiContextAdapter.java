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
import com.arte.article.contract.ArticleSearch;
import com.arte.article.contract.ArticleWriting.Target;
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
import reactor.core.publisher.Flux;

import java.util.List;
import java.util.Objects;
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
    private static final String SEARCH_PREFIX = "@search:";
    private static final String SEARCH_CONTEXT_PREFIX = "@search-context:";
    private static final int MAX_SEARCH_PASSAGE = 600;
    private static final int SHORT_SEARCH_PASSAGE = 180;
    private static final int CONTEXT_PER_SIDE = 112;

    private final ReactiveSources reactiveSources;
    private final ChatPassages chatPassages;

    private static final Object PREPARED_ARTICLE = new Object();

    private record PreparedArticle(Scope scope, ExecutionContext context, List<ResourceVersionRef> references, String canonical) {
    }

    static <T> Mono<T> withPreparedArticle(Scope scope, ExecutionContext context, ResourceVersionRef target,
                                           ResourceVersionRef before, ResourceVersionRef after, String canonical, Mono<T> work) {
        if (target == null || target.draftId() != null || canonical == null) return work;
        var references = Stream.of(target, before, after).filter(Objects::nonNull).toList();
        return work.contextWrite(values -> values.put(PREPARED_ARTICLE, new PreparedArticle(scope, context, references, canonical)));
    }

    /** 正文只供同一次准备中的精确引用复用，资料端口仍须核对当前读取权限和正文摘要。 */
    public static Mono<String> preparedCanonical(Scope scope, ResourceVersionRef ref, ExecutionContext context) {
        return Mono.deferContextual(values -> {
            PreparedArticle prepared = values.getOrDefault(PREPARED_ARTICLE, null);
            return prepared != null && prepared.scope().equals(scope) && prepared.context().equals(context)
                    && prepared.references().contains(ref) ? Mono.just(prepared.canonical()) : Mono.empty();
        });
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

        default Mono<List<String>> contents(List<ResourceVersionRef> refs, ExecutionContext context) {
            return Flux.fromIterable(refs).concatMap(ref -> content(ref, context)).collectList();
        }

        default Mono<String> admissionContent(ResourceVersionRef ref, ExecutionContext context) {
            return check(List.of(ref), Purpose.ADMISSION, context).then(Mono.defer(() -> content(ref, context)));
        }

        Mono<Void> check(List<ResourceVersionRef> refs, Purpose purpose, ExecutionContext context);

        Mono<Void> requireInReactiveTransaction(List<ResourceVersionRef> refs, Purpose purpose, ExecutionContext context);

        Mono<Void> requireCurrentTarget(ArticleAi.Submit request, ResourceVersionRef target, ExecutionContext context);

        Mono<Void> requireCanvasTarget(ArticleCanvasAi.TargetRef target, ArticleCanvasAi.DraftRef draft, String turnId,
                                      ArticleCanvasAiStore.Work lease, ExecutionContext context);
    }

    public ArticleAiContextAdapter(ReactiveSources source) {
        this(source, null);
    }

    public ArticleAiContextAdapter(ReactiveSources source, ChatPassages chatPassages) {
        this.reactiveSources = java.util.Objects.requireNonNull(source);
        this.chatPassages = chatPassages;
    }

    public interface ChatPassages {
        String DISCOVER = "@retrieve-v1";
        String TRIAL_SELECTION = "@trial-fixed-v1";
        String AUTO_SELECTION = "@auto-classified-v1";
        String SUPPLEMENT = "@retrieve-plus-v1";
        String RETAINED_VERSION = "@retrieve-version-v1";
        Mono<List<ResourceVersionRef>> find(ResourceSelection selection, String question, ExecutionContext context);
    }

    @Override
    public boolean discoversMaterials(ResourceSelection selection) {
        return ChatPassages.DISCOVER.equals(selection.rangeRef()) || ChatPassages.TRIAL_SELECTION.equals(selection.rangeRef())
                || ChatPassages.AUTO_SELECTION.equals(selection.rangeRef()) || ChatPassages.RETAINED_VERSION.equals(selection.rangeRef())
                || mayOmitDiscovery(selection);
    }

    @Override
    public boolean mayOmitDiscovery(ResourceSelection selection) {
        return ChatPassages.SUPPLEMENT.equals(selection.rangeRef());
    }

    public static List<ResourceVersionRef> supplementalEvidence(String canonical, List<ResourceSelection> required,
                                                               List<ResourceVersionRef> candidates, int limit) {
        return ArticleChatSupplement.uncovered(canonical, required, candidates, limit);
    }

    @Override
    public Mono<List<ResourceVersionRef>> discover(ResourceSelection selection, String question, ExecutionContext context) {
        if (!discoversMaterials(selection) || chatPassages == null || selection.reference() != null
                || selection.draftId() != null && !ChatPassages.RETAINED_VERSION.equals(selection.rangeRef())
                && !ChatPassages.TRIAL_SELECTION.equals(selection.rangeRef())) {
            return Mono.error(unavailable());
        }
        return chatPassages.find(selection, question, context);
    }

    @Override
    public String resourceType() {
        return ARTICLE.value();
    }

    @Override
    public MaterialFit materialFit(ResourceVersionRef reference) {
        String range = reference.rangeRef();
        if (range == null || !range.startsWith(ArticleChatMarkdown.PREFIX)) return MaterialFit.LEGACY;
        return range.startsWith(ArticleChatMarkdown.PREFIX + "before:") || range.startsWith(ArticleChatMarkdown.PREFIX + "after:")
                || range.startsWith(ArticleChatMarkdown.PREFIX + "evidence:")
                ? MaterialFit.OPTIONAL_COMPLETE : MaterialFit.REQUIRED_COMPLETE;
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
     * A search reference pins a bounded passage in its original workspace and revision.
     */
    public static ResourceVersionRef searchPassage(ArticleSearch.Match hit, String canonical, String digest) {
        var pinned = pinSearchPassage(hit, canonical, digest, false);
        return pinned == null ? null : pinned.reference();
    }

    public record PinnedPassage(ResourceVersionRef reference, String evidence, String input) {
    }

    /**
     * Retain the ranked evidence separately from bounded context read from the same revision.
     */
    public static PinnedPassage pinSearchPassage(ArticleSearch.Match hit, String canonical, String digest, boolean withContext) {
        var passage = hit.rankedPassage();
        if (passage == null) return null;
        Scope scope = hit.article().scope();
        if (scope.tenantId().contains(":") || scope.workspaceId().contains(":")) throw unavailable();
        var target = new Target(scope, hit.article().articleId());
        var chunks = searchChunks(canonical, digest, target);
        var chunk = searchChunk(chunks, passage.chunkId());
        String text = chunk.text();
        int from = passage.from();
        int to = Math.min(passage.to(), from + MAX_SEARCH_PASSAGE);
        if (to < text.length() && Character.isLowSurrogate(text.charAt(to))) to--;
        String evidence = searchSlice(text, from, to);
        String input = withContext ? expandSearchPassage(chunks, chunk, from, to, evidence) : evidence;
        String prefix = input.equals(evidence) ? SEARCH_PREFIX : SEARCH_CONTEXT_PREFIX;
        String qualified = prefix + scope.tenantId() + ":" + scope.workspaceId() + ":" + range(passage.chunkId(), from, to);
        var reference = new ResourceVersionRef(ARTICLE.value(), hit.article().articleId(), Long.toString(hit.article().revisionNo()),
                null, qualified, digest);
        return new PinnedPassage(reference, evidence, input);
    }

    public static Scope searchScope(ResourceVersionRef ref) {
        if (ref.rangeRef() == null
                || !(ref.rangeRef().startsWith(SEARCH_PREFIX) || ref.rangeRef().startsWith(SEARCH_CONTEXT_PREFIX)))
            return null;
        String[] fields = ref.rangeRef().split(":", -1);
        if (fields.length != 6 || ref.draftId() != null) throw unavailable();
        return new Scope(fields[1], fields[2]);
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
        if (selection.credential() != null || selection.rangeRef() != null
                && selection.rangeRef().startsWith(ArticleChatMarkdown.PREFIX + "trial-evidence:")) {
            return Mono.error(unavailable());
        }
        return reactiveSources.pin(selection, context);
    }

    @Override
    public Mono<ContextSnapshot.Fragment> resolve(ResourceVersionRef ref, ContextBudget budget, ExecutionContext context) {
        return reactiveSources.content(ref, context).map(excerpt -> fragment(ref, excerpt));
    }

    @Override
    public Mono<List<ContextSnapshot.Fragment>> resolveBatch(List<ResourceVersionRef> refs, ContextBudget budget, ExecutionContext context) {
        return reactiveSources.contents(refs, context).map(texts -> {
            if (texts.size() != refs.size()) throw unavailable();
            return java.util.stream.IntStream.range(0, refs.size()).mapToObj(i -> fragment(refs.get(i), texts.get(i))).toList();
        });
    }

    @Override
    public Mono<ContextSnapshot.Fragment> resolveForAdmission(ResourceVersionRef ref, ContextBudget budget, ExecutionContext context) {
        return reactiveSources.admissionContent(ref, context).map(excerpt -> fragment(ref, excerpt));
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
        return fixedText(ref, canonical, null);
    }

    public static boolean selectsSavedSummary(ResourceVersionRef ref) {
        return ArticleChatMarkdown.SUMMARY.equals(ref.rangeRef()) || ArticleChatMarkdown.OVERVIEW.equals(ref.rangeRef());
    }

    public static boolean selectsEvidence(ResourceVersionRef ref) {
        return ref.rangeRef() != null && (ref.rangeRef().startsWith(ArticleChatMarkdown.PREFIX + "evidence:")
                || ref.rangeRef().startsWith(ArticleChatMarkdown.PREFIX + "trial-evidence:"));
    }

    public static ResourceVersionRef requiredEvidence(ResourceVersionRef ref) {
        String prefix = ArticleChatMarkdown.PREFIX + "evidence:";
        if (!selectsEvidence(ref) || !ref.rangeRef().startsWith(prefix)) throw unavailable();
        return new ResourceVersionRef(ref.resourceType(), ref.resourceId(), ref.version(), ref.draftId(),
                ArticleChatMarkdown.PREFIX + "trial-evidence:" + ref.rangeRef().substring(prefix.length()), ref.contentDigest(),
                ref.draftRevision());
    }

    public static List<String> fixedEvidence(List<ResourceVersionRef> refs, String canonical) {
        String digest = ContentDigests.sha256(canonical);
        if (refs.stream().anyMatch(ref -> !selectsEvidence(ref) || !digest.equals(ref.contentDigest()))) throw unavailable();
        return ArticleChatMarkdown.renderEvidence(canonical, refs.stream().map(ResourceVersionRef::rangeRef).toList());
    }

    public static String fixedText(ResourceVersionRef ref, String canonical, String savedSummary) {
        if (ref.contentDigest() == null || !ref.contentDigest().equals(ContentDigests.sha256(canonical))) {
            throw unavailable();
        }
        String range = ref.rangeRef();
        if (range != null && range.startsWith(ArticleChatMarkdown.PREFIX)) {
            String markdown = ArticleChatMarkdown.render(canonical, range, savedSummary);
            if (markdown.isBlank()) throw unavailable();
            return markdown;
        }
        Scope source = searchScope(ref);
        String text = source != null ? searchText(ref, canonical, source)
                : range == null || collectionQualifier(range) != null ? canonical : rangeText(canonical, range);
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

    private static String searchText(ResourceVersionRef ref, String canonical, Scope source) {
        String[] parts = ref.rangeRef().split(":", -1);
        int from = Integer.parseInt(parts[4]);
        int to = Integer.parseInt(parts[5]);
        var target = new Target(source, ref.resourceId());
        var chunks = searchChunks(canonical, ref.contentDigest(), target);
        var chunk = searchChunk(chunks, parts[3]);
        String evidence = searchSlice(chunk.text(), from, to);
        return ref.rangeRef().startsWith(SEARCH_CONTEXT_PREFIX)
                ? expandSearchPassage(chunks, chunk, from, to, evidence) : evidence;
    }

    private static String searchSlice(String text, int from, int to) {
        if (from < 0 || to <= from || to > text.length() || (long) to - from > MAX_SEARCH_PASSAGE
                || Character.isLowSurrogate(text.charAt(from))
                || to < text.length() && Character.isLowSurrogate(text.charAt(to))) throw unavailable();
        return text.substring(from, to);
    }

    private static List<TiptapJsonParser.Chunk> searchChunks(String canonical, String digest, Target target) {
        return new TiptapJsonParser().parse(target, new ArticleDocumentCodec.Document(canonical, digest, ""));
    }

    private static TiptapJsonParser.Chunk searchChunk(List<TiptapJsonParser.Chunk> chunks, String chunkId) {
        return chunks.stream().filter(chunk -> chunk.id().equals(chunkId)).findFirst()
                .orElseThrow(ArticleAiContextAdapter::unavailable);
    }

    private static String expandSearchPassage(List<TiptapJsonParser.Chunk> chunks, TiptapJsonParser.Chunk chunk,
                                              int from, int to, String evidence) {
        if (evidence.length() >= SHORT_SEARCH_PASSAGE) return evidence;
        String before = from > 0 ? chunk.text().substring(0, from) : neighbor(chunks, chunk, -1);
        String after = to < chunk.text().length() ? chunk.text().substring(to) : neighbor(chunks, chunk, 1);
        int left = Math.max(0, before.length() - CONTEXT_PER_SIDE);
        if (left < before.length() && Character.isLowSurrogate(before.charAt(left))) left++;
        int right = Math.min(CONTEXT_PER_SIDE, after.length());
        if (right < after.length() && Character.isLowSurrogate(after.charAt(right))) right--;
        String prefix = before.substring(left);
        String suffix = after.substring(0, right);
        return (prefix.isBlank() ? "" : prefix + (from > 0 ? "" : "\n"))
                + evidence + (suffix.isBlank() ? "" : (to < chunk.text().length() ? "" : "\n") + suffix);
    }

    private static String neighbor(List<TiptapJsonParser.Chunk> chunks, TiptapJsonParser.Chunk chunk, int direction) {
        int index = chunk.ordinal() + direction;
        if (index < 0 || index >= chunks.size()) return "";
        var neighbor = chunks.get(index);
        return neighbor.kind() == chunk.kind() && neighbor.headings().equals(chunk.headings()) ? neighbor.text() : "";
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
