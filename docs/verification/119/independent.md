# 七域拆分独立复验（第一轮，批次 i）

本记录保存当时的发现。此后风控、工作流授权、独立复核和预留额度决策已移入归属域。请连同[最终七包复验](final-independent.md)和[业务实训](../../architecture/119-independence.html)阅读。

**七域核心功能、业务表权限和部署包静态 SQL 检查通过。** 核心流程仍依赖若干共享规则，范围见文末。首轮为 g，复验为清理重编后的 i。以下数字取自 i 批次。验收从代码、实际 JAR、数据库登录权限和独立发起的 API 请求取证。

## 独立联调

本机合成环境使用 Nginx 入口 `127.0.0.1:58900`、Nacos 注册发现和 PostgreSQL 隔离模式。客户端只访问该入口和回环 MCP 夹具，启用 `CW_FUNCTIONAL_ONLY=1`、`NO_PROXY=*`。使用独立进程和随机名称新建测试资源。按响应的 `X-Trace-ID` 和状态码与服务端 `tracei.jsonl` 对照，**646 次 HTTP 响应均有一条对应记录**。其中包含轮询和预期拒绝，不能当作 646 个独立场景。

| 脚本或场景 | 测试标识 | HTTP 数 | 实测结果 |
|---|---|---:|---|
| `configuration_check.py` | `cc032d6b0` | 49 | 新建模型、策略、应用并发布。历史预算、工具次数、必填项生效。非法输入未消耗尝试记录，同一幂等键可再用。 |
| `tool_approval_check.py` | `a0ea52321` | 57 | 草稿与审批规则冲突后无残留。拒绝自批、异项目审批和替换工单对象。双人审批后 5 次重复提交共用 1 个运行，只触发 1 次 MCP。另测自动、单审和双审，各调用 1 次。 |
| `access_check.py` | `9bd02a97d` | 123 | 角色、项目、文档、对象和委托缩权通过。45 个高分未授权候选未挤出允许文档。旋转密钥后旧 SSE 在 257 毫秒内关闭，原令牌与派生委托均失效。 |
| `retrieval_check.py` | `4703c0340` | 105 | 双知识库检索、重排、缓存、关键词降级、版本冲突和上传任务通过。删除文档后旧引用、运行与事件均不可读。注入异常按预期返回 2 次 502 和 2 次 503。 |
| `workflow_check.py` | `0e169a305` | 172 | 条件与并行分支、有序汇合、独立复核、重复批准和恢复、取消、超时、停用及模型回退通过。缺对象权限的管理员不能审批该工单。 |
| `quality_gate_check.py` | `c8d512d4e` | 108 | 4 次并发启动共用 1 个 LIVE 评测任务。未通过时发布与灰度均被拒绝，线上版本保持不变。换绑通过的套件后发布版本与评测版本一致。 |
| 独立令牌复核 | `post-afdb561e7` | 32 | 4 次成员管理请求和 28 次跨域身份检查。七域均按预期返回 200、401、200、401。 |

令牌复核为新建管理员依次访问 `/v1/me`、`/admin/agents`、`/v1/workflow-runs`、`/admin/models`、`/admin/knowledge-bases/jobs`、`/admin/tools`、`/admin/evaluations/jobs`。四轮依次使用原令牌、轮换后的旧令牌、新令牌、禁用后的新令牌。另按运行编号追踪后台任务，工具审批场景匹配 4 个执行任务与 4 次成功的 `tool.invoke`，检索场景匹配 2 次 `knowledge.search` 和 2 次 `model.generate`。

独立执行器跳过 `access_check.bench` 的计时循环和 `workflow_check` 末尾改写项目 TPM 的步骤，保留重复提交与并发状态冲突断言。没有压测、外部模型调用、写工单补偿、服务重启、任务恢复演练或浏览器验收。

## 构件缺口与复验

