# CloudWeave · Agent 平台与评测中心

CloudWeave 面向多个业务项目提供 Agent 配置、知识检索、工具审批、工作流、在线调用和质量评测。用电信专线工单来理解它，客户问「什么时候修好」，坐席查实时工单，独立审批人复核工具调用，助手结合通报制度组织回答。**首次通报时限不能当作修复承诺。**

## 从七服务开始

第一次接触 Agent，请先打开 **[架构第一课 · 一张专线工单走过七个服务](docs/architecture-lab.html)**。无需启动项目就能看业务、画架构图、比较选型和练习排障。准备实操再读 [七域实操、验收与面试地图](docs/architecture/119-independence.html)。旧版页面截图和端口仅供理解业务。使用当前分库版本请按下面步骤启动。

| 位置 | 责任 |
| --- | --- |
| Nginx 58900 | 统一入口，保留 Token、账号、原 HTTP 接口及 SSE |
| IAM、Studio、Runtime、Model、Knowledge、Tool、Evaluation | 按此顺序占用 HTTP 58901–58907、Dubbo Triple 58911–58917。每个进程只打包本域实现 |
| 控制库 | 六个非 Runtime 服务分 schema、分账号 |
| Online | Runtime 的主库和运行快照。Model 的断路器、Knowledge 的在线检索配额也在此，各用受限账号 |
| 两个预留库 | Runtime、Model 分别持有自己的 Seata TCC 账本 |

先准备本机 JDK 21、Maven、Python 3.11+ 和 cryptography、Nginx、PostgreSQL 与 pgvector、Redis、RocketMQ、Nacos、Seata TC。本轮用 PostgreSQL 16.15 及本机合成服务验证。先用 `java -version`、`javac -version`、`mvn -version` 确认当前终端都使用 JDK 21。IDEA 的项目 SDK 不会自动修改 PowerShell 的 PATH。账本演练会直接用 java 启动 Java 源文件，若解析到 Java 8，应用即使已启动，对账工具也会失败。[旧启动手册](docs/architecture/98-start.html) 中的中间件和 application.json 示例仍可参考。旧版共享库、四个 Online 副账号和角色集群配置不能混用。

### 构建、分库与启动

1. 使用空的本机演练实例。在仓库外建立私有目录并准备 application.json、Nacos 凭证和数据库安装账号的密码文件。不要把凭证提交到仓库。下面示例假设 PostgreSQL 监听 58487，JDBC 驱动已由 Maven 下载，安装账号能创建库、角色和扩展。
2. 从仓库根目录执行下面命令。bootstrap 只接受新库。保留原库，禁止把脚本直接当作现有生产数据的在线搬迁工具。旧实例再次启动时跳过两条建库命令，使用 verify 复核。

```powershell
$lab = Join-Path $HOME '.cw-local'
$env:CW_DB_PORT = '58487'
$env:CW_DB_USER = 'postgres'
$pw = Join-Path $lab 'postgres.pw'
$driver = "$HOME/.m2/repository/org/postgresql/postgresql/42.7.11/postgresql-42.7.11.jar"
mvn -B -pl services/iam,services/studio,services/runtime,services/model,services/knowledge,services/tool,services/evaluation -am package
$jar = 'services/iam/target/iam-1.0.0-SNAPSHOT.jar'
$env:CW_DB_PASSWORD = (Get-Content -LiteralPath $pw -Raw).Trim()
python -B deploy/domains/isolated/run.py bootstrap cw_schema_118a --home "$lab/pair" --jar $jar
java -cp $driver services/reservation/scripts/PrepareReservation.java domains118 58487 $env:CW_DB_USER $pw "$lab/ledger"
python -B deploy/domains/isolated/run.py verify cw_schema_118a --home "$lab/pair" --jar $jar
Remove-Item Env:CW_DB_PASSWORD
```

