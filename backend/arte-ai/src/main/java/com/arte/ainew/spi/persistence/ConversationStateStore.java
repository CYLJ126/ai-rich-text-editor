package com.arte.ainew.spi.persistence;

import com.arte.ainew.pojo.conversation.Conversation;
import com.arte.ainew.pojo.conversation.ConversationExecutionState;
import com.arte.ainew.pojo.conversation.ConversationList;
import com.arte.ainew.pojo.conversation.ConversationPage;
import com.arte.ainew.pojo.conversation.Turn;
import com.arte.ainew.pojo.execution.StoreOutcome;
import com.arte.core.pojo.platform.ExecutionOwner;
import reactor.core.publisher.Mono;

import java.util.function.Function;
import java.util.function.Supplier;

/**
 * 会话受理和恢复所需的创建回执、会话状态及轮次查询。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/20 00:28 ✾
 */
public interface ConversationStateStore {
    /**
     * 按归属与操作幂等键原子创建会话、列表元数据及创建记录。
     * 摘要一致时返回首次创建的会话的当前快照，后续会话变更不影响幂等重放；摘要冲突时不覆盖已有记录。
     *
     * @param conversation   待创建的初始会话，不能为 null；版本必须为 0，状态必须为 ACTIVE
     * @param idempotencyKey 创建操作的幂等键，在会话归属范围内唯一
     * @param requestDigest  创建请求的规范化摘要，用于判断同一幂等键是否对应相同请求
     * @return 首次创建返回 APPLIED，重复请求返回 REPLAYED；摘要冲突返回 IDEMPOTENCY_CONFLICT，
     * 原会话不存在或归属不匹配返回 NOT_FOUND
     */
    Mono<StoreOutcome<Conversation>> createConversationOnce(Conversation conversation, String idempotencyKey, String requestDigest);

    default Mono<StoreOutcome<Conversation>> createLinkedConversation(Conversation conversation, String idempotencyKey, String requestDigest,
                                                                      Supplier<Mono<Void>> requireCurrent,
                                                                      Function<Conversation, Mono<Void>> initialize) {
        return Mono.error(new UnsupportedOperationException("Reactive transactional conversation initialization is required"));
    }

    default boolean supportsConfiguredCreation() {
        return false;
    }

    default Mono<StoreOutcome<Conversation>> createConfiguredConversation(Conversation conversation, String idempotencyKey, String requestDigest,
                                                                          Supplier<Mono<Void>> requireCurrent) {
        return Mono.error(new UnsupportedOperationException("Reactive configured conversation creation is required"));
    }

    default Mono<StoreOutcome<Conversation>> linkedCreation(ExecutionOwner owner, String idempotencyKey, String digest) {
        return Mono.error(new UnsupportedOperationException("Conversation creation receipts are required"));
    }

    /**
     * 按会话标识读取指定归属的会话快照。
     *
     * @param owner          由可信主体解析的租户、工作空间及主体归属，不能为 null
     * @param conversationId 待查询的会话标识
     * @return 会话快照；会话不存在或归属不匹配时返回空 Mono
     */
    Mono<Conversation> findConversation(ExecutionOwner owner, String conversationId);

    Mono<ConversationList.Item> conversationMetadata(ExecutionOwner owner, String conversationId);

    Mono<ConversationList.Page> conversationList(ExecutionOwner owner, ConversationList.Query query);

    Mono<ConversationList.Window> conversationWindow(ExecutionOwner owner, ConversationList.WindowQuery query);

    Mono<ConversationList.CommandResult> conversationMetadataReceipt(ExecutionOwner owner, String command);

    Mono<StoreOutcome<ConversationList.Receipt>> changeConversationMetadata(ExecutionOwner owner, ConversationList.Command command);

    /**
     * 同一事务快照读取会话业务版本、活动引用并校验 owner；不存在或不匹配返回空，损坏记录明确失败。
     */
    Mono<ConversationExecutionState> conversationExecutionState(ExecutionOwner owner, String conversationId);

    /**
     * 按页码读取指定归属的会话快照列表，返回总数及当前页记录。
     *
     * @param owner   由可信主体解析的租户、工作空间及主体归属，不能为 null
     * @param current 当前页码，从 1 开始；与 size 计算得到的偏移量不能溢出 long
     * @param size    每页记录数，范围为 1～100
     * @return 会话分页结果；无记录或页码超出结果范围时 records 为空
     */
    Mono<ConversationPage<Conversation>> listConversations(ExecutionOwner owner, long current, long size);

    /**
     * 按轮次序号升序分页读取会话轮次。
     * 归属、版本、计数与分页读取在同一事务中检查，不存在或版本冲突使用明确结果码。
     *
     * @param owner           由可信主体解析的租户、工作空间及主体归属，不能为 null
     * @param conversationId  待查询轮次所属的会话标识
     * @param expectedVersion 预期会话执行版本，必须非负；用于保证轮次读取与会话版本一致
     * @param current         当前页码，从 1 开始；与 size 计算得到的偏移量不能溢出 long
     * @param size            每页轮次数，范围为 1～100
     * @return 成功返回包含分页结果的 APPLIED；会话不存在或归属不匹配返回 NOT_FOUND，
     * 会话版本不匹配返回 VERSION_CONFLICT；成功但无本页记录时 records 为空
     */
    Mono<StoreOutcome<ConversationPage<Turn>>> listTurns(ExecutionOwner owner, String conversationId,
                                                         long expectedVersion, long current, long size);

    /**
     * 读取会话已有轮次的最大序号并加 1，作为下一轮次的候选序号；无轮次时返回 1。
     * 不预留序号，也不作会话版本 CAS；受理事务重新验证版本和序号，不能提前破坏幂等重放。
     *
     * @param owner          由可信主体解析的租户、工作空间及主体归属，不能为 null
     * @param conversationId 待计算下一轮次序号的会话标识
     * @return 下一轮次的候选序号；会话不存在或归属不匹配时返回空 Mono
     */
    Mono<Long> nextTurnSequence(ExecutionOwner owner, String conversationId);

    /**
     * 读取指定会话中的轮次快照，同时检查会话归属和轮次所属会话。
     *
     * @param owner          由可信主体解析的租户、工作空间及主体归属，不能为 null
     * @param conversationId 轮次所属的会话标识
     * @param turnId         待查询的轮次标识
     * @return 轮次快照；会话或轮次不存在、归属不匹配或轮次不属于该会话时返回空 Mono
     */
    Mono<Turn> findTurn(ExecutionOwner owner, String conversationId, String turnId);

    /** 在调用方写事务中锁定启用会话及其归属匹配的轮次。 */
    default Mono<Turn> lockActiveTurn(ExecutionOwner owner, String conversationId, String turnId) {
        return Mono.error(new UnsupportedOperationException("Reactive adoption turn locking is required"));
    }
}
