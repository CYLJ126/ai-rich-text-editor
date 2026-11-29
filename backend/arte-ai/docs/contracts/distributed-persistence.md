# AI 执行存储与预算事务契约

AI 执行、会话、预算和工具使用 MySQL InnoDB。应用以 R2DBC
装配这些持久化端口，同一次业务操作在共享的响应式事务中完成。数据库以主体、工作空间、版本和租约令牌约束当前读及写入。工具审批、工具派发和结果核对按部署功能开关装配。

## 1. 原子边界

| 操作                       | 一次事务中的保证                                                                                                                                                                     | 竞争／恢复结果                                                                                                                                   |
|----------------------------|--------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|--------------------------------------------------------------------------------------------------------------------------------------------------|
| accept                     | 幂等记录、Invocation、可选 Turn、会话版本／活跃调用门闩、ACCEPTED 事件、派发 Outbox 一起提交                                                                                         | 同键同摘要返回原 Invocation；同键异摘要拒绝；会话版本过旧或已有活跃调用拒绝                                                                      |
| createAttempt              | 校验 Invocation 版本、期限、前一次尝试的安全重试事实；分配唯一序号、递增 fencing token，关联 activeAttempt，写 STARTED 事件及 Outbox                                                 | 每次创建增加 Invocation.version；消息重投不能无条件创建新尝试；未知副作用先核对                                                                  |
| acquireLease / renewLease  | 租约依据数据库时钟，检查版本／activeAttempt；接管时递增 fencing token；续租增加 Attempt.version                                                                                      | 过期 Worker 的追加、发送标记、续租和提交全部拒绝                                                                                                 |
| stopExpired                | Invocation CAS、数据库时钟检查活跃 Attempt 已过期；增加版本与 fencing，提交终态、事件及发布 Outbox                                                                                   | NOT_STARTED 为 INTERRUPTED，可能发送为 UNKNOWN；不重发，预算独立处理                                                                             |
| validateClaim / renewClaim | 锁定 Outbox，检查完整消息身份、Worker、token、未 ACK 和数据库时钟下租约有效                                                                                                          | 同 token 续租；失效领取不能复活，重新领取递增 token                                                                                              |
| markDispatch               | 在外部调用前耐久标记 MAY_HAVE_EXECUTED；有 budgetRef 时验证有效 RESERVED 预留                                                                                                        | 必须成功提交后才发送；发送失败／超时不恢复 NOT_STARTED                                                                                           |
| prepareDispatch            | Invocation → 已领取 Outbox → 按需 Account／Reservation；同事务创建 Attempt、递增 fencing、写状态／事件及派发标记。FREE 仅限无 budgetRef 的 TOOL，不访问预算账本；CHARGE 要求有效预留 | 旧构造仍为 CHARGE；金额零不代表免费。预算不足仅保留 NOT_STARTED Attempt，ready=false；其他失败整体回滚。重复／失效领取拒绝，不授予第二次发送许可 |
| updateConditionally        | 两份版本、Worker、token、有效租约同时校验；只保存有明确事实的失败 Attempt                                                                                                            | 可能执行且副作用未排除时拒绝；Invocation 终态另走 commitCompletion                                                                               |
| appendBatch                | 同一 Invocation 跨 Attempt 分配连续 sequence；整批事件、batchKey、防重摘要、输出字节计数及发布 Outbox 一起提交                                                                       | 同键同批次返回原序号；同键异内容拒绝；超过输出上限整批拒绝                                                                                       |
| commitCompletion           | Invocation 终态、Attempt、ResultRef、终态事件、完成防重记录、发布 Outbox 一起提交                                                                                                    | 同 completionKey 返回原提交快照；已知终态不能覆盖；结果字节应由可信结果存储预先落盘                                                              |
| reserve                    | 锁定账户，检查币种、固定费率、余额；预留、held、Attempt 关联一起提交                                                                                                                 | 每 Attempt 最多一个预留；重投不重复占用；余额不足拒绝                                                                                            |
| settle                     | 预留版本 CAS、settlementKey 防重、账户 held／charged、预留状态及结算事实一起提交                                                                                                     | 同键异内容拒绝；最终结算只能一次；数据库故障整笔回滚                                                                                             |

