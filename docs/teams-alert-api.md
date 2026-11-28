# Teams 告警 API 接入指南

> 本文档写给"负责修改业务服务、让它发送 Teams 告警"的开发者或 AI 助手（Claude）。
> 读完就能直接改代码。relay 本身的代码和部署**不需要改动**。

## 0. 给实现者的要求（先读）

把一个服务接入 Teams 告警时，按下面的清单改，**全部做到才算完成**：

1. **配置项**：从环境变量或服务现有的配置体系读取，不要硬编码。
   | 配置 | 示例 | 说明 |
   |---|---|---|
   | `RELAY_URL` | `http://127.0.0.1:8080` | relay server 地址。默认就是这个值 |
   | `RELAY_TOKEN` | （密钥） | 这个服务专属的调用令牌，**当作密码对待** |
   | `RELAY_ALERT_TARGET` | `ops` | 发到哪个 Teams 群（见第 3 节） |
2. **令牌为空时，整个告警功能自动变成空操作**：只打一行 info 日志，不报错。这样本地开发和测试环境不需要 relay。
3. **告警失败绝不能影响业务**：
   - 不抛异常给调用方；
   - 不阻塞主流程：用异步方式，或者把超时设得很短；
   - 连接超时 2 秒，总超时 5 秒。
4. **每条告警都带 `idempotencyKey`**，并且由事件本身确定性地生成，比如 `build-<job>-<number>-failed`。同一事件重试或重复触发时，只会发一条。
5. **只在可重试的错误上重试**：连接失败、超时、429、5xx。最多 3 次，退避 1s、2s、4s，重试时 `idempotencyKey` 保持不变。400/401/403 不要重试，直接打 error 日志。
6. **内容安全**：
   - `text` 和 `title` 里不能出现密钥、令牌、密码、个人隐私信息；
   - 日志里不打印 `RELAY_TOKEN`；
   - `text` 截断到 4000 字符以内（接口上限是 20000）。
7. **防刷屏**：同一个问题持续发生时不要每次都发。按事件去重、或者合并后定时发。relay 的队列上限是 1 万条。
8. **测试**：
   - 单元测试至少覆盖三点：请求体字段正确；超长 `text` 被截断；令牌为空时不发请求。
   - 再按第 7 节手工验证一次。

## 1. 它是怎么工作的

服务器网段的服务访问不了 Teams。relay 通过办公网里的一台 Mac 中转：Mac 把消息写进 OneDrive，再由 Power Automate 发到对应的 Teams 群。

适用的服务包括服务器上的各种业务服务，以及统一安全看板本身（比如数据同步连续失败、发现新的高危问题时发通知）。

```
服务器网段                                                     办公网
你的服务 ──POST /api/messages──▶ relay server (127.0.0.1:8080)
                                      │  内存队列
                                      ▼  mTLS（Mac 主动连接）
                                 relay agent (Mac) ──▶ OneDrive ──▶ Power Automate ──▶ Teams 群
```

- 接口是**异步**的：返回 202 只代表"已入队"，不代表已经发到 Teams。
- 送达延迟通常在 **1 到几分钟**，主要取决于 Power Automate 的轮询间隔。不适合秒级告警。
- **不保证一定送达**：
  - relay server 重启会丢失还没送达的消息；
  - Mac 离线超过 24 小时，消息会过期。

  所以不要把它当作唯一的告警渠道，用于严重故障时请配合其他手段。

## 2. 接口

### 发送告警

```
POST {RELAY_URL}/api/messages
X-Relay-Token: {RELAY_TOKEN}
Content-Type: application/json; charset=utf-8

{
  "target": "ops",
  "title": "构建失败：payment-service #1234",
  "text": "阶段 unit-test 失败\n失败用例：OrderServiceTest.refund\n详情：https://jenkins.internal/job/payment-service/1234/",
  "level": "error",
  "idempotencyKey": "build-payment-service-1234-failed"
}
```

