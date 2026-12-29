# 第 14 阶段上线与恢复手册

适用范围为 CloudWeave 服务、项目专用文本工具箱、PostgreSQL 与应用版本。先在独立环境演练。本文的 Deployment 和 Compose 是模板，实验用两份本机 JVM 和受限的 Docker 容器。没有对任何生产集群执行变更。

## 1. 版本放行

| 门槛 | 核对方法 | 失败处置 |
|---|---|---|
| 代码与依赖 | 固定 Git 提交、Java 21、JRE 和 Python 基础镜像摘要，保存 Maven 依赖树、镜像物料清单、漏洞扫描和签名结果 | 未验证的镜像不放行 |
| 身份与网络 | 每项目独立身份、令牌、工具端点，网关只向业务前端提供获准的运行接口。管理、健康、数据库、工具箱分区，内网 TLS，按目的放行出站 | 关闭工具开关，拒绝匿名、越权和跨项目访问 |
| 数据库 | 在恢复库演练 V13，记录迁移耗时和锁等待。核对可恢复备份、扩展、空间、时钟、密钥及专用迁移身份 | 旧消费者未停或无可用恢复点时暂停升级 |
| 业务验收 | 验证权限矩阵、应用主路径、审批值班人、成本和错误告警、慢请求和容量余量 | 先停灰度或摘流。外部服务异常时禁用对应工具，禁止宿主机代跑 |

### 版本切换次序

1. 在仓库根目录用 `mvn -f server/pom.xml clean package` 生成唯一可执行 JAR。以已批准的 JRE 21 镜像运行 `docker build -f deploy/production/Dockerfile --build-arg CW_JRE_IMAGE="$JRE_DIGEST" -t "$BUILD_TAG" .`。随附 Dockerfile.dockerignore 限制构建上下文。使用支持专用忽略文件的构建器，确认只发送目标 JAR，或用独立构建目录。发布后以镜像摘要替换模板占位符。
2. 冻结发布和新写入，排空旧消费者及定时触发，等待在途任务结束，备份数据库。迁移作业使用相同版本的 Flyway 与 server/src/main/resources/db/migration，检查校验和与最高成功版本 13。应用模板关闭启动迁移。运行帐号仅授予必要表、序列和函数权限。含新审批动作的流程不可交给旧代码。
3. 在目标命名空间创建 cloudweave-runtime Secret，按 Spring 配置树属性名提供 spring.datasource.url、spring.datasource.username、spring.datasource.password、cw.clients、cw.model 等对应的**叶子属性**。列表可用独立受控 YAML 通过 Spring 配置导入。替换示例身份，核对所有副本配置一致。日志禁止打印令牌、原始输入、结果正文和模型请求头。数据库与备份均须加密、限权并按保留期清理。
4. 补齐 Service、网络策略、网关限流、请求大小和 SSE 超时、跨故障域调度以及监控规则。先单副本完成探针和业务巡检，再开第二份。模板采用双副本、最多增一份、不可用数零、终止宽限 90 秒。每副本数据库池上限 14，扩容要计入额外副本和迁移预留。服务镜像滚动只适用于兼容版本。
5. 观察就绪副本、数据库连接和锁等待、队列最老年龄、运行失败率与 P95、重试和限流、预算拒绝、待审超时、过期正文积压。观测系统由部署环境接入。日志含标识符时按业务数据分级处理。仅有探针通过不能证明工具可达或回答正确。

## 2. 工具箱按项目开通

1. 从 deploy/box 启动，每个项目使用不同的 Compose 项目名和专用内部网络。设置 CW_BOX_IMAGE 为批准的 Python 3.13 slim 摘要，CW_BOX_PROJECT 为项目标识，CW_BOX_TOKEN_FILE 为该项目独立密钥文件路径。令牌为 32–192 个英数字或 . _ ~ -，随机生成。验证容器 UID 65532 可只读访问密钥及 worker.py。禁止挂载 Docker 套接字、主机目录、模型或数据库凭据。
2. 先执行 `docker compose -p cw-line-a config --quiet` 再执行 `docker compose -p cw-line-a up -d`。默认 0.5 CPU、96 MiB、24 PID，通过 CW_BOX_CPUS、CW_BOX_MEMORY、CW_BOX_PIDS 调整。验证只读、非 root、丢弃全部 capabilities、禁止提权，网络 internal 且不映射主机端口。仅将本项目受控 TLS 网关接到该网段，转发固定 POST /execute 至 toolbox:8080。保留 Content-Length，限制请求大小及并发，禁止重定向。
3. 在每个服务副本的受控配置中登记下列映射。BOX_LINE_A_TOKEN 来自密钥系统，端点由部署者设定。只允许 HTTPS，实验允许 IPv4 回环 HTTP。部署变更需滚动重启。

```yaml
cw:
  isolation:
    boxes:
      - project: line-a
        url: https://box-a.internal.example/execute
        token: ${BOX_LINE_A_TOKEN}
```

4. 在「生产治理」确认端点已登记。先验证错误项目和错误令牌被拒，再由 OWNER 启用隔离工具。成员按应用授予如 `isolate_unique/line-check`，Agent 工具、必选项和 Skill 的限制仍然生效。只处理当轮文本，去空行并去首尾空白，按行保序去重或统计。远程 MCP 需供应方另做隔离。容器共享宿主机内核，不能承载用户上传的任意脚本。
5. 连接超时 2 秒，读取超时 4 秒，响应上限 65536 字节和 16000 个 Java 字符。故障应收到 BOX_UNAVAILABLE，检查网关证书、密钥版本、容量、端点和存活状态。轮换时先封禁，再换箱与同步应用，重新验收后解禁。禁用工具不撤回已发往上游的请求。

## 3. 配置、审批和灰度

- OWNER 通过 GET /admin/guard 取 revision，PUT 使用 expectedRevision、enabled=true、完整 config。注入信号默认 AUDIT，先观察误报再切 BLOCK。敏感词始终拒绝。上线前核对外置阈值、摘要、TTL 和审批窗口。过期按数据库时间拒读，清理为分批异步，备份中的副本由备份制度处理。
- 报告导出要校验 `export_report/流程标识`、发起人与审批人分离、材料与意见。停调度需管理者发起、另一位 OWNER 审批并核对项目、任务标识和版本。审批通过会清空该调度输入，已经开始的运行继续。恢复调度须重新核实输入和当前版本并走变更流程。409 先刷新并重新核对，禁止自动批准新版本。
- 保存新草稿，保留稳定版本。GET /admin/rollouts/{key} 后 PUT 提交 action、expectedVersion、draftRevision、percent、minimum、maxError。初次版本为 0。建议从 5% 开始，观察成功样本、业务质量、调用成本与错误，按 WEIGHT 逐步放大。每次确认返回版本。按用户分桶，同一身份可能承载大量请求，须以真实样本复核。
- 候选失败占比达到阈值且已达最少完结样本时，下一次新直调转回稳定版。取消不入分母。手动 STOP 可提前止损。没有候选在途且样本达标、错误率低于阈值后才能 PROMOTE。全量发布会结束活动灰度。提升以后需要走既有版本回滚，检查锁定旧发布的流程并按需要发布新流程。

## 4. 实例故障与数据库恢复

