package com.arte.ai.search;

import com.arte.ai.application.auth.AdmissionAuthorization;
import com.arte.ai.application.execution.DefaultExecutionEventService;
import com.arte.ai.application.execution.LocalExecutionEventNotifier;
import com.arte.ai.config.AiExecutionProperties;
import com.arte.ai.spi.conversation.ConversationContentVisibility;
import com.arte.ai.spi.persistence.ExecutionRecordCodec;
import com.arte.app.platform.ai.R2dbcBudgetSettlementService;
import com.arte.app.platform.ai.R2dbcConversationStateStore;
import com.arte.app.platform.ai.R2dbcExecutionAttemptStore;
import com.arte.app.platform.ai.R2dbcExecutionEventStore;
import com.arte.app.platform.ai.R2dbcExecutionOutboxStore;
import com.arte.app.platform.ai.R2dbcExecutionReadStore;
import com.arte.app.platform.ai.R2dbcExecutionResultStore;
import com.arte.app.platform.persistence.AiR2dbcTestDatabase;

import javax.sql.DataSource;
import java.time.Clock;

record SearchExecutionTestStores(R2dbcConversationStateStore states, R2dbcExecutionReadStore reads,
                                 R2dbcExecutionEventStore events, R2dbcExecutionResultStore results) {
    static SearchExecutionTestStores connect(DataSource source, ExecutionRecordCodec codec) {
        var database = AiR2dbcTestDatabase.connect(source);
        var client = database.client();
        var transactions = database.transactions();
        var properties = new AiExecutionProperties(true, false, 0, null, null, null, null);
        var budgets = new R2dbcBudgetSettlementService(client, transactions, codec, new LocalExecutionEventNotifier());
        var outbox = new R2dbcExecutionOutboxStore(client, transactions, budgets, properties);
        var attempts = new R2dbcExecutionAttemptStore(client, transactions, codec, outbox, budgets, properties);
        return new SearchExecutionTestStores(new R2dbcConversationStateStore(client, transactions, codec, outbox, budgets),
                new R2dbcExecutionReadStore(client, transactions, codec),
                new R2dbcExecutionEventStore(client, transactions, codec, budgets, attempts),
                new R2dbcExecutionResultStore(client, transactions, codec, budgets));
    }

    DefaultExecutionEventService events(AdmissionAuthorization authorization, Clock clock, ConversationContentVisibility visibility) {
        return new DefaultExecutionEventService(authorization, reads, events, results, null, clock, null, null, visibility, reads);
    }
}
