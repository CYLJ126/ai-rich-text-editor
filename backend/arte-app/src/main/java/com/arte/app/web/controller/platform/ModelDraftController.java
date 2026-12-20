package com.arte.app.web.controller.platform;

import com.arte.ai.api.model.ModelDraftService;
import com.arte.ai.api.model.ModelResourceService;
import com.arte.ai.pojo.model.ModelDrafts.*;
import com.arte.ai.pojo.model.ModelListFilter;
import com.arte.ai.pojo.model.ModelResourceCommands;
import com.arte.ai.spi.gateway.ModelGateway;
import com.arte.ai.spi.model.ModelConnectionValidator;
import com.arte.ai.spi.model.ModelCredentialCipher;
import com.arte.app.platform.ai.R2dbcModelAclOperations;
import com.arte.app.platform.ai.R2dbcModelValidationService;
import com.arte.app.platform.identity.PlatformAuthenticatedExecutor;
import com.arte.app.web.platform.ModelDraftPayload.*;
import com.arte.app.web.platform.ModelResourcePayload;
import com.arte.app.web.platform.PlatformHttpContext;
import com.arte.app.web.platform.PlatformHttpViews;
import com.arte.core.enums.ResultCodeEnum;
import com.arte.core.enums.platform.PlatformErrorCodeEnum;
import com.arte.core.exception.platform.PlatformException;
import com.arte.core.pojo.ResultContext;
import com.arte.core.pojo.platform.CommandMeta;
import com.arte.core.pojo.platform.CommandReceipt;
import com.arte.core.pojo.platform.Scope;
import jakarta.validation.Valid;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;

import java.util.List;
import java.util.Locale;

/**
 * 个人模型配置准备的 HTTP 入口，提供可读模型列表、连接模板、草稿、个人凭据维护和连接验证接口。
 * <p>
 * 沿用已认证会话，由 PlatformAuthenticatedExecutor 在有界数据库线程重新核验当前账号及稳定主体，
 * 再调用应用服务完成成员、资源和凭据责任检查；请求中的空间或资源 ID 只用于定位，不代表授权。
 * 所有写命令使用调用方提供的幂等键，追踪信息由服务端生成，公开响应不包含密钥、密文或内部验证依据。
 * <p>
 * 连接验证先受理并原子领取，领取事务提交后才执行网络探测，完成时再进入数据库线程复核和保存结果。
 * 重复请求只确认已有状态，不重复已经领取的探测；验证成功不发布模型、不调整预算，也不授予聊天执行资格。
 * 仅当模型管理、AI 及公共身份／持久化／空间开关全部启用时注册本控制器。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/10/31 15:55 ✾
 */
@RestController
@RequestMapping("/ai/model-draft")
@PreAuthorize("isAuthenticated()")
@ConditionalOnProperty(name = "arte.ai.enabled", havingValue = "true")
public class ModelDraftController {

    private final PlatformAuthenticatedExecutor executor;
    private final ModelDraftService service;
    private final ModelResourceService models;
    private final ModelConnectionValidator validator;
    private final R2dbcModelAclOperations reactiveModels;
    private final ModelCredentialCipher credentialCipher;
    private final ObjectProvider<ModelGateway> gateways;
    private final R2dbcModelValidationService reactiveValidation;
    private final boolean publicationEnabled;

    public ModelDraftController(PlatformAuthenticatedExecutor executor, ModelDraftService service, ModelConnectionValidator validator, ModelResourceService models) {
        this(executor, service, validator, models, null, null, null, null, false);
    }

    @Autowired
    public ModelDraftController(ModelConnectionValidator validator, R2dbcModelAclOperations reactiveModels,
                                ModelCredentialCipher credentialCipher, ObjectProvider<ModelGateway> gateways,
                                R2dbcModelValidationService reactiveValidation,
                                @Value("${arte.ai.enabled:false}") boolean publicationEnabled) {
        this(null, null, validator, null, reactiveModels, credentialCipher, gateways, reactiveValidation, publicationEnabled);
    }

    private ModelDraftController(PlatformAuthenticatedExecutor executor, ModelDraftService service, ModelConnectionValidator validator,
                                 ModelResourceService models, R2dbcModelAclOperations reactiveModels, ModelCredentialCipher credentialCipher,
                                 ObjectProvider<ModelGateway> gateways, R2dbcModelValidationService reactiveValidation, boolean publicationEnabled) {
        this.executor = executor;
        this.service = service;
        this.models = models;
        this.validator = validator;
        this.reactiveModels = reactiveModels;
        this.credentialCipher = credentialCipher;
        this.gateways = gateways;
        this.reactiveValidation = reactiveValidation;
        this.publicationEnabled = publicationEnabled;
    }

