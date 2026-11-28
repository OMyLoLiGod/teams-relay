# 安全平台数据接入指南（安全看板 → Black Duck / Coverity / Contrast / SonarQube / Jenkins）

> 本文档写给"负责开发统一安全看板的数据同步模块"的开发者或 AI 助手（Claude）。
> 读完就能直接改代码。relay 本身的代码和部署**不需要改动**。

## 背景

公司的安全平台（Black Duck、Coverity、Contrast、SonarQube）和 Jenkins 只对**办公网**开放，服务器网段访问不了。另外，因为 license 限制，不是每个人都能登录这些平台。

统一安全看板部署在服务器网段的 Linux 上。它用一个集成账号，通过各平台的 API 拉取数据，存进自己的数据库，再按 service 和负责人展示。这样每个人都能看到自己负责的 service 有哪些问题。

看板访问不到这些平台，所以中间加了一层 **relay**：
- 办公网里一台 Mac 上运行 relay agent，主动和服务器上的 relay server 建立 mTLS 连接。
- 看板把 API 请求发给本机的 relay server，relay 通过 Mac 转发给对应平台，再把响应原样返回。
- Mac 端有白名单，只放行这里约定的平台和接口。

```
服务器网段                                                  办公网
┌──────────────────────────────────────────┐           ┌────────────────────────────┐
│ 安全看板 (Linux)                          │           │ relay agent (Mac)          │
│   数据同步任务 ──HTTP──▶ relay server ◀───┼── mTLS ───┤  白名单 ─────────────────┼──▶ Black Duck / Coverity /
│        │               127.0.0.1:8080    │ (Mac 主动  │                            │    Contrast / SonarQube / Jenkins
│        ▼                                  │   连接)    └────────────────────────────┘
│   看板数据库 ◀── UI ◀── 所有员工的浏览器    │
└──────────────────────────────────────────┘
```

## 0. 给实现者的要求（先读）

接入方式的核心只有两点：**把各平台的 base URL 换成 relay 地址，并且每个请求都加一个请求头**。method、路径、查询串、平台自己的认证头、请求体和响应格式全部不变。

按下面的清单改，**全部做到才算完成**：

1. **定时同步、本地存储，不要实时穿透**（详见第 1 节）。
   - 平台数据由后台定时任务拉取，写进看板自己的数据库；UI 只读数据库。
   - **用户的页面请求里绝对不能直接调用 relay。**
2. **只读**：
   - 只调用读数据的接口，不对平台做任何修改。
   - relay 的白名单本身也是按只读配置的。需要的 POST 查询接口要在白名单里单独开放，见第 3 节。
3. **配置项**：不要硬编码。
   | 配置 | 示例 | 说明 |
   |---|---|---|
   | `RELAY_URL` | `http://127.0.0.1:8080` | relay server 地址 |
   | `RELAY_TOKEN` | （密钥） | 看板专属的调用令牌，**当作密码对待**，不能打进日志 |
   | 各平台的 base URL | `BLACKDUCK_URL=http://127.0.0.1:8080/proxy/blackduck` | 只改值，不改配置的名字和含义 |
   | 各平台集成账号的凭证 | `BLACKDUCK_API_TOKEN` 等 | 由 agent 注入凭证的平台不需要配置，见第 3 节 |
4. **所有**发往平台的请求都要带 `X-Relay-Token`，包括分页、跟随响应里的链接、重定向之后的请求。做法是在 HTTP 客户端层统一加（拦截器或默认请求头），不要在每个调用点单独加。
5. **超时**：连接超时 3 秒。读取超时要**大于**第 3 节里该路由的上游超时，再加 30 秒余量。
6. **并发和频率**：
   - 每个平台同时最多 2 到 4 个请求；
   - 遇到 429 时退避；
   - 能用增量查询的就不要每次全量拉取。

   所有流量都经过同一台 Mac 和同一个集成账号，要克制使用。
7. **错误处理**：先看响应里有没有 `X-Relay-Error` 头，用它区分"relay 链路出错"和"平台自己返回的错误"（见第 6 节）。
   - relay 不可用时（503、504），本轮同步中止，保留上一次的数据，等下一个周期再试；
   - UI 上要显示"数据更新于 X"，数据过期时给出提示。