可预期拒绝返回 `StoreOutcome.Code`；数据库、编码或事务故障进入 Mono.onError。不能把
onComplete、取消订阅、构造快照或写入本地缓存当作耐久成功。读对象接口在不存在或归属不符时返回空 Mono；调用者仍须检查当前权限和
grant。

幂等作用域固定为 tenant + workspace + subject + capability.id。定义版本、绑定版本和目标会话／动作身份进入服务端规范化
requestDigest，不通过改变定义版本绕开同键防重。字符串键采用 UTF-8 长度前缀 SHA-256，避免拼接歧义及 MySQL
排序规则造成大小写混淆。requestDigest 仍由可信准入层计算，存储不从客户端自报摘要推断输入正确。

会话受理在同一写事务检查会话业务版本和活动执行，固定受理回执、Turn／候选、调用及相应事件和 Outbox。重新生成追加同一 Turn
的候选，并保持原问题和已选完整答案，直至新完整候选按契约获选。

确定终态按活动引用匹配释放占用。符合直接普通文本恢复条件的 UNKNOWN 可以在完成、取消或失效收尾的原事务释放本调用占用，并保留原
UNKNOWN 和待核对费用。其他未知执行按其业务规则处理。条件更新只解除原匹配占用，迟到完成、重放、费用核对或子调用终态不能解除新
Invocation 或父 Run。当前占用与业务版本见 [会话占用接口](../api/conversation-http-api.md#conversation-execution-state)
，来源资格与恢复规则见 [恢复设计](../../../../docs/design/ai/ARTE%20AI%20会话异常恢复.md)。

`R2dbcToolAdmissionStore` 在持锁前编码并检查 8 MiB 快照上限。写事务使用 owner＋稳定绑定＋幂等键锁定受理请求，复核当前宿主资格、
工具和绑定治理，提交受理记录及一对一快照。Invocation、capability 防重索引、首事件、 DISPATCH／EVENT Outbox 与工具快照共享同一个
R2DBC 事务。快照写入失败时整笔回滚，事件与派发唤醒在事务提交后触发。 新受理固定总期限，持锁等待计入总期限；快照、字节／元数据／执行摘要损坏均
onError，不降级为空或重新受理。

额外 owner＋稳定绑定＋key 索引用于先找到原快照，避免 follow-compatible 选版或改配置后同意图重放冲突；不改变原
owner＋capability.id＋key 防重围栏。重放重新检查当前宿主资格和原固定方案治理，不写第二条快照或 Outbox，也不重置原期限。
当前宿主权限端口没有默认允许实现。S2-04 已在三个开关和显式宿主受理／执行授权下装配 TOOL 受理与派发，并通过权威 kind 路由； 缺
TOOL 派发器的生成节点不会将 TOOL 改写为生成失败，工作项保留未 ACK。S2-06 已加入分类领取、耐久许可／队列计数和池摘要门控，
按 [当前初始化清单](../../../../deploy/mysql/sql/arte-current-schema.sql)准备表结构，分类池和 Worker
使用匹配的节点配置。各批次的验证范围见实施记录。

## 2. Worker 与崩溃恢复

1. 准入层完成当前授权、Schema、固定引用、上下文快照与规范化摘要验证，调用 accept。成功提交后才生成 AcceptedExecution。
2. InvocationDispatchWorker.pollOnce 通过 claim (DISPATCH) 获取耐久任务指针及受信 owner，读取原 Invocation，保留身份并限制到
   options.deadline，由派发边界重新授权；权限撤销或已过期由协调器耐久结束。
3. 使用当前 Invocation.version 创建 Attempt；存储分配序号和 fencing token。重复派发先读取现状，不能在冲突后直接递增尝试数。
4. 计费绑定必须提供 budgetRef。reserve 成功会增加 Attempt.version；重新读取 Attempt 后构造 Guard。
5. markDispatch 成功也增加 Attempt.version；重新读取最新 Guard，再调用供应商。输出先 appendBatch，外部发布交给
   Outbox。事务内部不执行供应商请求或推送。
6. 验证结果并耐久保存结果字节，再 commitCompletion。明确取消／失败也提交相应事实；尚无 Attempt 时使用
   CompleteBeforeAttempt。费用使用独立结算证据提交，不因执行结束自动释放。

Guard 同时包含 Invocation.version、Attempt.version、activeAttemptId、Worker 和 token。createAttempt 增加
Invocation.version；续租、接管、预留、发送标记和 Attempt 更新增加 Attempt.version；appendBatch
增加事件序号／字节计数，但不增加两份执行版本；终态提交增加两份执行版本。冲突后重新读取权威状态，再判断操作是否仍被允许，不盲目
retry ()。

过期且 NOT_STARTED 的 Attempt 可以通过 EXECUTE 租约接管。已经 MAY_HAVE_EXECUTED／CONFIRMED 的尝试只允许 RECONCILE
租约，markDispatch 对此租约拒绝；核对提交必须提供受信 evidenceRef。UNKNOWN 不能创建新 Attempt，只能核对为
SUCCEEDED／FAILED／CANCELLED。完成核对的 evidenceRef 和结算的证据类型／引用随事务耐久保存。证据引用的真实性和远端状态由可信协调器／账单服务验证；非空字符串本身不是证明。

只有已知、允许重试的失败，且没有发送或已排除副作用，才能新增 Attempt，仍受 maxAttempts 与绝对 deadline 限制。存储不能保证外部系统
exactly-once；供应商幂等请求键可提供额外保证，未知结果始终先核对。Worker 对已知无副作用的瞬时失败原子排队并创建新
Attempt，先释放上一尝试预算；失效且可能发送的 Attempt 使用 stopExpired 收敛 UNKNOWN，已结束调用只恢复结算。共享并发
Permit／频率窗口及 Outbox 延迟基于数据库时钟和
fencing，见 [execution-implementation.md](../history/execution-implementation.md)。自动消费由独立 worker-enabled 显式开启。

已保存且校验的模型结束结果可以证明输出不完整：FAILED／MODEL_OUTPUT_INCOMPLETE 使用部分 model-result 引用和对应证据，存储核对结果行的
owner、Invocation、Attempt、类型、Schema、摘要、partial／complete 和用量。缺失字节或仅提供证据字符串仍返回
RECONCILIATION_REQUIRED；其他可能发送的已知失败继续要求排除副作用或远端核对。

S2-04 的 `ToolDispatcher` 只使用本次新取得的 FREE 派发准备，不把已保存的准备结果当作重放发送许可。 工作项与 Attempt
租约分别续租；Guard 写入只对 VERSION_CONFLICT 有界重读，不重新订阅工具。 TOOL
结果先写入原结果字节表；完成事务在同一物理数据库核对字节摘要、类型／版本、owner／调用／尝试、callId 及 outcome／error， 并提交
Attempt、Invocation、引用、终态事件与 EVENT Outbox。结果故障、完成事务故障或租约丢失不 ACK，保留可恢复状态； ACK
失败后的终态重投不会再次调用工具。没有新增 DDL、存储别名或状态，FREE 不创建账户／预留／结算。 本批对过期可能执行的尝试只保守停止为
UNKNOWN；进一步结果恢复、查询及取消入口在 S2-05 实现，不能宣称完整恢复产品已交付。

S2-05 增加 TOOL 固定结果槽恢复：原工作项有效领取、原 Attempt 过期及结果归属／摘要校验后， 同事务推进
fencing、Attempt、Invocation、结果引用、终态事件与 EVENT Outbox，不创建新 Attempt 或派发许可。 结果写入先锁 Invocation 并验证
TOOL 活跃 Attempt 及数据库时钟租约；stopExpired 在同一锁下发现已存结果时拒绝丢弃， 避免暂存结果与未知收敛的竞争。过期、已终态或已换
Attempt 的旧写入不能新增 TOOL 字节。 无结果时按派发事实保持已知中断／UNKNOWN；损坏或不匹配的证据不降级假失败、不 ACK。
取消回执及耐久停止标记仍复用原事务，TOOL 提交另在该物理事务内重验当前宿主资格；不新增 DDL 或费用事实。 这是本地持久化恢复，外部业务
UNKNOWN 核对仍未实现，详见 [TOOL 实施记录 `13](../history/tools/tool-implementation.md#13-s2-05查询取消与本地恢复)。

## 3. 预算与费用事实

预算账户由可信控制面显式创建，初始 held、charged 和 version
必须为零。一个账户只有一个币种和固定费率版本；计费估算由可信费率策略提供，客户端不能指定任意低估额度。快速限流不能代替此账户事务。

费用未知时 settle (PENDING_RECONCILIATION) 保留全部 held。预留到期只禁止新的发送，不自动返还资金；取消、网络超时和用量缺失同样不作为零费用证据。

最终结算使用 PROVIDER_BILL；明确未发送的释放使用 PROVEN_NOT_DISPATCHED，并在事务内再次检查
Attempt.dispatch。已发送但确认零费用的释放需要可信账单证据。最终结算一次性从 held 减去原预留，并把实际 charge 计入
charged。实际费用超过预留／限额时仍完整入账，available 可以为负，此后新的预留被拒绝。

reserve 重投返回已有预留的当前快照；settle 同键重投返回该结算首次提交的快照，后续核对使用新键和当前预留版本。通过
reservation (owner,id) 读取最新状态。相同 settlementKey 的金额、用量、状态、recordedAt 或证据发生变化时拒绝，最终状态不接受另一个键再次扣费。

## 4. 发布、重放与保留

Outbox 是数据库中的耐久指针，有独立 Worker、租约及 token。领取超时可重投；发布后 acknowledge，旧 token 的 ACK 被拒绝，同一次已提交
ACK 可重放。DISPATCH 的 ACK 表示消息已处理，不代表 Invocation 已成功。claim 的交付语义为至少一次，消费者以 messageId／业务键防重。

EVENT 指针只代表“有已提交事件可读”，发布通知可以乱序、重复或丢失；订阅者按排他 Cursor 从 EventStore
有序读取，不直接用通知推进权威终态。replay 为最多 256 条的一页，next 保留最后读取位置，不启动执行。

discardThrough 仅裁剪已知终态、已确认发布的历史，并耐久保存 retainedAfterSequence；过旧游标返回
CURSOR_EXPIRED，订阅层改读权威快照。裁剪后的 append 重投若原批次已不存在也返回
CURSOR_EXPIRED，不能冒充再次成功写入。调用者负责保留期限／归档策略；当前不自动清除幂等、结算或 Outbox 记录。

## 5. 装配与部署

模型受理由 `R2dbcGenerationAdmissionStore` 持久化；会话、调用事件、Outbox、预算和工具分别由 `R2dbcConversationStateStore`、
`R2dbcExecutionEventStore`、`R2dbcExecutionOutboxStore`、`R2dbcBudgetSettlementService`
等端口负责。写入使用同一个物理连接工厂和事务管理器。当前读、租约比较和提交时间取数据库时钟，持锁查询在事务完成时释放。

部署使用 [Compose 初始化基线](../../../../deploy/docker-compose.yml)。数据库表使用 `arte_ai_*`，会话表为
`arte_ai_conversation`。`workspace_snapshot` 保存持久化快照，`result_snapshot` 保存幂等操作的首次回执。快照编解码器使用稳定类型别名和
schemaVersion。部署通过 `ARTE_DB_R2DBC_URL` 提供 MySQL 连接，数据库初始化由部署入口执行。

## 6. 验证

在 JDK 21 中从仓库根目录运行。为真实库用例设置隔离实例的 `ARTE_R2_TEST_R2DBC_URL`、`ARTE_R2_TEST_MYSQL_USER` 和
`ARTE_R2_TEST_MYSQL_PASSWORD`。

```bash
mvn -f backend/pom.xml -pl arte-app -am \
  -Dtest=R2dbcMySqlIT,ToolChatRunStoreTest,ToolChatBudgetStoreTest,ToolBindingStoreTest \
  -Dsurefire.failIfNoSpecifiedTests=false test
```

真实库用例验证受理原子性、锁竞争、令牌围栏、预算和 Outbox 回滚。H2
用例验证工具聊天、预算与绑定的应用行为。搜索独立使用 [搜索回归脚本](../../scripts/verify-conversation-search-s5.sh)
验证实际索引及查询路径。
