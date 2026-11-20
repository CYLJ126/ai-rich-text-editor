package com.arte.ainew.spi.persistence;

import com.arte.ainew.api.entry.ActionConfigurations.Active;
import com.arte.ainew.pojo.context.ContextSnapshot;
import com.arte.ainew.pojo.execution.ExecutionOptions;
import com.arte.ainew.serialization.CanonicalJson;
import com.arte.core.pojo.platform.ExecutionOwner;
import com.arte.core.pojo.reference.DefinitionRef;
import com.fasterxml.jackson.annotation.JsonInclude;
import reactor.core.publisher.Mono;

import java.time.Instant;
import java.util.List;

/**
 * 写入同次产生的准备凭证，并按原执行主体读取固定计划。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/21 02:51 ✾
 */
public interface PreparedActionTicketStore {
    Mono<Void> save(ExecutionOwner owner, Instant expiry, List<Pending> previews);

    Mono<Ticket> find(ExecutionOwner owner, String prepareId);

    Mono<Void> claim(ExecutionOwner owner, String prepareId, String operationKey);

    static String operationHash(String key) {
        return CanonicalJson.key("action-operation", key);
    }

    static String ownerHash(ExecutionOwner owner) {
        return CanonicalJson.key("action-preparation", owner.tenantId(), owner.workspaceId(), owner.subjectId());
    }

    /**
     * 含特殊用途的准备凭证。
     *
     * @author CYLJ126 ≧◔◡◔≦
     * @since 2026/11/21 02:51 ✾
     */
    enum Purpose {TEMPLATE_TRIAL}

    /**
     * 受理前固定下来的动作、预算、执行选项及结果契约。
     *
     * @author CYLJ126 ≧◔◡◔≦
     * @since 2026/11/21 02:51 ✾
     */
    record Plan(Active action, DefinitionRef capability, DefinitionRef binding, String budgetRef, String releaseRef,
                ExecutionOptions options, String contentDigest, DefinitionRef schema, int maxCharacters, boolean repeat,
                @JsonInclude(JsonInclude.Include.NON_NULL) Integer candidateCount,
                @JsonInclude(JsonInclude.Include.NON_NULL) Purpose purpose,
                @JsonInclude(JsonInclude.Include.NON_NULL) String variantDigest) {
        public Plan(Active action, DefinitionRef capability, DefinitionRef binding, String budgetRef, String releaseRef,
                    ExecutionOptions options, String contentDigest, DefinitionRef schema, int maxCharacters, boolean repeat,
                    Integer candidateCount) {
            this(action, capability, binding, budgetRef, releaseRef, options, contentDigest, schema, maxCharacters, repeat,
                    candidateCount, null, null);
        }

        public boolean trial() {
            return purpose == Purpose.TEMPLATE_TRIAL;
        }
    }

    /**
     * 待保存的预览输入与固定动作计划。
     *
     * @author CYLJ126 ≧◔◡◔≦
     * @since 2026/11/21 02:51 ✾
     */
    record Pending(ContextSnapshot snapshot, Plan plan) {
    }

    /**
     * 已保存的准备凭证，受理后可仅保留计划与原操作摘要。
     *
     * @author CYLJ126 ≧◔◡◔≦
     * @since 2026/11/21 02:51 ✾
     */
    record Ticket(Plan plan, Instant expiry, String operationHash, ContextSnapshot snapshot) {
    }
}
