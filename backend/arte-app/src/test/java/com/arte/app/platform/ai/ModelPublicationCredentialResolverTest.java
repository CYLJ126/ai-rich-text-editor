package com.arte.app.platform.ai;

import com.arte.ai.common.execution.ExecutionAuthorization;
import com.arte.ai.common.execution.ExecutionContext;
import com.arte.ai.common.execution.ExecutionError;
import com.arte.ai.common.execution.ExecutionPrincipal;
import com.arte.ai.infrastructure.http.GenerationException;
import com.arte.ai.spi.model.ModelCredentialCipher;
import com.arte.core.pojo.reference.DefinitionRef;
import com.arte.core.spi.platform.PublicTransactionRunner;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.transaction.CannotCreateTransactionException;
import reactor.core.publisher.Mono;

import java.time.Clock;
import java.time.Duration;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

class ModelPublicationCredentialResolverTest {

    private static final Clock CLOCK = Clock.systemUTC();
    private static final DefinitionRef SECRET = new DefinitionRef("secret", "model-resource-test", "1");

    @Test
    void connectionFailureBeforeCredentialDecryptionIsRetryableAndKnownUnsent() {
        var failure = reject(new IllegalStateException(
                new CannotCreateTransactionException("database unavailable",
                        new DataAccessResourceFailureException("connection unavailable"))));
        assertEquals("CREDENTIAL_AUTHORITY_UNAVAILABLE", failure.code());
        assertEquals(ExecutionError.Certainty.KNOWN, failure.certainty());
        assertEquals(ExecutionError.SideEffect.NONE, failure.sideEffect());
        assertTrue(failure.retryable());
    }

    @Test
    void otherCredentialFailuresAreNotRetried() {
        var failure = reject(new IllegalStateException("credential unavailable"));
        assertEquals("CREDENTIAL_NOT_AVAILABLE", failure.code());
        assertFalse(failure.retryable());
    }

    private static ExecutionError reject(RuntimeException reason) {
        var cipher = mock(ModelCredentialCipher.class);
        var authority = mock(R2dbcGenerationDispatchAuthorization.class);
        var transactions = mock(PublicTransactionRunner.class);
        var resolver = new ModelPublicationCredentialResolver((owner, ids) -> Mono.error(reason),
                cipher, authority, transactions, CLOCK);
        var principal = new ExecutionPrincipal("subject", "user", ExecutionPrincipal.Kind.USER);
        var authorization = new ExecutionAuthorization(principal, "tenant", "workspace", Set.of("ai:invoke"), "grant");
        var context = new ExecutionContext("invocation", "trace", authorization, CLOCK.instant().plusSeconds(30),
                null, null, null, null);
        var failure = assertThrows(GenerationException.class,
                () -> resolver.resolve(SECRET, context).block(Duration.ofSeconds(2)));
        verifyNoInteractions(cipher, authority, transactions);
        return failure.error(context.traceId());
    }
}