8. **不要绕过白名单**：返回 `403 forbidden_by_agent` 说明这个接口没有开放。不要尝试换路径写法或编码方式，找 relay 管理员在 Mac 的 `agent.yml` 里开放。
9. 访问 relay 用**明文 http**（只监听 127.0.0.1）。如果 HTTP 客户端原来强制要求 https，或者做了证书固定，要针对 relay 的地址关掉这些检查。
10. **测试**：
    - 单元测试要覆盖三点：请求带上了 `X-Relay-Token`；URL 拼接正确；relay 返回 503 时不覆盖已有数据。
    - 再按第 8 节手工验证一次。

## 1. 架构约束：定时同步，不实时穿透

| | 定时同步（要求） | 用户请求时实时调用（禁止） |
|---|---|---|
| Mac 关机、休眠、断网 | 看板照常显示，只是数据旧一点 | 看板直接报错 |
| 延迟 | 页面只读本地库，很快 | 每次都要多绕一跳，平台慢时页面也慢 |
| 平台负载、集成账号限流 | 可控：固定频率，并发有上限 | 访问人数越多，请求越多 |
| relay 并发上限（每条路由默认 16） | 不会触达 | 高峰期返回 429 |

推荐的同步方式：

- **频率**：每个平台单独一个任务，每 30 到 60 分钟一次。如果 UI 上有"立即刷新"按钮，点击后只**触发后台任务**，不要同步等待结果。
- **分页**：一直拉到 `totalCount` 为止。每一页成功后再处理下一页。
- **写入**：按稳定的主键 upsert，比如"平台 + 项目 ID + 问题 ID"。一次**完整**的全量同步成功之后，本轮没再出现的问题才标记为"已解决或已移除"。部分失败的同步不要这样做，否则会误把问题标成已解决。
- **同步状态**：每个数据源记录 `lastSuccessAt`、`lastAttemptAt`、`lastError`。UI 显示更新时间；超过 2 个周期没有成功同步时，标成"数据可能过期"。
- **告警**：连续失败 N 次时，可以用 [Teams 告警 API](teams-alert-api.md) 通知管理员，`idempotencyKey` 用"数据源 + 日期"，每天最多一条。
- **权限**：平台侧统一用集成账号访问，"谁能看到哪些 service"的权限控制由看板自己实现。不要试图把员工的个人身份透传给平台。

## 2. URL 怎么换

```
原来：  https://blackduck.internal.company.com/api/projects?limit=100
改为：  http://127.0.0.1:8080/proxy/blackduck/api/projects?limit=100
        └──── RELAY_URL ───┘└─/proxy/<路由>─┘└── 原来的路径和查询串，原样保留 ──┘
```

- 路由名是第 3 节表格里的第一列。
- 如果原来的 base URL 带路径前缀，比如 `https://host/jenkins`，前缀已经包含在 relay 的路由配置里，看板这边**不要**重复写。
- 路径和查询串里的编码（`%20`、`%E4%B8%AD` 等）会原样传给平台，不会被二次编码。

## 3. 可用的路由

> 以 Mac 上 `agent.yml` 的实际配置为准，由 relay 管理员维护。下面是当前的约定。
> 看板能用哪些路由，还取决于 server 端给看板令牌授权了哪些（`callers[].routes`）。

| 路由 | 平台 | 允许的方法 | 上游超时 | 认证 | 响应里的绝对 URL |
|---|---|---|---|---|---|
| `blackduck` | Black Duck | GET、HEAD；POST **只能**用于 `/api/tokens/authenticate` | 5m | 看板发送：先用 API token 换 Bearer token（见 4.1） | 已改写成代理地址 |
| `coverity` | Coverity Connect | GET、HEAD；POST **只能**用于 `/api/v2/issues/search` | 5m | 看板发送：Basic `user:authKey` | 不改写 |
| `contrast` | Contrast | GET、HEAD | 2m | **agent 注入**：看板不要发 `Authorization` / `API-Key`（发了也会被删掉） | 不改写 |
| `sonarqube` | SonarQube | GET、HEAD | 2m | 看板发送：Bearer token（老版本用 Basic `token:`） | 不改写 |
| `jenkins` | Jenkins | GET、HEAD | 60s | 看板发送：Basic `user:apiToken` | 已改写成代理地址 |

