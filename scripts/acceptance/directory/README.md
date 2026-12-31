# 本机 LDAPS 身份验收

运行 `check.py` 会打开独立的应用和目录回环端口。应用通过真实 HTTP 接收登录和同步请求，由生产 JNDI 客户端执行证书检查、只读搜索、用户绑定和 entryUUID 回读。Python 目录只实现本组需要的 LDAPv3 操作。这里不覆盖真实 AD、组策略、跨域转介或故障切换。

## 运行前

- 安装 JDK 21 并设置 `JAVA_HOME`。Python 3.11 以上需能导入 `cryptography`，本轮使用 45.0.7。
- 准备独立测试 PostgreSQL 服务（127.0.0.1 的 58487 端口）和 Redis（127.0.0.1 的 58386 端口）。每轮由测试库管理员新建同名数据库和非超级用户，名称须符合 `cw_identity_[a-f0-9]{12}`。预装 pgvector，确保 public 尚无业务表。不要指向已初始化的库。
- 设置环境变量 `CW_SOAK=isolated`、`CW_DIRECTORY_DB`、`CW_DIRECTORY_DB_PASSWORD`、`CW_DIRECTORY_REDIS_PASSWORD`。使用临时测试凭据，避免命令行传参。给 `--temp` 提供已存在的独立目录，`--report` 指向新的可写 JSON 路径。
- 本机示例命令为 `python -B scripts/acceptance/directory/check.py --jar app.jar --temp target --report target/directory.json`。不得加 `-O`。退出码需为 0，并核对报告中 `complete=true`、8 个通过分组、空的 `fixtureErrors` 和预期应用包摘要。运行结束会关闭自建进程，清除临时配置、证书、私钥和应用专用信任库。保留隔离数据库供只读核对。

## 如何验收

先分别拒绝不受信任的证书和主体备用名称不匹配的证书，两次均在读账号绑定前返回 503。之后才切换到受信任的回环证书。

在管理员同步前，有效目录用户仍拿不到平台会话。重复稳定标识应拒绝整份快照，已有本地管理员不得被重名目录账号覆盖。重复同步不改数据，更新显示名只改一条。登录需校验正确的用户密码和稳定标识，用户回读时标识变化要拒绝。普通成员无法发起同步，且拒绝时不得向目录发起新连接。
