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
    - 再按第 9 节手工验证一次。
11. **下载文件**（图片、报告、附件）和**处理重定向**，按第 8 节的要求做：
    - 按字节保存；
    - 先写临时文件，校验完整后再改名；
    - 手动跟随重定向；
    - 跨路由时不要带上平台凭证。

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

**"已改写成代理地址"** 指的是 relay 会把 JSON 响应体里出现的平台地址（`href`、`url` 等字段）替换成 `http://127.0.0.1:8080/proxy/<路由>/...`。所以可以直接跟随这些链接（比如 Black Duck 的 `_meta.links`），**但记得也要带 `X-Relay-Token`**。

**"不改写"** 的路由，如果响应里有平台的绝对地址，不要直接请求它（服务器网段访问不到）。要先把它转换成代理地址，见 7.3 节的 `toProxyUrl`。

重定向响应的 `Location` 头不受这一列影响，所有路由都会改写，但只改写指向同一个平台的地址。指向其他主机的不改写，处理方法见第 8 节。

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

如果响应已经开始传输后链路才中断，状态码和响应头已经发出（通常是 200），relay 无法再改成错误码。客户端会看到连接被提前关闭：
- JSON 接口：解析失败。
- 下载文件：收到的字节数少于 `Content-Length`。

这时要把这一页或这个文件当作失败处理，不要写入不完整的数据。具体做法见第 8 节。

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

## 8. 下载文件和重定向

图片、扫描报告（PDF、ZIP）、构建产物、附件这类二进制内容，和 JSON 接口走的是同一条通道，**不需要额外配置**。
- relay 按字节原样转发，不改写内容：`rewrite-body-urls` 只作用于 JSON。
- 响应大小没有上限，全程流式传输，Mac 和服务器的内存占用都是固定的。

下面这些情况在真实平台上都可能遇到，实现时要逐条处理。本节的结论和示例代码都实际跑过，测试方法见本节末尾。

### 8.1 必须遵守的规则

1. **路径要在白名单里**。下载接口和数据接口一样受第 3 节的白名单约束。报告、附件下载的路径没有开放时会返回 `403 forbidden_by_agent`，这时找管理员把路径加进 `allow-paths`。
2. **按字节读取，写入文件**。
   - 不要读成 `String`，也不要按文本解码，否则文件会损坏。
   - 大文件不要整个读进内存：Java 用 `BodyHandlers.ofFile` / `ofInputStream`，Python 用 `stream=True` + `iter_content`。
3. **先写临时文件，校验通过后再改名**。
   - 临时文件放在目标文件的同一目录，改名才是原子的。
   - 校验三项：
     - 状态码是 200（Range 请求是 206）；
     - `Content-Type` 是期望的类型；
     - 写入的字节数等于 `Content-Length`。
   - 任何一项不通过都删除临时文件、报错。**不要把半个文件留在目标位置**。
4. **校验 `Content-Type`**。平台凭证失效时，很多平台会返回 `200 text/html` 的登录页，而不是 401。按状态码判断会把登录页当成图片或报告存下来。
5. **不要请求压缩**。Python 加请求头 `Accept-Encoding: identity`；Java 的 `HttpClient` 默认就不请求压缩。否则客户端自动解压后，字节数和 `Content-Length` 对不上。
6. **想先知道文件大小**，可以发 `HEAD` 请求，读响应的 `Content-Length`（白名单默认允许 HEAD）。

### 8.2 超时：限制的是"多久没收到数据"，不是总时长

| 超时 | 在哪里配 | 限制什么 | 超时后 |
|---|---|---|---|
| server 等响应头 | `server.yml` 的 `relay.server.proxy.response-timeout`（5m） | 从发出请求到收到响应头 | `504 agent_timeout` |
| 路由的上游超时 | `agent.yml` 路由里的 `response-timeout`（第 3 节"上游超时"列） | 等响应头的时间，以及传输过程中**两次收到数据之间的间隔** | 收到响应头之前：`504 upstream_timeout`；传输过程中：连接中断，响应体不完整（见 8.3） |

所以 500MB 的文件即使要下载 10 分钟也没问题，只要数据一直在流动。

