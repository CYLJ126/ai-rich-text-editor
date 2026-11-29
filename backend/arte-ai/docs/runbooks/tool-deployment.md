# AI 工具部署与首次使用

> 状态：现行 · 适用范围：工具初始化、授权和首次本地文本工具调用 · 最后核对：2026-11-30

首次验证可以使用 `text.countCodePoints@v1`。这个本地免费工具按 Unicode 码点计数。`A😀中` 返回 `{"codePoints":3}`，预算状态为
`NOT_RESERVED`。工具固定最多 30 秒、1
次尝试，输入与输出仍受有效字节上限约束。请求、绑定与服务端限制可以缩短有效期限。固定策略见 [LocalTextTools](../../../arte-app/src/main/java/com/arte/app/platform/ai/tool/LocalTextTools.java)。

## 部署与权限

1. 按 [当前部署清单](../../../../deploy/mysql/sql/arte-current-schema.sql)
   初始化空库。工具目录、发布、绑定、审批、调用与预算结构随清单创建。环境菜单分配见 [环境配置部署与排障](../../../arte-app/docs/operations/environment-configuration.md)。
2. 为操作人员分配「环境配置 → 工具配置」菜单。查看工具目录需要 `aiTool:list`，准备本人绑定、预览和调用需要 `aiTool:invoke`
   。首次发布工具使用同时具备 `aiTool:manage` 和 `aiConfiguration:manage` 的账号。
3. 为目标工作空间开启 AI，并核对当前成员、空间政策和调用资格。可查看 [工具 HTTP 接口](../api/tool-http-api.md#当前权限)
   中的权限矩阵。
4. 设置 `arte.ai.enabled=true`，工具服务和执行 Worker 随 AI 自动启动。工具任务领取要求节点上配置的审核摘要与实际发现清单一致。
   从 [工具清单计算测试](../../../arte-app/src/test/java/com/arte/app/platform/ai/ToolManifestCalculatorTest.java)取得摘要，
   按目标节点设置 `arte.ai-execution.scheduling.tool-manifest`，或使用环境变量 `ARTE_AI_EXECUTION_SCHEDULING_TOOL_MANIFEST`。
   多实例部署时，可通过 `arte.ai-events.transport=redis` 跨实例传递事件。 [AI 配置模板](../../src/main/resources/ai/config/application.properties)

## 首次发现、发布和试用

1. 启动后核对本节点发现状态及工具清单。必要时由管理账号调用 `POST /arte/ai/tool/refreshLocalCatalog`，传入实际 `scope`、
   `reason` 和独立的 `Idempotency-Key`。核对 `nodeDiscoveryHealthy=true` 和 `nodeChecksum`。发现登记工具候选，发布单独确认。
2. 确认精确工具引用尚未发布后，调用 `POST /arte/ai/tool/publishTool`，使用独立的 `Idempotency-Key`
   。以下以首次发布为例，已有发布记录时先读取当前版本。命令结果待确认时用原键和原正文核对。

   ```json
   {
     "scope": {"tenantId": "实际租户", "workspaceId": "实际空间"},
     "tool": {"type": "tool", "id": "text.countCodePoints", "version": "v1"},
     "expectedVersion": "0",
     "reason": "发布已评审的本地文本字符计数工具",
     "review": {
       "examples": [{"input": {"text": "A😀中"}, "output": {"codePoints": 3}}],
       "riskEvidence": "仅处理本次文本，采用本地免费只读策略。",
       "minimumApproval": "NONE"
     }
   }
   ```

3. 在「环境配置 → 工具配置」打开文本字符计数详情，准备本人默认配置。回到本人配置发起调用，输入 `A😀中` 并预览。核对免费策略、版本和限制后确认执行。
4. 结果应显示执行成功、`NOT_RESERVED` 和 `{"codePoints":3}`。刷新页面核对原调用编号及结果。修改输入后重新预览。需要停止时使用调用记录中的显式停止动作。

## 受理待确认

提交超时后保存本次输入及操作键，通过页面的确认原调用操作核对受理状态。刷新会恢复待确认记录。确认结果后按原调用编号查看进度；如果要另发独立调用，先处理页面关于暂存和可能重复执行的提示，再重新预览确认。

## 其他工具与验收

- HTTP 与 MCP 工具分别按各自的出口、凭据和节点清单启用。参见 [HTTP 工具](../implementation/tools/tool-http-remote.md)
  和 [MCP 工具](../implementation/tools/tool-mcp.md)。
- 收费工具的精确费率、预留和费用核对见 [工具计费](../implementation/tools/tool-billing.md)。
- 本机验证的覆盖范围与性能数据见 [S2-09 集成验收](../../acceptance/tools/tool-acceptance.md)
  。分阶段观测方法见 [工具性能记录](../../acceptance/tools/tool-performance.md)。
