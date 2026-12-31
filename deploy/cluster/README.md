# CloudWeave 应用集群部署与运维

[首页](../../README.md) · [应用拓扑图](../../docs/cluster-topology.html) · [集群课与面试练习](../../docs/cluster.html) · [配置示例](cluster.example.yml) · [应用拓扑](compose.yaml) · [网关](nginx.conf)

[![集群节点图，默认 8 种服务、10 个应用容器](../../docs/assets/cluster-topology.png)](../../docs/cluster-topology.html)

## 1. 本次发布的边界

这是同一个 Java 21 JAR 按职责启动的应用集群。只维护这一套运行代码。生产业务从 Nginx 进入，前端由控制台节点提供。PostgreSQL、Redis 和 Apache RocketMQ 由环境提供。本文不创建这些中间件，也不包含存储选主、自动切主、跨机房容灾或分布式事务管理器。

Compose 适用于一台 Docker 主机上的多容器部署。跨主机时沿用角色和镜像，把 Docker DNS 换为服务发现或内部负载均衡，多个网关放在已有入口后。把所有容器放在同一主机只能隔离进程，不能抵抗主机断电。

| 服务名 | CW_NODE_ROLES | 默认副本 | 处理什么 | 扩容依据 |
|---|---|---:|---|---|
| gateway | Nginx | 1 | 反向代理、流式转发、请求编号 | 长连接数、打开文件数 |
| console | CONSOLE | 1 | 登录、身份、管理、页面、学习资料、默认负责 Flyway | 管理访问量 |
| api | API | 2 | /v1/ 业务接口、提交任务、流式读取、回读结果 | 请求延迟、连接数 |
| online | RUN，ONLINE 通道 | 2 | 非评测运行，每实例 6 个执行位 | 在线排队时长、下游允许并发 |
| assessment | RUN，ASSESSMENT 通道 | 1 | 领取带 assessment 标记的运行，每实例 2 个执行位 | 评测积压、裁判额度 |
| evaluation | EVAL | 1 | 评测游标、计划、预警和归档 | 待推进批次、最老任务 |
| ingest | INGEST | 1 | 文档解析、向量化、知识库热度 | 待入库文档、向量服务额度 |
| operations | OPERATIONS,WORKFLOW | 1 | 消息转发、通知、治理、工作流及补偿 | 发件箱积压、计划延迟 |

模板共 9 个 JVM，另有 1 个 Nginx。单 JVM 内存限制 1 GiB，限制值之和不代表实际用量。小主机可先把 api、online 调为各 1 个副本，或把相近的后台角色合并到另一组集群进程中。不能遗漏承担评测执行、推进游标或转发消息的职责。角色表示调度所有权和 HTTP 服务范围，角色本身不授予业务访问权限。

## 2. 部署前准备

1. 准备 JDK 21、Maven 3.9.x、Docker Engine 和支持服务健康依赖及多副本的 Docker Compose v2。镜像中需有 Java 21 和 Bash。Nginx 使用支持开源 upstream 动态 DNS 解析的版本，清单默认使用 1.28 Alpine。
2. 提供一个专用 PostgreSQL 16 可写库，已安装 pgvector 扩展文件。现有库先做备份，确认原 Flyway 版本与待发布包兼容。应用必须从可写主库读取版本、身份、审批和准入记录。**不能使用读写分离地址把这些查询随机分发到延迟副本。**
3. 提供专用 Redis 可写端点。这里使用 JedisPooled，适合单一可写地址或兼容代理。不支持直连要求 MOVED 或 ASK 重定向的 Redis Cluster 分片节点。允许指定命名空间的 GET、MGET、SET、SETEX 和 Lua 所用 EVAL、TIME、ZREMRANGEBYSCORE、ZCARD、ZADD、PEXPIRE。禁止应用账号执行 FLUSHALL。Redis 会存储发布定义、提示词和向量，按业务敏感数据管理。不要在提示词里保存密钥。
4. 提供 RocketMQ 5.x 的 **NameServer** 地址和各 Broker 的客户端可达地址。使用 Java Remoting 客户端和普通消息，不能把 gRPC Proxy 地址填进 NameServer。模板采用 TLS，可通过 JVM 信任库提供证书。当前客户端未接入厂商专用的 AK/SK、云账号签名或专用网络代理，需要这些能力的环境先做好适配。不要为接入而关闭现网鉴权。
5. 所有应用节点使用相同环境标识、Redis 命名空间、RocketMQ 主题前缀、数据库和授权配置。不同环境使用不同值，恢复旧备份时更换命名空间。每个容器内的 127.0.0.1 都是它自己，模型和工具服务使用真实的内网地址或对应网络空间里的受控服务。

新库示例，由数据库管理员用 psql 执行。已有 CloudWeave 数据库不要重复初始化。

