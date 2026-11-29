# AI 消息提交与执行查询早期验收

> 历史记录。保留初期接口、存储及模拟网关的验证条件。下方命令对应当期实现。

现行入口见 [消息提交](../api/chat-http-api.md)、[执行查询与停止](../api/invocation-http-api.md)
和 [配置发现](../api/configuration-http-api.md)。

## 消息提交早期验证

`ChatHttpIntegrationTest` 通过真实 MVC 参数绑定、隔离 H2 MySQL
模式和现有授权／服务／存储组件验证受理事务、相对超时重放、同键内容冲突、并发重复提交、会话版本与活跃调用冲突、跨主体／空间／预算隔离、缺少权限、容量与输出限制及异步身份捕获。测试不访问当前数据库、不调用外部模型。

```sh
mvn -o -f backend/pom.xml -pl arte-ai -am \
  -Dmaven.compiler.proc=full -Dmaven.compiler.release=21 \
  -Dslf4j.provider=ch.qos.logback.classic.spi.LogbackServiceProvider \
  '-Dtest=ChatHttpIntegrationTest,ConversationHttpIntegrationTest' \
  -Dsurefire.failIfNoSpecifiedTests=false test
```

## 配置发现早期验证

在 backend 目录使用 JDK 21：

```sh
mvn -o -pl arte-ai -am \
  -Dtest=ConfigurationHttpIntegrationTest,ConfigurationAssemblyTest,GenerationAssemblyTest,GenerationGatewayTest,ChatHttpIntegrationTest,BudgetHttpIntegrationTest \
  -Dlog4j2.loggerContextFactory=org.apache.logging.log4j.core.impl.Log4jContextFactory \
  -Dslf4j.provider=org.apache.logging.slf4j.SLF4JServiceProvider \
  -Dsurefire.failIfNoSpecifiedTests=false test
```

当前测试依赖同时包含 Log4j2 和 Logback 桥接组件，上面的 JVM 属性显式选择 Log4j2 上下文及 SLF4J
Provider，避免已有日志依赖冲突并兼容现有日志断言，不修改应用日志配置。 GenerationGatewayTest 和 ChatHttpIntegrationTest
使用本机临时端口模拟 HTTP／SSE，运行环境需允许监听 loopback；不访问真实供应商。

测试覆盖登录与 scope、权限隔离、精确版本、绑定去重边界、稳定顺序、费率版本兼容、空列表、
停用能力／连接、未支持的供应商／协议、推荐值容量约束、未初始化预算、公开字段白名单、 异步身份捕获、撤权后重新解析和默认关闭。真实
Spring 装配使用禁止访问的数据源及凭据解析器， 验证实际网关声明被发现服务使用而不打开数据库或发送请求。

