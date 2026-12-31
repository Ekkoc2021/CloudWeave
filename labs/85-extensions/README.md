# 七个可运行的二次开发实战

先打开 [设计中心的模型接入课](../../docs/design.html#extend-provider)，再使用这里的命令。七项改动共用主工程的模型、权限、计量、检索、执行和评测代码。为了可以比较改动前后，扩展源码与测试以 [Git 补丁](changes.patch) 交付。原目录继续保持原有行为。不要把实验库、模拟凭据或示范协议用于生产。

## 十分钟内看到第一个断言

准备 JDK 21、Maven 3.9、Git 和 Python 3.10 以上。在 CloudWeave 的 Git 检出目录执行。生成器只读当前检出的指定路径，复制到新目录，再检查并应用补丁。工作树有同名改动时先核对差异，补丁位置不匹配会终止。

```powershell
python scripts/extensions_lab.py --prepare-only --out ../cw85-study
Set-Location ../cw85-study
mvn -f server/pom.xml "-Dtest=Lab85MessagesTest" test
```

预期 9 项通过。用例先在 Execution.messages 放入 46 或 47 条合成消息，由 prepare 补上系统和用户消息。普通聊天界面的 historyTurns 最多 10，不能靠增加聊天轮次精确重现这个边界。打开 `server/src/main/java/io/cloudweave/runtime/GraphRunner.java`，找到 `checkMessages`。在副本把大于 48 改成大于等于 48，再执行上面的 Maven 命令，观察两条路径的 48 条边界断言，再还原这个字符。这样能分辨测试是否真的覆盖你改的分支。

## 怎样把七项都跑完

回到原仓库根目录。数据库用例会写入并清理测试记录，需要一套独占的 PostgreSQL 16 和 pgvector。下列 PowerShell 命令使用自动生成的临时库密码、端口和容器名，只绑定本机。容器停止后数据消失。预留端口被占用时换一个空闲端口。已有名称以 cwtest 开头的本机专用测试库时可直接设置对应四个 CW_DB 环境变量，跳过容器创建与停止。

```powershell
$env:CW_DB_TEST = 'true'
$env:CW_DB_USER = 'cloudweave'
$env:CW_DB_PASSWORD = [guid]::NewGuid().ToString("N")
$env:CW_DB_URL = 'jdbc:postgresql://127.0.0.1:15485/cwtestlab'
$env:POSTGRES_PASSWORD = $env:CW_DB_PASSWORD
$container = 'cw85-' + [guid]::NewGuid().ToString("N")
docker run -d --rm --name $container -p 127.0.0.1:15485:5432 -e POSTGRES_USER=cloudweave -e POSTGRES_DB=cwtestlab -e POSTGRES_PASSWORD pgvector/pgvector:pg16
if ($LASTEXITCODE) { throw 'Test database failed to start' }
docker exec $container pg_isready -h 127.0.0.1 -U cloudweave -d cwtestlab
# 等到 pg_isready 显示 accepting connections 再运行
python scripts/extensions_lab.py
```

默认运行十个测试类，必须包含数据库测试，跳过会报错。控制台打印副本路径，保留副本便于断点调试。再次执行会生成新目录。可加 `--maven` 指定可执行文件，`--offline --repo` 指向已缓存依赖，`--full` 运行整个 Maven 测试集，`--media` 提供既有合成媒体夹具，`--browser` 运行检索工作台的 Chrome 验证。浏览器测试依赖可由 Node.js 解析的 playwright 和可用 Chromium，指定 Chrome 时将 CW_CHROME 设为可执行文件的绝对路径。若只在原仓库本地安装 playwright，先在原仓库执行 `$env:NODE_PATH = (Resolve-Path ./node_modules).Path`，让临时目录也能发现依赖。全量未提供媒体夹具时，另行检查媒体用例的跳过计数。

要继续验证[管理接口](../../docs/design-review.md#stage85)，先为原工程创建另一个空库，再切回原工程。严禁在预览库、共享开发库和生产库上运行。

```powershell
docker exec $container createdb -U cloudweave cwtesthttp
$env:CW_DB_URL = 'jdbc:postgresql://127.0.0.1:15485/cwtesthttp'
mvn -f server/pom.xml clean package "-Dtest=ContractInventoryTest"
python -m pip install openapi-spec-validator==0.7.2
python scripts/management_contract.py --validate
python scripts/test_management_contract.py
python scripts/management_http.py
# 本次创建的容器测试完成后再停止
docker stop $container
Remove-Item Env:POSTGRES_PASSWORD, Env:CW_DB_PASSWORD, Env:CW_DB_TEST, Env:CW_DB_USER, Env:CW_DB_URL
```

HTTP 脚本校验回环地址与 cwtest 库名前缀，启动后检查尚未初始化。务必提前建立独立空库。脚本会启动新进程并生成临时账号及密钥。每次重测新建另一个空库。合成的文件入队只检查 202 受理，未接入外部向量服务。

## 按业务问题选课

| 实验 | 在输出目录中追踪的关键类 | 验收证据 | 对照风险 |
|---|---|---|---|
| [调用另一家模型](../../docs/design.html#extend-provider) | ProviderSettings → ModelDirectory → SpringModels → LabChat | Lab85ProviderTest 5 项，旧协议与 LAB_CHAT 对话、计量、拒绝未授权工具 | 新协议只支持同步，不向模型供应方开放执行权 |
| [替换重排器](../../docs/design.html#extend-reranker) | HttpReranker → FlatReranker / DashScopeReranker | Lab85RerankerTest 14 项，边界分、异常索引、缺价格和降级 | 降级不能绕过质量门槛 |
| [限制每篇证据数](../../docs/design.html#extend-retrieval-field) | RetrievalProfile → RetrievalEngine → Ranking，另查 SelectionFactor | Lab85RetrievalTest 4 项、Lab85SelectionTest 1 项，外加浏览器 5 次保存回读 | 旧读者可能无法读取含有新字段的资源历史 |
| [专线订单只读工具](../../docs/design.html#extend-tool) | EnterpriseSettings → HttpToolApi → HttpTools | Lab85OrderToolTest 8 项，固定目标、对象校验、结果投影与重放 | 模拟登记、批准记录，HTTP 使用真实回环连接 |
| [同票两项单签合为双签](../../docs/design.html#extend-approval-rule) | Invocation → ToolApprovals → InvocationFence，另查 ToolInspection 和 PreviewChecks | Lab85ApprovalRuleTest 1 项、InvocationDatabaseTest 中 lab85 开头 4 项 | 历史单票与失去资格的签字必须在派发前复查 |
| [给图加首轮保护](../../docs/design.html#extend-graph) | GraphRunner 的编排分支和直通分支 | Lab85MessagesTest 9 项，含 48、49、工具回报后 50 条 | 条数无法代表令牌成本，准备阶段可能已经计费 |
| [首个返回工具是否命中](../../docs/design.html#extend-evaluator) | FirstToolEvaluator → EvalEngine → EvalInputs → EvalDiagnosis | Lab85FirstToolTest 3 项、Lab85FirstToolDatabaseTest 3 项 | 在线任务真实领取，事件由夹具注入。首个返回与首个尝试有区别 |

新增 52 项，连同原有 7 个 InvocationDatabaseTest 用例，专项共 59 项。要定位失败，打开副本中的 `server/target/surefire-reports/TEST-*.xml`，看 tests、failures、errors、skipped。老版本与实验版对比请使用不同的数据库。原工程 OpenAPI 描述原工程行为，实验字段没有被混入正式契约。
