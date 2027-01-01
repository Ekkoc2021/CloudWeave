# 七域最终构件独立联调（批次 k）与预演复验（批次 l）

**六组功能脚本、七域令牌轮换和附加的权限预演均通过。** 批次 k 独立发起的 665 次 HTTP 请求各有一个唯一的 `X-Trace-ID`，在 `tracek.jsonl` 中均恰好匹配一条状态码相同的 HTTP 记录。批次 k 发现的 `runtime.previewText` 采集缺口已在批次 l 用相同七包复验，另计 7 次只读请求。

## 批次 k 实测结果

七个 HTTP 服务与七个 Triple 监听端口就绪后，从本机网关 `127.0.0.1:58900` 进入。所有模型、文档、工单对象与成员均为本机合成数据。客户端另访问本机 MCP 夹具的控制与计数端点。每组使用新建的资源标识，附加预演复用本轮双审应用与成员。下表仅计算网关响应，含轮询、重复提交和预期拒绝，合计 492 次 2xx、169 次 4xx 和 4 次预期的 5xx。

| 场景 | 标识 | HTTP 数 | 验收结果 |
|---|---|---:|---|
| `configuration_check.py` | `4c5c5ee47` | 49 | 历史字符预算和工具次数限制生效。非法必填项未产生模型尝试记录，同一幂等键可用于修正后的请求。 |
| `tool_approval_check.py` | `0dd931e82` | 57 | 策略冲突后草稿未残留，拒绝自批、跨项目审批和替换对象。双审通过后 5 次并发提交共用一个运行，MCP 只调用一次。另测自动、单审和双审，各调用一次。 |
| `access_check.py` | `a5ca9f757` | 123 | 验证角色、项目、文档、对象和委托范围。检索先过滤 45 个未授权片段。轮换后旧 SSE 关闭，原令牌与派生委托均失效。 |
| `retrieval_check.py` | `6f5ae7cd2` | 110 | 多库检索、重排、缓存、降级及上传冲突通过。删除文档后旧引用、运行和事件不可读。重排拒绝与协议错误各返回一次 502，重排与向量服务不可用各返回一次 503。 |
| `workflow_check.py` | `5b7a8037c` | 167 | 条件路由、并行汇合、审批与恢复冲突、取消、过期和停用生效。缺少工单对象权限的管理员无法查看待审项或批准，有权者可批准。模型回退轨迹依次为两次 `MODEL_SERVER` 和一次 `OK`。 |
| `quality_gate_check.py` | `19aca411d` | 120 | 4 次并发启动只产生一个 LIVE 评测任务。失败套件拦截发布与灰度，线上版本未变。重新绑定并通过后，发布版本与评测版本一致。 |
| 独立令牌轮换 | `post-751a6bb14` | 32 | 4 次成员管理与 28 次分域访问。各域在原令牌、轮换后旧令牌、新令牌、禁用后新令牌四种状态下均依次返回 200、401、200、401。 |
| Studio 权限预演 | `0dd931e82` | 7 | 越权和跨项目分别返回 403、404，成员与草稿版本过期各返回一次 409。合法对象要求双审且须有所有者参与，缺少或更换对象均拒绝。合法预演未回显样本文本或工单号。 |

令牌检查按 IAM、Studio、Runtime、Model、Knowledge、Tool、Evaluation 的顺序访问 `/v1/me`、`/admin/agents`、`/v1/workflow-runs`、`/admin/models`、`/admin/knowledge-bases/jobs`、`/admin/tools`、`/admin/evaluations/jobs`。14 次 401 在鉴权阶段结束，服务端路由标签为 `unmapped`。逐次按客户端发起顺序与追踪编号核验域名及状态码，成功响应另核验了路由模板。

## 跨域调用与计量

