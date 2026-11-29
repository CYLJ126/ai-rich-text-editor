# 公共平台持久化与事务

> 状态：现行 · 适用范围：宿主 R2DBC、当前读、回执以及 Redis 游标和投递 · 最后核对：2026-11-30

平台与 AI 共用应用的 MySQL R2DBC `ConnectionFactory`、`DatabaseClient`
与响应式事务管理器。宿主通过 [R2dbcTransactionConfiguration](../../src/main/java/com/arte/app/config/R2dbcTransactionConfiguration.java)
提供公共事务入口。

## 公共事务边界

公共写入开启事务或加入同源的可写事务。最终授权与版本检查在实际提交事务中执行，失败时回滚本次操作的业务写入及关联记录。事务状态随响应式上下文传播。需要一致读取的展示查询在事务外发起，使用独立的只读
REPEATABLE READ 快照。外部模型、工具及 Redis
通知在相应的数据库事务之外执行。实现见 [R2dbcPublicTransactionRunner](../../src/main/java/com/arte/app/platform/persistence/R2dbcPublicTransactionRunner.java)。

## 数据约束与原子提交

数据库保证个人租户与默认空间关联、成员关系及命令身份的唯一性。空间目录采用稳定顺序，涉及目录排序的业务时间按 UTC 微秒处理。

接受空间邀请时，邀请状态、必要的租户及空间成员关系、回执和待发布事件在同一事务提交。已有有效成员沿用当前角色。事件在提交后投递。

## 权威数据与 Redis

MySQL 保存主体、租户、空间、成员、策略及写入结果。回执保留原请求身份和结果，提交后按当前权限读取。Redis
按运行配置保存短期游标，游标失效后重新浏览，目录权限仍按当前业务事实核验。

Outbox 的就绪记录由数据库事务领取，发布前退出领取事务。临时租约和确认围栏防止旧消费者确认新租约。消息发布失败保留已提交的业务与事件。消费者按事件身份防重，经
Redis 接收提示后可按业务版本重读权威状态。

## 运行配置

平台持久化随应用装配。事务、游标和投递配置分别用于以下行为。

| 配置                                        | 默认值           | 用途                                          |
|---------------------------------------------|------------------|-----------------------------------------------|
| `arte.platform.transaction.timeout-seconds` | `15`             | 新开的公共 R2DBC 读写事务超时，单位秒。       |
| `arte.platform.directory-cursor.ttl`        | `10m`            | 目录分页游标保留时间。                        |
| `arte.platform.redis.key-prefix`            | `arte:platform:` | 目录游标、发布锁和事件流的公共 Redis 键前缀。 |
| `arte.platform.outbox.enabled`              | `false`          | 启动后台投递器，并启用 RBAC 展示缓存。        |
| `arte.platform.outbox.batch-size`           | `50`             | 每轮最多领取的事件数。                        |
| `arte.platform.outbox.lease`                | `30s`            | 发布锁与已领取事件的租约。                    |
| `arte.platform.outbox.poll-interval`        | `1s`             | 投递器轮询间隔。                              |
| `arte.platform.outbox.retry-delay`          | `5s`             | 投递失败后再次可领取的等待时间。              |

本地 profile 关闭投递，Compose 使用 `ARTE_PLATFORM_OUTBOX_ENABLED=true`。关闭投递时，业务事务仍保存事件，供投递器重新启用后领取。

## 部署与复验

连接使用 `spring.r2dbc.*`，运行依赖及默认值见 [宿主配置](../../src/main/resources/application.yml)
和 [运行架构](../../../../docs/architecture/ARTE%20运行架构.md)
。表结构由 [当前初始化清单](../../../../deploy/mysql/sql/arte-current-schema.sql)提供。

事务锁、原键防重、策略更改及回滚见 [R2DBC MySQL 用例](../../src/test/java/com/arte/app/platform/persistence/R2dbcMySqlIT.java)
。Redis
独立复验见 [RedissonReactiveCacheIT](../../src/test/java/com/arte/app/platform/persistence/RedissonReactiveCacheIT.java)
。早期装配与 SQL 口径见 [公共持久化阶段记录](../history/workspace/platform-persistence-baseline.md)。
