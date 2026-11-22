package com.arte.app.web.controller.platform;

import com.arte.ainew.api.model.ModelPublicationService;
import com.arte.ainew.pojo.model.ModelPublications;
import com.arte.ainew.pojo.model.ModelResourceVersion;
import com.arte.app.platform.identity.PlatformAuthenticatedExecutor;
import com.arte.app.platform.ai.R2dbcModelAclOperations;
import com.arte.app.platform.ai.R2dbcModelPublicationCommands;
import com.arte.app.web.platform.ModelPublicationPayload.PublishRequest;
import com.arte.app.web.platform.ModelPublicationPayload.StatusRequest;
import com.arte.app.web.platform.ModelResourcePayload;
import com.arte.app.web.platform.PlatformHttpContext;
import com.arte.app.web.platform.PlatformHttpViews;
import com.arte.core.enums.ResultCodeEnum;
import com.arte.core.pojo.ResultContext;
import com.arte.core.pojo.platform.CommandMeta;
import com.arte.core.pojo.platform.CommandReceipt;
import org.springframework.web.server.ServerWebExchange;
import jakarta.validation.Valid;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;
import reactor.core.publisher.Mono;

import java.util.Locale;

/**
 * 实际模型发布 HTTP 入口
 * <p>
 * 沿用当前认证及模型动作权限，响应不包含内部连接或密钥内容。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/10/31 20:55 ✾
 */
@RestController
@RequestMapping("/ai-new/model-resource")
@PreAuthorize("isAuthenticated()")
@ConditionalOnProperty(prefix = "arte.ai-new-model-publication", name = "enabled", havingValue = "true")
public class ModelPublicationController {

    private final PlatformAuthenticatedExecutor executor;
    private final ModelPublicationService publications;
    private final R2dbcModelAclOperations reactiveModels;
    private final R2dbcModelPublicationCommands reactivePublications;

    public ModelPublicationController(PlatformAuthenticatedExecutor executor, ModelPublicationService publications) {
        this(executor, publications, null, null);
    }

    @Autowired
    public ModelPublicationController(R2dbcModelAclOperations reactiveModels, R2dbcModelPublicationCommands reactivePublications) {
        this(null, null, reactiveModels, reactivePublications);
    }

    private ModelPublicationController(PlatformAuthenticatedExecutor executor, ModelPublicationService publications,
                                       R2dbcModelAclOperations reactiveModels, R2dbcModelPublicationCommands reactivePublications) {
        this.executor = executor;
        this.publications = publications;
        this.reactiveModels = reactiveModels;
        this.reactivePublications = reactivePublications;
    }

    @PostMapping("/publishModel")
    public Mono<ResultContext<CommandReceipt<ModelResourcePayload.Version>>> publish(Authentication auth, @Valid @RequestBody PublishRequest request,
                                                                                     @RequestHeader("Idempotency-Key") String key, ServerWebExchange http, Locale locale) {
        CommandMeta meta = new CommandMeta(key, PlatformHttpContext.traceId(http));
        var ref = ModelResourcePayload.ref(request.scope(), request.resourceId());
        Mono<CommandReceipt<ModelResourceVersion>> published = reactivePublications == null
                ? executor.call(auth, actor -> publications.publish(actor, meta, request.scope(), ref, request.expectedVersion(), request.draftVersion(),
                        request.credentialVersion(), request.validationId(), request.planRef(), request.catalogRevision()))
                : reactivePublications.publish(auth, new R2dbcModelPublicationCommands.Publish(meta, request.scope(), ref, request.expectedVersion(),
                        request.draftVersion(), request.credentialVersion(), request.validationId(), request.planRef(), request.catalogRevision()));
        return published.map(receipt -> PlatformHttpViews.receipt(receipt, ModelResourcePayload.Version::from))
                .map(value -> ResultContext.success(value, ResultCodeEnum.SUCCESS, locale));
    }

    @PostMapping("/getModelPublicationStatus")
    public Mono<ResultContext<ModelPublications.Status>> status(Authentication auth, @Valid @RequestBody StatusRequest request, Locale locale) {
        var ref = ModelResourcePayload.ref(request.scope(), request.resourceId());
        Mono<ModelPublications.Status> status = reactiveModels == null
                ? executor.call(auth, actor -> publications.status(actor, request.scope(), ref, request.binding()))
                : reactiveModels.publicationStatus(auth, request.scope(), ref, request.binding());
        return status.map(value -> ResultContext.success(value, ResultCodeEnum.SUCCESS, locale));
    }
}
