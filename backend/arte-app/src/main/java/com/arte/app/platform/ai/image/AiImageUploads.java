package com.arte.app.platform.ai.image;

import com.arte.app.platform.ai.image.R2dbcAiImages.Image;
import com.arte.core.pojo.platform.ExecutionOwner;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.core.io.buffer.DataBufferUtils;
import org.springframework.http.codec.multipart.FilePartEvent;
import org.springframework.http.codec.multipart.PartEvent;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Duration;
import java.util.HexFormat;
import java.util.Locale;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

import static com.arte.ai.serialization.CanonicalJson.key;
import static com.arte.app.platform.ai.image.AiImageFiles.*;

/**
 * 接收聊天附件、管理草稿并执行持久化后的校验和回收。请求断开后可接管已暂存内容。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/12/3 12:00 ✾
 */
@Service
@ConditionalOnProperty(name = "arte.ai.enabled", havingValue = "true")
final class AiImageUploads {
    private static final Logger log = LoggerFactory.getLogger(AiImageUploads.class);

    private final R2dbcAiImages images;
    private final AiLocalImages local;
    private final AiQiniuImages qiniu;
    private final Clock clock;
    private final String backend;
    private final int uploadLimit;
    private final long derivativeLimit;
    private final Semaphore ingress = new Semaphore(4);
    private final Semaphore objectWrites = new Semaphore(2, true);
    private final Semaphore decoding = new Semaphore(2);
    private final Semaphore previews = new Semaphore(8);

    AiImageUploads(R2dbcAiImages images, AiLocalImages local, AiQiniuImages qiniu,
                   @Qualifier("aiClock") Clock clock,
                   @Value("${arte.ai.images.storage:local}") String backend,
                   @Value("${arte.ai.images.max-upload-bytes:8388608}") int uploadLimit,
                   @Value("${arte.ai.images.max-derivative-bytes:16777216}") long derivativeLimit) {
        if ((!backend.equals("local") && !backend.equals("qiniu")) || uploadLimit < 1 || uploadLimit > MAX_UPLOAD
                || derivativeLimit < 1 || derivativeLimit > MAX_DERIVATIVE) {
            throw new IllegalArgumentException("Invalid AI image storage or byte limits");
        }
        this.images = images;
        this.local = local;
        this.qiniu = qiniu;
        this.clock = clock;
        this.backend = backend;
        this.uploadLimit = uploadLimit;
        this.derivativeLimit = derivativeLimit;
    }

    Mono<Image> create(ExecutionOwner owner, String chat, String name, String type, long size, String operation) {
        String safeName = name.replaceAll("[\\p{Cntrl}\\p{Cf}/\\\\]", "_").strip();
        if (safeName.isEmpty()) {
            safeName = "image";
        }
        String mediaType = type.strip().toLowerCase(Locale.ROOT);
        boolean document = AiDocumentText.supported(mediaType);
        if (!document && !AiImageDecoder.TYPES.contains(mediaType)) {
            return Mono.error(AiUploadFailure.invalid());
        }
        if (size < 1 || size > uploadLimit) {
            return Mono.error(document ? AiUploadFailure.documentLimit() : AiUploadFailure.limit());
        }
        if (document) {
            String suffix = AiDocumentText.PDF.equals(mediaType) ? ".pdf" : ".docx";
            if (!safeName.toLowerCase(Locale.ROOT).endsWith(suffix)) {
                safeName = safeName.substring(0, Math.min(safeName.length(), 200 - suffix.length())) + suffix;
            }
        }
        return images.create(owner, chat, safeName, mediaType, size, operation,
                document || AiNativeImageCodec.SVG.equals(mediaType) ? "local" : backend,
                size + (document ? AiDocumentText.TEXT_BYTES : derivativeLimit), now());
    }

    Mono<Image> status(ExecutionOwner owner, String chat, String id) {
        return images.find(owner, chat, id);
    }

    Mono<Integer> visionFrames(Image image) {
        if (!"READY".equals(image.state()) || image.frames() == null || image.frames() <= 1) {
            return Mono.just(1);
        }
        return images.derivative(image).map(derivative -> derivative.frames() == null ? 1 : derivative.frames()).defaultIfEmpty(1);
    }

    Flux<R2dbcAiImages.DocumentLink> documents(ExecutionOwner owner, String chat, java.util.List<String> turns) {
        return images.documents(owner, chat, turns);
    }

