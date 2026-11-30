# 首字优化第四批：本机部署、HTTP 热连接、SSE 与绘制

> 2026-10-14 历史验收记录。测量环境、日志和命令对应当时的构建。当前部署见 [部署说明](../../../../../deploy/readme.md)。

## 验收结论

已完成本批代码、配置、隔离回归和 localhost 真实模型验证，并按用户授权创建本机数据库副本、切换当前开发服务。
**一秒首字目标尚未稳定达成。** 相同正文及原生成额度的空历史样本，浏览器首段文字接收为 1304.7 ms、DOM 提交为 1313.7 ms、绘制机会为
1332.1 ms；随后复用供应商 TCP 的多轮样本分别为 1052.5、1062.2、1082.6 ms。

完整数字见 [batch4-deployment-streaming.json](../../measurements/2026-10-14/batch4-deployment-streaming.json)。
验收使用登录后的个人工作空间，与最初提供的 tenant/workspace/conversation/budget 不同，不能作为严格同条件的前后对照。 没有用
SSE 心跳、空帧、状态提示或占位文本充当模型首字。

## 本机数据库与运行服务

原云 MySQL 的 30 次热 `SELECT 1` 往返 p50 为 38.482 ms、p95 为 39.222 ms；查询加提交 p50 为 76.520 ms。 恢复后的本机库同口径分别为
**0.349、0.473、0.553 ms**。这是 旧同步 SQL 已连接后的探针，不含业务 SQL、连接池借用或浏览器耗时。
启动期间另一次本机采样存在抖动，原始结果一并保留，热态结果不能代表所有负载。

- 在停止原后端、确认无活动调用后，以一致性快照导出整个 `arte` 数据库，导出约 115 秒。原云库数据保留。
- 恢复至官方 `mysql:8.4` 容器 `arte-ai-local-mysql-57370e8b`，只映射 `127.0.0.1:13306`，数据卷为
  `arte-ai-local-mysql-57370e8b-data`，重启策略为 `unless-stopped`，时区与源库一致。
- 切换前逐表核对 123 张表、21,698 行，并核对预算、调用、Attempt、Outbox、控制修订、身份和工作空间等 13 张关键表的内容哈希，全部匹配。
- 原始压缩快照约 35 MiB，位于 `deploy/validation.local/ai-low-latency/cloud-before-switch.sql.gz`。 密码、管理连接文件、实际
  Spring 覆盖配置及快照均保存在该 Git 忽略目录中，限制目录和文件访问权限；报告与参数不包含密码。
- 新增本机私有 IDEA 配置 **`AIRichTextEditorApplication-local-ai`**，沿用原启动环境和模型凭据，通过
  `spring.config.additional-location` 加载私有本机数据源覆盖。原 **`AIRichTextEditorApplication`** 配置保留。
- 当前后端运行于 12636，已确认主数据源有 5 个 `arte_local` 连接。前端按原 `yarn start` 命令重启于 8080，实际交付新的 JS。
  本次切换的是主数据源，项目已有的其他命名数据源保持其配置。

当前新建会话和验收调用只写本机库。 **切回云库不会自动同步这些新写入。**

重新启动本机环境：先执行 `docker start arte-ai-local-mysql-57370e8b`，再选择上述 `local-ai` IDEA 配置启动后端，前端使用原开发命令。
切回云库：停止 `local-ai` 后端，启动原 `AIRichTextEditorApplication` 配置；前端仍代理 12636。保留本机数据卷与快照，以便单独核对或迁移本机新增数据。

历史压测使用以下属性覆盖本机数据源。复测时先恢复并校验隔离库，再用 `--spring.config.additional-location=file:...` 加载私有配置。密码由进程环境注入。

```properties
spring.r2dbc.url=${ARTE_AI_LOCAL_DB_URL:r2dbc:mysql://127.0.0.1:13306/arte?sslMode=REQUIRED&connectionTimeZone=Asia/Shanghai&forceConnectionTimeZoneToSession=true}
spring.r2dbc.username=${ARTE_AI_LOCAL_DB_USER:arte}
spring.r2dbc.password=${ARTE_AI_LOCAL_DB_PASSWORD}
spring.r2dbc.pool.initial-size=5
spring.r2dbc.pool.min-idle=5
spring.r2dbc.pool.max-size=10
```