| 字段 | 必填 | 规则 |
|---|---|---|
| `target` | 是 | `[A-Za-z0-9_.-]{1,100}`，决定发到哪个群（第 3 节） |
| `text` | 是 | 纯文本，用 `\n` 换行，最长 20000 字符（建议 4000 以内）。**不要放 HTML 或 Markdown**，会原样显示 |
| `title` | 否 | 纯文本，最长 500 字符，加粗显示在第一行 |
| `level` | 否 | `info`（默认）、`warning`、`error`、`success` |
| `idempotencyKey` | 否（但要求必填，见第 0 节） | 最长 200 字符。同一个服务用同一个 key 再次提交，不会重复发送 |

### 响应

| 状态码 | 含义 | 处理方式 |
|---|---|---|
| `202` | 已入队，`{"id":"...","status":"QUEUED","duplicate":false}` | 成功 |
| `200` | 这个 `idempotencyKey` 已经提交过，返回原来那条，`"duplicate":true` | 成功，不需要再做什么 |
| `400` | 参数不合法，响应里的 `message` 字段说明原因 | 不要重试，修代码 |
| `401` | 令牌缺失或错误 | 不要重试，检查 `RELAY_TOKEN` |
| `403` | 这个令牌没有发消息的权限 | 不要重试，联系 relay 管理员 |
| `429` | 队列满了（通常是 Mac 长时间离线） | 退避重试，或者丢弃 |
| `5xx`、连接被拒绝、超时 | relay 不可用 | 退避重试，最多 3 次 |

### 查询状态（可选）

```
GET {RELAY_URL}/api/messages/{id}
X-Relay-Token: {RELAY_TOKEN}

200 {"id":"...","target":"ops","status":"DELIVERED","attempts":1,"createdAt":"...","deliveredAt":"...","lastError":null}
```

`status` 的取值：
- `QUEUED`：排队中；
- `INFLIGHT`：已交给 Mac；
- `DELIVERED`：已写入 OneDrive，之后 Flow 会发到 Teams；
- `FAILED`：重试次数用尽；
- `EXPIRED`：超过 24 小时没送达。

完结的消息只保留 1 小时，超过之后查询会返回 404。业务代码一般不需要查询状态。

> **去重窗口**：只有当 relay 还记得某条消息时（排队中，或完结后 1 小时以内），重复的 `idempotencyKey` 才会被识别出来。超过这个时间，再用同一个 key 提交会被当作新消息。

## 3. target（发到哪个群）

target 和 Teams 群的对应关系配置在 Power Automate 的 Flow 里，由 relay 管理员维护。**不要自己编造 target**，从 `RELAY_ALERT_TARGET` 配置读取。

| target | 群 | 用途 |
|---|---|---|
| `ops` | （管理员填写） | 生产告警 |
| `dev` | （管理员填写） | 构建/测试通知 |

target 写错时，relay 照样会接收（返回 202），但 Flow 里匹配不到对应的群，消息就发不出去。

## 4. Java 示例（JDK 11+，只依赖 Jackson 和 SLF4J）

