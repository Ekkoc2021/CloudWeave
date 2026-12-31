# CloudWeave

生产线共用的 Agent 与知识问答平台。管理员配置并发布，员工打开应用，业务后端通过 HTTP 和 SSE 调用。当前版本用于受控联调。

- **系统设计中心**　离线打开[从一张专线工单读懂系统](docs/design.html)，按章节对照 Java、SQL、练习和面试反例。下载完整仓库后使用源码链接。设计中心不随应用对外发布。[表结构与 ER 图](docs/design.html#database/lab) · [接口索引](docs/design.html#api/lab) · [专线交付实操](docs/design.html#carrier) · [参考目录](docs/design.html#crosswalk/lab) · [自测与独立复验](docs/design-review.md)
- **接口与二次开发**　[218 项操作索引](docs/design.html#api/lab) · [新增 111 项管理 OpenAPI](docs/management.openapi.json) · [七个可编译运行的扩展实战](labs/85-extensions/README.md) · [HTTP 和构建验收记录](docs/design-review.md#stage85)。实战通过独立副本运行，默认服务行为不变。
- **第一次接触 Agent**　打开[Java 开发者学习门户](docs/learn.html)，选择离线推演、预览查单或首次部署。建议先跑 7 天路线，再练[面试追问](docs/interview.html)。本地双击 HTML 可离线使用。服务启用学习页后，从登录页进入或访问 `/learn/learn.html`。
- **面试四轮盲答**　打开[运营商实训](docs/interview.html#defense)，先提交原答，再按新条件追问。交卷后再读[两场访谈与网页实训复验](docs/verification/interview-defense.html)。
- **学习成果验收**　[7 天查单、30 天发布、45 天答辩](docs/outcomes.html)。先做 A 卷，跟着错项回课，再做 B 卷。支持自评、同伴复核和本地导出。[模拟学习记录与审查](docs/verification/learning-outcomes-review.txt)。
- **实机通关**　打开[学习门户](docs/learn.html)，选择路线，展开“实机通关”。从空项目创建助手、跨账号审批，再做脱敏回放。完成后可核对[四次独立实操与回归记录](docs/verification/learning-practice.html)。
- **统一待办**　[跨班审批、通知与离职回收](docs/operations-lab.html)涵盖值班交接、催办、升级、外部消息网关、SCIM 子集与面试实训。
- **政企专线实训**　用[账号密码登录、分权与独立审批](docs/telecom-identity.html)走完开通、查单、复核、执行、撤权，再对照原 API 和开源项目。
- **部署者和管理员**　先看[首次安装与身份实训](docs/identity-lab.html)，再看[租户与项目授权](docs/identity-workspaces.html)和[企业单点登录](docs/identity-federation.html)。[部署检查](deploy/production/runbook.md) · [联调与复核](docs/verification/identity-review.txt)。
- **想马上动手**　在隔离项目用配置管理账号点「生成专线演示草稿」，核对模型和授权后再决定是否发布。也可选「分步配置」自行绑定知识库、工具与审批。演示草稿只做信息梳理。发布后发送消息会消耗模型配额。
- [Agent 学习与面试手册](docs/guide.html) 可离线阅读。按 [八个单元和 22 个主线章节](docs/guide.html#roadmap) 从一张工单学到模拟上线。章号保留用于查阅。
- [生产线接入与自动化质量保障实训](docs/quality-center.html) 从区域授权、候选回归走到 SSE 续读，含 [方案对比](docs/quality-center.html#perf)、[一小时结果](docs/quality-center.html#load) 和 [复现与审查记录](docs/verification/quality-review.txt)。
- [没有密钥也能做的实验](docs/guide.html#dryRun) · [断线推演](docs/guide.html#packet) · [跟着运行号读源码](docs/guide.html#traceMap) · [技术选型与取舍](docs/guide.html#decisions) · [慢请求复盘](docs/guide.html#incidentStory) · [闭卷答辩](docs/guide.html#oralExam) · [学习手册审查记录](docs/verification/guide-review.txt)
- [逐步推演一次工具调用](docs/guide.html#loop) · [架构与设计模式](docs/guide.html#patterns) · [动手实验](docs/guide.html#lab) · [两分钟介绍](docs/guide.html#pitch) · [77 道面试题与追问](docs/guide.html#interview)
- [模型中心](docs/guide.html#models) · [Agent 能力组合与完整草稿](docs/guide.html#compose) · [容错策略中心](docs/guide.html#resilience) · [四方案实测](docs/guide.html#measure)
- [应用 20 个顶层字段与三份基础草稿](docs/guide.html#configuration) · [22 种降级与容错场景](docs/guide.html#failure) · [118 项参考配置对照，可筛选和导出](docs/guide.html#matrix)
- [运行 API](docs/agent-runtime.openapi.json) · [第 25–30 阶段路线与容量、成本试算](docs/plan.md#从零到模拟上线) · [分阶段验证](docs/verification/)
- [目标架构](docs/agent-platform-plan.md) · [参考项目评审](docs/spring-ai-graph-review.md)。两篇是前期设计，已交付范围见学习手册。

## 快速配置与生产整改

[平台回归与联调报告](docs/verification/platform-regression.html) · 真实模型工单、断流恢复、用例清单、短时压测和上线前待验证项。

打开「Agent 工作台」，输入职责或选模板。远程工具在「MCP 与 Skill」登记，另一位所有者复核后可选。项目所有者在编辑器配置调用策略。保存策略会立即影响该应用的线上版本。发布后从应用卡片进入独立页面或查看接口契约。受控查询须由另一个身份在「审批中心 → 调用待审」复核，申请人随后在原页面确认执行。

[整改计划](docs/remediation-plan.md) · [01 发布与台账](docs/remediation-1.html) · [02 工具审批](docs/remediation-2.html) · [03 专线查单实训](docs/remediation-3.html) · [04 上线与性能](docs/remediation-4.html) · [部署与回退](deploy/production/runbook.md#生产整改-v31v33)

## 第 31–54 阶段 · Agent 评测中心

**首次使用**　[从三题回放走到上线核验](docs/evaluation-start.html) · [22 篇参考资料与 39 项基线审查](docs/evaluation-review.html) · [40 个面试场景与追问](docs/evaluation-scenarios.html) · [整体回归记录](docs/verification/evaluation-review.txt)

**查单长尾实训**　[从一次计费锁等待到整条队列变慢](docs/billing-tail.html) · [上线与面试追问](docs/billing-tail.html#interview) · [自测、复现与审查](docs/verification/billing-tail-review.txt)

**查单故障复盘**　[15 次失败与 65 分钟复验](docs/telecom-cases.html#transport) · [从连接复用到计费锁的面试追问](docs/evaluation-business.html#transport) · [自测与审查](docs/verification/transport-review.txt)

**运营商业务实训**　[从宽带催修、专线合同到网络故障升级](docs/telecom-cases.html) · [面试白板与追问](docs/telecom-cases.html#interview) · [复现实验与审查](docs/verification/telecom-review.txt)

**从一张工单讲到上线**　[面试实战与技术决策](docs/evaluation-business.html) · [52 题集隔离与裁判校准](docs/evaluation-52.html) · [53 单因素选型](docs/evaluation-53.html) · [54 质量告警、压测与模拟发布](docs/evaluation-54.html) · [告警与月报接口](docs/evaluation-alerts.openapi.json)

**深入评测**　[19 项缺口及验收顺序](docs/evaluation-roadmap.html) · [48 独立盲标](docs/evaluation-48.html) · [49 语义事实核验](docs/evaluation-49.html) · [50 难题归因](docs/evaluation-50.html) · [51 跨会话记忆自动评测](docs/evaluation-51.html) · [补充接口](docs/evaluation-deep.openapi.json)

在线题集可选分项裁判，独立观察指令遵循、角色一致、清晰度和回答相关性。四项门槛可以提高，分项与综合分都要逐题有证据。只填写获准共享的判断标准，原单分协议继续可用。

登录管理员账号，打开「评测中心」。第一次可以选择「载入合成示例」，保存新版本后依次提交合成基线 A 与同题复测 B。两轮回放无需外部模型。切换在线执行会使用发布应用和真实资源额度。

| 学习顺序 | 实验与文档 | 自测和审查 |
|---|---|---|
| 31 先定义答对的标准 | [题集、轨迹和独立裁判](docs/evaluation-31.html) | [27 项单元测试](docs/verification/31-lab.txt) |
| 32 均分提升后为什么仍可能返工 | [诊断、按题对比与门禁](docs/evaluation-32.html) | [三种方案](docs/verification/32-lab.txt) · [72 个计时](docs/verification/32-benchmark.json) |
| 33 如何评估已发布的助手 | [工作台、运行恢复和流水线](docs/evaluation-33.html) | [联调与审查](docs/verification/33-lab.txt) · [合成观测](docs/verification/33-observations.json) |
| 34 评测外部应用 | [HTTP 与兼容对话采集](docs/evaluation-34.html) | [并发对照与审查](docs/verification/34-lab.txt) · [外部真实 API](docs/verification/34-external.json) |
| 35 验证行为证据 | [记忆、MCP 十项指标](docs/evaluation-35.html) | [自测审查](docs/verification/35-lab.txt) · [导入样例](docs/verification/35-example.json) |
| 36 跨批查找劣化 | [决策图与趋势](docs/evaluation-36.html) | [自测及性能](docs/verification/36-lab.txt) |
| 37 防止高估候选 | [合成变体、校准和留出](docs/evaluation-37.html) | [自测及性能](docs/verification/37-lab.txt) |
| 38 比较真实模型方案 | [任务、Token、裁判概率](docs/evaluation-38.html) | [复现和审查](docs/verification/38-lab.txt) · [九批读数](docs/verification/38-balanced.json) |
| 39 稳定性与来源 | [学习与推演](docs/evaluation-39.html) | [自测和审查](docs/verification/39-lab.txt) |
| 40 工单终态 | [学习与推演](docs/evaluation-40.html) | [自测和审查](docs/verification/40-lab.txt) |
| 41 多轮模拟 | [学习与推演](docs/evaluation-41.html) | [自测和审查](docs/verification/41-lab.txt) |
| 42 Graph 交接 | [学习与推演](docs/evaluation-42.html) | [自测和审查](docs/verification/42-lab.txt) |
| 43 外部 OTLP | [学习与推演](docs/evaluation-43.html) | [自测和审查](docs/verification/43-lab.txt) |
| 44 持续评测 | [学习与推演](docs/evaluation-44.html) | [自测和审查](docs/verification/44-lab.txt) |
| 45 候选与留出 | [学习与推演](docs/evaluation-45.html) | [自测和审查](docs/verification/45-lab.txt) |
| 46 图文语音 | [学习与推演](docs/evaluation-46.html) | [自测和审查](docs/verification/46-lab.txt) |
| 47 准入与压测 | [学习与推演](docs/evaluation-47.html) | [自测和审查](docs/verification/47-lab.txt) |
| 48 独立人工盲标 | [学习与推演](docs/evaluation-48.html) | [自测和审查](docs/verification/48-lab.txt) |
| 49 语义事实核验 | [学习与推演](docs/evaluation-49.html) | [自测和审查](docs/verification/49-lab.txt) |
| 50 难题归因 | [学习与推演](docs/evaluation-50.html) | [自测和审查](docs/verification/50-lab.txt) |
| 51 跨会话记忆 | [学习与推演](docs/evaluation-51.html) | [自测和审查](docs/verification/51-lab.txt) |
| 52 题集隔离与校准 | [学习与推演](docs/evaluation-52.html) | [自测和审查](docs/verification/52-lab.txt) |
| 53 候选对照与选型 | [学习与推演](docs/evaluation-53.html) | [自测和审查](docs/verification/53-lab.txt) |
| 54 告警、灰度与压测 | [学习与推演](docs/evaluation-54.html) | [自测和审查](docs/verification/54-lab.txt) |

专项评测支持 9 个分析项。在页面选择样例，添加本人批次或预先脱敏的证据。持续评测默认关闭，需另一位项目负责人批准。准入检查使用实际在线批次、原评审和定时复测证据，确认通过后仍需人工执行发布。

[第 38 阶段历史审查](docs/evaluation-audit.html) 可按来源、状态与关键字检索。评测非平台 Agent 时，在“发起评测”选择“外部 Agent”，下载无标答清单。业务侧按[操作课](docs/evaluation-34.html)运行 [Python 采集器](scripts/evaluation_external.py) 后将采集结果导回同一题集。采集会产生业务调用，平台将其计作外部回放，不作为 LIVE 放量依据。

[17 个管理操作与数据契约](docs/evaluation.openapi.json) · [参考资料取舍](docs/plan.md#评测中心) · [部署、对账与回退](deploy/production/runbook.md#评测中心) · [对照评审](scripts/evaluation_gate.py) · [加强准入检查](scripts/evaluation_admission.py) · [管理接口实测](docs/verification/47-pressure.json)

原评测报告限当前项目和创建者的授权身份。告警复核人仅接触授权的脱敏摘要。文件回放会提交到当前部署的数据库，仅限本机处理的数据不要导入远程实例。问题均为合成数据。第 34、38、39、41、45、46、52–54 等阶段另有真实模型返回，效果分数和费用不能外推至生产。

## 第 25–30 阶段 · 从零到模拟上线

[从一个需求走到发布评审](docs/guide.html#launch30) · [交付判定与剩余风险](docs/verification/30-lab.txt) · [启动、观测与回退](deploy/production/runbook.md)

| 学习问题 | 学习与演练 | 自测与审查 |
|---|---|---|
| 25 能承接多少业务、怎样估算预算 | [容量计算器](docs/guide.html#launch25) | [998 次限流和容量样本](docs/verification/25-lab.txt) |
| 26 调优如何避免误判 | [连接与 SQL](docs/guide.html#launch26) | [对照实验](docs/verification/26-lab.txt) |
| 27 如何证明服务真的可用 | [应用与代理](docs/guide.html#launch27) | [部署证据](docs/verification/27-lab.txt) |
| 28 如何验证没有越权执行 | [模拟业务验收](docs/guide.html#launch28) | [两类业务](docs/verification/28-lab.txt) |
| 29 故障时怎样保住服务和数据 | [灰度与恢复](docs/guide.html#launch29) | [故障演练](docs/verification/29-lab.txt) |
| 30 是否满足放量要求 | [评审练习](docs/guide.html#launch30) | [最终回测](docs/verification/30-capacity.json) |

离线运行 `python scripts/go_live_report.py`、`python scripts/go_live_test.py`、`python scripts/transport_compare.py`。单机合成演练通过，保留早期过载与重启后波动。尚未在真实生产线放量。

## 第 24 阶段 · 极端尾延迟与经验质量

- 工作台的「经验学习与预热」可设置样本数、调用数、独立题量、正确率和复核人数。正反例各至少两道。模型只预测工具路径，禁止实际调用。复核按成员去重，发布前重验票权。原有未发布候选也要通过新门槛。
- 业务方使用 `POST /v1/runs/{runId}/feedback` 报告本人任务的问题。其他管理成员可在工作台处置，确认后隔离来源并核对已发布技能版本。[业务与管理 API](docs/agent-runtime.openapi.json) · [合成题单](scripts/fixtures/quality24.json)
- 常规计费默认在数据库内单语句预留或结算。可按部署切换事务模式。升级前阅读[发布顺序与回退](deploy/production/runbook.md)。[面试推演和可交互图表](docs/guide.html#qualityLab) · [118 项](docs/guide.html#matrix)
- [自测与复现](docs/verification/24-tests.txt) · [审查报告](docs/verification/24-review.txt) · [三种计费模式](docs/verification/24-performance.json) · [两组传输对照与断连注入](docs/verification/24-transport.json) · [首次长测与失败](docs/verification/24-incident.json) · [复测](docs/verification/24-saturation.json)。离线核对使用 `python scripts/phase24_report.py`。
- 性能仍限受控试点。复测 60 分钟 48,537 次零失败。对比第 23 阶段，最差分钟 P99 从 4776 降至 2797 ms，整小时 P99 从 1466 升至 1786 ms。每秒成功数降至 13.48，应用每次成功的 CPU 升至 42.33 ms。保留全部冷启动与主机繁忙样本。

## 第 23 阶段 · 性能与 Agent 经验学习

- 由「配置与发布 → 经验学习与预热」启用成功任务路径聚合，设置最低样本数和业务调用数。发布后生成待审候选，按第 24 阶段规则评测和复核。所有者发布独立技能后还需绑定应用。学习仅发生在配置层。
- 语义路由可设候选每批 1–16 条，管理员可预热已发布的条件技能。组合技能可精简重复说明。业务助手页按库打开原文摘要。个人记忆可限制单一偏好并隔离错误来源。
- 「资源与运营 → 慢任务」可查看同一任务的排队、执行、连接、计费和进程 GC 信号。[部署开关与回退](deploy/production/runbook.md) · [面试推演](docs/guide.html#experienceLab) · [118 项现状](docs/guide.html#matrix)
- [自测与复现](docs/verification/23-tests.txt) · [审查与局限](docs/verification/23-review.txt) · [同包三组对照](docs/verification/23-performance.json) · [最终包长压](docs/verification/23-saturation.json)。离线核对使用 `python scripts/learning_report.py`。

## 第 22 阶段 · 语义路由、异步子任务与联合授权

- [学习与面试推演](docs/guide.html#intelligenceLab) · [118 项矩阵](docs/guide.html#matrix) · [自测](docs/verification/22-tests.txt) · [审查](docs/verification/22-review.txt) · [方案比较](docs/verification/22-performance.json) · [一小时长压](docs/verification/22-saturation.json) · [配置与回退](deploy/production/runbook.md)
- 在「配置与发布 → 语义检索」为条件技能和工具分别指定关键词、向量或混合模式。开启向量或混合工具发现后可选最多 32 个工具，每次检索最多返回 6 个。预检不访问模型，发布后调试会实际计量。
- 在工具列表勾选 `delegate_agent`，选择同项目已发布的子应用，锁定当前版本并指定可传递的字段。监听 `agent.dispatched` 获取 `childRunId`，再查询子任务终态。需要等待汇聚时用工作流。
- 企业工具可通过部署设置 `cw.enterprise.joints` 要求客户、地区数组等授权。登记后由另一位所有者复核，成员按具体对象授权。支持受限的本地引用链、兼容对象 allOf 和 GET 重复查询键。保持只读。
- 运行 `python scripts/intelligence_report.py` 离线核对两种背景负载下的方案比较、60 个长压窗口、JVM 采样及 SQL 汇总。测试只使用合成资料和模型替身，真实业务准入另行验证。

## 第 21 阶段 · Agent 配置工作台与企业工具接入

- [面试推演](docs/guide.html#studioLab) · [118 项映射](docs/guide.html#matrix) · [自测](docs/verification/21-tests.txt) · [审查](docs/verification/21-review.txt) · [五组对照](docs/verification/21-performance.json) · [部署与回退](deploy/production/runbook.md)
- 在「配置与发布」定义业务参数、结构化回答和用户消息模板，按常驻或关键词绑定最多六个技能。先用样例预检。发布后调试会真实调用工具、占用额度，并按当前身份展示执行记录。
- 接入企业只读查询时，先由部署人员限定操作与授权对象。在「MCP 与 Skill → HTTP 工具中心」手动登记或导入本地 OpenAPI 文件。由另一位项目所有者审核后，才可绑定到应用。
- 调用方通过 `GET /v1/agents/{agentKey}/contract` 获取已发布契约。业务输入保持字符串映射，数组和对象传 JSON 文本。需要结构化回答时，完整校验通过才发送回答内容。
- 执行 `python scripts/studio_report.py` 可离线复算 150 次工作台对照与 24 次旧协议对照。部署示例和验证均使用合成数据。

## 第 20 阶段 · 准入与滚动配额、实体证据

- [面试推演](docs/guide.html#windowLab) · [自测记录](docs/verification/20-tests.txt) · [审查与决策](docs/verification/20-review.txt) · [灰度与回退](deploy/production/runbook.md)
- 资源治理页可核对近一分钟分桶。项目所有者可发布明细、双读或整秒汇总策略。缺省继承部署设置，保留旧策略行为。管理员可查看差异，不能越权修改。
- 检索策略页支持配置门店、套餐等业务实体及别名，能按触发词要求问题指明实体。启用前先验证多实体问答、未知名称、正文歧义及拒答损失。
- 已打包后执行 `python scripts/entity_eval.py` 和 `python scripts/phase20_report.py`，离线核对合成题、分桶、锁等待、六组对照和 50 分钟长压记录。

## 第 19 阶段 · 请求成本与证据判断

- [面试推演与回放](docs/guide.html#evidenceLab) · [自测与复现](docs/verification/19-tests.txt) · [专项审查](docs/verification/19-review.txt) · [开关和回退](deploy/production/runbook.md)
- [Java 17 调用方示例](integrations/traffic/README.md) 提供进程内在途上限、排队截止时间和无突发的发送预算，支持复用 JDK HttpClient。
- 检索策略可以要求正文满足标识、同义词组、主题范围和词项覆盖。旧版本默认关闭。新版本先在试点助手核对无答案误取和漏召回，再按生产线推广。
- JDK 21 打包后执行 `python scripts/evidence_eval.py`，直接运行 Java 证据校验器。执行 `python scripts/transport_report.py` 和 `python scripts/saturation_report.py` 可离线核算性能记录。三项均不需要模型或工单凭据。

## 第 18 阶段 · 受控试点

- [生产线试点与盲评](docs/guide.html#pilotLab) · [验证记录](docs/verification/18-tests.txt) · [审查与回退](docs/verification/18-review.txt)
- 先用合成数据运行 `python scripts/blind_check.py`。本机应用中心提供盲评包导入、断点保存和评分导出。正式问题、候选和标注仅存放在本机受控目录，禁止提交。
- 个人记忆模板可设 `personal.reviewDays`。未复核即停止使用，复核不延长保留期。[只读工单试点](deploy/production/tickets.md) 默认关闭，独立于派单写操作。
- 升级前安排 V17 / V18 迁移窗口。滚动限额 `CW_QUOTA_WINDOW` 默认 DIRECT。先在隔离环境校验 VERIFY，确认收益和一致性后再试 SECOND。不同模式均维护秒汇总。

## 本地启动

需要 JDK 21、Maven 3.9、PostgreSQL 16 和 pgvector。页面随服务端打包，启动无需 Node.js 或 Python。

1. 注入 `CW_DB_PASSWORD`、模型密钥 `CW_CHAT_KEY`、`CW_EMBED_KEY`。首次安装为 `CW_SETUP_TOKEN` 生成独立的 32–192 位随机值，仅限字母、数字或 `._~-`。启用验证器还需固定的 `CW_MFA_KEY`，使用 Base64 编码的随机 32 字节。保存到机密管理系统。已部署项目可保留 `CW_ADMIN_TOKEN` 等原有身份，未初始化时若只有旧身份，仍可从令牌入口使用原项目。
2. 在项目根目录启动本地依赖。若有现成数据库可跳过 Compose，设置 `CW_DB_URL` 和 `CW_DB_USER`。需提供可执行迁移的空库和 vector 扩展。开发容器使用持久卷，首次创建的密码要保留。
3. 在根目录依次执行以下命令。

```sh
docker compose -f deploy/compose.yaml up -d --wait
mvn -f server/pom.xml package
java -jar server/target/cloudweave-server-0.1.0-SNAPSHOT.jar
```

打开 [本机应用中心](http://127.0.0.1:8186/)，用初始化凭据创建首位平台超级管理员，随后用账号密码登录。进入「租户与项目」新建租户和项目，从「我的项目」进入工作台。已有项目可以直接用原项目令牌。选「配置与发布」，填写标识 `assistant`、名称和系统指令，保存并发布。独立页在 `/apps/assistant`，同样要求令牌。知识问答需先导入知识库。关闭程序后可执行 `docker compose -f deploy/compose.yaml down`，保留数据卷。

| 配置 | 默认或含义 |
| --- | --- |
| CW_BIND / CW_PORT | 127.0.0.1 / 8186 |
| CW_DB_URL / CW_DB_USER | jdbc:postgresql://127.0.0.1:55479/cloudweave / cloudweave |
| CW_SETUP_TOKEN | 仅限初始化一次，与项目凭据分开。成功后从部署环境移除 |
| CW_MFA_KEY / CW_IDENTITY_MFA_REQUIRED | 验证器密钥加密与是否强制绑定，默认不强制 |
| CW_IDENTITY_SESSION_HOURS / CW_IDENTITY_MAX_ATTEMPTS | 会话小时数 1–24，默认 8。单一身份每 5 分钟最多尝试 3–50 次，默认 10 |
| CW_ADMIN_TOKEN / CW_SECOND_TOKEN | line-a 和 line-b 各自的所有者，仅配置的身份生效 |
| CW_USER_TOKEN | line-a 成员，默认授权应用 assistant、知识库 manual |
| CW_ALLOWED_AGENTS / CW_ALLOWED_KBS | 上述成员的授权清单，逗号分隔 |
| CW_CHAT_URL / CW_MODEL | https://api.deepseek.com / deepseek-v4-flash |
| CW_EMBED_URL / CW_EMBED_MODEL | https://dashscope.aliyuncs.com/compatible-mode / qwen3.7-text-embedding，1024 维 |

模型地址不含末尾 /v1。部署参数见 [application.yml](server/src/main/resources/application.yml)。要替换演示身份，按项目配置完整 cw.clients 列表。共享服务令牌不能区分终端员工。请为个人建立独立映射，业务后端可申请最小范围的临时委托。使用外部模型前确认数据可出域。Compose 仅用于开发。

## 第 08 阶段 · 访问权限

1. 先在所属项目发布应用、入库文档、登记只读工具。所有者打开「访问权限」，按成员选择角色、启用状态、并发、应用、文档与工具对象。授权示例和角色表见[单文件手册第 20 节](docs/guide.html#tenancy)。
2. API 密钥成员保存后单独签发密钥。明文只返回一次，过期、停用或轮换后不能再用。保存任何变更都会更换授权范围，旧密钥、派生委托和历史入口同时失效。旧部署身份保留整库授权，普通部署令牌只允许本地日期工具，远程工单改用独立成员授权。部署客户端不能以 `m.` 或 `d.` 开头，令牌保留 `cw8_` 前缀供平台签发使用。
3. 企业令牌使用部署属性 `cw.enterprise.issuer`、`cw.enterprise.audience`、`cw.enterprise.public-key`，可通过 Spring 外部配置或 SPRING_APPLICATION_JSON 注入。公钥使用 X.509 SubjectPublicKeyInfo PEM。三项都留空时关闭此方式，缺项启动失败。成员页选择企业访问令牌，绑定 client_id、sub。受信签发方须控制 project、client_id、sub，不能由员工自行填写。服务端校验 RS256 签名、签发者、受众及 exp，通过 project + client_id + sub 查询已启用成员。登录页可填入访问令牌，也可通过 Authorization Bearer 传入。未提供企业登录重定向与在线注销通知。
4. 已获委托资格的开发者或使用者可在页面或 `POST /v1/delegations` 选择一个应用与授权子集。委托只在本平台生效，最多 900 秒。业务系统仍负责校验工单真实归属。所有者可在页面查阅授权变更并撤销委托。

在隔离数据库中执行 Flyway V6。测试环境按下文加载 test-resilience.json、模型与 MCP 模拟服务，先运行 `python scripts/access_check.py` 生成合成资源，再运行 `node scripts/access_ui_check.cjs`。脚本不适用于生产库。详见[验证与审查](docs/verification/08-access.txt)。

## 第 09 阶段 · MCP 与 Skill

运维将受信 HTTP 连接放入 `cw.mcp.servers[]`。每项包含 `project`、`alias`、`endpoint`、`allowedTools` 和可选的 `bearer`。别名以小写字母开头，仅小写字母和数字，最多 20 位。只允许 HTTPS 或本机 127.0.0.1 测试地址。凭证从部署环境注入。旧的 `cw.mcp.tools[]` 继续生效。示例见 [隔离实验配置](deploy/test-resilience.json)，禁止在生产启用此配置。

1. 所有者在「访问权限」开通一个独立 ADMIN。该管理员在「MCP 与 Skill」选择连接、发现工具、提交用途、边界、示例、输出上限及是否允许重连。仅支持明确只读、非破坏性、禁止多余参数的单个必填字符串对象。
2. 使用不同成员标识的 OWNER 复核连接、工具和业务归属后批准。工具标识为连接别名加下划线和远程名，例如 `desk_lookup_ticket`。审批绑定当前远程定义。驳回、注销永久封存别名，需重新接入时用新的受信别名。不要将真实凭证或用户数据写入说明。
3. 发布独立 Skill，指定允许的应用、工具、指令和加载方式。应用编辑器绑定 `skillRef`（例如 `repair@1`），与原来的内联 `skill` 互斥。勾选工具并声明 `workOrderId`。按需加载、搜索和查工单各计一次，三步至少需要 3 次工具额度。
4. 所有者为成员授予应用及对象，如 `desk_lookup_ticket/WO-21`。发布应用、授予成员权限和工具准入审批是三件独立的事。注销后旧版本停止提供服务，历史读取也会被拦截。

第 09 阶段使用 Flyway V7。测试只在独立临时库执行。按下方 05–07 实验启动两个模拟服务并注入测试配置，再运行 `python scripts/capability_check.py` 和 `node scripts/capability_ui_check.cjs`。另有消耗真实聊天额度的 `python scripts/capability_live_check.py`。测试会封存部分合成别名，重复大量运行请使用新实验库。参见[单文件面试手册](docs/guide.html#capabilities)、[自测与审查](docs/verification/09-capabilities.txt)。

## 第 10 阶段 · 资料与检索

1. 先备份数据库并验证 Flyway V8。管理员在「知识库」粘贴文本，或用文件任务预览并提交 UTF-8 TXT、MD 或文本 PDF。每次一份，最多 1 MiB、32 页、16,000 个 UTF-16 单元、100 段。任务默认每实例串行，10 分钟截止，失败后检查原因再提交。只有受信管理员应上传资料。
2. 保存检索策略，例如 `service@1`。分别测试字词、向量、混合、混合加重排。跨库最多 1 个主库与 4 个附加库。非字词模式要求同一嵌入模型和版本。模型中心控制嵌入，页面控制召回与重排参数。重排会向百炼发送问题、已授权候选标题和原文，部署方先确认可外发范围，用受控密钥注入 `CW_RERANK_KEY`，用逗号分隔的项目名注入 `CW_RERANK_PROJECTS`。默认关闭。请勿在生产配置测试端口。
3. 在应用的「配置与发布」选择知识库和检索策略版本，发布后验证实际回答。独立查询可向 `POST /v1/knowledge-bases/{name}/search` 提交 `{"query":"挂失怎么办","topK":3,"retrievalRef":"service@1"}`。不传版本时使用默认单库混合。重排故障回退由检索策略管理，应用的向量故障回退由容错策略管理。删除文档会清除全部片段版本并阻断直接引用这些片段的历史回放。
4. [检索与面试练习](docs/guide.html#retrievalLab)可离线切换 20 道原题。[自测与审查](docs/verification/10-retrieval.txt)包含可复跑条件、对照指标和限制。[原始结果](docs/verification/10-samples.json)只包含合成资料与测试结果。所有测试使用隔离库，真实评测会消耗外部模型额度。

## 第 11 阶段 · 上下文与记忆

1. 先验证 Flyway V9。管理员打开「记忆模板」，选择完整问答窗口或结构化压缩。设置历史 token 预算与三级水位、回看轮数和天数、偏好和摘要额度、目标提醒间隔。回看天数只控制可见历史，不定时删除 SQL 数据。
2. 在「配置与发布」选择 CHAT 或 COMPOSED，打开历史并绑定模板，例如 `handover@1`。保留轮数 ≤ 应用历史轮数 ≤ 模板回看轮数。历史字符上限仍生效。未绑定模板的旧应用继续使用按完整问答裁剪的 SQL 窗口。
3. 在用户消息中分行标注「目标：」「决策：」「进度：」「资源：」「下一步：」「偏好：」。把原因与决策写在同一行。用新值更正，用「偏好：清除」移除摘要字段。最近问答仍可能出现旧值。需要彻底清除此发布版本的会话内容时使用对话页的删除按钮。
4. 查看 `GET /v1/runs/{runId}/context`。用 `DELETE /v1/conversations/{conversationId}/memory?releaseId={releaseId}` 主动清除，仅限原授权身份。删除问答、来源和事件，保留运行元数据、幂等占位及审计。待确认的远端删除数见 pendingCleanup。企业合规擦除还需处理供应商、日志和备份。
5. 影子对照默认关闭。仅在批准外发历史问答与摘要的隔离项目设置 `CW_VIKING_URL`、`CW_VIKING_KEY`、`CW_VIKING_PROJECTS`。一组配置仅允许一个项目，根地址仅接受 HTTPS 或 127.0.0.1 回环 HTTP。使用独立数据访问身份，禁止根密钥。要求服务明确返回 auto_commit_policy=null。先用合成资料验证 [OpenViking 会话 API](https://docs.openviking.ai/en/reference/api/sessions)。影子写入不会提交长期归档，远端结果不会进入模型。换租户或地址前清空待删任务。
6. 复跑请使用 [第 11 阶段自测与审查](docs/verification/11-memory.txt) 的隔离配置。独立测试库与联调实例不能共享任务队列。参见 [单页手册第 23 节](docs/guide.html#memoryLab)、[合成对照](docs/verification/11-samples.json)和[真实模型样本](docs/verification/11-live.json)。

## 第 12 阶段 · 资源与运营

1. 先执行 Flyway 至 V11。所有副本必须共用同一 PostgreSQL 并配置一致的 `cw.cluster-limit`（默认 256）、`cw.project-limit`（默认 12）和模型允许列表。`cw.workers` 仅约束单实例任务执行，默认 6。升级期间避免新旧计量逻辑混跑。
2. 所有者打开「资源与运营」，设置项目限额、费率、循环保护和报警阈值。管理员可查阅、核算和导出，无发布权限。沿用现有身份，不接受业务请求指定项目、价格或预算。规则对所有版本生效，旧智能体无需重新发布。QPS / RPM 统计成功接纳的运行与直接检索，含热缓存检索。建库、探测、向量与重排消耗推理额度。
3. 先录入供应商别名与完整模型名，定价按元 / 百万 Token。API 使用整数纳元 / Token，例如页面 1.2 元对应 1200。重排键为 `rerank/qwen3.7-text-rerank`。日限额按分，UTC 日归属，0 表示关闭金额拦截。未定价调用此时金额记为零并告警。启用日限额后缺价拒绝。请在计费日开始前配置，历史不自动重算。模型费率只用于内部估算。
4. 查询 `GET /admin/governance` 与 `GET /admin/governance/versions`。仅所有者可用 `PUT /admin/governance` 提交 expectedRevision、enabled=true 和完整 config。按旧版载入后保存为新版本。每次调用重新检查 TPM 和金额，在途预留保持原始费率。步骤保护在 Worker 领取时读取。静默阈值在提交时固化。
5. 使用 `GET /admin/governance/overview?minutes=5`（5、15 或 60 分钟）、`GET /admin/governance/statement?day=2026-12-27` 和 `GET /admin/governance/metrics`。指标为需管理员身份的 Prometheus 文本，聚合采用 5 分钟窗口，不含项目和用户标签，采集目标应外加项目标识。需在外部配置抓取及通知。明细与计数器差额只检验内部账本。
6. 用户可通过 `GET /v1/runs/{runId}/trace` 或对话页「查看运行链路」定位步骤。入口 429 应退避。已接纳的任务在终态区分 TPM_LIMIT、COST_LIMIT、PRICE_MISSING、FAILURE_LIMIT、IDLE_TIMEOUT、LOW_OUTPUT、LOW_PROGRESS。每日费用和 Token 预留会因估算误差产生偏差，缺失回执不自动退款。
7. [第 24 节面试与预算练习](docs/guide.html#opsLab) · [复现与审查](docs/verification/12-governance.txt) · [双副本记录](docs/verification/12-samples.json) · [两路真实用量](docs/verification/12-live.json)

## 第 13 阶段 · 工作流

1. 先在测试库迁移至 V12，所有副本使用相同的数据库和权限配置。旧 Worker 不检查工作流状态，滚动升级时先停旧消费者，再启用工作流。调度线程池 `CW_SCHEDULERS` 默认 4，流程推进和定时扫描间隔分别由 `cw.flow-poll-ms`、`cw.schedule-poll-ms` 控制，默认 200、1500 毫秒。设 `cw.worker-enabled=false` 的实例不消费任务。
2. 发布两个测试应用，确认有足够并发位。管理员打开「工作流 → 画布设计 → 专线会审示例」，填流程标识，为两个并行分支和默认路径分别选择应用。点击出口再点目标连线，拖动标题移动，也可在属性表选择出口。发布固定应用版本。历史图可载入另发新版，届时重新锁定应用。停用会阻断全部版本和活动流程。
3. 运行者需要全部子应用的权限，单应用委托不能启动流程。输入“专线告警”试并行，输入“套餐查询”试默认出口。等待时换同项目另一名符合角色、工单权限的审批人打开「待我审批」。通过后回到发起人账号，在「执行记录」恢复。确认发起人的实际身份，避免多人共用管理令牌。
4. 业务前端先 `GET /v1/workflows`，再向 `POST /v1/workflows/{key}/runs?revision=1` 提交 `{"message":"专线告警","inputs":{}}`，携带 Bearer 和 `Idempotency-Key`。使用响应中的 id 查询 `GET /v1/workflow-runs/{id}`。提交决定时携带最新 epoch。409 应先刷新。详见 [运行接口](docs/agent-runtime.openapi.json)。不要在浏览器包内放管理令牌。
5. 定时入口仅限负责人。按 UTC 配六段 Cron，秒字段固定为 0。输入持久存储，只放适合定时使用的业务数据，不填凭证。变更流程版本后重新绑定调度。停用调度会清除调度输入，已创建的流程需单独取消。清除终态流程会擦除内容，保留幂等占位、审计和计量。
6. [第 25 节案例和面试题](docs/guide.html#workflowLab) · [复现、自测与审查](docs/verification/13-workflows.txt) · [五组对照样本](docs/verification/13-samples.json)

## 第 14 阶段 · 生产治理

1. 先迁移至 V13。升级窗口停止旧版消费者，核对新旧工作流读取兼容性。业务库、测试库与恢复库须物理或逻辑隔离。
2. 进入「生产治理」。项目负责人可配输入长度、覆盖指令信号处理、禁用词和工具、外置阈值、节选长度、保留期和审批窗口。管理者可从已发布应用的新草稿发起灰度。选「保存草稿」，不要直接全量发布。工作流始终使用锁定的应用版本。
3. 专用工具箱默认关闭，启用前按 [部署与恢复手册](deploy/production/runbook.md) 登记项目端点。内置 isolate_unique 和 isolate_counts 处理本轮文本，分别用于按行去重与统计。成员授权示例为 `isolate_unique/line-check`。原有 MCP 仍只接受受控的远程只读调用。
4. 画布选择审批节点，可绑定限时报告或停用一项明确版本的调度。导出授权为 `export_report/工作流标识`。停用调度需管理员发起、独立负责人批准。受控操作必须填审批意见，不允许模型直接触发。
5. 副本摘流仅向部署指定的运维项目负责人开放。先在测试环境直连目标实例演练，检查就绪、存活、在途记录与其他副本承接情况。
6. [第 26 节面试推演](docs/guide.html#productionLab) · [验证与审查](docs/verification/14-production.txt) · [30 个样本](docs/verification/14-samples.json)

## 第 15 阶段 · 全平台生产准入

1. 先执行 V14 迁移，停止不识别新规则的旧消费者。用项目 OWNER 打开「生产治理 → 生产准入」，可设置各库查询与导入预算、技能名称和正文 Token、长证据阈值、MCP 服务熔断、团队及可信入口路由。
2. 默认保留显式应用入口。新入口 `POST /v1/gateway/runs` 复用 Bearer 和 Idempotency-Key，空路由拒绝请求。相同身份和键的重试查找原任务，禁止客户端指定团队和成员。规则只选应用，成员仍需具备目标应用、文档和工具权限。
3. 首次上线先看 [配置与部署](deploy/production/admission.md) 和 [自测及准入报告](docs/verification/15-admission.txt)。本轮通过受控环境验收，正式变更须结合生产线授权、真实流量、数据保护及跨机恢复验证。
4. [54 项差距与决策](docs/plan.md) · [第 27 节面试推演](docs/guide.html#launchLab) · [连续负载明细](docs/verification/15-soak.json) · [阶梯负载](docs/verification/15-ramp.json)

## 配置顺序

1. 运维登记模型线路。默认的 `chat`、`embed` 来自上表。其他线路由部署端配置 `cw.inference.backends[]` 下的 `project`、`alias`、`kind`、`url`、`key`、`allowedModels`，按项目授权。真实凭证通过部署环境注入。不要开启测试用的回环 HTTP。
2. 管理员在「模型中心」选择服务、模型和能力，保存版本并按需发起计费探测。知识库首次导入时绑定向量版本。切换向量模型请新建索引。
3. 在「容错策略」选择可恢复错误、尝试次数、退避、熔断、冷却、备用版本及向量异常时的字词检索开关。没有独立备用线路时留空备用。切勿用同一服务的两个别名伪装冗余。
4. 在「配置与发布」选择「自由组合」，按需启用历史、知识、工具、必调清单和 Skill，绑定对话模型与策略版本并发布。旧应用仍可用原有三模板。修改模型或策略会生成新版本，需重新绑定并发布。停用会阻断该标识所有历史版本的后续解析。
5. 用独立应用页验证，复制 runId 到「容错策略」看尝试明细。业务后端只调用运行 API，不需引入平台 JAR。管理令牌仅用于管理端。

应用可用 `limits.historyChars` 设置历史字符上限（1–12000），用 `limits.toolCalls` 设置每轮工具额度（1–4，包含 load_skill）。省略时保留原有上限。模型凭证未配置时禁止发布。业务前端从 `GET /v1/agents` 读取 `requiredInputs`，在提交运行前收集这些必填字段。校验失败返回 400，未创建运行，补齐后可重用原幂等键。详见[配置与架构复审](docs/verification/07-configuration-review.txt)。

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

### 05–07 组合及容错实验

仅在隔离环境使用 [综合测试配置](deploy/test-resilience.json)。该文件已经包含模拟 MCP 的登记。将整个文件作为服务端环境变量 `SPRING_APPLICATION_JSON`，取代单独的测试登记后启动服务。例如在 PowerShell 中执行以下命令，保留上文的环境变量。

```powershell
$env:SPRING_APPLICATION_JSON = Get-Content -Raw -Encoding utf8 deploy/test-resilience.json
java -jar server/target/cloudweave-server-0.1.0-SNAPSHOT.jar
```

在两个独立终端运行 `python scripts/mcp_fixture.py` 和 `python scripts/model_fixture.py`。主机上的 18193 和 18194 仅供回环模拟。第三个终端需有 CW_ADMIN_TOKEN、CW_SECOND_TOKEN、CW_USER_TOKEN。先验证故障和页面，再停止其他测试流量运行四方案对照。

```sh
python scripts/configuration_check.py
python scripts/resilience_check.py
node scripts/centers_check.cjs
python scripts/compare_policies.py result.json
node scripts/guide_check.cjs
```

configuration_check 使用模拟模型，额外的缺凭证用例只在默认对话密钥留空时执行。centers_check 会调用真实对话与向量服务，需给服务端注入真实密钥。故障与性能脚本只选择模拟模型。浏览器检查使用可解析的 playwright 模块和本机 Chrome，guide_check 仅检查离线手册。结束后关闭测试进程并清除本次的测试配置，切勿沿用模拟身份、服务或测试数据。结果见 [容错自测和审查](docs/verification/07-resilience.txt) 与 [对照样本](docs/verification/07-performance.json)。

## 服务边界

`server` 是 Spring Boot 模块化单体。catalog 管发布，identity 处理成员、企业令牌、委托和对象授权，runtime 负责单次执行，workflow 负责图编排、审批、检查点及调度，knowledge 负责索引和检索，tool 对接授权工具，context 提供记忆接口，model 隔离模型适配，registry 管版本化资源，resilience 管策略、熔断及尝试记录。web 提供原生页面。发布配置保存在 PostgreSQL，模型端点和 MCP 登记按部署配置。OpenViking 仅提供显式启用的临时会话影子对照。

对外部署前核对 [手册中的上线清单](docs/guide.html#review)。企业身份源与工单归属尚待实接。仅支持明确列出的平台内审批动作。未提供远程写工具、任意脚本执行、全部历史自动清理或跨机容灾保证。

## 第 16 阶段 · 企业业务闭环

1. 先在演练库备份和验证 V15，更新所有运行、调度和管理副本后才启用新授权。旧节点无法执行单次绑定，混跑期间禁止签发单任务委托。回滚前关闭入口、撤销所有此类委托、核对未结工单，保留发件箱和审计。
2. 进入「业务助手」从专线、资费、值班交接或项目模板创建新草稿。复核模型、知识库与工具，发布后单独授予成员权限。在「访问权限」勾选单任务，锁定当前发布版本。在「记忆模板」可选窗口外词项或混合检索。在「业务助手」按库配置热区。
3. 派单默认不可用。配置部署端点并完成[工单联调与回退](deploy/production/tickets.md)后，才可在负责人审批节点绑定派发。审批完成后到台账确认下游回执。
4. [业务接口](docs/agent-runtime.openapi.json) · [面试案例](docs/guide.html#businessLab) · [审查与复测](docs/verification/16-business.txt) · [对比样本](docs/verification/16-samples.json)

## 第 17 阶段 · 性能治理与跨会话记忆

- [面试手册第 29 节](docs/guide.html#scaleLab) · [配置和性能审查](docs/verification/17-review.txt) · [自测与复现](docs/verification/17-tests.txt) · [独立工单服务与企业适配](integrations/orders/README.md)
- 数据库升级至 V16，全部读取节点升级完毕后，再逐个应用启用跨会话记忆。模板的 personal 默认为空。选窗口或结构化模式，设置每人容量、每次取回条数、期限、预算、最低匹配词数和偏好开关。绑定并发布后，具名成员可在聊天页确认、同名更正或移除自己的原话。原始资料撤回或记忆到期会影响依赖它的回答。请先完成数据保留与模型外发评审。
- [38 条 API 路径](docs/agent-runtime.openapi.json) 涵盖个人记忆、工单操作记录与实例运行指标。共享部署令牌和短期委托无权读写个人记忆。跨会话情景按词项匹配。同会话历史混合检索的词项和向量门槛分别生效。
- 部署属性 `cw.worker-wake` 默认开启。`cw.events.notify-enabled` 默认关闭，启用需每实例独占一个 PostgreSQL 会话。保留轮询。限定 `cw.operator-project` 的 OWNER 查看实例指标。读取 [交错样本](docs/verification/17-performance.json)、[900 秒长稳](docs/verification/17-endurance.json) 和 [三轮检索评测](docs/verification/17-retrieval.json) 时，请区分模拟吞吐、合成排序与真实向量效果。
