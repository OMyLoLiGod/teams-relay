# relay

公司网络分成服务器网段和办公网两部分：
- 服务器网段访问不了 Teams；
- 安全平台（Black Duck、Coverity、Contrast、SonarQube）和 Jenkins 只对办公网开放，而且受 license 限制，不是每个人都能登录。

统一安全看板部署在服务器上：它用集成账号通过 API 拉取各平台的数据，按 service 和负责人展示，让每个人都能看到自己负责的 service 有哪些问题。

relay 是看板（以及服务器上其他服务）和办公网之间的数据网关。它运行在办公网的一台 Mac 上，由 Mac 主动连接服务器，有两项功能：

- **发 Teams 消息**：服务调用本机 API → Mac 写入 OneDrive（或调用 Teams Workflow webhook）→ Power Automate 发到指定群。
- **转发安全平台 API**：看板调用 `http://127.0.0.1:8080/proxy/<路由>/...` → Mac 按**白名单**（默认只读）调用 Black Duck、Coverity、Contrast、SonarQube、Jenkins 等平台，响应原样返回。

```
Linux                                                       Mac
┌───────────────────────────────┐                     ┌──────────────────────────────┐
│ 服务A/B/C                      │                     │ relay agent                  │
│   │ HTTP + X-Relay-Token       │   mTLS WebSocket    │  ├─ 白名单 → 内部 API ───────┼──▶ Jenkins / Sonar / Blackduck ...
│   ▼                            │◀────────────────────┤  │   (流式、多路复用)        │
│ relay server 127.0.0.1:8080    │  (Mac 主动连接      │  └─ 消息 → OneDrive outbox ─┼──▶ OneDrive ─▶ Power Automate ─▶ Teams
│   + mTLS 监听 0.0.0.0:8443      │   Linux:8443)       │        (或 Teams webhook)    │
└───────────────────────────────┘                     └──────────────────────────────┘
```

- 一个可执行 jar，两种模式：`java -jar relay.jar server` / `java -jar relay.jar agent`
- Java 21、Spring Boot 4.2（WebFlux / Reactor Netty）、Lombok；没有数据库。少量阻塞操作（写 OneDrive 文件）在虚拟线程上执行
- 只需要一条网络连通：**Mac → Linux:8443**。Linux 不需要访问 Mac 或公网

## 目录

```
src/main/java/com/relay/
  protocol/   两端共享的帧协议（类型、头部 JSON、编解码）
  transport/  WebSocket 连接、多路复用、流控（FlowCredit / InboundBody）
  tls/        keystore 加载、证书 CN 校验、到期提醒
  server/     Linux 端：调用方认证、/proxy 转发、消息队列、agent 管理
  agent/      Mac 端：连接/重连、白名单执行、消息出口（OneDrive / webhook）
  admin/      两端共用的管理页面后端：配置文件的版本与回滚、审计缓冲、中英文提示
src/main/frontend/  管理页面（React + TypeScript + Ant Design），构建时打进 relay.jar
config/       server.example.yml、agent.example.yml（含五个内部系统的路由示例）
bin/          server.sh、agent.sh（start|stop|restart|status|logs），relayctl.sh（共用实现）
deploy/       linux/（systemd 备用、server.env 模板）、mac/（launchd plist、agent.env 模板）
scripts/      gen-certs.sh（mTLS 证书）
src/assembly/ 两个部署包（server / agent tar.gz）的打包描述：文件权限、LF 换行
docs/
  mtls.md              证书生成、分发、续期、排错的详细步骤
  teams-alert-api.md   【给业务服务】如何发 Teams 告警（可直接交给 Claude 改服务）
  api-forwarding.md    【给安全看板】如何通过 relay 拉取 Black Duck / Coverity / Contrast / SonarQube / Jenkins 的数据
```

## 1. 构建

```bash
mvn -B package -DskipTests        # 需要 JDK 21 + Maven 3.9 + Node.js 20 以上（构建管理页面，要能访问 npm 源）
mvn -B package -DskipTests -Dfrontend.skip=true   # 没有 Node.js 时：不带管理页面，其他功能不受影响
```

构建产物：