```java
package com.example.alert;

import com.fasterxml.jackson.databind.ObjectMapper;   // Jackson 3 的项目改成 tools.jackson.databind.json.JsonMapper
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;

/** Teams 告警客户端：异步、失败不抛异常、只在可重试错误上重试。线程安全，全局一个实例即可。 */
public final class TeamsAlertClient {

    private static final Logger log = LoggerFactory.getLogger(TeamsAlertClient.class);
    private static final int MAX_TEXT = 4000;
    private static final int MAX_ATTEMPTS = 3;

    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();
    private final ObjectMapper json = new ObjectMapper();
    private final URI endpoint;
    private final String token;
    private final String defaultTarget;

    /** 从环境变量创建；RELAY_TOKEN 为空时客户端是空操作。 */
    public static TeamsAlertClient fromEnv() {
        return new TeamsAlertClient(
                env("RELAY_URL", "http://127.0.0.1:8080"),
                env("RELAY_TOKEN", ""),
                env("RELAY_ALERT_TARGET", "ops"));
    }

    public TeamsAlertClient(String relayUrl, String token, String defaultTarget) {
        this.endpoint = URI.create(relayUrl.replaceAll("/+$", "") + "/api/messages");
        this.token = token == null ? "" : token.trim();
        this.defaultTarget = defaultTarget;
        if (this.token.isEmpty()) {
            log.info("Teams alert disabled (RELAY_TOKEN not set)");
        }
    }

    public CompletableFuture<Void> send(String title, String text, String level, String idempotencyKey) {
        return send(defaultTarget, title, text, level, idempotencyKey);
    }

    /** 永远不会以异常结束；失败只记日志。 */
    public CompletableFuture<Void> send(String target, String title, String text, String level, String idempotencyKey) {
        if (token.isEmpty()) {
            return CompletableFuture.completedFuture(null);
        }
        try {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("target", target);
            if (title != null) {
                body.put("title", truncate(title, 500));
            }
            body.put("text", truncate(text == null ? "" : text, MAX_TEXT));
            body.put("level", level == null ? "info" : level);
            body.put("idempotencyKey", idempotencyKey);
            HttpRequest req = HttpRequest.newBuilder(endpoint)
                    .timeout(Duration.ofSeconds(5))
                    .header("X-Relay-Token", token)
                    .header("Content-Type", "application/json; charset=utf-8")
                    .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body), StandardCharsets.UTF_8))
                    .build();
            return attempt(req, idempotencyKey, 1);
        } catch (Exception e) {
            log.warn("Teams alert not sent (key={}): {}", idempotencyKey, e.toString());
            return CompletableFuture.completedFuture(null);
        }
    }

    private CompletableFuture<Void> attempt(HttpRequest req, String key, int n) {
        return http.sendAsync(req, HttpResponse.BodyHandlers.ofString())
                .handle((resp, err) -> {
                    int code = resp == null ? -1 : resp.statusCode();
                    if (err == null && (code == 200 || code == 202)) {
                        return CompletableFuture.<Void>completedFuture(null);
                    }
                    boolean retryable = err != null || code == 429 || code >= 500;
                    if (retryable && n < MAX_ATTEMPTS) {
                        Executor later = CompletableFuture.delayedExecutor(1L << (n - 1), TimeUnit.SECONDS);
                        return CompletableFuture.supplyAsync(() -> null, later)
                                .thenCompose(x -> attempt(req, key, n + 1));
                    }
                    if (err != null) {
                        log.warn("Teams alert failed after {} attempt(s) (key={}): {}", n, key, err.toString());
                    } else {
                        log.error("Teams alert rejected (key={}): HTTP {} {}", key, code, resp.body());
                    }
                    return CompletableFuture.<Void>completedFuture(null);
                })
                .thenCompose(f -> f);
    }

    private static String truncate(String s, int max) {
        return s.length() <= max ? s : s.substring(0, max - 20) + "\n…(truncated)";
    }

    private static String env(String name, String def) {
        String v = System.getenv(name);
        return v == null || v.isBlank() ? def : v;
    }
}
```

使用方式：

```java
// 启动时创建一次（Spring 项目里注册成 @Bean）
TeamsAlertClient alerts = TeamsAlertClient.fromEnv();

// 告警点：不要 join()/get()，让它在后台完成
alerts.send("构建失败：" + job + " #" + number,
            "阶段 " + stage + " 失败\n详情：" + buildUrl,
            "error",
            "build-" + job + "-" + number + "-failed");
```

Spring Boot 项目可以把三个配置放进 `application.yml`，通过 `@Value` 或 `@ConfigurationProperties` 传给构造函数：

```yaml
relay:
  url: ${RELAY_URL:http://127.0.0.1:8080}
  token: ${RELAY_TOKEN:}
  alert-target: ${RELAY_ALERT_TARGET:ops}
```

## 5. Python 示例（requests）

