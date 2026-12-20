package com.arte.app.web.controller.platform;

import com.arte.ai.pojo.model.ModelDrafts;
import com.arte.ai.pojo.model.ModelSharingPolicy;
import com.arte.app.platform.ai.R2dbcModelAclOperations;
import com.arte.app.web.platform.ModelResourcePayload;
import com.arte.app.web.platform.PlatformHttpContext;
import com.arte.app.web.platform.PlatformHttpViews;
import com.arte.app.web.platform.StrictPlatformRequest;
import com.arte.core.enums.ResultCodeEnum;
import com.arte.core.pojo.ResultContext;
import com.arte.core.pojo.platform.*;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;

import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * 租户模型和凭据用途的受信管理入口；不返回密钥及成员代次。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/01 19:25 ✾
 */
@RestController
@RequestMapping("/ai/model-sharing")
@PreAuthorize("isAuthenticated()")
@ConditionalOnProperty(name = "arte.ai.enabled", havingValue = "true")
public class ModelSharingController {

    private final R2dbcModelAclOperations queries;

    public ModelSharingController(R2dbcModelAclOperations queries) {
        this.queries = queries;
    }

    public record Get(@NotNull Scope scope, @NotBlank String resourceId) implements StrictPlatformRequest {
    }

    public record UpdateScopes(@NotNull Scope scope, @NotBlank String resourceId, @NotNull @Min(0) Long expectedVersion,
                               @NotNull @Size(max = 256) List<@NotBlank @Size(max = 256) String> workspaceIds) implements StrictPlatformRequest {
    }

    public record UpdateConsumers(@NotNull Scope scope, @NotBlank String resourceId,
                                  @NotNull @Min(0) Long expectedVersion,
                                  @NotNull @Min(1) Long credentialVersion,
                                  @NotNull @Size(max = 256) List<@NotBlank @Size(max = 256) String> subjectIds) implements StrictPlatformRequest {
    }

    public record Policy(String resourceId, Scope scope, List<String> workspaceIds, long credentialVersion,
                         List<String> subjectIds, long version) {
        static Policy from(ModelSharingPolicy p) {
            return new Policy(p.resource().resourceId(), p.managementScope(), p.workspaceIds().stream().sorted().toList(),
                    p.credentialVersion(), p.consumers().keySet().stream().sorted().toList(), p.version());
        }
    }

    public record View(Policy policy, ModelDrafts.CredentialView credential, boolean mayManageScopes, boolean mayExpand) {
    }

    public record Members(@NotNull Scope scope, @Min(1) Long current) implements StrictPlatformRequest {
        public Members {
            current = current == null ? 1 : current;
        }
    }

    public record Member(String subjectId, String displayName, String role, String state) {
    }

    private <T> ResultContext<T> ok(T value, Locale locale) {
        return ResultContext.success(value, ResultCodeEnum.SUCCESS, locale);
    }

    private CommandMeta meta(String key, ServerWebExchange http) {
        return new CommandMeta(key, PlatformHttpContext.traceId(http));
    }

    private Set<String> unique(List<String> values) {
        if (Set.copyOf(values).size() != values.size()) {
            throw new IllegalArgumentException("Duplicate sharing target");
        }
        return Set.copyOf(values);
    }

    @PostMapping("/listTenantModelMembers")
    public Mono<ResultContext<PageResult<Member>>> members(Authentication auth, @Valid @RequestBody Members request, Locale locale) {
        var page = new PageQuery(request.current(), 100);
        return queries.sharingMembers(auth, request.scope(), page).map(values -> ok(PlatformHttpViews.page(values,
                value -> new Member(value.subjectId(), value.displayName(), value.role().name(), value.state().name())), locale));
    }

    @PostMapping("/getModelSharing")
    public Mono<ResultContext<View>> get(Authentication auth, @Valid @RequestBody Get request, Locale locale) {
        var ref = ModelResourcePayload.ref(request.scope(), request.resourceId());
        return queries.managedSharing(auth, request.scope(), ref)
                .map(value -> ok(new View(Policy.from(value.policy()), value.credential(), value.mayManageScopes(), value.mayExpand()), locale));
    }

    @PostMapping("/updateModelUseScopes")
    public Mono<ResultContext<CommandReceipt<Policy>>> scopes(Authentication auth, @Valid @RequestBody UpdateScopes request,
                                                              @RequestHeader("Idempotency-Key") String key, ServerWebExchange http, Locale locale) {
        Set<String> targets = unique(request.workspaceIds());
        var meta = meta(key, http);
        var ref = ModelResourcePayload.ref(request.scope(), request.resourceId());
        return queries.updateUseScopes(auth, meta, request.scope(), ref, request.expectedVersion(), targets)
                .map(receipt -> ok(PlatformHttpViews.receipt(receipt, Policy::from), locale));
    }

    @PostMapping("/updateModelCredentialConsumers")
    public Mono<ResultContext<CommandReceipt<Policy>>> consumers(Authentication auth, @Valid @RequestBody UpdateConsumers request,
                                                                 @RequestHeader("Idempotency-Key") String key, ServerWebExchange http, Locale locale) {
        Set<String> targets = unique(request.subjectIds());
        var meta = meta(key, http);
        var ref = ModelResourcePayload.ref(request.scope(), request.resourceId());
        return queries.updateCredentialConsumers(auth, meta, request.scope(), ref, request.expectedVersion(), request.credentialVersion(), targets)
                .map(receipt -> ok(PlatformHttpViews.receipt(receipt, Policy::from), locale));
    }
}