1. 实例操作默认关闭。仅在可信运维项目设置 cw.operator-project，授权其 OWNER。直连目标副本 GET /admin/instance 后 PUT 同路径，提交返回的 instance 与 draining=true。确认 readiness 为 503，liveness 为 200，对端仍能接单。实例不匹配返回 409。新运行和检索收到 503 时按 Retry-After 转其他副本，重用原幂等键。
2. 等待 activeWorkers 归零，另查导入、流程、SSE、调度和数据库活动。摘流标记仅对当前进程生效，重启前先从上游撤流。保留至少一个可用副本。恢复时直连核对 UUID，置 draining=false，验证 /actuator/health/readiness 和业务请求后再挂流。数据库故障优先排查依赖，避免依赖故障导致全体进程重启。
3. **以下演练仅限一次性测试库**。按仓库测试说明启动模拟模型与双副本，运行 `python scripts/production_restore.py prepare drill14.json`，保存原运行标识、幂等键、代次和第一个子任务，禁止提交此文件。暂停变更。在有相同扩展的独立测试 PostgreSQL 容器内放置 restore-drill.sh 并执行下例。脚本输出迁移、流程和子任务数，新库必须为空名额且名称以 cw14_restore_ 开头。失败时保留新库待查，不覆盖原库。

```sh
PGUSER=cloudweave SOURCE_DB=cloudweave RESTORE_DB=cw14_restore_a sh /tmp/restore-drill.sh
```

4. 隔离恢复环境的真实外联、通知和调度目标。以原测试配置、独立端口、恢复库启动新 JVM。执行 `CW_TEST_URL=http://127.0.0.1:8188 python scripts/production_restore.py verify drill14.json`。原幂等键命中同一运行，第一笔消费不变，恢复后仅新增第二笔，旧决定返回 409。核对成功后停止测试进程，销毁一次性测试环境。
5. 真实事故需隔离旧写端、冻结业务、确认目标时间点和可容忍损失，在独立主机恢复经验证的备份与日志，重建角色权限和外部密钥，核对外部已发生的扣费和动作、审批状态、幂等记录及迁移版本。先只读核验，再切单一写端并观察。失败时保持写入冻结并由值班负责人选择新的可信恢复点。逻辑快照演练不能证明跨机切换、连续归档或 RPO/RTO，正式上线前记录实测数据和责任人。

