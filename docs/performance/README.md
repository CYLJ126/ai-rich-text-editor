# ARTE 性能回归

使用云端 `arte_stable` 的只读快照，在本机 `127.0.0.1:3306/arte_test_performance` 建立可重复的性能基线。范围包括平台工作空间、文章读取与编辑、文章 AI、会话提问、工具和任务。快照跳过 dailywork 表，接口场景也排除 dailywork。

## 复跑 P01

在项目根目录执行。需要本机 Docker、3306 对应的 MySQL 容器、Java 21、Maven 及已安装的前端依赖。隔离环境使用本机已有的 `redis:7.4-alpine`、`eclipse-temurin:21-jre-noble` 和 `node:22-alpine` 镜像。

1. 把本地 `arte_test_u` 的密码放在 `.local/mysql-password`。文中的 `.local/` 均位于 `docs/performance/` 下。目标库须为空。快照工具使用项目后端配置连接源库。它打开只读事务读取清单，随后使用 `mysqldump --single-transaction --skip-lock-tables` 导出 InnoDB 表。快照模式跳过触发器、例程和事件。导入后对比表名及每张表的行数。明细、原始快照与哈希保存在指定目录。
2. 选择本地副本中能访问样本文章及模型授权的账号。快照完成后，可以用 `local-login.py` 仅更新该账号的本地副本密码。它生成一次性登录夹具，保留原账号的工作空间和权限。
3. 构建待测版本并启动隔离后端。Docker 内部网络连接本机 MySQL 和本轮专用 Redis。后端与测试工具共享该网络命名空间。测量流量到达容器内的 12637，不需要关闭正在运行的 IDEA 或前端。应用的外部网络访问由 Docker 内部网络限制。按本轮配置关闭了搜索、外部媒体和自动化入口。后台执行 worker 仍运行。
4. 对每个套件单独运行串行和四并发两档，固定同一个快照、测试账号、文章、版本和运行参数。若要更换样本，归档 `.local/article-pin.json` 再选择。文章与会话写入场景会改变本地数据，跨版本复测前应恢复对应的起始快照。每个场景先跑一次预热，再测 30 次。用同一份日志配置比较前后结果。

```sh
python3 -B docs/performance/tools/snapshot.py --apply --output docs/performance/.local/P01-snapshot
python3 -B docs/performance/tools/local-login.py YOUR_APP_ACCOUNT
mvn -f backend/pom.xml -pl arte-app -am -Pdev -Dmaven.test.skip=true package
sh docs/performance/tools/isolated-server.sh start
export ARTE_PERF_LOGIN_USER=YOUR_APP_ACCOUNT
sh docs/performance/tools/run-baseline.sh docs/performance/core-scenarios.json docs/performance/.local/core-serial.json 30 1
sh docs/performance/tools/run-baseline.sh docs/performance/ai-scenarios.json docs/performance/.local/ai-serial.json 30 1
# 四并发时以 30 4 复跑并使用新的输出文件。
sh docs/performance/tools/isolated-server.sh stop
```

数据库容器名不是 `mysql` 时，快照和登录脚本用 `--container`，隔离后端用 `ARTE_PERF_MYSQL_CONTAINER`。当前版本的包内 Redisson 配置使用 `redis://127.0.0.1:6379`，与专用 Redis 共用网络命名空间。如果开发配置更改了 Redis 地址，先为性能制品恢复该包内地址，再启动。

使用以下方式合并客户端测量与 AI HTTP、SQL 日志。每次采样后，脚本将当时的日志复制到与报告同名的 `.logs/` 目录。将目录内的 `sql-*.log.gz` 和 `sql.log` 一并作为 `--sql` 参数传入。脚本仅输出分布和错误计数。SQL 执行时间合计可能包含重叠查询。没有关联数据的指标记为 `null`。

```sh
python3 -B docs/performance/tools/summarize.py docs/performance/.local/core-serial.json \
  --sql docs/performance/.local/core-serial.logs/sql.log \
  --http docs/performance/.local/core-serial.logs/info.log
```

HTTP 计时从客户端发起请求到完整读取响应体。按 HTTP 状态、应用成功码和场景约束判断有效样本。P95 采用最近秩法。场景前置步骤失败时标明未执行的下游样本。工具退出非零表示至少一个场景没有得到指定数量的有效样本，已采集的数据仍保留。

## 验收和记录

