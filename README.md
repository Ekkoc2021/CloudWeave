# CloudWeave

生产线共用的 Agent 与知识问答平台。管理员配置并发布，员工打开应用，业务后端通过 HTTP 和 SSE 调用。当前版本用于受控联调。

- [离线学习手册](docs/guide.html) 在浏览器直接打开，包含流程图、操作实验、取舍和审查。
- [实际可配清单与三份草稿](docs/guide.html#configuration) · [22 种降级与容错场景](docs/guide.html#failure) · [118 项参考配置对照，可筛选和导出](docs/guide.html#matrix)
- [运行 API](docs/agent-runtime.openapi.json) · [迭代顺序](docs/plan.md) · [分阶段验证](docs/verification/)
- [目标架构](docs/agent-platform-plan.md) · [参考项目评审](docs/spring-ai-graph-review.md)。两篇是前期设计，已交付范围见学习手册。

## 本地启动

需要 JDK 21、Maven 3.9、PostgreSQL 16 和 pgvector。页面随服务端打包，启动无需 Node.js 或 Python。

1. 向当前进程注入 `CW_DB_PASSWORD`、`CW_ADMIN_TOKEN`、`CW_CHAT_KEY`、`CW_EMBED_KEY`。前两项分别是开发库密码和自定义平台管理令牌，后两项是 DeepSeek 与百炼的模型密钥。令牌使用独立随机值，32–192 位大小写字母、数字或 `._~-`。不要把凭证写入仓库或粘进对话。
2. 在项目根目录启动本地依赖。若有现成数据库可跳过 Compose，设置 `CW_DB_URL` 和 `CW_DB_USER`。需提供可执行迁移的空库和 vector 扩展。开发容器使用持久卷，首次创建的密码要保留。
3. 在根目录依次执行以下命令。

```sh
docker compose -f deploy/compose.yaml up -d --wait
mvn -f server/pom.xml package
java -jar server/target/cloudweave-server-0.1.0-SNAPSHOT.jar
```

打开 [本机应用中心](http://127.0.0.1:8186/)，用平台令牌进入。选「配置与发布」，填写标识 `assistant`、名称和系统指令，保存并发布。独立页在 `/apps/assistant`，同样要求令牌。知识问答需先导入知识库。关闭程序后可执行 `docker compose -f deploy/compose.yaml down`，保留数据卷。

| 配置 | 默认或含义 |
| --- | --- |
| CW_BIND / CW_PORT | 127.0.0.1 / 8186 |
| CW_DB_URL / CW_DB_USER | jdbc:postgresql://127.0.0.1:55479/cloudweave / cloudweave |
| CW_ADMIN_TOKEN / CW_SECOND_TOKEN | line-a 和 line-b 各自的管理员，仅配置的身份生效 |
| CW_USER_TOKEN | line-a 成员，默认授权应用 assistant、知识库 manual |
| CW_ALLOWED_AGENTS / CW_ALLOWED_KBS | 上述成员的授权清单，逗号分隔 |
| CW_CHAT_URL / CW_MODEL | https://api.deepseek.com / deepseek-v4-flash |
| CW_EMBED_URL / CW_EMBED_MODEL | https://dashscope.aliyuncs.com/compatible-mode / qwen3.7-text-embedding，1024 维 |

模型地址不含末尾 /v1。部署参数见 [application.yml](server/src/main/resources/application.yml)。要替换演示身份，按项目配置完整 cw.clients 列表。共享服务令牌不能区分终端员工，正式接入前需要网关身份委托或企业登录。使用外部模型前确认数据可出域。Compose 仅用于开发。

## 重跑验证

请用独立测试库和合成资料。集成测试会领取队列任务，运行时不要共用业务库。先关闭应用，设置 CW_DB_TEST=true 及测试库连接，执行 `mvn -f server/pom.xml clean package`。未设置开关时仅执行单元测试。随后正常启动服务。

真实联调需要三个不同的项目令牌和两项模型密钥，会消耗模型额度并写入测试应用。测试脚本使用 Python 3.10+ 标准库。工具联调需先将 [测试登记](deploy/test-mcp.json) 文件内容注入服务端环境变量 SPRING_APPLICATION_JSON，重启服务，再在另一终端启用本机模拟 MCP。

```sh
python scripts/mcp_fixture.py
```

在可读取三项项目令牌的独立终端执行以下命令。

```sh
python scripts/smoke.py
python scripts/knowledge_check.py
```

仅验证 RAG 可运行 `python scripts/knowledge_check.py rag`。浏览器检查需本机可解析 Node 的 playwright 模块，并可通过 CW_CHROME 指向 Chrome 可执行文件，运行 `node scripts/browser_check.cjs`。该脚本会改写测试项目下的 assistant 和 manual，禁止对业务环境执行。

## 服务边界

`server` 是 Spring Boot 模块化单体。catalog 管发布，identity 解析服务身份，runtime 负责任务与图，knowledge 负责索引和检索，tool 对接授权工具，context 提供记忆接口，model 隔离模型适配。web 提供原生页面。发布配置保存在 PostgreSQL，模型端点和 MCP 登记按部署配置。OpenViking 只预留接口。

对外部署前核对 [手册中的上线清单](docs/guide.html#review)。默认未提供员工 SSO、写操作审批、任意脚本执行、文档级 ACL、自动清理和多副本容灾保证。