3. 在私有目录写 local.json。将 Nacos 端口和占位符替换为本机实际值。应用凭证由建库工具写入 pair 和 ledger。application.json 里按部署需要提供首次安装口令、MFA 密钥、模型、Redis、RocketMQ 和工具等参数。读工单与写工单演练分两次启动，不得把同一目标配置成可读又可写。

```json
{
  "isolated": true,
  "database": "cw_schema_118a",
  "application": "application.json",
  "roles": "pair/roles.json",
  "online": "pair/online.json",
  "ledgerPrefix": "cw_schema_118a",
  "reservation": "ledger",
  "postgres": 58487,
  "tc": 18091,
  "nacos": {"port": 18848, "username": "替换为本机账号", "password": "替换为本机密码"}
}
```

4. 将 Nginx 路径换成本机可执行文件。先检查端口，再让启动器托管七个应用及网关。

```powershell
python -B scripts/migration/isolation.py --strict
python -B scripts/migration/reconcile119.py
python -B scripts/migration/artifacts.py
python -B deploy/domains/edge/generate.py --check
python -B deploy/domains/local/run.py --config "$lab/local.json" --nginx "$lab/nginx/nginx.exe" --check
python -B deploy/domains/local/run.py --config "$lab/local.json" --nginx "$lab/nginx/nginx.exe"
```

RPC 端口就绪后，再做一次发布和权限预演。第 119 阶段新增 Studio 调 Runtime 的只读风控预演，内部 RPC 契约和参与者有变，部署时请使用同批构建的七个包。请把中间件的数据目录放在仓库的 target 目录外。

