# mTLS 证书生成与配置

Linux server 和 Mac agent 之间的 WebSocket 连接使用**双向 TLS（mTLS）**：

- Mac agent 校验 Linux server：证书由自建 CA 签发，证书 SAN 里的主机名与 `server-url` 一致，CN 等于 `relay-server`。
- Linux server 校验 Mac agent：证书由自建 CA 签发，CN 等于 `relay-agent`。

只信任自建 CA，所以公司内其他证书（哪怕是公司 CA 签发的）都连不上。

```
                 自建 CA (ca.key 离线保管, 10 年)
                 ├── server 证书  CN=relay-server  SAN=<Linux 主机名/IP>  EKU=serverAuth   (2 年)
                 └── agent 证书   CN=relay-agent                         EKU=clientAuth   (2 年)

Linux:  server.p12 (server 私钥+证书链)   truststore.p12 (只含 CA 证书)
Mac:    agent.p12  (agent 私钥+证书链)    truststore.p12 (只含 CA 证书)
```

> 算法：EC P-256 + SHA-256，TLS 1.3/1.2。JDK 21 与 OpenSSL 3 都原生支持。

---

## 方式一：脚本一键生成（推荐）

需要 `openssl`（1.1.1+ 或 3.x）和 `keytool`（JDK 自带）。在 Mac 上运行即可（Linux 也行）。

脚本在**当前目录**下读写 `certs/`，以后续期也要回到这个目录执行。所以先建一个专门存放 CA 的目录。不要在项目源码目录或 relay 的安装目录（`~/relay`）里执行，否则 CA 私钥会和运行时的证书混在一起：

```bash
mkdir -p ~/relay-ca && cd ~/relay-ca
# 参数是 agent 连接 server 时用的主机名/IP，可以写多个。必须和 relay.agent.server-url 里的主机一致。
~/relay/scripts/gen-certs.sh init relay-linux.company.com 10.20.30.40     # Mac 部署包里自带
# 在源码目录里执行时，脚本路径写 <源码目录>/scripts/gen-certs.sh；也可以用 OUT_DIR=/某个目录 指定输出位置
```

输出：

```
certs/
├── ca/ca.key            ← CA 私钥：离线保管（U 盘 / 密码管理器），只有续期时才用
├── ca/ca.crt
├── server/server.p12    ← 拷到 Linux
├── server/truststore.p12← 拷到 Linux
├── agent/agent.p12      ← 留在 Mac
├── agent/truststore.p12 ← 留在 Mac
└── passwords.env        ← 三个 keystore 的随机密码
```

