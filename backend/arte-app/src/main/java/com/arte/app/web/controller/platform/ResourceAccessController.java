package com.arte.app.web.controller.platform;

import com.arte.app.platform.ai.R2dbcModelAclOperations;
import com.arte.app.platform.ai.R2dbcBudgetReviewAuthorization;
import com.arte.app.platform.identity.PlatformAuthenticatedExecutor;
import com.arte.app.web.platform.PlatformHttpContext;
import com.arte.app.web.platform.PlatformHttpViews;
import com.arte.app.web.platform.ResourceAccessPayload;
import com.arte.app.web.platform.ResourceAccessPayload.*;
import com.arte.article.contract.ArticleOrganization.Container;
import com.arte.article.spi.ArticleRevisionCommands;
import com.arte.article.spi.ArticleWritingQueries;
import com.arte.core.api.access.AuthorizationService;
import com.arte.core.api.access.ResourceAccessService;
import com.arte.core.enums.ResultCodeEnum;
import com.arte.core.enums.access.ResourceVisibilityEnum;
import com.arte.core.enums.platform.PlatformErrorCodeEnum;
import com.arte.core.exception.platform.PlatformException;
import com.arte.core.pojo.ResultContext;
import com.arte.core.pojo.access.AccessDecision;
import com.arte.core.pojo.access.AccessRequest;
import com.arte.core.pojo.access.ResourceAccessCommands;
import com.arte.core.pojo.access.ResourceAccessViews;
import com.arte.core.pojo.access.ResourceAccessViews.AccessView;
import com.arte.core.pojo.access.ResourceAccessViews.GrantView;
import com.arte.core.pojo.access.ResourceRef;
import com.arte.core.pojo.platform.CommandMeta;
import com.arte.core.pojo.platform.CommandReceipt;
import com.arte.core.pojo.platform.PageQuery;
import com.arte.core.pojo.platform.PageResult;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;
import reactor.core.publisher.Mono;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;

import static com.arte.core.constant.platform.PlatformResourceTypes.ARTICLE;
import static com.arte.core.constant.platform.PlatformResourceTypes.ARTICLE_FOLDER;
import static com.arte.core.constant.platform.PlatformResourceTypes.BUDGET_ACCOUNT;
import static com.arte.core.constant.platform.PlatformResourceTypes.COLLECTION;
import static com.arte.core.constant.platform.PlatformResourceTypes.MODEL;

/**
 * 公共资源 ACL 查询、授权及展示检查；复用公共应用服务，不实现另一套权限算法。
 * 请求只定位目标及变更意图，主体来自当前受信会话；成员代次、真实归属和授权来源由服务端核验。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/10/31 15:00 ✾
 */
@RestController
@RequestMapping("/resource/access")
@PreAuthorize("isAuthenticated()")
@ConditionalOnProperty(prefix = "arte", name = {"platform.identity.enabled", "platform.persistence.enabled", "platform.workspace.enabled"}, havingValue = "true")
public class ResourceAccessController {

    private final PlatformAuthenticatedExecutor executor;
    private final ResourceAccessService resources;
    private final AuthorizationService authorization;
    private final ObjectProvider<ArticleRevisionCommands> articles;
    private final ObjectProvider<ArticleWritingQueries> articleQueries;
    private final ObjectProvider<R2dbcModelAclOperations> models;
    private final ObjectProvider<R2dbcBudgetReviewAuthorization> budgets;

    public ResourceAccessController(PlatformAuthenticatedExecutor executor, ResourceAccessService resources,
                                    @Qualifier("platformAuthorizationService") AuthorizationService authorization) {
        this(executor, resources, authorization, null, null, null, null);
    }

    @Autowired
    public ResourceAccessController(PlatformAuthenticatedExecutor executor, ResourceAccessService resources,
                                    @Qualifier("platformAuthorizationService") AuthorizationService authorization,
                                    ObjectProvider<ArticleRevisionCommands> articles, ObjectProvider<ArticleWritingQueries> articleQueries,
                                    ObjectProvider<R2dbcModelAclOperations> models, ObjectProvider<R2dbcBudgetReviewAuthorization> budgets) {
        this.executor = executor;
        this.resources = resources;
        this.authorization = authorization;
        this.articles = articles;
        this.articleQueries = articleQueries;
        this.models = models;
        this.budgets = budgets;
    }

