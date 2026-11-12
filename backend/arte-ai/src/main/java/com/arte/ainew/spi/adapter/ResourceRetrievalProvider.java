package com.arte.ainew.spi.adapter;

import com.arte.ainew.common.execution.ExecutionContext;
import com.arte.ainew.common.validation.ContractChecks;
import com.arte.core.pojo.reference.ResourceVersionRef;
import reactor.core.publisher.Mono;

import java.util.List;
import java.util.Objects;

/**
 * 有界检索候选端口。候选进入模型前仍须由上下文适配器固定、授权并组装。
 */
public interface ResourceRetrievalProvider {
    String resourceType();

    record Query(String keyword, int limit) {
        public Query {
            ContractChecks.text(keyword, "keyword", 100);
            ContractChecks.range(limit, "limit", 1, 20);
        }
    }

    record Candidate(ResourceVersionRef reference, int rank) {
        public Candidate {
            Objects.requireNonNull(reference);
            ContractChecks.range(rank, "rank", 1, 20);
        }
    }

    record Candidates(List<Candidate> items, String indexVersion, long watermark, boolean coverageLimited) {
        public Candidates {
            items = ContractChecks.list(items, "items", 0, 20);
            ContractChecks.id(indexVersion, "indexVersion");
            ContractChecks.range(watermark, "watermark", 0, Long.MAX_VALUE);
        }
    }

    Mono<Candidates> retrieve(Query query, ExecutionContext context);
}
