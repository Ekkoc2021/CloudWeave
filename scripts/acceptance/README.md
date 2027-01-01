# 在独立环境复验 CloudWeave

## 第 131 阶段的本机资源池和双副本

先读下方第 119 阶段的依赖与环境变量。沿用该阶段隔离库和合成账号，额外设置 line-a 普通成员的 `CW_USER_TOKEN`，要求与两个项目所有者的令牌不同。line-a 需为运维项目。只在可丢弃的本机环境运行，会创建模型、策略、Agent、运行和修订历史。不要连接真实厂商或业务库。

启动 `python -B scripts/model_fixture.py` 占用本机 18194，已经启动该夹具时勿重复。合并以下字段到私有 application.json，保留已有的 lab 和 local64 等必要条目，避免重复别名。lab 需允许 ok 并指向相同的本地夹具，使用夹具专用字面量 `fixture-only`。pool-lab 只用池中的合成值。回环明文仅供本次合成服务。替换 vault-key，两个副本需一致，历史池仍使用该值。重复执行请沿用原值。

~~~json
{"cw":{
  "inference":{"allow-loopback":true,"backends":[
    {"project":"line-a","alias":"pool-lab","kind":"CHAT","url":"http://127.0.0.1:18194",
     "allowed-models":["ok","always-down"]}]},
  "model-pools":{"vault-key":"<32 字节随机值的 Base64>",
    "groups":[{"id":"lab131","projects":["line-a"],"provider":"pool-lab","concurrent":3,
    "project-cap":3,"online-reserve":1,"rpm":120,"tpm":200000,"lease-seconds":15}]}
}}
~~~

按 [副本手册](../../docs/architecture/130-replicas.html) 启动，另开终端加载上述令牌、第 119 阶段环境变量和私有目录路径。Node 需可解析 playwright，CW_CHROME 指向本机 Chrome。先手动确认 line-a 资源池为空，整个过程串行，测试期间不要手工编辑。每条都要检查退出码，遇错停止。

~~~powershell
python -B scripts/acceptance/replica_status.py --config "$home119/local.json"
python -B scripts/acceptance/model_capacity.py
node scripts/acceptance/model_capacity_ui.cjs
python -B scripts/acceptance/reservation.py
python -B scripts/acceptance/online.py
python -B scripts/acceptance/drain.py 58903 58923
~~~

资源池脚本预期有一次认证失败和一次模拟上游 503，核对终态、账单和备用模型。结束时活动池应恢复为空，修订号增加。浏览器脚本单独验证发布、重新加载、隐藏密钥与删除。若脚本异常中止，先由项目所有者检查活动池。勿在其他任务运行时重复清空配置。排空脚本先测试第一台并恢复，随后才做可选的第二台退役。

按手册逐个摘除第二台，Runtime 先排空到 activeWorkers 为 0。每次变化后验证注册和旧端口关闭，并各运行一次 `python -B scripts/cluster_check.py`。退役 Runtime 后在 replica_status 命令追加 `--retired runtime`，退役 Model 后追加 `--retired runtime --retired model`。最后重跑资源池脚本，距离上次故障模拟至少 3 秒。详见 [功能证据](../../docs/verification/131/functional.json)。HTTP 路由清单有 220 项。evidence99 和 evidence111 按原 218 项核对历史文件，显式还原 5 条派发路由的历史归属，验证新增两条归 Model。历史回放不会产生新业务请求。使用 `python -B scripts/acceptance/evidence131.py` 离线核对两轮统计、成员变化与接口归属。

## 第 119 阶段的双库和双账本验收

只在本机七服务与合成网关就绪后运行，要求 Java 21、Nginx 58900、PostgreSQL 58487、Seata TC 和两个本地模型夹具。控制库为 `cw_schema_118a`，运行库为 `cw_schema_118a_online`。将两个 line-a、line-b 合成令牌分别注入 `CW_ADMIN_TOKEN` 和 `CW_SECOND_TOKEN`，不要向脚本传真实业务密钥。

