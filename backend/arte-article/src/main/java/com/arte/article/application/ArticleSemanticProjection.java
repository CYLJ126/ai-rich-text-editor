package com.arte.article.application;

import com.arte.article.application.ArticleDocumentCodec.Document;
import com.arte.article.application.ArticleReadData.RevisionData;
import com.arte.article.application.TiptapJsonParser.Chunk;
import com.arte.article.contract.ArticleWriting.Target;
import com.arte.article.infrastructure.ArticleSemanticStore.Cleanup;
import com.arte.article.infrastructure.ArticleSemanticStore.Work;
import com.arte.article.spi.ArticleEmbeddingPort;
import com.arte.article.spi.ArticleSemanticIndex;
import com.arte.article.spi.ArticleSemanticIndex.*;
import com.arte.core.utils.ContentDigests;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Scheduler;
import reactor.core.scheduler.Schedulers;

import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Optional;

/**
 * 文章语义投影
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/13 17:40 ✾
 */
public final class ArticleSemanticProjection {

    /**
     * 由应用数据库领取、维护和发布语义投影的可查询版本。
     *
     * @author CYLJ126 ≧◔◡◔≦
     * @since 2026/11/21 10:57 ✾
     */
    public interface ReactiveState {
        Mono<List<Work>> due(Instant now);
        Mono<Work> claim(Work work, Instant now);
        Mono<WorkRevision> revision(Work work);
        Mono<Boolean> renew(Work work, Instant now);
        Mono<Boolean> publish(Work work, String model, Instant now, boolean textOnly);
        Mono<Void> retry(Work work, Instant now);
        Mono<List<Cleanup>> pendingCleanup(String model);
        Mono<Void> cleaned(Cleanup work, String model);
    }

    /**
     * 从同一只读快照读取的正式修订及其规范正文。
     *
     * @author CYLJ126 ≧◔◡◔≦
     * @since 2026/11/21 10:57 ✾
     */
    public record WorkRevision(long number, Document document) {
    }

    private static final Logger LOG = LoggerFactory.getLogger(ArticleSemanticProjection.class);
    private static final String INPUT_VERSION = "article-bge-input-v2";
    private static final int TOKEN_LIMIT = 512;
    private static final int BATCH = 32;
    private static final int MAX_HEADING_CODE_POINTS = 256;
    private final TiptapJsonParser parser = new TiptapJsonParser();
    private final ArticleEmbeddingPort embedding;
    private final ArticleSemanticIndex index;
    private final Clock clock;
    private final Model model;
    private final ReactiveState reactiveState;
    private final boolean contextualBm25;

    private record Input(Chunk chunk, int from, int to, String text, String digest) {
    }

    public ArticleSemanticProjection(ArticleEmbeddingPort embedding, ArticleSemanticIndex index, Clock clock, ReactiveState reactiveState) {
        this(embedding, index, clock, reactiveState, false);
    }

    public ArticleSemanticProjection(ArticleEmbeddingPort embedding, ArticleSemanticIndex index, Clock clock,
                                     ReactiveState reactiveState, boolean contextualBm25) {
        this.embedding = embedding;
        this.index = index;
        this.clock = clock;
        this.reactiveState = java.util.Objects.requireNonNull(reactiveState);
        this.contextualBm25 = contextualBm25;
        int dimension = embedding == null ? 0 : embedding.dimension();
        String modelVersion = embedding == null ? "full-text" : embedding.modelVersion();
        this.model = new Model(ContentDigests.key(modelVersion, Integer.toString(dimension),
                TiptapJsonParser.VERSION, TiptapJsonParser.Limits.defaults().toString(), INPUT_VERSION,
                ArticleSemanticIndex.SCHEMA_VERSION), dimension);
    }

    Model model() {
        return model;
    }

    Model versionModel() {
        return new Model(ContentDigests.key(model.key(), contextualBm25
                ? "article-chat-contextual-bm25-v1" : "article-chat-retained-version-v1"), model.dimension());
    }

    /** 将单个旧修订或同步草稿写入与最新正式稿分离的版本索引。 */
    Mono<Void> writeVersion(PassageScope scope, Document document, Scheduler scheduler) {
        var model = versionModel();
        var work = new Work(scope.target(), scope.version(), scope.fence(), 0);
        return Mono.fromCallable(() -> {
            var selected = chunks(scope.target(), document).stream().flatMap(chunk -> inputs(chunk).stream())
                    .limit(513).toList();
            if (selected.size() > 512) throw new IllegalArgumentException("Article version exceeds passage limit");
            return selected;
        }).subscribeOn(scheduler).flatMapMany(Flux::fromIterable).buffer(BATCH).concatMap(batch ->
                Mono.fromCallable(() -> batch.stream().map(input -> new Vector(passageId(work, input), vector(input.text()))).toList())
                        .subscribeOn(scheduler).flatMap(vectors ->
                                index.putReactive(model, work.target(), work.version(), work.fence(), scope.revision(),
                                        batch.stream().map(input -> passage(work, input, contextualBm25)).toList())
                                        .then(index.putVectorsReactive(model, vectors))), 1).then();
    }

