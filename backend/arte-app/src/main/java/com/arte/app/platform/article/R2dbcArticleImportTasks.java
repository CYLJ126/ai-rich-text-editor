package com.arte.app.platform.article;

import com.arte.app.platform.identity.R2dbcRbacIdentityService.CurrentActor;
import com.arte.app.platform.identity.R2dbcRbacIdentityService;
import com.arte.app.platform.persistence.PlatformJson;
import com.arte.app.platform.persistence.R2dbcPublicTransactionRunner;
import com.arte.article.application.ArticleDocumentCodec;
import com.arte.article.application.ArticleMarkdownArchive.FileReview;
import com.arte.article.application.ArticleMarkdownArchive.IssueKind;
import com.arte.article.application.ArticleMarkdownArchive;
import com.arte.article.contract.ArticleFailure;
import com.arte.article.spi.ArticleImportTempStore;
import com.arte.core.exception.platform.PlatformException;
import com.arte.core.pojo.platform.Principal;
import com.arte.core.pojo.platform.Scope;
import com.arte.core.spi.platform.PublicTransactionRunner;
import com.arte.core.utils.ContentDigests;
import com.arte.core.utils.platform.PlatformChecks;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.dao.DataAccessException;
import org.springframework.r2dbc.connection.R2dbcTransactionManager;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.Callable;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BiFunction;
import java.util.function.Function;
import java.util.function.Supplier;

import static com.arte.app.platform.article.ArticleImportTask.*;
import static com.arte.app.platform.article.R2dbcArticleImportTaskStore.conflict;
import static com.arte.article.contract.ArticleErrorCode.*;

/**
 * 协调批量 Markdown 导入的上传、校验、提交、接管与临时文件清理。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/12/16 18:39 ✾
 */
@Service
@ConditionalOnProperty(name = {"arte.article.writing.enabled", "arte.article.distributed-import.enabled"}, havingValue = "true")
class R2dbcArticleImportTasks {
    private static final Logger LOG = LoggerFactory.getLogger(R2dbcArticleImportTasks.class);
    private static final Duration HEARTBEAT = Duration.ofSeconds(15);
    private static final Duration UPLOAD_TIMEOUT = Duration.ofMinutes(15);
    private static final Duration COMMIT_TIMEOUT = Duration.ofSeconds(60);

    private final R2dbcArticleImportTaskStore store;
    private final PublicTransactionRunner tx;
    private final PublicTransactionRunner commitTx;
    private final R2dbcRbacIdentityService identities;
    private final R2dbcArticleRevisionCommands commands;
    private final ArticleImportTempStore objects;
    private final ArticleImportFiles files;
    private final PlatformJson json;
    private final Semaphore uploadSlots = new Semaphore(2);
    private final Semaphore previewSlots = new Semaphore(4);
    private final boolean accepting;
    private String orphanCursor;
    private MeterRegistry metrics;
    private final AtomicLong cleanupCount = new AtomicLong();
    private final AtomicLong oldestCleanup = new AtomicLong();
    private final AtomicLong liveArtifacts = new AtomicLong();

    R2dbcArticleImportTasks(DatabaseClient db, PublicTransactionRunner tx, R2dbcTransactionManager manager,
                           R2dbcRbacIdentityService identities,
                           R2dbcArticleRevisionCommands commands, ArticleImportTempStore objects,
                           ArticleDocumentCodec codec, PlatformJson json,
                           @Value("${arte.article.distributed-import.accepting:true}") boolean accepting,
                           @Value("${arte.article.writing.organization-enabled:true}") boolean folders,
                           @Value("${arte.article.distributed-import.work-directory:${java.io.tmpdir}/arte-article-import-tasks}") String directory) {
        this.store = new R2dbcArticleImportTaskStore(db, tx, json);
        this.tx = tx;
        this.commitTx = new R2dbcPublicTransactionRunner(manager, (int) COMMIT_TIMEOUT.toSeconds());
        this.identities = identities;
        this.commands = commands;
        this.objects = objects;
        this.files = new ArticleImportFiles(Path.of(directory), codec, json, folders);
        this.json = json;
        this.accepting = accepting;
    }