| 文件 | 用途 |
|---|---|
| `target/relay-1.0.0-server.tar.gz` | **Linux 部署包**：relay.jar、`bin/server.sh`、示例配置、env 模板、文档 |
| `target/relay-1.0.0-agent.tar.gz` | **Mac 部署包**：relay.jar、`bin/agent.sh`、`scripts/gen-certs.sh`、示例配置、env 模板、launchd plist |
| `target/relay.jar` | 可执行 jar（两个部署包里都已经包含） |

部署包解压后就是 `relay/` 目录，**不需要再 chmod，也不用转换换行符**：
- 打包时由 Maven 强制设置权限（脚本 0755，env 模板 0600）和 LF 换行，所以在 Windows 上构建也没问题。这一点已经在 Linux 上验证过。
- 部署包里**不含**证书、密码和实际配置（只有 `*.example*` 示例文件），所以升级时直接解压覆盖即可，已有的 `server.yml`、`server.env`、`certs/` 都不受影响。

两端运行同一个 jar，只需要 JDK 21。服务器不需要访问 Maven 仓库。

## 2. 证书（mTLS）

在保管 CA 的那台机器上执行。证书会生成到**当前目录**下的 `certs/`，所以先进一个专门的目录，不要在项目源码目录或 relay 的安装目录里执行：

```bash
mkdir -p ~/relay-ca && cd ~/relay-ca
~/relay/scripts/gen-certs.sh init relay-linux.company.com 10.20.30.40   # Mac 部署包里自带；在源码里是 bash scripts/gen-certs.sh
# 参数 = agent 连接 server 时用的主机名/IP
```

详细的手动步骤、分发、续期、泄露处理和排错见 **[docs/mtls.md](docs/mtls.md)**。

## 3. 部署 Linux server

和服务器上其他服务一样，relay **以 botuser 运行，用 .sh 启停**，不需要 root（8080 和 8443 都不是特权端口）。部署目录是 botuser 的 `~/relay`：

```
~/relay/
├── relay.jar                       ┐
├── bin/relayctl.sh  bin/server.sh  │ 来自部署包（升级时解压覆盖）
├── server.example.yml              │
├── server.env.example              │
├── deploy/  docs/  README.md       ┘
├── server.yml          ← 从 server.example.yml 复制后修改（部署包不会覆盖）
├── server.env          ← 从 server.env.example 复制后填写：密码、令牌摘要、可选的 JAVA_HOME
├── certs/server.p12  certs/truststore.p12   ← 单独传，不在部署包里
├── logs/               ← 自动创建
└── run/                ← 自动创建（pid 文件）
```

**第一次部署。** 你们的登录流程是 pri-sys → root → botuser，所以先把文件传到 pri-sys 的 `/tmp`，再由 root 交给 botuser。证书和部署包分开传：

```bash
# 在你的电脑上
scp target/relay-1.0.0-server.tar.gz pri-sys@<服务器>:/tmp/
chmod 600 <证书目录>/certs/server/*.p12
scp -p <证书目录>/certs/server/server.p12 <证书目录>/certs/server/truststore.p12 pri-sys@<服务器>:/tmp/
#   -p 保留 600 权限：p12 里有私钥，不能让服务器上的其他用户读到

# 在服务器上：pri-sys 登录 -> su - root
G=$(id -gn botuser)
install -d -o botuser -g "$G" -m 700 ~botuser/relay ~botuser/relay/certs
install -o botuser -g "$G" -m 600 /tmp/server.p12 /tmp/truststore.p12 ~botuser/relay/certs/
install -o botuser -g "$G" -m 644 /tmp/relay-1.0.0-server.tar.gz ~botuser/
rm /tmp/server.p12 /tmp/truststore.p12 /tmp/relay-1.0.0-server.tar.gz
su - botuser

# 以下都是 botuser
tar xzf ~/relay-1.0.0-server.tar.gz -C ~ && rm ~/relay-1.0.0-server.tar.gz   # 解压到 ~/relay，脚本已经可执行
cd ~/relay
cp server.example.yml server.yml && chmod 600 server.yml && vi server.yml    # 调用方、端口等
cp server.env.example server.env && vi server.env                            # 密码 + 调用方令牌摘要（文件已是 600）
bin/server.sh start
```

**升级**：把新的部署包按同样方式交给 botuser，然后：

```bash
tar xzf ~/relay-1.0.1-server.tar.gz -C ~ && rm ~/relay-1.0.1-server.tar.gz   # 只覆盖 jar、脚本、示例和文档
~/relay/bin/server.sh restart
```