- 从配置、审批、权限、检索四组的请求追踪提取运行编号，分别关联 7、4、8、2 个后台任务，共 21 个不同的执行追踪。每个任务各观察到一次成功的 `model.prepare`、`model.ready` 和 `model.release`。计量相关的 `model.reserve` 与 `model.settle` 分别成功 34 次，每个任务内次数均相等。这项核对只覆盖能直接关联的任务，未据此推断账本金额、事务异常恢复或所有后台任务的结果。
- 工具审批的 4 个任务均各有 3 次成功的 `runtime.executing` 和 1 次成功的 `tool.invoke`，与合成夹具累计 4 次调用相符。工作流 HTTP 追踪中有 9 次成功的 `runtime.validateFlow`、9 次成功的 `runtime.flowAccess`，以及 7 次成功和 2 次拒绝的 `studio.reviewObjects`。
- 3 次返回判定结果的预演均可关联 `runtime.guard` 与 `tool.inspect`，关联追踪中未见模型预留、模型生成、检索或工具执行。

### 批次 k 的追踪缺口

启动时，`deploy/domains/local/trace_sink.py` 的 `ACTIONS` 缺少 `runtime.previewText`。停机时 `launchk.log` 记录采集器保存 40,582 条、丢弃 12 条，实际追踪文件行数与保存数一致。整批 `rpck.json` 记录 12 次成功的 `studio -> runtime / runtime.previewText`，而 `tracek.jsonl` 中该动作共 0 条。两份记录的差额与丢弃数吻合。该汇总包含同批次其他客户端，不能据此把 12 次调用逐一归到本轮预演。

### 批次 l 只读复验

补齐采集白名单后，复用批次 k 的双审应用与成员，仅向 `POST /admin/agents/{key}/access-preview` 提交相同的 7 个样本。七包 SHA-256 与下表逐一相符。7 个新追踪编号在 `tracel.jsonl` 各匹配一条 Studio HTTP 记录，状态码均与客户端一致。

| 样本 | HTTP | 预演结果 | 直接关联的 RPC |
|---|---:|---|---|
| 权限不足、跨项目、草稿版本过期、成员版本过期 | 403、404、409、409 | 提前拒绝 | 均未进入 `runtime.previewText` 或 `tool.inspect` |
| 授权对象 | 200 | `REVIEW`，双人复核且含所有者 | `runtime.previewText`、`tool.inspect` 各一次 |
| 未填对象 | 200 | `DENY`，`OBJECT_INPUT` | 同上 |
| 替换对象 | 200 | `DENY`，`OBJECT_DENIED` | 同上 |

3 次 `runtime.previewText` 与 3 次 `tool.inspect` 均返回 200，每条 RPC 的 `parent` 都等于对应 Studio HTTP 记录的 `spanId`。7 条请求追踪中未见模型预留、模型生成、检索或工具执行。本次验证了修复后的采集行为，批次 k 的原始追踪保持不变。

## 构件与边界

以下指纹在批次 k 就绪后、发起独立请求前读取，文件为 `services/<域>/target/<域>-1.0.0-SNAPSHOT.jar`。

| 域 | SHA-256 |
|---|---|
| IAM | `f31033bd5f1307303f49481430c5ebc0ff1a50252fa77fbc056f136674f2a9f6` |
| Studio | `6eeffba10e2d9ec175a58b2d505553c2bb0f3df1aa57c82d5c2ea6091d40937a` |
| Runtime | `cdeb2e534f4aa55d54a6c855ae5ff94b75d4dd694475b9931b7d9e040847fcbe` |
| Model | `b88f45cb5feabd371636f87fdf45c2fbb08144618bff836dc12e93aace9905d1` |
| Knowledge | `ab88e19834f89932609306fc46fa1cd263559df35ad6c7294ae8b7e1edf837c6` |
| Tool | `5706559f046aec9b7439659679d310ea9e981905e8bf89e0f9af2605068e81a2` |
| Evaluation | `7b35bfe370927bdc13d7789f9207d1b3db26ea0ae28ccc015ec3fd535c6e5380` |

执行器启用 `CW_FUNCTIONAL_ONLY=1`，排除身份与审批计时循环，并在工作流回退断言后结束，未改写项目 TPM。仅保留幂等、版本和状态竞争所需的并发请求。本轮未进行压测、外部 API 调用、真实工单读写、数据库权限复查、服务重启或故障恢复演练。