    @Autowired
    void configureMetrics(ObjectProvider<MeterRegistry> registries) {
        metrics = registries.getIfUnique();
        if (metrics == null) {
            return;
        }
        metrics.gauge("article.import.cleanup.pending", cleanupCount);
        metrics.gauge("article.import.cleanup.oldest.seconds", oldestCleanup);
        metrics.gauge("article.import.artifacts.live", liveArtifacts);
    }

    /** 持久化的任务及其是否来自同一请求的幂等回放。 */
    record Created(View task, boolean replay) {}

    Mono<Created> create(Authentication auth, Create input, String key) {
        if (input.scope() == null) {
            return Mono.error(new IllegalArgumentException("Import scope is required"));
        }
        if (input.size() < 1 || input.size() > ArticleMarkdownArchive.MAX_UPLOAD_BYTES) {
            return Mono.error(ArticleFailure.withReason(LIMIT_EXCEEDED, "导入文件大小必须在 1 字节至 256 MiB 之间。"));
        }
        PlatformChecks.id(key, "Idempotency-Key");
        String name = input.fileName() == null ? "" : input.fileName().strip();
        if (name.length() > 255 || name.isEmpty() || name.chars().anyMatch(Character::isISOControl)) {
            return Mono.error(new IllegalArgumentException("Invalid file name"));
        }
        String folder = input.targetFolderId();
        if (folder != null) {
            PlatformChecks.id(folder, "targetFolderId");
        }
        Create request = new Create(input.scope(), folder, name, input.size());
        String keyHash = hash(key);
        String requestHash = hash(json.write(Arrays.asList(folder, name, input.size())));
        // 账号行串行化同一用户的创建。计数在取得账号及目标空间的写锁后读取。
        return tx.required(() -> identities.requireCurrentActor(auth).flatMap(actor ->
                commands.requireImportTaskAccess(principal(actor), request.scope(), folder, null)
                        .then(Mono.defer(() -> store.byKey(owner(actor), request.scope(), keyHash)))
                        .flatMap(row -> row.requestHash().equals(requestHash) ? Mono.just(new Created(row.view(), true))
                                : Mono.error(new ArticleFailure(IDEMPOTENCY_CONFLICT)))
                        .switchIfEmpty(Mono.defer(() -> {
                            if (!accepting) {
                                return Mono.error(new ArticleFailure(CAPABILITY_NOT_READY));
                            }
                            return store.activeCount(owner(actor), request.scope()).flatMap(count -> count >= 2
                                    ? Mono.error(ArticleFailure.withReason(VERSION_CONFLICT, "当前空间已有 2 个导入任务，请等待或取消其中一个。"))
                                    : store.insert(owner(actor), request, keyHash, requestHash).map(row -> new Created(row.view(), false)));
                        })))).doOnNext(created -> {
            if (!created.replay()) {
                LOG.info("已创建 Markdown 导入任务, taskId={}, sourceBytes={}", created.task().id(), created.task().size());
            }
        });
    }

    Mono<Page> list(Authentication auth, Scope scope, String cursor, State state, int size) {
        if (size < 1 || size > 25) {
            return Mono.error(new IllegalArgumentException("Invalid page size"));
        }
        return tx.required(() -> identities.requireCurrentActor(auth).flatMap(actor ->
                commands.requireImportTaskRead(principal(actor), scope)
                        .then(Mono.defer(() -> cursor == null ? Mono.just(Optional.<Row>empty())
                                : owned(actor, cursor, false).filter(row -> row.scope().equals(scope))
                                        .switchIfEmpty(notFound()).map(Optional::of)))
                        .flatMapMany(position -> store.list(owner(actor), scope, position.orElse(null), state, size + 1))
                        .collectList().map(rows -> new Page(rows.stream().limit(size).map(Row::view).toList(),
                                rows.size() > size ? rows.get(size - 1).id() : null, accepting))));
    }

