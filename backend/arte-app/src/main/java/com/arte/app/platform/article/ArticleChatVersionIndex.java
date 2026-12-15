package com.arte.app.platform.article;

import com.arte.ai.application.support.AdmissionException;
import com.arte.ai.common.execution.ExecutionContext;
import com.arte.ai.pojo.context.ResourceSelection;
import com.arte.ai.serialization.CanonicalJson;
import com.arte.app.platform.persistence.PlatformJson;
import com.arte.article.application.ArticleAiContextAdapter;
import com.arte.article.application.ArticleDocumentCodec.Document;
import com.arte.article.application.ArticlePassageRetrieval;
import com.arte.article.contract.ArticleWriting.Target;
import com.arte.article.spi.ArticleSemanticIndex.PassageScope;
import com.arte.core.enums.ResultCodeEnum;
import com.arte.core.pojo.platform.Scope;
import com.arte.core.pojo.reference.ResourceVersionRef;
import com.arte.core.utils.ContentDigests;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;

/** 保留版本的独立语义投影。原稿、同步草稿和有效租约均由 MySQL 核对。 */
@Service
@ConditionalOnProperty(name = {"arte.ai.enabled", "arte.article.writing.enabled", "arte.article.search.chat.enabled",
        "arte.article.search.chat.version-enabled", "arte.article.search.elasticsearch.enabled",
        "arte.article.search.semantic.enabled"}, havingValue = "true")
public final class ArticleChatVersionIndex {
    private final DatabaseClient db;
    private final PlatformJson json;
    private final R2dbcArticleSourceAuthorization sources;
    private final ArticlePassageRetrieval retrieval;
    private final Duration ttl;

    public ArticleChatVersionIndex(DatabaseClient db, PlatformJson json, R2dbcArticleSourceAuthorization sources,
                                   ArticlePassageRetrieval retrieval,
                                   @Value("${arte.article.search.chat.version-ttl:PT30M}") Duration ttl) {
        if (ttl.compareTo(Duration.ofMinutes(5)) < 0 || ttl.compareTo(Duration.ofHours(24)) > 0) {
            throw new IllegalArgumentException("Invalid retained article index TTL");
        }
        this.db = db;
        this.json = json;
        this.sources = sources;
        this.retrieval = retrieval;
        this.ttl = ttl;
    }

    record Entry(Scope scope, ResourceVersionRef source, String draftOwner, String model) {
    }

    record Work(String key, Entry entry, String state, long fence, Instant expiresAt) {
        PassageScope indexScope() {
            return new PassageScope(new Target(entry.scope(), key), ArticleAiContextAdapter.fixedVersion(entry.source().version()), 1, fence);
        }
    }

    public record Status(String state, Instant expiresAt) {
    }

    public Mono<Status> status(ResourceSelection selection, boolean retry, ExecutionContext context) {
        return authorized(selection, context).flatMap(entry -> ensure(entry, retry)).map(work -> new Status(work.state(), work.expiresAt()));
    }

    Mono<List<ResourceVersionRef>> find(ResourceSelection selection, String question, int topK, ExecutionContext context) {
        return ready(selection, context).flatMap(work -> search(work, question, topK, null)
                .delayUntil(refs -> recheck(selection, work, context)));
    }

    Mono<Work> ready(ResourceSelection selection, ExecutionContext context) {
        return authorized(selection, context).flatMap(entry -> ensure(entry, false)).flatMap(work -> {
            if (!work.state().equals("DONE") || !Instant.now().isBefore(work.expiresAt())) {
                return Mono.error(new AdmissionException(ResultCodeEnum.AI_ARTICLE_INDEX_NOT_READY));
            }
            return Mono.just(work);
        });
    }

    Mono<List<ResourceVersionRef>> search(Work work, String question, int topK, String chapter) {
        return document(work.entry()).flatMap(body ->
                retrieval.findRetainedVersion(work.indexScope(), body, work.entry().source(), question, topK, chapter));
    }

