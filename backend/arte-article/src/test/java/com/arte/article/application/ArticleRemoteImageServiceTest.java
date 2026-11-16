package com.arte.article.application;

import com.arte.article.contract.ArticleFailure;
import com.arte.article.infrastructure.ArticleRemoteImages;
import com.arte.article.spi.ArticleDeliveryPolicy.EffectiveRules;
import com.arte.core.pojo.platform.Scope;
import com.arte.core.pojo.platform.TrustedActor;
import com.arte.core.pojo.workspace.PolicyRules;
import com.arte.core.pojo.workspace.TenantPolicy;
import com.arte.core.pojo.workspace.WorkspacePolicy;
import com.arte.core.spi.workspace.PolicyStore;
import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static com.arte.article.contract.ArticleErrorCode.*;
import static com.arte.core.constant.platform.PlatformActions.ARTICLE_ATTACHMENT_CREATE;
import static com.arte.core.constant.platform.PlatformResourceTypes.ARTICLE;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class ArticleRemoteImageServiceTest {

    @Test
    void distinguishesAttachmentPermissionEgressPolicyAndUnapprovedSource() {
        var scope = new Scope("tenant", "workspace");
        var actor = mock(TrustedActor.class);
        var commands = mock(ArticleOrganizationCommands.class);
        var policies = mock(PolicyStore.class);
        var delivery = mock(ArticleDeliveryService.class);
        String url = "https://pictures.example/photo.png";
        try (var download = new ArticleRemoteImages()) {
            var service = new ArticleRemoteImageService(download, delivery, null, commands, policies);
            assertEquals(REMOTE_IMAGE_ATTACHMENT_DENIED,
                    assertThrows(ArticleFailure.class, () -> service.fetch(actor, scope, url)).code());

            when(commands.allows(eq(actor), eq(scope), any(), eq(ARTICLE_ATTACHMENT_CREATE))).thenReturn(true);
            var rules = new PolicyRules(Set.of(), Map.of(), false, false, Set.of(), Set.of(), Set.of(),
                    Set.of(), Set.of(ARTICLE), Set.of());
            when(policies.findTenantPolicy(scope.tenantId()))
                    .thenReturn(Optional.of(new TenantPolicy(scope.tenantId(), rules, false, 1, 1, 1)));
            assertEquals(REMOTE_IMAGE_EGRESS_DENIED,
                    assertThrows(ArticleFailure.class, () -> service.fetch(actor, scope, url)).code());

            when(policies.findWorkspacePolicy(scope)).thenReturn(Optional.of(new WorkspacePolicy(scope, rules, 1, 1, 1)));
            when(delivery.current(scope, false)).thenReturn(new EffectiveRules(1, 1, false, false, null, Set.of()));
            assertEquals(REMOTE_IMAGE_HOST_DENIED,
                    assertThrows(ArticleFailure.class, () -> service.fetch(actor, scope, url)).code());
        }
    }
}