- 请求体上限都是 1MB，查询接口足够用。
- 除了上面允许的方法和路径，其他都会返回 `403 forbidden_by_agent`。管理类接口（Jenkins 的 `/script`、`/manage`，SonarQube 的 `/api/system` 等）另外有显式的禁止规则。
- 包含 `..`、`//`、`\`、`;`、二次编码（`%25xx`）或控制字符的路径，一律拒绝。
- 如果需要别的 POST 查询接口（比如 Contrast 的某些 filter 接口），请 relay 管理员把它加进该路由的 `method-paths`。

**"已改写成代理地址"** 指的是 relay 会把响应里出现的平台地址（`Location` 头，以及 JSON 里的 `href`、`url` 等字段）替换成 `http://127.0.0.1:8080/proxy/<路由>/...`。所以可以直接跟随这些链接（比如 Black Duck 的 `_meta.links`），**但记得也要带 `X-Relay-Token`**。

**"不改写"** 的路由，如果响应里有平台的绝对地址，不要直接请求它（服务器网段访问不到）。要先把它转换成代理地址，见 7.3 节的 `toProxyUrl`。

> **存进数据库、展示给用户的链接**（比如"在 Black Duck 中打开"）要用**平台的原始地址**，不能用代理地址：员工在办公网可以直接打开原始地址，而代理地址只在服务器本机有效。对于已改写的路由，把 `http://127.0.0.1:8080/proxy/<路由>` 换回平台的 base URL 再保存。

## 4. 各平台取数示例

下面的命令都假设 `R=http://127.0.0.1:8080` 并且已经设置了 `RELAY_TOKEN`。

**各平台接口的路径、参数、Accept 头和分页方式，以你们所用版本的官方 API 文档为准**。这里只演示接入方式和常见用法，relay 只负责原样转发。

### 4.1 Black Duck

```bash
# 1) 用集成账号的 API token 换 bearer token：缓存起来，按返回的 expiresInMilliseconds 提前刷新
BEARER=$(curl -s -X POST -H "X-Relay-Token: $RELAY_TOKEN" -H "Authorization: token $BLACKDUCK_API_TOKEN" \
  "$R/proxy/blackduck/api/tokens/authenticate" | jq -r .bearerToken)

# 2) 分页列出项目（limit/offset，直到 totalCount）
curl -s -H "X-Relay-Token: $RELAY_TOKEN" -H "Authorization: Bearer $BEARER" \
  "$R/proxy/blackduck/api/projects?limit=100&offset=0"

# 3) 顺着 _meta.links 往下走（项目 -> versions -> 有漏洞的组件等）
#    这些 href 已经被改写成 http://127.0.0.1:8080/proxy/blackduck/...，直接请求即可；
#    Accept 头按官方文档里各接口要求的 media type 填写
```

### 4.2 Coverity Connect

```bash
curl -s -H "X-Relay-Token: $RELAY_TOKEN" -u "$COVERITY_USER:$COVERITY_AUTH_KEY" -H 'Accept: application/json' \
  "$R/proxy/coverity/api/v2/projects?includeStreams=true"

# 查询 issue 是 POST + JSON 过滤条件（白名单只开放了这一个 POST 接口）。
# 过滤条件的 JSON 结构、分页参数请按你们 Coverity 版本的 REST API 文档（Connect 里的 /doc/api）构造
curl -s -X POST -H "X-Relay-Token: $RELAY_TOKEN" -u "$COVERITY_USER:$COVERITY_AUTH_KEY" \
  -H 'Content-Type: application/json' -H 'Accept: application/json' \
  "$R/proxy/coverity/api/v2/issues/search?offset=0&rowCount=200" \
  --data-binary @issue-search-filters.json
```

### 4.3 Contrast（凭证由 agent 注入）

```bash
# 不要发 Authorization / API-Key，Mac 端会自动加上
curl -s -H "X-Relay-Token: $RELAY_TOKEN" -H 'Accept: application/json' \
  "$R/proxy/contrast/Contrast/api/ng/$CONTRAST_ORG_UUID/applications"
```

### 4.4 SonarQube