然后跳到下面的[分发](#分发与权限)。

---

## 方式二：手动逐步生成

和脚本做的事情完全一样，方便理解每一步，或者在没有 bash 的环境里执行。

> Windows Git Bash 下执行需要先 `export MSYS_NO_PATHCONV=1`，否则 `-subj "/CN=..."` 会被改写成路径。

### 0. 准备

```bash
mkdir -p certs/{ca,server,agent} && cd certs
SERVER_P12_PASSWORD=$(openssl rand -hex 16)
AGENT_P12_PASSWORD=$(openssl rand -hex 16)
TRUSTSTORE_PASSWORD=$(openssl rand -hex 16)
echo "SERVER_P12_PASSWORD=$SERVER_P12_PASSWORD"   >  passwords.env
echo "AGENT_P12_PASSWORD=$AGENT_P12_PASSWORD"     >> passwords.env
echo "TRUSTSTORE_PASSWORD=$TRUSTSTORE_PASSWORD"   >> passwords.env
chmod 600 passwords.env
```

### 1. 创建自建 CA

```bash
openssl req -x509 -new -sha256 -days 3650 -nodes \
  -newkey ec -pkeyopt ec_paramgen_curve:prime256v1 \
  -keyout ca/ca.key -out ca/ca.crt \
  -subj "/CN=Relay Private CA" \
  -addext "basicConstraints=critical,CA:TRUE,pathlen:0" \
  -addext "keyUsage=critical,keyCertSign,cRLSign" \
  -addext "subjectKeyIdentifier=hash"
chmod 600 ca/ca.key
```

| 参数 | 含义 |
|---|---|
| `-x509 -days 3650` | 直接生成自签名证书，有效期 10 年 |
| `-nodes` | 私钥不加密（文件本身要妥善保管，见下文） |
| `CA:TRUE,pathlen:0` | 是 CA，但不能再签发下级 CA |
| `keyCertSign,cRLSign` | 只能用来签证书 |

### 2. 创建 truststore（只包含这个 CA）

```bash
keytool -importcert -noprompt -alias relay-ca -file ca/ca.crt \
  -keystore server/truststore.p12 -storetype PKCS12 -storepass "$TRUSTSTORE_PASSWORD"
cp server/truststore.p12 agent/truststore.p12
```

> 用 keytool 而不是 `openssl pkcs12 -nokeys` 生成：Java 只认 keytool 写入的"受信任证书"条目。

### 3. 签发 server 证书（Linux）

```bash
cat > server.ext <<'EOF'
basicConstraints=critical,CA:FALSE
keyUsage=critical,digitalSignature
extendedKeyUsage=serverAuth
subjectKeyIdentifier=hash
authorityKeyIdentifier=keyid,issuer
subjectAltName=DNS:relay-linux.company.com,IP:10.20.30.40
EOF

openssl req -new -nodes -newkey ec -pkeyopt ec_paramgen_curve:prime256v1 \
  -keyout server.key -out server.csr -subj "/CN=relay-server"

openssl x509 -req -sha256 -days 730 -in server.csr \
  -CA ca/ca.crt -CAkey ca/ca.key -CAcreateserial \
  -extfile server.ext -out server/server.crt
```

- **`subjectAltName` 必须包含 agent 实际连接用的主机名或 IP**。agent 做主机名校验时只看 SAN，不看 CN。连接地址如果写 IP，就要写 `IP:`；写域名就要写 `DNS:`。
- `CN=relay-server` 是给 agent 做额外校验用的（配置项 `relay.agent.expected-server-cn`）。

### 4. 签发 agent 证书（Mac）

```bash
cat > agent.ext <<'EOF'
basicConstraints=critical,CA:FALSE
keyUsage=critical,digitalSignature
extendedKeyUsage=clientAuth
subjectKeyIdentifier=hash
authorityKeyIdentifier=keyid,issuer
EOF

openssl req -new -nodes -newkey ec -pkeyopt ec_paramgen_curve:prime256v1 \
  -keyout agent.key -out agent.csr -subj "/CN=relay-agent"

openssl x509 -req -sha256 -days 730 -in agent.csr \
  -CA ca/ca.crt -CAkey ca/ca.key -CAcreateserial \
  -extfile agent.ext -out agent/agent.crt
```

server 只接受 `CN=relay-agent` 的证书（配置项 `relay.server.agent-listener.allowed-cn`）。同一个 CA 签发、但 CN 不同的证书会被拒绝，返回 403。

### 5. 打包成 PKCS12，删除散落的私钥

```bash
openssl pkcs12 -export -name server -inkey server.key -in server/server.crt -certfile ca/ca.crt \
  -out server/server.p12 -passout "pass:$SERVER_P12_PASSWORD"
openssl pkcs12 -export -name agent -inkey agent.key -in agent/agent.crt -certfile ca/ca.crt \
  -out agent/agent.p12 -passout "pass:$AGENT_P12_PASSWORD"
chmod 600 server/server.p12 agent/agent.p12
rm -f server.key server.csr agent.key agent.csr server.ext agent.ext   # 私钥只保留在 p12 里
```

### 6. 检查

```bash
openssl verify -CAfile ca/ca.crt server/server.crt agent/agent.crt      # 都应输出 OK
openssl x509 -in server/server.crt -noout -subject -enddate -ext subjectAltName,extendedKeyUsage
openssl x509 -in agent/agent.crt  -noout -subject -enddate -ext extendedKeyUsage
keytool -list -keystore server/server.p12 -storetype PKCS12 -storepass "$SERVER_P12_PASSWORD"   # PrivateKeyEntry
keytool -list -keystore server/truststore.p12 -storetype PKCS12 -storepass "$TRUSTSTORE_PASSWORD" # trustedCertEntry
```

---

## 分发与权限

| 文件 | 放到 | 权限 |
|---|---|---|
| `server/server.p12`、`server/truststore.p12` | Linux：botuser 的 `~/relay/certs/` | 属于 botuser，`chmod 600` |
| `agent/agent.p12`、`agent/truststore.p12` | Mac：`~/relay/certs/` | `chmod 600` |
| `ca/ca.key`、`ca/ca.crt` | **离线**（不要放在 Linux 或 Mac 的运行目录） | — |
| `passwords.env` | 把密码填进 `server.env` / `agent.env` 后删除，或存进密码管理器 | — |

拷贝到 Linux。服务器的登录流程是 pri-sys → root → botuser，所以先传到 pri-sys 的临时目录，再由 root 交给 botuser：

```bash
# 在 Mac 上：先改成 600，再用 -p 保留权限传过去（私钥不能让服务器上的其他用户读到）
chmod 600 certs/server/server.p12 certs/server/truststore.p12
scp -p certs/server/server.p12 certs/server/truststore.p12 pri-sys@relay-linux.company.com:/tmp/

# 在服务器上：pri-sys 登录 -> su - root
install -o botuser -m 600 /tmp/server.p12 /tmp/truststore.p12 ~botuser/relay/certs/
rm /tmp/server.p12 /tmp/truststore.p12
su - botuser
ls -l ~/relay/certs/          # 两个文件都应该属于 botuser，权限 -rw-------
~/relay/bin/server.sh restart # 换证书后重启生效
```

第一次部署时也是这样单独传证书，因为部署包里不含证书（见 README 第 3 节）。

## 与配置的对应关系

**Linux `~/relay/server.yml`**（相对路径相对于 `~/relay`）

```yaml
relay:
  server:
    agent-listener:
      port: 8443
      allowed-cn: relay-agent                       # = agent 证书 CN
      tls:
        key-store: certs/server.p12
        key-store-password: ${SERVER_P12_PASSWORD}
        trust-store: certs/truststore.p12
        trust-store-password: ${TRUSTSTORE_PASSWORD}
```

**Mac `agent.yml`**

```yaml
relay:
  agent:
    server-url: wss://relay-linux.company.com:8443/agent   # 主机名必须在 server 证书 SAN 里
    expected-server-cn: relay-server                       # = server 证书 CN
    tls:
      key-store: /Users/me/relay/certs/agent.p12
      key-store-password: ${AGENT_P12_PASSWORD}
      trust-store: /Users/me/relay/certs/truststore.p12
      trust-store-password: ${TRUSTSTORE_PASSWORD}
```

`${...}` 会从环境变量读取。Linux 上写在 `~/relay/server.env` 里，由 `bin/server.sh` 启动时读取。Mac 上写在 `~/relay/agent.env` 里，由 `bin/agent.sh` 读取；用 launchd 的话，写在 plist 的 `EnvironmentVariables` 里。

## 验证连接

在 Mac 上，先把 agent.p12 导出成 PEM（只用于测试，测完删除）：

```bash
openssl pkcs12 -in certs/agent/agent.p12 -nodes -out /tmp/agent.pem -passin "pass:$AGENT_P12_PASSWORD"
REQ='GET /agent HTTP/1.1\r\nHost: x\r\nConnection: Upgrade\r\nUpgrade: websocket\r\nSec-WebSocket-Version: 13\r\nSec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\n\r\n'

# 1) 带正确证书：应看到 "HTTP/1.1 101 Switching Protocols"
(printf "$REQ"; sleep 2) | openssl s_client -connect relay-linux.company.com:8443 \
  -servername relay-linux.company.com -verify_hostname relay-linux.company.com \
  -CAfile certs/ca/ca.crt -verify_return_error -quiet -cert /tmp/agent.pem -key /tmp/agent.pem

# 2) 不带证书：应看到 TLS alert（bad certificate / certificate required）
(printf "$REQ"; sleep 2) | openssl s_client -connect relay-linux.company.com:8443 \
  -servername relay-linux.company.com -CAfile certs/ca/ca.crt -quiet

rm /tmp/agent.pem
```

> 101 之后连接会挂着（它在等 HELLO），按 Ctrl+C 退出即可，不会影响正在运行的 agent。

本项目在本机做过的验证结果。两个方向都测过：

**server 校验 agent**（客户端用 openssl s_client 模拟各种证书）：

| 场景 | 结果 |
|---|---|
| 不带客户端证书 | TLS 握手失败（`bad certificate`） |
| 其他 CA 签发、CN=relay-agent | TLS 握手失败（`certificate unknown`） |
| 同一 CA 签发、CN=intruder | HTTP 403，server 日志：`rejected agent connection ... CN 'intruder' is not allowed` |
| 正确的 agent 证书 | HTTP 101，连接建立 |

**agent 校验 server**（用真实的 relay agent 连接）：

| 场景 | agent 日志 |
|---|---|
| 正确配置 | `connected to server ... (protocol 1)` |
| agent 的 truststore 换成其他 CA | `SSLHandshakeException <- ... unable to find valid certification path to requested target` |
| 用不在 server 证书 SAN 里的地址连接（局域网 IP） | `SSLHandshakeException <- ... No subject alternative names matching IP address ... found` |
| `expected-server-cn` 与 server 证书 CN 不一致 | `server certificate CN 'relay-server' does not match expected '...'`，agent 立即断开，不发 HELLO |

CN 是在 TLS 握手成功之后才检查的，所以最后一种情况下，server 日志里能看到 `agent websocket opened ... (waiting for HELLO)`，但不会出现 `agent connected`。

## 续期

### 到期提醒

- **启动时的日志**：两端启动时，都会打印 keystore 和 truststore 里每张证书（包括 CA）的有效期。剩余不到 30 天的打 WARN。
- **Mac 端的定期检查并发 Teams**：Mac 端的 agent 每 12 小时检查一次全部证书：
  - agent 证书；
  - CA（agent.p12 的证书链里，以及 truststore 里）；
  - server 证书（连接时 server 出示的证书链，会缓存到 `~/.relay/server-chain.pem`）。

  剩余不到 30 天发 warning，不到 7 天或已过期发 error（标题带【紧急】）。提醒里写明了是哪张证书、什么时候到期、怎么续期。

  在 `agent.yml` 里配置发到哪个群：

  ```yaml
  relay:
    agent:
      cert-expiry:
        alert-target: ops        # Teams target；留空 = 只写日志
        warn-before: 30d
        critical-before: 7d
        check-interval: 12h
        repeat-every: 24h        # 同一张证书最多每天提醒一次
  ```

  提醒通过 agent 本地的消息出口（OneDrive 或 webhook）发出，**不经过 server**。所以即使证书已经过期、agent 连不上 server，提醒照样能发出去。

### 续期操作

续期时沿用原来的 CA，所以**两端的 truststore 都不用换**：

```bash
cd ~/relay-ca    # 存放 CA 的目录（当初 init 的地方）
~/relay/scripts/gen-certs.sh renew-server relay-linux.company.com 10.20.30.40   # 只换 Linux 上的 server.p12
~/relay/scripts/gen-certs.sh renew-agent                                          # 只换 Mac 上的 agent.p12
```

替换文件后重启对应的进程即可。agent 会自动重连。

CA 本身 10 年后到期，到时需要重新 `init`，并且两端的 truststore 一起更换。

## 证书泄露时怎么办

没有搭建 CRL/OCSP（只有两张证书，没必要）。处理方式：

- **agent 证书泄露**：签发一张新 CN 的 agent 证书，比如 `cd ~/relay-ca && AGENT_CN=relay-agent-2 ~/relay/scripts/gen-certs.sh renew-agent`，然后把 server 的 `allowed-cn` 改成 `relay-agent-2` 并重启。旧证书会立即失效。
- **server 证书泄露**：同理，`cd ~/relay-ca && SERVER_CN=relay-server-2 ~/relay/scripts/gen-certs.sh renew-server <host>`，再把 agent 的 `expected-server-cn` 改成新值。
- **CA 私钥泄露**：删掉整个 `certs/` 目录，重新 `init`，两端所有文件全部更换。

## 常见错误

| 现象（日志） | 原因 | 处理 |
|---|---|---|
| agent: `PKIX path building failed` / `unable to find valid certification path` | agent 的 truststore 里没有签发 server 证书的那个 CA | 检查 `relay.agent.tls.trust-store` 是否用的是同一次 `init` 生成的文件 |
| agent: `No subject alternative names matching` / `hostname mismatch` | `server-url` 里的主机不在 server 证书 SAN 里 | 用 `renew-server` 重新签发，把这个主机名或 IP 加进去 |
| agent: `server certificate CN '...' does not match expected` | server 证书 CN 与 `expected-server-cn` 不一致 | 统一两者，或把 `expected-server-cn` 置空（只做 CA + 主机名校验） |
| agent: `Invalid handshake response ... 403` | agent 证书 CN 不在 server 的 `allowed-cn` 里 | 对照 server 日志 `rejected agent connection ... CN '...'` |
| agent: `bad_certificate` / `certificate_unknown` | server 不信任 agent 证书（不是同一个 CA） | 检查 server 的 truststore |
| 启动报错 `cannot load PKCS12 keystore ... keystore password was incorrect` | 密码不对 | 对照 `passwords.env` |
| 启动报错 `missing required config: ...key-store` | 配置路径没填 | 补上配置 |