先执行 `java -version`，核实 PowerShell 的 PATH 和 JAVA_HOME 都指向 JDK 21。归档与账本观察器会启动 Java 源文件。再将 `$home119` 指向仓库外的私有演练目录。其下 `pair` 存放 isolated/run.py 生成的 roles.json 与 online.json，`ledger` 存放 PrepareReservation.java 使用 domains118 生成的两份口令文件。Runtime 的主连接和热数据连接使用同一受限身份。启动器和审计脚本都检查这个约束。

~~~powershell
$env:CW_SOAK = 'isolated'
$env:CW_FUNCTIONAL_ONLY = '1'
$env:CW_TEST_URL = 'http://127.0.0.1:58900'
$env:CW_REHEARSAL_DB = 'cw_schema_118a'
$env:CW_DB_PORT = '58487'
$env:CW_ROLE_HOME = Join-Path $home119 'pair'
$env:CW_LEDGER_HOME = Join-Path $home119 'ledger'
$env:CW_PG_DRIVER = Join-Path $HOME '.m2/repository/org/postgresql/postgresql/42.7.11/postgresql-42.7.11.jar'
python -B scripts/acceptance/test_paired_observer.py
if ($LASTEXITCODE) { throw 'Observer configuration tests failed' }
python -B scripts/acceptance/online.py
if ($LASTEXITCODE) { throw 'Online acceptance failed' }
python -B scripts/acceptance/reservation.py
if ($LASTEXITCODE) { throw 'Reservation acceptance failed' }
~~~

1. 观察脚本使用临时合成凭据做离线检查，不连接数据库。正式联调时脚本只向各观察进程传入核验所需的凭据，无需设置全局数据库密码。
2. 归档验收需要 local64 的 fixture64。先发布合成助手，核对控制库版本和 Online 快照的内容指纹。归档后的回答增量至少两段，指针和正文序号逐个相同，原用户可回放，其他用户应收到 404。删除后，事件指针、正文和待清理任务均应归零。
3. 额度验收需要 lab 的 ok。请串行执行，期间暂停其他 line-a 演练。先正常调用，再把合成模型账本的项目容量临时设为零，验证请求失败且没有回答。脚本按本次变更编号恢复额度，意外中断时上限覆盖最多持续五分钟。最后再次正常调用。
4. 查看三个运行号，预期两边账本依次为 RELEASED、CANCELLED、RELEASED。每次运行只能对应一个全局事务，两边的分支号必须不同。被拒请求在 Runtime 留下已取消的槽位记录，Model 留下零消耗的取消记录。最终核对 active、pending、缺失、差异和终态残留均为零。仅看到接口返回拒绝，尚不足以证明分布式事务已正确回滚。

## 第 111 阶段的复核顺序

[实操和验收地图](../../docs/architecture/111-verification.html) · [技术边界](../../docs/architecture/100-boundaries.html) · [脱敏证据](../../docs/verification/111/)

在仓库根目录运行以下命令。第一条核对已记录的结果。第二条对比当前代码和授权与已审查清单，第三条需要先完成七服务打包。第四条执行严格隔离检查。第 111 阶段尚有遗留项，第 119 阶段后应通过。

~~~powershell
python -B scripts/acceptance/evidence111.py
python -B scripts/migration/isolation.py
python -B scripts/migration/artifacts.py
python -B scripts/migration/isolation.py --strict
~~~

### 重新联调