    Mono<Void> recheck(ResourceSelection selection, Work work, ExecutionContext context) {
        return authorized(selection, context).filter(entry -> entry.equals(work.entry()))
                .switchIfEmpty(Mono.error(unavailable())).then(load(work.key()))
                .filter(current -> current.fence() == work.fence() && current.state().equals("DONE")
                        && Instant.now().isBefore(current.expiresAt()))
                .switchIfEmpty(Mono.error(unavailable())).then();
    }

    private Mono<Entry> authorized(ResourceSelection input, ExecutionContext context) {
        var auth = context.authorization();
        String subject = input.draftId() == null ? "" : auth.principal().subjectId();
        var selection = new ResourceSelection("article", input.resourceId(), input.version(), input.draftId(),
                input.draftRevision(), null, null);
        return sources.pin(selection, context).map(source -> new Entry(new Scope(auth.tenantId(), auth.workspaceId()),
                source, subject, retrieval.retainedVersionModelKey()));
    }

    private Mono<Work> ensure(Entry entry, boolean retry) {
        String key = CanonicalJson.digest(entry);
        var insert = db.sql("""
                INSERT INTO arte_article_chat_version_index(index_key,scope_data,state,fence,expires_at)
                VALUES (:key,:entry,'PENDING',0,:expiry)
                ON DUPLICATE KEY UPDATE index_key=index_key
                """).bind("key", key).bind("entry", json.write(entry)).bind("expiry", local(Instant.now().plus(ttl)))
                .fetch().rowsUpdated().then(load(key));
        return load(key).switchIfEmpty(insert).flatMap(work -> {
            if (!retry || !work.state().equals("FAILED")) return Mono.just(work);
            return db.sql("""
                    UPDATE arte_article_chat_version_index SET state='PENDING',expires_at=:expiry
                    WHERE index_key=:key AND state='FAILED' AND fence=:fence
                    """).bind("key", key).bind("fence", work.fence()).bind("expiry", local(Instant.now().plus(ttl)))
                    .fetch().rowsUpdated().then(load(key));
        });
    }

    private Mono<Work> load(String key) {
        return db.sql("""
                SELECT index_key,scope_data,state,fence,expires_at FROM arte_article_chat_version_index WHERE index_key=:key
                """).bind("key", key).map((row, metadata) -> work(row)).one();
    }

    private Work work(io.r2dbc.spi.Row row) {
        return new Work(row.get("index_key", String.class), json.read(row.get("scope_data", String.class), Entry.class),
                row.get("state", String.class), row.get("fence", Long.class), row.get("expires_at", LocalDateTime.class).toInstant(ZoneOffset.UTC));
    }

    @Scheduled(fixedDelay = 3000, scheduler = "articleSemanticScheduler")
    public Mono<Void> poll() {
        return Mono.defer(() -> db.sql("""
                SELECT index_key,scope_data,state,fence,expires_at FROM arte_article_chat_version_index
                WHERE (state='PENDING' OR (state='RUNNING' AND lease_until <= UTC_TIMESTAMP(6)))
                  AND JSON_UNQUOTE(JSON_EXTRACT(scope_data,'$.model')) = :model
                ORDER BY expires_at,index_key LIMIT 2
                """).bind("model", retrieval.retainedVersionModelKey()).map((row, meta) -> work(row)).all()
                .concatMap(this::build, 1).then(cleanExpired()));
    }

    private Mono<Void> build(Work candidate) {
        if (!Instant.now().isBefore(candidate.expiresAt())) return expire(candidate);
        return db.sql("""
                UPDATE arte_article_chat_version_index SET state='RUNNING',fence=fence+1,lease_until=:lease
                WHERE index_key=:key AND fence=:fence
                  AND (state='PENDING' OR (state='RUNNING' AND lease_until <= UTC_TIMESTAMP(6)))
                """).bind("lease", local(Instant.now().plusSeconds(180))).bind("key", candidate.key()).bind("fence", candidate.fence())
                .fetch().rowsUpdated().filter(updated -> updated == 1).flatMap(updated -> {
                    var owned = new Work(candidate.key(), candidate.entry(), "RUNNING", candidate.fence() + 1, candidate.expiresAt());
                    return Mono.defer(() -> owned.entry().model().equals(retrieval.retainedVersionModelKey())
                                    ? document(owned.entry()) : Mono.error(unavailable()))
                            .flatMap(body -> retrieval.writeRetainedVersion(owned.indexScope(), body))
                            .then(document(owned.entry())).then(finish(owned, "DONE"))
                            .timeout(Duration.ofSeconds(150))
                            .onErrorResume(error -> finish(owned, "FAILED"));
                });
    }