    Mono<Void> pruneVersion(PassageScope scope, String modelKey) {
        return index.pruneReactive(new Model(modelKey, model.dimension()), scope.target(), scope.version(), scope.fence());
    }

    public boolean semanticAvailable() {
        return embedding != null;
    }

    float[] queryVector(String keyword) {
        String text = "为这个句子生成表示以用于检索相关文章：" + keyword;
        return vector(text);
    }

    List<Chunk> chunks(Target target, RevisionData revision) {
        return chunks(target, new Document(revision.view().document().canonicalJson(), revision.digest(), revision.plainText()));
    }

    List<Chunk> chunks(Target target, Document document) {
        return parser.parse(target, document);
    }

    @Scheduled(fixedDelay = 3000, scheduler = "articleSemanticScheduler")
    public Mono<Void> scheduledPoll() {
        return Mono.defer(() -> reactiveState.due(clock.instant())).flatMapMany(Flux::fromIterable)
                .concatMap(work -> reactiveState.claim(work, clock.instant()).flatMap(this::projectReactive), 1).then()
                .thenMany(Flux.defer(() -> reactiveState.pendingCleanup(model.key()).flatMapMany(Flux::fromIterable)))
                .concatMap(this::cleanupReactive, 1).then();
    }

    private Mono<Void> projectReactive(Work work) {
        return reactiveState.revision(work).publishOn(Schedulers.boundedElastic()).flatMap(revision -> {
            var inputs = parser.parse(work.target(), revision.document()).stream().flatMap(chunk -> inputs(chunk).stream()).toList();
            var batches = new ArrayList<List<Input>>();
            for (int offset = 0; offset < inputs.size(); offset += BATCH) {
                batches.add(inputs.subList(offset, Math.min(offset + BATCH, inputs.size())));
            }
            return Flux.fromIterable(batches).concatMap(batch -> reactiveState.renew(work, clock.instant())
                            .flatMap(held -> held ? index.putReactive(model, work.target(), work.version(), work.fence(),
                                            revision.number(), batch.stream().map(input -> passage(work, input)).toList()).thenReturn(true) : Mono.just(false)), 1)
                    .all(Boolean::booleanValue).flatMap(held -> {
                        if (!held || embedding == null || batches.isEmpty()) return Mono.just(held);
                        return reactiveState.publish(work, model.key(), clock.instant(), true).flatMap(published -> !published
                                ? Mono.just(false)
                                : Flux.fromIterable(batches).concatMap(batch -> writeVectorsReactive(work, batch), 1).all(Boolean::booleanValue));
                    });
        }).defaultIfEmpty(true).filter(Boolean::booleanValue)
                .flatMap(ignored -> reactiveState.renew(work, clock.instant())).filter(Boolean::booleanValue)
                .flatMap(ignored -> reactiveState.publish(work, model.key(), clock.instant(), false)).then()
                .onErrorResume(RuntimeException.class, failure -> {
                    LOG.warn("Article vector projection failed for {} (attempt {}, {})",
                            work.target().articleId(), work.attempts(), failure.getClass().getSimpleName());
                    return reactiveState.retry(work, clock.instant());
                });
    }

    private Mono<Boolean> writeVectorsReactive(Work work, List<Input> batch) {
        return reactiveState.renew(work, clock.instant()).filter(Boolean::booleanValue)
                .flatMap(ignored -> index.existingReactive(model, work.target(), batch.stream().map(Input::digest).distinct().toList()).map(HashMap::new))
                .flatMap(vectors -> Flux.fromIterable(batch).concatMap(input -> {
                    var existing = vectors.get(input.digest());
                    if (existing != null) return Mono.just(Optional.of(new Vector(passageId(work, input), existing)));
                    return reactiveState.renew(work, clock.instant()).filter(Boolean::booleanValue)
                            .flatMap(held -> Mono.fromCallable(() -> vector(input.text())).subscribeOn(Schedulers.boundedElastic()))
                            .doOnNext(value -> vectors.put(input.digest(), value))
                            .map(value -> Optional.of(new Vector(passageId(work, input), value))).defaultIfEmpty(Optional.empty());
                }, 1).takeUntil(Optional::isEmpty).filter(Optional::isPresent).map(Optional::orElseThrow).collectList())
                .filter(updates -> updates.size() == batch.size())
                .flatMap(updates -> reactiveState.renew(work, clock.instant()).filter(Boolean::booleanValue)
                        .flatMap(held -> index.putVectorsReactive(model, updates).thenReturn(true))).defaultIfEmpty(false);
    }

    private Mono<Void> cleanupReactive(Cleanup work) {
        return Mono.defer(() -> index.pruneReactive(model, work.target(), work.version(), work.fence())).then(Mono.defer(() -> reactiveState.cleaned(work, model.key())))
                .onErrorResume(RuntimeException.class, failure -> {
                    LOG.warn("Article vector cleanup failed for {} ({})", work.target().articleId(), failure.getClass().getSimpleName());
                    return Mono.empty();
                });
    }

