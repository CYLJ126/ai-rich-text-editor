package com.arte.app.platform.ai.image;

import com.arte.ai.common.validation.ContractChecks;
import com.arte.ai.pojo.control.CapabilityDescriptor;
import com.arte.ai.pojo.execution.Invocation;
import com.arte.ai.pojo.execution.InvocationResult;
import com.arte.ai.spi.persistence.ExecutionLookupStore;
import com.arte.ai.spi.persistence.ExecutionResultStore;
import com.arte.app.platform.article.R2dbcArticleAiOperations;
import com.arte.article.contract.ArticleCollaboration.Attachment;
import com.arte.article.contract.ArticleFailure;
import com.arte.article.contract.ArticleWriting.Target;
import com.arte.article.spi.ArticleAiImageTransfer;
import com.arte.article.spi.ArticleRevisionCommands;
import com.arte.core.pojo.platform.CommandMeta;
import com.arte.core.pojo.platform.ExecutionOwner;
import com.arte.core.pojo.platform.TrustedActor;
import com.arte.core.pojo.reference.ArtifactRef;
import com.arte.core.utils.ContentDigests;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.io.buffer.DataBufferUtils;
import org.springframework.core.io.buffer.DefaultDataBufferFactory;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.time.Instant;
import java.util.UUID;
import java.util.function.Supplier;

import static com.arte.article.contract.ArticleErrorCode.AUTHORITY_UNAVAILABLE;
import static com.arte.article.contract.ArticleErrorCode.NOT_FOUND;

/**
 * 将已受权的文章生图结果按原始字节复制为文章附件。
 * <p>
 * 复用文章附件的上传票据、摘要校验和留存规则，复制不会修改文章正文。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/12/3 16:30 ✾
 */
@Component
@ConditionalOnProperty(name = {"arte.article.writing.enabled", "arte.ai.enabled"}, havingValue = "true")
final class R2dbcArticleAiImageTransfer implements ArticleAiImageTransfer {
    private final R2dbcArticleAiOperations articles;
    private final ArticleRevisionCommands attachments;
    private final ExecutionLookupStore invocations;
    private final ExecutionResultStore results;
    private final AiImageUploads images;
    private final DatabaseClient database;

    R2dbcArticleAiImageTransfer(R2dbcArticleAiOperations articles, ArticleRevisionCommands attachments,
                               ExecutionLookupStore invocations, ExecutionResultStore results, AiImageUploads images,
                               DatabaseClient database) {
        this.articles = articles;
        this.attachments = attachments;
        this.invocations = invocations;
        this.results = results;
        this.images = images;
        this.database = database;
    }

    @Override
    public Mono<Attachment> transfer(Authentication authentication, TrustedActor actor, Target target,
                                     String conversationId, String invocationId) {
        ContractChecks.id(conversationId, "conversationId");
        ContractChecks.id(invocationId, "invocationId");
        ExecutionOwner owner = new ExecutionOwner(target.scope().tenantId(), target.scope().workspaceId(), actor.principal().subjectId());
        Supplier<Mono<Void>> authorize = () -> articles.requireImageSession(actor, target, conversationId);
        return authorize.get().then(invocations.find(owner, invocationId))
                .filter(invocation -> invocation.state() == Invocation.State.SUCCEEDED && invocation.result() != null
                        && invocation.request().kind() == CapabilityDescriptor.Kind.MEDIA && invocation.conversation() != null
                        && conversationId.equals(invocation.conversation().conversationId()))
                .flatMap(invocation -> results.find(owner, invocationId, invocation.result()))
                .ofType(InvocationResult.Media.class)
                .filter(result -> result.value().artifacts().size() == 1)
                .map(result -> result.value().artifacts().getFirst())
                .filter(ref -> "image/png".equals(ref.mediaType()))
                .flatMap(ref -> images.preview(owner, conversationId, ref.artifactId(), Long.parseLong(ref.version()))
                        .filter(image -> ref.byteSize() == image.size() && ref.contentDigest().equals(image.digest())
                                && ref.mediaType().equals(image.type()))
                        .flatMap(image -> copy(authentication, actor, target, ref, image, authorize, "initial")))
                .switchIfEmpty(Mono.error(() -> new ArticleFailure(NOT_FOUND)))
                .onErrorMap(AiUploadFailure.class, failure -> new ArticleFailure(
                        failure.status == 404 ? NOT_FOUND : AUTHORITY_UNAVAILABLE));
    }

    private Mono<Attachment> copy(Authentication authentication, TrustedActor actor, Target target, ArtifactRef ref,
                                  R2dbcAiImages.Image image, Supplier<Mono<Void>> authorize, String predecessor) {
        CommandMeta meta = new CommandMeta(ContentDigests.key("article-image-attachment", target.articleId(),
                ref.artifactId(), ref.version(), predecessor), UUID.randomUUID().toString());
        return attachments.createAttachmentTicket(authentication, meta, target.scope(), "AI-" + ref.artifactId() + ".png",
                        image.type(), image.size(), image.digest())
                .flatMap(ticket -> {
                    String id = ticket.value().id();
                    return attachmentState(actor, target, id).flatMap(state -> {
                        if ("READY".equals(state.state()) && state.usable()) {
                            return Mono.just(new Attachment(target.scope(), id, ticket.value().name(), image.type(), image.size(),
                                    image.digest(), state.state(), state.version(), state.expiresAt()));
                        }
                        if (!state.usable()) {
                            return authorize.get().then(Mono.defer(() -> copy(authentication, actor, target, ref, image, authorize, id)));
                        }
                        return Mono.using(() -> DataBufferUtils.subscriberInputStream(images.previewBytes(image, authorize)
                                        .map(DefaultDataBufferFactory.sharedInstance::wrap), 1),
                                bytes -> attachments.completeAttachment(authentication, meta, target.scope(), id, bytes, image.size())
                                        .map(receipt -> receipt.value()), R2dbcArticleAiImageTransfer::close);
                    });
                }).flatMap(attachment -> authorize.get().thenReturn(attachment));
    }

    private static void close(InputStream stream) {
        try {
            stream.close();
        } catch (IOException failure) {
            throw new UncheckedIOException(failure);
        }
    }

    private Mono<AttachmentState> attachmentState(TrustedActor actor, Target target, String id) {
        return database.sql("""
                SELECT a.state, a.version, a.expires_at,
                       CASE WHEN a.state IN ('UPLOADING', 'READY')
                            AND (a.expires_at > UTC_TIMESTAMP(6) OR EXISTS (
                                SELECT 1 FROM arte_article_attachment_link l WHERE l.attachment_id = a.id))
                            THEN 1 ELSE 0 END AS usable
                FROM arte_article_attachment a
                WHERE a.id = :id AND a.tenant_id = :tenant AND a.workspace_id = :space AND a.owner_id = :owner
                """).bind("id", id).bind("tenant", target.scope().tenantId()).bind("space", target.scope().workspaceId())
                .bind("owner", actor.principal().subjectId())
                .map((row, metadata) -> new AttachmentState(row.get("state", String.class), row.get("version", Long.class),
                        row.get("expires_at", Instant.class), Integer.valueOf(1).equals(row.get("usable", Integer.class)))).one();
    }

    /**
     * 支持按已失效附件派生后续票据，并复用仍有效的文章附件。
     *
     * @author CYLJ126 ≧◔◡◔≦
     * @since 2026/12/3 16:45 ✾
     */
    private record AttachmentState(String state, long version, Instant expiresAt, boolean usable) {
    }
}