    Mono<View> get(Authentication auth, String id) {
        return visible(auth, id).map(Row::view);
    }

    Mono<Review> review(Authentication auth, String id, int offset, int size, IssueKind kind) {
        if (offset < 0 || size < 1 || size > 10) {
            return Mono.error(new IllegalArgumentException("Invalid review page"));
        }
        return visible(auth, id).flatMap(row -> {
            if (row.state() != State.PREVIEW_READY) {
                return conflict();
            }
            return slot(previewSlots, () -> inArea(2L * ArticleImportFiles.REVIEW_LIMIT, area ->
                    artifact(row, row.review(), Kind.REVIEW)
                            .flatMap(file -> download(area, file, "review.json.gz"))
                            .flatMap(path -> io(area, () -> files.details(path)))
                            .map(details -> {
                                List<FileReview> matching = details.reviews().stream().filter(item -> kind == null
                                        || item.issues().stream().anyMatch(issue -> issue.kind() == kind)).toList();
                                List<FileReview> page = matching.stream().skip(offset).limit(size).map(item -> kind == null ? item
                                        : new FileReview(item.path(), item.attachmentReferences(), item.repairedCount(),
                                        item.compatibilityCount(), item.blockingCount(),
                                        item.issues().stream().filter(issue -> issue.kind() == kind).toList())).toList();
                                return new Review(page, details.warnings(), offset + size < matching.size() ? offset + size : null);
                            })));
        }).onErrorMap(IOException.class, failure -> new ArticleFailure(AUTHORITY_UNAVAILABLE));
    }

    Mono<View> upload(Authentication auth, String id, InputStream source, long contentLength) {
        return slot(uploadSlots, () -> tx.required(() -> locked(auth, id, (actor, row) ->
                commands.requireImportTaskAccess(principal(actor), row.scope(), row.folder(), null).then(Mono.defer(() -> {
                    if (row.source() != null) {
                        return Mono.just(row);
                    }
                    if (contentLength >= 0 && row.size() != contentLength) {
                        return Mono.error(ArticleFailure.withReason(INVALID_DOCUMENT, "ZIP 大小与任务登记不一致。"));
                    }
                    return store.startUpload(row);
                })))).flatMap(row -> {
                    if (row.state() != State.UPLOADING) {
                        return Mono.just(row.view());
                    }
                    return measure("upload", inArea(2L * ArticleMarkdownArchive.MAX_UPLOAD_BYTES, area -> withLease(row,
                            io(area, () -> ArticleImportFiles.receive(source, area, row.size()))
                                    .onErrorResume(failure -> resetIncompleteUpload(row).onErrorComplete()
                                            .then(Mono.error(failure)))
                                    .flatMap(file -> put(row, area, Kind.SOURCE, file.path(), file.size(), file.sha256()))
                                    .flatMap(file -> download(area, file, "source-check.zip").then(publishSource(row, file, false)))))
                            .timeout(UPLOAD_TIMEOUT))
                            .then(Mono.defer(() -> get(auth, row.id())));
                })).onErrorMap(EOFException.class, failure ->
                        ArticleFailure.withReason(INVALID_DOCUMENT, "ZIP 上传未完成，请重新选择文件。"))
                .onErrorMap(failure -> failure instanceof IOException || failure instanceof TimeoutException,
                        failure -> new ArticleFailure(AUTHORITY_UNAVAILABLE));
    }

