package com.arte.ai.context;

import com.arte.ai.common.execution.ExecutionAuthorization;
import com.arte.ai.common.execution.ExecutionContext;
import com.arte.ai.spi.auth.AiControlConfigurationSource;
import com.arte.ai.spi.auth.ExecutionAuthorizationResolver;
import com.arte.ai.spi.auth.ExecutionPreparationAuthorizationResolver;
import com.arte.ai.spi.auth.ExecutionReadAuthorizationResolver;
import com.arte.core.diagnostics.OperationObservation;
import com.arte.core.diagnostics.RequestObservation;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.authentication.AuthenticationCredentialsNotFoundException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import reactor.core.publisher.Mono;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;

/**
 * 认证入口的上下文工厂
 * <p>
 * 显式注入权威授权解析器，不自动注册或修改旧认证链路。
 * <p>
 * <ol>
 *     <li>支持入口已经提供的身份，以及订阅时从响应式 SecurityContext 提取身份；</li>
 *     <li>不保存 Authentication 或在线用户对象；</li>
 *     <li>无身份、空解析结果或范围不一致均拒绝。</li>
 * * </ol>
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/10/4 20:50 ✾
 */
public final class ExecutionContextFactory {

    private final ExecutionAuthorizationResolver authorizationResolver;
    private final Clock clock;

