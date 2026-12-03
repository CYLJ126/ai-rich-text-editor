package com.arte.app.platform.ai.image;

import com.arte.ai.application.support.AdmissionException;
import com.arte.ai.common.execution.ExecutionContext;
import com.arte.ai.common.execution.ExecutionOwners;
import com.arte.ai.pojo.generation.ChatMessage;
import com.arte.ai.pojo.generation.VisionInput;
import com.arte.ai.spi.vision.ChatImages;
import com.arte.app.platform.ai.image.R2dbcAiImages.Image;
import com.arte.app.platform.article.R2dbcArticleAiOperations;
import com.arte.core.enums.ResultCodeEnum;
import com.arte.core.pojo.platform.ExecutionOwner;
import com.arte.core.pojo.reference.ArtifactRef;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.io.ByteArrayOutputStream;
import java.time.Clock;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

/**
 * 核对会话图片的固定版本和当前文章资格，在受理事务内绑定引用并为单次外发读取字节。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/12/3 13:00 ✾
 */
@Component
@ConditionalOnProperty(name = "arte.ai.enabled", havingValue = "true")
public final class AiChatImageAccess implements ChatImages {
    private final R2dbcAiImages images;
    private final AiImageUploads uploads;
    private final ObjectProvider<R2dbcArticleAiOperations> articles;
    private final DatabaseClient database;
    private final Clock clock;
    private final boolean enabled;

    AiChatImageAccess(R2dbcAiImages images, AiImageUploads uploads, ObjectProvider<R2dbcArticleAiOperations> articles,
                      DatabaseClient database, @Qualifier("aiClock") Clock clock,
                      @Value("${arte.ai.vision.enabled:false}") boolean enabled) {
        this.images = images;
        this.uploads = uploads;
        this.articles = articles;
        this.database = database;
        this.clock = clock;
        this.enabled = enabled;
    }

    @Override
    public boolean enabled() {
        return enabled;
    }

    @Override
    public Mono<ArtifactRef> draft(ExecutionContext context, String conversationId, Draft source) {
        ExecutionOwner owner = ExecutionOwners.from(context);
        if (source.generated()) {
            return articleAccess(owner, conversationId).then(images.generated(owner, conversationId, source.id(), source.version()))
                    .switchIfEmpty(Mono.error(new AdmissionException(ResultCodeEnum.AI_NOT_FOUND))).flatMap(row -> {
                        if (row.size() > AiImageFiles.MAX_UPLOAD && !source.allowConversion()) {
                            return Mono.error(new AdmissionException(ResultCodeEnum.AI_INPUT_LIMIT_EXCEEDED));
                        }
                        return derivative(row).filter(part -> part.size() <= AiImageFiles.MAX_UPLOAD)
                                .switchIfEmpty(Mono.error(new AdmissionException(ResultCodeEnum.AI_INPUT_LIMIT_EXCEEDED))).thenReturn(ref(row));
                    });
        }
        return articleAccess(owner, conversationId).then(images.find(owner, conversationId, source.id())
                        .filter(row -> row.state().equals("READY") && row.expires() > clock.millis()
                                && row.contentVersion() == source.version() && AiImageDecoder.TYPES.contains(row.type()))
                        .map(AiChatImageAccess::ref)
                        .switchIfEmpty(Mono.error(new AdmissionException(ResultCodeEnum.AI_VERSION_CONFLICT))))
                .onErrorMap(AiUploadFailure.class, error -> new AdmissionException(ResultCodeEnum.AI_NOT_FOUND));
    }

    @Override
    public Mono<VisionInput> resolve(ExecutionContext context, String conversationId, List<ArtifactRef> direct,
                                     List<ArtifactRef> dependencies, String model) {
        int limit = VisionInput.maximumImageTokens(model);
        if (!enabled || !direct.isEmpty() && (limit == 0 || direct.size() > 16)) {
            return Mono.error(new AdmissionException(ResultCodeEnum.AI_UNSUPPORTED_CAPABILITY));
        }
        ExecutionOwner owner = ExecutionOwners.from(context);
        List<ArtifactRef> required = Stream.concat(direct.stream(), dependencies.stream()).distinct().toList();
        return articleAccess(owner, conversationId)
                .then(requireBound(owner, conversationId, required.stream().filter(ref -> !direct.contains(ref)).toList()))
                .thenMany(Flux.fromIterable(direct.stream().distinct().toList()).concatMap(original ->
                        original(owner, conversationId, original, true).flatMap(this::derivative).doOnNext(image -> checkShape(model, image))
                                .map(normalized -> new VisionInput.Image(original, ref(normalized))), 1))
                .collectList().map(resolved -> {
                    long outbound = direct.stream().mapToLong(original -> resolved.stream()
                            .filter(image -> image.original().equals(original)).findFirst().orElseThrow().derivative().byteSize()).sum();
                    if (outbound > 32L * AiImageFiles.MIB) {
                        throw new AdmissionException(ResultCodeEnum.AI_INPUT_LIMIT_EXCEEDED);
                    }
                    return new VisionInput(conversationId, resolved, required, (long) direct.size() * limit);
                });
    }

