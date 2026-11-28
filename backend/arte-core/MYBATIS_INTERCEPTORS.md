# MyBatis 拦截器对照测试契约

`arte-app` 的测试装配 `MybatisPlusConfig` 按查询、插入、更新、删除、乐观锁、分页的顺序注册插件。AI 的线上数据库操作通过 R2DBC 完成，执行、会话、工具和预算存储在事务中校验主体与工作空间，并维护租约及 fencing。

## 注解与身份

`@MybatisParams` 的优先级为方法、Mapper 接口、实体类。方法上的 `ignore=true` 可以覆盖实体上的注解；实体参数支持 MyBatis 的 Map／foreach 包装和继承关系。冲突的重载方法或实体策略直接报错。

默认 `queryFields={createBy}` 同时约束 SELECT、UPDATE、DELETE。默认 INSERT 写入四个审计字段，UPDATE 写入 updateBy/updateTime；同名显式审计值也由可信上下文覆盖。`queryFields={}` 是共享表策略，仅关闭创建人条件，仍保留配置的写入审计。`ignore=true` 跳过该方法的全部自定义处理，调用者须独立完成授权。

测试表的 create_by/update_by 取自 UserContext 中的用户名。需要身份的语句在缺少可信用户名时直接失败。时间审计使用 LocalDateTime 和 JVM 时区，并通过 JDBC 参数绑定。对照测试在执行语句的线程上建立受信 UserContext 作用域，退出时恢复该线程的上下文。

## SQL 与执行器

查询在缓存键生成前改写；对 LIMIT、JOIN、UNION、CTE、嵌套表达式中的子查询，按最终 SQL 的占位符顺序重建 ParameterMapping。原 TypeHandler、JdbcType、foreach/bind 参数保留。无匹配目标表的读取不会添加多余参数。

写操作在 Executor.update 安装一次无执行状态的 SqlSource 包装器，每次获取 BoundSql 都重新绑定当前审计值。SQL 中没有用户字符串或时间字面量，因此 SIMPLE、REUSE、BATCH 都使用本次执行的值，不依赖 StatementHandler.prepare 是否被调用。SQL 阶段及审计数据不再存入 ThreadLocal，审计值不在插件日志中输出。

支持显式列名的单行／多行 VALUES INSERT、单表 UPDATE／DELETE 和分号分隔的旧批量 UPDATE。写入目标表与注解不符、必需处理的 SQL 无法解析、未知审计字段或参数数量不符都直接失败。INSERT SELECT、upsert、多表 UPDATE／DELETE 等需要专门的可信策略，插件不会静默放行；确有需要时在单独 Mapper 方法明确忽略，并由该业务方法落实审计和授权。`_arte_audit_` 是保留的内部参数属性前缀。

## 忽略作用域

测试可在已授权的同步操作中使用 `MybatisInterceptor.ignoreScope()`。

```java
try (var scope = MybatisInterceptor.ignoreScope()) {
    // 已授权的同步操作；支持嵌套，异常退出也恢复上一层状态。
    mapper.selectList(wrapper);
}
```

作用域须在打开它的线程按嵌套顺序关闭。创建异步 Publisher 与执行数据库语句可能发生在不同线程，作用域应包围实际执行。

## 验证

`MybatisInterceptorTest` 使用 H2 和真实 JDBC 绑定验证参数顺序、批量插入、带引号用户名、审计覆盖、BATCH／REUSE、方法覆盖、缺失身份、作用域异常恢复、写入创建人保护及失败关闭。`MybatisPlusInterceptorCompatibilityTest` 复现应用插件顺序，验证 BaseMapper、分页总数／记录和乐观锁同时生效。

从 backend 执行：

```bash
mvn -o -pl arte-app -am \
  -Dmaven.compiler.proc=full -Dmaven.compiler.release=21 \
  -Dslf4j.provider=ch.qos.logback.classic.spi.LogbackServiceProvider \
  '-Dtest=com.arte.core.interceptor.*Test,com.arte.ai.persistence.*Test,com.arte.ai.contract.*Test,com.arte.ai.context.*Test' \
  -Dsurefire.failIfNoSpecifiedTests=false test
```

H2 回归验证拦截器映射和 JDBC 事务。R2DBC 的 MySQL 事务覆盖由 `R2dbcMySqlIT` 提供。
