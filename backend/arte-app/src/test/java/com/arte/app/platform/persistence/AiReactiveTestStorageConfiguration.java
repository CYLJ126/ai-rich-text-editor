package com.arte.app.platform.persistence;

import com.arte.app.platform.ai.R2dbcBudgetSettlementService;
import com.arte.app.platform.ai.R2dbcContextSnapshotStore;
import com.arte.app.platform.ai.R2dbcConversationStateStore;
import com.arte.app.platform.ai.R2dbcExecutionAttemptStore;
import com.arte.app.platform.ai.R2dbcExecutionCompletionStore;
import com.arte.app.platform.ai.R2dbcExecutionEventStore;
import com.arte.app.platform.ai.R2dbcExecutionOutboxStore;
import com.arte.app.platform.ai.R2dbcExecutionReadStore;
import com.arte.app.platform.ai.R2dbcExecutionRecoveryStore;
import com.arte.app.platform.ai.R2dbcExecutionResultStore;
import com.arte.app.platform.ai.R2dbcGenerationAdmissionStore;
import com.arte.app.platform.ai.R2dbcInvocationControlStore;
import com.arte.app.platform.ai.R2dbcReconciliationStore;
import com.arte.app.platform.ai.R2dbcToolAdmissionStore;
import com.arte.app.platform.ai.R2dbcToolApprovalDecisionStore;
import com.arte.app.platform.ai.R2dbcToolApprovalExpiryStore;
import com.arte.app.platform.ai.R2dbcToolApprovalReadStore;
import com.arte.app.platform.ai.R2dbcToolBindingCurrentReader;
import com.arte.app.platform.ai.R2dbcToolBindingStore;
import com.arte.app.platform.ai.R2dbcToolCatalogStore;
import com.arte.app.platform.ai.R2dbcToolChatRunStore;
import com.arte.app.platform.ai.R2dbcToolDispatchPreparation;
import com.arte.app.platform.ai.R2dbcToolOutcomeClaimStore;
import com.arte.app.platform.ai.R2dbcToolOutcomeRegistration;
import com.arte.app.platform.ai.R2dbcToolOutcomeEvidenceStore;
import com.arte.app.platform.ai.R2dbcToolReconciliationStore;
import com.arte.app.platform.ai.R2dbcToolReleaseStore;
import com.arte.app.platform.ai.R2dbcToolRecovery;
import com.arte.app.platform.ai.R2dbcToolUseAuthorization;
import com.arte.app.platform.identity.R2dbcRbacIdentityService;
import com.arte.core.spi.platform.PublicTransactionRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.datasource.DelegatingDataSource;
import org.springframework.r2dbc.core.DatabaseClient;

import javax.sql.DataSource;

@TestConfiguration(proxyBeanMethods = false)
@ConditionalOnProperty(prefix = "arte.ai", name = "enabled", havingValue = "true")
@Import({R2dbcBudgetSettlementService.class, R2dbcContextSnapshotStore.class, R2dbcConversationStateStore.class,
        R2dbcExecutionAttemptStore.class, R2dbcExecutionCompletionStore.class, R2dbcExecutionEventStore.class, R2dbcExecutionOutboxStore.class,
        R2dbcExecutionReadStore.class, R2dbcExecutionResultStore.class, R2dbcGenerationAdmissionStore.class,
        R2dbcInvocationControlStore.class, R2dbcReconciliationStore.class, R2dbcExecutionRecoveryStore.class})
public class AiReactiveTestStorageConfiguration {

    @Bean
    @ConditionalOnMissingBean(AiR2dbcTestDatabase.class)
    AiR2dbcTestDatabase aiTestDatabase(DataSource source) {
        if (source instanceof DelegatingDataSource wrapped) {
            source = wrapped.getTargetDataSource();
        }
        return AiR2dbcTestDatabase.connect(source);
    }

    @Bean
    DatabaseClient aiTestDatabaseClient(AiR2dbcTestDatabase database) {
        return database.client();
    }

    @Bean
    PublicTransactionRunner aiTestTransactions(AiR2dbcTestDatabase database) {
        return database.transactions();
    }

    @TestConfiguration(proxyBeanMethods = false)
    @ConditionalOnProperty(prefix = "arte.platform.identity", name = "enabled", havingValue = "true")
    @Import({R2dbcToolAdmissionStore.class, R2dbcToolApprovalDecisionStore.class, R2dbcToolApprovalExpiryStore.class,
            R2dbcToolApprovalReadStore.class, R2dbcToolBindingCurrentReader.class, R2dbcToolBindingStore.class,
            R2dbcToolCatalogStore.class, R2dbcToolChatRunStore.class, R2dbcToolDispatchPreparation.class,
            R2dbcToolOutcomeClaimStore.class, R2dbcToolOutcomeRegistration.class, R2dbcToolOutcomeEvidenceStore.class,
            R2dbcToolReconciliationStore.class, R2dbcToolReleaseStore.class, R2dbcToolRecovery.class,
            R2dbcToolUseAuthorization.class, R2dbcRbacIdentityService.class})
    static class Tools {
    }
}