首轮 `isolation.py --strict` 与原 `artifacts.py` 都通过。展开 Model 的 `BOOT-INF/lib/reservation-1.0.0-SNAPSHOT.jar` 后，发现 `ReservationRecovery.class` 含 Runtime 表 `cw_run` 的查询。旧版按角色启用恢复任务，实际 Model 登录也没有读取该表的权限。本次确认的是打包边界遗漏，没有观察到越权读。

增强后的 `scripts/migration/artifacts.py` 在旧版退出 1，并报出上述依赖路径、类名、表名和所属域。它按 `ownership.tsv` 比对部署包及嵌套 JAR 中项目类的常量池，区分数据查询与 `has_table_privilege` 等目录检查。复验时，`Admission`、`ReservationRecovery` 和 Runtime 分支仅在 Runtime 构件，Model 分支及预算服务仅在 Model 构件。

| 域 | 业务 Java 文件 | TCC 顶层类型 | 有效权限对应的清单表 | JAR SHA-256 前 16 位 |
|---|---:|---:|---:|---|
| IAM | 53 | 0 | 21 | `48ba12b1026ee598` |
| Studio | 29 | 0 | 11 | `46748afc2b770685` |
| Runtime | 79 | 5 | 16 | `7ed19e5378839e7e` |
| Model | 14 | 4 | 5 | `da70a2e21e29da25` |
| Knowledge | 22 | 0 | 7 | `32fb552e528b9e69` |
| Tool | 26 | 0 | 7 | `7d54448c7c4d55de` |
| Evaluation | 76 | 0 | 15 | `6e5aa7e338735e62` |

复验命令均退出 0。24 项迁移测试包含 6 项新增构件测试，覆盖深层依赖、内部类、带引号的读写、权限探针和损坏的类文件。

```text
python -B scripts/migration/isolation.py --strict
python -B scripts/migration/artifacts.py
python -B -m unittest discover -s scripts/migration
```

## 实库权限

用 11 个应用登录分别连接本机控制库、在线库、Runtime 预留账本和 Model 预留账本。控制库按 6 个业务 schema 隔离。在线库有 Runtime 主登录和 Model、Knowledge 两个受限登录。两个账本各有独立登录。这里是四库内的域隔离，七个业务域并未各用一套独立数据库。

- 逐登录枚举 PostgreSQL 表级和任一列的有效权限，与清单双向核对。82 张业务表均有且仅有登记域持权。目录中的辅助表单独核对，未并入 82 张。在线库三个登录均可读激活标记 `cw_online_owner`，均无表级或列级写权限。
- 每对同库不同域选择一张对方业务表执行 `SELECT 1 … LIMIT 0`。控制库 30 次、在线库 6 次，均返回 SQLSTATE `42501`。11 个登录各尝试另外三个库，33 次跨库连接均以相同状态码拒绝。
- 四库均未见外部服务器、跨 schema 外键、超级用户应用登录或角色继承路径。在线库的两个提权函数处理事件归档与擦除，Runtime 可直接调用 `archive_event`，另一个由触发器调用。未见 Model 或 Knowledge 获得调用权限。

## 授权链与共享范围

`IdentityClient` 将外部凭据交给 IAM 的 `LocalIdentities`。受检 RPC 的 `Channel.serve` 验证动作、调用域、时效、签名及请求编号。业务操作用 `Subject.resolve` 复核身份，预览投影不能直接作为执行身份。Tool 从 Runtime 读取执行中任务，按发布版本和原始输入重建参数。`InvocationFence.beforeSend` 在发送前重新检查策略、授权对象和审批人，再消费许可。评测通过 Runtime 取证接口获取样本。

严格检查的共享实现计数为 0。该计数覆盖指定目录、组件类型和业务表 SQL。实物仍包含共享代码。七包都带 `business-types` 中的 `Actor.canCall/canReview`、`AgentSpec.check`、`FlowDefinition.authorize` 等规则，Runtime 和 Model 还共享预留账本的 `ReservationStore` 与基础分支。修改这些规则仍需考虑各包的版本兼容。常量池检查无法穷尽运行时拼接的 SQL，需保留实库权限检查。