    /**
     * 当前 ACL 管理者读取访问模式及后续写入所需的 CAS 版本。
     */
    @PostMapping("/getResourceAccess")
    public Mono<ResultContext<Access>> getResourceAccess(Authentication auth, @Valid @RequestBody GetRequest request, Locale locale) {
        var scope = request.target().scope();
        var ref = request.target().ref();
        var article = articleQueries(ref);
        var model = modelAcl(ref);
        var budget = budgetAcl(ref);
        Mono<AccessView> result;
        if (article != null) {
            result = article.managedResourceAccess(auth, new Container(scope, ref));
        } else if (model != null) {
            result = model.get(auth, scope, ref);
        } else if (budget != null) {
            result = budget.managedAccess(auth, scope, ref);
        } else {
            result = executor.call(auth, actor -> resources.getAccess(actor, scope, ref));
        }
        return result.map(Access::from)
                .map(value -> ResultContext.success(value, ResultCodeEnum.SUCCESS, locale));
    }

    /**
     * 分页结果仅向当前 ACL 管理者公开，不返回内部成员代次。
     */
    @PostMapping("/listResourceGrants")
    public Mono<ResultContext<PageResult<Grant>>> listResourceGrants(Authentication auth, @Valid @RequestBody ListRequest request, Locale locale) {
        var scope = request.target().scope();
        var ref = request.target().ref();
        var page = new PageQuery(request.current(), request.size());
        var article = articleQueries(ref);
        var model = modelAcl(ref);
        var budget = budgetAcl(ref);
        Mono<PageResult<GrantView>> result;
        if (article != null) {
            result = article.shareGrants(auth, new Container(scope, ref), page, false);
        } else if (model != null) {
            result = model.list(auth, scope, ref, page);
        } else if (budget != null) {
            result = budget.managedGrants(auth, scope, ref, page);
        } else {
            result = executor.call(auth, actor -> resources.listGrants(actor, scope, ref, page));
        }
        return result.map(value -> PlatformHttpViews.page(value, Grant::from))
                .map(value -> ResultContext.success(value, ResultCodeEnum.SUCCESS, locale));
    }

    /**
     * 每个动作独立授权；实际委派权限、政策、成员资格和期限在原事务内重新核验。
     */
    @PostMapping("/grantResourceAccess")
    public Mono<ResultContext<CommandReceipt<GrantResult>>> grantResourceAccess(Authentication auth, @Valid @RequestBody GrantRequest request,
                                                                                @RequestHeader("Idempotency-Key") String key, HttpServletRequest http, Locale locale) {
        ResourceAccessCommands.GrantResource command = new ResourceAccessCommands.GrantResource(meta(key, http), request.target().scope(), request.target().ref(),
                request.expectedAclVersion(), request.recipient().recipient(request.target().scope()), ResourceAccessPayload.actionSet(request.actions()), request.expiresAt());
        var article = articleCommands(command.resource());
        var model = modelAcl(command.resource());
        var budget = budgetAcl(command.resource());
        Mono<CommandReceipt<ResourceAccessViews.GrantResult>> receipt;
        if (article != null) {
            receipt = article.grantShare(auth, command);
        } else if (model != null) {
            receipt = model.grant(auth, command);
        } else if (budget != null) {
            receipt = budget.grant(auth, command);
        } else {
            receipt = executor.call(auth, actor -> resources.grant(actor, command));
        }
        return receipt.map(value -> PlatformHttpViews.receipt(value, GrantResult::from))
                .map(value -> ResultContext.success(value, ResultCodeEnum.SUCCESS, locale));
    }

    /**
     * 只撤销指定来源记录，不删除其他独立允许项。
     */
    @PostMapping("/revokeResourceGrant")
    public Mono<ResultContext<CommandReceipt<Void>>> revokeResourceGrant(Authentication auth, @Valid @RequestBody RevokeRequest request,
                                                                         @RequestHeader("Idempotency-Key") String key, HttpServletRequest http, Locale locale) {
        ResourceAccessCommands.RevokeGrant command = new ResourceAccessCommands.RevokeGrant(meta(key, http), request.target().scope(), request.target().ref(),
                request.grantId(), request.expectedAclVersion(), request.expectedGrantVersion());
        var article = articleCommands(command.resource());
        var model = modelAcl(command.resource());
        var budget = budgetAcl(command.resource());
        Mono<CommandReceipt<Void>> receipt;
        if (article != null) {
            receipt = article.revokeShare(auth, command, false);
        } else if (model != null) {
            receipt = model.revoke(auth, command);
        } else if (budget != null) {
            receipt = budget.revoke(auth, command);
        } else {
            receipt = executor.call(auth, actor -> resources.revoke(actor, command));
        }
        return receipt
                .map(value -> ResultContext.success(value, ResultCodeEnum.SUCCESS, locale));
    }

