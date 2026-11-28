package com.arte.app.web.controller.platform;

import com.arte.ainew.api.model.ModelDraftService;
import com.arte.ainew.pojo.model.ModelDrafts;
import com.arte.ainew.spi.gateway.ModelGateway;
import com.arte.ainew.spi.model.ModelCredentialCipher;
import com.arte.app.platform.ai.R2dbcModelAclOperations;
import com.arte.app.platform.identity.PlatformAuthenticatedExecutor;
import com.arte.app.web.platform.ModelPublicationPayload.OptionsRequest;
import com.arte.app.web.platform.ModelDraftPayload.CreationPlansRequest;
import com.arte.app.web.platform.ModelResourcePayload;
import com.arte.core.enums.ResultCodeEnum;
import com.arte.core.enums.platform.PlatformErrorCodeEnum;
import com.arte.core.exception.platform.PlatformException;
import com.arte.core.pojo.ResultContext;
import jakarta.validation.Valid;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Mono;

import java.util.Locale;

/**
 * 普通模型管理者读取受信方案
 * <p>
 * 不要求其具有平台审核或预算资格。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/03 12:50 ✾
 */
@RestController
@RequestMapping("/ai-new/model-draft")
@PreAuthorize("isAuthenticated()")
@ConditionalOnProperty(prefix = "arte.ai-new-model-publication", name = "enabled", havingValue = "true")
public class ReviewedModelPlanController {

    private final PlatformAuthenticatedExecutor executor;
    private final ModelDraftService publications;
    private final R2dbcModelAclOperations reactiveModels;
    private final ModelCredentialCipher cipher;
    private final ObjectProvider<ModelGateway> gateways;

    public ReviewedModelPlanController(PlatformAuthenticatedExecutor executor, ModelDraftService publications) {
        this.executor = executor;
        this.publications = publications;
        this.reactiveModels = null;
        this.cipher = null;
        this.gateways = null;
    }

    @Autowired
    public ReviewedModelPlanController(R2dbcModelAclOperations reactiveModels, ModelCredentialCipher cipher, ObjectProvider<ModelGateway> gateways) {
        this.executor = null;
        this.publications = null;
        this.reactiveModels = reactiveModels;
        this.cipher = cipher;
        this.gateways = gateways;
    }

    @PostMapping("/listReviewedModelPlans")
    public Mono<ResultContext<ModelDrafts.ReviewedPlanList>> options(Authentication auth, @Valid @RequestBody OptionsRequest request, Locale locale) {
        var ref = ModelResourcePayload.ref(request.scope(), request.resourceId());
        Mono<ModelDrafts.ReviewedPlanList> options = reactiveModels == null
                ? executor.call(auth, actor -> publications.plans(actor, request.scope(), ref, request.cursor(), request.size()))
                : reactiveModels.reviewedPlans(auth, request.scope(), ref, request.cursor(), request.size(), cipher, gateways.getIfAvailable());
        return options.map(value -> ResultContext.success(value, ResultCodeEnum.SUCCESS, locale));
    }

    @PostMapping("/listModelCreationPlans")
    public Mono<ResultContext<ModelDrafts.ReviewedPlanList>> creationPlans(Authentication auth, @Valid @RequestBody CreationPlansRequest request,
                                                                           Locale locale) {
        if (reactiveModels == null)
            return Mono.error(new PlatformException(PlatformErrorCodeEnum.CAPABILITY_NOT_ENABLED, null));
        return reactiveModels.creationPlans(auth, request.scope(), request.modelKind(), request.cursor(), request.size(), cipher, gateways.getIfAvailable())
                .map(value -> ResultContext.success(value, ResultCodeEnum.SUCCESS, locale));
    }

}
