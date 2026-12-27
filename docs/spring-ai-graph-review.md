# Spring AI 1.1.5 企业 Agent 平台 · 三个本地项目的复用评审

**建议采用一套 Java 运行时。** 复用 lblog 的 Spring AI 模型接入和 Alibaba Graph 编排方式，移植 rerag 的证据判定流程，将 ragent 的多路召回做成可插拔检索模块。各生产线通过现有的[运行 API](agent-runtime.openapi.json)调用。保留员工应用中心，无需业务项目引入 Java 包。

## 1. 已核对的依赖

| 项目 | 本机项目声明 | 复用建议 |
| --- | --- | --- |
| [lblog-server](E:/workspace/java/lblog/lblog-server/pom.xml#L11) | JDK 21，Boot 3.5.7，Spring AI 1.1.5，Graph Core 1.1.2.2，MCP SDK 0.17.0 | 作为兼容性验证基线。打包文件中也有这组版本 |
| [rerag-app](E:/workspace/java/rerag/rerag-app/pom.xml#L5) | JDK 21，Boot 4.2.0，Spring AI 2.1.0，Graph Core 2.1.0.1 | 移植推理图、领域对象和契约测试。不要引入其整套 Boot 依赖 |
| [ragent](E:/workspace/java/ragent/pom.xml#L16) | JDK 17，Boot 4.1.0，AgentScope 2.0.2 | 吸收检索、任务治理与分层设计。平台不再并行维护第二种 Agent 运行时 |

新平台用 `org.springframework.ai:spring-ai-bom:1.1.5` 管理 Spring AI 依赖，单独指定 `com.alibaba.cloud.ai:spring-ai-alibaba-graph-core:1.1.2.2`。对照 [Spring AI 发行记录](https://github.com/spring-projects/spring-ai/releases/tag/v1.1.5) 和 [Graph 发行记录](https://github.com/alibaba/spring-ai-alibaba/releases/tag/v1.1.2.2)。此处版本取自本机验证环境，投产前还需按公司依赖策略检查补丁与支持周期。

## 2. 最值得先读的代码

### lblog 提供 Agent 的运行骨架

| 代码入口 | 借鉴什么 | 在平台里怎么改 |
| --- | --- | --- |
| [BlogChatGraphService L158](E:/workspace/java/lblog/lblog-server/src/main/java/com/yang/lblogserver/ai/agent/blog/graph/BlogChatGraphService.java#L158)、[BlogChatGraphServiceTest L91](E:/workspace/java/lblog/lblog-server/src/test/java/com/yang/lblogserver/ai/agent/blog/graph/BlogChatGraphServiceTest.java#L91) | 构造时编译，条件边决定是否并行生成标题和下一问，汇合后统一保存。测试覆盖失败、审批暂停和断流 | 按拓扑模板缓存编译图。每个 run 新建上下文。可选辅助任务失败不能覆盖已核验的主答案 |
| [AgentModelResolver L104](E:/workspace/java/lblog/lblog-server/src/main/java/com/yang/lblogserver/ai/provider/service/AgentModelResolver.java#L104)、[AgentChatClientFactory L130](E:/workspace/java/lblog/lblog-server/src/main/java/com/yang/lblogserver/ai/provider/service/AgentChatClientFactory.java#L130) | 把模型选择与 ChatClient 创建分开，按接入方式组装 Advisor | 去掉 resolver 第 219–229 行的固定类型和未知类型回落 BLOG。改用已发布模型引用和能力声明。工厂第 171–173 行超限清空整个缓存，平台改用有界逐项淘汰 |
| [ToolCatalog L38](E:/workspace/java/lblog/lblog-server/src/main/java/com/yang/lblogserver/ai/tool/ToolCatalog.java#L38)、[McpToolProvider L40](E:/workspace/java/lblog/lblog-server/src/main/java/com/yang/lblogserver/ai/mcp/tool/McpToolProvider.java#L40)、[McpToolCallback L58](E:/workspace/java/lblog/lblog-server/src/main/java/com/yang/lblogserver/ai/mcp/tool/McpToolCallback.java#L58) | 本地工具与当前请求动态工具合并。执行前重新检查服务、端点、工具定义和权限 | 去掉只支持 BLOG 的判断。动态工具按项目、发布版本、调用方和用户求交。工具撤权即时生效 |
| [StreamableHttpGateway L55](E:/workspace/java/lblog/lblog-server/src/main/java/com/yang/lblogserver/ai/mcp/client/StreamableHttpGateway.java#L55)、[ToolAccessService L62](E:/workspace/java/lblog/lblog-server/src/main/java/com/yang/lblogserver/ai/permission/service/ToolAccessService.java#L62) | 完整分页发现、调用超时、禁止重定向、工具变更审核、未知调用结果不盲目重试 | 由平台登记固定端点与凭证，按目标受众做身份委托。根据负载评估是否要按身份隔离连接 |
| [PermissionAwareToolCallingManager L126](E:/workspace/java/lblog/lblog-server/src/main/java/com/yang/lblogserver/ai/permission/PermissionAwareToolCallingManager.java#L126)、[PermissionAwareToolCallingManager L401](E:/workspace/java/lblog/lblog-server/src/main/java/com/yang/lblogserver/ai/permission/PermissionAwareToolCallingManager.java#L401) | 分开判断可见、可执行、需确认。[TaskApprovalService L39](E:/workspace/java/lblog/lblog-server/src/main/java/com/yang/lblogserver/ai/permission/service/TaskApprovalService.java#L39) 区分重复审批与冲突 | 第 138 行无角色会返回未过滤的工具定义。企业平台要求明确用户身份或服务身份，校验失败时不暴露敏感工具。首版先接只读工具 |
| [LoadSkillTool L45](E:/workspace/java/lblog/lblog-server/src/main/java/com/yang/lblogserver/ai/skill/LoadSkillTool.java#L45)、[SkillVisibilityPolicy L38](E:/workspace/java/lblog/lblog-server/src/main/java/com/yang/lblogserver/ai/permission/policy/SkillVisibilityPolicy.java#L38) | 按需加载 Skill，激活相关工具描述，减少无关上下文 | 该策略的 isExecutable 返回 true，只控制可见性。平台另做执行授权。激活范围包含项目、用户、Agent 版本和会话 |
| [AgentStreamTransport L7](E:/workspace/java/lblog/lblog-server/src/main/java/com/yang/lblogserver/ai/agent/transport/AgentStreamTransport.java#L7)、[TaskWindowStrategy L91](E:/workspace/java/lblog/lblog-server/src/main/java/com/yang/lblogserver/ai/memory/compression/TaskWindowStrategy.java#L91)、[AiPromptServiceImpl L130](E:/workspace/java/lblog/lblog-server/src/main/java/com/yang/lblogserver/ai/prompt/service/impl/AiPromptServiceImpl.java#L130) | 传输抽象、按任务成组裁剪历史、提示词变更记录 | SSE 订阅与任务生命周期解耦。提示词随版本发布，避免在线编辑改变在途任务 |

**有一个容易重复执行工具的设计点。** [AgentChatClientFactory L274](E:/workspace/java/lblog/lblog-server/src/main/java/com/yang/lblogserver/ai/provider/service/AgentChatClientFactory.java#L274) 已给博客链路挂载工具调用 Advisor。若让 Graph 显式选择、审批和执行工具，模型节点要使用由应用控制的工具调用方式，关闭重复的内部执行路径。也可以把完整工具循环封装为一个节点，由 Graph 只管外层阶段。企业平台建议选择前者，便于逐次计量、取消和审计。

### rerag 提供可核验的 RAG 主流程

1. [ReasoningGraph L65](E:/workspace/java/rerag/rerag-app/rerag-service/src/main/java/com/rerag/service/reasoning/ReasoningGraph.java#L65) 把分析、计划、检索、证据判断、生成、校验和收尾分开。[ReasoningGraph L188](E:/workspace/java/rerag/rerag-app/rerag-service/src/main/java/com/rerag/service/reasoning/ReasoningGraph.java#L188) 明确区分缺口、无法回答和冲突。只有存在可补查的缺口且没有阻断项才回到计划节点，最多两轮检索。
2. [RetrieveNode L32](E:/workspace/java/rerag/rerag-app/rerag-service/src/main/java/com/rerag/service/reasoning/RetrieveNode.java#L32) 每轮重建子问题到证据的映射。检索使用服务端授权空间、适用维度和时间，模型产生的计划不能扩大权限。[EvidenceBackendContract L37](E:/workspace/java/rerag/rerag-app/rerag-service/src/test/java/com/rerag/service/retrieval/EvidenceBackendContract.java#L37) 覆盖了先过滤再取候选、空授权、过期版本、乱序和撤回。更换检索后端时应继续跑同一份契约。
3. [VerifyNode L19](E:/workspace/java/rerag/rerag-app/rerag-service/src/main/java/com/rerag/service/reasoning/VerifyNode.java#L19) 与 [AnswerVerifier L272](E:/workspace/java/rerag/rerag-app/rerag-service/src/main/java/com/rerag/service/reasoning/AnswerVerifier.java#L272) 将草稿、模型声明的引用和允许引用的证据分开。通用层检查引用归属、版本和证据充分性，金额、单位、课程配置等规则按场景做插件。校验通过仅说明已实现的规则通过，不能证明每句话都正确。
4. [IngestService L144](E:/workspace/java/rerag/rerag-app/rerag-service/src/main/java/com/rerag/service/ingest/IngestService.java#L144) 处理同版本重放、版本冲突、旧片段撤回和缓存世代更新。[CacheKey L102](E:/workspace/java/rerag/rerag-app/rerag-service/src/main/java/com/rerag/service/cache/CacheKey.java#L102) 将授权空间、维度、时间和知识版本纳入缓存键。新平台还需包含项目、环境、应用版本、有效权限摘要。涉及实时工单或个人数据的答案默认不跨用户缓存。
5. [Python 解析接口](E:/workspace/java/rerag/rerag-parser/app/main.py#L45) 已将普通文档与 PDF 分开。可保留这一边界，统一回传块、章节、页码和原文锚点，Java 管理任务、授权、索引和发布。

### ragent 提供检索和运行治理的扩展点

- [MultiChannelRetrievalEngine L134](E:/workspace/java/ragent/rag/src/main/java/com/nageoffer/ai/ragent/rag/core/retrieval/MultiChannelRetrievalEngine.java#L134) 按启用状态并发执行 [SearchChannel L32](E:/workspace/java/ragent/rag/src/main/java/com/nageoffer/ai/ragent/rag/core/retrieval/channel/SearchChannel.java#L32)，再按 [SearchResultPostProcessor L37](E:/workspace/java/ragent/rag/src/main/java/com/nageoffer/ai/ragent/rag/core/retrieval/postprocessor/SearchResultPostProcessor.java#L37) 的顺序处理。[DeduplicationPostProcessor L46](E:/workspace/java/ragent/rag/src/main/java/com/nageoffer/ai/ragent/rag/core/retrieval/postprocessor/DeduplicationPostProcessor.java#L46) → [FusionPostProcessor L71](E:/workspace/java/ragent/rag/src/main/java/com/nageoffer/ai/ragent/rag/core/retrieval/postprocessor/FusionPostProcessor.java#L71) → [RerankPostProcessor L60](E:/workspace/java/ragent/rag/src/main/java/com/nageoffer/ai/ragent/rag/core/retrieval/postprocessor/RerankPostProcessor.java#L60) → [EvidenceGatePostProcessor L66](E:/workspace/java/ragent/rag/src/main/java/com/nageoffer/ai/ragent/rag/core/retrieval/postprocessor/EvidenceGatePostProcessor.java#L66)，即去重、按名次融合、重排、证据相关性过滤。首批实现向量通道，按实际问题集决定是否开启关键词通道与重排。
- [RetrievalBudget L34](E:/workspace/java/ragent/rag/src/main/java/com/nageoffer/ai/ragent/rag/core/retrieval/RetrievalBudget.java#L34) 将每路召回数量、重排候选上限、最终上下文条数拆开配置。[KnowledgeSearchFacade L63](E:/workspace/java/ragent/rag/src/main/java/com/nageoffer/ai/ragent/rag/service/KnowledgeSearchFacade.java#L63) 将检索提供给 Agent。平台建议先返回结构化证据，再分别生成工具文本、检索 API 和引用卡片。
- [IngestionEngine L109](E:/workspace/java/ragent/rag/src/main/java/com/nageoffer/ai/ragent/ingestion/engine/IngestionEngine.java#L109) 可借鉴节点注册、成环校验和失败状态。[StreamTaskManager L105](E:/workspace/java/ragent/framework/src/main/java/com/nageoffer/ai/ragent/framework/web/StreamTaskManager.java#L105) 值得参考分布式取消与归属检查。[RoutingLLMService L95](E:/workspace/java/ragent/infra-ai/src/main/java/com/nageoffer/ai/ragent/infra/chat/RoutingLLMService.java#L95) 可借鉴首包前探测备用模型。已输出答案或已执行有副作用的工具后，禁止静默重跑整轮。
- **不能原样沿用的回退策略**。[RetrievalScopeResolver L52](E:/workspace/java/ragent/rag/src/main/java/com/nageoffer/ai/ragent/rag/core/retrieval/channel/RetrievalScopeResolver.java#L52) 在意图不明确或绑定失效时回到全局活跃集合。新平台先计算“项目可用库 ∩ Agent 已绑定库 ∩ 调用人授权库”，意图路由只能在这个集合内收窄，空集不得全局回退。
- **故障和无结果分开**。[MultiChannelRetrievalEngine L164](E:/workspace/java/ragent/rag/src/main/java/com/nageoffer/ai/ragent/rag/core/retrieval/MultiChannelRetrievalEngine.java#L164) 将通道异常转为空结果，第 233 行允许跳过异常的后处理器。平台可降级可选重排，但不能跳过授权和强制证据校验。所有通道失败返回检索不可用，正常零命中才返回无证据。第 244 行说明等待超时并未取消底层请求，还要给客户端配置超时与并发上限。

三个项目的建议均以设计复用为主。若直接引入源文件，应核对内部复用许可，保留来源和适用的声明。ragent 根目录有 [Apache 2.0 许可证](E:/workspace/java/ragent/LICENSE)。

## 3. 发布配置与运行图

**控制台只暴露模板与参数。** 初期由 Java 定义受控拓扑，发布时验证配置并生成不可变版本。管理后台保存的图选择与业务请求分离，业务前端沿用原来的 `agentKey`。这一次讨论的 Graph 是流程编排，和知识图谱检索是两种独立能力。

| 入口 | 主流程 | 使用场景 |
| --- | --- | --- |
| 检索 API | 授权 → 检索 → 过滤 → 返回证据 | 业务方自行展示资料，不需要生成回答 |
| 标准问答图 | 授权 → 检索 → 证据门槛 → 生成 → 引用核验 → 收尾 | 手册、FAQ，少一次额外模型判断就少一次延迟 |
| 严格问答图 | 分析 → 计划 → 检索 → 判断 → 生成 → 核验 → 收尾 | 规则跨章节、需要时效和准确数字，最多补查一次 |
| 工具 Agent 图 | 解析版本 → 装配 Skill 和工具 → 模型决策 → 授权执行 → 回到决策 → 收尾 | 工单、订单等实时业务。需要资料时复用同一个检索服务 |

**以 A 线工单助手为例。** 先查工单退回原因，基于原因检索授权手册，再对下一步建议做引用核验。工具返回的工单事实与手册条款分别记录来源。缺少工单权限不能从历史消息还原工单内容。必须先查工单的业务要求写入模板条件边，不能只依赖 Skill 文本。

以下为[平台方案](agent-platform-plan.md)中管理端配置的节选，数值用于演示。图运行上限归入 `execution`，三段检索预算归入 `retrieval.budget`。业务检索 API 的 `topK` 仍只描述返回条数。

```json
{
  "execution": {
    "template": "tool-agent-v1",
    "toolLoopOwner": "graph",
    "maxModelCalls": 6,
    "maxToolCalls": 4,
    "deadlineSeconds": 45
  },
  "retrieval": {
    "mode": "as_tool",
    "knowledgeBaseRefs": ["line-a.handbook"],
    "indexPolicy": "active",
    "channels": ["vector", "keyword"],
    "budget": { "recallBudget": 40, "candidateLimit": 20, "contextTopK": 5 },
    "evidencePolicy": "strict",
    "maxRetrievalRounds": 2,
    "requireCitations": true
  }
}
```

**运行时约束**

- 按图模板和拓扑版本缓存 `CompiledGraph`。节点无请求级可变字段。启动一次 run 时绑定 `releaseId`、资源版本、时限和调用预算，计算有效权限。跨节点状态只放可序列化数据或受控 ID，客户端、令牌、线程池和 SSE 连接不进图状态。
- 计划、证据判断、重写以及主模型都消耗同一轮总预算。检索服务只负责查证据。已由外层编排完成拆问时，跳过第二次拆问。严格模式下先发送步骤事件，核验通过后发送答案，避免不合格草稿先被用户看到。
- `runId` 用于任务、事件、取消和恢复，`conversationId` 用于多轮上下文。两份本地图都显式不使用默认内存检查点。SSE 重连依靠持久化事件和最终快照。进程故障后续跑还需可持久化检查点或业务步骤记录，以及独立的工具调用幂等机制。
- 首版只开放只读工具。未来的审批需要增加等待状态、审批接口、超时和恢复语义。当前的 7 个业务接口不包含这些操作，不要把等待审批记录为成功完成。

## 4. 迁移实测

以 JDK 21.0.8 和 lblog 的本机测试依赖作为隔离类路径。用 javac 编译选定的 rerag 源文件与 JUnit 测试，在独立目录里分组运行。未修改三个项目。未运行完整的 Maven 构建、真实模型、数据库、MCP 远端、RAG 实际召回质量或生产负载测试。

| 测试范围 | 结果 | 说明 |
| --- | --- | --- |
| lblog 现有 BlogChatGraphServiceTest | 10 / 10 | 用本机既有编译产物重新执行 |
| rerag 首次移植，原图和原始断言 | 26 / 40 | 图 API 基线 1/1，验收 25/38，状态隔离 0/1 |
| 相同 40 个用例，指定状态序列化器 | 40 / 40 | 保留测试断言，修改临时图构造器 |
| rerag 的扩展用例 | 216 / 216 | 含 12 个模拟 ChatModel 联测，以及生成、核验、冲突和作用域用例 |
| 新增并发观察用例 | 1 / 1 | 8 个工作线程复用一张图，32 个模拟授权空间，比较候选、可引用证据和最终引用。仅验证图内状态隔离 |

**版本差异一，嵌套类型在图状态复制时丢失。** 在 1.1.2.2 的默认序列化路径上复现了 `ReasoningResult.citations()` 元素从 `EvidenceHit` 变成 Map 的现象。图可以编译，取出嵌套结果时却不满足类型约定。即便没有启用断点存储也需要验证。将 [ReasoningGraph L65](E:/workspace/java/rerag/rerag-app/rerag-service/src/main/java/com/rerag/service/reasoning/ReasoningGraph.java#L65) 的构造改为以下形式后，原 40 例全部通过。

```java
new StateGraph("rerag-reasoning",
        ReasoningStateKeys::strategies,
        new ReasoningStateSerializer())
```

[独立适配样例](examples/ReasoningStateSerializer.java) 为证据集合、按子问题分组的 Map、请求范围、子问题、最终结果声明具体类型，显式枚举四种 Assessment。它依赖 rerag 的领域类型，只用来验证当前图。新增状态键或类型时必须维护映射，样例的大小上限也需要按生产负载重新评估。新平台若用精简图状态，仅传片段 ID 和结果 ID，可以避免将大量原文反复复制。

**版本差异二，模拟模型方法名不同。** [StubChatModel L30](E:/workspace/java/rerag/rerag-app/rerag-service/src/test/java/com/rerag/service/reasoning/testsupport/StubChatModel.java#L30) 第 30、52 行的 `getOptions()` 在 Spring AI 1.1.5 的 `ChatModel` 上需要改为 `getDefaultOptions()`。仅调整测试替身的临时副本，未替换生产模型实现，未改动原断言。

**结果口径。** 适配后运行了 256 个 rerag 原有用例和 10 个 lblog 用例，合计 266 个。此前的 40 个基线对照不重复计数，新增并发用例单列。ragent 此次仅检查源码，未运行其工程测试。

## 5. 建议的第一条实施路径

1. 锁定依赖，先让固定问答图和模拟模型通过构建，建立状态往返、空授权、证据冲突、断流和取消的持续测试。
2. 提取 `KnowledgeSearchService`，统一给独立检索、标准问答、严格问答和 Agent 工具使用。用同一套契约验证内存与 PostgreSQL 检索实现，确保先鉴权再取前 K 条。
3. 用 A 线只读工单接口完成工具图。用 B 线另一套凭证、知识库和工单号验证模板复用。撤权后测试历史会话、引用和重连事件。
4. 在真实模型、MCP、向量库与企业登录环境完成联调。用产线脱敏问题集验证额外检索和重排是否改善召回、回答准确度和引用正确性，再决定默认开启哪些步骤。
