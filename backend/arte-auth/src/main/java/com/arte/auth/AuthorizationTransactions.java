package com.arte.auth;

import java.time.Instant;
import java.security.Principal;
import java.util.Set;
import java.util.function.Function;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.security.authentication.AuthenticationProvider;
import org.springframework.security.core.Authentication;
import org.springframework.security.oauth2.core.OAuth2AuthenticationException;
import org.springframework.security.oauth2.core.OAuth2Error;
import org.springframework.security.oauth2.core.OAuth2ErrorCodes;
import org.springframework.security.oauth2.core.endpoint.OAuth2AuthorizationRequest;
import org.springframework.security.oauth2.server.authorization.OAuth2Authorization;
import org.springframework.security.oauth2.server.authorization.OAuth2AuthorizationService;
import org.springframework.security.oauth2.server.authorization.authentication.OAuth2AuthorizationCodeAuthenticationToken;
import org.springframework.security.oauth2.server.authorization.authentication.OAuth2AuthorizationCodeRequestAuthenticationException;
import org.springframework.security.oauth2.server.authorization.authentication.OAuth2AuthorizationCodeRequestAuthenticationToken;
import org.springframework.security.oauth2.server.authorization.authentication.OAuth2AuthorizationConsentAuthenticationToken;
import org.springframework.security.oauth2.server.authorization.authentication.OAuth2ClientAuthenticationToken;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionException;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 在框架同意和换码 Provider 外建立 MySQL 提交边界，HTTP 响应只读取提交后的结果。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/12/04 ✾
 */
@Component
final class AuthorizationTransactions {
    private static final Logger LOG = LoggerFactory.getLogger(AuthorizationTransactions.class);
    private final TransactionTemplate transaction;
    private final OAuth2AuthorizationService authorizations;
    private final OAuthGrants grants;
    private final AccountAuthority accounts;
    private final AuthorizationSettings settings;

    AuthorizationTransactions(PlatformTransactionManager transactions, OAuth2AuthorizationService authorizations,
            OAuthGrants grants, AccountAuthority accounts, AuthorizationSettings settings) {
        this.transaction = new TransactionTemplate(transactions);
        this.transaction.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        this.authorizations = authorizations;
        this.grants = grants;
        this.accounts = accounts;
        this.settings = settings;
    }

    AuthenticationProvider wrapConsent(AuthenticationProvider framework) {
        return wrap(framework, request -> commit(() -> consent(framework,
                (OAuth2AuthorizationConsentAuthenticationToken) request), true));
    }

    AuthenticationProvider wrapExchange(AuthenticationProvider framework) {
        return wrap(framework, request -> commit(() -> exchange(framework,
                (OAuth2AuthorizationCodeAuthenticationToken) request), false));
    }

    private Authentication commit(java.util.function.Supplier<Outcome> work, boolean consent) {
        Outcome outcome;
        try {
            outcome = transaction.execute(status -> work.get());
        } catch (DataAccessException | TransactionException failure) {
            LOG.warn("OAuth storage operation failed operation={} type={}", consent ? "consent" : "exchange",
                    failure.getClass().getSimpleName());
            if (consent) {
                throw consentError(OAuth2ErrorCodes.SERVER_ERROR);
            }
            throw new OAuth2AuthenticationException(OAuth2ErrorCodes.SERVER_ERROR);
        }
        if (outcome.grant() != null) {
            LOG.info("OAuth grant transition grant={} state={}", outcome.grant(), outcome.transition());
        }
        if (outcome.error() != null) {
            throw outcome.error();
        }
        return outcome.result();
    }

    private Outcome consent(AuthenticationProvider framework, OAuth2AuthorizationConsentAuthenticationToken request) {
        String authorizationId = grants.consentAuthorization(request.getState(), true);
        Authentication principal = (Authentication) request.getPrincipal();
        long epoch = accounts.epoch(principal);
        OAuth2Authorization authorization = authorizationId == null ? null : authorizations.findById(authorizationId);
        OAuth2AuthorizationRequest originalRequest = authorization == null ? null : authorization.getAttribute(OAuth2AuthorizationRequest.class.getName());
        AuthorizationSettings.InteractiveResource resource = originalRequest == null ? null :
                settings.resource(request.getClientId(), originalRequest.getAdditionalParameters().get("resource"), originalRequest.getScopes());
        if (resource == null || epoch < 0 || !authorization.getPrincipalName().equals(principal.getName())
                || !request.getClientId().equals(authorization.getRegisteredClientId())
                || !(authorization.getAttribute(Principal.class.getName()) instanceof Authentication original)
                || accounts.epoch(original) != epoch
                || !accounts.current(principal.getName(), epoch, true)) {
            throw consentError(OAuth2ErrorCodes.INVALID_REQUEST);
        }
        OAuthGrants.Client client = grants.client(request.getClientId(), true);
        if (client == null || !client.enabled()) {
            throw consentError(OAuth2ErrorCodes.UNAUTHORIZED_CLIENT);
        }
        if (request.getScopes().isEmpty()) {
            try {
                framework.authenticate(request);
                throw new IllegalStateException("Denied consent returned an authorization code");
            } catch (OAuth2AuthorizationCodeRequestAuthenticationException denied) {
                if (!OAuth2ErrorCodes.ACCESS_DENIED.equals(denied.getError().getErrorCode())) {
                    throw denied;
                }
                return Outcome.rejected(denied);
            }
        }
        if (!Set.of(resource.scope()).equals(request.getScopes())
                || !(request.getAdditionalParameters().get("workspace") instanceof String workspace)
                || workspace.isBlank() || workspace.length() > 256) {
            throw consentError(OAuth2ErrorCodes.INVALID_REQUEST);
        }
        AccountAuthority.Membership membership = accounts.lockWorkspace(principal.getName(), workspace);
        if (membership == null) {
            throw consentError(OAuth2ErrorCodes.ACCESS_DENIED);
        }
        OAuth2AuthorizationCodeRequestAuthenticationToken response =
                (OAuth2AuthorizationCodeRequestAuthenticationToken) framework.authenticate(request);
        OAuthGrants.Grant grant = grants.pending(authorizationId, response.getAuthorizationCode().getTokenValue(),
                principal.getName(), epoch, request.getClientId(), client.epoch(), resource.uri(), resource.scope(), membership);
        return Outcome.accepted(response, grant.id(), "pending");
    }