**日常启停**（都以 botuser 执行，**不要用 root**，脚本会拒绝以 root 启动）：

```bash
su - botuser
~/relay/bin/server.sh start     # 等到真正启动完成才返回；失败会打印日志尾部，返回码 1
~/relay/bin/server.sh status    # 进程、运行用户、运行时长 + /api/status
~/relay/bin/server.sh stop      # SIGTERM 优雅关闭，30 秒后仍未退出则 SIGKILL
~/relay/bin/server.sh restart
~/relay/bin/server.sh logs      # tail -f ~/relay/logs/server.out
```

```bash
curl -s http://127.0.0.1:8080/api/status         # {"agent":{"connected":false},...}
```

- **Java**：默认使用 botuser 登录环境里的 `java`（`su - botuser` 会加载 profile）。需要指定 JDK，或者从 cron 这类非登录 shell 启动时，在 `server.env` 里写 `JAVA_HOME=/path/to/jdk-21`。需要 JDK 21 及以上，版本不够时脚本会直接报错。
- **目录约定**：`RELAY_HOME` 默认是 `bin/` 的上一级目录。脚本从这里读取 `relay.jar`、`server.yml`、`server.env`，并以它作为工作目录，所以 `server.yml` 里的 `certs/...`、`logs/...` 都是相对它的路径。可以用 `RELAY_HOME`、`JAVA_HOME`、`JAVA_OPTS`、`START_TIMEOUT`、`STOP_TIMEOUT` 覆盖，详见 [bin/relayctl.sh](bin/relayctl.sh) 开头的注释。
- **systemd（可选，默认不用）**：部署包里的 `~/relay/deploy/relay-server.service`（源码里是 [deploy/linux/relay-server.service](deploy/linux/relay-server.service)）留着备用。它已经配置成以 botuser 运行；只有需要开机自启、崩溃自动拉起时，才由 root 安装。不要和 `server.sh` 同时使用。

网络：需要办公网的 Mac 能访问 **Linux:8443**（办公网到服务器网段的方向）。8080 只监听 127.0.0.1，不对外。

给每个调用方生成一个令牌：

```bash
TOKEN=$(openssl rand -hex 24); echo "token: $TOKEN"; echo -n "$TOKEN" | sha256sum   # 摘要写进 server.env
```

## 4. 部署 Mac agent

```bash
tar xzf relay-1.0.0-agent.tar.gz -C ~            # 解压到 ~/relay，脚本已经可执行
mkdir -m 700 ~/relay/certs
cp <证书目录>/certs/agent/agent.p12 <证书目录>/certs/agent/truststore.p12 ~/relay/certs/ && chmod 600 ~/relay/certs/*
cd ~/relay
cp agent.example.yml agent.yml && chmod 600 agent.yml && vi agent.yml        # 修改 server-url、路径、路由
```

升级：直接把新的部署包解压覆盖，`tar xzf relay-1.0.1-agent.tar.gz -C ~`，然后重启 agent。已有的 `agent.yml`、`agent.env`、`certs/` 不受影响。

两种管理方式**二选一**：

```bash
# A. 启停脚本（适合手动开关；登录后需要自己 start）
cp ~/relay/agent.env.example ~/relay/agent.env && vi ~/relay/agent.env      # 填密码（文件已是 600）
~/relay/bin/agent.sh start       # 等到连上 server 才返回；server 不可达时提示"未连接"，后台会一直重试
~/relay/bin/agent.sh status      # 进程状态 + 最近一次连接事件
~/relay/bin/agent.sh stop | restart | logs

# B. launchd（登录后自动启动，崩溃自动拉起）
cp ~/relay/deploy/com.relay.agent.plist ~/Library/LaunchAgents/               # 修改 /Users/me、JDK 路径、密码
chmod 600 ~/Library/LaunchAgents/com.relay.agent.plist
launchctl bootstrap gui/$(id -u) ~/Library/LaunchAgents/com.relay.agent.plist
tail -f ~/relay/logs/relay-agent.log         # 看到 "connected to server ..." 即成功
```

在 macOS 上用脚本启动时，会自动附带 `caffeinate -i -w <pid>`，agent 运行期间阻止系统空闲休眠。设置 `RELAY_CAFFEINATE=0` 可以关掉。