```bash
# 项目列表（/api/projects/search 需要管理员权限，集成账号用 components/search 即可）
curl -s -H "X-Relay-Token: $RELAY_TOKEN" -H "Authorization: Bearer $SONAR_TOKEN" \
  "$R/proxy/sonarqube/api/components/search?qualifiers=TRK&p=1&ps=500"

# 未解决的 issue（p/ps 分页）
curl -s -H "X-Relay-Token: $RELAY_TOKEN" -H "Authorization: Bearer $SONAR_TOKEN" \
  "$R/proxy/sonarqube/api/issues/search?components=payment-service&resolved=false&p=1&ps=500"

# 汇总指标
curl -s -H "X-Relay-Token: $RELAY_TOKEN" -H "Authorization: Bearer $SONAR_TOKEN" \
  "$R/proxy/sonarqube/api/measures/component?component=payment-service&metricKeys=bugs,vulnerabilities,security_hotspots,code_smells,coverage"
```

SonarQube 的搜索接口单次查询最多只能翻到 10000 条结果。数据量大时，要按项目、严重级别或类型拆开查询。

### 4.5 Jenkins

```bash
# 所有 job 的最近一次构建结果（用 tree 参数只取需要的字段，减少数据量）
curl -s -H "X-Relay-Token: $RELAY_TOKEN" -u "$JENKINS_USER:$JENKINS_API_TOKEN" \
  "$R/proxy/jenkins/api/json?tree=jobs[name,url,lastBuild[number,result,timestamp]]"
```

## 5. 同步任务示例（Java / Spring）

示意代码，演示 token 缓存、分页、跟随链接，以及失败时保留旧数据。`upsert` 和 `SyncStatus` 换成看板自己的实现。`bd` 是第 7.1 节创建的 RestClient。

```java
@Component
public class BlackDuckSync {

    /** 看板自己的同步状态表：每个数据源的 lastSuccessAt / lastError。 */
    public interface SyncStatus {
        void success(String source, Instant at);
        void failure(String source, String error);
    }

    private static final Logger log = LoggerFactory.getLogger(BlackDuckSync.class);

    private final RestClient bd;          // baseUrl = ${BLACKDUCK_URL}，已带 X-Relay-Token
    private final String apiToken;        // 集成账号的 Black Duck API token
    private final SyncStatus status;
    private String bearer;
    private Instant bearerExpiresAt = Instant.EPOCH;

    public BlackDuckSync(RestClient blackDuckClient, @Value("${blackduck.api-token}") String apiToken, SyncStatus status) {
        this.bd = blackDuckClient;
        this.apiToken = apiToken;
        this.status = status;
    }

    @Scheduled(fixedDelayString = "${sync.blackduck.interval:PT30M}", initialDelayString = "PT1M")
    public void run() {
        try {
            int offset = 0;
            int total;
            do {
                Map<String, Object> page = get("/api/projects?limit=100&offset=" + offset);
                total = ((Number) page.get("totalCount")).intValue();
                @SuppressWarnings("unchecked")
                List<Map<String, Object>> items = (List<Map<String, Object>>) page.get("items");
                if (items == null || items.isEmpty()) {
                    break;
                }
                for (Map<String, Object> project : items) {
                    upsert(project);   // 写进看板数据库；存给用户看的链接要换回平台原始地址
                }
                offset += items.size();
            } while (offset < total);
            status.success("blackduck", Instant.now());
        } catch (RelayException e) {
            // 503/504：Mac 不在线或平台太慢。保留已有数据，下个周期再试
            log.warn("Black Duck sync skipped: {}", e.getMessage());
            status.failure("blackduck", e.getMessage());
        } catch (RuntimeException e) {
            log.error("Black Duck sync failed", e);
            status.failure("blackduck", e.toString());
        }
    }

    /** 相对路径，或者响应里已改写成代理地址的 href，都可以直接传进来。 */
    @SuppressWarnings("unchecked")
    private Map<String, Object> get(String pathOrHref) {
        URI uri = pathOrHref.startsWith("http") ? URI.create(pathOrHref) : null;
        RestClient.RequestHeadersSpec<?> spec = uri != null ? bd.get().uri(uri) : bd.get().uri(pathOrHref);
        return spec.header(HttpHeaders.AUTHORIZATION, "Bearer " + bearer())
                .accept(MediaType.APPLICATION_JSON)
                .retrieve()
                .body(Map.class);
    }

    @SuppressWarnings("unchecked")
    private synchronized String bearer() {
        if (bearer == null || Instant.now().isAfter(bearerExpiresAt.minusSeconds(300))) {
            Map<String, Object> r = bd.post().uri("/api/tokens/authenticate")
                    .header(HttpHeaders.AUTHORIZATION, "token " + apiToken)
                    .retrieve()
                    .body(Map.class);
            bearer = (String) r.get("bearerToken");
            bearerExpiresAt = Instant.now().plusMillis(((Number) r.get("expiresInMilliseconds")).longValue());
        }
        return bearer;
    }

    private void upsert(Map<String, Object> project) {
        // TODO: 写入看板数据库
    }
}
```