    Mono<View> confirm(Authentication auth, String id, Confirm request) {
        if (request.mode() == null || request.planSha256() == null || !request.planSha256().matches("[a-f0-9]{64}")) {
            return Mono.error(new IllegalArgumentException("Invalid import plan"));
        }
        return tx.required(() -> locked(auth, id, (actor, row) ->
                commands.requireImportTaskRead(principal(actor), row.scope()).then(Mono.defer(() -> {
                    Preview preview = row.preview();
                    if (preview == null || preview.planVersion() != request.planVersion()
                            || !preview.planSha256().equals(request.planSha256())) {
                        return conflict();
                    }
                    if (row.mode() != null) {
                        return row.mode() == request.mode() ? Mono.just(row.view()) : conflict();
                    }
                    if (row.state() != State.PREVIEW_READY) {
                        return conflict();
                    }
                    if (preview.allowedModes().isEmpty()) {
                        return Mono.error(new ArticleFailure(MARKDOWN_IMPORT_BLOCKED));
                    }
                    if (!preview.allowedModes().contains(request.mode())) {
                        return Mono.error(new ArticleFailure(MARKDOWN_IMPORT_COMPATIBILITY_REQUIRED));
                    }
                    return commands.requireImportTaskAccess(principal(actor), row.scope(), row.folder(), preview)
                            .then(identities.currentSecurityEpoch(actor))
                            .flatMap(epoch -> store.confirm(row, request.mode(), epoch)).map(Row::view);
                })))).doOnNext(view -> LOG.info("已受理 Markdown 导入确认, taskId={}, state={}, mode={}, planVersion={}",
                        view.id(), view.state(), request.mode(), request.planVersion()));
    }

    Mono<View> cancel(Authentication auth, String id) {
        return visible(auth, id).flatMap(row -> {
            if (row.state().terminal()) {
                return Mono.just(row.view());
            }
            if (row.state() == State.COMMITTING) {
                return commitInProgress();
            }
            return tx.required(() -> locked(auth, id, (actor, current) -> {
                if (current.state().terminal()) {
                    return Mono.just(current.view());
                }
                if (current.state() == State.COMMITTING) {
                    return commitInProgress();
                }
                return store.cancel(current).map(Row::view);
            })).doOnNext(view -> {
                if (view.state() == State.CANCELLED) {
                    LOG.info("已取消 Markdown 导入任务, taskId={}", view.id());
                }
            });
        });
    }

    private static Mono<View> commitInProgress() {
        return Mono.error(ArticleFailure.withReason(VERSION_CONFLICT, "导入正在提交，完成后可查看结果。"));
    }

    @Scheduled(fixedDelay = 2000)
    Mono<Void> work() {
        return Mono.defer(() -> Flux.range(0, 2).flatMap(ignored -> store.claimWork().flatMap(this::execute), 2).then());
    }

    @Scheduled(fixedDelay = 5000)
    Mono<Void> recoverUploads() {
        return Mono.defer(() -> store.claimInterruptedUpload().flatMap(row -> {
            count("article.import.takeover", "upload");
            return withLease(row, store.interruptedSource(row).flatMap(file -> io(() -> objects.exists(file.key()))
                                .flatMap(exists -> exists ? inArea(2L * ArticleMarkdownArchive.MAX_UPLOAD_BYTES, area ->
                                        download(area, file, "source.zip").then(publishSource(row, file, true)))
                                        : store.pastWriteWindow(file).flatMap(past -> past ? resetIncompleteUpload(row)
                                                : store.postponeUploadRecovery(row, 30)))
                                .thenReturn(true))
                        .switchIfEmpty(Mono.defer(() -> resetIncompleteUpload(row).thenReturn(false))))
                        .then().onErrorResume(failure -> {
                            logFailure(row, "recover upload", failure);
                            if (failure instanceof ArticleFailure bad && bad.code() == INVALID_DOCUMENT) {
                                return store.workFailed(row, false, "SOURCE_INTEGRITY_FAILED", bad.getMessage()).onErrorComplete();
                            }
                            return store.postponeUploadRecovery(row, 30).onErrorComplete();
                        }).then();
        }));
    }

    private Mono<Void> publishSource(Row row, Artifact file, boolean recovered) {
        return store.publishSource(row, file).doOnSuccess(ignored ->
                LOG.info("Markdown 导入源文件已封存, taskId={}, leaseEpoch={}, sourceBytes={}, recovered={}",
                        row.id(), row.epoch(), file.size(), recovered));
    }