    Mono<Image> upload(ExecutionOwner owner, String chat, String id, String ticket, String operation,
                       Flux<PartEvent> parts, java.util.function.Supplier<Mono<Void>> authorize) {
        return images.find(owner, chat, id).flatMap(initial -> {
            if (!ticket.equals(initial.ticket()) || terminal(initial)) {
                return Mono.error(AiUploadFailure.notFound());
            }
            if (initial.size() > uploadLimit) {
                return Mono.error(AiUploadFailure.limit());
            }
            return Mono.using(() -> permit(ingress), ignored -> Mono.usingWhen(temporary(),
                    file -> receive(parts, file, initial.size()).flatMap(sha -> authorize.get()
                            .then(images.find(owner, chat, id))
                            .flatMap(current -> stage(current, operation, sha, file))),
                    AiImageFiles::delete, (file, failure) -> delete(file), AiImageFiles::delete), Runnable::run);
        }).timeout(Duration.ofSeconds(120));
    }

    private Mono<Image> stage(Image row, String operation, String sha, Path file) {
        if (terminal(row)) {
            return Mono.error(AiUploadFailure.notFound());
        }
        boolean sameKey = key(operation).equals(row.contentKey());
        if (sameKey && row.digest() != null && !sha.equals(row.digest())) {
            return Mono.error(AiUploadFailure.conflict());
        }
        if (row.attempt() != null || row.state().equals("READY")) {
            if (sameKey) {
                return Mono.just(row);
            }
            return Mono.error(AiUploadFailure.version());
        }
        if (row.state().equals("FAILED") && !AiUploadFailure.INTERRUPTED.equals(row.failure())
                && !AiUploadFailure.STORAGE.equals(row.failure())) {
            return sameKey ? Mono.just(row) : Mono.error(AiUploadFailure.invalid());
        }
        return images.reserve(row, operation, sha, now())
                .flatMap(reserved -> writeObject(reserved.backend(), reserved.object(), file, reserved.size())
                        .then(images.staged(reserved)))
                .onErrorResume(AiUploadFailure.class, error -> {
                if (!error.code.equals("IMAGE_VERSION_CONFLICT")) {
                    return Mono.error(error);
                }
                return images.internal(row.id()).flatMap(current -> {
                    if (terminal(current)) {
                        return Mono.error(AiUploadFailure.notFound());
                    }
                    if (!key(operation).equals(current.contentKey())) {
                        return Mono.error(error);
                    }
                    return sha.equals(current.digest()) ? Mono.just(current) : Mono.error(AiUploadFailure.conflict());
                });
            });
    }

    Mono<Image> remove(ExecutionOwner owner, String chat, String id, long version, String operation) {
        return images.find(owner, chat, id).flatMap(row -> images.remove(row, operation, version, now()));
    }

    Mono<Void> retire(ExecutionOwner owner, String chat, String id, long version, String turn) {
        return images.retire(owner, chat, id, version, turn, now());
    }

    Mono<Image> preview(ExecutionOwner owner, String chat, String id, long version) {
        return images.findPreview(owner, chat, id)
                .filter(row -> row.contentVersion() == version)
                .filterWhen(row -> row.state().equals("BOUND") ? images.referenced(row.id(), row.contentVersion())
                        : Mono.just(row.state().equals("READY") && row.expires() > now()))
                .flatMap(row -> AiImageDecoder.rasterPreview(row.type())
                        ? images.derivative(row).filter(normalized -> "image/png".equals(normalized.type())) : Mono.just(row))
                .switchIfEmpty(Mono.error(AiUploadFailure.notFound()));
    }

    Flux<byte[]> previewBytes(Image row, java.util.function.Supplier<Mono<Void>> recheck) {
        return Flux.using(() -> permit(previews), ignored -> Flux.defer(() -> {
            // 长时间停顿后，继续向客户端写入前复核授权及当前草稿状态。
            long[] checkedAt = {0};
            return bytes(row).concatMap(chunk -> {
                long current = now();
                if (checkedAt[0] != 0 && current - checkedAt[0] < 1_000) {
                    return Mono.just(chunk);
                }
                return recheck.get().then(Mono.fromSupplier(() -> {
                    checkedAt[0] = now();
                    return chunk;
                }));
            }, 1);
        }).timeout(Duration.ofSeconds(20)), Runnable::run);
    }

    Mono<Void> tick() {
        return cleanup().then(drain());
    }

    @Scheduled(fixedDelayString = "${arte.ai.images.worker-delay-ms:1000}")
    public Mono<Void> drain() {
        return Mono.defer(() -> images.work(now(), 4).flatMap(row -> images.claim(row, now())
                        .flatMap(this::process).onErrorResume(error -> workerError("process", row.id(), error)), 2, 1).then())
                .onErrorResume(error -> workerError("work-scan", "-", error));
    }

