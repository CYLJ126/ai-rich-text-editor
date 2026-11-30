package com.arte.app.web.controller.platform;

import com.arte.ai.pojo.model.ModelPublications;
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
import jakarta.validation.Valid;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ServerWebExchange;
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
@RequestMapping("/ai/model-resource")
@PreAuthorize("isAuthenticated()")
@ConditionalOnProperty(name = "arte.ai.enabled", havingValue = "true")
public class ModelPublicationController {

    private final R2dbcModelAclOperations models;
    private final R2dbcModelPublicationCommands publications;

    public ModelPublicationController(R2dbcModelAclOperations models, R2dbcModelPublicationCommands publications) {
        this.models = models;
        this.publications = publications;
    }

    @PostMapping("/publishModel")
    public Mono<ResultContext<CommandReceipt<ModelResourcePayload.Version>>> publish(Authentication auth, @Valid @RequestBody PublishRequest request,
                                                                                     @RequestHeader("Idempotency-Key") String key, ServerWebExchange http, Locale locale) {
        CommandMeta meta = new CommandMeta(key, PlatformHttpContext.traceId(http));
        var ref = ModelResourcePayload.ref(request.scope(), request.resourceId());
        return publications.publish(auth, new R2dbcModelPublicationCommands.Publish(meta, request.scope(), ref,
                        request.expectedVersion(), request.draftVersion(), request.credentialVersion(), request.validationId(),
                        request.planRef(), request.catalogRevision()))
                .map(receipt -> PlatformHttpViews.receipt(receipt, ModelResourcePayload.Version::from))
                .map(value -> ResultContext.success(value, ResultCodeEnum.SUCCESS, locale));
    }

    @PostMapping("/getModelPublicationStatus")
    public Mono<ResultContext<ModelPublications.Status>> status(Authentication auth, @Valid @RequestBody StatusRequest request, Locale locale) {
        var ref = ModelResourcePayload.ref(request.scope(), request.resourceId());
        return models.publicationStatus(auth, request.scope(), ref, request.binding())
                .map(value -> ResultContext.success(value, ResultCodeEnum.SUCCESS, locale));
    }
}