1. 按第 99 阶段准备本机夹具、空白管理库与七个业务角色。使用本阶段固定名称 cw_schema_105final 和 58487 端口时，PrepareReservation.java 的模式为 domains111，生成独立的 _r 和 _m 两个账本。若已存在同名库，不得覆盖。启动器默认的 cw_split87 配置保持兼容。
2. 停应用后按 [Online 操作手册](../../docs/architecture/105-online.html) 执行 activate、verify，配置 local.json 的 online 字段。设置 cw.workers 为 4、cw.assessment-workers 为 1。以当前 JDK 21 启动，给启动器传入 --rpc-report 和 --trace-report 两个仓库外、尚不存在的文件路径。应用日志不得收集口令、请求正文、模型推理内容或任意工具参数。
3. 通过 58900 操作独立 line-a。除原有合成令牌、CW_SOAK=isolated、CW_FUNCTIONAL_ONLY=1、CW_TEST_URL=http://127.0.0.1:58900 外，设置 CW_REHEARSAL_DB=cw_schema_105final、CW_DB_PORT=58487、CW_PG_DRIVER、CW_LEDGER_HOME、CW_DB_USER=cw_schema_105final_runtime。CW_DB_PASSWORD 和 CW_ONLINE_PASSWORD 仅从两套独立角色文件的 runtime 项注入。运行 python -B scripts/acceptance/online.py。它先发布合成模型和助手，再断言历史 SSE 回放、跨用户拒绝、删除与副本回收。审计程序仅在这个空白演练库对上运行。再单独执行 python -B scripts/acceptance/reservation.py。该脚本临时改变合成预留额度，运行时不要并发执行其他用例。
4. 平台组的 29 个检查见 checks.json 的 all4。文件按调用顺序记录，冒号分隔参数，未加后缀的名称对应 scripts 下的同名 _check.py 文件。使用只读查证夹具时不配置派单写入。同项目或同主机端口不能既配置 inquiries 又配置 tickets，启动器会拒绝。单独的合成派单场景只连 127.0.0.1:18191/tickets。先执行 python -B scripts/business_check.py tickets 再执行 python -B scripts/acceptance/ticket_history.py。
5. 专线组使用独立 line-c，按工单手册运行 fresh 和 replay。用例初始化超级管理员，绝不能指向已经有用户的实例。向导需要实际发布确认，工单要返回审批号、运行号和回执。评测组单独使用 eval-a，按 evaluation/verify.py 文件头准备夹具并选择不存在的 --out 目录。正式验收要求 23 组通过，浏览器有明确 PASS，39 条路由均有成功响应。
6. 完成后停止演练应用，运行 python -B scripts/observability/report.py 轨迹文件 --require-run。告警评估使用 --alerts deploy/observability/alerts.json，负向测试会触发阈值。检查 111 目录 telemetry.json 各轮汇总。记录中 2 是首轮大套件，3 验证快照，4 包含失败复盘与 29 项功能检查，6 是修复后评测，8 为独立写入、补偿和复验。编号对应各次独立启动。仅保留脱敏聚合，未提交账号、私有配置、逐条轨迹和用户标识。
7. 201 个操作的成功来自上述多轮服务记录，另 17 个单独在合成身份环境直连验证。计数不代表 218 个操作全都在同一次启动或经同一个网关验证过。第 110 阶段 P2 与压测均未执行。

### 模块移动后如何读旧课

旧课的 server/src/main/java/io/cloudweave 路径是历史定位。先按类名搜索 services/域名/src/business/java，再查 contracts/business-types、cloudweave-common/core 和共享模块。保留包名不代表位于同一个 Maven 工程。跨域引用的已知范围见 scripts/migration/isolation.json。

## 第 99 阶段七服务验收

[按步骤启动](../../docs/architecture/98-start.html) · [接口、调用方向与失败明细](../../docs/architecture/99-acceptance.html) · [证据目录](../../docs/verification/99/)

只读核对已记录的结果时执行 `python -B scripts/acceptance/evidence99.py`。从头复验使用新建的本机演练库和两个新预留库。以下步骤会改变合成项目的策略、用户、发布和工单，禁止指向原预览或生产系统。Python 不能加 -O，注意检查每个脚本自身的返回码。

