package com.arte.article.application;

import com.arte.article.contract.ArticleCollaboration.Attachment;
import com.arte.article.contract.ArticleFailure;
import com.arte.article.infrastructure.ArticleRemoteImages;
import com.arte.article.infrastructure.ArticleRemoteImages.Image;
import com.arte.core.application.platform.DefaultCommandExecutor.Result;
import com.arte.core.pojo.access.ResourceRef;
import com.arte.core.pojo.platform.CommandMeta;
import com.arte.core.pojo.platform.CommandReceipt;
import com.arte.core.pojo.platform.Scope;
import com.arte.core.pojo.platform.TrustedActor;
import com.arte.core.pojo.workspace.TenantPolicy;
import com.arte.core.pojo.workspace.WorkspacePolicy;
import com.arte.core.spi.workspace.PolicyStore;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import static com.arte.article.application.ArticleOrganizationCommands.request;
import static com.arte.article.contract.ArticleCollaboration.ATTACHMENT_RESULT;
import static com.arte.article.contract.ArticleErrorCode.*;
import static com.arte.core.constant.platform.PlatformActions.ARTICLE_ATTACHMENT_CREATE;
import static com.arte.core.constant.platform.PlatformActions.ARTICLE_ATTACHMENT_READ;
import static com.arte.core.constant.platform.PlatformResourceTypes.*;

/**
 * 将经校验的远程图片导入为私有文章附件。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/12 12:50 ✾
 */
public final class ArticleRemoteImageService {

    private final ArticleRemoteImages download;
    private final ArticleDeliveryService delivery;
    private final ArticleAttachmentService attachments;
    private final ArticleOrganizationCommands commands;
    private final PolicyStore policies;

    public ArticleRemoteImageService(ArticleRemoteImages download, ArticleDeliveryService delivery,
                                     ArticleAttachmentService attachments, ArticleOrganizationCommands commands,
                                     PolicyStore policies) {
        this.download = download;
        this.delivery = delivery;
        this.attachments = attachments;
        this.commands = commands;
        this.policies = policies;
    }

    public Image fetch(TrustedActor actor, Scope scope, String url) {
        if (!commands.allows(actor, scope, workspace(scope), ARTICLE_ATTACHMENT_CREATE)) {
            throw new ArticleFailure(REMOTE_IMAGE_ATTACHMENT_DENIED);
        }
        return download.fetch(url, hosts(scope, false));
    }

    public CommandReceipt<Attachment> accept(TrustedActor actor, Scope scope, CommandMeta meta, String url, Image image) {
        String digest = ArticleAnchors.digest(image.payload());
        ArticleAttachmentService.inspect(image.mediaType(), image.payload());
        return commands.execute(actor, scope, meta, "article:attachment:remote", ATTACHMENT_RESULT, Attachment.class,
                List.of(ArticleAnchors.digest(url.getBytes(StandardCharsets.UTF_8))),
                List.of(request(scope, workspace(scope), ARTICLE_ATTACHMENT_CREATE)), value -> {
                    requireHosts(scope, image);
                    commands.requireCurrent(actor, scope, new ResourceRef(scope.tenantId(),
                            ARTICLE_ATTACHMENT, value.id()), ARTICLE_ATTACHMENT_READ);
                }, operation -> {
                    requireHosts(scope, image);
                    String ext = image.mediaType().substring("image/".length());
                    CommandMeta nested = new CommandMeta(operation, meta.traceId());
                    Attachment ticket = attachments.ticket(actor, scope, nested, "remote-image." + ext,
                            image.mediaType(), image.payload().length, digest).value();
                    Attachment ready = attachments.complete(actor, scope, nested, ticket.id(), image.payload()).value();
                    return new Result<>(ready, ready.version());
                });
    }

    private void requireHosts(Scope scope, Image image) {
        if (!hosts(scope, true).containsAll(image.hosts())) {
            throw new ArticleFailure(REMOTE_IMAGE_HOST_DENIED);
        }
    }

    private Set<String> hosts(Scope scope, boolean current) {
        Optional<TenantPolicy> tenant = current ? policies.findCurrentTenantPolicy(scope.tenantId()) : policies.findTenantPolicy(scope.tenantId());
        Optional<WorkspacePolicy> workspace = current ? policies.findCurrentWorkspacePolicy(scope) : policies.findWorkspacePolicy(scope);
        if (tenant.filter(policy -> policy.rules().egressTypes().contains(ARTICLE)).isEmpty()
                || workspace.filter(policy -> policy.rules().egressTypes().contains(ARTICLE)).isEmpty()) {
            throw new ArticleFailure(REMOTE_IMAGE_EGRESS_DENIED);
        }
        return delivery.current(scope, current).remoteImageHosts();
    }

    private static ResourceRef workspace(Scope scope) {
        return new ResourceRef(scope.tenantId(), WORKSPACE, scope.workspaceId());
    }
}