- JDK 路径：`/usr/libexec/java_home -v 21`
- 内部平台的证书一般由公司根 CA 签发。默认（`upstream-tls.enabled: false`）使用 **Mac 上运行 agent 的那个 JDK** 的 cacerts。公司根 CA 已经导入这个 cacerts 的话，不需要额外配置。启动日志 `upstream TLS trust: JVM default <路径>` 会打出实际读取的文件；再配上 `expect-ca-subject`，找不到这张 CA 时会直接打 ERROR。要单独指定一个 truststore 时，把开关改成 `true`，详见 `agent.example.yml`。
- Mac 休眠或断网时：消息在 Linux 上排队（重启 server 前不会丢），转发请求立即返回 503。两种方式都会用 `caffeinate -i` 阻止空闲休眠，但合盖仍然会休眠。
- 同一台 Mac 只能运行一个 agent（文件锁 `~/.relay/agent.lock`）。

## 5. Power Automate（OneDrive → Teams）

agent 把每条消息写成 OneDrive 目录下的一个 JSON 文件：

```json
{"id":"0a2151...","caller":"security-dashboard","target":"ops","title":"构建失败","text":"job xxx failed","level":"error","createdAt":"2026-11-27T16:28:51.540Z"}
```

文件先在 OneDrive 之外写完整，再移动进 outbox，所以云端看到的始终是"新建了一个完整的 .json 文件"。

在 Power Automate 里新建一个"自动化云端流"：

1. **触发器**：OneDrive for Business →"When a file is created (properties only)"，文件夹选 `teams-outbox`。
2. **Get file content**（OneDrive for Business），File 选触发器输出的文件标识（Id）。
3. **Parse JSON**，Content 用上一步的 File Content，Schema：
   ```json
   {"type":"object","properties":{"id":{"type":"string"},"caller":{"type":"string"},"target":{"type":"string"},
    "title":{"type":"string"},"text":{"type":"string"},"level":{"type":"string"},"createdAt":{"type":"string"}},
    "required":["id","target","text"]}
   ```
4. **Switch** on `target`：每个 case 对应一个群，例如 `ops`、`dev`。
5. 每个 case 里加 **Post message in a chat or channel**（Teams）：Post as 选 Flow bot，Post in 选 Group chat 或 Channel。Message 用表达式，把纯文本里的换行换成 `<br>`：
   ```
   <b>@{body('Parse_JSON')?['title']}</b><br>@{replace(body('Parse_JSON')?['text'], decodeUriComponent('%0A'), '<br>')}
   ```
   接口约定 `text` 是带 `\n` 的纯文本（见 [docs/teams-alert-api.md](docs/teams-alert-api.md)），所以换行要在 Flow 里转换。
6. **Delete file**（OneDrive for Business），File 用同一个 Id。删除这一步很重要：agent 靠"文件有没有被删掉"来判断 Flow 是否在正常工作。

可选：在触发器设置里加一个 trigger condition，只处理 `.json` 结尾的文件，字段名以设计器里触发器输出为准。

延迟主要取决于触发器的轮询间隔（通常 1 到几分钟，和许可证有关）。如果文件超过 `stuck-alert`（默认 10 分钟）还没被删除，agent 会打 WARN 日志，server 的 `/api/status` 里也能看到 `outbox.stuckFiles`。

如果公司开放了 Teams Workflows 的 webhook，把 `sink.type` 改成 `webhook` 即可，消息会直接以 Adaptive Card 发送，几乎没有延迟。

## 6. 调用方式

业务服务的接入说明是两份独立文档，可以直接交给 Claude 去改对应的服务：

- **[docs/teams-alert-api.md](docs/teams-alert-api.md)**：发 Teams 告警。包括接口、错误处理和重试规则，以及 Java、Python、Shell 客户端示例。
- **[docs/api-forwarding.md](docs/api-forwarding.md)**：安全看板拉取各平台数据。包括架构约束（定时同步、本地存储，不实时穿透）、URL 改法、只读路由表、各平台取数示例、同步任务示例和错误处理。

下面是简要说明。

### 发 Teams 消息