1. 按第 98 阶段构建 Maven 工程。通过本机 Nginx 58900 验收，58901–58907 分别属于七个服务。启动器增加 `--rpc-report` 指向仓库外不存在的文件。需先启动原测试夹具并在私有 application.json 中填入对应的项目、模型与工具地址。最小启动配置只能验证登录和连通性，无法代替合成业务配置。
2. 沿用下方工单与评测组的独立用户、模型及环境变量。工单组使用 line-c 和 58981/58982 的合成服务，先 fresh，已有受控测试凭据时用 replay。评测组单独使用 eval-a 和 eval-b，等待报告生成。不要共用模型计数器。
3. 平台组使用 line-a、line-b，设 `CW_TEST_URL=http://127.0.0.1:58900`、`CW_FUNCTIONAL_ONLY=1`，从私有配置注入测试 Token。按 [22 项清单](../../docs/verification/99/platform.json) 逐个执行。无扩展名的名称加 `_check.py`，冒号后的每段是单独的命令行参数。所有文件在 scripts 下，Python 用 python -B，cjs 用 node。保持合成模型、MCP 与 HTTP 夹具启用。
4. 顺序执行下面的补充场景。guard.py 使用 58984 上的本地 HTTP 替身验证边界与输出过期，要求 CW_BOX_TOKEN 与隔离箱配置一致。admission_check.py 会短暂将本机 Runtime 摘流再恢复，请勿并发其他场景。个别并发断言用于验证权限、幂等和限额，不运行压力测试。

```powershell
$env:CW_FUNCTIONAL_ONLY = '1'
$env:CW_TEST_URL = 'http://127.0.0.1:58900'
python -B scripts/capability_check.py
python -B scripts/tool_approval_check.py
python -B scripts/acceptance/guard.py
python -B scripts/admission_check.py
python -B scripts/acceptance/domain_reads.py
```

5. 只读工单使用 18211 的测试夹具和 `python -B scripts/inquiry_check.py --ui`，CW14_TOKEN 与只读目的地凭据必须一致，不能覆盖为写入夹具的令牌。另一次本机演练启用 18191 合成工单，依次执行 `python -B scripts/business_check.py tickets`、`python -B scripts/acceptance/ticket_history.py`。不要把真实企业系统配置给写入用例。通知重投前先配置两个合成值班人和 line-a 值班策略，见下文通知组。
6. 等其他运行完成，按 [第 97 阶段](../../docs/architecture/97-reservation.html) 显式设置 CW_REHEARSAL_DB、CW_LEDGER_HOME、CW_PG_DRIVER、CW_DB_USER、CW_DB_PASSWORD、CW_SOAK 和两组项目令牌，再执行 `python -B scripts/acceptance/reservation.py`。按运行号核对两库 XID 和分支，观察正常、额度拒绝、恢复。脚本会短暂降低合成项目容量，使用 finally 和数据库限时双重恢复。
7. 验收时使用 [路由审计格式](../../deploy/domains/edge/audit.py)，仅在隔离环境记录 URI，不记录查询字符串、请求头和正文。执行 `python -B deploy/domains/edge/audit.py <log> --start-line <N> --output <summary.json>`，任何 5xx 或错误路由均返回非零。必须核查失败行及对应的断言和复测。身份源另用隔离 IAM、LDAPS 与 OIDC 测试证书。结束后先停止新流量、对账，再停止进程，检查 RPC 计数与端口释放。

## 第 86 阶段原角色集群复验

[历史报告和界面截图](../../docs/architecture/86-business-acceptance.html) · [脱敏路由、SQL 和测试明细](../../docs/verification/86/business-regression.json)

这些场景会发布 Agent、创建用户、审批、停用演练账号、修改入口状态和重投通知。只用本机回环、独立空库与合成用户，禁止指向业务环境。所有脚本启用断言运行。不要使用 Python 的 `-O`。执行前从仓库根目录开始。

## 1. 启动和分组

