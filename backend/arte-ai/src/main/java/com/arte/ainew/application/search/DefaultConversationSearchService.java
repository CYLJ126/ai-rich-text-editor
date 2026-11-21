package com.arte.ainew.application.search;

import com.arte.ainew.api.conversation.ConversationSearchService;
import com.arte.ainew.common.execution.ExecutionContext;
import com.arte.ainew.common.execution.ExecutionOwners;
import com.arte.ainew.common.search.SearchCursor;
import com.arte.ainew.common.search.SearchFailure;
import com.arte.ainew.common.search.SearchPreview;
import com.arte.ainew.config.NewAiSearchProperties;
import com.arte.ainew.pojo.search.SearchSession;
import com.arte.ainew.serialization.CanonicalJson;
import com.arte.ainew.spi.search.ConversationSearchIndex;
import com.arte.ainew.spi.search.ConversationSearchReads;
import com.arte.ainew.spi.search.ConversationSearchSessions;
import com.arte.core.pojo.platform.ExecutionOwner;
import org.apache.commons.text.StringEscapeUtils;
import org.springframework.security.access.AccessDeniedException;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Scheduler;

import java.time.Clock;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;
import java.util.function.Supplier;

import static com.arte.ainew.pojo.search.ConversationSearch.*;

/**
 * Redis 只协调 PIT 和活动期限；游标自身携带扫描边界，重试不消费共享分页位置。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/10/17 07:25 ✾
 */
public final class DefaultConversationSearchService implements ConversationSearchService {

    private final ConversationSearchIndex searchIndex;
    private final ConversationSearchSessions searchSessions;
    private final ConversationSearchReads searchReads;
    private final SearchReadAuthorization authorization;
    private final NewAiSearchProperties properties;
    private final Scheduler scheduler;
    private final Scheduler cleanup;
    private final Clock clock;

    public DefaultConversationSearchService(ConversationSearchIndex searchIndex, ConversationSearchSessions searchSessions, ConversationSearchReads searchReads,
                                            SearchReadAuthorization authorization, NewAiSearchProperties properties, Scheduler scheduler, Scheduler cleanup, Clock clock) {
        this.searchIndex = searchIndex;
        this.searchSessions = searchSessions;
        this.searchReads = searchReads;
        this.authorization = authorization;
        this.properties = properties;
        this.scheduler = scheduler;
        this.cleanup = cleanup;
        this.clock = clock;
    }

    private final class Operation {
        final long deadline = System.nanoTime() + properties.limits().requestTimeout().toNanos();
        final AtomicBoolean cancelled = new AtomicBoolean();
        volatile SearchSession lease;
        volatile ConversationSearchIndex.Pit latest;
        volatile String newId;
        long baseNano;

        Duration remaining() {
            long ns = deadline - System.nanoTime();
            if (cancelled.get() || ns <= 0) throw new SearchFailure(SearchFailure.Code.DEPENDENCY_UNAVAILABLE);
            return Duration.ofNanos(ns);
        }

        long serverNow() {
            return lease.serverNow() + Math.max(0, (System.nanoTime() - baseNano) / 1_000_000);
        }

        Duration retention() {
            long remaining = lease.hardExpiresAt() - serverNow();
            long wanted = properties.session().idleTimeout().toMillis() + properties.limits().requestTimeout().toMillis() + properties.session().redisTimeout().toMillis() * 2;
            long ms = Math.min(remaining, wanted);
            if (ms <= 1) throw new SearchFailure(SearchFailure.Code.SEARCH_EXPIRED);
            return Duration.ofMillis(ms);
        }

        Mono<Void> remember(ExecutionOwner owner, ConversationSearchIndex.Pit pit, long expires) {
            return Mono.defer(() -> {
                if (latest != null && !latest.generation().equals(pit.generation())) {
                    return closePit(pit).then(Mono.error(new SearchFailure(SearchFailure.Code.INCOMPLETE_RESPONSE)));
                }
                latest = pit;
                return searchSessions.pit(owner, lease, pit, expires, remaining())
                        .switchIfEmpty(Mono.error(() -> new SearchFailure(SearchFailure.Code.INCOMPLETE_RESPONSE)))
                        .doOnNext(updated -> {
                            lease = updated;
                            baseNano = System.nanoTime();
                        }).then();
            });
        }
    }

    private <T> Mono<T> execute(Function<Operation, Mono<T>> work) {
        return Mono.defer(() -> {
            if (!properties.enabled() || !properties.queryEnabled())
                return Mono.error(new SearchFailure(SearchFailure.Code.SEARCH_NOT_ENABLED));
            var op = new Operation();
            return Mono.defer(() -> work.apply(op))
                    .doOnCancel(() -> op.cancelled.set(true))
                    .timeout(properties.limits().requestTimeout())
                    .onErrorMap(failure -> !(failure instanceof SearchFailure || failure instanceof AccessDeniedException
                                    || failure instanceof com.arte.ainew.application.support.AdmissionException
                                    || failure instanceof IllegalArgumentException),
                            failure -> new SearchFailure(SearchFailure.Code.DEPENDENCY_UNAVAILABLE, failure));
        });
    }