```sql
CREATE ROLE cloudweave LOGIN;
\password cloudweave
CREATE DATABASE cloudweave OWNER cloudweave;
\connect cloudweave
CREATE EXTENSION IF NOT EXISTS vector;
```

由中间件管理员提前建好以下普通 Topic。以配置中的 cw-line-dev 为例，消费者组在每个环境内保持稳定，同组节点分担消息。队列数按消费并行度配置，增加超出队列数量的消费者没有分配收益。

| 用途 | Topic | 消费组 |
|---|---|---|
| 入库 | cw-line-dev-ingest | cw-line-dev-ingest-workers |
| 评测 | cw-line-dev-eval | cw-line-dev-eval-workers |

发布者组为 cw-line-dev-relay。控制台只负责创建任务和事务发件箱，operations 发送；ingest 和 evaluation 分别消费。管理网络需要允许客户端从 NameServer 得到的 Broker 地址。Topic 不存在时应用不会代替运维自动建 Topic。

## 3. 从源码构建并启动

先从项目根目录构建。以下示例使用通用 JRE 标签。正式发布时将 JRE、应用和 Nginx 镜像锁定为内部已批准的摘要。编译命令跳过测试，它不产生验收结论。

```bash
mvn -f server/pom.xml clean package -DskipTests
docker build --build-arg CW_JRE_IMAGE=eclipse-temurin:21-jre-jammy -f deploy/production/Dockerfile -t cloudweave:cluster .
cd deploy/cluster
```

只在第一次部署时复制配置。已存在的文件保留原值。

```powershell
if (!(Test-Path .env)) { Copy-Item .env.example .env }
if (!(Test-Path cluster.local.yml)) { Copy-Item cluster.example.yml cluster.local.yml }
```

Linux 可用 `cp -n .env.example .env` 和 `cp -n cluster.example.yml cluster.local.yml`。这两份实际配置已被 Git 忽略。配置文件应只允许部署人员和容器用户 65532 读取。使用 bind mount 替换宿主文件后要重建相关容器，单纯重启不一定能看到新文件。

| 配置位置 | 必填或需要确认 |
|---|---|
| .env | 应用镜像、Nginx 镜像、宿主网关端口、两个执行通道的并发数 |
| cluster.local.yml 的 CW_DB_* | JDBC 主库地址、账号、密码、最大连接数和最小空闲数 |
| CW_CLUSTER_NAMESPACE | 1 至 45 位字母、数字、下划线或连字符。若部署环境另设 Redis 命名空间和 Rocket 前缀，三处保持一致 |
| cw.redis | host、port、密码、ACL 用户、TLS、默认及项目入口 QPS。删除示例 line-a、line-b 限额或替换成自己的项目 |
| cw.rocket | nameserver、TLS、发送批量和重试上限。多地址用分号分隔并放在引号中 |
| CW_SETUP_TOKEN | 新库首次部署填写独立的 32 位以上随机值，建立超级管理员后移除。Windows 可用 [guid]::NewGuid().ToString('N') 生成 |
| 身份与业务配置 | 老库沿用既有 MFA 密钥、Token、企业登录参数、模型和工具配置。不要把示例里的空值覆盖到原环境 |
| 外部服务 | 按需设置 CW_CHAT_KEY、CW_EMBED_KEY 和对应的服务地址、模型名及项目授权。三题合成回放无需调用模型 |

网关默认只监听宿主回环地址。不要直接把管理面发布到公网。对外访问时由可信的企业入口终止 TLS、设置访问控制并限制管理路径。内部 Actuator 仅用于节点探针。

```bash
docker compose --env-file .env -f compose.yaml up -d --wait
docker compose ps
docker compose logs --tail=60 console api operations
```