只有一种情况会失败：平台在传输途中停顿的时间超过了路由的 `response-timeout`。比如有些平台先发响应头，再花时间生成报告内容。这种情况找管理员调大该路由的 `response-timeout`。

客户端自己的超时这样设：
- 等响应头的超时：大于 5 分钟，比如 330 秒；
- 读超时：大于路由的 `response-timeout`；
- **不要设下载总时长上限**，除非确实需要。

### 8.3 下载到一半中断

可能的原因：Mac 休眠、断网、平台中途断开连接、传输中停顿超时。

这时状态码 200 和响应头已经发给客户端了，relay 只能提前关闭连接。客户端的表现：

| 客户端 | 表现 |
|---|---|
| curl | 退出码 18（partial file） |
| Java `HttpClient` + `ofFile` | `IOException: fixed content-length: 10485760, bytes received: 1048576` |
| Python requests 2.x（urllib3 2.x） | `ChunkedEncodingError: ... IncompleteRead(...)` |

不同客户端、不同版本的行为不完全一样，有的可能不报错，直接返回不完整的数据。所以**不管客户端有没有报错，都要按 8.1 第 3 条用字节数校验**。

需要重试时有两种方式：
- 重新下载整个文件；
- 平台支持 Range（响应头里有 `Accept-Ranges: bytes`）时，用 `Range: bytes=<已下载字节数>-` 续传。`Range` 头会原样转发给平台，平台返回 `206` 和 `Content-Range`。

### 8.4 重定向（301 / 302 / 303 / 307 / 308）

**relay 不会替客户端跟随重定向**，3xx 会原样返回给客户端。原因是跳转目标可能在白名单之外，也可能在另一台主机上。

server 会按下表改写 `Location` 头。路由的 `rewrite-location` 配置项默认开启。

下表以 `base-url: https://platform.company.com/app` 为例：

| 平台返回的 `Location` | 客户端收到的 `Location` | 怎么处理 |
|---|---|---|
| `https://platform.company.com/app/file/1`（同一平台的绝对地址） | `http://127.0.0.1:8080/proxy/<路由>/file/1` | 直接跟随 |
| `/app/file/1`（以 `/` 开头的相对地址，在 base-url 的路径下） | 同上 | 直接跟随 |
| `file/1`、`../file/1`（不以 `/` 开头的相对地址） | 原样 | 按当前请求的代理地址解析后跟随。HTTP 客户端的 URL 解析（`URI.resolve` / `urljoin`）本身就是这样做的，结果仍在同一个路由下 |
| `/other/file`（以 `/` 开头，但在 base-url 的路径之外） | 原样 | 解析后是 `http://127.0.0.1:8080/other/file`，不在 `/proxy/` 下，**不能跟随**。需要的话，请管理员把 base-url 改短或者新增一条路由 |
| `https://platform.company.com.cn/...`（只是前缀相同的另一台主机） | 原样 | 同下一行，按其他主机处理 |
| `https://cdn.company.com/...`、对象存储的预签名地址等（**其他主机**） | 原样 | 服务器访问不到。请管理员为这台主机加一条路由，客户端把地址前缀换成那条路由的代理地址后再请求（见下面的 `hostRoutes`） |
| 登录页、SSO 地址（如 `/login?from=...`） | 按上面的规则改写或保持原样 | **不要跟随**。这说明平台凭证无效或已过期，按认证失败处理 |

客户端跟随重定向时要注意以下几点：

- **关闭 HTTP 客户端的自动跟随，自己处理**。
  - 自动跟随会把外部主机的地址交给客户端直接请求，必然失败。
  - 更危险的是：所有路由都在同一个主机（`127.0.0.1:8080`）上，HTTP 客户端会把跨路由的跳转当成"同一主机"，继续带上 `Authorization`，把 Black Duck 的凭证发给 CDN。
  - Java `HttpClient` 默认不跟随（`Redirect.NEVER`），第 7.1 节的 RestClient 用的就是这个；Python requests 默认会跟随，要传 `allow_redirects=False`。
- **跳转到另一个路由时，不要带平台凭证**。
  - 预签名地址本身就带着签名。多带一个 `Authorization`，对象存储反而会拒绝请求。
  - `X-Relay-Token` 照常要带。