## 6. 错误处理

relay 自己产生的错误都会带上 **`X-Relay-Error` 响应头**，响应体是 `{"error":"<code>","message":"<原因>"}`。**没有这个头的响应，都是平台自己返回的**，按平台原来的方式处理（比如 401 说明集成账号的凭证过期了）。

| 状态码 | `X-Relay-Error` | 含义 | 同步任务应该怎么做 |
|---|---|---|---|
| 401 | `unauthorized` | `X-Relay-Token` 缺失或错误 | 中止；检查配置 |
| 403 | `forbidden` | 看板令牌没有被授权使用该路由 | 中止；找 relay 管理员 |
| 403 | `forbidden_by_agent` | Mac 端白名单拒绝（方法、路径、路由不存在），`message` 里有原因 | 中止；**不要尝试绕过**，找管理员开放 |
| 404 | `unknown_route` | 路由名格式不合法 | 修代码 |
| 413 | `agent_error` | 请求体超过上限 | 修代码 |
| 429 | `agent_error` | 该路由并发请求太多 | 降低并发，退避后重试 |
| 502 | `agent_error` | Mac 连不上平台（平台宕机、DNS 问题等） | 本轮中止，保留旧数据 |
| 503 | `agent_unavailable` | Mac agent 不在线（关机、休眠、断网） | 本轮中止，保留旧数据，下个周期再试 |
| 504 | `upstream_timeout` / `agent_timeout` | 平台在超时时间内没有返回响应头 | 重试 1 到 2 次。如果一直超时，就缩小单次查询范围（减小分页大小、加过滤条件），或者联系管理员调大超时 |

响应已经开始传输之后如果链路中断，客户端会看到连接被提前关闭、JSON 解析失败。这时要把这一页当作失败处理，不要写入不完整的数据。

## 7. HTTP 客户端代码

### 7.1 Java / Spring（RestClient，Spring 6.1+）

```java
@Configuration
class RelayClients {

    @Bean
    RestClient blackDuckClient(@Value("${blackduck.url}") String baseUrl,   // = http://127.0.0.1:8080/proxy/blackduck
                               @Value("${relay.token}") String relayToken) {
        var factory = new JdkClientHttpRequestFactory(
                HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build());
        factory.setReadTimeout(Duration.ofSeconds(330));                      // 大于路由的上游超时（5m）
        return RestClient.builder()
                .baseUrl(baseUrl)
                .requestFactory(factory)
                .defaultHeader("X-Relay-Token", relayToken)                   // 所有请求都会带上
                .defaultStatusHandler(HttpStatusCode::isError, (req, resp) -> {
                    byte[] body = resp.getBody().readAllBytes();
                    String relayError = resp.getHeaders().getFirst("X-Relay-Error");
                    if (relayError != null) {
                        throw new RelayException(resp.getStatusCode().value(), relayError,
                                new String(body, StandardCharsets.UTF_8));
                    }
                    // 没有 X-Relay-Error：平台自己的错误，按 Spring 默认的异常类型抛出
                    throw resp.getStatusCode().is4xxClientError()
                            ? HttpClientErrorException.create(resp.getStatusCode(), resp.getStatusText(),
                                    resp.getHeaders(), body, StandardCharsets.UTF_8)
                            : HttpServerErrorException.create(resp.getStatusCode(), resp.getStatusText(),
                                    resp.getHeaders(), body, StandardCharsets.UTF_8);
                })
                .build();
    }
}

/** relay 链路错误（响应带 X-Relay-Error）。 */
class RelayException extends RuntimeException {
    final int status;
    final String code;

    RelayException(int status, String code, String body) {
        super(status + " " + code + ": " + body);
        this.status = status;
        this.code = code;
    }

    /** Mac 不在线 / 平台慢 / 并发满：本轮中止或稍后重试。 */
    boolean transientFailure() {
        return status == 429 || status == 502 || status == 503 || status == 504;
    }
}
```