    /**
     * 完整替换共享模式规则；EXPLICIT 必须提交空规则，不清除独立主体授权。
     */
    @PostMapping("/changeResourceVisibility")
    public Mono<ResultContext<CommandReceipt<Access>>> changeResourceVisibility(Authentication auth, @Valid @RequestBody VisibilityRequest request,
                                                                                @RequestHeader("Idempotency-Key") String key, HttpServletRequest http, Locale locale) {
        ResourceAccessCommands.ChangeVisibility command = new ResourceAccessCommands.ChangeVisibility(meta(key, http), request.target().scope(), request.target().ref(),
                request.expectedAclVersion(), ResourceVisibilityEnum.valueOf(request.visibility()), request.sharedGrants().stream().map(value -> value.toGrant(request.target().scope())).toList());
        if (BUDGET_ACCOUNT.equals(command.resource().type())) {
            return Mono.error(new PlatformException(PlatformErrorCodeEnum.ACCESS_DENIED, "resource-acl"));
        }
        var article = articleCommands(command.resource());
        var model = modelAcl(command.resource());
        Mono<CommandReceipt<AccessView>> receipt;
        if (article != null) {
            receipt = article.changeShareVisibility(auth, command);
        } else if (model != null) {
            receipt = model.changeVisibility(auth, command);
        } else {
            receipt = executor.call(auth, actor -> resources.changeVisibility(actor, command));
        }
        return receipt.map(value -> PlatformHttpViews.receipt(value, Access::from))
                .map(value -> ResultContext.success(value, ResultCodeEnum.SUCCESS, locale));
    }

    /**
     * 当前资源动作展示检查；返回值不授予后续写入权。
     */
    @PostMapping("/checkResourceAccess")
    public Mono<ResultContext<CheckResult>> checkResourceAccess(Authentication auth, @Valid @RequestBody CheckRequest request, Locale locale) {
        AccessRequest target = request.request();
        var model = modelAcl(target.resource());
        var decision = model == null ? executor.call(auth, actor -> authorization.check(actor, target))
                : model.check(auth, List.of(target)).map(List::getFirst);
        return decision.map(value -> CheckResult.from(request, value))
                .map(value -> ResultContext.success(value, ResultCodeEnum.SUCCESS, locale));
    }

    /**
     * 最多 100 项，保留输入顺序；任一权威故障使整批失败。
     */
    @PostMapping("/batchCheckResourceAccess")
    public Mono<ResultContext<List<CheckResult>>> batchCheckResourceAccess(Authentication auth, @Valid @RequestBody BatchRequest request, Locale locale) {
        List<AccessRequest> targets = request.requests().stream().map(CheckRequest::request).toList();
        var model = !targets.isEmpty() && targets.stream().allMatch(target -> MODEL.equals(target.resource().type()))
                ? modelAcl(targets.getFirst().resource()) : null;
        var decisions = model == null ? executor.call(auth, actor -> authorization.batchCheck(actor, targets)) : model.check(auth, targets);
        return decisions.map(values -> checked(request.requests(), values))
                .map(value -> ResultContext.success(value, ResultCodeEnum.SUCCESS, locale));
    }

    private static List<CheckResult> checked(List<CheckRequest> requests, List<AccessDecision> decisions) {
        if (decisions.size() != requests.size()) {
            throw new PlatformException(PlatformErrorCodeEnum.AUTHORITY_UNAVAILABLE, "resource-access");
        }
        List<CheckResult> results = new ArrayList<>();
        for (int i = 0; i < decisions.size(); i++) {
            results.add(CheckResult.from(requests.get(i), decisions.get(i)));
        }
        return List.copyOf(results);
    }

    private static CommandMeta meta(String key, HttpServletRequest request) {
        return new CommandMeta(key, PlatformHttpContext.traceId(request));
    }

    private ArticleRevisionCommands articleCommands(ResourceRef ref) {
        return articles != null && articleResource(ref) ? articles.getIfAvailable() : null;
    }

    private ArticleWritingQueries articleQueries(ResourceRef ref) {
        return articleQueries != null && articleResource(ref) ? articleQueries.getIfAvailable() : null;
    }

    private R2dbcModelAclOperations modelAcl(ResourceRef ref) {
        return models != null && MODEL.equals(ref.type()) ? models.getIfAvailable() : null;
    }

    private R2dbcBudgetReviewAuthorization budgetAcl(ResourceRef ref) {
        return budgets != null && BUDGET_ACCOUNT.equals(ref.type()) ? budgets.getIfAvailable() : null;
    }

    private static boolean articleResource(ResourceRef ref) {
        return Set.of(ARTICLE, ARTICLE_FOLDER, COLLECTION).contains(ref.type());
    }
}