    private Outcome exchange(AuthenticationProvider framework, OAuth2AuthorizationCodeAuthenticationToken request) {
        OAuth2ClientAuthenticationToken principal = (OAuth2ClientAuthenticationToken) request.getPrincipal();
        Object resource = request.getAdditionalParameters().get("resource");
        if (settings.resources().stream().noneMatch(item -> item.client().equals(principal.getName()) && item.uri().equals(resource))) {
            throw new OAuth2AuthenticationException("invalid_target");
        }
        OAuthGrants.Grant grant = grants.lockCode(request.getCode());
        if (grant == null || "REVOKED".equals(grant.state()) || !grant.client().equals(principal.getName())
                || settings.resource(grant.client(), resource, Set.of(grant.scope())) == null || !grant.resource().equals(resource)) {
            throw invalidGrant();
        }
        OAuth2Authorization authorization = authorizations.findById(grant.authorization());
        OAuth2AuthorizationRequest original = authorization == null ? null :
                authorization.getAttribute(OAuth2AuthorizationRequest.class.getName());
        if (original == null || !settings.callback().toString().equals(request.getRedirectUri())
                || !original.getRedirectUri().equals(request.getRedirectUri())) {
            throw invalidGrant();
        }
        if ("ACTIVE".equals(grant.state())) {
            try {
                framework.authenticate(request);
                throw new IllegalStateException("Consumed authorization code was accepted");
            } catch (OAuth2AuthenticationException replay) {
                if (!OAuth2ErrorCodes.INVALID_GRANT.equals(replay.getError().getErrorCode())) {
                    throw replay;
                }
                grants.revoke(grant.id(), grant.subject(), "code_replay");
                return Outcome.rejected(replay, grant.id(), "code_replay");
            }
        }
        boolean accountActive = accounts.current(grant.subject(), grant.accountEpoch(), true);
        OAuthGrants.Client client = grants.client(grant.client(), true);
        if (!accountActive || client == null || !client.enabled() || client.epoch() != grant.clientEpoch()
                || !grant.expires().isAfter(Instant.now().plusSeconds(300))
                || !grant.holds(accounts.lockWorkspace(grant.subject(), grant.workspace()))) {
            grants.revoke(grant.id(), grant.subject(), "authority_changed");
            return Outcome.rejected(invalidGrant(), grant.id(), "authority_changed");
        }
        Authentication result = framework.authenticate(request);
        grants.activate(grant);
        return Outcome.accepted(result, grant.id(), "active");
    }

    static OAuth2AuthorizationCodeRequestAuthenticationException consentError(String code) {
        return new OAuth2AuthorizationCodeRequestAuthenticationException(new OAuth2Error(code), null);
    }

    private static OAuth2AuthenticationException invalidGrant() {
        return new OAuth2AuthenticationException(OAuth2ErrorCodes.INVALID_GRANT);
    }

    private static AuthenticationProvider wrap(AuthenticationProvider delegate, Function<Authentication, Authentication> action) {
        return new AuthenticationProvider() {
            @Override
            public Authentication authenticate(Authentication authentication) {
                return action.apply(authentication);
            }

            @Override
            public boolean supports(Class<?> type) {
                return delegate.supports(type);
            }
        };
    }

    private record Outcome(Authentication result, OAuth2AuthenticationException error, String grant, String transition) {
        static Outcome accepted(Authentication result, String grant, String transition) {
            return new Outcome(result, null, grant, transition);
        }

        static Outcome rejected(OAuth2AuthenticationException error) {
            return new Outcome(null, error, null, null);
        }

        static Outcome rejected(OAuth2AuthenticationException error, String grant, String transition) {
            return new Outcome(null, error, grant, transition);
        }
    }
}