    private static <T> Mono<T> database(Operation op, Supplier<Mono<T>> work) {
        return Mono.defer(() -> {
            op.remaining();
            return work.get().doOnSuccess(ignored -> op.remaining());
        });
    }

    private Mono<Void> require(Operation op, ExecutionContext context, boolean content) {
        return Mono.defer(() -> authorization.require(context, content, op.remaining()));
    }

    @Override
    public Mono<Page> search(Query query, ExecutionContext context) {
        return execute(op -> {
            if (query.size() > properties.limits().maxPageSize())
                throw new IllegalArgumentException("Search page exceeds configured limit");
            var owner = ExecutionOwners.from(context);
            return Mono.usingWhen(Mono.just(op),
                    current -> require(current, context, true)
                            .then(Mono.defer(() -> openCursor(current, owner, query)))
                            .flatMap(cursor -> scan(current, owner, query, new CandidateScan(cursor))
                                    .flatMap(scan -> require(current, context, true)
                                            .then(database(current, () -> searchReads.visible(owner, scan.visibleHits, scheduler)))
                                            .map(visible -> finishPage(current, query, scan, visible))))
                            .flatMap(page -> searchSessions.complete(owner, current.lease, current.remaining())
                                    .switchIfEmpty(Mono.error(() -> new SearchFailure(SearchFailure.Code.INCOMPLETE_RESPONSE)))
                                    .thenReturn(page)),
                    current -> Mono.empty(),
                    (current, failure) -> cleanUp(current, owner, failure),
                    current -> cleanUp(current, owner, null));
        });
    }

    private Mono<SearchCursor.Page> openCursor(Operation op, ExecutionOwner owner, Query query) {
        String hash = CanonicalJson.sha256(CanonicalJson.encode(Map.of(
                "owner", SearchCursor.owner(owner), "query", query.query(), "groups", query.groupIds(), "size", query.size())));
        if (query.cursor() == null) {
            op.newId = UUID.randomUUID().toString();
            return searchSessions.reserve(owner, op.newId, hash, query.size(), properties.index().rulesVersion(), op.remaining())
                    .switchIfEmpty(Mono.error(() -> new SearchFailure(SearchFailure.Code.INCOMPLETE_RESPONSE)))
                    .flatMap(reserved -> {
                        op.lease = reserved;
                        op.baseNano = System.nanoTime();
                        var retention = op.retention();
                        long expires = op.serverNow() + retention.toMillis();
                        return searchIndex.open(retention)
                                .doOnDiscard(ConversationSearchIndex.Pit.class, pit -> closePit(pit).subscribe())
                                .switchIfEmpty(Mono.error(() -> new SearchFailure(SearchFailure.Code.DEPENDENCY_UNAVAILABLE)))
                                .flatMap(pit -> op.remember(owner, pit, expires))
                                .then(Mono.fromSupplier(() -> new SearchCursor.Page(op.lease.id(), op.lease.rulesVersion(),
                                        Direction.FIRST, List.of(), false)));
                    });
        }
        var hint = SearchCursor.peek(query.cursor());
        return searchSessions.acquire(owner, hint.session(), hash, query.size(), op.remaining())
                .switchIfEmpty(Mono.error(() -> new SearchFailure(SearchFailure.Code.INCOMPLETE_RESPONSE)))
                .map(acquired -> {
                    op.lease = acquired;
                    op.baseNano = System.nanoTime();
                    op.latest = acquired.pit();
                    var cursor = SearchCursor.verify(query.cursor(), acquired.secret(), SearchCursor.Page.class);
                    if (!cursor.rules().equals(acquired.rulesVersion()))
                        throw new SearchFailure(SearchFailure.Code.INVALID_CURSOR);
                    if (!acquired.rulesVersion().equals(properties.index().rulesVersion()))
                        throw new SearchFailure(SearchFailure.Code.SEARCH_EXPIRED);
                    return cursor;
                });
    }

    /**
     * 本次请求的顺序扫描边界与已核验候选。
     *
     * @author CYLJ126 ≧◔◡◔≦
     * @since 2026/11/19 13:00 ✾
     */
    private static final class CandidateScan {
        final SearchCursor.Page cursor;
        final List<ConversationSearchIndex.Hit> visibleHits = new ArrayList<>();
        final Set<String> seen = new HashSet<>();
        List<Object> boundary, first, last;
        int examined, requests;
        boolean ended;