    /**
     * 查询本批可读模型元数据；允许空列表带后续游标，不返回隐藏模型总数。
     */
    @PostMapping("/listModelResources")
    public Mono<ResultContext<ModelListView>> list(Authentication auth, @Valid @RequestBody ListRequest request, Locale locale) {
        var filter = new ModelListFilter(request.search(), request.modelKind(), request.state());
        if (reactiveModels != null) {
            return reactiveModels.managedModels(auth, request.scope(), request.cursor(), request.size(), filter, credentialCipher)
                    .map(page -> new ModelListView(page.records().stream().map(model -> ModelResourcePayload.Resource.from(model.resource())
                            .withActions(model.actions())).toList(), page.nextCursor()))
                    .map(value -> ok(value, locale));
        }
        return executor.call(auth, actor -> {
            ModelList page = service.list(actor, request.scope(), request.cursor(), request.size(), filter);
            return new ModelListView(page.records().stream().map(model -> ModelResourcePayload.Resource.from(model)
                    .withActions(models.actions(actor, request.scope(), model.resource()))).toList(), page.nextCursor());
        }).map(value -> ok(value, locale));
    }

    /**
     * 返回当前范围允许选择的审核模板引用、供应商及协议，不返回连接地址或平台密钥。
     */
    @PostMapping("/listConnectionTemplates")
    public Mono<ResultContext<List<TemplateView>>> templates(Authentication auth, @Valid @RequestBody ModelResourcePayload.ScopeRequest request, Locale locale) {
        Mono<List<TemplateView>> templates = reactiveModels == null
                ? executor.call(auth, actor -> service.templates(actor, request.scope()))
                : reactiveModels.connectionTemplates(auth, request.scope());
        return templates.map(value -> ok(value, locale));
    }

    /**
     * 读取当前配置草稿及脱敏凭据状态；模型身份存在但尚未保存草稿时 draft 为空。
     */
    @PostMapping("/getModelDraft")
    public Mono<ResultContext<DraftView>> get(Authentication auth, @Valid @RequestBody ModelResourcePayload.GetRequest request, Locale locale) {
        var ref = ModelResourcePayload.ref(request.scope(), request.resourceId());
        Mono<DraftView> draft = reactiveModels == null
                ? executor.call(auth, actor -> service.get(actor, request.scope(), ref))
                : reactiveModels.managedDraft(auth, request.scope(), ref, publicationEnabled);
        return draft.map(value -> ok(value, locale));
    }

    /**
     * 按草稿期望版本和幂等键保存待发布配置，不修改已有模型发布。
     */
    @PostMapping("/saveModelDraft")
    public Mono<ResultContext<CommandReceipt<Draft>>> save(Authentication auth, @Valid @RequestBody SaveRequest request,
                                                           @RequestHeader("Idempotency-Key") String key, ServerWebExchange http, Locale locale) {
        var scope = request.scope();
        var ref = ModelResourcePayload.ref(scope, request.resourceId());
        var command = meta(key, http);
        var settings = request.settings().value();
        Mono<CommandReceipt<Draft>> saved = reactiveModels == null
                ? executor.call(auth, actor -> service.save(actor, command, scope, ref, request.expectedVersion(), request.name(), settings))
                : reactiveModels.saveDraft(auth, command, scope, ref, request.expectedVersion(), request.name(), settings, gateways.getIfAvailable());
        return saved.map(value -> ok(value, locale));
    }

    @PostMapping("/createModelDraft")
    public Mono<ResultContext<CommandReceipt<CreatedDraft>>> createDraft(Authentication auth, @Valid @RequestBody CreateDraftRequest request,
                                                                         @RequestHeader("Idempotency-Key") String key, ServerWebExchange http, Locale locale) {
        var command = new ModelResourceCommands.Create(meta(key, http), request.scope(), request.name(), request.modelKind());
        if (reactiveModels == null || !publicationEnabled) {
            return Mono.error(new PlatformException(PlatformErrorCodeEnum.CAPABILITY_NOT_ENABLED, command.meta().traceId()));
        }
        return reactiveModels.createModelDraft(auth, command, request.settings().value(), gateways.getIfAvailable())
                .map(receipt -> PlatformHttpViews.receipt(receipt, value -> new CreatedDraft(
                        ModelResourcePayload.Resource.from(value.model()).withActions(value.actions()), value.draft())))
                .map(value -> ok(value, locale));
    }

    /**
     * 首次提供或由原责任主体替换个人凭据；明文仅交给受控加密流程，回执只返回脱敏状态。
     */
    @PostMapping("/replaceModelCredential")
    public Mono<ResultContext<CommandReceipt<CredentialView>>> replace(Authentication auth, @Valid @RequestBody CredentialRequest request,
                                                                       @RequestHeader("Idempotency-Key") String key, ServerWebExchange http, Locale locale) {
        var scope = request.scope();
        var ref = ModelResourcePayload.ref(scope, request.resourceId());
        var command = meta(key, http);
        var kind = request.credentialKind() == null ? null : CredentialKind.valueOf(request.credentialKind());
        if (reactiveModels != null) {
            return reactiveModels.replaceCredential(auth, command, scope, ref, request.expectedVersion(), request.token(), kind,
                    credentialCipher, gateways.getIfAvailable()).map(value -> ok(value, locale));
        }
        return executor.call(auth, actor -> kind == null
                ? service.replaceCredential(actor, command, scope, ref, request.expectedVersion(), request.token())
                : service.replaceCredential(actor, command, scope, ref, request.expectedVersion(), request.token(), kind))
                .map(value -> ok(value, locale));
    }

