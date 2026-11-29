# S4-06 隔离浏览器验收

日期：2026-10-21。使用 `scripts/tool-chat-s406-browser/server.mjs`、真实 BusinessChatPanel 与 HTTP 模拟服务，非业务库／真实模型／真实
RBAC 环境。

已检查：默认文本模式不查询工具；明确选择绑定与金额后提交一次 RUN；实际模型子 ID 的文字预览；审批固定内容和决定窗口展示；UNKNOWN
无重新生成入口；停止请求保存并以同版本状态展示；刷新页面恢复同一 Run；最终回答和按币种精确金额；旧回答快照确认只准备草稿；资料刷新保持专用只读模式。

页面上的“测试”按钮只切换模拟状态。审批决定提交及真实工具副作用不在此浏览器结果中，分别由现有审批组件测试和后端循环／授权测试覆盖。

- [桌面最终回答](../tool-chat-acceptance/desktop.png)：1280×720，工具过程与回答分开展示，三种后续动作名称明确。
- [预算与局部滚动](../tool-chat-acceptance/budget.png)：保留 `0.100000000000000001`、`0.699999999999999999`
  原始金额字符串，不合并币种／使用浮点数。
- [375px 窄屏](../tool-chat-acceptance/narrow.png)：实际浏览器视口 375×720；DOM 测量
  document.scrollWidth=375、clientWidth=375，聊天及消息滚动区宽度 351，无整页横向溢出；已恢复视口覆盖。

自动化范围、实际环境待验项和原始工具结果复用限制见 [实施记录 §37](../../../../../../backend/arte-ai/docs/history/tools/tool-implementation.md#37-s4-06chat-工具聊天与显式再生成2026-10-21)。