    private static String passageId(Work work, Input input) {
        return ContentDigests.key(work.target().articleId(), Long.toString(work.version()),
                Long.toString(work.fence()), input.chunk().id(), Integer.toString(input.from()));
    }

    private static Passage passage(Work work, Input input) {
        return passage(work, input, false);
    }

    private static Passage passage(Work work, Input input, boolean contextual) {
        Chunk chunk = input.chunk();
        List<Heading> headingPath = chunk.headings().stream()
                .map(heading -> new Heading(heading.nodeId(), heading.level(), headingTitle(heading.title()))).toList();
        String part = chunk.text().substring(input.from(), input.to());
        String overlap = input.from() == 0 ? chunk.overlap() : tail(chunk.text(), input.from());
        // The overlap lets adjacent passages match short phrases that cross a split.
        String content = contextual ? prefix(chunk.context(), overlap + part) : overlap + part;
        return new Passage(passageId(work, input), chunk.id(), chunk.ordinal(), chunk.kind().name(), headingPath,
                sourceRanges(chunk, input.from(), input.to()), input.from(), input.to(), input.digest(), content);
    }

    private List<Input> inputs(Chunk chunk) {
        String text = chunk.text();
        List<Input> inputs = new ArrayList<>();
        if (embedding == null) {
            add(inputs, chunk, 0, text.length(), text);
            return inputs;
        }
        split(inputs, chunk, 0, text.length());
        return inputs;
    }

    private void split(List<Input> inputs, Chunk chunk, int from, int to) {
        String text = chunk.text();
        String part = text.substring(from, to);
        if (part.isBlank()) return;
        String overlap = from == 0 ? chunk.overlap() : tail(text, from);
        String context = chunk.context();
        String rendered = prefix(context, prefix(overlap, part));
        if (embedding.tokenCount(rendered) <= TOKEN_LIMIT) {
            add(inputs, chunk, from, to, rendered);
            return;
        }
        if (embedding.tokenCount(part) <= TOKEN_LIMIT) {
            String contextual = prefix(context, part);
            add(inputs, chunk, from, to, embedding.tokenCount(contextual) <= TOKEN_LIMIT ? contextual : part);
            return;
        }
        int middle = (from + to) >>> 1;
        if (Character.isLowSurrogate(text.charAt(middle))) middle--;
        if (middle <= from) throw new IllegalStateException("A single character exceeds the model input limit");
        int boundary = text.lastIndexOf('\n', middle - 1);
        if (boundary > from + (middle - from) / 2) middle = boundary + 1;
        split(inputs, chunk, from, middle);
        split(inputs, chunk, middle, to);
    }

    private static String tail(String text, int end) {
        int start = Math.max(0, end - 32);
        if (Character.isLowSurrogate(text.charAt(start))) start--;
        return text.substring(start, end);
    }

    private static String prefix(String context, String text) {
        return context.isEmpty() ? text : context + "\n" + text;
    }

    private static void add(List<Input> inputs, Chunk chunk, int from, int to, String text) {
        inputs.add(new Input(chunk, from, to, text, ContentDigests.sha256(text)));
    }

    private static List<SourceRange> sourceRanges(Chunk chunk, int from, int to) {
        List<SourceRange> ranges = new ArrayList<>();
        for (TiptapJsonParser.SourceRange source : chunk.sources()) {
            int start = Math.max(source.textStart(), from);
            int end = Math.min(source.textEnd(), to);
            if (start >= end) continue;
            Integer sourceStart = source.sourceStart();
            ranges.add(new SourceRange(source.nodeId(), source.attribute(),
                    sourceStart == null ? null : sourceStart + start - source.textStart(),
                    sourceStart == null ? null : sourceStart + end - source.textStart(),
                    start - from, end - from));
        }
        return ranges;
    }

    private static String headingTitle(String title) {
        if (title.length() <= MAX_HEADING_CODE_POINTS) return title;
        int codePoints = title.length() > MAX_HEADING_CODE_POINTS * 2 ? MAX_HEADING_CODE_POINTS
                : Math.min(MAX_HEADING_CODE_POINTS, title.codePointCount(0, title.length()));
        return title.substring(0, title.offsetByCodePoints(0, codePoints));
    }

    private float[] vector(String text) {
        if (embedding.tokenCount(text) > TOKEN_LIMIT)
            throw new IllegalArgumentException("BGE input exceeds token limit");
        float[] values = embedding.embed(text);
        if (values == null || values.length != model.dimension())
            throw new IllegalStateException("Invalid embedding dimension");
        double squaredNorm = 0;
        for (float value : values) {
            if (!Float.isFinite(value)) throw new IllegalStateException("Non-finite embedding");
            squaredNorm += (double) value * value;
        }
        if (squaredNorm == 0) throw new IllegalStateException("Zero embedding");
        return values;
    }
}