    /**
     * 由原责任主体撤销凭据；退出空间后也可撤销，但不因此恢复读取权限。
     */
    @PostMapping("/revokeModelCredential")
    public Mono<ResultContext<CommandReceipt<CredentialView>>> revoke(Authentication auth, @Valid @RequestBody RevokeRequest request,
                                                                      @RequestHeader("Idempotency-Key") String key, ServerWebExchange http, Locale locale) {
        var scope = request.scope();
        var ref = ModelResourcePayload.ref(scope, request.resourceId());
        var command = meta(key, http);
        Mono<CommandReceipt<CredentialView>> revoked = reactiveModels == null
                ? executor.call(auth, actor -> service.revokeCredential(actor, command, scope, ref, request.expectedVersion()))
                : reactiveModels.revokeCredential(auth, command, scope, ref, request.expectedVersion());
        return revoked.map(value -> ok(value, locale));
    }

    @PostMapping("/setWorkspaceModelCredentialUse")
    public Mono<ResultContext<CommandReceipt<CredentialView>>> setWorkspaceCredentialUse(Authentication auth,
            @Valid @RequestBody WorkspaceCredentialUseRequest request, @RequestHeader("Idempotency-Key") String key,
            ServerWebExchange http, Locale locale) {
        var scope = request.scope();
        return reactiveModels.setWorkspaceCredentialUse(auth, meta(key, http), scope, ModelResourcePayload.ref(scope, request.resourceId()),
                request.credentialVersion(), request.approvalVersion(), request.approved()).map(value -> ok(value, locale));
    }

    /**
     * 受理并尝试唯一领取指定版本的验证，在事务外探测后返回原始受理回执及独立的当前状态。
     * 未领取到探测输入时只查询已有记录，不自动重新发起网络请求。
     */
    @PostMapping("/validateModelDraft")
    public Mono<ResultContext<ValidationResponse>> validate(Authentication auth, @Valid @RequestBody ValidateRequest request,
                                                            @RequestHeader("Idempotency-Key") String key, ServerWebExchange http, Locale locale) {
        var scope = request.scope();
        var ref = ModelResourcePayload.ref(scope, request.resourceId());
        var command = meta(key, http);
        ModelGateway gateway = reactiveValidation == null ? null : gateways.getIfAvailable();
        Mono<CommandReceipt<Validation>> accepted = reactiveValidation == null
                ? executor.call(auth, actor -> service.requestValidation(actor, command, scope, ref, request.draftVersion(), request.credentialVersion()))
                : reactiveValidation.request(auth, command, scope, ref, request.draftVersion(), request.credentialVersion(), gateway);
        return accepted.flatMap(receipt -> {
            String id = receipt.value().id();
            Mono<Probe> claimed = reactiveValidation == null
                    ? executor.call(auth, actor -> service.claimValidation(actor, scope, id)).flatMap(Mono::justOrEmpty)
                    : reactiveValidation.claim(auth, scope, id, credentialCipher, gateway);
            return claimed.flatMap(probe -> {
                        // 领取事务已提交，探测随后在事务外执行。
                        var unavailable = new ProbeResult(false, "REMOTE_UNAVAILABLE");
                        return validator.validate(probe).defaultIfEmpty(unavailable).onErrorReturn(unavailable)
                                .flatMap(result -> reactiveValidation == null
                                        ? executor.call(auth, actor -> service.completeValidation(actor, scope, id, result))
                                        : reactiveValidation.complete(auth, scope, id, result, gateway));
                    })
                    .switchIfEmpty(Mono.defer(() -> validationStatus(auth, scope, id, gateway)))
                    .map(value -> ok(new ValidationResponse(PlatformHttpViews.receipt(receipt, ValidationView::from), ValidationView.from(value)), locale));
        });
    }

    /**
     * 查询原请求者仍有权查看的验证状态，必要时标记失效，不发起网络探测。
     */
    @PostMapping("/getModelValidation")
    public Mono<ResultContext<ValidationView>> validation(Authentication auth, @Valid @RequestBody ValidationRequest request, Locale locale) {
        ModelGateway gateway = reactiveValidation == null ? null : gateways.getIfAvailable();
        return validationStatus(auth, request.scope(), request.validationId(), gateway).map(value -> ok(ValidationView.from(value), locale));
    }

    private Mono<Validation> validationStatus(Authentication auth, Scope scope, String id, ModelGateway gateway) {
        return reactiveValidation == null ? executor.call(auth, actor -> service.validation(actor, scope, id))
                : reactiveValidation.status(auth, scope, id, gateway);
    }

    private static CommandMeta meta(String key, ServerWebExchange http) {
        return new CommandMeta(key, PlatformHttpContext.traceId(http));
    }

    private static <T> ResultContext<T> ok(T value, Locale locale) {
        return ResultContext.success(value, ResultCodeEnum.SUCCESS, locale);
    }
}
