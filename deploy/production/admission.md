# CloudWeave 第 15 阶段上线检查

本页补充 [部署与恢复手册](runbook.md)。第 15 阶段需要 V14。以下案例仅可在空的验证项目中复现，使用短期测试身份、虚构资料和专用数据库。

## 变更窗口

1. 记录当前服务镜像摘要、活动应用版本、灰度状态和项目策略版本。停止发布与新增写入，确认恢复点可用，检查 PostgreSQL 及 vector 扩展、连接预算、磁盘、执行权限、应用与数据库时钟。
2. 首次升级先停止旧消费者。用迁移身份应用 V14，新增 cw_library_charge 与 cw_gateway_choice。检查 Flyway 成功记录与索引。按原手册启动新服务，生产运行身份禁用自动迁移。旧版不会执行新额度和路由约束，混跑期间不要开放新策略。
3. 用健康探针和低风险业务请求核对服务状态。OWNER 在「生产治理 → 生产准入」配置，冲突后重新读取版本。初始化时没有自动路由，未登记的库只使用项目级治理。先在验证项目测通，再单独开放业务网关路径。
4. 以应用权限最小的成员验证目标应用、授权资料、引用、账单、拒绝场景和结果撤回。观察数据库锁等待、连接池、过期清理积压、工具服务冷却和候选版本分组。过期计量清理默认每分钟一批一万条，超出时需调整运维清理能力并观察表大小。
5. 回滚应用灰度可用 STOP。回滚准入策略要以当前 expectedRevision 重发已核准的旧配置。切回旧服务镜像前先冻结对应入口并收敛在途工作，核对新旧消费者兼容性。保留幂等映射及额度记录，避免同一请求重复执行。恢复生产写入前需确认唯一可信写端。

## 页面配置与 API

GET /admin/launch 返回 revision 和 config。PUT /admin/launch 必须提交完整配置与当前版本。只有本项目 OWNER 可操作。下例假设已有名为 fiber-help 的已发布应用与成员 lin。生产中请保留已存在的配置项。

```json
{
  "expectedRevision": 0,
  "enabled": true,
  "config": {
    "libraries": {
      "fiber": {"rpm": 100, "tpm": 50000, "storageMB": 1024}
    },
    "skills": {"nameLayerTokens": 256, "contentLayerTokens": 3000},
    "evidence": {"overflowChars": 600, "summaryChars": 256},
    "mcp": {"threshold": 3, "cooldownSeconds": 30},
    "teams": {"lin": "north"},
    "routes": [{"channel": "KEY", "team": "north", "agent": "fiber-help"}]
  }
}
```

- 业务调用 POST /v1/gateway/runs，使用原有 Bearer、Idempotency-Key 和运行输入。响应及 SSE 用法见 [OpenAPI](../../docs/agent-runtime.openapi.json)。优先匹配同渠道精确成员、团队、渠道默认项。渠道来自当前授权方式，团队属于项目内维护的名单。企业组织变更时记得同步名单。直接应用调用权限单独维护。
- 对于同一主体和键，改动路由不会重新选应用。输入变化为 409，未匹配、无权或不可见为 404，停流为 503。不要跨操作复用幂等键。会话跨应用需新建，不能携带旧应用会话继续请求。
- 60 秒内的访问与输入额度按库预留。缓存命中、直接搜索、RAG、工作流与导入都会检查各自适用的预算。查询计 RPM 和输入 TPM，导入计切片输入 TPM。排序、生成等供应商计费继续走项目账本。没有为未配置的库追溯历史额度。储存上限按活跃切片正文累计，1 MB 为 1,000,000 字节，另监测数据库实际大小。
- 技能名与摘要、正文按 CL100K_BASE 估算。证据节选只影响进入模型的文本，查询 API 和可见来源保留原文。MCP 按部署的登记服务别名分组，静态工具按配置名独立统计。不对结果未知的调用重发。仅在确认真实供给能力和上限后调整阈值。

## 复现本次 Docker 验证

1. 本机按 README 构建，使用独立 PostgreSQL 16 + pgvector 容器，在其内创建联调、构建和持续负载三个库。服务镜像按 [Dockerfile](Dockerfile) 由批准的 Java 21 JRE 摘要离线构建。构建上下文仅放 JAR、Dockerfile 与对应忽略文件。
2. 使用 Docker internal 网络，不开放外部端口。两个服务各 1.1 CPU、820 MiB、160 PID、UID/GID 65532、只读根、全部能力移除、禁止提权。/tmp 使用 72 MiB 临时空间。第一份启动时对空的持续负载库执行迁移，其他副本关闭 Flyway。检查实际用户、资源限制和重启次数。测试环境只在进程内注入短期测试变量，严禁使用生产密钥。
3. 每份服务在同一网络命名空间使用独立 Python 模型模拟器，监听回环 18194。用 deploy/test-resilience.json 仅允许测试回环服务。设置 cw.operator-project=line-a、4 个消费者、80 毫秒轮询。按 18186、18187 转发到两份服务的 8186。确保入口仅绑定测试机回环。
4. 设置 CW_TEST_URL=http://127.0.0.1:18186 和 CW_SOAK=isolated，运行 `python scripts/admission_soak.py 900 samples.json`。先检查所有断言、失败分母、重放与资源，再比较分位数。请勿与其他改写项目配置的脚本共用该库。
5. 启动最终交付镜像为第三副本并转发至 18188，仍关闭 Flyway。运行 `python scripts/admission_roll.py`。核对新 JS、探针、相同运行编号、调用计量和新请求。默认恢复旧副本接流。若用 --keep-drained 则需在上游撤流并确认在途清空后再关闭旧副本。在摘流并停旧后，将 CW_TEST_URL 改到 18187，执行 `python scripts/admission_ramp.py ramp.json`。验证结束只清理本次临时资源。
6. 本机双 JVM 使用不同于长压的数据库跑功能回归。先设置 README 中的模型和双副本测试环境。真实模型仅用于显式的 `python scripts/admission_live.py --live`。影子对照使用独立 OpenViking 临时租户，禁止用根凭据访问业务会话。参见 [租户管理](https://docs.openviking.ai/en/reference/api/admin) 和 [会话操作](https://docs.openviking.ai/en/reference/api/sessions)。

本次 Docker 验证未触及生产命名空间。外部网关 TLS、证书轮换、IAM 同步、镜像签名与漏洞扫描、基于实际业务量的多小时压测、独立主机恢复和正式值班流程均须另外验收。
