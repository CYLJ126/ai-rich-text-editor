package com.arte.app.platform.ai.image;

import com.arte.ai.pojo.execution.Invocation;
import com.arte.app.platform.ai.image.R2dbcAiImages.Image;
import com.arte.core.pojo.platform.ExecutionOwner;
import com.arte.core.pojo.reference.ArtifactRef;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.Duration;
import java.util.UUID;

import static com.arte.app.platform.ai.image.AiImageFiles.*;

/**
 * 验证并暂存供应商返回的一张静态图，复用图片元数据与私有对象存储。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/12/3 13:25 ✾
 */
@Service
@ConditionalOnProperty(name = "arte.ai.enabled", havingValue = "true")
public final class AiGeneratedImages {
    private final AiImageUploads uploads;
    private final R2dbcAiImages images;

    AiGeneratedImages(AiImageUploads uploads, R2dbcAiImages images) {
        this.uploads = uploads;
        this.images = images;
    }

    public Mono<ArtifactRef> stage(ExecutionOwner owner, Invocation invocation, byte[] bytes) {
        if (bytes.length == 0 || bytes.length > MAX_DERIVATIVE) {
            return Mono.error(AiUploadFailure.limit());
        }
        String execution = invocation.request().context().executionId();
        String id = UUID.nameUUIDFromBytes(("generated:" + execution).getBytes(StandardCharsets.UTF_8)).toString();
        String derivedId = UUID.nameUUIDFromBytes(("generated-input:" + execution).getBytes(StandardCharsets.UTF_8)).toString();
        Invocation.ConversationLink link = invocation.conversation();
        return Mono.usingWhen(temporary(), original -> Mono.usingWhen(temporary(), normalized -> blocking(() -> {
                    Files.write(original, bytes);
                    AiImageDecoder.ImageInfo info = AiImageDecoder.validate(original, "image/png", normalized, MAX_DERIVATIVE);
                    if (info.width() != 1024 || info.height() != 1024 || info.frames() != 1) {
                        throw AiUploadFailure.invalid();
                    }
                    return info;
                }).flatMap(info -> images.stageGenerated(owner, link.conversationId(), id, uploads.backend(), bytes.length,
                                AiImageFiles.digest(bytes), info, invocation.acceptedAt().plus(Duration.ofDays(2)).toEpochMilli(), derivedId)
                        .flatMap(row -> uploads.writeObject(row.backend(), row.object(), original, row.size())
                                .then(uploads.writeObject(row.backend(), R2dbcAiImages.objectKey(row.id(), row.attempt(), true), normalized, info.derivativeSize()))
                                .then(blocking(() -> AiImageFiles.digest(Files.readAllBytes(normalized))))
                                .flatMap(digest -> images.generatedDerivative(row, info, digest)).thenReturn(reference(row)))),
                AiImageFiles::delete), AiImageFiles::delete);
    }

    public Mono<Void> publish(ExecutionOwner owner, Invocation invocation, ArtifactRef ref) {
        return images.publishGenerated(owner, invocation.conversation(), invocation.request().context().executionId(), ref);
    }

    private static ArtifactRef reference(Image image) {
        return new ArtifactRef(image.id(), Long.toString(image.contentVersion()), image.type(), image.digest(), image.size());
    }
}