- **限制跳转次数**（比如 5 次），防止平台配置错误导致无限循环。
- **301 / 308 永久重定向**通常说明路由的 base-url 配错了，比如 http 跳到 https，或者少了路径前缀。请管理员修正 base-url，不要每次都靠跳转。

### 8.5 示例代码

两段代码都实现了 8.1 到 8.4 的全部要求，`X-Relay-Error` 的处理和第 7 节一致。

**Java（JDK 11+ 的 `java.net.http.HttpClient`）**

```java
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpResponse.BodyHandlers;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.util.Map;

/** 通过 relay 下载文件（图片、报告、附件）：手动跟随重定向，校验完整后再改名到目标位置。 */
public final class RelayDownloader {

    private static final int MAX_HOPS = 5;

    private final HttpClient http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(3))
            .followRedirects(HttpClient.Redirect.NEVER)     // 自己跟随：才能控制凭证发给谁、把外部地址换成代理地址
            .build();
    private final String relayBase;                // http://127.0.0.1:8080/proxy/
    private final String relayToken;
    private final Map<String, String> hostRoutes;  // 平台原始地址前缀 -> 代理地址前缀，都以 / 结尾

    /**
     * @param hostRoutes 重定向可能跳到的其他主机，例如
     *                   Map.of("https://cdn.company.com/", "http://127.0.0.1:8080/proxy/cdn/")；
     *                   对应的路由要由管理员在 agent.yml 里配置好
     */
    public RelayDownloader(String relayBase, String relayToken, Map<String, String> hostRoutes) {
        this.relayBase = relayBase.endsWith("/") ? relayBase : relayBase + "/";
        this.relayToken = relayToken;
        this.hostRoutes = hostRoutes;
    }

    /**
     * @param url          代理地址，如 http://127.0.0.1:8080/proxy/blackduck/api/...
     * @param platformAuth 平台凭证（如 Authorization），只发给起始的那个路由
     * @param target       保存位置；先写同目录下的 .part 临时文件，校验通过后才改名
     * @param expectedType 期望的 Content-Type 前缀，如 "image/"、"application/zip"、"application/pdf"
     */
    public Path download(String url, Map<String, String> platformAuth, Path target, String expectedType)
            throws IOException, InterruptedException {
        URI uri = URI.create(url);
        String firstRoute = routeOf(uri);
        Path dir = target.toAbsolutePath().getParent();
        for (int hop = 0; hop <= MAX_HOPS; hop++) {
            HttpRequest.Builder req = HttpRequest.newBuilder(uri).GET()
                    .timeout(Duration.ofSeconds(330))          // 等响应头的时间，大于 relay 的 5 分钟
                    .header("X-Relay-Token", relayToken);
            if (firstRoute.equals(routeOf(uri))) {
                platformAuth.forEach(req::header);             // 重定向到别的路由（CDN、预签名地址）时不带平台凭证
            }
            Path tmp = Files.createTempFile(dir, target.getFileName() + ".", ".part");
            try {
                HttpResponse<Path> resp = http.send(req.build(), BodyHandlers.ofFile(tmp));
                int status = resp.statusCode();
                HttpHeaders h = resp.headers();
                if (h.firstValue("X-Relay-Error").isPresent()) {
                    throw new RelayException(status, h.firstValue("X-Relay-Error").get(), Files.readString(tmp));
                }
                if (status >= 300 && status < 400) {
                    String location = h.firstValue("Location")
                            .orElseThrow(() -> new IOException(status + " without Location: " + resp.uri()));
                    uri = nextHop(uri, location);
                    continue;
                }
                if (status != 200) {
                    throw new IOException("HTTP " + status + " from " + resp.uri());
                }
                String type = h.firstValue("Content-Type").orElse("");
                if (!type.startsWith(expectedType)) {           // 200 + text/html 往往是登录页或错误页
                    throw new IOException("unexpected Content-Type '" + type + "' from " + resp.uri());
                }
                long size = Files.size(tmp);
                long declared = h.firstValueAsLong("Content-Length").orElse(-1);
                if (declared >= 0 && size != declared) {
                    throw new IOException("truncated download: " + size + " of " + declared + " bytes");
                }
                return Files.move(tmp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } finally {
                Files.deleteIfExists(tmp);                      // 成功时已经改名，这里删不到
            }
        }
        throw new IOException("too many redirects (> " + MAX_HOPS + ") starting from " + url);
    }

    private URI nextHop(URI current, String location) throws IOException {
        String resolved = current.resolve(location).toString();   // 相对地址按当前代理地址解析
        String next = resolved;
        if (!resolved.startsWith(relayBase)) {                    // relay 没改写：在别的主机上，服务器网段访问不到
            String prefix = hostRoutes.keySet().stream().filter(resolved::startsWith).findFirst()
                    .orElseThrow(() -> new IOException("redirect to a host the server cannot reach: " + resolved));
            next = hostRoutes.get(prefix) + resolved.substring(prefix.length());
        }
        if (URI.create(next).getPath().contains("/login")) {      // 按平台实际的登录地址调整
            throw new IOException("redirected to the login page, platform credentials invalid or expired: " + next);
        }
        return URI.create(next);
    }

    private String routeOf(URI uri) {
        String rest = uri.toString().substring(relayBase.length());
        int slash = rest.indexOf('/');
        return slash < 0 ? rest : rest.substring(0, slash);
    }
}
```

