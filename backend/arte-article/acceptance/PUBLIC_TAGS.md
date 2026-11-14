# 工作空间公共标签验收

范围为顶层 WT01～WT08 和文章 AV76～AV82。标签表从空表创建，验收数据写入本机隔离 MySQL，搜索投影写入带 IK 的隔离
Elasticsearch。Chrome 使用三个测试身份操作实际管理树、文章标签面板和文章主页组件。验收桥使用 Spring MVC
和正式授权服务，通过回环入口注入测试身份。实际登录、JWT 过滤器和目标环境部署属于环境验收。

| 编号                   | 验收证据                                                                                                                                                                                  |
|------------------------|-------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|
| WT01、WT02、AV76       | 浏览器覆盖管理员创建父子标签、文章编辑者独立勾选子标签、读者查看已选项。接口验证成员无法写树，管理员也无法读取私有文章的关联。后端验证两个空间同名、规范名冲突、跨范围和未知资源类型。    |
| WT03、WT07、AV78、AV80 | 浏览器比较拖拽和键盘移动的服务端父级及排序，读者使用同一 URL 回读改名、归档与恢复后的标签。SQL 验证规范名匹配和直接绑定。后端覆盖并发成环、过期落点、同位操作、归档禁止新增和恢复前解绑。 |
| WT04、AV77、AV79       | 后端验证相同资源版本竞争、事务回滚、幂等和失权后重放。浏览器联验撤权后的绑定读取、资源反查和索引查询。前端测试覆盖原幂等键重试及版本冲突后的差异确认。                                    |
| WT05、WT06             | 隔离库安装原始 DDL。后端验证真实文章适配与测试模型适配的绑定、版本推进、授权反查和模型最终清理。ES 验证同一文章版本下旧投影不能覆盖更新的标签名。                                         |
| WT08、AV81、AV82       | Chrome 验证 390px 键盘移动及切换标签页保留文章待选项。前端回归覆盖空树、加载失败、跨页相邻项、落点冲突、正文先保存、标签冲突以及待添加项归档。                                            |

## 本次结果

Chrome 三角色联验通过。管理员从空树创建父子标签，编辑者仅保存子标签，读者保存筛选 URL。经历改名、归档、恢复后，原 URL
始终返回有权读取的文章。拖拽与键盘在相同位置产生一致的父级和排序。撤权后，绑定、反查、主页和索引均不再交付该文章。

181 项前端回归及 91 项后端回归通过，另有一项独立浏览器桥测试通过。全量 TypeScript 检查仍报告 108 项既有错误，本次验收改动未出现新类型错误。Umi
生产构建报告读取 @utoo/pack 失败并在无产物状态下停止，生产包和部署结果仍待验证。

## 复跑

准备仅监听回环的一次性 MySQL 8.4 和 Elasticsearch 9.4.2，安装匹配版本的 IK 插件。MySQL 使用现有隔离测试约定，账号为
root，密码为 platform-test。验收会创建和删除随机测试库。

在仓库根目录使用 JDK 21 启动验收桥，端口替换为容器实际映射。

```sh
mkdir -p /tmp/arte-tag-acceptance
mvn -f backend/pom.xml -pl arte-app -am -Pworkspace-baseline \
  -Dtest=ArticleTagBrowserAcceptanceTest -Dsurefire.failIfNoSpecifiedTests=false \
  '-Dplatform.acl.test.mysql=jdbc:mysql://127.0.0.1:13326/mysql?serverTimezone=UTC&useSSL=false&allowPublicKeyRetrieval=true' \
  -Darticle.search.test.es.port=19200 \
  -Darticle.tag.browser.ready=/tmp/arte-tag-acceptance/ready test
```

桥写入就绪文件后，在 frontend 目录运行 Chrome 验收。非 macOS 环境用 CHROME_PATH 指定浏览器。每次完整运行使用新启动的验收桥。

```sh
node scripts/article-tags-browser/check.mjs /tmp/arte-tag-acceptance/ready
touch /tmp/arte-tag-acceptance/ready.stop
```

后端回归类为
ResourceTagIntegrationTest、ResourceAclIntegrationTest、WorkspaceHttpIntegrationTest、ArticleSemanticSearchTest 和
ArticleElasticsearchIndexTest。前端回归包括 WorkspaceTagsPanel、ArticlePublicTagsPanel、ArticleHome、ArticleRichTextLayout 和
useArticleWritingSession。