    private Mono<Void> resetIncompleteUpload(Row row) {
        return store.uploadIncomplete(row).doOnSuccess(ignored ->
                LOG.info("Markdown 导入任务等待重新上传, taskId={}, leaseEpoch={}", row.id(), row.epoch()));
    }

    @Scheduled(fixedDelay = 5000)
    Mono<Void> cleanup() {
        return Mono.defer(() -> store.expire().then(store.claimCleanup().flatMap(row ->
                store.deletable(row).concatMap(file -> remove(file).thenReturn(true).onErrorResume(failure -> {
                    logFailure(row, "cleanup", failure);
                    return Mono.just(false);
                }), 1).reduce(true, (all, deleted) -> all && deleted)
                        .flatMap(all -> store.finishCleanup(row, !all))))
                .thenMany(store.abandoned().concatMap(file -> remove(file).onErrorResume(failure -> {
                    LOG.warn("Article import old artifact cleanup failed task={} type={}", file.taskId(), failure.getClass().getSimpleName());
                    return Mono.empty();
                }), 1)).then());
    }

    @Scheduled(fixedDelay = 60000)
    Mono<Void> reconcile() {
        return Mono.defer(() -> Mono.whenDelayError(io(() -> {
                    files.sweep();
                    return true;
                }), reconcileObjects(), store.retireResults(), store.backlog().doOnNext(backlog -> {
                    cleanupCount.set(backlog.cleanupCount());
                    oldestCleanup.set(backlog.oldestCleanupSeconds());
                    liveArtifacts.set(backlog.liveArtifacts());
                    if (backlog.oldestCleanupSeconds() > 3600) {
                        LOG.warn("Article import cleanup pending={} oldestSeconds={}", backlog.cleanupCount(), backlog.oldestCleanupSeconds());
                    }
                })));
    }

    private Mono<Void> reconcileObjects() {
        return io(() -> objects.list(orphanCursor)).flatMap(page -> Flux.fromIterable(page.objects())
                .filter(item -> item.key().matches("article-import/v1/[0-9a-f-]{36}/[0-9a-f-]{36}/(source[.]zip|plan[.]pack|review[.]json[.]gz)"))
                .filter(item -> item.createdAt().isBefore(Instant.now().minus(Duration.ofDays(1))))
                .concatMap(item -> store.knownObject(item.key()).filter(known -> !known).flatMap(ignored -> {
                    count("article.import.orphan", "delete");
                    return deleteVerified(item.key()).onErrorResume(failure -> {
                        LOG.warn("Article import orphan cleanup failed type={}", failure.getClass().getSimpleName());
                        return Mono.empty();
                    });
                }), 1)
                .then(Mono.fromRunnable(() -> orphanCursor = page.next() == null || page.next().isBlank() ? null : page.next())));
    }

    private Mono<Void> execute(Row row) {
        boolean scan = row.state() == State.SCANNING;
        String stage = scan ? "scan" : "prepare";
        if (metrics != null) {
            long queueMillis = Math.max(0, Duration.between(utc(row.availableAt()), Instant.now()).toMillis());
            metrics.timer("article.import.queue", "stage", stage).record(Duration.ofMillis(queueMillis));
        }
        int attempt = scan ? row.scans() : row.imports();
        if (attempt > 1) {
            count("article.import.attempt.retry", stage);
        }
        LOG.info("已领取 Markdown 导入阶段, taskId={}, state={}, leaseEpoch={}, attempt={}",
                row.id(), row.state(), row.epoch(), attempt);
        Mono<Void> pipeline = scan ? withLease(row, scan(row)) : runImport(row);
        return measure(stage, pipeline).onErrorResume(failure -> failure(row, failure));
    }

