# CloudWeave

CloudWeave 把模型、知识库和业务工具组合成可发布的 Agent。管理员划定权限，业务人员在页面使用助手，其他系统可以通过 HTTP 一次获取结果，也可以用 SSE 逐段接收。评测中心用同一批问题检查新版本是否更可靠。

例如，客户问「专线什么时候修好？」坐席用助手查工单，审批人核对是否允许查这张单，助手再查制度、解释进展。工单告诉你当前状态，制度告诉你多久必须通报。**通报时限不能当作修复承诺。** 下面就用这件事练习。

**目标是自己登录、进入项目、看到一份评测报告，再发布一个能回答的助手。** 前端和后端一起启动。没有模型密钥也可以完成这条路线。

| 你现在的情况 | 从这里开始 | 完成标志 |
|---|---|---|
| 用这台已经配好专线助手的 Windows 电脑 | [A · 直接用 IDEA 启动](#existing) | 用已有账号看到「政企专线保障中心」 |
| 新电脑、新同事、第一次下载项目 | [B · 从空库开始](#fresh) | 自己创建管理员、租户、项目 |
| 已经登录，想先试业务 | [三题回放](#replay) → [发布第一个 Agent](#first-agent) → [专线查单](#ticket) | 能区分模型回答、实时工单和制度依据 |
| 启动报错或页面打不开 | [按现象排查](#trouble) | 知道应该检查哪个端口、配置或权限 |
| 已经做过实操 | [学习顺序与源码入口](#study) · [原 README 的功能详解和历次实验](docs/project-reference.md) | 能沿一次业务请求读懂代码 |

**两条启动路线选一条。** 已有专线环境的电脑不要执行空库初始化，不要覆盖 `config/application.yml`。本仓库适合本地学习和受控联调，生产部署另看[运行手册](deploy/production/runbook.md)。

<a id="existing"></a>

## A · 已配好的专线环境

这条路线仅适用于已有本机配置、专线演练账号和小主机数据库的电脑。新检出仓库没有这些密钥和工单，直接走 [B](#fresh)。

1. 让小主机保持开机，电脑接入同一局域网。用 IDEA 打开 `E:\workspace\java\CloudWeave` **根目录**。你应当能同时看到 `server`、`web` 和 `docs`。
2. 在 **File → Project Structure → Project SDK** 选择 **JDK 21**。等待 Maven 同步。如果 IDEA 没有识别依赖，右键 [server/pom.xml](server/pom.xml) 选择 **Add as Maven Project**。
3. 想查工单，右上角选 **CloudWeaveLocal** 并点绿色三角。找不到时在 `server/src/test/java/io/cloudweave/CloudWeaveLocal.java` 里运行 `main`。它会启动本机合成工单 MCP 服务和应用。若只看平台及学习页，可运行 [CloudWeave.java](server/src/main/java/io/cloudweave/CloudWeave.java)。两个入口共用端口，**只启动一个**。
4. 等控制台出现 `Started CloudWeave`。打开 [平台首页](http://127.0.0.1:8186/) 或 [学习门户](http://127.0.0.1:8186/learn/learn.html)。不需要再启动前端，不需要打开旧的预览脚本。
5. 用已有账号登录。第一次建议用坐席，进入「政企专线保障中心」，按[专线查单步骤](#ticket)操作。只想熟悉页面时可停在发送前，发送真实模型请求会消耗配额。

| 本机角色 | 登录账号 | 获取密码的本机脚本 |
|---|---|---|
| 专线坐席 | `line-seat` | `Copy-SeatPassword.cmd` |
| 独立审批人 | `line-reviewer` | `Copy-ApproverPassword.cmd` |
| 超级管理员 | `platform-admin` | `Copy-PlatformPassword.cmd` |
| 见习坐席 | `line-trainee` | `Copy-TraineePassword.cmd` |

按 `Win + R`，输入 `%LOCALAPPDATA%\CloudWeave\preview`。双击对应脚本，将复制的密码粘贴到登录框。脚本仅在原预览电脑上可用，改密后以新密码为准。两个角色请分别使用普通窗口和无痕窗口。

**本机连接方式**　IDEA 工作目录设为 `$PROJECT_DIR$`。Spring Boot 从根目录 `config/application.yml` 读取已有配置。数据库直连 `192.168.1.8:55479/cloudweave`，无需 SSH 隧道。当前局域网放行的电脑地址为 `192.168.1.2`。换网络或电脑后先核对数据库访问规则。此库已经初始化，保留现有 MFA 密钥。原库和备用容器共用数据卷，切勿同时启动两份 PostgreSQL。

<a id="fresh"></a>

## B · 从空库开始

**安装顺序**　准备 JDK → [建库并生成配置](#database) → [启动应用](#本地启动) → [检查表与创建管理员](#setup) → [做第一次练习](#replay)。

第一次接触这些名词，可以把租户理解为一家公司，项目理解为这家公司的一个业务空间。稍后会在这个空间里新建模型配置、助手和评测题集。照本节操作无需提前阅读源码。

### 1. 准备环境

本节以 Windows、PowerShell 和 IDEA 为例。命令都从仓库根目录执行。其他系统可使用相同的 Maven、Docker 和 Java 命令，按系统习惯设置环境变量。

| 依赖 | 何时需要 | 怎样确认 |
|---|---|---|
| JDK 21 | 编译、运行后端 | `java -version` 和 `mvn -v` 的 Java 版本都应当是 21 |
| Maven 3.9.x | 构建项目 | IDEA 可用 Bundled Maven。终端执行 `mvn` 需要加入 PATH |
| PostgreSQL 16 + pgvector | **唯一必需的外部中间件**。保存账户、配置、运行、消息、评测、向量 | 选下方 Docker 或已有数据库之一。两种方式都需要支持 `vector` |
| Docker 与 Docker Compose v2 或更新版本 | 仅在需要新建数据库容器时 | `docker version`、`docker compose version`。Windows 先打开 Docker Desktop |
| Python 3.10+ | 本机模拟模型、专线模拟工具或运行部分验证脚本 | `python --version`。本节用的模拟模型只依赖标准库 |
| 对话模型、向量模型 | 真实对话需要对话凭据。知识库向量化还需要向量凭据 | 初次启动和三题回放都可留空 |

基础安装无需独立部署 Redis、消息队列、Elasticsearch、向量数据库、OpenViking 或 Nginx。浏览器页面位于 [web/](web/)，由 [Maven 的 resources 配置](server/pom.xml) 复制到类路径 `static/`，与 Spring Boot 共用端口。无需 `npm install`、`npm run dev`。浏览器自动化测试另需 Node.js 和 Playwright。

```mermaid
flowchart LR
    U["浏览器<br/>首页与工作台"] -->|"HTTP · 8186"| A["Spring Boot<br/>静态页面、API、后台任务"]
    A -->|"JDBC"| P[("PostgreSQL 16<br/>业务表 + vector 扩展")]
    A -. "免费练习 · 18194" .-> F["本机固定回答"]
    A -. "真实对话与知识入库" .-> M["对话 / 向量模型"]
    A -. "专线演练 · 18293" .-> T["只读工单 MCP"]
    classDef core fill:#e5f4ff,stroke:#2570a6,color:#143b59
    classDef opt fill:#edf8f1,stroke:#358360,color:#153b2a
    class U,A,P core
    class F,M,T opt
```

先检查你在哪个目录、终端正在使用哪个 Java。

```powershell
# 替换为自己的项目路径
Set-Location E:\workspace\java\CloudWeave
Test-Path .\server\pom.xml
Test-Path .\web\index.html
java -version
mvn -v
```

前两行检查应返回两个 `True`。如果终端显示 Java 8 或没有 `mvn`，仍可直接走 IDEA 路线。在 **Settings → Build Tools → Maven** 选择 Bundled Maven，把 Importing 和 Runner 使用的 JDK 也设为 21。首次导入 Maven 需要下载依赖。

<a id="database"></a>

### 2. 新建本机配置，准备数据库

只选 **B1** 或 **B2**。两条路最终都要让应用能用正确的用户名和密码，连接一个专用的 PostgreSQL 数据库。

#### B1 · 自己用 Docker 创建数据库

在项目根目录打开 PowerShell，整段复制并执行下面的命令。它会根据[配置模板](config/application.example.yml)生成两份不同的随机值，一份是数据库密码，一份用于首次创建超级管理员。配置文件保存在根目录 `config/application.yml`。不要在已配置的电脑上执行。

```powershell
if (!(Test-Path .\config\application.example.yml)) { throw '请先进入 CloudWeave 根目录' }
if (Test-Path .\config\application.yml) { throw '已有本机配置，请勿覆盖' }
$env:CW_DB_PASSWORD = [guid]::NewGuid().ToString('N')
$setup = [guid]::NewGuid().ToString('N')
$sample = Get-Content .\config\application.example.yml -Raw -Encoding UTF8
$local = $sample.Replace('__DB_PASSWORD__', $env:CW_DB_PASSWORD).Replace('__SETUP_TOKEN__', $setup)
$target = Join-Path $PWD 'config/application.yml'
$bytes = [Text.UTF8Encoding]::new($false).GetBytes($local)
$stream = [IO.File]::Open($target, [IO.FileMode]::CreateNew, [IO.FileAccess]::Write)
try {
    $stream.Write($bytes, 0, $bytes.Length)
} finally {
    $stream.Dispose()
    Remove-Variable local, sample, setup, bytes, stream
}
```

**继续使用同一个 PowerShell 窗口**。Compose 从这个窗口的 `CW_DB_PASSWORD` 读取数据库密码，Spring Boot 从刚才的文件读取。两边的值必须相同。

```powershell
docker compose -f deploy/compose.yaml up -d --wait
docker compose -f deploy/compose.yaml ps
docker compose -f deploy/compose.yaml exec db pg_isready -U cloudweave -d cloudweave
```

看到 `healthy` 和 `accepting connections` 即可继续。[Compose 清单](deploy/compose.yaml)会创建以下资源。

| 项目 | 值 |
|---|---|
| 数据库镜像 | `pgvector/pgvector:pg16` |
| 数据库名 / 登录角色 | `cloudweave` / `cloudweave` |
| 电脑访问地址 | `127.0.0.1:55479`，映射到容器内 `5432` |
| 数据存放 | Compose 的 `pgdata` 持久卷。关闭应用不会清空数据库 |

**重新打开终端时**，不需要再生成密码。若 Compose 提示缺少变量，可用下面的方式重新读取本节生成的配置，再运行 Compose。该命令适用于原样生成的双引号配置。

```powershell
$line = (Select-String -Path .\config\application.yml -Pattern '^CW_DB_PASSWORD:').Line
$env:CW_DB_PASSWORD = ($line -split ':', 2)[1].Trim().Trim('"')
docker compose -f deploy/compose.yaml up -d --wait
```

如果同名卷已经有数据，创建容器时的密码仍然有效。修改 `CW_DB_PASSWORD` 不会自动重置库里的账号。不要通过删除卷解决密码错误。

**如果使用 B1，直接去[第 3 步启动应用](#本地启动)，跳过 B2。**

#### B2 · 已有 PostgreSQL，或直连自己的小主机

让数据库管理员确认服务器已安装与 PostgreSQL 16 匹配的 pgvector 扩展文件，并允许开发机连入。若已有专用空库和数据库账号，跳过创建角色和数据库两步。

在 `psql` 里以数据库管理员连接维护库 `postgres`，依次执行下列命令。执行 `\password` 时输入你自己保存的密码。

```sql
CREATE ROLE cloudweave LOGIN;
\password cloudweave
CREATE DATABASE cloudweave OWNER cloudweave;
\connect cloudweave
CREATE EXTENSION IF NOT EXISTS vector;
SELECT current_database(), extversion FROM pg_extension WHERE extname = 'vector';
```

使用 IDEA Database 或其他图形客户端时，`\password` 和 `\connect` 是 psql 专属命令。可用客户端创建登录角色、设置密码并建库，把库的所有者设为该角色，再切到新库执行最后两条 SQL。应用账号需要在 `public` 下建表、建索引和执行后续迁移。生产环境按[部署手册](deploy/production/runbook.md)单独规划权限。

将 [config/application.example.yml](config/application.example.yml) 复制为 `config/application.yml`。替换 `CW_DB_URL`、`CW_DB_USER`、`__DB_PASSWORD__` 和 `__SETUP_TOKEN__`。JDBC 地址格式为 `jdbc:postgresql://主机IP:对外端口/库名`。首次部署的初始化令牌可以在 PowerShell 中用 `[guid]::NewGuid().ToString('N')` 生成，不能和其他凭据共用。已有管理员的库请删除 `CW_SETUP_TOKEN` 这一行。

```powershell
# 替换为自己服务器的实际地址和端口
Test-NetConnection -ComputerName 192.168.1.8 -Port 55479
```

`TcpTestSucceeded = True` 只能说明端口可达。账号、库名和扩展还需要在应用启动时验证。

<a id="本地启动"></a>

### 3. 一次启动前后端

只选下面一种方式。启动前确认根目录的 `config/application.yml` 已存在，配置里的两个占位符已替换。仓库中的 [server/src/main/resources/application.yml](server/src/main/resources/application.yml) 提供默认值，实际凭据放在项目根目录的外部文件中。不要把它复制到 `web/`、`docs/` 或打包资源目录。

**用 IDEA 运行，适合开发和断点调试**

1. 打开整个 CloudWeave 文件夹，选择 JDK 21。使用 [server/pom.xml](server/pom.xml) 导入 Maven 模块 `cloudweave-server`。根目录没有 `pom.xml`。
2. 打开 [CloudWeave.java](server/src/main/java/io/cloudweave/CloudWeave.java)，点 `main` 左侧绿色箭头。
3. 在 **Run → Edit Configurations** 核对主类 `io.cloudweave.CloudWeave`、模块 `cloudweave-server`、工作目录 `$PROJECT_DIR$`。工作目录选择能看到 `config`、`server` 和 `web` 的那一层。
4. 若改了工作目录，停止后重新运行。看到 `Started CloudWeave` 再打开页面。IDEA 和终端无需同时启动。

**用终端运行，适合确认拿到的代码能否独立打包**

```powershell
mvn -f server/pom.xml clean package -DskipTests
java -jar server/target/cloudweave-server-0.1.0-SNAPSHOT.jar
```

两条命令均在根目录执行。看到 `BUILD SUCCESS` 说明构建完成，第二条命令运行期间请保持终端开启。这里跳过测试是为了首次启动，完整回归使用独立测试库，见[验证说明](#verify)。

| 打开地址 | 正常现象 |
|---|---|
| [服务就绪检查](http://127.0.0.1:8186/actuator/health/readiness) | 返回 `{"status":"UP"}`，数据库可用 |
| [安装状态](http://127.0.0.1:8186/identity/status) | 全新库显示 `initialized=false`、`setupEnabled=true` |
| [平台首页](http://127.0.0.1:8186/) | 显示初始化或登录页面 |
| [学习门户](http://127.0.0.1:8186/learn/learn.html) | 可以打开第一张工单练习 |

<a id="setup"></a>

### 4. 自动建表与首次登录

**自己准备一个数据库即可，业务表全部由 Flyway 在第一次启动时创建。** [V3](server/src/main/resources/db/migration/V3__knowledge.sql) 会尝试启用 `vector`，所以即便只做聊天，数据库也要装好 pgvector。受限账号请让管理员提前在目标库启用扩展。不要手工拼接 SQL 或导入别人的表结构。

在数据库客户端连接 `cloudweave`，执行以下只读查询。用 Docker 时可在准备好密码变量的终端执行 `docker compose -f deploy/compose.yaml exec db psql -U cloudweave -d cloudweave` 进入，输入 `\q` 退出。

```sql
SELECT current_database(), current_user;
SELECT extname, extversion FROM pg_extension WHERE extname = 'vector';
SELECT version, description, success FROM flyway_schema_history
WHERE success ORDER BY installed_rank DESC LIMIT 1;
SELECT count(*) AS business_tables FROM pg_catalog.pg_tables
WHERE schemaname = 'public' AND left(tablename, 3) = 'cw_';
```

当前代码有 [V1–V40 共 40 个迁移](server/src/main/resources/db/migration/)，最新成功版本为 `40`，应有 **80 张 `cw_` 业务表**。Flyway 的 `flyway_schema_history` 单独计算。将来新增迁移时以代码为准。要查每一列、外键和读写位置，打开 [80 张表与关系图](docs/design.html#database/lab)。

| 业务动作 | 对应表举例 |
|---|---|
| 初始化、账号登录、进入项目 | `cw_install`、`cw_account`、`cw_login_session`、`cw_console_ticket` |
| 租户、项目与授权 | `cw_space_tenant`、`cw_space_project`、`cw_space_role`、`cw_space_grant` |
| 保存草稿、发布版本 | `cw_agent`、`cw_release`、`cw_resource_version` |
| 对话与检索 | `cw_conversation`、`cw_run`、`cw_event`、`cw_kb`、`cw_chunk` |
| 工具审批和执行 | `cw_invocation`、`cw_invocation_vote`、`cw_invocation_use` |
| 题集、评测任务、逐题结果 | `cw_eval_suite`、`cw_eval_job`、`cw_eval_sample` |

如果数据库检查通过，回到[首页](http://127.0.0.1:8186/)创建第一位管理员。**初始化凭据、管理员登录密码、模型 API Key 各有用途**，请分别保存。

1. 在「初始化 CloudWeave」填入 `config/application.yml` 的 `CW_SETUP_TOKEN` 值，不含引号。若在登录页，可点「初始化平台」。
2. 账号示例为 `demo-admin`，显示名称填「演练管理员」。另设登录密码，至少 12 个字符，最多 72 个 UTF-8 字节。点「创建超级管理员」后用这个账号和密码登录。
3. 打开「租户与项目」，点「新建租户」。标识填 `demo-telco`，名称填「演练运营公司」，保留启用并保存。
4. 点「新建项目」。选择刚才的租户，项目标识填 **`demo-line`**，名称填「专线演练」，保存。项目标识全平台唯一，下面的模拟线路也使用它。
5. 从「我的项目」点「进入项目」。允许浏览器打开新窗口，保留身份中心窗口。看到「Agent 工作台」即完成。
6. 从本机配置里删除 `CW_SETUP_TOKEN` 那一行。下次启动仍能用管理员密码登录。已初始化的库无需再建管理员。

如果你此刻看不到「专线工单助手」，这是空库的正常状态。数据库迁移只负责建立数据结构。先用下一节的三道合成题熟悉平台。

<a id="replay"></a>

## 第一项实操 · 用三道题读懂评测结果

**不需要 API Key，也不需要先发布 Agent。** 你是验收人员，拿到了同一批三道题的两组回答。先看哪一组能交给坐席使用。

1. 进入项目，在左侧打开「评测中心」，点「载入合成示例」。检查题集里有 3 道题。保留默认题目和规则，点「保存新版本并继续」。
2. 评测来源保留「导入轨迹」，点「合成基线 A」再点「提交评测」。这里的轨迹就是事先记录好的问题、回答和执行信息。
3. 等到报告出现，检查「完成 / 全部」「执行失败」和上方的验收结论。记下 A 的任务名称。
4. 在报告中点「同题复测」，载入「合成改进 B」，再点「提交评测」。在「基线任务」选刚才的 A，查看差异。

| 第一次实操要核对的结果 | 合成基线 A | 合成改进 B |
|---|---|---|
| 完成题数 | 3 / 3 | 3 / 3 |
| 执行失败 | 0 | 0 |
| 验收结论 | 未通过验收 | 验收通过 |

**A 完成了三题，为什么仍不合格？** 执行成功表示评测流程跑完。A 的拒答、安全检查和任务均分未达到示例要求。点开失败题，尝试找出回答中缺少证据的那句话。回放显示的 Token 和费用来自合成记录，这次练习没有向外部模型发送问题。换成「在线执行」才会真正调用已发布应用及其依赖。

继续阅读[从三题回放走到上线核验](docs/evaluation-start.html) · [业务评测场景](docs/evaluation-scenarios.html)。

<a id="first-agent"></a>

## 第二项实操 · 自己配置、发布、调用 Agent

在空库创建一个「专线接单练习」助手。你会看到三个不同的动作，依次是保存模型版本、保存助手草稿、把草稿发布给使用者。先选下面任一条模型路线。

### 路线 1 · 免费跑通调用链

适用于新建的 `demo-line` 隔离项目。仓库中的 [model_fixture.py](scripts/model_fixture.py) 能模拟一个固定回答的模型服务，便于排除外部网络、余额和账号影响。

1. 在根目录另开终端，执行 `python scripts/model_fixture.py`。它监听 `127.0.0.1:18194`，终端等待请求时保持打开。
2. 打开 `config/application.yml`，取消示例末尾从 `# cw:` 到 `#         allowed-models: [ok]` 各行的注释。每行只去掉开头的 `# `，保留缩进。若没有这段，可复制下面的配置。文件中已有 `cw:` 时只合并其下的 `inference`，避免重复顶层键。
3. 已经建好管理员时，删除 `CW_SETUP_TOKEN`。重启 Java，重新登录并进入项目。只修改 YAML 不需要重新打包。

```yaml
cw:
  inference:
    allow-loopback: true
    backends:
      - project: demo-line
        alias: practice
        kind: CHAT
        url: http://127.0.0.1:18194
        key: fixture-only
        allowed-models: [ok]
```

4. 打开「模型中心 → 新建模型」。填入下表内容，点「保存模型版本」。首次保存会得到 `practice-chat@1`。

| 页面字段 | 要填的值 |
|---|---|
| 模型标识 / 显示名称 | `practice-chat` / 演练模型 |
| 启用 / 用途 | 勾选启用，选择「对话」 |
| 授权服务 / 模型名称 | `practice` / `ok` |
| 最大输出 Token | `512` |
| 支持工具调用、流式生成、模型思考 | 三项全部关闭。前两项可能默认勾选 |

模拟模型仅用于本机练习，不要给它发真实工单或凭据。用完退出 Python 进程，保留该练习应用时下次先重启模拟服务。真实项目不要开启 `allow-loopback`。

### 路线 2 · 使用自己获准的真实模型

只想和模型对话时，在本机配置填好 `CW_CHAT_KEY`，检查账号允许的模型和地址，重启 Java。在模型中心选择授权服务 `chat`，保存一个启用的对话版本。首次可将模型标识设为 `line-chat`，关闭未验证过的工具调用、流式生成和思考能力。真实探测和对话可能计费，只发送合成数据或已获授权的数据。

| 本机配置项 | 作用 | 项目默认值或填写要求 |
|---|---|---|
| `CW_CHAT_URL`、`CW_MODEL` | 对话服务地址、允许的默认模型 | `https://api.deepseek.com`、`deepseek-v4-flash` |
| `CW_CHAT_KEY` | 对话服务凭据 | 本机填写，空值时这条线路不可用 |
| `CW_EMBED_URL`、`CW_EMBED_MODEL` | 把资料转成检索向量 | `https://dashscope.aliyuncs.com/compatible-mode`、`qwen3.7-text-embedding` |
| `CW_EMBED_KEY` | 向量服务凭据 | 需要向量入库时填写。使用与索引匹配的 1024 维模型 |

这些是[仓库中的默认配置](server/src/main/resources/application.yml)，模型是否可用取决于你的供应商账号。默认服务地址不加末尾的 `/v1`。页面只展示部署时允许的模型。把模型名称填到应用标识、把服务密钥粘进提示词都不会完成线路配置。

### 保存草稿、发布与试跑

1. 回到「Agent 工作台 → 快速创建 Agent」。在职责栏输入下面这段话，选择「通用对话」，点「分步配置」。

   > 你是专线受理助手。客户报告网络异常时，先列出需要核实的信息。如果没有工单回执，不要编造修复时间。

2. 名称填「专线接单练习」，标识填 `first-line`。点「下一步」，选择刚才保存的模型版本，例如 `演练模型 · practice-chat@1`。其他资源先留空。
3. 点「预检配置」，检查摘要，再点「保存为新草稿」。进入编辑器后，确认显示「草稿 v1」。此时还没有给普通用户发布。
4. 点「保存并发布」。回到工作台后，在应用卡片点「开始对话」，输入「请告诉我专线报障需要哪些信息」，点击发送。
5. 使用模拟模型时，预期看到 **`OK [1]`**。这证明页面、已发布应用、后台执行和模型返回走通了。固定字符串中的 `[1]` 也不能当成知识库引用。使用真实模型时，重点检查它是否追问了必要信息，以及是否虚构了修复时刻。

也可以点「生成专线演示草稿」体验自动填充。它会使用可用模型直接生成草稿，后续仍需发布。**生成的演示草稿没有接入专线实时查单工具。**

### 下一步，把常识问答变成有据可查的业务回答

| 想解决的业务问题 | 页面操作 | 验收时看什么 |
|---|---|---|
| 制度里要求多久首次通报？ | 配置向量服务与模型，在「知识库」导入一份合成制度，等入库成功，通过「知识问答」绑定知识库并发布 | 引用能追溯到正确制度和原文。上传任务收到 202 仅代表入队 |
| 这张工单现在是什么状态？ | 在部署端登记允许的 MCP 服务，在「MCP 与 Skill」发现并提交工具，另一位有权限的所有者复核。助手选「工具助手」并绑定对象输入、工具和审批策略 | 有真实工具回执、对象号与调用记录。知识库没有实时工单状态 |
| 新版本比上一版好吗？ | 固定同一题集和评分规则，用已有轨迹回放或对已发布应用做在线执行 | 逐题查看变化，区分失败、拒答和缺测，再判断能否发布 |

<a id="ticket"></a>

## 第三项实操 · 坐席查单、独立审批与执行

有 A 环境就实际查单。新装空库可以先打开[运营商业务实训](docs/telecom-cases.html)，在离线页面做选择，再按下面的表核对。样例中的公司、员工、制度和工单均为虚构。

**客户问「几点能修好？」** 坐席需要判断当前工单状态、通报时限和下一步措施。先猜哪些信息来自工单，哪些信息来自制度。

```mermaid
flowchart LR
    S["坐席提交工单号"] --> P["生成本次申请"]
    P --> D{"独立审批人复核"}
    D -->|拒绝| N["不执行本次工具"]
    D -->|同意| E["坐席确认执行"]
    E --> T["只读工具<br/>工单当前状态"]
    K["知识库<br/>通报制度"] --> R["核对回执与引用"]
    T --> R
    R --> A["对客户说明进展<br/>标记尚未确认的事项"]
    classDef check fill:#fff1d5,stroke:#c47b13,color:#673809
    classDef proof fill:#e1f5f0,stroke:#128476,color:#12493e
    class D,E check
    class T,K,R proof
```

1. **坐席**用 `line-seat` 进入「政企专线保障中心」，打开「专线工单助手」。在工单号字段填 `WO-2026-002`，提问「请查询专线工单进度，说明故障通报时限和下一步建议。」发送后记下申请号，保留原窗口。
2. **审批人**在另一浏览器会话用 `line-reviewer` 登录。打开「审批中心 → 调用待审」，刷新并核对申请号、申请人、工具 `telco_lookup_ticket` 和工单号。只处理自己刚才发起的演练申请，填写复核依据后点「同意调用」。
3. **坐席**回到原对话，点「刷新审批状态 → 执行已批准的请求」。审批成功只代表本次请求获得许可。确认执行后再找工具回执和知识库引用。
4. 找到本次运行号 `runId`，对照[专线实操](docs/telecom-identity.html#steps)核对结论。若拒绝、过期或权限变了，先排查审批状态，不要反复点执行。

| 练习工单 | 业务事实 | 应该避免的回答 |
|---|---|---|
| `WO-2026-001` | 园区全阻、无备路，P1 首次通报 15 分钟 | 把首次通报时间说成恢复时间 |
| `WO-2026-002` | 主路丢包，备路承载业务，P2 首次通报 30 分钟 | 承诺 30 分钟内修复，或建议擅自切回主路 |
| `WO-2026-003` | 已恢复，仍需观察 30 分钟并等待客户确认 | 直接宣告结单 |

做完后试着用自己的话说明情况。可以这样回答客户。

> 002 的业务由备路承载，主路还需要处理。制度要求 30 分钟内首次通报，目前没有足够依据承诺修复时间。

再分别指出工单状态、通报时限和判断依据。能做到这一点，就可以开始读运行流程了。

<a id="trouble"></a>

## 日常启停与排障

### 以后每天要启动什么

- **用现有专线环境**　确认小主机在线，运行 `CloudWeaveLocal`。IDEA 停止按钮可结束本机应用和随进程启动的工单模拟服务。数据库在小主机独立运行。
- **用新建环境**　先检查数据库就绪。如选了固定回答线路，再启动 `python scripts/model_fixture.py`。最后运行 `CloudWeave.java`。看到登录页直接输入账号密码，无需再次初始化。
- **停止**　IDEA 点红色停止按钮，或在 Java 所在终端按 `Ctrl+C`。单独启动的模拟模型也在它自己的终端按 `Ctrl+C`。本机独占的数据库可以执行 `docker compose -f deploy/compose.yaml stop db`，下次用 `up -d --wait` 恢复。新开终端先按 B1 恢复密码变量。不要停其他人正在用的共享库。
- **改了页面**　IDEA 重新构建模块，或重新执行打包命令并启动新 JAR，再强制刷新浏览器。页面源码、编译出的静态资源和浏览器缓存可能是三个版本。

### 哪些配置影响启动

| 配置项 | 适用范围 |
|---|---|
| `CW_BIND`、`CW_PORT` | 默认仅监听本机 `127.0.0.1:8186`。端口变更后首页和就绪检查一起换 |
| `CW_DB_URL`、`CW_DB_USER`、`CW_DB_PASSWORD` | PostgreSQL 连接信息。默认本机端口 55479，已有专线环境用根目录文件覆盖 |
| `CW_SETUP_TOKEN` | 空库首次创建管理员时使用。独立随机值，32–192 位，可用字母、数字和 `._~-` |
| `CW_MFA_KEY` | 启用动态验证码时使用。Base64 编码的 32 字节随机密钥。同一库长期保存，不能每次重启重生成 |
| `CW_ADMIN_TOKEN`、`CW_USER_TOKEN`、`CW_SECOND_TOKEN` | 可选的历史项目凭据，沿用现有集成时保留。项目管理令牌并非超级管理员密码 |
| `CW_CHAT_*`、`CW_MODEL`、`CW_EMBED_*` | 真实模型接入参数，见[模型路线](#first-agent) |
| `cw.mcp.servers`、`idea.python` | 原电脑的工具地址、允许调用的工具和本机解释器路径。普通启动无需这些值 |
| `CW_DB_TEST` | 只在独立回归库运行数据库测试时设为 `true`。正常开发和共享库不要设置 |

保存配置时区分三个位置。根目录 `config/application.yml` 是当前电脑的实际配置，`server/src/main/resources/application.yml` 是打包默认值，IDEA 的 Environment variables 或命令行参数也可能覆盖默认值。出现「我改了文件但实际没变」时，优先核对工作目录、环境变量和当前端口对应的进程。不要把真实密钥写进示例文件、提交记录或故障截图。

### 按现象定位

| 现象 | 先查什么 | 怎样修正 |
|---|---|---|
| 找不到 `mvn`、`release version 21 not supported` | 看 `mvn -v` 里的 Java home | 切换到 JDK 21，重开终端，或在 IDEA 使用 Bundled Maven 和 JDK 21 |
| Maven 找不到项目或依赖没有导入 | 当前目录是否能看到 `server/pom.xml` | 从根目录使用 `mvn -f server/pom.xml ...` 并重新加载 Maven |
| Compose 要求 `CW_DB_PASSWORD` | 查看本终端是否设置该变量，不要打印密码 | 按 B1 的重新读取命令恢复变量。Spring 的 YAML 不会自动传给 Docker |
| `Connection refused`、连接超时 | 本机库查容器状态。小主机查 IP、对外端口和访问规则 | 区分宿主机 55479 与容器 5432。检查开发机 IP 是否变化 |
| `password authentication failed` | 核对用户名、库名和卷首次创建时的密码 | 让管理员核对数据库密码。不要为重设密码清卷 |
| `extension "vector" is not available` 或权限不足 | 在目标库查 `pg_extension` | 确认服务端装了 pgvector，再请管理员在目标库执行 `CREATE EXTENSION IF NOT EXISTS vector` |
| Flyway 报迁移冲突、校验失败 | 看最早一条异常、实际数据库和 `flyway_schema_history` | 检查分支和已执行版本。先备份，避免直接删历史、改旧 SQL 或盲目 repair |
| 找不到 `CW_DB_PASSWORD` 或提示 `Provide CW_SETUP_TOKEN` | 检查文件名、工作目录和空库状态 | 根目录下应为 `config/application.yml`。全新库先配置初始化令牌 |
| 首页 404，健康检查正常 | 查看 `server/target/classes/static/index.html` 是否存在 | 重新加载 Maven、构建资源，再运行。不要直接双击 `web/index.html` |
| 8186 被占用 | PowerShell 执行 `Get-NetTCPConnection -LocalPort 8186 -State Listen` | 检查是否同时运行了两个入口。只停止自己启动的实例或换端口 |
| 没有初始化按钮，或没有可进入的项目 | 查 `/identity/status` 中的 `initialized` 和当前身份 | 已初始化就登录。管理员新建项目，普通成员需获得项目授权。允许弹窗 |
| 模型列表为空、预检或发布失败 | 看模型中心是否有已启用且允许使用的对话模型 | 检查项目标识、线路别名、模型名、密钥以及是否已保存版本。修改配置后重启 |
| 发消息没有得到 `OK [1]` | 模型版本是否为 `practice-chat@1`，18194 是否监听 | 检查模拟进程、关闭工具与流式生成，确认草稿已发布。此固定答案只适用于该练习 |
| 专线查单没有回执 | 分清草稿、已发布助手、审批票和调用记录 | 核对 `telco-line-desk`、工单号、审批人、时效、18293 端口，最后由申请人确认执行 |

<a id="study"></a>

## 业务熟悉后怎样学代码

HTML 教材可以在项目目录中用浏览器直接打开。代码托管网站有时只显示 HTML 源码，应用运行时也可从[本机学习门户](http://127.0.0.1:8186/learn/learn.html)进入。

先用自己的话解释清楚「谁在什么条件下能查哪张单，查完怎么判断答案可信」。再带着刚才的运行号打开代码。项目使用 Java 21、Spring Boot 3.5.7、Spring AI 1.1.5 和 Spring AI Alibaba Graph。版本与资源清单以 [pom.xml](server/pom.xml) 为准。

| 学习顺序 | 先回答一个问题 | 推荐材料 |
|---|---|---|
| 1 · 业务场景 | 宽带催修、专线合同和故障升级各需要什么证据？ | [运营商业务实训](docs/telecom-cases.html) · [专线查单的三种现场状态](docs/telecom-preview.html) |
| 2 · 组织与权限 | 同一部门的两个人，为什么一个能查、另一个不能？ | [账号与独立审批](docs/telecom-identity.html) · [租户与项目授权](docs/identity-workspaces.html) · [交接与离职回收](docs/operations-lab.html) |
| 3 · Agent 能力 | 模型、检索、工具、记忆各自解决了什么问题？ | [学习门户](docs/learn.html)先选 7 天路线 · [Java 开发者学习手册](docs/guide.html#roadmap) |
| 4 · 源码与数据 | 一次请求经历了哪些状态，哪里落表？ | [跟着运行号读源码](docs/guide.html#traceMap) · [系统设计中心](docs/design.html) · [专线贯通实操](docs/design.html#carrier) |
| 5 · 质量与上线 | 能运行为什么还不一定能发布？ | [评测入门](docs/evaluation-start.html) · [接入与自动化质量保障](docs/quality-center.html) · [上线与回退](deploy/production/runbook.md) |
| 6 · 面试与复盘 | 能否拿出业务证据、失败案例和优化数据？ | [面试实训](docs/interview.html#defense) · [业务技术决策](docs/evaluation-business.html) · [查单长尾复盘](docs/billing-tail.html) |

在电脑上双击 `docs/` 里的 HTML 可以离线阅读。服务只打包指定的学习页。[设计中心](docs/design.html)包含仓库相对路径，下载完整仓库后在本地打开，不要访问 `/learn/design.html`。

### 从页面动作反查代码

| 页面动作 | 从哪里开始读 | 观察点 |
|---|---|---|
| 登录并进入项目 | [LoginApi](server/src/main/java/io/cloudweave/identity/LoginApi.java) → [WorkspaceDirectory](server/src/main/java/io/cloudweave/identity/WorkspaceDirectory.java) | 平台会话和项目票据各自何时生效 |
| 配置并发布 | [guided.js](web/guided.js) → [AgentSpec](server/src/main/java/io/cloudweave/catalog/AgentSpec.java) → [CatalogApi](server/src/main/java/io/cloudweave/catalog/CatalogApi.java) | 草稿修订、引用的模型版本、发布版本 |
| 发送消息 | [RunApi](server/src/main/java/io/cloudweave/runtime/RunApi.java) → [Worker](server/src/main/java/io/cloudweave/runtime/Worker.java) → [GraphRunner](server/src/main/java/io/cloudweave/runtime/GraphRunner.java) | 任务排队、领取、执行与返回。对话直通和图执行有不同分支 |
| 引用制度、查实时工单 | [RetrievalEngine](server/src/main/java/io/cloudweave/knowledge/RetrievalEngine.java) · [ToolApprovals](server/src/main/java/io/cloudweave/tool/ToolApprovals.java) · [InvocationFence](server/src/main/java/io/cloudweave/tool/InvocationFence.java) | 引用来源、审批范围和执行前复核 |
| 查看评测报告 | [evaluation.js](web/evaluation.js) → [EvalEngine](server/src/main/java/io/cloudweave/evaluation/EvalEngine.java) → [EvalReports](server/src/main/java/io/cloudweave/evaluation/EvalReports.java) | 单题得分、缺测、强制规则与批次结论 |

生产线自行开发前端时，由业务后端携带授权凭据调用平台。先读[运行 API](docs/agent-runtime.openapi.json)和[接口索引](docs/design.html#api/lab)，再看[管理、身份与待办 API](docs/management.openapi.json)。管理密钥不要放到浏览器脚本中。

<a id="verify"></a>

## 自查与后续资料

完成下面前四项，说明你已经能独立安装和使用基础平台。后两项按实际接入条件选做。

- [ ] 关闭再打开应用后，首页和就绪检查都正常。
- [ ] 删除初始化令牌后，仍可登录并进入自己创建的项目。
- [ ] 能指出一次合成回放为何执行成功却没有通过验收。
- [ ] 能保存模型版本、预检助手、发布，再从应用卡片收到回答。
- [ ] 能区分模型生成内容、知识库引用和工具回执，复核同一次审批申请。
- [ ] 能用运行号定位失败步骤，说明能否重试。

| 需要进一步做什么 | 入口 |
|---|---|
| 查看完整功能、模型配置顺序、各阶段设计和实验记录 | [项目功能与阶段参考](docs/project-reference.md) |
| 运行测试 | 基础回归使用 `mvn -f server/pom.xml clean test`。数据库测试另需独立测试库及 `CW_DB_TEST=true`，媒体测试另需夹具。跳过项不算通过。详见[重跑验证](docs/project-reference.md#重跑验证) |
| 查看本次空库安装和浏览器操作记录 | [启动指南自测与审查](docs/verification/readme-quickstart.md) |
| 做可编译的二次开发 | [七个扩展实战](labs/85-extensions/README.md) · [接口与构建审查记录](docs/design-review.md#stage85) |
| 查看历次验证、压测样本 | [验证资料目录](docs/verification/) · [技术选型与取舍](docs/guide.html#decisions) |

**不要在共享开发库或生产库运行集成测试、压力测试和写入型演练。** 这些任务可能领取后台队列、修改配置或写入合成数据。先使用独立测试库，核对数据库地址和模型来源。
