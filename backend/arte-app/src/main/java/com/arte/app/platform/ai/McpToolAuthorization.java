package com.arte.app.platform.ai;

import com.arte.ai.common.execution.ExecutionContext;
import com.arte.ai.common.execution.ExecutionPrincipal;
import com.arte.app.platform.article.ArticleMcpGrants;
import com.arte.app.platform.article.ArticleMcpOAuthProperties;
import com.arte.core.pojo.platform.Scope;
import java.time.Clock;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;

import static com.arte.app.platform.article.ArticleMcpOAuthProperties.TOOL_CLIENT;
import static com.arte.app.platform.article.ArticleMcpOAuthProperties.TOOL_PATH;
import static com.arte.app.platform.article.ArticleMcpOAuthProperties.TOOL_SCOPE;

/**
 * 以原 OAuth 授权引用复核工具执行身份、空间和期限。持久化记录只保存引用。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/12/04 ✾
 */
@Component
@ConditionalOnProperty(name = {"arte.ai.enabled", "arte.article.mcp.oauth.tools-enabled"}, havingValue = "true")
public final class McpToolAuthorization {
    private static final String PREFIX = "oauth-mcp-tool:";
    private final ArticleMcpOAuthProperties properties;
    private final ObjectProvider<ArticleMcpGrants> authority;
    private final Clock clock;

    public McpToolAuthorization(ArticleMcpOAuthProperties properties, ObjectProvider<ArticleMcpGrants> authority,
            @Qualifier("aiClock") Clock clock) {
        this.properties = properties;
        this.authority = authority;
        this.clock = clock;
    }

    static boolean delegated(ExecutionContext context) {
        return context.authorization().grantRef().startsWith(PREFIX);
    }

    static String reference(String grantId) {
        return PREFIX + grantId;
    }

    public Mono<Void> require(ExecutionContext context) {
        return Mono.defer(() -> {
            if (!properties.toolsEnabled() || !delegated(context) || !clock.instant().isBefore(context.deadline())) {
                return Mono.error(new ArticleMcpGrants.InvalidGrant());
            }
            String id = context.authorization().grantRef().substring(PREFIX.length());
            ExecutionPrincipal principal = context.authorization().principal();
            Scope scope = new Scope(context.authorization().tenantId(), context.authorization().workspaceId());
            if (!id.matches("[a-f0-9-]{36}") || principal.kind() != ExecutionPrincipal.Kind.USER) {
                return Mono.error(new ArticleMcpGrants.InvalidGrant());
            }
            ArticleMcpGrants.TokenFacts facts = new ArticleMcpGrants.TokenFacts(id, principal.subjectId(), TOOL_CLIENT,
                    properties.resource(TOOL_PATH), TOOL_SCOPE, context.deadline());
            return authority.getObject().current(facts).filter(grant -> scope.equals(grant.scope())
                            && principal.subjectName().equals(grant.accountName()) && clock.instant().isBefore(context.deadline()))
                    .switchIfEmpty(Mono.error(ArticleMcpGrants.InvalidGrant::new)).then();
        });
    }
}
