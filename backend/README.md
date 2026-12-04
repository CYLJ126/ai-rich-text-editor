# ARTE 后端工程

ARTE 后端使用 Java 21、Spring Boot WebFlux 和 R2DBC。`arte-app` 负责启动与装配，其他模块提供平台契约、AI
与文章能力。[ARTE 运行架构](../docs/architecture/ARTE%20运行架构.md)

## 模块文档

| 模块                                         | 查阅内容                                       |
|----------------------------------------------|------------------------------------------------|
| [arte-ai](arte-ai/README.md)                 | 会话、模型与工具执行、预算、搜索接口和专项验收 |
| [arte-app](arte-app/docs/README.md)          | 宿主装配、身份和授权、环境配置与运维           |
| [arte-auth](arte-auth/README.md)              | 独立 OAuth 授权端、数据契约和 1A 隔离验收       |
| [arte-article](arte-article/README.md)       | 文章 AC0–AC11、公共契约和验收证据              |
| [arte-core](arte-core/PLATFORM_CONTRACTS.md) | 主体、作用域、授权和公共事务契约               |

## 启动与配置

- 容器启动、初始化、健康检查、升级与回退见 [Docker 部署](../deploy/readme.md)。Compose 管理服务启停，首次启动生成并持久保存
  SM2 和 JWT 密钥。[密钥持久化说明](../deploy/readme.md#sm2--jwt-密钥自动生成)
- 本地源码调试使用 JDK 21 和 Maven。根据 [配置示例](profile/app.properties.example) 准备本地
  `backend/profile/app.properties`，配置已初始化的 MySQL、Redis 和
  Elasticsearch。全新数据库使用[当前初始化清单](../deploy/mysql/sql/arte-current-schema.sql)
  ，运行参数见 [应用配置](arte-app/src/main/resources/application.yml)。
- JWT 密钥可配置在 `backend/profile/app.properties` 的 `jwt.base64-secret-key` 中，修改后需重新执行 Maven
  资源过滤并重启。该值会写入构建产物；也可在启动时通过环境变量 `JWT_BASE64_SECRET_KEY`、外置 Spring
  配置或参数 `--jwt.base64-secret-key=...` 提供并覆盖构建值。
- 从仓库根目录运行以下打包命令，制品位于 `backend/arte-app/target/arte-app-boot.jar`。调试配置经 Maven
  过滤写入构建资源，本地制品按本机配置管理。发布镜像构建见 [Docker 源码构建](../deploy/readme.md#从当前源码构建)。

```sh
mvn -f backend/pom.xml -pl arte-app -am -Pdev -DskipTests package
```

## 验证入口

模块回归通过 Maven
执行。MySQL、Redis、搜索及真实模型使用隔离服务，已有验证环境、结果和复跑入口见 [ARTE AI 部署验收](../docs/verification/ARTE%20AI%20部署验收.md)
。专项用例和原件从各模块索引进入。