## HTTP 热连接

模型 HTTP 原本已有连接池，但协议适配器在 `[DONE]` 时 `takeUntil` 提前取消 HTTP 正文，正常成功流也可能无法回池。 新增真实
TCP 端口断言先复现了该问题，再改为收到 DONE 后消费正常 HTTP 尾部，完成后才发布结束标记；异常长尾默认最多排空 100 ms，配置范围
1 ms–1 s。正文增量不等待排空，调用取消和总期限仍立即生效。DONE 之前的断流仍按失败处理。

启动时预热独立 Netty 事件循环及 TLS 资源，并显式启用 HTTP keep-alive 和 TCP keepalive；此预热不访问供应商、不读取凭据，
也不意味着预先建立远程 TLS 连接。凭据仍在实际发送时读取，连接版本、执行主体、解析地址、预算、lease/fencing 和发送前校验保留。
新增不含正文或凭据的 `AI_HTTP_CONNECTION ... reused=...` 日志。

真实样本 `34591134-33b6-46c2-968d-a7cec91e9319` 已记录 **`reused=true`**。该样本 Gateway 订阅至请求发送约 31 ms， 新 TCP
空历史样本约 96 ms；样本和历史不同，不能据此推导总体分位数。原连接池的空闲及生命周期边界仍有效，长时间空闲后的请求可能重新建连。

## SSE 与浏览器绘制

- `prepareWatch` 合并建连前的权限、归属和游标检查；同一次 HTTP 准备结果只允许一次订阅，并仅允许在一秒内交接。
  延迟订阅重新检查，定时撤权检查仍从原校验时刻计时，持久事件的当前权限检查保留。
- MVC SSE 写线程由队列 256 改为直接交接：4 个核心线程、最多 16 个线程。慢写可扩容至上限，避免新连接排队等待首字；
  上限耗尽时明确拒绝。该上限是当前开发配置，生产并发容量仍需压测，不能据此宣称高并发已验收。
- 开发代理使用有界 HTTP keep-alive Agent。Nginx 增加上游连接缓存，并对 `/arte/ai-new/` 显式关闭响应缓冲、缓存和压缩， 使用
  HTTP/1.1、空 Connection 头和 identity 编码。上游 origin 派生脚本支持 HTTP/HTTPS 默认端口与显式端口。
- 首段可用正文立即提交 React 状态；后续增量共用一个待执行 RAF。移除 Markdown 的第二层 RAF，避免高频增量不断取消回调、推迟首字。
  终态等权威更新仍立即提交，卸载和登出清理待执行帧。
- 增加 `?aiLatency=1` 本机诊断，记录受理、SSE 请求/连接、正文接收、可用正文、DOM 提交和绘制机会；只保留最近 32 个样本，
  不记录正文、Token 或身份。两次 RAF 表示 DOM 提交后的绘制机会， **不是浏览器像素级首字时间**；截图仅验证最终文字实际显示。

官方 `nginx:1.27-alpine` 隔离容器中，模拟后端先发首段、延迟 1500 ms 再结束，两次首段为 2.13/1.22 ms， 同一个上游 TCP
端口被复用，响应无 gzip。当前用户环境运行的是开发代理，Nginx 结果属于单独验证。
复测脚本：[ai-streaming.py](../../../../../deploy/tests/ai-streaming.py)。

## 浏览器真实样本与剩余预算

均使用真实 `deepseek-chat/default-text@v1`，输入额度 32768、超时 60 秒。时间从前端发送处理开始，单位 ms。