    private Mono<Void> finish(Work work, String state) {
        return db.sql("""
                UPDATE arte_article_chat_version_index SET state=:state,lease_until=NULL
                WHERE index_key=:key AND fence=:fence AND state='RUNNING'
                """).bind("state", state).bind("key", work.key()).bind("fence", work.fence()).fetch().rowsUpdated().then();
    }

    private Mono<Void> cleanExpired() {
        return db.sql("""
                SELECT index_key,scope_data,state,fence,expires_at FROM arte_article_chat_version_index
                WHERE expires_at <= UTC_TIMESTAMP(6) AND (state <> 'RUNNING' OR lease_until <= UTC_TIMESTAMP(6))
                ORDER BY expires_at LIMIT 4
                """).map((row, metadata) -> work(row)).all().concatMap(this::expire, 1).then();
    }

    private Mono<Void> expire(Work work) {
        return db.sql("""
                UPDATE arte_article_chat_version_index SET state='EXPIRED'
                WHERE index_key=:key AND fence=:fence AND expires_at <= UTC_TIMESTAMP(6)
                  AND (state <> 'RUNNING' OR lease_until <= UTC_TIMESTAMP(6))
                """).bind("key", work.key()).bind("fence", work.fence()).fetch().rowsUpdated().filter(updated -> updated == 1)
                .flatMap(updated -> {
                    var scope = work.indexScope();
                    return retrieval.pruneRetainedVersion(new PassageScope(scope.target(), scope.revision(), 2, 0), work.entry().model())
                            .then(db.sql("""
                                    DELETE FROM arte_article_chat_version_index WHERE index_key=:key AND state='EXPIRED' AND fence=:fence
                                    """).bind("key", work.key()).bind("fence", work.fence()).fetch().rowsUpdated()).then();
                }).onErrorResume(ignored -> Mono.empty());
    }

    private Mono<Document> document(Entry entry) {
        var source = entry.source();
        boolean draft = source.draftId() != null;
        String sql = draft ? """
                SELECT r.canonical_json FROM arte_article_draft r
                JOIN arte_article_document d ON d.tenant_id=r.tenant_id AND d.workspace_id=r.workspace_id AND d.id=r.article_id
                WHERE r.tenant_id=:tenant AND r.workspace_id=:space AND r.article_id=:article AND r.id=:draft
                  AND r.subject_id=:subject AND r.state='EDITING' AND d.state='ACTIVE'
                  AND r.base_revision=:version AND r.draft_revision=:draftVersion AND r.digest=:digest
                """ : """
                SELECT r.canonical_json FROM arte_article_revision r
                JOIN arte_article_document d ON d.tenant_id=r.tenant_id AND d.workspace_id=r.workspace_id AND d.id=r.article_id
                WHERE r.tenant_id=:tenant AND r.workspace_id=:space AND r.article_id=:article AND d.state='ACTIVE'
                  AND r.revision_no=:version AND r.content_digest=:digest
                """;
        var query = db.sql(sql).bind("tenant", entry.scope().tenantId()).bind("space", entry.scope().workspaceId())
                .bind("article", source.resourceId()).bind("version", ArticleAiContextAdapter.fixedVersion(source.version()))
                .bind("digest", source.contentDigest());
        if (draft) query = query.bind("draft", source.draftId()).bind("subject", entry.draftOwner()).bind("draftVersion", source.draftRevision());
        return query.mapValue(String.class).one().publishOn(Schedulers.boundedElastic())
                .filter(canonical -> ContentDigests.sha256(canonical).equals(source.contentDigest()))
                .map(canonical -> new Document(canonical, source.contentDigest(), "")).switchIfEmpty(Mono.error(unavailable()));
    }

    private static LocalDateTime local(Instant instant) {
        return instant.atOffset(ZoneOffset.UTC).toLocalDateTime();
    }

    private static AccessDeniedException unavailable() {
        return new AccessDeniedException("Article version unavailable");
    }
}