    public ExecutionContextFactory(ExecutionAuthorizationResolver authorizationResolver, Clock clock) {
        this.authorizationResolver = Objects.requireNonNull(authorizationResolver, "authorizationResolver");
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    /**
     * 使用入口已捕获的认证身份准备当前配置和指定权限，适用于业务应用组合。
     */
    public <T> Mono<T> prepare(Authentication captured, ExecutionContextRequest request, Function<ExecutionContext, Mono<T>> work) {
        return prepare(captured, request, null, work);
    }

    /**
     * 重提原业务操作时复用最初的绝对截止时间，同时按当前身份重新授权。
     */
    public <T> Mono<T> prepare(Authentication captured, ExecutionContextRequest request, Instant fixedDeadline,
                               Function<ExecutionContext, Mono<T>> work) {
        return prepare(captured, request, fixedDeadline, false, work);
    }

    public <T> Mono<T> preparePreview(Authentication captured, ExecutionContextRequest request, Function<ExecutionContext, Mono<T>> work) {
        return prepare(captured, request, null, true, work);
    }

    private <T> Mono<T> prepare(Authentication captured, ExecutionContextRequest request, Instant fixedDeadline,
                                boolean preview, Function<ExecutionContext, Mono<T>> work) {
        if (!(authorizationResolver instanceof ExecutionPreparationAuthorizationResolver preparations)
                || captured == null || !captured.isAuthenticated() || captured instanceof AnonymousAuthenticationToken) {
            return create(captured, request, fixedDeadline).flatMap(work).timeout(request.timeout());
        }
        String name = captured.getName();
        if (name == null || name.isBlank()) {
            return Mono.error(new AuthenticationCredentialsNotFoundException("Authenticated identity is required"));
        }
        return Mono.defer(() -> {
            AtomicReference<ExecutionPreparationAuthorizationResolver.Preparation> prepared = new AtomicReference<ExecutionPreparationAuthorizationResolver.Preparation>();
            ExecutionContextFactory scoped = new ExecutionContextFactory((authenticatedName, tenant, workspace, scopes) ->
                    (preview ? preparations.preparePreview(authenticatedName, tenant, workspace, scopes)
                            : preparations.prepare(authenticatedName, tenant, workspace, scopes))
                            .doOnNext(prepared::set)
                            .map(ExecutionPreparationAuthorizationResolver.Preparation::authorization), clock);
            return scoped.create(UsernamePasswordAuthenticationToken.authenticated(name, null, List.of()), request, fixedDeadline)
                    .flatMap(context -> ControlPreparation.use(context,
                            new AiControlConfigurationSource.PreparedConfiguration(
                                    prepared.get().configuration(), prepared.get().catalogRevision()), work));
        }).timeout(request.timeout());
    }

    /**
     * 从可信入口捕获的认证身份准备一次只读操作。
     */
    public <T> Mono<T> read(Authentication captured, ExecutionContextRequest request, boolean includeConfiguration,
                            Function<ExecutionContext, Mono<T>> work) {
        if (!(authorizationResolver instanceof ExecutionReadAuthorizationResolver reads)) {
            return create(captured, request).flatMap(work).timeout(request.timeout());
        }
        if (captured == null || !captured.isAuthenticated() || captured instanceof AnonymousAuthenticationToken) {
            return create(captured, request).flatMap(work);
        }
        // 与 create 一样，只复制入口验证后的名称，订阅闭包不持有在线用户或 Authentication。
        String name = captured.getName();
        if (name == null || name.isBlank()) {
            return Mono.error(new AuthenticationCredentialsNotFoundException("Authenticated identity is required"));
        }
        return Mono.defer(() -> {
            AtomicReference<ExecutionReadAuthorizationResolver.Snapshot> snapshot = new AtomicReference<ExecutionReadAuthorizationResolver.Snapshot>();
            ExecutionContextFactory scoped = new ExecutionContextFactory((authenticatedName, tenant, workspace, scopes) ->
                    reads.readSnapshot(authenticatedName, tenant, workspace, scopes, includeConfiguration)
                            .doOnNext(snapshot::set).map(ExecutionReadAuthorizationResolver.Snapshot::authorization), clock);
            return scoped.create(UsernamePasswordAuthenticationToken.authenticated(name, null, List.of()), request)
                    .flatMap(context -> ReadOperationSnapshot.use(context, snapshot.get(), work));
        }).timeout(request.timeout());
    }

    public Mono<ExecutionContext> createReactive(ExecutionContextRequest request) {
        return ReactiveSecurityContextHolder.getContext()
                .switchIfEmpty(Mono.error(new AuthenticationCredentialsNotFoundException("Authenticated identity is required")))
                .flatMap(security -> create(security.getAuthentication(), request));
    }

    /**
     * 根据已认证身份、执行上下文请求参数创建执行上下文
     * <p>
     * 验证已认证身份，生成执行 ID 和跟踪 ID，解析授权引用。
     *
     * @param authentication 已认证身份
     * @param request        执行上下文请求参数
     * @return 执行上下文 Mono 流
     */
    public Mono<ExecutionContext> create(Authentication authentication, ExecutionContextRequest request) {
        return create(authentication, request, null);
    }

    /** 只核验入口身份与执行范围，供下游负责完整准备的已登记命令使用。 */
    public Mono<ExecutionContext> create(Authentication authentication, ExecutionContextRequest request, Instant fixedDeadline) {
        Objects.requireNonNull(request, "request");
        if (authentication == null || !authentication.isAuthenticated() || authentication instanceof AnonymousAuthenticationToken) {
            return Mono.error(new AuthenticationCredentialsNotFoundException("Authenticated identity is required"));
        }
        // 只捕获验证后的名称，后续不读取可变 Authentication 或 ThreadLocal。
        String authenticatedName = authentication.getName();
        if (authenticatedName == null || authenticatedName.isBlank()) {
            return Mono.error(new AuthenticationCredentialsNotFoundException("Authenticated identity is required"));
        }
        String executionId = UUID.randomUUID().toString();
        String traceId = request.traceId() == null ? UUID.randomUUID().toString().replace("-", "") : request.traceId();
        Instant maximum = clock.instant().plus(request.timeout());
        Instant deadline = fixedDeadline == null || maximum.isBefore(fixedDeadline) ? maximum : fixedDeadline;
        // 先解析并验证授权引用，再创建执行上下文
        Mono<ExecutionAuthorization> authorized = RequestObservation.initialAuthorization(authorize(authenticatedName,
                request.tenantId(), request.workspaceId(), request.scopes(), deadline));
        RequestObservation observation = RequestObservation.current();
        // 仅 TOOL 提交／预览增加入口分段；已有 HTTP 初始授权汇总继续独立统计。
        boolean tool = observation != null && ("/ai/tool/invokeTool".equals(observation.path)
                || "/ai/tool/previewInvocation".equals(observation.path));
        Mono<ExecutionAuthorization> entryAuthorization = tool
                ? OperationObservation.observe("ENTRY_AUTHORIZATION", executionId, traceId, deadline, ignored -> authorized) : authorized;
        return entryAuthorization.map(authorization -> new ExecutionContext(executionId, traceId,
                authorization, deadline, null, request.budgetRef(), request.releaseRef(), request.idempotencyKey()));
    }

    /**
     * 从可信执行记录重建上下文，保留身份、关联与总期限，并更新授权引用。
     * <p>
     * 调用方必须先验证 Worker 服务身份、任务领取归属及记录完整性；此方法不能暴露为
     * 接收客户端 ExecutionContext 的接口，也不读取或恢复旧进程的取消对象。
     * 持久化取消状态由执行控制层核对，重建上下文本身不授权重新发送外部副作用。
     */
    public Mono<ExecutionContext> restore(ExecutionContext persisted) {
        Objects.requireNonNull(persisted, "persisted");
        ExecutionAuthorization original = persisted.authorization();
        return authorize(original.principal().subjectName(), original.tenantId(), original.workspaceId(), original.scopes(), persisted.deadline())
                .map(authorization -> {
                    if (!original.principal().equals(authorization.principal())) {
                        throw new AccessDeniedException("Persisted execution identity has changed");
                    }
                    return new ExecutionContext(persisted.executionId(), persisted.traceId(), authorization,
                            persisted.deadline(), persisted.parentExecutionId(), persisted.budgetRef(),
                            persisted.releaseRef(), persisted.idempotencyKey());
                });
    }

    /**
     * 根据请求参数解析授权引用
     * <p>
     * 解析授权引用，并验证授权引用是否匹配请求参数，验证授权引用是否在有效期内。
     *
     * @param authenticatedName 已认证名称（从 Spring Security 获取来的）
     * @param tenantId          Tenant ID
     * @param workspaceId       Workspace ID
     * @param scopes            请求的权限上限
     * @param deadline          执行截止时间
     * @return 授权引用 Mono 流
     */
    private Mono<ExecutionAuthorization> authorize(String authenticatedName, String tenantId,
                                                   String workspaceId, Set<String> scopes, Instant deadline) {
        return Mono.defer(() -> {
                    Duration remaining = Duration.between(clock.instant(), deadline);
                    if (remaining.isNegative() || remaining.isZero()) {
                        return Mono.error(new TimeoutException("Execution deadline exceeded during authorization"));
                    }
                    // 根据请求参数解析授权引用，得到 ExecutionAuthorization 对象
                    return authorizationResolver.resolve(authenticatedName, tenantId, workspaceId, scopes).timeout(remaining);
                })
                .switchIfEmpty(Mono.error(new AccessDeniedException("Execution authorization was not resolved")))
                .map(authorization -> {
                    // 验证授权引用是否匹配请求参数
                    if (!authenticatedName.equals(authorization.principal().subjectName())
                            || !tenantId.equals(authorization.tenantId())
                            || !workspaceId.equals(authorization.workspaceId())
                            || !scopes.containsAll(authorization.scopes())) {
                        throw new AccessDeniedException("Resolved authorization does not match requested scope");
                    }
                    // 验证授权引用是否在有效期内
                    if (!clock.instant().isBefore(deadline)) {
                        throw reactor.core.Exceptions.propagate(new TimeoutException("Execution deadline exceeded during authorization"));
                    }
                    return authorization;
                });
    }
}
