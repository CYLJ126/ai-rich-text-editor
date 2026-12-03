package com.arte.app.platform.ai.image;

import com.arte.ai.common.execution.ExecutionContext;
import com.arte.ai.common.execution.ExecutionOwners;
import com.arte.ai.common.reference.SourceRef;
import com.arte.ai.pojo.context.ContextBudget;
import com.arte.ai.pojo.context.ContextSnapshot;
import com.arte.ai.pojo.context.ResourceSelection;
import com.arte.ai.serialization.CanonicalJson;
import com.arte.ai.spi.adapter.ResourceContextAdapter;
import com.arte.app.platform.ai.image.R2dbcAiImages.Image;
import com.arte.core.pojo.platform.ExecutionOwner;
import com.arte.core.pojo.reference.ResourceVersionRef;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.HexFormat;
import java.util.List;

/**
 * 将会话内的文档固定为普通文本上下文来源，复用来源授权、裁剪和历史依赖检查。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/12/3 17:40 ✾
 */
@Component
@ConditionalOnProperty(name = "arte.ai.enabled", havingValue = "true")
public final class AiChatDocuments implements ResourceContextAdapter {
    private final R2dbcAiImages images;
    private final AiImageUploads uploads;
    private final AiChatImageAccess conversationAccess;
    private final Clock clock;

    AiChatDocuments(R2dbcAiImages images, AiImageUploads uploads, AiChatImageAccess conversationAccess,
                    @Qualifier("aiClock") Clock clock) {
        this.images = images;
        this.uploads = uploads;
        this.conversationAccess = conversationAccess;
        this.clock = clock;
    }

    @Override
    public String resourceType() {
        return ResourceSelection.CHAT_DOCUMENT;
    }

    @Override
    public Mono<ResourceVersionRef> pin(ResourceSelection selection, ExecutionContext context) {
        return original(context, selection.rangeRef(), selection.resourceId(), selection.version(), true)
                .filter(row -> "READY".equals(row.state()) && selection.draftId() == null)
                .map(row -> new ResourceVersionRef(resourceType(), row.id(), selection.version(), null,
                        selection.rangeRef(), row.digest())).switchIfEmpty(Mono.error(AiChatDocuments::unavailable));
    }

    @Override
    public Mono<ContextSnapshot.Fragment> resolve(ResourceVersionRef ref, ContextBudget budget, ExecutionContext context) {
        return original(ref, context, true).flatMap(this::text).map(text -> {
            SourceRef source = new SourceRef(CanonicalJson.digest(ref), ref, CanonicalJson.sha256(text));
            return new ContextSnapshot.Fragment(ContextSnapshot.Origin.USER_SELECTED, source, text, text.length());
        });
    }

    @Override
    public Mono<Void> authorize(List<ResourceVersionRef> resources, Purpose purpose, ExecutionContext context) {
        boolean allowDraft = purpose == Purpose.PREPARE || purpose == Purpose.ADMISSION;
        return Flux.fromIterable(resources).concatMap(ref -> original(ref, context, allowDraft), 1).then();
    }

    @Override
    public void requireInCurrentTransaction(List<ResourceVersionRef> resources, Purpose purpose, ExecutionContext context) {
        throw unavailable();
    }

    @Override
    public Mono<Void> requireInReactiveTransaction(List<ResourceVersionRef> resources, Purpose purpose, ExecutionContext context) {
        return authorize(resources, purpose, context);
    }

    public Mono<Void> bind(List<ResourceVersionRef> resources, String conversation, String turn, ExecutionContext context) {
        return Flux.fromIterable(resources).index().concatMap(entry -> {
            ResourceVersionRef ref = entry.getT2();
            if (!conversation.equals(ref.rangeRef())) {
                return Mono.error(unavailable());
            }
            return original(ref, context, true).filter(row -> "READY".equals(row.state()))
                    .switchIfEmpty(Mono.error(AiChatDocuments::unavailable))
                    .flatMap(row -> derivative(row).flatMap(text ->
                            images.bind(row, text, conversation, turn, context.executionId(), entry.getT1().intValue())));
        }, 1).then();
    }

    private Mono<Image> original(ResourceVersionRef ref, ExecutionContext context, boolean allowDraft) {
        return original(context, ref.rangeRef(), ref.resourceId(), ref.version(), allowDraft)
                .filter(row -> ref.draftId() == null && row.digest().equals(ref.contentDigest()))
                .switchIfEmpty(Mono.error(AiChatDocuments::unavailable));
    }

    private Mono<Image> original(ExecutionContext context, String chat, String id, String version, boolean allowDraft) {
        if (chat == null) {
            return Mono.error(unavailable());
        }
        ExecutionOwner owner = ExecutionOwners.from(context);
        return conversationAccess.requireConversationRead(context, chat).then(images.find(owner, chat, id))
                .filter(row -> AiDocumentText.supported(row.type()) && "local".equals(row.backend())
                        && Long.toString(row.contentVersion()).equals(version) && row.digest() != null)
                .filterWhen(row -> "BOUND".equals(row.state()) ? images.referenced(row.id(), row.contentVersion())
                        : Mono.just(allowDraft && "READY".equals(row.state()) && row.expires() > clock.millis()))
                .switchIfEmpty(Mono.error(AiChatDocuments::unavailable))
                .onErrorMap(AiUploadFailure.class, failure -> unavailable());
    }

    private Mono<Image> derivative(Image original) {
        return images.derivative(original).filter(row -> "text/plain".equals(row.type()) && "local".equals(row.backend())
                && row.size() > 0 && row.size() <= AiDocumentText.TEXT_BYTES)
                .switchIfEmpty(Mono.error(AiChatDocuments::unavailable));
    }

    private Mono<String> text(Image original) {
        return derivative(original).flatMap(part -> uploads.bytes(part)
                .collect(() -> new ByteArrayOutputStream(Math.toIntExact(part.size())), ByteArrayOutputStream::writeBytes)
                .map(bytes -> bytes.toByteArray()).map(bytes -> {
                    if (bytes.length != part.size() || !part.digest().equals(
                            HexFormat.of().formatHex(AiImageFiles.sha256().digest(bytes)))) {
                        throw unavailable();
                    }
                    return new String(bytes, StandardCharsets.UTF_8);
                })).onErrorMap(AiUploadFailure.class, failure -> unavailable());
    }

    private static AccessDeniedException unavailable() {
        return new AccessDeniedException("AI chat document unavailable");
    }
}
