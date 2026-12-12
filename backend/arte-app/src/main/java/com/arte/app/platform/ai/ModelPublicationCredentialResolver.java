package com.arte.app.platform.ai;

import com.arte.ai.application.model.ModelDraftChecks;
import com.arte.ai.common.execution.ExecutionContext;
import com.arte.ai.common.execution.ExecutionOwners;
import com.arte.ai.infrastructure.http.GenerationException;
import com.arte.ai.pojo.execution.Invocation;
import com.arte.ai.spi.credential.ConnectionCredentialResolver;
import com.arte.ai.spi.model.ModelCredentialCipher;
import com.arte.ai.spi.persistence.ExecutionReadStore;
import com.arte.core.pojo.reference.DefinitionRef;
import com.arte.core.spi.platform.PublicTransactionRunner;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.TransientDataAccessResourceException;
import org.springframework.transaction.CannotCreateTransactionException;
import reactor.core.publisher.Mono;

import java.time.Clock;
import java.util.List;
import java.util.Objects;

/**
 * 外发边界的数据库模型凭据解析器
 * <p>
 * 只为真实 RUNNING 调用解密精确发布固定的凭据代次；个人凭据限本人，租户凭据额外要求独立用途授权。
 * 再次检查当前身份、公共模型权限、政策、范围、发布和兼容预算；密钥仅存于本次 BearerCredential，不缓存或写回执。
 * 仅接受与数据库中已发布模型版本匹配的资源凭据引用。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/10/31 20:55 ✾
 */
public final class ModelPublicationCredentialResolver implements ConnectionCredentialResolver {

    private final ExecutionReadStore executions;
    private final ModelCredentialCipher cipher;
    private final R2dbcGenerationDispatchAuthorization authority;
    private final PublicTransactionRunner transactions;
    private final Clock clock;

    public ModelPublicationCredentialResolver(ExecutionReadStore executions, ModelCredentialCipher cipher,
                                              R2dbcGenerationDispatchAuthorization authority,
                                              PublicTransactionRunner transactions, Clock clock) {
        this.executions = executions;
        this.cipher = cipher;
        this.authority = authority;
        this.transactions = transactions;
        this.clock = clock;
    }

    @Override
    public Mono<BearerCredential> resolve(DefinitionRef secret, ExecutionContext context) {
        if (!secret.id().startsWith("model-resource-")) {
            return Mono.error(GenerationException.beforeSend("CREDENTIAL_NOT_AVAILABLE"));
        }
        return Mono.defer(() -> executions.snapshots(ExecutionOwners.from(context), List.of(context.executionId())))
                .flatMap(rows -> {
                    if (rows.size() != 1) {
                        return Mono.error(GenerationException.beforeSend("CREDENTIAL_NOT_AVAILABLE"));
                    }
                    Invocation invocation = rows.getFirst().invocation();
                    return transactions.required(() -> Mono.defer(() -> {
                        requireRunning(context, invocation);
                        return authority.requireCredential(secret, context, invocation);
                    })).map(credential -> new BearerCredential(
                            cipher.decrypt(credential, ModelDraftChecks.associatedData(credential))));
                }).onErrorMap(RuntimeException.class, ModelPublicationCredentialResolver::credentialFailure);
    }

    private static RuntimeException credentialFailure(RuntimeException failure) {
        if (failure instanceof GenerationException) return failure;
        Throwable cause = failure;
        for (int depth = 0; cause != null && depth < 16; depth++, cause = cause.getCause()) {
            if (cause instanceof DataAccessResourceFailureException
                    || cause instanceof TransientDataAccessResourceException
                    || cause instanceof CannotCreateTransactionException) {
                return GenerationException.transientBeforeSend("CREDENTIAL_AUTHORITY_UNAVAILABLE");
            }
        }
        return GenerationException.beforeSend("CREDENTIAL_NOT_AVAILABLE");
    }

    private void requireRunning(ExecutionContext context, Invocation invocation) {
        ExecutionContext stored = invocation.request().context();
        if (invocation.state() != Invocation.State.RUNNING || !stored.executionId().equals(context.executionId())
                || !ExecutionOwners.from(stored).equals(ExecutionOwners.from(context)) || !Objects.equals(stored.releaseRef(), context.releaseRef())
                || !Objects.equals(stored.budgetRef(), context.budgetRef()) || context.deadline().isAfter(stored.deadline())
                || !stored.authorization().scopes().containsAll(context.authorization().scopes())
                || !context.authorization().scopes().contains("ai:invoke") || !clock.instant().isBefore(context.deadline())) {
            throw GenerationException.beforeSend("CREDENTIAL_NOT_AVAILABLE");
        }
    }

}