```bash
curl -s -H "X-Relay-Token: $TOKEN" -H 'Content-Type: application/json' \
  http://127.0.0.1:8080/api/messages \
  -d '{"target":"ops","title":"构建失败","text":"job foo #123 failed","level":"error","idempotencyKey":"foo-123-failed"}'
# 202 {"id":"...","status":"QUEUED","duplicate":false}

curl -s -H "X-Relay-Token: $TOKEN" http://127.0.0.1:8080/api/messages/<id>
# {"status":"DELIVERED","attempts":1,...}    QUEUED | INFLIGHT | DELIVERED | FAILED | EXPIRED
```

| 字段 | 说明 |
|---|---|
| `target` | 必填，`[A-Za-z0-9_.-]{1,100}`，Flow 按它路由到不同的群 |
| `text` | 必填，最长 20000 字符 |
| `title`、`level` | 可选；`level` 默认 `info`，webhook 出口按它设置卡片颜色（error / warning / success） |
| `idempotencyKey` | 可选；同一调用方重复提交相同的 key 返回 200 和同一条消息，不会重复发送 |

> 在 Windows 命令行里直接用 `-d '中文'` 时，参数可能会被转成 GBK。中文内容请用 `--data-binary @file.json` 发送 UTF-8 文件。Linux 和 Mac 不受影响。

### 拉取安全平台数据

把原来的地址前缀换掉即可，method、路径、查询串、请求头、请求体都会原样转发。看板应该由后台定时任务拉取数据存进本地库，不要在用户请求里实时调用（原因见 [docs/api-forwarding.md](docs/api-forwarding.md) 第 1 节）。

```bash
# 原来：https://sonar.internal.company.com/api/measures/component?...
curl -s -H "X-Relay-Token: $TOKEN" -H "Authorization: Bearer $SONAR_TOKEN" \
  "http://127.0.0.1:8080/proxy/sonarqube/api/measures/component?component=foo&metricKeys=vulnerabilities,security_hotspots"

# Black Duck：换 token 是白名单里唯一允许的 POST
curl -s -X POST -H "X-Relay-Token: $TOKEN" -H "Authorization: token $BLACKDUCK_API_TOKEN" \
  http://127.0.0.1:8080/proxy/blackduck/api/tokens/authenticate
```

转发链路自身出错时返回 JSON，并带 `X-Relay-Error` 头，便于和上游返回的错误区分：

| 状态码 | `error` | 含义 |
|---|---|---|
| 401 | `unauthorized` | 缺少令牌或令牌错误 |
| 403 | `forbidden` | 这个调用方不允许使用该路由（server 侧的 `callers[].routes`） |
| 403 | `forbidden_by_agent` | agent 白名单拒绝：路由不存在、方法不允许、路径被禁止、可疑路径 |
| 413 | `agent_error` | 请求体超过路由的 `max-request-body` |
| 429 | `agent_error` | 超过路由的 `max-concurrent` |
| 502 | `agent_error` | agent 连不上上游 |
| 503 | `agent_unavailable` | Mac agent 不在线（转发请求不排队） |
| 504 | `upstream_timeout` / `agent_timeout` | 上游超过 `response-timeout` / agent 超时 |

### 白名单

白名单只配置在 **Mac 端**：`agent.yml` 里的 `relay.agent.routes`，或者用 Mac 本机控制台维护的 `routes.yml`（见第 9 节）。server 只能指定路由名，不能指定任意 URL。每个请求依次检查：