其他平台照样各建一个 RestClient：换成对应的 base URL，再加上各自的认证。WebFlux 的 WebClient 用法一样：`WebClient.builder().baseUrl(...).defaultHeader("X-Relay-Token", token)`。

### 7.2 Python（requests）

```python
import os, requests
from urllib.parse import urljoin

class RelaySession(requests.Session):
    """把相对路径拼到 base_url 上，并给每个请求加 X-Relay-Token（包括重定向之后的请求）。"""
    def __init__(self, base_url, relay_token=None, timeout=(3, 330)):
        super().__init__()
        self.base_url = base_url.rstrip("/") + "/"
        self.timeout = timeout
        self.headers["X-Relay-Token"] = relay_token or os.environ["RELAY_TOKEN"]

    def request(self, method, url, **kw):
        if not url.startswith("http"):
            url = urljoin(self.base_url, url.lstrip("/"))
        kw.setdefault("timeout", self.timeout)
        resp = super().request(method, url, **kw)
        if "X-Relay-Error" in resp.headers:
            raise RuntimeError(f"relay {resp.status_code} {resp.headers['X-Relay-Error']}: {resp.text}")
        return resp

sonar = RelaySession(os.environ["SONARQUBE_URL"])        # http://127.0.0.1:8080/proxy/sonarqube
sonar.headers["Authorization"] = f"Bearer {os.environ['SONAR_TOKEN']}"
page = sonar.get("api/issues/search", params={"components": "payment-service", "resolved": "false",
                                               "p": 1, "ps": 500}).json()
```

很多平台的 Python SDK 允许传入自定义的 `requests.Session`，或者设置额外的请求头。用这个方式加 `X-Relay-Token`，base URL 换成代理地址即可。

### 7.3 地址转换

```java
/** 平台原始地址 -> 代理地址（"不改写"的路由要先转换再请求）。 */
static String toProxyUrl(String upstreamUrl, String upstreamBase, String proxyBase) {
    String base = upstreamBase.replaceAll("/+$", "");
    if (!upstreamUrl.startsWith(base)) {
        throw new IllegalArgumentException("not an URL of " + base + ": " + upstreamUrl);
    }
    return proxyBase.replaceAll("/+$", "") + upstreamUrl.substring(base.length());
}
```

反过来，代理地址转回平台原始地址（保存给用户点击的链接时用）就是把参数对调：`toProxyUrl(proxyUrl, proxyBase, upstreamBase)`。

## 8. 验证

```bash
# 1) relay 和 Mac agent 是否在线（agent.connected 必须是 true，否则所有转发都返回 503）
curl -s http://127.0.0.1:8080/api/status

# 2) 一个读接口，应该得到和在办公网直连时一样的响应
curl -s -i -H "X-Relay-Token: $RELAY_TOKEN" -H "Authorization: Bearer $SONAR_TOKEN" \
  "http://127.0.0.1:8080/proxy/sonarqube/api/server/version"

# 3) 一个写接口，应该返回 403 并带 X-Relay-Error: forbidden_by_agent
curl -s -i -X POST -H "X-Relay-Token: $RELAY_TOKEN" "http://127.0.0.1:8080/proxy/sonarqube/api/issues/do_transition"
```

## 9. 限制

- relay agent 只有一台 Mac。它不在线时，所有平台的同步都会暂停，看板显示的是上次同步的数据。这就是第 1 节要求定时同步、本地存储的原因。
- 只支持普通的 HTTP/1.1 请求/响应。不支持 WebSocket、Server-Sent Events，也不支持 HTTP upgrade。
- 不会自动跟随重定向：3xx 会原样返回，由客户端决定是否跟随。
- 路由开启了"响应 URL 改写"时，JSON 响应最大 32MB，超过返回 502。单页数据太大时，请减小分页大小。
