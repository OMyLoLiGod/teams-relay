# relay

服务器网段访问不了 Teams。relay 让服务器上的服务也能往 Teams 群里发消息：它运行在办公网的一台 Mac 上，由 Mac 主动连接服务器。

服务调用本机 API `http://127.0.0.1:8080/api/messages` → server 排队 → 通过 mTLS 连接推给 Mac agent → agent 写入 OneDrive（或调用 Teams Workflow webhook）→ Power Automate 发到指定群。

```
Linux                                                       Mac
┌───────────────────────────────┐                     ┌──────────────────────────────┐
│ 服务A/B/C                      │                     │ relay agent                  │
│   │ HTTP + X-Relay-Token       │   mTLS WebSocket    │                              │
│   ▼                            │◀────────────────────┤  消息 → OneDrive outbox ────┼──▶ OneDrive ─▶ Power Automate ─▶ Teams
│ relay server 127.0.0.1:8080    │  (Mac 主动连接      │        (或 Teams webhook)    │
│   + mTLS 监听 0.0.0.0:8443      │   Linux:8443)       │                              │
└───────────────────────────────┘                     └──────────────────────────────┘
```

- 一个可执行 jar，两种模式：`java -jar relay.jar server` / `java -jar relay.jar agent`
- Java 21、Spring Boot 4.2（WebFlux / Reactor Netty）、Lombok；没有数据库。少量阻塞操作（写 OneDrive 文件）在虚拟线程上执行
- 只需要一条网络连通：**Mac → Linux:8443**。Linux 不需要访问 Mac 或公网

## 目录

```
src/main/java/com/relay/
  protocol/   两端共享的帧协议（类型、头部 JSON、编解码）
  transport/  WebSocket 连接、心跳
  tls/        keystore 加载、证书 CN 校验、到期提醒
  server/     Linux 端：调用方认证、消息队列、agent 管理
  agent/      Mac 端：连接/重连、消息出口（OneDrive / webhook）、证书到期提醒
config/       server.example.yml、agent.example.yml
bin/          server.sh、agent.sh（start|stop|restart|status|logs），relayctl.sh（共用实现）
deploy/       linux/（systemd 备用、server.env 模板）、mac/（launchd plist、agent.env 模板）
scripts/      gen-certs.sh（mTLS 证书）
src/assembly/ 两个部署包（server / agent tar.gz）的打包描述：文件权限、LF 换行
docs/
  mtls.md              证书生成、分发、续期、排错的详细步骤
  teams-alert-api.md   【给业务服务】如何发 Teams 告警（可直接交给 Claude 改服务）
```

## 1. 构建

```bash
mvn -B package -DskipTests        # 需要 JDK 21 + Maven 3.9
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
- Mac 休眠或断网时：消息在 Linux 上排队（重启 server 前不会丢）。两种方式都会用 `caffeinate -i` 阻止空闲休眠，但合盖仍然会休眠。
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

业务服务的接入说明是一份独立文档，可以直接交给 Claude 去改对应的服务：

- **[docs/teams-alert-api.md](docs/teams-alert-api.md)**：发 Teams 告警。包括接口、错误处理和重试规则，以及 Java、Python、Shell 客户端示例。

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

## 7. 语义与限制

- **消息队列在内存里**：server 重启会丢失未送达的消息（这是有意的取舍）。Mac 离线不会丢消息，消息会排队，最多保留 `ttl`（默认 24 小时）。
- **投递是"至少一次"**：如果 ACK 丢失，消息会被重发。agent 会按消息 id 去重（记住最近 1 万条），所以正常情况下不会重复。但如果 agent 在写完文件、发出 ACK 之前重启，可能会多发一条。
- 调用方认证只认 `X-Relay-Token` 请求头。
- 同时只允许一个 agent。如果有第二个合法 agent 连上来，会把前一个顶掉。

## 8. 运维

- `GET http://127.0.0.1:8080/api/status`（不需要令牌）：agent 是否在线、连接时间、各状态的消息数、OneDrive outbox 积压情况。
- **证书到期提醒**：Mac 端每 12 小时检查 agent 证书、server 证书和 CA。剩余不到 30 天时，发到 `relay.agent.cert-expiry.alert-target` 指定的 Teams 群，不到 7 天升为紧急。这个提醒不经过 server，连不上 server 时也能发。两端启动时还会把每张证书的有效期打到日志里。详见 [docs/mtls.md](docs/mtls.md) 的"到期提醒"。
- agent 断线后会自动重连（1s 起指数退避，最长 60s）。连接 60 秒无任何帧会判定为僵尸连接并主动断开。

## 9. 测试情况

在本机（Windows，JDK 21）做了端到端测试，server 和 agent 是两个独立进程，走真实的 mTLS 连接：

- **消息**：agent 离线时排队、连上后送达；幂等键；参数校验；调用方权限；OneDrive 文件内容（UTF-8、ISO 时间）；webhook 出口发出 Adaptive Card；webhook 返回 404 后按退避重试。
- **mTLS**：不带证书、其他 CA 签发的证书、CN 不对的证书、服务器名不匹配，全部被拒绝（详见 docs/mtls.md）。
- **可靠性**：agent 单实例锁；server 重启后 agent 按指数退避自动重连。
- **启停脚本**：start、重复 start、status（返回码 3 表示没在运行）、restart 后 agent 自动重连、stop；密码错误导致启动失败时，打印根因并返回 1；pid 文件残留时能正确识别。在 Git Bash 下测试，SIGTERM 优雅关闭这一项需要在 Linux 或 Mac 上再确认。
- **证书到期提醒**：用有效期 5 天的 server/agent 证书和 20 天的 CA 测试，三张证书各发了一条 Teams 提醒（server 和 agent 证书是 error，CA 是 warning）。检查间隔设为 5 秒，`repeat-every` 设为 24 小时时，重复检查不会重复提醒。server 不在线时重启 agent，仍然能用缓存的证书链提醒 server 证书。
- **虚拟线程**：运行期间没有普通的 boundedElastic 线程，写文件的操作跑在虚拟线程上。
- **接入文档里的示例**：Java 示例在 Spring 7 下编译通过。`TeamsAlertClient` 实测了四种情况：relay 不在线时重试 3 次后放弃且不抛异常；令牌为空时不发请求；重复的 key 只入队一次、text 被截断；令牌错误时不重试。Python 告警示例在一个 requests 替身上跑通；Shell 示例只做了语法检查（本机没有 jq）。

没有单元测试，也没有在真实的 macOS、OneDrive 和 Power Automate 上测过。第一次部署时请按第 5 节逐项确认。