        CandidateScan(SearchCursor.Page cursor) {
            this.cursor = cursor;
            this.boundary = cursor.after();
        }

        void accept(ConversationSearchIndex.Batch batch, Map<String, ConversationSearchReads.Visible> allowed,
                    int take, int wanted) {
            requests++;
            int consumed = 0;
            for (var hit : batch.hits()) {
                if (!seen.add(hit.entryKey())) throw new SearchFailure(SearchFailure.Code.INCOMPLETE_RESPONSE);
                if (first == null) first = hit.sort();
                last = boundary = hit.sort();
                examined++;
                consumed++;
                if (allowed.containsKey(hit.entryKey())) visibleHits.add(hit);
                if (visibleHits.size() == wanted) break;
            }
            ended = consumed == batch.hits().size() && consumed < take;
        }
    }

    private Mono<CandidateScan> scan(Operation op, ExecutionOwner owner, Query query, CandidateScan scan) {
        return Mono.defer(() -> {
            if (scan.ended || scan.visibleHits.size() >= query.size() || scan.examined >= properties.limits().candidateBudget()
                    || scan.requests >= properties.limits().maxEsRequests()) return Mono.just(scan);
            op.remaining();
            var keepAlive = op.retention();
            long expires = op.serverNow() + keepAlive.toMillis();
            int take = Math.min(properties.limits().maxPageSize(), properties.limits().candidateBudget() - scan.examined);
            var direction = scan.cursor.direction() == Direction.FIRST ? Direction.FORWARD : scan.cursor.direction();
            return searchIndex.read(new ConversationSearchIndex.Read(owner, query.query(), query.groupIds(), op.latest,
                            direction, scan.boundary, take, keepAlive))
                    .switchIfEmpty(Mono.error(() -> new SearchFailure(SearchFailure.Code.INCOMPLETE_RESPONSE)))
                    .flatMap(batch -> op.remember(owner, batch.pit(), expires).then(Mono.defer(() -> {
                        if (batch.hits().size() > take) throw new SearchFailure(SearchFailure.Code.INCOMPLETE_RESPONSE);
                        return database(op, () -> searchReads.visible(owner, batch.hits(), scheduler))
                                .doOnNext(allowed -> scan.accept(batch, allowed, take, query.size()));
                    })))
                    .then(scan(op, owner, query, scan));
        });
    }

    private Page finishPage(Operation op, Query query, CandidateScan scan, Map<String, ConversationSearchReads.Visible> current) {
        var items = new ArrayList<Item>();
        for (var hit : scan.visibleHits) {
            var allowed = current.get(hit.entryKey());
            if (allowed != null) items.add(item(hit, allowed));
        }
        var cursor = scan.cursor;
        boolean ended = scan.ended;
        boolean reverse = cursor.direction() == Direction.BACKWARD;
        if (reverse) Collections.reverse(items);
        List<Object> consumedStart = scan.first == null ? cursor.after() : scan.first;
        List<Object> consumedEnd = scan.last == null ? cursor.after() : scan.last;
        String same = ended ? null : token(op, reverse ? Direction.BACKWARD : Direction.FORWARD, consumedEnd, true);
        String opposite = cursor.opposite()
                ? token(op, reverse ? Direction.FORWARD : Direction.BACKWARD, scan.first == null && ended ? List.of() : consumedStart, true)
                : null;
        String previous = reverse ? same : opposite, next = reverse ? opposite : same;
        String start = token(op, Direction.FIRST, List.of(), false);
        boolean partial = !ended && items.size() < query.size();
        return new Page(op.lease.id(), List.copyOf(items), previous, next, start, ended ? EndReason.END : null, partial, null);
    }

    private String token(Operation op, Direction direction, List<Object> after, boolean opposite) {
        return SearchCursor.sign(new SearchCursor.Page(op.lease.id(), op.lease.rulesVersion(), direction, after, opposite), op.lease.secret());
    }

    private Item item(ConversationSearchIndex.Hit hit, ConversationSearchReads.Visible current) {
        Kind kind = "TITLE".equals(hit.source().get("recordKind")) ? Kind.TITLE : Kind.MESSAGE;
        var fragments = hit.highlights().getOrDefault(kind == Kind.TITLE ? "title" : "body", List.of());
        String encoded = fragments.isEmpty() ? StringEscapeUtils.escapeHtml4(current.fallbackText()) : fragments.getFirst();
        var preview = SearchPreview.fromEncodedHighlight(encoded, properties.limits().previewMaxChars());
        return new Item(hit.entryKey(), (String) hit.source().get("conversationId"), current.title(), kind, preview, kind == Kind.MESSAGE,
                current.turnId(), current.messageId(), current.invocationId(), current.candidateOrdinal(), current.partial(), current.candidate());
    }

