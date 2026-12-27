# 独立工单服务与企业适配

这个服务用 Python 3 标准库和独立 SQLite 数据库演练真实 HTTP 边界。进程、连接和持久化均独立于 CloudWeave。它只绑定本机回环地址，一个实例只演练一个项目，不能对外提供多租户服务。工单和令牌均用测试数据。

## 启动

先在受控环境把随机令牌注入 `CW_ORDER_TOKEN`，取 32 至 192 个字母、数字或 `._~-`。给服务专用账号授予数据目录的独占读写权限，数据文件及 WAL 位于同一持久化卷。不要把文件、密钥或真实用户数据放入源码仓库。

```sh
python orders.py --database /path/to/private/orders.db --port 18191
```

平台部署配置的 `cw.tickets.destinations` 是含 `project`、`url`、`token` 的列表。每项目一个独立目的地，本机测试地址为 `http://127.0.0.1:18191/tickets`。密钥应从部署密钥源注入。两个 JVM 应指向同一个工单实例。手工启动默认空库，只接受已存在的单据，不开放 HTTP 建单和模拟接单接口。

## 原子性与契约

每个请求均携带 Bearer 身份。动作号为平台生成的小写标准 UUID，派单与撤销共用原动作号。原版本是审批时版本，所有回执都回显原版本。请求体最多 1024 字节，示例为 `{"ticket":"WO-EXAMPLE","version":7}`。只允许正整数版本。

| 请求 | 幂等键 | 业务约束 |
| --- | --- | --- |
| POST /tickets/{id} | 原动作号 | OPEN 且版本 7 才写入 DISPATCHED，版本加一 |
| GET /tickets/{id} | 无需 | 只读回执，未查到返回 404。履约结果仍未知 |
| POST /tickets/{id}/undo | 原动作号追加 `:undo` | 仅当仍为原动作派发、DISPATCHED、版本恰为 8 才撤回，版本加一 |

成功查证返回 HTTP 200 与 `id, ticket, version, status`。APPLIED 表示派单已生效，REJECTED 表示明确拒绝派单，COMPENSATED 表示已撤回。UNDO_REJECTED 表示无法安全撤销，平台进入 MANUAL，人工复核只会发 GET。已接单后需通过业务方授权的新流程处理。状态接口读不到、回执不一致、非 200 或丢包都不能直接判定失败并重发写请求。重复动作必须保持对象和版本一致，否则返回 409。

SQLite 的 BEGIN IMMEDIATE 串行化写操作，WAL 与 synchronous=FULL 保障同一事务中工单、动作、操作日志一起提交。唯一键保证重复提交返回已知回执，事务提交后才回包。平台发件箱与下游不共享数据库事务。平台补偿和人工复核理由写在 cw_dispatch_decision，查询仅限本项目所有者。

## 自动故障演练

在双副本测试环境启动模型夹具，保留 18191 空闲。令 `CW14_TOKEN` 与平台测试项目配置一致，在项目根运行 `python scripts/order_check.py`。脚本只创建临时库，模拟下游接单，并在一次提交后、HTTP 回包前退出自己的服务子进程，随后使用同一数据库重启验证。不要同时启动旧的 ticket_fixture 或手动工单实例。

## 企业替换点

实现 `workflow.TicketPort` 并让容器选择该 Bean，例如使用 Spring 的 @Primary 注册企业适配器。endpoint 返回不含凭据、可稳定比较的目的地，request 校验动作、目标、原版本、回执和调用身份。复用 FlowCatalog 的发布校验、审批检查和 TicketOutbox 的查证状态机。适配器自身负责超时、禁止自动重放写入、租户归属验证、TLS 与认证、响应限长、脱敏和异常归类。真实接入前须验证工单系统的原子条件更新、幂等记录保存时长、权限撤回、人工复核责任、数据保留和备份恢复。不得将本机明文回环设置迁移至远程网络。