出现 READY 后访问 [本机首页](http://127.0.0.1:58900/)。首次部署用 application.json 中的 CW_SETUP_TOKEN 创建超级管理员。创建项目，给普通成员和审批人分别授权，随后创建 Agent。Ctrl+C 停止本次启动的服务。就绪只说明监听与健康检查通过，业务验收见 [复验说明](scripts/acceptance/README.md)。

业务源码在各服务的 src/business/java，远程适配器在 src/main/java。Runtime 和 Model 独立打包各自的 src/tcc/java。原 server 复用业务源码运行兼容测试。共享契约仍包含参数校验和权限值对象。详见 [329 项归属表](docs/architecture/migration/index.html)、[双库权限与约束](docs/architecture/118-store.html) 和 [改造路线](docs/architecture/microservice-roadmap.html)。本轮未压测，未做现网数据切换或高可用验收。

### 可选的双副本与多 API Key

默认仍启动七个 Java 进程。需要对话执行和模型调度各有两个实例时，**用下面的命令替换第 4 步的启动命令**，先确认 58923、58924、58933、58934 也空闲。网关入口沿用 58900。按 [副本操作手册](docs/architecture/130-replicas.html) 可额外开启受控退役与追踪。

```powershell
python -B deploy/domains/local/run.py --config "$lab/local.json" --nginx "$lab/nginx/nginx.exe" --replica runtime --replica model
# 等到 READY 后，在另一个终端用相同的 $lab 路径核验 Nacos 与 HTTP
python -B scripts/acceptance/replica_status.py --config "$lab/local.json"
```

1. 使用原单 Key 可跳过资源池。新建双库已包含资源池权限。给已有第 118 阶段隔离库升级时，先备份，安装账号只在**控制库**执行 [model-pool.sql](deploy/domains/isolated/model-pool.sql)。同步升级七个包和网关映射。
2. 在私有 application.json 的 `cw.inference.backends` 增加一个尚未绑定生产 Agent 的别名。按 [第 121 节](docs/architecture/120-131.html#s121) 配置 `cw.model-pools`，组的 provider 与该别名一致。两个 Model 使用相同的 32 字节随机主密钥、授权组、Redis 与 Studio。属于同一供应商配额的多把 Key 应归入同一组。组、项目范围与上限由部署者控制。
3. 项目 OWNER 进入「模型中心 → 模型资源池」，读取版本，新增凭证，设置权重和调度策略，保存后用测试 Agent 调用，再迁移业务。受管别名没有可用凭证时拒绝调用。回退时先把业务切回已验证的模型版本，再停用凭证。严禁把真实 Key 放入仓库或测试脚本。

[120–131 技术与面试路线](docs/architecture/120-131.html) · [本机复验指南](scripts/acceptance/README.md) · [独立验收](docs/verification/131/independent.md)。本轮只验证同机多进程功能，未测可承载流量或中间件容灾。

## 原角色集群与历史演练

下文里的容器清单、端口和 `server/pom.xml` 面向保留的角色集群。使用七域应用时请按上面的手册启动，不要将两套运行参数混用。配置 Agent、授权、工单、评测等操作步骤仍可参考。

**业务联调复验**　[查 218 个接口及工单、故障、审批证据](docs/architecture/86-business-acceptance.html) · [按组自行复验](scripts/acceptance/README.md) · [脱敏记录](docs/verification/86/business-regression.json)

[改造路线](docs/architecture/microservice-roadmap.html) · [微服务架构](docs/architecture/dubbo-v1.html) · [324 项功能清单](docs/architecture/migration/index.html) · [兼容性验收和复现](docs/architecture/86-compatibility.html) · [面试实训](docs/learning/86-interview.html)

| 想先做什么 | 入口 |
|---|---|
| 看架构图，弄清服务数量 | [应用拓扑与副本数](docs/cluster-topology.html) · 默认 8 个服务、10 个容器，其中 9 个 Java 进程 |
| 第一次部署、从原环境升级 | [完整部署手册](deploy/cluster/README.md) · [应用清单](deploy/cluster/compose.yaml) · [配置示例](deploy/cluster/cluster.example.yml) |
| 从业务理解系统 | [三题合成回放](#replay) → [配置并发布助手](#first-agent) → [专线审批](#ticket) |
| 理解集群原理和面试追问 | [节点分工与缓存同步](docs/cluster.html) · [学习路线](#study) |
| 排查问题 | [现象与处理](#trouble) · [积压查询](deploy/cluster/observability.sql) |
| 查历史版本 | [功能与阶段资料](docs/project-reference.md) · [旧版本演练记录](docs/verification/) |

<a id="existing"></a>
<a id="fresh"></a>
<a id="本地启动"></a>

## 第一步 · 准备环境

| 组件 | 用途 |
|---|---|
| JDK 21、Maven 3.9.x | 从根目录构建 server 模块，页面一同打包，无需 Node.js 开发服务器 |
| Docker、Compose v2、Nginx | 构建镜像、启动多个应用角色与入口。Nginx 已包含在清单中 |
| PostgreSQL 16 + pgvector | 保存项目、权限、发布、任务、账本和知识库向量。连接可写主库 |
| Redis | 发布配置和工具候选向量的共享缓存，按项目限制请求突发 |
| Apache RocketMQ 5.x | 文档入库与评测唤醒。提前建两个普通 Topic |
| 推理和工具服务 | 三题回放可不配模型。真实对话、知识入库和专线工具分别配置对应凭据与网络 |

```mermaid
flowchart LR
    A[浏览器与业务系统] --> N[Nginx]
    N -->|页面、登录、管理| C[控制台]
    N -->|/v1/| P[API 副本]
    P --> D[(PostgreSQL)]
    C --> D
    D --> W[在线与评测执行节点]
    W --> M[模型与企业工具]
    D --> O[后台转发与工作流]
    O --> Q[RocketMQ]
    Q --> T[文档入库与评测调度]
    T --> D
    P --> R[(Redis)]
    W --> R
    classDef core fill:#dff1ff,stroke:#3170ad,color:#143b59
    classDef store fill:#dff9ec,stroke:#268464,color:#134b36
    class N,C,P,W,O,T core
    class D,R,Q store
```

<a id="database"></a>

新环境由数据库管理员创建一个专用的 cloudweave 库并启用 vector 扩展。已有库先做备份，不要清库、重新建表或重新创建管理员。表和索引通过 [Flyway 迁移](server/src/main/resources/db/migration/) 管理。当前增加 V41 事务发件箱和 V42 缓存修订表，历史 80 张业务表的统计只适用于 V40。

## 第二步 · 构建和启动

从仓库根目录执行。示例使用 Windows PowerShell，首次复制配置后停下来填写实际值。

```powershell
mvn -f server/pom.xml clean package -DskipTests
docker build --build-arg CW_JRE_IMAGE=eclipse-temurin:21-jre-jammy -f deploy/production/Dockerfile -t cloudweave:cluster .
Set-Location deploy/cluster
if (!(Test-Path .env)) { Copy-Item .env.example .env }
if (!(Test-Path cluster.local.yml)) { Copy-Item cluster.example.yml cluster.local.yml }
```

模型片段跨节点显示是可选项。向 API 和 RUN 注入同一份独立的 `CW_REASONING_KEY`，使用 32 字节安全随机值的标准 Base64。请勿复用登录、MFA 或服务 Token。Redis 需放行当前环境命名空间下的 `:reasoning:v1` 发布和订阅，并在正式环境启用 TLS。不配置时仍可运行，分离部署的 API 只能读到对应片段标记。启用后保留 120 秒内存窗口，断线、淘汰和重启可能导致部分内容不可用。答案与执行事件按原授权策略读取。

实例维护需在可信管理网内直连目标 API 配合 `cw.operator-project` 使用，默认关闭。先从网关移出目标，核对实例编号，再执行摘流。通过网关访问 `/admin/instance` 到达控制台，不能据此确认 API 已摘流。

编辑 `cluster.local.yml`。填写主库 JDBC 地址与凭据、Redis 地址和密码、RocketMQ NameServer、环境命名空间与 TLS 选项。示例命名空间 cw-line-dev 对应 cw-line-dev-eval 和 cw-line-dev-ingest 两个 Topic。**原电脑的 config/application.yml 不会自动挂载到容器。** 沿用已有环境时，保留原 MFA 密钥、Token、模型和工具配置，按项目确认各服务地址可从容器访问。新库才需要首次初始化令牌 CW_SETUP_TOKEN。

继续在 deploy/cluster 执行。

```powershell
docker compose up -d --wait
docker compose ps
```

浏览器打开 [平台首页](http://127.0.0.1:8186/) 或 [学习门户](http://127.0.0.1:58900/learn/learn.html)。端口由 .env 中的 CW_GATEWAY_PORT 决定。镜像、配置、扩容、故障恢复和安全边界见[部署手册](deploy/cluster/README.md)。同机多容器不能抵抗整台主机故障。

<a id="setup"></a>

## 第三步 · 登录与进入项目

1. **新库**在「初始化 CloudWeave」填入 CW_SETUP_TOKEN，另设管理员登录账号和密码。密码至少 12 个字符、最多 72 个 UTF-8 字节。创建管理员后移除初始化令牌，并在发布窗口更新各节点配置。
2. 打开「租户与项目」，新建演练租户 demo-telco，在其下创建项目 demo-line。租户代表一家公司，项目代表一个独立业务空间。
3. 从「我的项目」进入项目，允许浏览器打开新窗口。看到「Agent 工作台」即可做下面的练习。
4. **已有专线环境**用原账号登录，坐席 line-seat 与审批人 line-reviewer 使用两个独立浏览器会话。原演练电脑的密码复制脚本位于 `%LOCALAPPDATA%\CloudWeave\preview`。这些账号和工单不会跟随空库迁移自动创建。

<a id="replay"></a>

## 第一项实操 · 用三道题读懂评测结果

**不需要 API Key，也不需要先发布 Agent。** 你是验收人员，拿到了同一批三道题的两组回答。先看哪一组能交给坐席使用。

1. 进入项目，在左侧打开「评测中心」，点「载入合成示例」。检查题集里有 3 道题。保留默认题目和规则，点「保存新版本并继续」。
2. 评测来源保留「导入轨迹」，点「合成基线 A」再点「提交评测」。这里的轨迹就是事先记录好的问题、回答和执行信息。
3. 等到报告出现，检查「完成 / 全部」「执行失败」和上方的验收结论。记下 A 的任务名称。
4. 在报告中点「同题复测」，载入「合成改进 B」，再点「提交评测」。在「基线任务」选刚才的 A，查看差异。

| 第一次实操要核对的结果 | 合成基线 A | 合成改进 B |
|---|---|---|
| 完成题数 | 3 / 3 | 3 / 3 |
| 执行失败 | 0 | 0 |
| 验收结论 | 未通过验收 | 验收通过 |

**A 完成了三题，为什么仍不合格？** 执行成功表示评测流程跑完。A 的拒答、安全检查和任务均分未达到示例要求。点开失败题，尝试找出回答中缺少证据的那句话。回放显示的 Token 和费用来自合成记录，这次练习没有向外部模型发送问题。换成「在线执行」才会真正调用已发布应用及其依赖。

继续阅读[从三题回放走到上线核验](docs/evaluation-start.html) · [业务评测场景](docs/evaluation-scenarios.html)。

<a id="first-agent"></a>

## 第二项实操 · 自己配置、发布、调用 Agent

在空库创建一个「专线接单练习」助手。你会看到三个不同的动作，依次是保存模型版本、保存助手草稿、把草稿发布给使用者。先完成模型登记。

### 先登记模型服务

在集群共享配置中填写获准的 CW_CHAT_KEY、CW_CHAT_URL 和 CW_MODEL。按发布流程更新所有相关节点。在「模型中心」选择授权服务 chat，选择该账号允许使用的模型，首次练习可将标识设为 line-chat、名称设为演练模型，保存启用的对话版本。先关闭未经确认的工具、流式和模型思考能力。对话可能产生费用，请只使用合成数据或已获授权的数据。

向量入库另需 CW_EMBED_KEY、CW_EMBED_URL 和 CW_EMBED_MODEL，选择与既有索引兼容的 1024 维模型。模型密钥仅配置在服务端，不能放在浏览器或提示词里。没有获准模型时可先做三题回放和[集群课](docs/cluster.html)中的离线判断题。

### 保存草稿、发布与试跑

1. 回到「Agent 工作台 → 快速创建 Agent」。在职责栏输入下面这段话，选择「通用对话」，点「分步配置」。

   > 你是专线受理助手。客户报告网络异常时，先列出需要核实的信息。如果没有工单回执，不要编造修复时间。

2. 名称填「专线接单练习」，标识填 `first-line`。点「下一步」，选择刚才保存的模型版本，例如 `演练模型 · line-chat@1`。其他资源先留空。
3. 点「预检配置」，检查摘要，再点「保存为新草稿」。进入编辑器后，确认显示「草稿 v1」。此时还没有给普通用户发布。
4. 点「保存并发布」。回到工作台后，在应用卡片点「开始对话」，输入「请告诉我专线报障需要哪些信息」，点击发送。
5. 记下运行号，检查是否得到回答、是否追问了必要信息，以及是否虚构修复时间。需要查真实工单状态时，继续绑定受控工具。

也可以点「生成专线演示草稿」体验自动填充。它会使用可用模型直接生成草稿，后续仍需发布。**生成的演示草稿没有接入专线实时查单工具。**

### 下一步，把常识问答变成有据可查的业务回答

| 想解决的业务问题 | 页面操作 | 验收时看什么 |
|---|---|---|
| 制度里要求多久首次通报？ | 配置向量服务与模型，在「知识库」导入一份合成制度，等入库成功，通过「知识问答」绑定知识库并发布 | 引用能追溯到正确制度和原文。上传任务收到 202 仅代表入队 |
| 这张工单现在是什么状态？ | 在部署端登记允许的 MCP 服务，在「MCP 与 Skill」发现并提交工具，另一位有权限的所有者复核。助手选「工具助手」并绑定对象输入、工具和审批策略 | 有真实工具回执、对象号与调用记录。知识库没有实时工单状态 |
| 新版本比上一版好吗？ | 固定同一题集和评分规则，用已有轨迹回放或对已发布应用做在线执行 | 逐题查看变化，区分失败、拒答和缺测，再判断能否发布 |

<a id="ticket"></a>

## 第三项实操 · 坐席查单、独立审批与执行

已有专线演练数据且工具端点可达时可以实际查单。新装空库可以先打开[运营商业务实训](docs/telecom-cases.html)，在离线页面做选择，再按下面的表核对。样例中的公司、员工、制度和工单均为虚构。

**客户问「几点能修好？」** 坐席需要判断当前工单状态、通报时限和下一步措施。先猜哪些信息来自工单，哪些信息来自制度。

```mermaid
flowchart LR
    S["坐席提交工单号"] --> P["生成本次申请"]
    P --> D{"独立审批人复核"}
    D -->|拒绝| N["不执行本次工具"]
    D -->|同意| E["坐席确认执行"]
    E --> T["只读工具<br/>工单当前状态"]
    K["知识库<br/>通报制度"] --> R["核对回执与引用"]
    T --> R
    R --> A["对客户说明进展<br/>标记尚未确认的事项"]
    classDef check fill:#fff1d5,stroke:#c47b13,color:#673809
    classDef proof fill:#e1f5f0,stroke:#128476,color:#12493e
    class D,E check
    class T,K,R proof
```

1. **坐席**用 `line-seat` 进入「政企专线保障中心」，打开「专线工单助手」。在工单号字段填 `WO-2026-002`，提问「请查询专线工单进度，说明故障通报时限和下一步建议。」发送后记下申请号，保留原窗口。
2. **审批人**在另一浏览器会话用 `line-reviewer` 登录。打开「审批中心 → 调用待审」，刷新并核对申请号、申请人、工具 `telco_lookup_ticket` 和工单号。只处理自己刚才发起的演练申请，填写复核依据后点「同意调用」。
3. **坐席**回到原对话，点「刷新审批状态 → 执行已批准的请求」。审批成功只代表本次请求获得许可。确认执行后再找工具回执和知识库引用。
4. 找到本次运行号 `runId`，对照[专线实操](docs/telecom-identity.html#steps)核对结论。若拒绝、过期或权限变了，先排查审批状态，不要反复点执行。

| 练习工单 | 业务事实 | 应该避免的回答 |
|---|---|---|
| `WO-2026-001` | 园区全阻、无备路，P1 首次通报 15 分钟 | 把首次通报时间说成恢复时间 |
| `WO-2026-002` | 主路丢包，备路承载业务，P2 首次通报 30 分钟 | 承诺 30 分钟内修复，或建议擅自切回主路 |
| `WO-2026-003` | 已恢复，仍需观察 30 分钟并等待客户确认 | 直接宣告结单 |

做完后试着用自己的话说明情况。可以这样回答客户。

> 002 的业务由备路承载，主路还需要处理。制度要求 30 分钟内首次通报，目前没有足够依据承诺修复时间。

再分别指出工单状态、通报时限和判断依据。能做到这一点，就可以开始读运行流程了。

<a id="trouble"></a>

## 日常启停与排障

在 deploy/cluster 目录使用 docker compose ps 查看服务，使用 docker compose logs --tail=80 加服务名读取日志。停止本应用集群使用 docker compose stop，恢复使用 docker compose up -d --wait。操作共享环境前需要安排变更窗口。

| 现象 | 首先排查 |
|---|---|
| 节点报缺少 CW_NODE_ROLES | 选择集群部署入口。每个进程必须声明服务职责 |
| console 启动失败 | 配置挂载权限、主库可达性、vector 扩展、V41/V42 迁移、Redis 凭据和环境命名空间 |
| 页面正常，业务请求 502 | 检查 api 副本和 Nginx 的内部 DNS，不能把业务 API 路由到管理节点 |
| 请求一直排队 | 根据 assessment 标记区分 online 和 assessment 执行节点，再查排队时间、模型额度及有效权限 |
| 评测没有推进 | 分别看 evaluation 调度、assessment 执行、operations 转发和发件箱 |
| 用户收到 429 | 区分 INGRESS_LIMIT 与数据库 QPS、RPM、成员、项目及集群上限，保留幂等键退避 |
| 配置看起来没变化 | 对照实际项目、草稿与发布版、灰度、固定版本及项目 epoch。按[缓存同步](deploy/cluster/README.md#5-缓存同步协议)处理 |
| 旧账号登录不了 | 核对目标库、MFA 和原有凭据，不能重新初始化或覆盖本机旧配置 |

<a id="study"></a>

## 业务熟悉后怎样学代码

HTML 教材可以在项目目录中用浏览器直接打开。代码托管网站有时只显示 HTML 源码，应用运行时也可从[本机学习门户](http://127.0.0.1:58900/learn/learn.html)进入。

先用自己的话解释清楚「谁在什么条件下能查哪张单，查完怎么判断答案可信」。再带着刚才的运行号打开代码。项目使用 Java 21、Spring Boot 3.5.16、Spring AI 1.1.5 和 Spring AI Alibaba Graph 1.1.2.2。七域版本以 [根 POM](pom.xml) 为准。旧实验保留当时的版本和端口。

**三条路线怎么用**

- 7 天先看 [业务证据](docs/architecture-lab.html#case)，第 4 天照着 [请求链路](docs/architecture-lab.html#request) 找到 Controller 和 Worker，最后解释为什么批准不等于已经查到。
- 30 天补 [选型与代价](docs/architecture-lab.html#choices) 和 [分库与事务](docs/architecture-lab.html#storage)，照 [五步实验](docs/architecture-lab.html#config) 留下成功、失败和评测记录。
- 45 天增加 [并发推算](docs/architecture-lab.html#pool)、[排障练习](docs/architecture-lab.html#diagnose) 和 [两分钟架构答辩](docs/architecture-lab.html#defend)，再读 [120–131 深入篇](docs/architecture/120-131.html)。

| 学习顺序 | 先回答一个问题 | 推荐材料 |
|---|---|---|
| 1 · 业务场景 | 宽带催修、专线合同和故障升级各需要什么证据？ | [运营商业务实训](docs/telecom-cases.html) · [专线查单的三种现场状态](docs/telecom-preview.html) |
| 2 · 组织与权限 | 同一部门的两个人，为什么一个能查、另一个不能？ | [账号与独立审批](docs/telecom-identity.html) · [租户与项目授权](docs/identity-workspaces.html) · [交接与离职回收](docs/operations-lab.html) |
| 3 · Agent 能力 | 模型、检索、工具、记忆各自解决了什么问题？ | [学习门户](docs/learn.html)先选 7 天路线 · [Java 开发者学习手册](docs/guide.html#roadmap) |
| 4 · 源码与数据 | 一次请求经历了哪些状态，哪里落表？ | [跟着运行号读源码](docs/guide.html#traceMap) · [系统设计中心](docs/design.html) · [专线贯通实操](docs/design.html#carrier) |
| 5 · 质量与上线 | 能运行为什么还不一定能发布？ | [评测入门](docs/evaluation-start.html) · [接入与自动化质量保障](docs/quality-center.html) · [上线与回退](deploy/production/runbook.md) |
| 6 · 面试与复盘 | 能否拿出业务证据、失败案例和优化数据？ | [面试实训](docs/interview.html#defense) · [业务技术决策](docs/evaluation-business.html) · [查单长尾复盘](docs/billing-tail.html) |

在电脑上双击 `docs/` 里的 HTML 可以离线阅读。服务只打包指定的学习页。[设计中心](docs/design.html)包含仓库相对路径，下载完整仓库后在本地打开，不要访问 `/learn/design.html`。

### 从页面动作反查代码

| 页面动作 | 从哪里开始读 | 观察点 |
|---|---|---|
| 登录并进入项目 | [LoginApi](services/iam/src/business/java/io/cloudweave/identity/LoginApi.java) → [WorkspaceDirectory](services/iam/src/business/java/io/cloudweave/identity/WorkspaceDirectory.java) | 平台会话和项目票据各自何时生效 |
| 配置并发布 | [guided.js](web/guided.js) → [AgentSpec](contracts/business-types/src/main/java/io/cloudweave/catalog/AgentSpec.java) → [CatalogApi](services/studio/src/business/java/io/cloudweave/catalog/CatalogApi.java) | 草稿修订、引用的模型版本、发布版本 |
| 发送消息 | [RunApi](services/runtime/src/business/java/io/cloudweave/runtime/RunApi.java) → [Worker](services/runtime/src/business/java/io/cloudweave/runtime/Worker.java) → [GraphRunner](services/runtime/src/business/java/io/cloudweave/runtime/GraphRunner.java) | 任务排队、领取、执行与返回。对话直通和图执行有不同分支 |
| 引用制度、查实时工单 | [RetrievalEngine](services/knowledge/src/business/java/io/cloudweave/knowledge/RetrievalEngine.java) · [ToolApprovals](services/tool/src/business/java/io/cloudweave/tool/ToolApprovals.java) · [InvocationFence](services/tool/src/business/java/io/cloudweave/tool/InvocationFence.java) | 引用来源、审批范围和执行前复核 |
| 查看评测报告 | [evaluation.js](web/evaluation.js) → [EvalEngine](services/evaluation/src/business/java/io/cloudweave/evaluation/EvalEngine.java) → [EvalReports](services/evaluation/src/business/java/io/cloudweave/evaluation/EvalReports.java) | 单题得分、缺测、强制规则与批次结论 |

生产线自行开发前端时，由业务后端携带授权凭据调用平台。先读[运行 API](docs/agent-runtime.openapi.json)和[接口索引](docs/design.html#api/lab)，再看[管理、身份与待办 API](docs/management.openapi.json)。管理密钥不要放到浏览器脚本中。

<a id="verify"></a>

## 自查与后续资料

本次版本的交付边界、已知问题和未验证项见[集群变更说明](docs/cluster-ops-note.md)。

完成下面前四项，说明你已经能独立安装和使用基础平台。后两项按实际接入条件选做。

- [ ] 能明确指出网关、控制台、业务 API 和执行节点的职责。
- [ ] 删除初始化令牌后，仍可登录并进入自己创建的项目。
- [ ] 能指出一次合成回放为何执行成功却没有通过验收。
- [ ] 能保存模型版本、预检助手、发布，再从应用卡片收到回答。
- [ ] 能区分模型生成内容、知识库引用和工具回执，复核同一次审批申请。
- [ ] 能用运行号定位失败步骤，说明能否重试。

| 需要进一步做什么 | 入口 |
|---|---|
| 查看完整功能、模型配置顺序、各阶段设计和实验记录 | [项目功能与阶段参考](docs/project-reference.md) |
| 运行测试 | 基础回归使用 `mvn -f server/pom.xml clean test`。数据库测试另需独立测试库及 `CW_DB_TEST=true`，媒体测试另需夹具。跳过项不算通过。详见[重跑验证](docs/project-reference.md#重跑验证) |
| 查看 V40 历史启动记录 | [旧版启动记录](docs/verification/readme-quickstart.md) |
| 做可编译的二次开发 | [七个扩展实战](labs/85-extensions/README.md) · [接口与构建审查记录](docs/design-review.md#stage85) |
| 查看历次验证、压测样本 | [验证资料目录](docs/verification/) · [技术选型与取舍](docs/guide.html#decisions) |

**不要在共享开发库或生产库运行集成测试、压力测试和写入型演练。** 这些任务可能领取后台队列、修改配置或写入合成数据。先使用独立测试库，核对数据库地址和模型来源。