    private <T> Mono<T> measure(String phase, Mono<T> operation) {
        return Mono.defer(() -> {
            if (metrics == null) {
                return operation;
            }
            Timer.Sample sample = Timer.start(metrics);
            return operation.doFinally(signal -> sample.stop(metrics.timer("article.import.stage", "stage", phase,
                    "outcome", signal.name())));
        });
    }

    private void count(String metric, String phase) {
        if (metrics != null) {
            metrics.counter(metric, "stage", phase).increment();
        }
    }

    private Mono<Void> scan(Row row) {
        return inArea(0, area -> artifact(row, row.source(), Kind.SOURCE).flatMap(source ->
                download(area, source, "source.zip").flatMap(path -> io(area, () -> files.scan(path, source.sha256(), area)))
                        .flatMap(scan -> put(row, area, Kind.PLAN, scan.plan(), scan.preview().planSha256())
                                .flatMap(plan -> store.seal(plan).then(put(row, area, Kind.REVIEW, scan.review(), scan.reviewDigest()))
                                        .flatMap(review -> store.seal(review).then(store.publishPreview(row, plan, review, scan.preview()))
                                                .doOnSuccess(ignored -> logPreview(row, scan.preview())))))));
    }

    private static void logPreview(Row row, Preview preview) {
        LOG.info("Markdown 导入预览已生成, taskId={}, planVersion={}, articles={}, attachments={}, compatibleArticles={}, repaired={}, blocking={}",
                row.id(), preview.planVersion(), preview.articleCount(), preview.attachmentCount(),
                preview.compatibleArticleCount(), preview.repairedIssueCount(), preview.blockingIssueCount());
    }

    private Mono<Void> runImport(Row row) {
        return inArea(0, area -> withLease(row, artifact(row, row.source(), Kind.SOURCE)
                        .flatMap(source -> download(area, source, "source.zip").flatMap(original ->
                                artifact(row, row.plan(), Kind.PLAN).flatMap(plan -> {
                                    if (!row.preview().planSha256().equals(plan.sha256())) {
                                        return Mono.error(ArticleImportFiles.invalidPlan());
                                    }
                                    return download(area, plan, "plan.pack")
                                            .flatMap(packed -> io(area, () -> files.prepare(row, original, packed, area, source.sha256())));
                                }))))
                .flatMap(prepared -> measure("commit", store.renew(row).filter(Boolean::booleanValue).switchIfEmpty(conflict())
                        .then(store.committing(row)).flatMap(committing ->
                                commitTx.required(() -> store.lockLease(committing)
                                        .then(identities.requireCurrentExecutionActor(committing.owner()))
                                        .flatMap(actor -> identities.currentSecurityEpoch(actor)
                                                .filter(epoch -> epoch.equals(committing.authorizationEpoch()))
                                                .switchIfEmpty(Mono.error(new AccessDeniedException("Authorization changed")))
                                                .then(Mono.defer(() -> commands.commitImportTask(actor, committing, prepared))))
                                        .flatMap(receipt -> store.succeeded(committing, receipt.value()).thenReturn(receipt.value())))
                                        .timeout(COMMIT_TIMEOUT)
                                        .doOnNext(result -> LOG.info("Markdown 导入已提交, taskId={}, leaseEpoch={}, mode={}, articles={}, folders={}",
                                                committing.id(), committing.epoch(), committing.mode(), result.articles().size(), result.folders().size()))
                                        .then()
                                        .doOnError(ignored -> count("article.import.commit.failure", "commit"))
                                        .onErrorResume(failure -> failure(committing, failure))))));
    }