1. 按[应用集群说明](../../README.md)构建 `server/pom.xml`，使用 JDK 21。准备独立 PostgreSQL 16 + pgvector，Redis 和 RocketMQ。不同环境使用独立库、集群前缀、两条独立 Topic 和密钥。首次安装时仅控制台启用 Flyway。用 Python 3.11+、Node、Playwright 和本机 Chrome 运行脚本。
2. 本轮将 Nginx、控制台、两个 API 分别映射到回环 58900、58901、58902、58903。58904–58905 为在线 RUN，58906 为评测 RUN，58907–58909 分别负责 EVAL、INGEST、OPERATIONS 与 WORKFLOW。网关关闭 SSE 缓冲，隐藏 actuator，按 `deploy/cluster/nginx.conf` 分流。Windows 实验移除容器 DNS，替换成固定回环上游，并改为本地日志、PID。对照测试将 8186 固定到第一个 API，8187 指向双 API。旧的 API 交付脚本固定使用 18164，这个端口也要指向实验网关。
3. 仅在测试终端设置 `CW_SOAK=isolated`、`CW_TEST_URL=http://127.0.0.1:58900`、`CW_CHROME`。确认 `node -e "require('playwright')"` 成功。各组使用不同的调用者令牌，令牌不得复用、打印或提交。配置临时项目时注意 Spring 绑定的 `cw.clients` 列表是整体替换，完整定义所有临时用户。
4. 先检查每个进程的 `/actuator/health/readiness`，再从网关读 `/identity/status`。网关直接访问 actuator 应返回 404。下列是分组复验，名称固定或需要全新部署的脚本各用独立库。当前目录里的脚本不负责自动创建中间件。

## 2. 工单组

配置独立项目 `line-c`，另保留 `line-b` 用于验证跨项目拒绝。`CW_ADMIN_TOKEN` 对应 console/maintainer OWNER。设置 `CW_LINE_LAB=synthetic`、随机生成的 `CW_LAB_MCP` 和 `CW_SETUP_TOKEN`。首次验收用无超级管理员的新库，不向该项目配置外发通知。单独终端先启动 `python -B scripts/acceptance/ticket/fixture.py`。这些条目合并到测试配置，测试端密钥仅能用于此回环模型。

```yaml
cw:
  inference:
    allow-loopback: true
    backends:
      - {project: line-c, alias: telchat, kind: CHAT, url: "http://127.0.0.1:58981", key: synthetic-ticket, allowedModels: [ticket-lab]}
      - {project: line-c, alias: telvec, kind: EMBEDDING, url: "http://127.0.0.1:58981", key: synthetic-ticket, allowedModels: [ticket-vector]}
  mcp:
    servers:
      - {project: line-c, alias: telco, endpoint: "http://127.0.0.1:58982/mcp", bearer: "${CW_LAB_MCP}", allowedTools: [lookup_ticket]}
```

- `python -B scripts/acceptance/ticket/verify.py fresh` 从初始化跑到双签、催办、超时、交接和回收。内存中生成演练密码，运行结束不保留。首次运行要等待真实过期时间。
- `python -B scripts/acceptance/ticket/verify.py replay` 用于已有相同合成配置且持有独立坐席和复核口令的演练库。注入 `CW_SEAT_PASSWORD` 和 `CW_APPROVER_PASSWORD`。只复跑三单。可把 `CW_UI_SHOTS` 指向独立的临时截图目录，分享前复查敏感信息。

## 3. 评测组

- 使用独立的 eval-a 与 eval-b。在 eval-a 下配置 `CW_ADMIN_TOKEN` console/maintainer、`CW_REVIEW_TOKEN` audit/inspector、`CW_RATER_TOKEN` qa/tester、`CW_ARBITER_TOKEN` panel/arbiter 为四个独立 OWNER，`CW_USER_TOKEN` 为 portal/staff VIEWER，`CW_SECOND_TOKEN` 对应 eval-b 的 console/maintainer OWNER。
- 先运行 `python -B scripts/model_fixture.py`。将 `deploy/test-resilience.json` 中 inference 的两个实验后端复制到 eval-a，保留 lab 与 lab-vector 和允许模型清单。打开 `cw.evaluation` 下的 enabled、live-enabled、probes-enabled 和 plans-enabled。实验用 plans-min-seconds=1、plans-tick-ms=1000、alerts-tick-ms=1000，保持归档关闭。勿将实验时间阈值带入生产。
- `python -B scripts/acceptance/evaluation/verify.py --out ../isolated-results` 要求新目录。打开 summary.json 逐项核对。HTTP 数量包括详情轮询，不包括浏览器与派生 CLI 请求。
- `node scripts/acceptance/evaluation/quality_stream.cjs` 单独验证联调台的缺片、截断和清理。这个场景在浏览器内模拟网络，单独计数。