配置发现与提交组合验收还覆盖：发现有效选项后撤销调用权限、预算授权，停用能力或更改预算费率， 复用发现的精确引用发起聊天提交时仍被拒绝；不创建
Invocation、Turn、上下文快照或 Outbox，也不预留预算。 前端对明确配置拒绝清除缓存并要求显式重新加载、确认和应用，保留会话草稿；网络、408、5xx
的未确认提交仍复用原幂等请求。
具体状态见[聊天恢复与隔离说明](../../../../frontend/src/pages/AI/Chat/README.md#恢复与隔离)。

## 执行查询、通知与停止早期验证

`InvocationHttpIntegrationTest` 使用真实 MVC 参数绑定、隔离 H2、现有授权／受理／派发／存储组件和测试网关信号，覆盖状态／结果、SSE
已完成重放和活动调用推送、提交后唤醒、事务回滚、空页与终态提交竞争、游标过期及身份隔离。不访问当前数据库或真实模型。

```sh
mvn -o -f backend/pom.xml -pl arte-ai -am \
  -Dmaven.compiler.proc=full -Dmaven.compiler.release=21 \
  -Dslf4j.provider=ch.qos.logback.classic.spi.LogbackServiceProvider \
  '-Dtest=InvocationHttpIntegrationTest,ChatHttpIntegrationTest,ConversationHttpIntegrationTest' \
  -Dsurefire.failIfNoSpecifiedTests=false test
```

Redis 集成测试仅在显式传入 `-Darte.ai.test.redis-address=redis://127.0.0.1:<临时端口>` 时运行；不读取应用 Redis 连接或真实凭据。
使用可销毁的独立 Redis 实例，不接生产数据。覆盖双实例通知、订阅断开期间已 ACK 事件的恢复、归属隔离和 HTTP-only 节点自动订阅。
本地预算测试覆盖终态先于结算、慢订阅者收到最后结算事件、广播失败未 ACK、账本／事件同事务回滚及幂等重放。

### 停止功能回归验证

```sh
mvn -o -f backend/pom.xml -pl arte-ai -am \
  -Dmaven.compiler.proc=full -Dmaven.compiler.release=21 \
  -Dlog4j2.loggerContextFactory=org.apache.logging.log4j.core.impl.Log4jContextFactory \
  -Dslf4j.provider=org.apache.logging.slf4j.SLF4JServiceProvider \
  '-Dtest=com.arte.ai.persistence.*Test,com.arte.ai.admission.*Test,com.arte.ai.execution.*Test,com.arte.ai.context.*Test,com.arte.ai.contract.*Test' \
  -Dsurefire.failIfNoSpecifiedTests=false test
npm --prefix frontend test -- src/pages/AI/Chat src/services/arte-ai
```

真实本机模拟 HTTP/SSE 与 H2 验证跨实例停止、部分回复保存、UNKNOWN／待对账、停止后同会话新问题实际派发、
停止轮次不进入模型上下文、旧预留不变，以及未派发额度释放失败重投。存储验证旧停止门闩恢复、迟到输出防护、 无取消标记及非生成
UNKNOWN 仍阻止继续，以及防重、裁剪、竞争、越权与事务回滚。前端验证停止及刷新后的输入恢复、
新问题独立提交、原调用不重发、重复点击、同键重试、订阅与卸载取消。测试不访问真实模型或生产数据库。

## 聊天界面早期方案基线

> 2026-11-18 现行 AI 范围确认。AI 功能以 `com.arte.ai`
> 的已实现能力及本文明确规划为准，按全新系统与全新业务数据部署和验收。功能范围由当前需求确定。

> 版本：V1.49；文档更新日期：2026-11-14；同步文章 V2.14 评审修订 2，补齐待确认收尾、工具来源继承、确认范围复用及共享交互。整体实现基线核对日期：2026-10-12（模型配置
> M0～M5 本机交付完成，生产环境及本页其他功能未重新全面验收）。公共空间首批
> HTTP、共用空间选择器、阶段 A
> 聊天页面、浏览器恢复机制和菜单初始化已交付。以下产品目标仍需按实际交付范围和验收记录判断，不表示阶段
> B／C 或动态 AI 授权的全部目标已经完成；后续交付范围见各节带日期的实施增量及专项说明。
>
> 聊天界面由左侧会话目录、中间聊天和右侧辅助栏组成。模型、助手和任务通过 AI 模块的公开契约接入。

会话栏详细功能、交互、数据和验收以[ARTE AI 会话列表需求及设计](../../../../docs/design/ai/ARTE%20AI%20会话列表.md) V1.22
为准；本文维护整体模块关系与共同约束。名称／正文搜索已另行启动[搜索专项 V0.11](../../../../docs/design/ai/ARTE%20AI%20会话搜索.md)
，双入口、按消息展示、后台扫描、IK、groupIds 空值与归档排除方向已确认；新增归档可取消及内部接口／默认空查询实现约定；S1～S5
已编码并完成阶段验证，页面双入口已接入；后端查询按开关装配且默认关闭，未部署；其余数值以专项标注为准。2026-10-15
按评审和用户性能要求统一窄屏模式、最近活动排序、编辑异常、服务端投影、独立元数据版本、100 条列表窗口与限定刷新。四项明确排除的
UI 优化保持原设计。三阶段代码、布局与真实目录操作已验证；性能采用分层基线，不代表生产容量认证。供应商调用超时，完整成功回复仍须复验；不改写阶段A历史交付事实。

租户、通用工作空间、成员关系、模型资源归属、共享授权、凭据和预算的权威设计见[ARTE 顶层需求及设计](../../../../docs/architecture/ARTE%20顶层需求及设计.md)
“设计 3.1～3.3、6.1、16”和公共及控制面接口。工作空间面向个人及组织，承载文章、集合、会话、助手、模型等资源；公共领域／API／规则／SPI
初期归 `arte-core`，`arte-ai` 消费公共能力并校验 AI 条件，`arte-app` 实现数据库／身份 SPI
及装配。本文负责聊天交互和接口接入，不另建租户、成员或权限体系。模型管理面向普通用户；早期首版只读源于当时接口能力限制，后续管理能力见第
5.5 节实施增量。

工具选择、人工控制与模型工具循环的需求和后端边界见 [AI TOOL 需求及设计](../../../../docs/design/ai/ARTE%20AI%20工具.md)第
10—12 章；这是独立的新功能阶段，当前纯文本交付和接口保持原状。计划在现有辅助区域选择允许工具、消息区展示工具步骤与审批，工具聊天由
kind=RUN 的 ToolChatRun 协调；Run 查询／游标与子 Invocation
分开。实施时同步带类型的回答候选、历史、会话活跃执行、列表／搜索投影及空间隔离；保留现有自定义滚动、目录窗口和文本流式体验。完整助手
CRUD 及通用 Workflow 引擎不作为工具聊天前置，本次不宣称这些能力已交付。

TOOL 专项 V0.2
对普通用户默认使用、调用预览、在线确认／独立审批窗口、未知结果责任与恢复作出细化；工具聊天计划提供“只重写回答／重新读取最新数据／重新执行操作”的明确选择，展示资料时刻及新鲜度。默认只重写不重新执行工具，未知写入不能因重新生成而重做；预览和提交计划不一致须重新确认。首次使用及异常恢复需按专项
NF-05、AC-37—40 做角色试用。当前页面与纯文本接口尚未实现这些变化。

2026-11-08 更新[会话异常恢复专项 V1.1](../../../../docs/design/ai/ARTE%20AI%20会话异常恢复.md)：普通文本调用本地处理终止后，
会话占用与远端结果、费用核对分开；明确确认原提交、重新生成和复制问题到输入框，以及上下文跳过、迟到事件和并发规则。
本次仅补需求与设计，ER-1～ER-6 均待实施；不迁移历史数据，不新增配置项。下文标注的恢复目标不代表当前代码已支持。 V1.1
另补会话级占用一致性读取、损坏恢复记录的隔离出口、具体账户授权的核对责任人与管理核对接口，以及有界自动读取和真实任务试用标准。