用法：

```java
var downloader = new RelayDownloader(relayUrl + "/proxy/", relayToken,
        Map.of("https://cdn.company.com/", relayUrl + "/proxy/cdn/"));
downloader.download(blackduckUrl + "/api/projects/" + projectId + "/versions/" + versionId + "/reports/" + reportId,
        Map.of("Authorization", "Bearer " + bearerToken),
        reportDir.resolve(reportId + ".zip"), "application/zip");
```

`RelayException` 是 7.1 节里定义的那个类。

**Python（requests，配合 7.2 节的 `RelaySession`）**

```python
import os, tempfile
from urllib.parse import urljoin, urlsplit

RELAY_BASE = "http://127.0.0.1:8080/proxy/"

def route_of(url):
    return url[len(RELAY_BASE):].split("/", 1)[0] if url.startswith(RELAY_BASE) else None

def download(session, url, dest, expected_type, host_routes=None, max_hops=5):
    """通过 relay 下载文件。session 是 7.2 的 RelaySession（带 X-Relay-Token 和平台凭证）。
    host_routes: {平台原始地址前缀: 代理地址前缀}，都以 / 结尾，用于重定向到其他主机的情况。"""
    url = url if url.startswith("http") else urljoin(session.base_url, url.lstrip("/"))
    first_route = route_of(url)
    headers = {"Accept-Encoding": "identity"}       # 不要压缩：保证写入的字节数能和 Content-Length 比对
    for _ in range(max_hops + 1):
        with session.get(url, headers=headers, stream=True, allow_redirects=False) as r:
            if r.is_redirect:
                nxt = urljoin(url, r.headers["Location"])          # 相对地址按当前代理地址解析
                if route_of(nxt) is None:                           # relay 没改写：在别的主机上
                    prefix = next((p for p in (host_routes or {}) if nxt.startswith(p)), None)
                    if prefix is None:
                        raise RuntimeError(f"redirect to a host the server cannot reach: {nxt}")
                    nxt = host_routes[prefix] + nxt[len(prefix):]
                if "/login" in urlsplit(nxt).path:                  # 按平台实际的登录地址调整
                    raise PermissionError(f"redirected to the login page, credentials invalid or expired: {nxt}")
                if route_of(nxt) != first_route:
                    headers["Authorization"] = None                 # None = 这次请求不带 session 里的平台凭证
                url = nxt
                continue
            r.raise_for_status()
            ctype = r.headers.get("Content-Type", "")
            if r.status_code != 200 or not ctype.startswith(expected_type):   # 200 + text/html 往往是登录页
                raise RuntimeError(f"unexpected {r.status_code} '{ctype}' from {url}")
            fd, tmp = tempfile.mkstemp(dir=os.path.dirname(os.path.abspath(dest)), suffix=".part")
            try:
                with os.fdopen(fd, "wb") as f:
                    for chunk in r.iter_content(1024 * 1024):
                        f.write(chunk)
                declared = r.headers.get("Content-Length")
                size = os.path.getsize(tmp)
                if declared is not None and size != int(declared):
                    raise IOError(f"truncated download: {size} of {declared} bytes")
                os.replace(tmp, dest)                               # 校验通过才出现在目标位置
                return dest
            finally:
                if os.path.exists(tmp):
                    os.unlink(tmp)
    raise RuntimeError(f"too many redirects (> {max_hops})")

# 用法
bd = RelaySession(os.environ["BLACKDUCK_URL"])               # http://127.0.0.1:8080/proxy/blackduck
bd.headers["Authorization"] = f"Bearer {bearer_token}"
download(bd, f"api/projects/{pid}/versions/{vid}/reports/{rid}", f"/data/reports/{rid}.zip", "application/zip",
         host_routes={"https://cdn.company.com/": "http://127.0.0.1:8080/proxy/cdn/"})
```

