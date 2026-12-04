package com.arte.auth;

import jakarta.servlet.http.HttpServletRequest;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.security.oauth2.core.endpoint.OAuth2AuthorizationRequest;
import org.springframework.security.oauth2.server.authorization.OAuth2Authorization;
import org.springframework.security.oauth2.server.authorization.OAuth2AuthorizationService;
import org.springframework.security.web.csrf.CsrfToken;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.util.HtmlUtils;

/**
 * 授权登录、工作空间同意及当前用户的单笔授权撤销页面。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/12/04 ✾
 */
@Controller
final class AuthorizationPages {
    private static final Logger LOG = LoggerFactory.getLogger(AuthorizationPages.class);
    private final AccountAuthority accounts;
    private final OAuthGrants grants;
    private final AuthorizationSettings settings;
    private final OAuth2AuthorizationService authorizations;

    AuthorizationPages(AccountAuthority accounts, OAuthGrants grants, AuthorizationSettings settings,
            OAuth2AuthorizationService authorizations) {
        this.accounts = accounts;
        this.grants = grants;
        this.settings = settings;
        this.authorizations = authorizations;
    }

    @GetMapping("/oauth2/login")
    ResponseEntity<String> login(HttpServletRequest request, @RequestParam(required = false) String error) {
        String message = error == null ? "" : "<p role=alert>登录失败，请检查账号或密码。</p>";
        return page("登录 ARTE", message + """
                <form method="post" action="/oauth2/login">
                %s
                <p><label>账号 <input name="username" autocomplete="username" maxlength="64" required></label></p>
                <p><label>密码 <input name="password" type="password" autocomplete="current-password" required></label></p>
                <button type="submit">登录</button></form>
                """.formatted(csrf(request)));
    }

    @GetMapping("/oauth2/consent")
    ResponseEntity<String> consent(HttpServletRequest request, Authentication user,
            @RequestParam("client_id") String clientId, @RequestParam String state) {
        String authorizationId = grants.consentAuthorization(state, false);
        OAuth2Authorization authorization = authorizationId == null ? null : authorizations.findById(authorizationId);
        OAuth2AuthorizationRequest original = authorization == null ? null : authorization.getAttribute(OAuth2AuthorizationRequest.class.getName());
        AuthorizationSettings.InteractiveResource resource = original == null ? null :
                settings.resource(clientId, original.getAdditionalParameters().get("resource"), original.getScopes());
        if (resource == null || !authorization.getPrincipalName().equals(user.getName()) || !clientId.equals(authorization.getRegisteredClientId())) {
            return ResponseEntity.badRequest().build();
        }
        List<AccountAuthority.Membership> workspaces = accounts.workspaces(user.getName());
        StringBuilder form = new StringBuilder("""
                <p>%s</p>
                <form method="post" action="/oauth2/authorize">
                %s%s%s
                """.formatted(escape(resource.description()), csrf(request), hidden("client_id", clientId), hidden("state", state)));
        if (workspaces.isEmpty()) {
            form.append("<p>当前账号没有可授权的工作空间。</p>");
        } else {
            form.append("<label>工作空间 <select name=workspace required><option value=''>请选择</option>");
            for (AccountAuthority.Membership membership : workspaces) {
                form.append("<option value=\"").append(escape(membership.workspace())).append("\">")
                        .append(escape(membership.name())).append(" · ").append(escape(membership.workspace())).append("</option>");
            }
            form.append("</select></label> <button type=submit name=scope value=\"")
                    .append(escape(resource.scope())).append("\">同意授权</button>");
        }
        form.append(" <button type=submit formnovalidate>拒绝</button></form>");
        return page(resource.title(), form.toString(), "'self' " + settings.callback());
    }

    @GetMapping("/oauth2/grants")
    ResponseEntity<String> grants(HttpServletRequest request, Authentication user) {
        String token = csrf(request);
        StringBuilder body = new StringBuilder();
        for (String id : grants.activeGrantIds(user.getName())) {
            body.append("""
                    <form method="post" action="/oauth2/grants/revoke">%s%s
                    <p>MCP Inspector · %s <button type="submit">撤销授权</button></p></form>
                    """.formatted(token, hidden("grant", id), escape(id)));
        }
        if (body.isEmpty()) {
            body.append("<p>当前没有生效的授权。</p>");
        }
        body.append("<form method=post action=/oauth2/logout>").append(token).append("<button type=submit>退出授权服务</button></form>");
        return page("OAuth 授权", body.toString());
    }

    @PostMapping("/oauth2/grants/revoke")
    ResponseEntity<Void> revoke(@RequestParam String grant, Authentication user) {
        if (!grant.matches("[a-f0-9-]{36}") || !grants.revoke(grant, user.getName(), "user_revoked")) {
            return ResponseEntity.notFound().build();
        }
        LOG.info("OAuth grant transition grant={} state=user_revoked", grant);
        return ResponseEntity.status(HttpStatus.SEE_OTHER).header(HttpHeaders.LOCATION, "/oauth2/grants").build();
    }

    private static ResponseEntity<String> page(String title, String body) {
        return page(title, body, "'self'");
    }

    private static ResponseEntity<String> page(String title, String body, String formTargets) {
        return ResponseEntity.ok().contentType(MediaType.parseMediaType("text/html;charset=UTF-8"))
                .header("Content-Security-Policy", "default-src 'none'; frame-ancestors 'none'; base-uri 'none'; form-action " + formTargets)
                .header("Referrer-Policy", "no-referrer")
                .header(HttpHeaders.CACHE_CONTROL, "no-store")
                .body("<!doctype html><html lang=zh-CN><meta charset=utf-8><title>" + escape(title) + "</title><main><h1>"
                        + escape(title) + "</h1>" + body + "</main></html>");
    }

    private static String csrf(HttpServletRequest request) {
        CsrfToken token = (CsrfToken) request.getAttribute(CsrfToken.class.getName());
        return hidden(token.getParameterName(), token.getToken());
    }

    private static String hidden(String name, String value) {
        return "<input type=hidden name=\"" + escape(name) + "\" value=\"" + escape(value) + "\">";
    }

    private static String escape(String value) {
        return HtmlUtils.htmlEscape(value);
    }
}