参考 [Docker 运行参数](https://docs.docker.com/engine/containers/run/)、[PostgreSQL 16 逻辑备份](https://www.postgresql.org/docs/16/app-pgdump.html) 与 [Spring Boot 健康端点](https://docs.spring.io/spring-boot/3.5/reference/actuator/endpoints.html)。

## 5. 试点升级与限额核对

先在独立环境验证备份恢复。V17 改动本人记忆及依赖可见性，V18 锁定准入和计量表并回填最近十分钟，再在同一事务启用增量计数。先排空在途业务与长事务，安排维护窗口并设置合适的数据库锁等待上限。升级全体读取端后再启用复核。旧版本可能不理解暂停状态，不可带着新模板和未处理的暂停记录直接降级。

1. 首次运行保留 `CW_QUOTA_WINDOW=DIRECT`，对照明细，触发器仍维护派生数据。持续观察数据库写入、表膨胀、锁等待、连接超时、429、P95 与成功请求 CPU。清理器每实例每分钟尝试删除最多 5000 行超过 10 分钟的聚合数据，关注新增速度长期高于清理速度的情况。
2. 在测试副本设置 `CW_QUOTA_WINDOW=VERIFY`，检查正常、扣减、删除和延迟结算。差异返回 503 WINDOW_MISMATCH。以下只读 SQL 可在同一快照复核一个项目，先用 psql 变量 project 指定获准项目。结果应全部相等。
3. 确认冷启动与稳态都能获益后，小范围切换 `CW_QUOTA_WINDOW=SECOND`。仍使用准入锁、计费锁、原预算与每秒查询。不能给任意请求自行切换。发生差异或回退时将全部实例改回 DIRECT 并复核明细，保留现场，不可将汇总清零或删除原账。如果故障来自写触发器，切换读模式无法修复写入，应暂停接单并检修数据库。
4. 禁止用复制、批量导入等方式绕过触发器。恢复前核对明细与汇总是否来自同一快照。迁移、修复或发生数据库时钟跳变后，先回到明细模式，确认窗口稳定和双算一致后再考虑试点。工单读取单独按 [只读配置](tickets.md) 启用。

```sql
with params as (
  select :'project'::varchar as p, statement_timestamp()-interval '60 seconds' as cutoff
)
select cw_quota_window(p,'requests',cutoff) as rpm_aggregate,
       (select count(*) from cw_admission where project=p and decision='ALLOW'
          and created_at>cutoff) as rpm_detail,
       cw_quota_window(p,'tokens',cutoff) as tpm_aggregate,
       (select coalesce(sum(input_tokens::bigint+output_tokens),0)
          from cw_usage where project=p and created_at>cutoff) as tpm_detail
from params;
```

## 第 19 阶段　事件订阅与证据策略的灰度

先固定镜像摘要和配置快照。所有应用开关随副本启动读取，检索证据按策略版本发布。第 19 阶段不改变表结构。

| 配置 | 取值与默认值 | 试点与回退 |
|---|---|---|
| cw.runtime.linear-chat | true | 仅 CHAT 顺序执行原有三个节点。设 false 可对比完整 Graph。涉及工具、RAG 或多节点工作流的执行路径保留图 |
| cw.worker-wake | true | 每次唤醒最多预留一个空位。关闭后只靠定时领取。先查队列等待和排空，再调整 workers 与 queue-poll-ms |
| cw.events.notify-enabled | false | 双副本演练开启。通知用来唤醒订阅者，断连仍按游标读库。启用前预留连接，查丢弃、重连、积压与连接池等待 |
| cw.events.relay-ms | 5–50，默认 8 毫秒 | 通知开启时影响等待时间。按空闲 CPU 和跨副本 P95 调整。旧值 25 |
| cw.events.inline-limit | 0–32，默认 16 条 | 终态小流另限 16 KiB。设 0 禁用同步直返。核对断点续读、重复终态和撤权 |
| 检索策略 evidence | 缺省不启用 | 试点创建新策略版本，先核对召回和误取。撤回时恢复原助手发布版本或绑定原检索版本。不要直接改库 |

示例配置用于演练，门店范围应在身份和可读资料范围内限定。只用正文核对条件。exactIdentifiers 检查含数字的混合编号和三位起纯数字，日期、数量也可能触发。topics 最多 32 组，每组 1–8 个不同词，每词 2–48 位。组内任一命中，问题触发的各组都要在单段中出现。minCoverage 为 0–1，比较去重查询词的覆盖比例。requireTopic 开启时问题必须命中至少一组。

```json
{
  "evidence": {
    "exactIdentifiers": true,
    "minCoverage": 0,
    "requireTopic": false,
    "topics": [["语音", "通话"], ["收费", "资费"], ["退款", "退费"], ["到账", "入账"]]
  }
}
```

先发布到单个试点助手，验证授权、降级、热缓存和压缩后二次校验。旧进程不具备该语义，禁止在还有旧执行副本时发布带此字段的策略。回滚二进制前应先恢复兼容版本并排空使用新策略的任务。被撤销的文档不得通过放宽策略重新引入。重排与嵌入费用单独统计，零聊天调用不代表零模型成本。

### 饱和负载与连接预算

1. 压测只使用隔离项目、固定响应替身、独立 PostgreSQL 和两台同配置副本。不允许把本项目的压测配额应用到业务项目。用真实场景回归前先确认数据范围和允许的模型服务。
2. 单客户端先用 `min(QPS, RPM / 60) × 0.9` 估计发送间隔，其他调用方共享额度时按份额再分配。限制同时在途数量，排队计入调用超时，超时放弃新提交。按幂等键查证已受理任务。禁止在多个副本上分别独占整个项目预算，也不要用无上限重试追赶丢失吞吐。
3. 保持 Java 21 默认编译参数作为对照。持续负载的单副本灰度可单独加入 `JAVA_TOOL_OPTIONS=-XX:CompileThresholdScaling=0.25`。有既有选项时合并保留，不覆盖。先预热再承接完整流量。短任务、频繁扩缩容、不同 CPU 限额需要重测。该参数未写入通用镜像或默认部署。移除额外选项并重启即可撤回。
4. 按相同窗口同时观察应用和数据库 CPU 毫秒/完成、429 原因、每分钟完成量、P95/P99、库增长、匿名内存和 OOM。服务端 202 仅计受理。验收对照见 [原始测量](../../docs/verification/19-performance.json) 与 [持续压测](../../docs/verification/19-saturation.json)。错误终态、权限越界、错答案、事件缺口、不可解释的配额差异一律停灰度，保留现场并恢复旧发布版本。

## 第 20 阶段　准入与滚动配额

该版本继续使用 V18 的明细与秒汇总触发器，无新增迁移。所有副本必须使用同一数据库、读已提交隔离和一致的部署默认值。旧执行器无法使用新规则。先部署支持新字段的读写副本，核对所有网关和 Worker 的版本后，才允许发布新策略。

| 位置 | 可选值 | 作用范围与建议 |
|---|---|---|
| cw.admission.compact | true（默认）、false | 启动时生效。合并项目流量与在途统计、合并集群条件写入、合并计费时钟与一分钟用量。设 false 可拆开对照 |
| cw.quota-window | DIRECT（默认）、VERIFY、SECOND | 部署级默认读法。只影响尚未选择独立读法的项目 |
| 资源治理 → 滚动配额读法 | 继承、DIRECT、VERIFY、SECOND | 项目规则 config.windowMode。省略或 null 即继承。项目所有者提交完整配置，携带 expectedRevision。影响入口 RPM 和模型 TPM，QPS 始终查明细 |
| 资源治理 → 核对最近一分钟分桶 | 管理角色只读 | GET /admin/governance/windows。显示生效策略、修订号、数据库时间、请求差异桶和 Token 差异桶的个数。用于诊断，不反复轮询 |

### 上线和回退

1. 先核实 cw_admission、cw_usage 及 cw_quota_second 属于同一套事务库，V18 触发器可写，应用时钟不参与滚动判断。禁止对在用数据做 TRUNCATE、禁用触发器或单独删除未过期秒桶。秒表按需保留最近 10 分钟以供迟到结算修正，分钟窗口只读当前需要的范围。
2. 在试点项目使用 DIRECT 采集入口和记账锁 P95、吞吐、429 原因、连接耗时和数据库 CPU。开关 compact 每次只变一个副本，核对幂等、成员和项目在途、跨项目抢最后一席、搜索租约。锁语句必须在读取集群占用的语句之前完成，不把等待和判断放在同一条 SQL。
3. 点击核对按钮，发布 VERIFY。单次窗口同时读取明细和秒汇总，统计差异返回 503 WINDOW_MISMATCH。该路径会增加读成本。查验含高峰、分钟接缝、重试、取消及预留转结算的窗口。确认两个差异数一直为零，先按业务线切换 SECOND。通过管理接口发布有效读法为 SECOND 时，服务会在准入和计费锁下按秒再次核对，差异时回滚发布。直接修改部署默认值没有这道发布检查。
4. SECOND 每次取不完整秒明细和后续秒汇总，不在所有请求中双读。运行期发生正向漏记时，单次读取可能无法识别。安排受控频率的只读比对，任何非零差异均先停止推广、按当前修订切回 DIRECT，保留现场查触发器、时钟、手工变更和复制路径。不要以 VERIFY 强制顶住故障或忽略 503 重试。同一策略的并发更改应先重新读修订并人工合并，不盲目覆盖。
5. 撤回新二进制前，让含新字段的项目恢复兼容的历史策略，完成排空。回退查询合并可只设置 cw.admission.compact=false 并滚动重启。恢复明细读法不会停止维护秒汇总。

### 实体证据

管理页在检索策略的「要求正文满足业务条件」中添加维度。每行是一个实体，竖线分隔同一实体的名称和别名。示例如下。

```json
{
  "evidence": {
    "exactIdentifiers": false,
    "minCoverage": 0,
    "requireTopic": false,
    "topics": [["营业时间", "受理时段"]],
    "entities": [
      {
        "name": "营业点",
        "required": false,
        "triggers": ["门店", "营业厅"],
        "values": [["北城", "北区店"], ["西城", "西区店"]]
      }
    ]
  }
}
```

- 维度最多 6 个。每维最多 64 个实体，每行最多 8 个名称和别名，所有维度合计最多 256 个。每维触发词最多 8 个，名称与词项为 2 至 48 位。NFKC 规范化及转小写后，同维别名必须互异。触发词可以不填。required 为 true 时不要填写触发词。
- 问题识别出实体即要求候选中的同维实体与其一致。没识别到实体时，若为必填或命中任一触发词则拒绝，否则跳过该维。多维一起触发时每一维都要满足。一个维度识别到两个不同实体则保守拒绝。中文使用字面匹配，避免共享短前缀导致歧义。标识校验与实体校验同时开启时必须同时通过。
- 只看授权正文。检索返回的 rejected 记录候选首次失败原因。UNKNOWN_ENTITY 表示必要实体未识别，AMBIGUOUS_ENTITY 表示问题或片段内存在多实体，ENTITY_MISMATCH 表示正文中实体不同或缺失。重排和回退不改变约束。压缩后还要重新校验，失败时不引用该片段。
- 规则不提供数据隔离，不保证事实成立。仍以租户、资料授权和业务属性限定候选范围。将不同门店尽量分段，避免为减少误拒而开放跨门店引用。选择新检索版本的试点助手先回放正题、负题、未知实体和多实体比较，再决定是否推广。

## 第 21 阶段　工作台和企业工具准入

### 1. 先配置服务信任边界

供应用服务器读取的最小配置示例。以下域名与操作是示意。先由业务方确认查询语义、凭证范围、对象归属和授权字段，使用本项目专用的只读凭证。将该配置合并到现有部署配置，按副本依次摘流、重启和接流。

```yaml
cw:
  enterprise:
    http:
      - project: line-a
        server: care
        remote: ticket
        method: GET
        origin: https://service.example
        path: /tickets/{workOrderId}
        field: workOrderId
        fields: [workOrderId, page]
        readOnly: true
        bearer: ${CW_CARE_READ_TOKEN}
        timeoutMs: 2500
    resources:
      - project: line-a
        server: desk
        remote: lookup_bundle
        field: workOrderId
```

- HTTP 的 origin 只填 HTTPS 源，无末尾斜杠、凭证和查询串。明文 HTTP 限 127.0.0.1 回环实验。路径、方法和顶层参数白名单由部署固定。GET 可在路径中使用授权对象，其他参数编码为标量查询串。POST 只允许预先审核为只读的固定路径 JSON 查询。不要登记有副作用的操作。禁止把凭证填在业务参数、提示词、接口文件或页面内。
- 多参数 MCP 另需将服务和操作加入原有 cw.mcp.servers 的 allowedTools，在 resources 指定同一项目、服务、操作以及唯一业务对象字段。必须是必填字符串。其他字段如地区、分页及嵌套过滤条件应在下游按业务权限继续校验。一个工具涉及多个独立授权对象时，拆分接口或先由业务服务完成联合鉴权。
- 对 HTTP 响应使用 JSON Pointer 限定模型可见内容，例如 /data/status。空路径会选取整个响应。上游原始响应最大 64 KiB，提取后还受工具返回上限和项目结果治理控制。禁止跟随重定向，连接和调用失败计入独立熔断，HTTP 不做应用层重发。内网代理、DNS 和网络出口也要按业务域限定。

### 2. 登记与发布

1. 在「MCP 与 Skill → HTTP 工具中心」选择手动登记或本地导入 JSON / YAML。匹配依据为已授权的方法和路径。只识别 OpenAPI 3.0、3.1 与 Swagger 2.0 中符合上方约束的操作，本地直接引用可展开。没有文档外的解析请求。未授权路径不展示，复杂组合类型和自定义请求头不导入。文件只在预览时解析，审核保存的是最终配置。
2. 填写用途、不适用场景、授权对象样例、输入结构、返回字段和长度。另一位项目所有者核对接口契约、业务字段和实际资源归属后审批。登记别名是 server_remote。撤销是永久封存。服务路径、对象字段或 MCP 契约变化时重新登记新别名，先迁移应用版本再注销旧项。
3. 在「配置与发布」绑定模型、策略、工具、业务参数和技能。模板的 {{message}} 必须恰好一个，{{input.workOrderId}} 等变量取自本轮输入，不解析表达式。空模板沿用原消息。多技能与单技能、内联规范互斥。任何常驻或关键词命中的技能仅能使用应用批准的工具。任一命中项按需加载时合并为一次 load_skill，需要搜索时再消耗一次 search_tools。必调项由常驻技能覆盖。
4. 结构化输入与输出使用封闭对象。每个对象明确声明 additionalProperties 为 false。支持 object、array、string、integer、number、boolean，必填、枚举、数值和长度范围。嵌套深度最多 6，数组最多 64 项。未支持的关键字会被拒绝。每个业务输入在线路上仍是最长 512 字符的字符串。对象与数组传 JSON 文本。通过 GET /v1/agents/{agentKey}/contract 读取线上版本的契约，成功时按输出约定解析 answer。结构化输出会推迟首个回答片段。校验失败或缺少资料时处理终态错误，禁止取未通过检查的文本。
5. 先预检，再发布到隔离项目。预检不创建任务、调用模型或派发工具。实际调试走正常任务、灰度和计费。管理员可按运行编号查看事件、模型尝试和引用，普通成员不接收工作台专属事件。业务系统不要把用户可见的回答作为授权凭据。
6. 上线时所有副本先升级到可识别 studio 的版本，再发布新草稿。不同契约不能直接应用同一轮灰度。故障时先摘流、停灰度、切到上一个兼容版本。降版前排空队列，迁移工作流固定版本、含 studio 的草稿和模板，核对所有登记工具。旧镜像不会处理新工具协议，不要让新旧消费者混跑。

合成测试配置见 [test-studio.json](../test-studio.json)，与 test-resilience.json 合并使用，只用于本机临时实验。

## 第 22 阶段 · 语义策略、异步子任务与联合授权

### 1. 上线顺序与配置归属

1. 先保留原应用版本和工具别名，部署识别新字段的程序。没有新增数据库迁移。逐个核实整个集群均已更新，再放开新的工作台配置。旧版本不填写 `studio.discovery` 或 `studio.delegate` 时保留原行为。
2. 在模型中心登记 EMBEDDING 类型版本，并核对服务地址、输入合规范围和项目费率。现有向量适配器要求 1,024 维。涉及受限数据时使用自有受信服务，不能把仅限本地的题单送往远程模型。路由使用当前问题、候选说明或模型给出的搜索词，搜索词也可能包含业务信息。
3. 「配置与发布 → 语义检索」独立选择技能和工具的匹配策略。两者都使用关键词时，工作台省略 discovery。原有技能的 search 控制关键词搜索。启用语义工具发现后，即使技能未指定搜索也必须先调用 search_tools。
4. 至少为业务工具预留一次工具调用。加载技能和检索工具各再占一次，项目步骤预算还要容纳匹配和生成。单轮工具上限仍为 4。常规工具清单上限 6，开启向量或混合工具发现后最多 32，单次披露最多 6。工具池扩容不会增加执行次数上限。
5. 先用预检核实输入、版本与绑定，再用试点身份调用已发布应用。预检不发模型请求，只展示字面触发结果。管理身份可从 studio.prepare、studio.search、studio.fallback 和 studio.tool 检查实际路径。

以下示例放在应用版本的 `studio` 下。需有条件技能和工具清单，替换其中的示例版本。阈值需按业务验证。

```json
{
  "discovery": {
    "skills": "HYBRID",
    "tools": "VECTOR",
    "embeddingRef": "private-embedding@1",
    "minScore": 0.72,
    "skillTopK": 2,
    "toolTopK": 3,
    "keywordFallback": true
  }
}
```

- KEYWORD 保留字面匹配。VECTOR 按余弦分数排序。HYBRID 让字面命中优先，再补充达到阈值的向量候选。阈值 0.01–1，两个上限均为 1–6。常驻技能独立保留，仍受技能总数与内容预算约束。工具检索上限至少覆盖必调数量，未找到必调工具时拒绝放行回答。
- 仅向量临时失败或熔断冷却按配置退回字面匹配。无权限、无效模型、向量响应异常、价格缺失、Token 和费用限制不会触发此回退。使用项目既有远程工具阈值和冷却时间，熔断键按项目、提供方和模型隔离。查询向量和缺失的候选描述向量分别计量，账本来源为 SKILL_ROUTE 或 TOOL_SEARCH。
- 候选向量缓存在本进程，容量 512 条，包含项目、模型版本、模型配置及描述。更换语义模型权重时发布新版本。不要暗中复用同版本替换权重。首次并发可能重复计算，先灰度预热，检查新增费用与尾延迟。

### 2. 接入多对象只读接口

下例需要事先按第 21 阶段配置 HTTP 操作 biz_joint 和动态 MCP 操作 combo_lookup_bundle。主授权字段仍是 workOrderId。joints 只用于已登记的部署操作，不适用于静态单参工具。

```yaml
cw:
  enterprise:
    joints:
      - project: line-a
        tool: biz_joint
        paths:
          account: /account
          region: /filter/regions/*
      - project: line-a
        tool: combo_lookup_bundle
        paths:
          region: /filter/regions/*
```

1. 约定维度名称、路径和真实业务归属。每个工具最多 8 个附加维度，路径最多 6 段，星号遍历数组。属性沿途必填，叶子为字符串。拒绝缺失、空数组、异常标识及任何一项未授权。
2. 在「权限」为试点成员逐个授予 `biz_joint/WO-21`、`biz_joint/account:C-9`、`biz_joint/region:west` 和 `biz_joint/region:east`。委托权限必须是原权限的子集。用普通成员验收，项目所有者沿用现有全权限语义。独立授权不等于证明各对象属于同一业务关系，下游必须继续核对。
3. 只读导入支持本地引用链，每条最多 12 层，兼容的对象 allOf 可合并。禁止冲突约束、封闭分支扩展、外部引用、递归引用和不受控目标。GET 标量数组需声明 minItems 至少 1，OpenAPI 使用 form 与 explode，Swagger 2.0 使用 multi。查询串编码后最大 8,192 字符。POST 沿用固定路径和只读 JSON 对象。oneOf、anyOf、多态、multipart 及自动生成认证流程未开放。
4. 另一位项目所有者必须同时核对用途、参数、投影和联合授权。变更路径或增删授权维度后原审批不再有效。先用新别名登记与联调，迁移应用，再撤销旧项。不得仅在部分副本更换授权策略。
5. 试点时检查一个正例和至少三个反例，包括少一项地区授权、数组中混入额外地区、模型改写客户号。核对下游业务审计，所有反例都应零调用。

### 3. 子 Agent 派发

在「配置与发布」勾选 `delegate_agent`，选择目标并锁定当前发布版本，填写用途和允许传递的字段。可按需要设为必调。API 配置示例如下。

```json
{
  "tools": ["delegate_agent"],
  "requiredTools": ["delegate_agent"],
  "inputNames": ["workOrderId", "account", "filter"],
  "studio": {
    "delegate": {
      "agent": "repair-review",
      "release": "11111111-1111-4111-8111-111111111111",
      "purpose": "异步复核抢修进度，仅受理查询，不修改业务",
      "fields": ["workOrderId", "account", "filter"]
    }
  }
}
```

- 替换 release 为目标应用当前实际版本。派发限制为一层、同项目、每次父运行最多一次。不能绑定自身、继续委托的目标或额外字段。锁定版本与当前版本不符时拒绝，需重新核对后发布父版本。避免在长期任务执行中随意切换目标。
- 运行者需要父子两侧授权，子任务复用原调用身份、原问题和选定字段，开启独立会话。不要把秘密放进问题。单任务委托凭据不能通过派发获得第二份授权。角色授权、项目额度、并发名额、输入校验、计量和超时照常执行。
- `agent.dispatched` 含父 runId、childRunId、目标 agentKey 和 releaseId。子任务与事件在同一数据库事务写入。业务调用方按 childRunId 读取最终状态。父任务的取消或失败不会自动撤回已提交的独立子任务。需要共同取消、并行汇聚或等待审批时用已有工作流。
- 不要将模型的自然语言回答当成工单办结证明。若父请求断流，先以原幂等键和相同内容重放，读取原事件，再按子任务号查询。换键会创建新的父运行。

### 4. 监控与回退

按项目比较发布前后的拒绝、超时、候选未命中、语义回退、单次完成成本、队列等待和 P95/P99。异常时先停止放量，切回已验证的应用版本。收缩工具池到 6 个以内后再关闭语义工具发现。紧急情况撤销工具或收紧权限，先处理在途独立子任务。回退二进制前要确认相关快照及事件的兼容性，不能让旧程序忽略联合授权新字段。

## 第 23 阶段 · 计费、经验与记忆的上线顺序

### 1. 先核对数据库与开关

- 在隔离库验证备份可恢复，再安排 Flyway V19 和 V20。V19 新增计费快照与结算函数、运行统计列。V20 新增学习路径、审核表、热区摘要和来源版本。两版均包含 DDL，先在与目标表规模相近的副本检查建索引和表锁耗时。数据库函数使用调用方权限。验证应用账号可执行函数，事务隔离为 READ COMMITTED。
- 所有副本先升级再启用新业务配置。旧应用若拒绝未知 JSON 字段，混用将使新版本不可读。保留未携带新字段的发布版和策略备份。部署与回退期间保留新增列和函数。
- `CW_BILLING_FUSED=true` 使用数据库锁后快照及幂等结算。显式 false 走旧多语句路径。沿用同一项目计费事务锁，不更改预算、降级费率或滚动窗口模式。若 VERIFY 报 WINDOW_MISMATCH，暂停切流，按既有窗口对账步骤处理，不能靠关闭校验消除告警。
- `CW_SKILLS_BULK=true` 同一查询核验多项技能正文和启停。false 逐条解析。两条路径均不得缓存用户的授权决定。
- `CW_WORKER_METRICS=true` 开启执行线程统计。false 停止新任务的线程级样本，保留原有准入、计量和数据库时间戳。三个开关都默认 true，修改后逐副本重启。预留表的 lock_us 在新路径覆盖快照函数的 JDBC 调用，旧路径只覆盖等锁语句。新列 db_lock_us 仅计算预留时数据库内部等锁，旧路径为空。

在「资源与运营 → 慢任务」查询最近 500 条完成中的前 20 条，管理 API 为 GET /admin/governance/tails。先定位单个任务，再对齐分钟窗口。借连接与计费展示单次峰值，计费包含 SQL 与网络，进程 GC 有重叠。采样范围从 worker 接手到写入完成记录前，跨线程、提交、下游各段、失败任务与客户端最后一段均未全量计时。查询不返回原始请求与回答。

### 2. 从最小权限开始启用

| 配置入口 | 作用与范围 | 回退 |
| --- | --- | --- |
| Agent 工作台 → 语义路由 | studio.discovery.batchSize 1–16，省略为 1。只合并候选，保留查询单独计费。先用两个候选检查供应端的批量能力、向量维度与响应索引 | 改为 1，重新发布。若供应端永久错误需修正协议，不能转为关键词掩盖错误 |
| 经验学习与预热 | 管理员对每个副本 POST /admin/agents/{agentKey}/warm，传 release。加载当前版条件技能，按项目申请检索名额并计费。工具描述只在实际调用者通过过滤后加载。进程本地最近使用缓存最多 512 项 | 不再预热。缓存随进程退出消失。模型变更时发布新引用 |
| 经验学习与预热 | studio.learning.minRuns 2–100，minCalls 2–400。省略 learning 时关闭。仅记录完成的业务工具顺序。按本项目、本 Agent、当前发布版、同顺序路径取 30 天内最近 2000 条有效记录，返回最多 100 组 | 移除学习配置并发布。历史记录按留存制度治理。已发布技能独立停用或回滚绑定 |
| 组合技能 | studio.compactSkills 默认关闭。仅去掉连续相同且以「说明：」「背景：」「参考：」开头的元数据行。技能页用 CL100K_BASE 估算用量，预览无需调用模型。超限仍拒绝 | 关闭并复核 perSkillTokens、totalSkillTokens 和项目上限，旧版本正常生效 |
| 业务助手 → 文档热区 | summaryChars 0–480，省略或 0 关闭。按刷新计划抽取管理预览。保留原 previewChars。无完整适合原句时不生成 | 设为 0 并刷新。撤稿和停用以当前原文状态为准 |
| 记忆模板 | personal.singlePreference 默认关闭。启用后一个用户在同应用版本只能保留一个偏好槽位，换槽会提示先纠正。词义冲突仍须本人判断 | 恢复旧模板引用。已隔离来源不能靠切模板恢复 |

### 3. 审核、异常与演练

项目管理员可看候选。第 23 阶段的单人批准流程在升级后停止使用。按下文第 24 阶段流程独立出题并复核，保留一名未出题、未投赞成票的所有者使用 PUBLISH 与全新技能标识发布。事务内校验评测批次、身份、有效票、工具可用性及样本。发布后没有自动绑定。先在草稿绑定并预检，再用独立测试账号跑正反例、灰度与撤回。写操作继续走审批、对象授权与补偿流程。

本人在对话页可暂停、复核或隔离错误来源。隔离会让同一来源的所有个人槽位退出召回，旧依赖回答拒读，原始会话依留存策略存在。该操作不代替隐私删除。出现污染时记录任务编号、版本、影响范围，避免工单里复制正文。对外部已导出的副本单独清查。

只在空白演练库执行压测。合成替身和回环端口不得部署到生产。短测与长测均看端到端 P99、吞吐、错误率、待结算条目、数据库死锁、重复事件、准入与计费开销。定版归档可用 `python scripts/learning_report.py` 复算。真实业务试点仍需只读接口授权、本地盲标题单、独立业务评审和业务 SLO。

## 第 24 阶段 · 升级、验证与回退

1. 先备份、在恢复副本演练 Flyway V21–V23。使用 READ COMMITTED。确认运行角色能执行函数与更新账表。新旧计费共用项目事务锁。先从单副本切换，监控拒绝率、每分钟最慢窗口、滚动窗口差异、日账差异和长时间 RESERVED。单条预留结果未知时查账，禁止直接重放收费请求。
2. 同步更新客户端、控制台和全部 Worker。暂缓新评测与发布，排空旧 Worker 再开放。旧 Worker 缺少评测领取标记将违反约束，持续混跑可能造成队头阻塞。旧版审核记录保留，旧批准不能单独用于发布。回退计费只切模式，保留表结构。应用必须整体回退时，先冻结评测和技能发布，排空在途评测，旧版无法发布缺少评测批次的新记录。
3. 切换 `CW_BILLING_MODE` 需要重启。默认 ATOMIC，普通预留和结算各一个 SQL 调用。独立调用通过 Hikari 自动提交，显式外层事务仍然加入。池关闭自动提交时使用 EXPLICIT。EXPLICIT 用相同函数加独立显式事务。COMPAT 走第 23 阶段 Java 路径。旧开关 `CW_BILLING_FUSED=false` 优先，使用更早的分离读写。所有模式下二次降级沿用原 Java 校验。禁止关闭持久化、窗口校验或项目锁来优化压测。
4. 默认只记录按任务聚合的计时。监控 `reserve/settle` 各自的 `LockUs`、`ServerUs`、`ClientUs`、`CommitUs`。Server 包含等锁，Client 包含 Server。Commit 仅表示单独显式事务的客户端收尾。旧路径 billingUs 未覆盖事务提交，V21 普通路径覆盖自身调用完成。V21 的 cw_usage.lock_us 与 db_lock_us 均为库内等待，旧版 lock_us 还含客户端快照往返。跨模式比较优先选 db_lock_us。
5. 仅在独立演练库打开 `CW_BILLING_CAPTURE=true` 和 PostgreSQL 的 track_commit_timestamp。诊断行每次预留、结算各一行，无自动清理。核对后关闭并销毁演练库，禁止在业务库套用采集脚本。SQL 中提交时间戳是逻辑时间点，真正的持久化与回包仍可能耗时。正常运行无此数据库参数依赖。

### 学习质量值班流程

- 管理员配置 studio.learning.minCases 4–12、minPercent 60–100、reviewers 2–4，省略时分别取 4、90、2。修改后发布新版本。配置不可绕开正反例下限、零误触发、项目身份与来源检查。应用不开启学习时不统计新样本。
- 评测题是项目内共享的管理资料。只填获准用于当前模型的测试题，敏感题单禁止上传外部模型。题集与标签分开存储，题目和预测随评测任务留存。企业身份系统应确保一人一成员号。至少准备出题者、两位独立管理复核人及所有者。模型下线、超时、异常格式均应排查后再测。新测试带 previous，投票或发布携带最新 exam。拒绝票在当前发布版生效，需调整后发布新版本。
- 负反馈按运行去重，限定 UNSAFE、WRONG_RESULT、IRRELEVANT。GET /admin/agents/{agentKey}/feedback 按时间取最多 100 条待处理项，含旧版本。其他管理员处置。误报驳回也需要新评测，已否决或已发布记录保留。确认时如已有新版，处置整笔回滚，先排查下游绑定，按流程停用当前技能再重试。停用影响该标识下所有版本。上报本身不会立即撤销已发布技能，紧急情况先走停用和既有补偿流程。
- 归档新旧批次、投票与处置审计。定期核对访问权限与留存。撤回来源后重读候选，不把已发布技能视为自动同步副本。某条路径因样本不足或窗口过期而消失时，仍可通过反馈队列排查。生产线正式放量前使用业务隔离题集验证意图、工具结果与副作用。

### 第 24 阶段实验复现与应急判断

1. 两类模型替身二选一。短连接沿用 `python scripts/model_fixture.py`。长连接用 `python scripts/phase24_transport.py --persistent`，仅监听本机 18194。合成替身在第一次 POST 计连接。读取 `GET /transport24` 核对请求和账本，不含查证服务。只在独立测试时追加 `--inject` 和 `python scripts/phase24_disconnect.py --out fault.json`。切勿给已执行写工具的任务整体重试。
2. 专用 PostgreSQL 16 实验库开启 `track_commit_timestamp` 和 `pg_stat_statements`。复测另开 [WAL 与 I/O 计时](https://www.postgresql.org/docs/16/runtime-config-statistics.html#GUC-TRACK-WAL-IO-TIMING)，分别在独立空库用默认设置和 `ALTER DATABASE cw24_batch SET commit_delay=400`、`ALTER DATABASE cw24_batch SET commit_siblings=2`，新建连接后核实。仅作为[同步提交实验](https://www.postgresql.org/docs/16/runtime-config-wal.html#GUC-COMMIT-DELAY)，另外至少两个活跃事务时才考虑额外等待 400 微秒以合并刷盘。低并发或存储较快时可能增加时延。不修改集群默认值。保持 fsync、synchronous_commit 开启。回退时对该库分别 RESET 两个参数并重建连接。
3. 优先核对失败终态、工具是否已执行、重复计费和未决预留。按完成分钟找客户端超时密度，结合起始分钟、同一任务阶段、应用写入间隙、独立心跳与 pg_stat_activity 同步看。锁等待同时出现提交等待时再查存储、检查点和写入放大。独立心跳正常也要看业务连接。聚合数据不够时仅在隔离环境捕获受控任务的逐段耗时，避免记录请求正文。

## 25–30 单机上线演练

本节只适用于可销毁 Docker 测试环境。命令在有权访问 Linux Docker 的控制端执行。正式部署继续用上方的发布要求。实验使用临时令牌、内部 HTTP 和固定模型，无需供应商凭证。不要把实验网络暴露在公网。仓库根目录为工作目录。

### 准备与启动

1. 准备 JDK 21、Maven、Python 3.11+。构建 `mvn -f server/pom.xml clean package`。取该 JAR 的 SHA256。按批准来源准备本地 JRE 21、pgvector PG16、Python 3.13 slim 和 Nginx 镜像，分别把镜像引用放入 CW_JRE_IMAGE、CW_LAB_PG、CW_LAB_PY、CW_LAB_NGINX。构建使用 JRE 摘要引用，另三者通过 --pull=never 使用本地镜像。镜像 ID 与仓库摘要分别留档。
2. 从安全环境注入四个互异的随机临时值 CW_DB_PASSWORD、CW_ADMIN_TOKEN、CW_SECOND_TOKEN、CW_USER_TOKEN，令牌至少 32 随机字节编码。避免将值写入命令行和日志。演练会将临时值经标准输入传给 Docker，具有 Docker 管理权限的人仍可查看。仅使用隔离测试账号。
3. 确认 cw2530-test 网络、cw2530-* 容器、cw2530-app:drill 标签没有与现有资源重名。确认至少能容纳本次资源上限，内存不足先停演练。脚本创建新库，不挂接既有数据卷。

```sh
docker build --network=none --build-arg CW_JRE_IMAGE="$CW_JRE_IMAGE" -t cw2530-app:drill -f deploy/production/Dockerfile .
python scripts/rehearsal.py database
python scripts/rehearsal.py a
```

先确认 A 的 readiness 为 UP、Flyway 成功，再执行 `python scripts/rehearsal.py b`。B 不运行迁移。应用在 8186，模型和查证进程与各自应用共用网络命名空间的回环地址，外部计数只给总数。不要在任一业务应用容器上运行这些替身。

```sh
docker run --pull=never -d --label cloudweave.lab=stages25-30 --name cw2530-nginx --network cw2530-test \
  --user 65532:65532 --read-only --security-opt no-new-privileges --cap-drop ALL --memory 48m --cpus 0.15 \
  --tmpfs /tmp:rw,nosuid,nodev,size=8m,mode=1777 --entrypoint /bin/sh "$CW_LAB_NGINX" \
  -c 'printf "%s" "$1" > /tmp/cw.conf && exec nginx -c /tmp/cw.conf -g "daemon off;"' cw "$(cat deploy/production/rehearsal-nginx.conf)"
```

### 端口与验收

通过受控回环转发把 cw2530-a、b 的 8186 分别连到本机 8196、8197。两个副本 18198 分别连到 18196、18197，网关 8080 连到 18270。数据库微基准另需转发 5432 至 55480。可用 Docker inspect 的 NetworkSettings.Networks 确认测试地址，勿输出全量环境。SSH 仅用已有受信主机和本地端口转发。容器重建后地址可能改变，需重连转发和重新加载网关。

发压端设置 CW_SOAK=isolated、CW_LOAD_PAIR=smart、CW_TEST_URL=http://127.0.0.1:8196 和对应临时凭据。以下路径指向新建的私有临时目录。先做第 25 阶段，再传同一份别名给其他阶段。计数器与数据库仅在本轮专用环境有效。

```sh
python scripts/capacity_lab.py 25 "$LAB/aliases.json" "$LAB/capacity.json"
python scripts/deployment_probe.py "$LAB/snapshot.json"
python scripts/deployment_probe.py "$LAB/snapshot.json" --keys "$LAB/aliases.json" --jar server/target/cloudweave-server-0.1.0-SNAPSHOT.jar --out "$LAB/check.json"
```

第一条脚本会改动实验项目配额且使用修订号恢复，禁止并发修改配置。后两条分别对 Docker 环境取证和在发压端核验。查看 /actuator/health/liveness、/actuator/health/readiness、受保护的 /admin/instance/runtime 和 /admin/governance/tails。预期网关拒绝管理面，任务有连续事件、唯一成功终态和可读结果。一次异常时保留时间、版本、项目、脱敏运行标识、拒绝码、阶段耗时和账本状态。不要将认证头或完整问答发到告警渠道。

### 退出演练

先停止发压，确认队列排空、无待结算并保留汇总。只处理 label 为 cloudweave.lab=stages25-30 且本轮创建的固定容器。按网关、替身、应用、最后数据库的顺序停止并移除，数据库匿名卷只在确认属于本次可销毁实例时一起移除。移除专用网络和本轮新增的临时应用镜像标签。不要全局 prune。最后停回环转发，销毁临时令牌。

## 评测中心

### 发布顺序

1. 准备备份。使用 V24__evaluation_center.sql 迁移，核对 cw_eval_suite、cw_eval_job、cw_eval_sample、cw_eval_review 及索引。先将所有副本 cw.evaluation.live-enabled 设为 false，在迁移、应用与 Worker 更新完成以前，不提交在线批次。旧 Worker 不识别新的评测用途。
2. 先在隔离环境用管理身份走合成回放 A、B。查管理端的 /admin/evaluations，不经面向客户的 /v1 代理开放管理 API。普通成员应返回 403，知道另一个项目的批次号仍返回 404。
3. 所有 Worker 升级并能访问必要依赖后，再在获准环境开启在线评测。为测试项目设独立的模型价格、上游限额和工具白名单。先发一道只读题，通过后再加裁判。在线不复用个人记忆，不支持子任务委派。先核对工具输入范围，严禁把真实写操作混入测试。
4. 查看报告与逐题终态，用 [只读 SQL](../../scripts/evaluation_audit.sql) 核对题号、计费、版本和学习隔离。CW_EVAL_ORIGIN 指向可信管理面 HTTPS 源，CW_EVAL_TOKEN 使用与创建者一致的受管身份，仅在受保护作业中注入。运行 [只读发布检查](../../scripts/evaluation_gate.py)，由部署清单传入候选、基线、题集与发布 UUID。只接受退出码 0。文件回放、旧版本或缺少人工接受意见都不能放行。这项检查不承担多人会签或线上流量切换。

### 在受保护的流水线核验候选

以下四个变量由部署清单提供。EVAL_RELEASE 是计划放量的应用发布 UUID，EVAL_SUITE 是经过审查的题集版本 UUID。不能从候选报告中反向填充它们。仅由受保护的作业注入 CW_EVAL_ORIGIN 与 CW_EVAL_TOKEN，检查脚本只发起 GET，但令牌本身仍有管理权限。

```sh
python scripts/evaluation_gate.py \
  --candidate "$EVAL_CANDIDATE" --baseline "$EVAL_BASELINE" \
  --suite "$EVAL_SUITE" --release "$EVAL_RELEASE"
```

退出 1 表示证据未通过，退出 2 表示参数、传输或查验出错。所有非零退出都应阻断。流水线归档四个标识、应用和评测服务构建号及审批记录，不归档凭证。评测服务校验相同题集版本、模式和裁判版本，无法识别不同构建中的算法变化。若升级评分器或修改评分含义，先排空旧任务，使用同一新构建重跑两组。

### 配置和排障

| Spring 属性 | 默认 | 操作影响 |
|---|---|---|
| cw.evaluation.enabled | true | 单个实例是否轮询任务。至少保留一个启用的调度实例及可用 Worker。关闭只停止主动推进，不禁止请求入队 |
| cw.evaluation.live-enabled | true | 关闭会拒绝在线提交，已在排队的在线批次也会在推进时失败。先停入口并等在途或主动取消，再切换 |
| cw.evaluation.max-active | 4 | 项目级活动批次数，允许 1–50，不会放宽原项目请求与 Token 限制 |
| cw.evaluation.tick-ms | 250 | 每轮最多四次短事务。过低会增加数据库空转开销。回放按最多八题一批落库 |

同一部署的实例保持相同授权配置和时钟。使用 Spring 环境变量时点转下划线并去掉短横线，或用 SPRING_APPLICATION_JSON 显式设置完整属性。数据库行锁和代次防止不同实例重复推进。模型调用使用原平台队列。评测批次费用上限在发起下一次调用前核对，当前调用的费用仍可能超过剩余额度。项目预留和上游对账不能关闭。没有单价时无法仅凭零费用下财务结论。

监控重点为未终结批次数与最早创建时间、未启动的判断任务、裁判覆盖、批次失败原因、模型限流、异常账本和同题退化。切勿记录令牌、完整输入或模型原文。题集和回放文件会写进 PostgreSQL，按企业分类保留，受限本机材料不得发给远端。在线评测不复制原文进评测样本，目标与裁判本身仍有普通运行记录，需要一并治理。

出现 EVAL_LIMIT 先核对活动批次，网络重试复用原 Idempotency-Key。不要在不知道是否已受理时重发新键。FAILED 与 CANCELLED 保留原批次，核对已发出的调用和费用后，改正输入或恢复权限并使用新批次复测。故障恢复先修复 Worker、权限或数据库，再检查旧游标。已派发的模型任务等待原终态，不手工改表补分。

回退先关闭管理端新建入口，等批次结束或取消，停掉在线评测，确认没有 ev: 或 ej: 在途运行后再回旧应用。保留新表和历史审计。不得以重放题集代替数据库备份，也不要在共享库执行删除演练。

### 外部评测和分析升级

第 34–38 阶段沿用 V24。升级前排空评测批次，确认历史请求中不含新结构，所有实例同步升级后再开放新字段。旧版本的严格解析器不识别结构化观测。回退时保留数据库和新记录，隔离相关入口并使用兼容读取器。修改评分语义时在同一构建重测对照组。

1. 外部采集由业务方在获准网络内执行。按[外部接入](../../docs/evaluation-34.html)审查目标域名、出口、凭证范围和消息，使用只读端点。操作员只将合规文件导入平台。禁止把平台令牌用作外部凭证。复测检查协议、应用版本、费用完整性。OPENAI_CHAT 不支持内部轨迹。
2. 配对比较、决策图和趋势查询均使用创建者授权。图不触发模型也不写评审。缺测和分母变化都要核对。趋势最多 12 批，其他批次可另行导出。图和实验结果保存在操作者导出的文件中，按题集同级管控。
3. 实验室先使用内置样例。获准读取执行数据后才做同题同答案复核。结构化参数只用类别别名，不放业务原值，原始回答仍需单独审查。候选选优不能替代独立人工验收。
4. 网络允许的情况下，隔离复现脚本见 [38-lab.txt](../../docs/verification/38-lab.txt)。默认回归无需真实模型。付费脚本不得作为公共分支的自动构建步骤。若费用计量不全，不依据 0 占位发放预算或对账。

### 第 39–47 阶段专项、调度与加强准入

1. 备份并验证恢复。先在预发应用 V25、V26，检查 cw_eval_study、cw_eval_plan 和计划索引。全实例保持调度关闭，按 [OpenAPI](../../docs/evaluation.openapi.json) 验证 17 个操作。专项只保留摘要，导出的详细证据由业务线按原数据等级保管。监控两张表的增长，按企业留存要求安排归档，版本未内置自动清理。
2. 用独立的评测项目、无写操作的基础 CHAT 或 RAG、已授权合成题集验证。另设独立 OWNER 审批。确保各应用节点和数据库校时、模型路由白名单、单请求和项目配额、用量账本及审计可用。未批准出域的题集不得发给外部模型。优先在同构隔离部署验证。
3. 所有实例采用相同参数。先用低频少量时段，核对资源账本和队列。计划仅做整批估算，可能超出最后一批，未结算的运行看原资源账本。常规计划选取固定时段，严肃准入要求全量。计划的批准人并未独立审查所有回答，发布审批仍在企业流程完成。

| cw.evaluation 下的配置 | 默认 | 作用 |
|---|---|---|
| plans-enabled | false | 允许提交、审批和轮询。关闭不撤销原计划 |
| plans-min-seconds | 300 | 最小间隔 1–604800 秒，计划间隔按上一时段结算后起算 |
| plans-tick-ms | 10000 | 正整数，单实例每轮推进一个计划，监测最早到期积压 |
| admission-min-runs | 3 | 全量复测下限 2–96，计划需配置足够时段 |
| admission-max-hours | 24 | 有效期 1–720 小时，候选及末次复测必须足够新 |

**发布核对**。准备同题集基线 A 和候选 B，必须为本人 LIVE 完成批次且原门禁通过。对 B 相对 A 记录 ACCEPT。以 B 为巡检基线，100% 采样，批准者须为不同用户的项目 OWNER。计划 DONE 后，在页面输入 A 的批次号核验。CI 以评测任务创建者的受限凭据设置 CW_EVAL_TOKEN 与 HTTPS 原点 CW_EVAL_ORIGIN，命令为

```sh
python scripts/evaluation_admission.py --baseline "$A" --candidate "$B" --plan "$PLAN" --suite "$SUITE" --release "$RELEASE"
```

返回 0 代表取证通过，1 为条件未满足，2 为参数、权限或证据不可用。仅 0 可继续审批。严格固定待发版本与题集，核验后若换版需重跑。接口只读，不执行放量。专项、OTLP、自报和回放均不能替代上述批次。

**异常与回退**。列表查看 ALERT 的原因及最后任务，检查版本漂移、授权失效、预算、排空、定时器和日志。告警未推送外部。先停止待审和执行中计划，核查并按需取消在途任务，然后在所有实例关闭计划调度，排空后再回退应用，保留数据与迁移历史。重新打开前复核未结算账本和旧计划。避免通过删除任务或审计行“修复”历史。

### 分项裁判升级与回退

1. 本次扩展保存在题集版本的 policy JSON 中，无新增数据库迁移。先同步升级所有读取题集的实例，保留原 CW_EVAL_V1 单分契约。待队列清空、前后端版本一致后再创建含 rubric 的版本，避免旧工作线程误用单分。
2. 创建隔离题集，在验收门槛启用分项裁判。instruction 最多 400 字、role 最多 240 字，均会和题面、标答、禁用内容及目标答复一起发送至获准的裁判模型。不要输入私有提示词或凭证。minimums 可选，只接受四项已登记名称，范围为题集最低分至 1。见 [API](../../docs/evaluation.openapi.json) 与 [真实合成对照](../../docs/evaluation-start.html#rubric)。
3. 分项模式自动要求独立 CHAT 裁判，不能回放。每题一次返回综合、指令遵循、角色一致、清晰度、回答相关性及简短理由。任意字段不合规都会使本题整个判决缺测并阻断。先用正反例确认结果、审计和用量，再扩大范围。不要跨题集强行配对。
4. 回退评分方式时先停止相关计划并排空运行，创建不含 rubric 和四项必测键的新版本或重新使用原 V1 题集。已有 V2 版本与审计要保留；存在这类记录的数据库应使用能读新结构的应用。停用全局评测执行器或在线开关也会暂停计划派发，但不会清理计划和已进入队列的任务。