    private Mono<Void> failure(Row row, Throwable failure) {
        if (failure instanceof ArticleFailure error && error.code() == MARKDOWN_IMPORT_TASK_CONFLICT) {
            return Mono.empty();
        }
        logFailure(row, "execute", failure);
        if (failure instanceof ArticleFailure error) {
            boolean retry = error.code() == AUTHORITY_UNAVAILABLE || error.code() == VERSION_CONFLICT;
            return store.workFailed(row, retry, error.code().name(), error.getMessage()).onErrorComplete();
        }
        if (failure instanceof AccessDeniedException || failure instanceof PlatformException platform
                && isAuthorizationFailure(platform)) {
            return store.workFailed(row, false, "AUTHORIZATION_CHANGED", "导入权限已变化或目标目录已不可用。").onErrorComplete();
        }
        boolean retry = failure instanceof IOException || failure instanceof DataAccessException
                || failure instanceof TimeoutException || failure instanceof PlatformException;
        return store.workFailed(row, retry, "IMPORT_FAILED", retry ? "导入服务暂时不可用，请重新发起导入。"
                : "处理 ZIP 时发生异常，请重新发起导入。").onErrorComplete();
    }

    private static boolean isAuthorizationFailure(PlatformException failure) {
        return switch (failure.getCode()) {
            case AUTHORITY_UNAVAILABLE, VERSION_CONFLICT -> false;
            default -> true;
        };
    }

    private Mono<Artifact> put(Row row, ArticleImportFiles.Area area, Kind kind, Path path, String hash) {
        return io(area, () -> Files.size(path)).flatMap(size -> put(row, area, kind, path, size, hash));
    }

    private Mono<Artifact> put(Row row, ArticleImportFiles.Area area, Kind kind, Path path, long size, String hash) {
        return store.reserve(row, kind, size, hash).flatMap(file ->
                io(area, () -> objects.begin(file.key(), file.deadline())).flatMap(uploadId ->
                        store.registerUpload(row, file, uploadId).flatMap(registered -> io(area, () -> {
                            objects.upload(file.key(), uploadId, file.deadline(), path);
                            if (!objects.exists(file.key())) {
                                throw new IOException("Temporary object is not visible");
                            }
                            return registered;
                        }))));
    }

    private Mono<Path> download(ArticleImportFiles.Area area, Artifact file, String name) {
        return io(area, () -> {
            long limit = switch (file.kind()) {
                case SOURCE -> ArticleMarkdownArchive.MAX_UPLOAD_BYTES;
                case PLAN -> ArticleImportFiles.PLAN_LIMIT;
                case REVIEW -> ArticleImportFiles.REVIEW_LIMIT + 65536L;
            };
            if (file.size() < 1 || file.size() > limit) {
                throw ArticleImportFiles.invalidPlan();
            }
            Path target = area.local(name);
            objects.download(file.key(), target, file.size());
            if (Files.size(target) != file.size() || !ArticleImportFiles.checksum(target).equals(file.sha256())) {
                throw ArticleImportFiles.invalidPlan();
            }
            return target;
        });
    }

    private Mono<Artifact> artifact(Row task, String id, Kind kind) {
        if (id == null) {
            return Mono.error(ArticleImportFiles.invalidPlan());
        }
        return store.artifact(task.id(), id).filter(file -> file.kind() == kind && file.state() == ArtifactState.SEALED)
                .switchIfEmpty(Mono.error(ArticleImportFiles.invalidPlan()));
    }

    private Mono<Void> remove(Artifact file) {
        return io(() -> {
            if (file.state() == ArtifactState.WRITING) {
                objects.abort(file.key(), file.uploadId());
            }
            return true;
        }).then(deleteVerified(file.key())).then(file.state() == ArtifactState.RESERVED || file.state() == ArtifactState.WRITING
                ? store.verifyDeletionLater(file)
                : store.deleted(file).doOnSuccess(ignored ->
                        LOG.info("Markdown 导入临时文件已核验删除, taskId={}, artifactId={}, kind={}",
                                file.taskId(), file.id(), file.kind())));
    }

    private Mono<Void> deleteVerified(String key) {
        return io(() -> {
            objects.delete(key);
            if (objects.exists(key)) {
                throw new IOException("Temporary object remains visible");
            }
            return true;
        }).then();
    }

