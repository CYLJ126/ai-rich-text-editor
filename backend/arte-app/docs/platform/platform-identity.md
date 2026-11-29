# 公共身份与账户确认

> 状态：现行 · 适用范围：登录账户、当前可信主体及稳定身份映射 · 最后核对：2026-11-30

公共平台将登录账号映射到稳定主体。宿主从当前可信认证上下文读取账户事实，并通过应用 R2DBC 接入身份及授权。账号首次使用平台时，在可写事务中将生成的主体
ID 与账号绑定到 `arte_platform_principal_identity`
。后续访问以该表中的绑定为准，并按账号创建时间验证是否仍为同一账号。可见菜单、资源权限、模型和预算资格在所属业务边界分别校验。[R2DBC 账户服务](../../src/main/java/com/arte/app/platform/identity/R2dbcRbacAccountService.java) · [R2DBC 身份服务](../../src/main/java/com/arte/app/platform/identity/R2dbcRbacIdentityService.java)

## 账户与执行边界

账户事实和稳定主体映射独立于客户端请求提供的租户及空间。变更、停用或身份不匹配时按当前事实拒绝。真实写入在同一可写事务于相应门控内复核当前身份和资格。AI
执行记录保留已受理时的身份及范围，根据当前授权处理新的读写或外发。[公共持久化](platform-persistence.md) · [空间 AI 控制](platform-ai-control.md)

## 复验

身份、空间、权限回收及事务验证见 [R2DBC MySQL 用例](../../src/test/java/com/arte/app/platform/persistence/R2dbcMySqlIT.java)
。早期账号对照和阶段验证见 [身份适配阶段记录](../history/workspace/platform-identity-baseline.md)。
