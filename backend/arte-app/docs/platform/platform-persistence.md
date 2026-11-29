# 公共平台持久化与事务

> 状态：现行 · 适用范围：宿主 R2DBC、当前读、回执以及 Redis 游标和投递 · 最后核对：2026-11-29

平台与 AI 共用应用的 MySQL R2DBC `ConnectionFactory`、`DatabaseClient`
与响应式事务管理器。宿主通过 [R2dbcTransactionConfiguration](../../src/main/java/com/arte/app/config/R2dbcTransactionConfiguration.java)
提供公共事务入口。

## 公共事务边界

- [R2dbcPublicTransactionRunner](../../src/main/java/com/arte/app/platform/persistence/R2dbcPublicTransactionRunner.java)
  的 `required` 开启写事务，或加入同源且可写的现有事务。必须参与原事务的写入检查有效事务和当前可写状态。异常和回滚标记作用于实际事务。
- `readOnly` 和 `readOnlyStream` 使用独立的只读 REPEATABLE READ
  快照。已有活动事务时拒绝嵌入只读快照。受理和变更读取当前资格时按写门控和实际行锁重新核对，展示快照只用于本次读取。
- 身份、范围、权限代次、版本校验、业务写入及必要的回执、审计和 Outbox 在真实事务中协调。容器内切换响应式线程不更换事务连接。外部模型、工具或
  Redis 通知在相应的耐久提交边界之外执行。

## 权威数据与 Redis

MySQL 保存主体、租户、空间、成员、策略及当前写入事实。命令回执固定原请求身份和结果类型，成功提交后按当前授权读取。目录按稳定键分页，短期游标按实际调用配置存放在
Redis。游标失效后重新读取，权限仍从当前业务事实核验。

Outbox 的就绪记录由数据库事务领取，发布前退出领取事务。临时租约和确认围栏防止旧消费者确认新租约。消息发布失败保留已提交的业务与事件。消费者按事件身份防重，经
Redis 接收提示后可按业务版本重读权威状态。

## 部署与复验

连接使用 `spring.r2dbc.*`，运行依赖及默认值见 [宿主配置](../../src/main/resources/application.yml)
和 [运行架构](../../../../docs/architecture/ARTE%20运行架构.md)
。表结构由 [当前初始化清单](../../../../deploy/mysql/sql/arte-current-schema.sql)提供。

事务锁、原键防重、策略更改及回滚见 [R2DBC MySQL 用例](../../src/test/java/com/arte/app/platform/persistence/R2dbcMySqlIT.java)
。Redis
独立复验见 [RedissonReactiveCacheIT](../../src/test/java/com/arte/app/platform/persistence/RedissonReactiveCacheIT.java)
。早期装配与 SQL 口径见 [公共持久化阶段记录](../history/workspace/platform-persistence-baseline.md)。