    @Override
    public Mono<Void> close(String id, ExecutionContext context) {
        return execute(op -> require(op, context, false)
                .then(Mono.defer(() -> searchSessions.close(ExecutionOwners.from(context), id, op.remaining())))
                .flatMap(closed -> closePit(closed.pit())));
    }

    @Override
    public Mono<AroundPage> queryTurnsAround(AroundQuery query, ExecutionContext context) {
        return execute(op -> require(op, context, false)
                .then(Mono.defer(() -> searchSessions.historySigningKey(op.remaining())))
                .switchIfEmpty(Mono.error(() -> new SearchFailure(SearchFailure.Code.DEPENDENCY_UNAVAILABLE)))
                .flatMap(signing -> queryAround(op, query, context, signing)));
    }

    private Mono<AroundPage> queryAround(Operation op, AroundQuery query, ExecutionContext context, String signing) {
        var owner = ExecutionOwners.from(context);
        var history = query.historyCursor() == null ? null
                : SearchCursor.verify(query.historyCursor(), signing, SearchCursor.History.class);
        ConversationSearchReads.Around request;
        if (history == null) {
            request = new ConversationSearchReads.Around(query.conversationId(), query.turnId(), query.expectedVersion(),
                    query.size(), false, null);
        } else {
            if (!SearchCursor.owner(owner).equals(history.owner()) || !query.conversationId().equals(history.conversation())
                    || query.size() != history.size() || history.direction() == Direction.FIRST
                    || history.sequence() < 1 || history.version() < 0)
                throw new SearchFailure(SearchFailure.Code.INVALID_CURSOR);
            if (history.expiresAt() <= clock.millis()) throw new SearchFailure(SearchFailure.Code.SEARCH_EXPIRED);
            request = new ConversationSearchReads.Around(query.conversationId(), history.turn(), history.version(), query.size(),
                    history.direction() == Direction.BACKWARD, history.sequence());
        }
        return database(op, () -> searchReads.around(owner, request, scheduler))
                .flatMap(confirmed -> require(op, context, false)
                        .then(database(op, () -> searchReads.requireConversation(owner, request.conversationId(), request.version(), scheduler)))
                        .then(Mono.fromSupplier(() -> {
                    long expires = history == null ? clock.millis() + properties.session().maxLifetime().toMillis() : history.expiresAt();
                    var first = confirmed.turns().isEmpty() ? null : confirmed.turns().getFirst();
                    var last = confirmed.turns().isEmpty() ? null : confirmed.turns().getLast();
                    String earlier = confirmed.hasEarlier() && first != null
                            ? history(owner, query, confirmed.version(), Direction.BACKWARD, first, expires, signing) : null;
                    String later = confirmed.hasLater() && last != null
                            ? history(owner, query, confirmed.version(), Direction.FORWARD, last, expires, signing) : null;
                    return new AroundPage(confirmed.version(), confirmed.turns(), earlier, later);
                })));
    }

    private String history(ExecutionOwner owner, AroundQuery query, long version, Direction direction, com.arte.ainew.pojo.conversation.Turn turn, long expires, String key) {
        return SearchCursor.sign(new SearchCursor.History(SearchCursor.owner(owner), query.conversationId(), version, query.size(), direction, turn.sequence(), turn.turnId(), expires), key);
    }

    private Mono<Void> closePit(ConversationSearchIndex.Pit pit) {
        if (pit == null) return Mono.empty();
        return cleanup(Mono.defer(() -> searchIndex.close(pit)).timeout(properties.session().redisTimeout()));
    }

    private Mono<Void> cleanUp(Operation op, ExecutionOwner owner, Throwable failure) {
        return Mono.defer(() -> {
            Duration timeout = properties.session().redisTimeout();
            if (op.newId != null) {
                return cleanup(searchSessions.cancelReservation(owner, op.newId, timeout)
                        .flatMap(previous -> previous.pit() != null && !previous.pit().equals(op.latest)
                                ? closePit(previous.pit()) : Mono.empty()))
                        .then(closePit(op.latest));
            }
            var lease = op.lease;
            if (lease == null) return Mono.empty();
            if (failure instanceof SearchFailure expired && expired.code() == SearchFailure.Code.SEARCH_EXPIRED)
                return cleanup(searchSessions.close(owner, lease.id(), timeout).flatMap(closed -> closePit(closed.pit())));
            return cleanup(searchSessions.release(owner, lease, timeout));
        }).subscribeOn(cleanup);
    }

    private Mono<Void> cleanup(Mono<Void> work) {
        return work.onErrorResume(failure -> {
            System.getLogger(getClass().getName()).log(System.Logger.Level.WARNING,
                    "Search resource cleanup failed: {0}", failure.getClass().getSimpleName());
            return Mono.empty();
        });
    }
}