`/login` 的判断和 `hostRoutes` 的内容要按各平台的实际情况调整：
- 登录页地址：可以在办公网用浏览器打开一个需要登录的地址，看看跳转到了哪里。
- 需要跳转的其他主机：请 relay 管理员先在 `agent.yml` 里配好对应的路由，并给看板令牌授权。

### 8.6 验证

下面的结果是用一个模拟平台实际测出来的。真实平台接入后，至少验证一个正常下载和一个凭证失效的场景。

| 场景 | 结果 |
|---|---|
| 50MB 文件 | 200，`Content-Length` 正确，sha256 和直接下载一致 |
| 只请求前 1KB（`Range: bytes=0-1023`） | 206 |
| 下载到 20MB 时中断，再从断点续传 | 206，拼接后的文件 sha256 一致 |
| 302 到同一平台的绝对地址 / 以 `/` 开头的相对地址 | `Location` 改写成代理地址，跟随后拿到文件 |
| 302 到其他主机 | `Location` 原样返回；按 `hostRoutes` 换成另一条路由后下载成功，且没有带平台凭证 |
| 302 到登录页 | 示例代码报"凭证无效或已过期"，没有保存文件 |
| 平台声明 10MB，发了 1MB 就断开 | 客户端报错，没有留下临时文件或半个文件 |
| 重定向循环 | 跳转 5 次后报错 |
| 数据块间隔 2 秒，路由超时 3 秒 | 下载成功，总耗时 8 秒，超过了超时时间 |
| 数据块间隔 4 秒，路由超时 3 秒 | 收到 1KB 后连接中断，curl 退出码 18 |

```bash
# 手工检查：看状态码、类型、大小，以及有没有 Location
curl -s -o /dev/null -w '%{http_code} %{content_type} %{size_download} Location=%header{location} relay-error=%header{x-relay-error}\n' \
  -H "X-Relay-Token: $RELAY_TOKEN" -H "Authorization: Bearer $TOKEN" "http://127.0.0.1:8080/proxy/<路由>/<下载路径>"
```

## 9. 验证

```bash
# 1) relay 和 Mac agent 是否在线（agent.connected 必须是 true，否则所有转发都返回 503）
curl -s http://127.0.0.1:8080/api/status

# 2) 一个读接口，应该得到和在办公网直连时一样的响应
curl -s -i -H "X-Relay-Token: $RELAY_TOKEN" -H "Authorization: Bearer $SONAR_TOKEN" \
  "http://127.0.0.1:8080/proxy/sonarqube/api/server/version"

# 3) 一个写接口，应该返回 403 并带 X-Relay-Error: forbidden_by_agent
curl -s -i -X POST -H "X-Relay-Token: $RELAY_TOKEN" "http://127.0.0.1:8080/proxy/sonarqube/api/issues/do_transition"
```

## 10. 限制

- relay agent 只有一台 Mac。它不在线时，所有平台的同步都会暂停，看板显示的是上次同步的数据。这就是第 1 节要求定时同步、本地存储的原因。
- 只支持普通的 HTTP/1.1 请求/响应。不支持 WebSocket、Server-Sent Events，也不支持 HTTP upgrade。
- 不会自动跟随重定向：3xx 会原样返回，由客户端决定是否跟随，见第 8 节。
- 路由开启了"响应 URL 改写"时，JSON 响应最大 32MB，超过返回 502。单页数据太大时，请减小分页大小。