## 4. 双节点与通知组

使用 line-a 与 line-b，按 `application.yml` 给临时 OWNER、VIEWER、第二项目 OWNER 分别注入 `CW_ADMIN_TOKEN`、`CW_USER_TOKEN`、`CW_SECOND_TOKEN`，另设 line-a 的独立 audit/inspector OWNER 令牌 `CW_REVIEW_TOKEN`。合并 `deploy/test-resilience.json`，启动 `scripts/model_fixture.py` 和 `scripts/mcp_fixture.py`。仅本机打开 rerank 的 test-port=18194，key=fixture-only，projects=line-a。只有实验集群配置 `cw.operator-project=line-a`，授权本组操作摘流。

- 设置独立随机 `CW_DELIVERY_FIXTURE_KEY` 并运行 `python -B scripts/api_delivery_fixture.py`。为 line-a 新增 `local64` 类型 CHAT、地址 `http://127.0.0.1:18754`，密钥与该环境变量相同，允许模型 fixture64。API 和 RUN 注入同一专用 `CW_REASONING_KEY`，值为 32 个随机字节的标准 Base64。先执行 `python -B scripts/api_delivery_check.py`，再运行 `node scripts/api_delivery_ui.cjs` 和 `node scripts/quality_api_ui.cjs`。
- `python -B scripts/acceptance/replicas.py ../case.json --warm 58902 58903`。首次用新文件，复用文件会重放相同请求。只重启第一个 API，120 秒内用 `--cold 58902 --warm 58903` 核对冷启动。过期后用 `--cold 58902 58903`。
- `python -B scripts/acceptance/drain.py 58902 58903`。两个参数必须为不同的实际 API 实例，脚本在 finally 中恢复首台。中断时确认实例 readiness 恢复 200。
- `python -B scripts/acceptance/retrieval_cluster.py 58902 58903`。分别预热，撤销文档，逐节点读取。旧版 `scripts/retrieval_check.py` 要固定单一 API 验证第三次本地命中。
- 通知需预先启用 line-a 的值班策略，配两位可接收任务的合成值班人员。使用 `CW_LINE_LAB=synthetic`，设置独立 `CW_LOCAL_WEBHOOK`。仅 line-a 绑定 `http://127.0.0.1:58985/notify`，secret 同该变量，`cw.notifications` 下 enabled 和 allowLoopback 为 true，maxAttempts=1。运行 `python -B scripts/acceptance/notification.py`。只在专用环境运行，接收端模拟首轮 503。完成后在控制台核对其他收件人是否仍有待处理投递。
- 停止本机专用 Broker 后执行 `python -B scripts/cluster_check.py`，记录 job ID，恢复 Broker 后通过报告中的 SELECT 查询该 ID 的任务与 outbox 时间。此操作只能用于可中断的独立 Broker。

## 5. 身份源和证据

[LDAPS 本地目录](directory/README.md)与 [OIDC 授权码验证](oidc/verify.py)分别用单独空库和临时证书。OIDC 脚本开头列出命令行参数。使用 Python cryptography 45+ 与 JDK 21。不要把测试 CA 导入全局信任库。

本机网关临时日志采用 `$request_id $request_method $uri $status upstream=$upstream_addr`，不记录参数、请求体和头。原始路径可能包含资源标识，仅限隔离环境。执行 `python -B scripts/acceptance/route_coverage.py <日志文件>` 输出模板级统计。`python -B scripts/acceptance/test_coverage.py` 检查固定路由优先、敏感字段剔除和页面排除。直连与独立环境需另外核查。测试失败要保留首次错误，区分启动次序、测试前置与代码缺陷。