```python
import logging, os, threading, time
import requests

log = logging.getLogger(__name__)

class TeamsAlert:
    """异步发送，失败只记日志，不抛异常。RELAY_TOKEN 为空时是空操作。"""

    def __init__(self, url=None, token=None, target=None):
        self.endpoint = (url or os.getenv("RELAY_URL", "http://127.0.0.1:8080")).rstrip("/") + "/api/messages"
        self.token = (token if token is not None else os.getenv("RELAY_TOKEN", "")).strip()
        self.target = target or os.getenv("RELAY_ALERT_TARGET", "ops")
        if not self.token:
            log.info("Teams alert disabled (RELAY_TOKEN not set)")

    def send(self, title, text, level="info", idempotency_key=None, target=None):
        if not self.token:
            return
        body = {
            "target": target or self.target,
            "title": (title or "")[:500] or None,
            "text": text if len(text) <= 4000 else text[:3980] + "\n…(truncated)",
            "level": level,
            "idempotencyKey": idempotency_key,
        }
        body = {k: v for k, v in body.items() if v is not None}
        threading.Thread(target=self._post, args=(body,), daemon=True).start()

    def _post(self, body):
        for attempt in range(1, 4):
            try:
                r = requests.post(self.endpoint, json=body, timeout=(2, 5),
                                  headers={"X-Relay-Token": self.token})
                if r.status_code in (200, 202):
                    return
                if r.status_code != 429 and r.status_code < 500:
                    log.error("Teams alert rejected (key=%s): HTTP %s %s",
                              body.get("idempotencyKey"), r.status_code, r.text)
                    return
            except requests.RequestException as e:
                if attempt == 3:
                    log.warning("Teams alert failed (key=%s): %s", body.get("idempotencyKey"), e)
                    return
            time.sleep(2 ** (attempt - 1))

alerts = TeamsAlert()
alerts.send("构建失败：payment-service #1234", "阶段 unit-test 失败", "error",
            idempotency_key="build-payment-service-1234-failed")
```

## 6. Shell 示例（cron 任务、部署脚本）

```bash
# 依赖 curl + jq；失败不影响脚本本身的退出码
teams_alert() {   # teams_alert <level> <title> <text> <idempotencyKey>
  [ -n "${RELAY_TOKEN:-}" ] || return 0
  jq -n --arg target "${RELAY_ALERT_TARGET:-ops}" --arg level "$1" --arg title "$2" \
        --arg text "$3" --arg key "$4" \
        '{target:$target, level:$level, title:$title, text:$text, idempotencyKey:$key}' |
  curl -s -o /dev/null -w '%{http_code}' --connect-timeout 2 -m 5 --retry 2 --retry-delay 1 \
       -H "X-Relay-Token: $RELAY_TOKEN" -H 'Content-Type: application/json' \
       --data-binary @- "${RELAY_URL:-http://127.0.0.1:8080}/api/messages" >/dev/null || true
}

teams_alert error "备份失败" "$(hostname) 的数据库备份在 $(date '+%F %T') 失败" "backup-$(date +%F)-failed"
```

用 `jq` 拼 JSON，不要手写字符串拼接，否则 text 里有引号或换行时 JSON 会坏掉。

## 7. 验证

```bash
# 1) relay 是否在线；agent.connected=false 也能发，消息会排队
curl -s http://127.0.0.1:8080/api/status

# 2) 发一条测试消息（建议用测试群的 target）
curl -s -H "X-Relay-Token: $RELAY_TOKEN" -H 'Content-Type: application/json' \
  http://127.0.0.1:8080/api/messages \
  -d '{"target":"dev","title":"relay 接入测试","text":"来自 my-service 的测试消息","level":"info","idempotencyKey":"my-service-test-1"}'

# 3) 查询状态，几秒内应该变成 DELIVERED；Teams 群里几分钟内能看到
curl -s -H "X-Relay-Token: $RELAY_TOKEN" http://127.0.0.1:8080/api/messages/<id>
```

| 现象 | 原因 |
|---|---|
| 一直是 `QUEUED` | Mac agent 不在线，`/api/status` 里 `agent.connected` 为 false |
| 已 `DELIVERED`，但 Teams 里没有 | Power Automate 的问题：target 没有对应的群，或者 Flow 停了。看 `/api/status` 里的 `outbox.stuckFiles` |
| `401` | 令牌错误；注意不要带多余的空格或换行 |