    private <T> Mono<T> withLease(Row row, Mono<T> action) {
        Mono<T> keepAlive = Flux.interval(HEARTBEAT).concatMap(tick -> store.renew(row).flatMap(renewed ->
                renewed ? Mono.just(true) : conflict())).then(Mono.never());
        return Mono.firstWithSignal(action, keepAlive);
    }

    private <T> Mono<T> inArea(long reserve, Function<ArticleImportFiles.Area, Mono<T>> operation) {
        return Mono.usingWhen(io(() -> reserve == 0 ? files.open() : files.open(reserve))
                        .doOnDiscard(ArticleImportFiles.Area.class, area -> closeArea(area).subscribe()),
                operation, this::closeArea);
    }

    private Mono<Void> closeArea(ArticleImportFiles.Area area) {
        return io(() -> {
            area.close();
            return true;
        }).then().onErrorResume(failure -> {
            LOG.warn("Unable to delete article import work directory, type={}", failure.getClass().getSimpleName());
            return Mono.empty();
        });
    }

    private static <T> Mono<T> slot(Semaphore slots, Supplier<Mono<T>> work) {
        return Mono.defer(() -> {
            if (!slots.tryAcquire()) {
                return Mono.error(ArticleFailure.withReason(AUTHORITY_UNAVAILABLE, "导入服务繁忙，请稍后重试。"));
            }
            return Mono.defer(work).doFinally(signal -> slots.release());
        });
    }

    private static <T> Mono<T> io(Callable<T> operation) {
        return Mono.fromCallable(operation).subscribeOn(Schedulers.boundedElastic());
    }

    private static <T> Mono<T> io(ArticleImportFiles.Area area, Callable<T> operation) {
        return io(() -> area.use(operation));
    }

    private Mono<Row> visible(Authentication auth, String id) {
        return tx.readOnly(() -> identities.findCurrentActorInSnapshot(auth).switchIfEmpty(notFound())
                .flatMap(actor -> owned(actor, id, false)
                        .flatMap(row -> commands.requireImportTaskReadInSnapshot(principal(actor), row.scope()).thenReturn(row))));
    }

    private <T> Mono<T> locked(Authentication auth, String id, BiFunction<CurrentActor, Row, Mono<T>> work) {
        return store.byId(validId(id), true).switchIfEmpty(notFound()).flatMap(row -> identities.requireCurrentActor(auth)
                .filter(actor -> owner(actor).equals(row.owner())).switchIfEmpty(notFound())
                .flatMap(actor -> maskVisibility(commands.requireImportTaskRead(principal(actor), row.scope())).then(Mono.defer(() -> work.apply(actor, row)))));
    }

    private Mono<Row> owned(CurrentActor actor, String id, boolean lock) {
        return store.byId(validId(id), lock).filter(row -> row.owner().equals(owner(actor))).switchIfEmpty(notFound());
    }

    private static Mono<Void> maskVisibility(Mono<Void> requirement) {
        return requirement.onErrorResume(PlatformException.class, failure -> isAuthorizationFailure(failure)
                ? notFound() : Mono.error(failure));
    }

    private static String validId(String id) {
        if (id == null || !id.matches("[0-9a-f-]{36}")) {
            throw new ArticleFailure(NOT_FOUND);
        }
        return id;
    }

    private static <T> Mono<T> notFound() {
        return Mono.error(new ArticleFailure(NOT_FOUND));
    }

    private static Principal principal(CurrentActor actor) {
        return actor.actor().principal();
    }

    private static String owner(CurrentActor actor) {
        return principal(actor).subjectId();
    }

    private static String hash(String text) {
        return ContentDigests.sha256(text.getBytes(StandardCharsets.UTF_8));
    }

    private static void logFailure(Row row, String operation, Throwable failure) {
        LOG.warn("Markdown 导入处理异常, taskId={}, state={}, leaseEpoch={}, operation={}, error={}",
                row.id(), row.state(), row.epoch(), operation,
                failure instanceof ArticleFailure error ? error.code() : failure.getClass().getSimpleName());
    }
}