| 样本           | 输出额度 / 历史 | 受理返回 | SSE 连接 | 首段接收 |    DOM | 绘制机会 | 结果 / TCP                |
|----------------|-----------------|---------:|---------:|---------:|-------:|---------:|---------------------------|
| 首次冷路径     | 512 / 空        |    298.9 |    415.5 |   1494.4 | 1508.8 |   1514.5 | 额度耗尽，部分回复 / 新建 |
| 原正文、原额度 | 8192 / 空       |    272.3 |    366.4 |   1304.7 | 1313.7 |   1332.1 | 成功 / 新建               |
| 一句话总结     | 8192 / 多轮     |    634.7 |   1006.8 |   2188.6 | 2199.6 |   2215.2 | 成功 / 新建               |
| 再次原正文     | 8192 / 多轮     |    187.9 |    242.1 |   1052.5 | 1062.2 |   1082.6 | 成功 / 复用               |

第一条误用页面默认 512 Token，明确保留为截断样本，不能算成功完成原请求。之后已用 8192 Token 验证成功，前端设置保持该验收额度。
第三条显示开发环境仍有内部时延抖动，不能只取第四条最好值宣称达标，也没有足够样本给出生产 p95。

第四条按同一机器日志时间拆分：受理完成到 Worker 开始约 11 ms，Worker 到 Gateway 订阅 133 ms， Gateway 到请求发完 31
ms，请求发完到供应商首个数据帧 119 ms，首个数据帧到首段正文 574 ms。 最后一段包含空帧/正文等待与解码，当前日志不能把 574 ms
全部归因给供应商推理。SSE 在正文到来前已经连通， 前端从正文接收到 DOM 为 9.7 ms，至绘制机会为 30.1 ms。主要差距不在前端额外等待一帧。

后续仍需完成的具体工作：

1. 继续压缩受理/派发的数据库与应用内部成本。前三批隔离口径仍是提交 77、派发首段前 105 次 SQL，稳定发送复核 18 次；
   本批真实空历史提交的 HTTP 统计为 78 次，多轮为 83/85 次。低 RTT 解除了跨网往返的主障碍，但没有把这些 SQL 自动降至数十次。
2. 对“供应商帧到达、解析完成、首段正文映射”增加细分计时，区分空角色帧、实际正文等待和解码/冷路径成本。
   在固定工作空间、固定上下文、相同参数下分别采集新连接和热连接样本，再检查剩余首字预算。
3. 定位开发环境内部抖动，再以生产等价实例和数据库部署进行连续采样、并发/慢客户端验证；当前结果不足以承诺一秒 SLA。
   如供应商正文等待已占满预算，需实测更低 TTFT 的服务或部署位置，不能用空 SSE 帧替代正文验收。

## 回归与构建

- 后端相关回归 641 项：628 通过、13 跳过，失败和错误为零；沿用 workspace-baseline 与显式 Mockito agent。
  跳过的仍是需外部环境或基线开关的项目，独立 AI ProfileConfigurationTest 沿用前批排除口径。
- 默认 app 的 `NewAiRequestObservationTest` 另外 6 项通过；修正了诊断连接解包辅助方法的可见性及 旧数据库组件 代理解包，
  同时将
  `FOR SHARE` 计入锁定查询耗时。历史指标名 `forUpdateExecuteMs` 现在同时涵盖 `FOR UPDATE` 与 `FOR SHARE`，不是纯锁等待时间。
- 新增覆盖：真实 HTTP TCP 复用、凭据更新、资源预热无供应商请求、DONE 长尾上界、准备后延迟订阅撤权、单次订阅、慢写线程上界、
  首段同步显示、高频增量按帧合并、本地计时开关。
- 前端 16 个测试文件、266 项通过。后端 package、IDE 编译和前端生产构建成功。
- 全项目 TypeScript 检查仍有未修改页面/编辑器等既有错误；修改的 AI 聊天、计时和代理文件没有诊断。不能宣称全项目类型检查通过。
- Nginx 默认端口、origin 校验、实际流式交付及连接复用脚本通过；临时测试容器已清理，本机业务数据库容器和前后端服务保留运行。

运行资源预热、代理缓冲及 RAF 的行为参考：
[Reactor Netty](https://projectreactor.io/docs/netty/release/reference/http-client.html#_eager_initialization)、
[Nginx proxy_buffering](https://nginx.org/en/docs/http/ngx_http_proxy_module.html#proxy_buffering)、
[requestAnimationFrame](https://developer.mozilla.org/en-US/docs/Web/API/Window/requestAnimationFrame)。