1. 方法是否在 `allow-methods` 中（默认只有 GET 和 HEAD）；
2. 路径做一次百分号解码，然后拒绝包含 `..`、`//`、`\`、`;`、残留 `%`（二次编码）或控制字符的路径；
3. 匹配到任何一条 `deny-paths` 就拒绝（大小写不敏感，所以 `/SCRIPT`、`/%73cript` 都能拦住）；
4. 如果配置了 `allow-paths`，必须至少匹配其中一条；
5. 如果这个方法配置了 `method-paths`，路径必须匹配其中一条。例如 `POST: [/api/tokens/authenticate]` 表示 POST 只能用来换 token，其余接口仍然只能读。

示例配置是**只读**的：所有平台只开放 GET 和 HEAD，再按 `method-paths` 单独开放查询用的 POST（Black Duck 换 token、Coverity 的 issue 查询）。新增平台或接口时只改 `agent.yml`，不需要改代码。server 端的 `callers[].routes` 还控制哪个调用方能用哪条路由。

其他按路由配置的项：`strip-headers` / `inject-headers`（凭证可以只放在 Mac 上）、`rewrite-location`、`rewrite-body-urls`（Blackduck、Jenkins 这类在 JSON 里返回绝对 URL 的系统）、`response-timeout`、`max-request-body`、`max-concurrent`。

## 7. 语义与限制

- **消息队列在内存里**：server 重启会丢失未送达的消息（这是有意的取舍）。Mac 离线不会丢消息，消息会排队，最多保留 `ttl`（默认 24 小时）。
- **投递是"至少一次"**：如果 ACK 丢失，消息会被重发。agent 会按消息 id 去重（记住最近 1 万条），所以正常情况下不会重复。但如果 agent 在写完文件、发出 ACK 之前重启，可能会多发一条。
- **转发不排队**：Mac 不在线时立即返回 503，不会自动重试。看板应该定时同步、保留上一次的数据，所以 Mac 短暂离线时，看板只是数据旧一些。
- **流式传输与流控**：请求体和响应体都按 64KB 分块传输，每个流有独立的 1MB 窗口。慢的调用方只会拖慢自己的请求，不会让两端内存暴涨，也不会阻塞其他请求。
- 调用方认证只认 `X-Relay-Token` 请求头。
- 不支持通过代理做 WebSocket 或 HTTP upgrade，上游只支持 HTTP/1.1。
- `rewrite-body-urls` 需要把整个 JSON 响应读进内存，上限 32MB（`relay.server.proxy.rewrite-max-body`）。
- 同时只允许一个 agent。如果有第二个合法 agent 连上来，会把前一个顶掉。

## 8. 运维

- `GET http://127.0.0.1:8080/api/status`（不需要令牌）：agent 是否在线、连接时间、在途转发数、各状态的消息数、OneDrive outbox 积压情况。
- 审计日志（logger `relay.audit`）：每个转发请求都会记录 caller、路由、method、路径、状态码、字节数、耗时。拒绝的请求记为 `DENY` 并带上原因。两端都会记录。
- **证书到期提醒**：Mac 端每 12 小时检查 agent 证书、server 证书和 CA。剩余不到 30 天时，发到 `relay.agent.cert-expiry.alert-target` 指定的 Teams 群，不到 7 天升为紧急。这个提醒不经过 server，连不上 server 时也能发。两端启动时还会把每张证书的有效期打到日志里。详见 [docs/mtls.md](docs/mtls.md) 的"到期提醒"。
- agent 断线后会自动重连（1s 起指数退避，最长 60s）。连接 60 秒无任何帧会判定为僵尸连接并主动断开。

## 9. 管理页面

有两个页面，用的是同一套前端，界面可以在英文和中文之间切换（默认跟随浏览器语言）：

| | Linux server 管理页面 | Mac 本机控制台 |
|---|---|---|
| 地址 | `http://127.0.0.1:8080/admin/`（对外通过 nginx） | `http://127.0.0.1:8090/admin/`，只能在这台 Mac 上打开 |
| 登录 | 管理员令牌（`relay.server.admin.users`），分 admin（可修改）和 viewer（只读） | 控制台令牌，`~/relay/bin/agent.sh console` 自动带上 |
| 监控 | agent 连接、消息队列、OneDrive 积压、证书到期、Teams 消息列表、转发审计 | 到 server 的连接、消息出口、证书、转发审计（Mac 视角，含白名单拒绝原因） |
| 修改 | **调用方**：新建、修改路由权限、轮换令牌、删除 | **白名单**：增删改路由、规则测试、连通性测试 |
| 白名单 | **只读**（agent 上报） | 可修改 |

**为什么白名单只能在 Mac 上改**：Linux server 即使被攻破，也只能调用 Mac 白名单里开放的只读接口。如果在 server 的页面上能改白名单，攻破 server 的人就能先打开 Jenkins 的 `/script` 再远程执行代码。所以 server 的页面只显示 Mac 上报的白名单，不提供修改。

### 共同的行为