    @Scheduled(fixedDelayString = "${arte.ai.images.cleanup-delay-ms:900000}")
    public Mono<Void> cleanup() {
        return Mono.defer(() -> images.expire(now())
                        .then(images.scheduleUnreferenced(now()))
                        .thenMany(images.purgeDue(now()).concatMap(row -> images.claimPurge(row, now())
                                .flatMap(this::purge).onErrorResume(error -> workerError("purge", row.id(), error)), 1))
                        .then(images.retentionOverdue(now()).doOnNext(overdue -> {
                            if (overdue) {
                                log.error("AI_MEDIA_RETENTION_OVERDUE: unreferenced attachment remains in primary storage after seven days");
                            }
                        }))
                        .then(images.forgetExpired(now()))
                        .then(removeAbandonedTemporaryFiles()))
                .onErrorResume(error -> workerError("cleanup-scan", "-", error));
    }

    private Mono<Void> process(Image row) {
        return Mono.usingWhen(temporary(), original -> Mono.usingWhen(temporary(),
                        normalized -> copy(bytes(row), original, row.size()).flatMap(sha -> {
                            if (!sha.equals(row.digest())) {
                                return Mono.error(AiUploadFailure.storage());
                            }
                            if (AiDocumentText.supported(row.type())) {
                                return blocking(() -> {
                                    Runnable release = permit(decoding);
                                    try {
                                        return AiDocumentText.extract(original, row.type(), normalized);
                                    } finally {
                                        release.run();
                                    }
                                }).timeout(Duration.ofSeconds(30)).flatMap(size -> saveDocument(row, normalized, size));
                            }
                            return blocking(() -> {
                                Runnable release = permit(decoding);
                                try {
                                    return AiImageDecoder.validate(original, row.type(), normalized, derivativeLimit);
                                } finally {
                                    release.run();
                                }
                            }).timeout(Duration.ofSeconds(30)).flatMap(info -> saveVerified(row, normalized, info));
                        }),
                        AiImageFiles::delete, (path, error) -> delete(path), AiImageFiles::delete),
                AiImageFiles::delete, (path, error) -> delete(path), AiImageFiles::delete)
                .timeout(Duration.ofSeconds(75)).onErrorResume(error -> {
                    String reason = error instanceof AiUploadFailure failure && failure.status != 429
                            ? failure.code : AiUploadFailure.STORAGE;
                    if (reason.equals("IMAGE_NOT_FOUND")) {
                        reason = row.state().equals("UPLOADING")
                                ? AiUploadFailure.INTERRUPTED : AiUploadFailure.STORAGE;
                    }
                    boolean retry = reason.equals(AiUploadFailure.STORAGE) && row.processingAttempts() < 3;
                    if (reason.equals(AiUploadFailure.STORAGE)) {
                        log.warn("AI image processing storage failure, artifact={}, attempt={}, retry={}",
                                row.id(), row.processingAttempts(), retry);
                    }
                    return reason.equals(AiUploadFailure.INTERRUPTED) ? closeInterrupted(row)
                            : images.failed(row, reason, now(), retry);
                });
    }

    private Mono<Void> closeInterrupted(Image row) {
        return images.failed(row, AiUploadFailure.INTERRUPTED, now(), false)
                .then(images.internal(row.id()))
                .filter(current -> current.state().equals("FAILED") && AiUploadFailure.INTERRUPTED.equals(current.failure()))
                .flatMap(current -> images.claimPurge(current, now())).flatMap(this::purge);
    }

    private Mono<Void> saveVerified(Image row, Path normalized, AiImageDecoder.ImageInfo info) {
        return verifiedDerivative(row, normalized, info.derivativeSize())
                .flatMap(sha -> images.publish(row, info, sha, now()));
    }

    private Mono<Void> saveDocument(Image row, Path normalized, long size) {
        return verifiedDerivative(row, normalized, size).flatMap(sha -> images.publishDocument(row, size, sha, now()));
    }

    private Mono<String> verifiedDerivative(Image row, Path normalized, long size) {
        return blocking(() -> digest(normalized)).flatMap(sha -> {
            String object = R2dbcAiImages.objectKey(row.id(), row.attempt(), true);
            return writeObject(row.backend(), object, normalized, size)
                    .then(objectBytes(row.backend(), object, size).reduceWith(AiImageFiles::sha256, (digest, chunk) -> {
                        digest.update(chunk);
                        return digest;
                    }))
                    .map(digest -> HexFormat.of().formatHex(digest.digest()))
                    .flatMap(readBack -> sha.equals(readBack) ? Mono.just(sha)
                            : Mono.error(AiUploadFailure.storage()));
        });
    }

    String backend() {
        return backend;
    }

    Mono<Void> writeObject(String storage, String key, Path file, long size) {
        return blocking(() -> {
            if (!objectWrites.tryAcquire(30, TimeUnit.SECONDS)) {
                throw AiUploadFailure.busy();
            }
            try {
                switch (storage) {
                    case "local" -> local.write(key, file, size);
                    case "qiniu" -> qiniu.write(key, file, size);
                    default -> throw AiUploadFailure.storage();
                }
                return true;
            } finally {
                objectWrites.release();
            }
        }).then();
    }