单用户预热后，工作空间、文章和任务读接口 P95 目标为 500 ms，模型发现为 1 秒，文章 AI 准备为 1.5 秒。四并发报告耗时分布与错误原因。模型和工具验收应另记受理、派发、可用结果与文章应用阶段的耗时，使用有固定响应的本地服务测应用端，再单独记录真实服务表现。

每轮记录代码版本、快照哈希、账号及样本类型、连接池和后台任务配置、预热次数、样本和成功率、P50／P95／最大值及关键 SQL 指标。相同条件下对比每轮的变化及权限、幂等和恢复回归结果。基线和测试脚本随 `feat:arte-024-PXX-XXX` 提交。只提交脱敏汇总。数据库备份、测试凭据、原始 HTTP 采样和日志留在忽略的 `.local/` 下。

P01 的实际覆盖与证据见 [P01 记录](baseline/P01.md)。

P02 的模型发现前后对照与撤权验证见 [P02 记录](baseline/P02.md)。

后续记录覆盖 [P03 提问受理](baseline/P03.md)、[P04 文章首屏与 AI 写回](baseline/P04.md)、[P05 整体验收](baseline/P05.md)、[P06 派发限额与任务终态](baseline/P06.md) 和 [P07 文章 AI 数据库延迟对照](baseline/P07.md)。

开发环境聊天发送无反馈的复现见 [P08 聊天发送](baseline/P08.md)。

聊天生成达到截止时间的排查、正式聊天接口测试场景与本地后端启动方式见 [P09 聊天生成超时](baseline/P09.md)。

目录侧栏的路径、列表及权限读取对照见 [P10 文章目录展开](baseline/P10.md)。

目录内文章验权的串行、四并发、模拟数据库延迟及撤权对照见 [P11 目录内文章批量验权](baseline/P11.md)。

第二轮 AI 调用优化见 [P01 文章快捷 AI 快照查询](baseline/arte025-P01.md)、[P02 受理事务内复用工作空间配置](baseline/arte025-P02.md)、[P03 批量读取模型版本](baseline/arte025-P03.md)、[P04 批量锁定模型资源](baseline/arte025-P04.md)、[P05 精简翻译受理](baseline/arte025-P05.md)、[P06 发包前复核、故障恢复与 Docker 验收](baseline/arte025-P06.md) 和 [P07 精简派发与引用写回读取](baseline/arte025-P07.md)。

翻译受理事务内复用、发包前复核和 32 ms 四并发复测见 [第二轮 P08 验收记录](baseline/arte025-P08.md)。

正式文章 AI 的摘要复核、准备正文复用和采纳修订复用见 [第二轮 P09 验收记录](baseline/arte025-P09.md)。

AI 事件补读、取消唤醒和限流窗口查询合并见 [第二轮 P10 验收记录](baseline/arte025-P10.md)。

生成 Worker 批量取消检查、漏通知恢复与限流饱和复测见 [第二轮 P11 验收记录](baseline/arte025-P11.md)。

取消慢批次隔离和四维活跃 permit 计数见 [第二轮 P12 验收记录](baseline/arte025-P12.md)。

单条取消查询时限、下一周期重试和连接池饱和下的失租验证见 [第二轮 P13 验收记录](baseline/arte025-P13.md)。

双 Worker 的聊天、文章任务与 HTTP 工具派发，以及持续限流下的 Redis
退避判断见 [第二轮 P14 多 Worker 派发基线](baseline/arte025-P14.md)。

聊天模型资格复用、发包前校验及 32 ms 饱和组的额度对照见 [第二轮 P16 验收记录](baseline/arte025-P16.md)。

内置 HTTP 模型连接借用优化及双账号配对压测见 [第二轮 P17 验收记录](baseline/arte025-P17.md)。

普通文本聊天登记后的只读配置准备及配对压测见 [第二轮 P19 验收记录](baseline/arte025-P19.md)。

生成派发许可回收、恢复短延期和当前授权查询复用见 [第二轮 P21 验收记录](baseline/arte025-P21.md)。复用保留与撤去的两轮交叉对照见 [P21 共享策略复用隔离复测](baseline/arte025-P21.md#共享策略复用隔离复测)。

同账号并发的账号行锁诊断、空目录回归和一致性快照复测见 [P12 目录读取的账号锁等待](baseline/P12.md)。

宽目录授权结果消费、位置和状态重复读取的定位及前后对照见 [P13 宽目录列表首屏](baseline/P13.md)。