- **立即生效**：保存后马上替换内存里的规则，不需要重启。正在进行的请求不受影响。
- **配置文件**：页面第一次保存时生成 `callers.yml`（server）或 `routes.yml`（Mac），放在 `~/relay/` 下，权限 600。之后以这个文件为准，`server.yml` / `agent.yml` 里原来的 `callers` / `routes` 不再生效（启动日志会提示）。文件每次都整体重写，手写的注释不会保留。
- **历史版本和回滚**：每次保存都在 `~/relay/config-history/` 留一份完整副本（保留最近 20 份），页面上可以看与当前的差异、一键回滚。第一次保存前会先存一份"导入"版本，可以回滚到页面接管之前。
- **变更记录**：谁、什么时候、改了什么，记在 `config-history/<文件名>/changes.jsonl`，同时写进审计日志 `relay.audit`（`CONFIG` 开头）。
- **转发审计**：页面显示内存里最近 2000 条（重启清空），只记录路径，不记录查询串。完整记录仍然在日志里。

### 启用 Linux server 管理页面

默认关闭（没有配置管理员时，`/admin/api/**` 一律 404）。

```bash
# 1. 生成管理员令牌（交给管理员本人保管，server 上只存 SHA-256）
TOKEN=$(openssl rand -hex 24); echo "$TOKEN"
printf '%s' "$TOKEN" | sha256sum | cut -d' ' -f1   # 填到 server.env 的 ADMIN_OPS_TOKEN_SHA256
```

```yaml
# 2. server.yml
relay:
  server:
    admin:
      users:
        - name: ops-admin                               # 变更记录里显示的操作人
          token-sha256: ${ADMIN_OPS_TOKEN_SHA256}
          role: admin                                   # admin：可以修改调用方；viewer：只读
```

3. 重启 server，再配置 nginx，让大家从浏览器访问。**只转发 `/admin/`，不要把 `/proxy/` 和 `/api/` 暴露出去**（它们只给本机服务用）：

```nginx
location /relay-admin/ {
    proxy_pass http://127.0.0.1:8080/admin/;
    # 建议：只对运维网段开放
    # allow 10.0.0.0/8; deny all;
}
```

页面里的地址都是相对路径，放在 `/relay-admin/` 这样的前缀后面也能用。nginx 已经是 https 时，令牌在传输中是加密的；如果只有 http，令牌在网络上是明文，建议至少限制来源网段。

调用方令牌（`X-Relay-Token`）不能用来登录管理页面，管理员令牌也不能用来转发或发消息。

### 打开 Mac 本机控制台

agent 启动后自动开启，只监听 `127.0.0.1:8090`（配置成其他地址时 agent 拒绝启动）。

```bash
~/relay/bin/agent.sh console      # 在默认浏览器里打开控制台（地址里带着令牌）
```

- 控制台令牌在 agent 第一次启动时生成，保存在 `~/.relay/console-token`（600）。删掉这个文件再重启 agent 就会换一个新令牌。
- 防护：只接受 `Host` 为 127.0.0.1 / localhost 的请求（防止恶意网页通过 DNS rebinding 访问）；修改类请求不接受来自其他网页的 `Origin`；接口必须带令牌请求头，其他网页无法替你发请求。
- **注入的凭证**：凭证类的请求头（Authorization、API-Key、token、secret 等）在控制台里必须写成 `${环境变量名}`，真实值放在 `agent.env` 里（改完重启 agent）。控制台和 `routes.yml` 里都只有占位符，没有明文；引用了没设置的环境变量时不能保存。
- **规则测试**：输入方法和路径，显示放行还是拒绝、命中了哪条规则、实际会请求的上游地址。编辑路由时可以直接用还没保存的草稿测试。
- **连通性测试**：从 Mac 实际请求一次平台（只允许 GET / HEAD，同样受白名单约束，不显示响应内容），用来排查 DNS、证书（PKIX）、认证问题。
- 不需要控制台时，在 `agent.yml` 里设置 `spring.main.web-application-type: none`。
- 端口不是 8090 时，用 `RELAY_CONSOLE_PORT=<端口> ~/relay/bin/agent.sh console` 打开。

## 10. 测试情况

在本机（Windows，JDK 21）用一个模拟的内部 API 做了端到端测试，server 和 agent 是两个独立进程，走真实的 mTLS 连接：