首次打开 [首页](http://127.0.0.1:8186/)，在初始化页填写令牌、账号和另设的登录密码。登录后新建租户及项目。已有账号直接登录。完成初始化后移除令牌，再按发布窗口更新容器。原来的前端与浏览器 SDK 继续用同一个网关地址。

升级时默认由 console 启动 Flyway，其余服务等 console 就绪后启动。生产已有独立迁移流水线时，先执行迁移，再将 CW_CONSOLE_MIGRATE 设为 false。V41 增加 cw_job_outbox 和队列索引，V42 增加 cw_cache_revision 与资源、发布指针触发器。大表建索引需要安排变更窗口。不要修改已部署的迁移脚本。

## 4. 扩容和发布

下面三个命令展示不同场景，按实际需求单独执行。Compose 在一台机器上调整副本，不能增加宿主物理资源。每次变更后将副本数写回发布清单，防止下次部署恢复原值。

```bash
docker compose up -d --no-deps --scale api=3 api
docker compose up -d --no-deps --scale online=4 online
docker compose up -d --no-deps --scale ingest=2 ingest
```

- 网关使用 Docker DNS 解析同一服务的多个容器地址。控制台与 /v1/ 分开代理。SSE 禁用缓冲，网关保留请求编号。连接中断后客户端用 runId 和 Last-Event-ID 续读。进程内短暂保存的模型思考文本可能只能重放标记。
- 接口节点增加只会提高接入资源。在线任务排队且下游还有余量时才扩 online。评测有积压时先区分评测调度和实际模型运行。
- 默认连接池上界为 9 × 8 = 72 条应用连接。再预留迁移、监控、临时副本及可选通知连接。用最高同时存活副本数做预算。不要把每个节点都配成数据库最大连接数。
- 入口 Redis 按项目统计一秒内提交尝试，重复提交也计数。返回 429 后退避并保留原幂等键。已有数据库 QPS、RPM、成员、项目、集群并发与计费锁继续生效。Redis 故障时入口额外限速不可用，原数据库准入仍在。
- 计划停机前先摘流，等待在途任务并确认无不确定的工具写入，再替换节点。Nginx 的被动失败处理不等于主动健康摘流。不要让代理重放已发出的写请求。Compose 的 up 本身不提供零中断承诺。

## 5. 缓存同步协议

业务可见性由主库事务决定。发布或回滚改变 active_id，保存、停用或删除资源改变 cw_resource，两种变化都在同一事务中更新项目 epoch。回滚事务不会留下新 epoch。旧缓存由 TTL 回收，不扫描和批量删除 Redis。

1. Catalog 先按调用者、项目和 Agent 查询当前或运行固定的发布版、可用性、项目 epoch、配置正文摘要。每次都会重新执行原有权限及依赖检查。
2. Caffeine 使用项目、发布 ID、epoch、摘要组合的键。未命中时读 Redis，摘要不一致则从主库读取并校正。超过 24576 字符的发布定义不进缓存。处于数据库事务时若本地未命中则直接读取主库，避免在准入锁中等待网络或暴露未提交内容。
3. 候选向量的本地缓存、并发合并和 Redis 键共同包含项目、模型引用、模型配置、epoch 和候选描述。Redis SET NX 选出并发写入的值，再读回胜出结果。连接失败时临时计算，不把该次结果留在本地。用户问题、授权结果和模型推理正文不进入这套共享缓存。
4. L1 发布定义最多 256 条、5 分钟，向量最多 512 条、10 分钟。L2 两者 15 分钟。版本变更后下一次主库读取即使用新键，正确性不依赖通知必达。正在执行的请求可以按已固定的发布版结束。RAG 热查询仍为本地隔离缓存，使用身份、知识库修订和检索条件区分。
5. 同一模型名背后的供应商模型或配置变更没有数据库写入。先更换模型版本并统一各节点路由，必要时在项目范围主动换代。不要仅删除 Redis 的键，其他进程仍可能有旧 L1。换代只影响后续读取，不撤销已发出的业务请求。

```bash
psql -v project=line-a -f rotate-cache.sql
```

## 6. RocketMQ 交付与恢复

任务和信号由同一数据库事务提交。发送节点用 SKIP LOCKED 领取发件箱，在事务外发送，仅传 UUID。超时或异常时退避，租约到期可接管。旧投递者不能用旧租约覆盖新的结果。

- Broker 确认后若两分钟没有消费回执，可再次发送。发送上限默认 8 次，超过上限进入发件箱异常记录。消费端有独立的重试和 RocketMQ 死信机制，两个记录要分开看。
- 消费端用任务类型和 UUID 去重。消息唤醒相应任务泵，实际领取仍由数据库按优先级和任务状态决定，不保证下一条执行的就是信号对应的任务。断网时数据库轮询继续。评测游标的后续多步执行仍由调度器推进。
- received_at 表示信号已被接受。业务完成以 cw_ingest.state、cw_eval_job.status 和运行记录为准。接收后进程崩溃仍依靠原任务表恢复。外部系统已经接收的工具写入必须按回执和补偿流程处理。
- 站内通知、企业工单补偿与工作流仍使用现有持久化机制。实时 Token 不通过 MQ。

从本目录执行只读查询。psql 连接参数通过部署环境提供。先按主题、消费者组、Broker 可达性和剩余积压定位，修复后再按单条 ID 重发信号。

```bash
psql -f observability.sql
psql -v id=替换为已核实的异常信号UUID -f retry-signal.sql
```

只重发 dead_at 非空且未接收的信号，不会重新创建评测、扣费或强制重放工具写入。节点日志按周期给出角色、通道、缓存命中、Redis 降级、限流和消息结果累计数。按实例计算增量，重启后计数重新开始。

## 7. 上线边界

本次交付未运行最终包的编译、集群启动、回归或性能测试。不要把历史报告当作这一版本的验收。正式切换前应由发布流程确认数据库连接预算、角色覆盖、管理入口限制、模型和工具访问范围、缓存切版、消费积压及回退版本。故障回退先冻结新写入和消息投递，保留旧配置、镜像和数据库快照，评估旧版本能否读取新数据。不要删除 Flyway 历史或直接降级生产库。