    public Mono<Void> bind(ExecutionContext context, VisionInput input, String turn, String candidate, ChatMessage user) {
        ExecutionOwner owner = ExecutionOwners.from(context);
        List<ArtifactRef> pending = user.content().stream().filter(ChatMessage.Artifact.class::isInstance)
                .map(ChatMessage.Artifact.class::cast).map(ChatMessage.Artifact::reference).toList();
        return articleAccess(owner, input.conversationId())
                .then(requireBound(owner, input.conversationId(), input.dependencies().stream().filter(ref -> !pending.contains(ref)).toList()))
                .thenMany(Flux.fromIterable(pending).index().concatMap(entry ->
                        original(owner, input.conversationId(), entry.getT2(), true).flatMap(row ->
                                derivative(row).flatMap(part -> {
                                    if (!input.images().contains(new VisionInput.Image(ref(row), ref(part)))) {
                                        return Mono.error(new AdmissionException(ResultCodeEnum.AI_VERSION_CONFLICT));
                                    }
                                    return images.bind(row, part, input.conversationId(), turn, candidate, entry.getT1().intValue());
                                })), 1))
                .then().onErrorMap(AiUploadFailure.class, error -> new AdmissionException(ResultCodeEnum.AI_VERSION_CONFLICT));
    }

    @Override
    public Mono<Void> authorize(ExecutionContext context, VisionInput input) {
        if (!enabled) {
            return Mono.error(new AdmissionException(ResultCodeEnum.AI_UNSUPPORTED_CAPABILITY));
        }
        return authorizeRead(context, input);
    }

    public Mono<Void> authorizeRead(ExecutionContext context, VisionInput input) {
        ExecutionOwner owner = ExecutionOwners.from(context);
        return articleAccess(owner, input.conversationId())
                .then(requireBound(owner, input.conversationId(), input.dependencies()));
    }

    public Mono<Void> requireConversationRead(ExecutionContext context, String conversationId) {
        return articleAccess(ExecutionOwners.from(context), conversationId);
    }

    private Mono<Void> requireBound(ExecutionOwner owner, String chat, List<ArtifactRef> refs) {
        return Flux.fromIterable(refs).buffer(256).concatMap(batch ->
                        images.bound(owner, chat, batch.stream().map(ArtifactRef::artifactId).distinct().toList())
                                .map(AiChatImageAccess::ref).collect(java.util.stream.Collectors.toSet()).flatMap(found ->
                                        found.containsAll(batch) ? Mono.empty() : Mono.error(new AdmissionException(ResultCodeEnum.AI_NOT_FOUND))), 1)
                .then();
    }

    @Override
    public Mono<Map<ArtifactRef, String>> payload(ExecutionContext context, VisionInput input) {
        ExecutionOwner owner = ExecutionOwners.from(context);
        return authorize(context, input).thenMany(Flux.fromIterable(input.images()).concatMap(image ->
                original(owner, input.conversationId(), image.original(), false).flatMap(this::derivative)
                        .filter(row -> ref(row).equals(image.derivative()))
                        .switchIfEmpty(Mono.error(new AdmissionException(ResultCodeEnum.AI_NOT_FOUND)))
                        .flatMap(row -> uploads.bytes(row).collect(() -> new ByteArrayOutputStream((int) row.size()),
                                        ByteArrayOutputStream::writeBytes).map(ByteArrayOutputStream::toByteArray)
                                .map(bytes -> {
                                    String digest = java.util.HexFormat.of().formatHex(AiImageFiles.sha256().digest(bytes));
                                    if (!digest.equals(row.digest())) {
                                        throw AiUploadFailure.storage();
                                    }
                                    return Map.entry(image.original(), "data:" + row.type() + ";base64,"
                                            + Base64.getEncoder().encodeToString(bytes));
                                })), 1)).collectMap(Map.Entry::getKey, Map.Entry::getValue);
    }

    private Mono<Image> original(ExecutionOwner owner, String chat, ArtifactRef ref, boolean allowDraft) {
        return images.findPreview(owner, chat, ref.artifactId()).filter(row -> row.digest() != null && ref(row).equals(ref))
                .filterWhen(row -> row.state().equals("BOUND") ? images.referenced(row.id(), row.contentVersion())
                        : Mono.just(allowDraft && row.state().equals("READY") && row.expires() > clock.millis()))
                .switchIfEmpty(Mono.error(new AdmissionException(ResultCodeEnum.AI_NOT_FOUND)))
                .onErrorMap(AiUploadFailure.class, error -> new AdmissionException(ResultCodeEnum.AI_NOT_FOUND));
    }

    private Mono<Image> derivative(Image original) {
        return images.derivative(original).filter(image -> image.size() > 0 && image.size() <= AiImageFiles.MAX_DERIVATIVE)
                .switchIfEmpty(Mono.error(new AdmissionException(ResultCodeEnum.AI_NOT_FOUND)));
    }

    private static void checkShape(String model, Image image) {
        if ("qwen4-max".equals(model)) {
            int shortest = Math.min(image.width(), image.height());
            int longest = Math.max(image.width(), image.height());
            if (shortest <= 10 || longest > shortest * 200) {
                throw new AdmissionException(ResultCodeEnum.AI_INPUT_LIMIT_EXCEEDED);
            }
        }
    }

    private Mono<Void> articleAccess(ExecutionOwner owner, String chat) {
        R2dbcArticleAiOperations article = articles.getIfAvailable();
        if (article != null) {
            return article.requireChatImageRead(owner, chat)
                    .onErrorMap(com.arte.article.contract.ArticleFailure.class, ignored -> new AdmissionException(ResultCodeEnum.AI_NOT_FOUND));
        }
        return database.sql("""
                        SELECT 1 FROM arte_article_ai_conversation WHERE tenant_id = :tenant AND workspace_id = :space
                            AND subject_id = :owner AND conversation_id = :chat LIMIT 1
                        """).bind("tenant", owner.tenantId()).bind("space", owner.workspaceId()).bind("owner", owner.subjectId())
                .bind("chat", chat).mapValue(Integer.class).one()
                .flatMap(ignored -> Mono.error(new AdmissionException(ResultCodeEnum.AI_NOT_FOUND)));
    }

    private static ArtifactRef ref(Image image) {
        return new ArtifactRef(image.id(), Long.toString(image.contentVersion()), image.type(), image.digest(), image.size());
    }
}