    private Mono<Void> purge(Image row) {
        if (row.attempt() == null) {
            return images.purged(row, now());
        }
        return blocking(() -> {
            String derivative = R2dbcAiImages.objectKey(row.id(), row.attempt(), true);
            switch (row.backend()) {
                case "local" -> {
                    local.delete(row.object());
                    local.delete(derivative);
                }
                case "qiniu" -> {
                    qiniu.delete(row.object());
                    qiniu.delete(derivative);
                }
                default -> throw AiUploadFailure.storage();
            }
            return true;
        }).then(Mono.defer(() -> images.purged(row, now())));
    }

    Flux<byte[]> bytes(Image row) {
        return objectBytes(row.backend(), row.object(), row.size());
    }

    private Flux<byte[]> objectBytes(String storage, String key, long size) {
        return stream(blocking(() -> switch (storage) {
            case "local" -> local.open(key, size);
            case "qiniu" -> qiniu.open(key, size);
            default -> throw AiUploadFailure.storage();
        }), size);
    }

    private static Flux<byte[]> stream(Mono<InputStream> open, long size) {
        return Flux.usingWhen(open, input -> Flux.generate(() -> size, (remaining, sink) -> {
            try {
                if (remaining == 0) {
                    if (input.read() != -1) {
                        sink.error(AiUploadFailure.storage());
                    } else {
                        sink.complete();
                    }
                    return remaining;
                }
                int length = (int) Math.min(CHUNK, remaining);
                byte[] data = input.readNBytes(length);
                if (data.length != length) {
                    sink.error(AiUploadFailure.storage());
                } else {
                    sink.next(data);
                }
                return remaining - data.length;
            } catch (IOException ex) {
                sink.error(AiUploadFailure.storage());
                return remaining;
            }
        }).cast(byte[].class).subscribeOn(IO), AiImageUploads::close, (input, error) -> close(input), AiImageUploads::close);
    }

    private static Mono<Void> close(InputStream input) {
        return blocking(() -> {
            input.close();
            return true;
        }).then();
    }

    private static Mono<String> receive(Flux<PartEvent> parts, Path file, long size) {
        return Mono.defer(() -> {
            boolean[] ended = {false};
            Flux<byte[]> data = parts.<byte[]>handle((part, sink) -> {
                DataBuffer buffer = part.content();
                try {
                    if (ended[0] || !(part instanceof FilePartEvent) || !part.name().equals("file")) {
                        throw AiUploadFailure.invalid();
                    }
                    ended[0] = part.isLast();
                    if (buffer.readableByteCount() > size) {
                        throw AiUploadFailure.limit();
                    }
                    byte[] bytes = new byte[buffer.readableByteCount()];
                    buffer.read(bytes);
                    sink.next(bytes);
                } finally {
                    DataBufferUtils.release(buffer);
                }
            }).doOnDiscard(PartEvent.class, part -> DataBufferUtils.release(part.content()))
                    .concatWith(Mono.defer(() -> ended[0] ? Mono.empty() : Mono.error(AiUploadFailure.invalid())));
            return copy(data, file, size);
        });
    }

    private static Mono<String> copy(Flux<byte[]> bytes, Path file, long size) {
        return Mono.usingWhen(blocking(() -> Files.newOutputStream(file)), output -> {
            MessageDigest sha = sha256();
            long[] count = {0};
            return bytes.concatMap(chunk -> blocking(() -> {
                count[0] += chunk.length;
                if (count[0] > size) {
                    throw AiUploadFailure.limit();
                }
                output.write(chunk);
                sha.update(chunk);
                return true;
            }), 1).then(Mono.fromSupplier(() -> {
                if (count[0] != size) {
                    throw AiUploadFailure.invalid();
                }
                return HexFormat.of().formatHex(sha.digest());
            }));
        }, output -> closing(output), (output, error) -> closing(output), output -> closing(output));
    }

    private static Mono<Void> closing(java.io.OutputStream output) {
        return blocking(() -> {
            output.close();
            return true;
        }).then();
    }

    private static Runnable permit(Semaphore semaphore) {
        if (!semaphore.tryAcquire()) {
            throw AiUploadFailure.busy();
        }
        return semaphore::release;
    }

    private boolean terminal(Image row) {
        return row.expires() <= now() || switch (row.state()) {
            case "BOUND", "REMOVED", "EXPIRED" -> true;
            default -> false;
        };
    }

    private Mono<Void> workerError(String phase, String id, Throwable error) {
        log.warn("AI image worker failure, phase={}, artifact={}, cause={}", phase, id, error.getClass().getSimpleName());
        return Mono.empty();
    }

    private long now() {
        return clock.millis();
    }
}