- **消息**：agent 离线时排队、连上后送达；幂等键；参数校验；调用方权限；OneDrive 文件内容（UTF-8、ISO 时间）；webhook 出口发出 Adaptive Card；webhook 返回 404 后按退避重试。
- **转发**：路径和查询串原样保留；请求头透传、剥离和注入；`Location` 和 JSON 响应体改写（包括 `\/` 转义形式）；七种路径绕过写法全部被拦截；方法限制、`allow-paths`、`method-paths`（POST 只放行指定路径）、调用方 ACL；上游超时返回 504；上游 404 原样返回。
- **大文件和流控**：150MB 上传、chunked 上传、300MB 下载，sha256 全部一致（约 260MB/s）。调用方限速 2MB/s 下载 300MB 时，两端 GC 后的堆只增加约 4MB；同时其他请求的延迟约 5ms。20 个并发请求按 `max-concurrent` 正确返回 429；调用方断开后，agent 立即取消上游调用。
- **mTLS**：不带证书、其他 CA 签发的证书、CN 不对的证书、服务器名不匹配，全部被拒绝（详见 docs/mtls.md）。
- **可靠性**：agent 单实例锁；server 重启后 agent 按指数退避自动重连。
- **启停脚本**：start、重复 start、status（返回码 3 表示没在运行）、restart 后 agent 自动重连、stop；密码错误导致启动失败时，打印根因并返回 1；pid 文件残留时能正确识别。在 Git Bash 下测试，SIGTERM 优雅关闭这一项需要在 Linux 或 Mac 上再确认。
- **证书到期提醒**：用有效期 5 天的 server/agent 证书和 20 天的 CA 测试，三张证书各发了一条 Teams 提醒（server 和 agent 证书是 error，CA 是 warning）。检查间隔设为 5 秒，`repeat-every` 设为 24 小时时，重复检查不会重复提醒。server 不在线时重启 agent，仍然能用缓存的证书链提醒 server 证书。
- **虚拟线程**：运行期间没有普通的 boundedElastic 线程，写文件的操作跑在虚拟线程上。
- **看板同步示例**（docs/api-forwarding.md 第 5、7 节的代码）：通过 relay 对一个仿 Black Duck 的模拟服务实际跑通。token 只换一次，250 个项目分 3 页拉完，响应里的 href 已改写成代理地址；向白名单外的路径发 POST 被拦截；平台自己的 401 原样返回，不带 `X-Relay-Error`。
- **管理页面**（69 项自动化测试，真实的 server + agent 进程）：
  - 登录与权限：没有令牌、用调用方令牌登录、viewer 修改都被拒绝；管理员令牌不能用来发消息；页面带 CSP 等安全响应头。
  - 调用方：新建后令牌立即可用、`callers.yml` 里没有令牌原文；修改路由权限、关闭发消息、轮换令牌（旧令牌立即 401）、删除都立即生效；重名 409、非法名称 400；回滚到旧版本后旧令牌恢复可用；变更记录里有操作人和内容；server 重启后从 `callers.yml` 加载。
  - Mac 控制台安全：没有令牌 401；伪造 Host（DNS rebinding）403；其他网页的 Origin 发修改请求 403；server 的管理员令牌在控制台无效；只监听 127.0.0.1；配置成 0.0.0.0 时拒绝启动。
  - 白名单：明文凭证、引用未设置的环境变量、非法路径规则、非 http 地址都不能保存；保存后 server 立即能用新路由，上游收到的注入头是环境变量的真实值，而 `routes.yml` 和历史版本里只有占位符；server 的只读页面立即看到新路由；删除后返回 `403 forbidden_by_agent`，回滚后恢复；agent 重启后从 `routes.yml` 加载。
  - 规则测试和连通性测试：deny 规则、method-paths 放行和拒绝、`%2e%2e` 路径穿越、未保存的草稿；连通性测试能区分可达（200）和不可达（DNS 错误），POST 和白名单外的路径被拒绝。
  - 中英文：同一个接口按 `Accept-Language` 返回英文或中文提示，默认英文。
  - 原有的 34 项端到端测试在改动后仍然全部通过；在浏览器里实际看过两个页面的英文和中文界面。
- **接入文档里的示例**：Java 示例在 Spring 7 下编译通过。`TeamsAlertClient` 实测了四种情况：relay 不在线时重试 3 次后放弃且不抛异常；令牌为空时不发请求；重复的 key 只入队一次、text 被截断；令牌错误时不重试。Python 告警示例在一个 requests 替身上跑通；Python 转发示例和 Shell 示例只做了语法检查（本机没有 requests 和 jq）。

没有单元测试，也没有在真实的 macOS、OneDrive、Power Automate 和公司内部系统上测过。第一次部署时请按第 5 节逐项确认。
