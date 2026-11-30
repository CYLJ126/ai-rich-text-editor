package com.arte.app.platform.workspace;

import com.arte.app.platform.identity.PlatformAuthenticatedExecutor;
import com.arte.app.platform.identity.RbacIdentityProvider;
import com.arte.app.platform.identity.SynchronousPlatformAuthenticatedExecutor;
import com.arte.app.platform.persistence.PlatformPersistenceExecutor;
import com.arte.app.pojo.rbac.JwtUserDto;
import com.arte.core.api.access.AuthorizationService;
import com.arte.core.enums.platform.PlatformErrorCodeEnum;
import com.arte.core.enums.platform.PrincipalKindEnum;
import com.arte.core.enums.platform.PrincipalStatusEnum;
import com.arte.core.exception.platform.PlatformException;
import com.arte.core.pojo.UserOnlineInfo;
import com.arte.core.pojo.platform.Principal;
import com.arte.core.pojo.platform.TrustedActor;
import com.arte.core.spi.platform.SynchronousTransactionRunner;
import org.junit.jupiter.api.Test;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class ReactiveWorkspaceOperationsTest {
    private final RbacIdentityProvider identities = mock(RbacIdentityProvider.class);
    private final AuthorizationService authorization = interfaceMock(AuthorizationService.class);
    private final TrustedActor actor = new TrustedActor(new Principal("subject", PrincipalKindEnum.USER,
            PrincipalStatusEnum.ACTIVE), Instant.now());

    // 与旧 RBAC 测试的 SUBCLASS maker 共存，接口使用独立的 JDK proxy handler。
    private static <T> T interfaceMock(Class<T> type) {
        return mock(type, withSettings().mockMaker(org.mockito.MockMakers.PROXY));
    }

    private Authentication login() {
        return UsernamePasswordAuthenticationToken.authenticated(new JwtUserDto(new UserOnlineInfo()
                .setId(1L).setUserName("alice").setAccountCreatedAt(LocalDateTime.parse("2026-10-10T10:00:00"))
                .setToken("secret-token").setPassword("secret-password")), null, List.of());
    }

    private ReactiveWorkspaceOperations operations() {
        var directory = mock(R2dbcWorkspaceDirectoryService.class);
        var writes = mock(R2dbcWorkspaceWriteService.class);
        when(writes.receipt(org.mockito.ArgumentMatchers.nullable(Authentication.class), anyString())).thenReturn(Mono.empty());
        var policies = mock(R2dbcWorkspacePolicyService.class);
        when(policies.receipt(org.mockito.ArgumentMatchers.nullable(Authentication.class), anyString())).thenReturn(Mono.empty());
        var personal = mock(R2dbcPersonalWorkspaceService.class);
        when(personal.receipt(org.mockito.ArgumentMatchers.nullable(Authentication.class), anyString())).thenReturn(Mono.empty());
        var tenants = mock(R2dbcTenantGovernanceService.class);
        when(tenants.receipt(org.mockito.ArgumentMatchers.nullable(Authentication.class), anyString())).thenReturn(Mono.empty());
        var lifecycle = mock(R2dbcWorkspaceClosureService.class);
        var acceptance = mock(R2dbcMembershipAcceptanceService.class);
        var membership = mock(R2dbcMembershipManagementService.class);
        when(lifecycle.receipt(any(), anyString())).thenReturn(Mono.empty());
        when(acceptance.receipt(any(), anyString())).thenReturn(Mono.empty());
        when(membership.receipt(any(), anyString())).thenReturn(Mono.empty());
        return new ReactiveWorkspaceOperations(personal, tenants,
                directory, policies,
                new WorkspaceDirectoryBrowser(directory,
                        interfaceMock(com.arte.app.platform.persistence.WorkspaceCursorStore.class)),
                writes, lifecycle, acceptance, membership);
    }

    private PlatformAuthenticatedExecutor executor(reactor.core.scheduler.Scheduler scheduler) {
        return new SynchronousPlatformAuthenticatedExecutor(identities,
                new PlatformPersistenceExecutor(scheduler, interfaceMock(SynchronousTransactionRunner.class)));
    }

    @Test
    void unknownReceiptUsesOnlyReactiveServices() {
        var mono = operations().getCommandReceipt(login(), "operation");
        assertEquals(PlatformErrorCodeEnum.NOT_FOUND,
                assertThrows(PlatformException.class, () -> mono.block(Duration.ofSeconds(5))).getCode());
    }

    @Test
    void lazyExecutionCopiesIdentityAndDoesNotRetainCredentialsOrCallerThread() {
        var scheduler = Schedulers.newBoundedElastic(1, 4, "workspace-unit");
        try {
            var caller = Thread.currentThread();
            when(identities.actor(any())).thenAnswer(invocation -> {
                assertNotSame(caller, Thread.currentThread());
                var snapshot = ((JwtUserDto) ((Authentication) invocation.getArgument(0)).getPrincipal()).userOnlineInfo();
                assertEquals(1L, snapshot.getId());
                assertEquals("alice", snapshot.getUserName());
                assertNull(snapshot.getToken());
                assertNull(snapshot.getPassword());
                return actor;
            });
            var auth = login();
            var mono = executor(scheduler).call(auth, trusted -> authorization.batchCheck(trusted, List.of()));
            verifyNoInteractions(identities, authorization);
            ((JwtUserDto) auth.getPrincipal()).userOnlineInfo().setUserName("changed").setId(2L);
            mono.block(Duration.ofSeconds(5));
            verify(authorization).batchCheck(actor, List.of());
        } finally {
            scheduler.dispose();
        }
    }

    @Test
    void invalidAuthenticationEmitsAnErrorWithoutSchedulingDatabaseWork() {
        var scheduler = Schedulers.newBoundedElastic(1, 4, "workspace-unit");
        try {
            var mono = executor(scheduler).call(null, trusted -> authorization.batchCheck(trusted, List.of()));
            assertEquals(PlatformErrorCodeEnum.UNAUTHENTICATED,
                    assertThrows(PlatformException.class, () -> mono.block(Duration.ofSeconds(5))).getCode());
            verifyNoInteractions(identities, authorization);
        } finally {
            scheduler.dispose();
        }
    }

    @Test
    void identityFailureIsPropagatedAndNeverStartsCommand() {
        var scheduler = Schedulers.newBoundedElastic(1, 4, "workspace-unit");
        try {
            when(identities.actor(any())).thenThrow(new PlatformException(PlatformErrorCodeEnum.UNAUTHENTICATED, "trace"));
            assertThrows(PlatformException.class, () -> executor(scheduler)
                    .call(login(), trusted -> authorization.batchCheck(trusted, List.of())).block(Duration.ofSeconds(5)));
            verifyNoInteractions(authorization);
        } finally {
            scheduler.dispose();
        }
    }

    @Test
    void saturatedBoundedSchedulerRejectsWithoutRunningIdentityOrGrowingQueue() throws Exception {
        var scheduler = Schedulers.newBoundedElastic(1, 1, "workspace-saturation");
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var queuedError = new AtomicReference<Throwable>();
        try {
            scheduler.schedule(() -> {
                entered.countDown();
                try {
                    release.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                }
            });
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            var api = executor(scheduler);
            var queued = api.call(login(), trusted -> authorization.batchCheck(trusted, List.of())).subscribe(ignored -> {
            }, queuedError::set);
            try {
                assertEquals(PlatformErrorCodeEnum.AUTHORITY_UNAVAILABLE,
                        assertThrows(PlatformException.class, () -> api.call(login(), trusted -> authorization.batchCheck(trusted, List.of())).block(Duration.ofSeconds(2))).getCode());
                verifyNoInteractions(identities, authorization);
            } finally {
                queued.dispose();
            }
        } finally {
            release.countDown();
            scheduler.dispose();
        }
    }
}
