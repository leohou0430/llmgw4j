# llmgw4j 配置说明

> v0.5.0 使用项目内原生 SPI。内部 API、模块及 Redis 配置升级方式见 [扩展与迁移说明](EXTENSIONS.md)。

审查修复补充：`gateway.production=true`（或 `LLMGW_PRODUCTION=true`）启用生产启动校验。
`gateway.max-response-bytes` 默认 `4194304`，独立限制上游非流式响应；当前工作区还统一限制流式调用的非成功状态错误体，VT 不再无界等待 EOF。成功 SSE 不按累计大小套用此上限。v0.4.0另以 `gateway.upstream.max-sse-line-bytes` 限制上游 SSE 单行，默认 `1048576` 字节，CR/LF 不计入；超长行在 UTF-8 解码缓冲前中止。该值必须为正整数；使用较大单帧的供应商需按实际帧大小配置。
`gateway.max-concurrent-requests` 默认 `64`，达到上限返回 `503`，请求结束或取消后释放容量。v0.4.0的容量拒绝增加 `Retry-After: 1`，建议客户端至少退避一秒后再发起尝试；服务端不排队、不自动重试上游。WebFlux 在已匹配到数据面控制器后、参数解析前准入，名额保持到响应结束/取消；管理接口与未知路径不占用数据面名额。
旧 `api-keys[].budget-micro-usd` / `group-budgets[]` 估算预算在生产模式下禁用。
租户预付费使用独立的 SQLite 持久金额账本，支持预留、结算与未知挂账；启用后未知模型价格不能当作免费，详见[控制面操作](control-plane-operations.md)。
未知或跨项目资源返回 `404`；文件和批任务列表查询本项目的持久目录，不枚举共享上游的全部资源。

> **适用版本**：`0.6.0`（包名 `io.github.leohou0430.llmgw`）。历史测量与验证记录仍按各自固定产物解释。
> **维护日期**：2026-12-16。配置字段以 `GatewayProperties.java`、`application*.yml` 和当前装配为准；历史测量保留原日期与产物归属。
> **配套**：[使用手册](USER_GUIDE.md) · [项目 README](../README.md) · [压测口径](../bench/README.md)

---

## 1. 配置体系总览

### 1.1 优先级（低 → 高）

```
① GatewayProperties.java 里的 Java 字段默认值
        ↓ 被覆盖
② llmgw-app/src/main/resources/application.yml（随仓库发布的基线配置）
        ↓ 被覆盖
③ application-{profile}.yml（webflux / vt / real，按激活顺序后加载的优先）
        ↓ 被覆盖
④ 环境变量（Spring Boot 宽松绑定，或 yml 中 ${VAR:default} 显式引用）
        ↓ 被覆盖
⑤ JVM system properties / SPRING_APPLICATION_JSON 等标准外部来源
        ↓ 被覆盖
⑥ 命令行参数 --key=value（含 run-*.sh 参数）
```

**关键点**：`application.yml` 会覆盖 `GatewayProperties.java` 里的代码默认值，而且有两项差了 **10 倍**（见 [第 4 节](#4-代码默认--随仓库发布值差异重要)）。所以「代码里写的默认值」不等于「你实际跑起来的默认值」——配置说明里两者都列，别只信一边。

### 1.2 配置源清单

| 类型 | 位置 | 说明 |
| --- | --- | --- |
| 配置属性类 | `llmgw-core/.../config/GatewayProperties.java` | 普通 POJO；Java 默认值与校验不依赖 Spring，配置绑定在 app 的 GatewayConfiguration |
| 主配置 | `llmgw-app/src/main/resources/application.yml` | 主配置文件，行数随版本演进 |
| Profile 配置 | 同目录 `application-webflux.yml` / `application-vt.yml` / `application-real.yml` | 按引擎或真实上游覆盖主配置 |
| 环境后置处理器 | `llmgw-app/src/main/resources/META-INF/spring.factories` | 注册 `EngineKindEnvironmentPostProcessor`，把 `llmgw.engine` 写进 System Property 供指标打标签 |
| 原生扩展 | 各实现包的 `META-INF/llmgw/extensions/` | 按名称发现、显式 Java 构造，app 仅桥接原生图 |
| 构建配置 | `pom.xml`、`llmgw-app/pom.xml` | 版本锁定、能力域与可选 Maven profiles |

### 1.3 明确不存在的配置形式

仓库里**没有**：`application.properties`、`application-local.yml`、`.env` / `.env.example`、`logback*.xml`、`log4j2*.xml`、任何 `*.properties`、`spring.config.import`、配置中心、Dockerfile、docker-compose、systemd unit、`logging.*` 配置、日志轮转配置。这些名字只在 `.gitignore` 里作为「将来可能出现」的忽略规则存在。

想加本地覆盖配置，两条路：**命令行 `--key=value`**，或新建 `application-local.yml`（需自己激活 `local` profile）——后者已被 `.gitignore` 忽略，适合放密钥以外的本地差异。

> 演示模式下配置项**可使用默认值**，Java 层均有默认值。下表「必填」列全为「否」，指的是「不配也能启动」；启用 `gateway.production=true` 后，生产校验会要求管理凭据、非演示 key、关闭 mock 等安全条件；生产可用性还需独立验收，见 [第 11 节](#11-安全配置与忽略规则)。

---

## 2. Spring Boot 基础配置

来源：`application.yml:1-11`、`:55-59`、`application-{webflux,vt}.yml`。

| 配置项 | 类型 | 值 / 默认 | 说明 |
| --- | --- | --- | --- |
| `spring.application.name` | String | `llmgw` | 应用名 |
| `spring.profiles.default` | String | `webflux` | 未显式指定 profile 时的默认值 |
| `spring.threads.virtual.enabled` | boolean | `true` | 启用虚拟线程（Spring Boot 4）；治理旁路依赖它 |
| `spring.main.web-application-type` | enum | `reactive`（webflux）/ `servlet`（vt） | **由 profile 文件设置，不要手改**；决定 Netty 还是 Tomcat 11 |
| `llmgw.engine` | String | `webflux` / `vt` | 由 profile 文件设置，`EngineKind.fromProfile()` 反查后写进 System Property，作为 Micrometer `engine` 标签 |
| `server.port` | int | `8080` | HTTP 监听端口；`run-*.sh` 会显式再传一次，防止被环境变量抢走 |
| `server.address` | String | **未配置** | 按 Spring Boot 默认绑定 `0.0.0.0`；共享环境建议显式限制 |
| `management.endpoints.web.exposure.include` | String | `health,info,metrics,prometheus` | Actuator 暴露端点 |
| `management.server.port` | int | 未配置 | 与主服务同端口 |
| `logging.*` | — | 未配置 | 使用 Spring Boot 默认 Logback 控制台输出，无文件 appender、无轮转 |

---

## 3. `gateway.*` 完整配置项

> 表中「代码默认」= `GatewayProperties.java` 字段初始值；「发布值」= `application.yml` 中显式配置的值；「—」表示 yml 未配置，实际取代码默认。

### 3.1 顶层

| 配置项 | 类型 | 代码默认 | 发布值 | 说明与约束 |
| --- | --- | --- | --- | --- |
| `gateway.governance-enabled` | boolean | `true` | `true` | `false` = 关闭整套治理（鉴权/配额/限流/缓存/熔断/计量/审计），纯透传对照用 |
| `gateway.admin-token` | String | `""` | `${LLMGW_ADMIN_TOKEN:}` | 两种管理 token 都为空才不鉴权；写接口及非审计数据接口需完整 `X-Admin-Token` |
| `gateway.control-cookie-secure` | boolean | `false` | `${LLMGW_CONTROL_COOKIE_SECURE:false}` | 控制面会话 cookie 的 `Secure` 属性；TLS 部署（含 TLS 终止代理）应设为 `true`，纯 HTTP 本地运行保持 `false` |
| `gateway.max-request-bytes` | long | `4194304`（4MB） | `4194304` | 请求体硬上限，两个数据面共用；超限返回 413 `request body too large` |
| `gateway.routes` | List\<RouteDef\> | 空列表 | 1 条 `mock-primary` | 为空时自动生成一条默认路由 |
| `gateway.api-keys` | List\<ApiKeyDef\> | 空列表 | 1 条 `sk-demo` | 为空时自动注册字面量 `sk-demo` |

### 3.2 `gateway.upstream.*`

| 配置项 | 类型 | 代码默认 | 发布值 | 说明与约束 |
| --- | --- | --- | --- | --- |
| `gateway.upstream.type` | String | `mock` | `mock` | 注释标注可选 `mock` / `openai-compatible`；也用于生成 `JdkHttpUpstream.id()` = `jdk-http-<type>` |
| `gateway.upstream.base-url` | String | `http://127.0.0.1:9090/mock/v1` | 同左 | 上游基址。`targetUri()` 按协议追加端点后缀；已以该后缀结尾的完整 URL 会复用。建议配置供应商基址，确认协议和路径匹配 |
| `gateway.upstream.api-key` | String | `${DASHSCOPE_API_KEY:}` | `${DASHSCOPE_API_KEY:}` | 上游厂商密钥。值为空或以 `${` 开头时**不发送** `Authorization` 头 |
| `gateway.upstream.timeout-ms` | int | `60000` | `60000` | 单次上游尝试的整体超时；当前工作区通过独立定时器覆盖响应正文（含持续有数据的 SSE/JSON/下载），v0.3.1 仅依赖 `HttpRequest.timeout()`，正文不保证受限。重试/回退分别计时，不是整个客户端请求总预算 |
| `gateway.upstream.executor-threads` | int | `32` | **—（yml 未配）** | `>0` 用固定平台线程池跑 `HttpClient.sendAsync`；`0` 回退 JDK 默认 executor。历史单机扫描选取 32，并非所有 CPU 配额下的最优值；应按实际 JSON/SSE 负载重测。2026-11-10 的 4 CPU 实验中 4 线程 JSON 更快，但 SSE 出现截断，因此默认仍保留 32（见性能审查报告） |

`real` profile 会把 `type` 改为 `openai-compatible`、`base-url` 改为 `https://dashscope.aliyuncs.com/compatible-mode/v1`。

### 3.3 `gateway.governance.*`

| 配置项 | 类型 | 代码默认 | 发布值 | 说明与约束 |
| --- | --- | --- | --- | --- |
| `gateway.governance.default-quota-tokens` | int | `1_000_000` | `1000000` | 未配置 `api-keys` 时 `sk-demo` 的默认配额 |
| `gateway.governance.rate-limit-tokens-per-second` | int | `10_000` | **`100000`** | 令牌桶 refill 速率；`GovernanceLimits.from()` 会 `Math.max(0, ...)` |
| `gateway.governance.rate-limit-burst` | int | `20_000` | **`200000`** | 桶容量；归一化下限 1 |
| `gateway.governance.cache-max-size` | int | `1000` | `1000` | Caffeine `maximumSize`，下限 1 |
| `gateway.governance.cache-ttl-seconds` | int | `300` | `300` | Caffeine `expireAfterWrite`，下限 1 |
| `gateway.governance.snapshot-path` | String | `./data/llmgw-snapshot.json` | 同左 | 唯一落盘文件，手动触发；父目录自动创建 |
| `gateway.governance.circuit-failure-threshold` | int | `5` | `5` | 同一 route 连续「未交付任何 chunk 的失败」达到该值后开路；**`<=0` 完全禁用熔断** |
| `gateway.governance.circuit-cooldown-ms` | int | `30_000` | `30000` | 开路持续时长，之后放**一个**半开探测（CAS 防踩踏）；下限 1ms |

归一化入口是 `GovernanceLimits.from()`（`llmgw-governance-api`），in-memory 与 Redis 两个实现包共享，避免两边 clamp 行为漂移。

### 3.4 `gateway.mock.*`

| 配置项 | 类型 | 代码默认 | 发布值 | 说明与约束 |
| --- | --- | --- | --- | --- |
| `gateway.mock.enabled` | boolean | `true` | `true` | 是否启动内置 `MockUpstreamServer`。**接真实上游必须设 `false`**，否则仍占 9090 端口 |
| `gateway.mock.port` | int | `9090` | `9090` | mock 监听端口，绑定所有本地接口 |
| `gateway.mock.delay-ms` | int | `20` | `20` | 首 chunk 前延迟 |
| `gateway.mock.chunks` | int | `8` | `8` | SSE chunk 数，代码内 `Math.max(1, ...)` 保底 |
| `gateway.mock.chunk-interval-ms` | int | `10` | `10` | chunk 间隔 |

主压测矩阵口径固定 `20ms + 8×10ms ≈ 100ms`。**把 `delay-ms` 与 `chunk-interval-ms` 都设 0 是独立的 wire 实验，其数据不可与主矩阵逐行相减**（`bench/README.md` 的数据质量红线）。

### 3.5 `gateway.routes[]` 数组元素

发布值（`application.yml:42-47`）只有一条：

```yaml
routes:
  - id: mock-primary
    model: "*"
    target-url: http://127.0.0.1:9090/mock/v1
    weight: 1
    fallbacks: []
```

| 字段 | 类型 | 代码默认 | 说明与约束 |
| --- | --- | --- | --- |
| `id` | String | `default` | 路由唯一 id；热替换时必填、不可重复 |
| `protocol` | String | `*` | **v12**：该路由只接哪种协议（`chat` / `responses` / `messages` / `images` / `videos` / `*`）；解析按 `ProtocolKind.isConfigValue` 校验，未知值启动失败。协议路由三级优先：精确 protocol+model > 通配 protocol+精确 model > 通配 model |
| `model` | String | `*` | 匹配模型；**精确 model 优先于 `*` 通配** |
| `target-model` | String | `""` | 非空时改写文本/生成 JSON 顶层 `model`（重新序列化）；multipart 和批任务创建信封不重写 |
| `target-url` | String | `""` | 空则回退 `gateway.upstream.base-url`；热替换校验必须以 `http://` 或 `https://` 开头 |
| `api-key` | String | `""` | 空则回退 `gateway.upstream.api-key`；**管理接口永不回显，只回 `apiKeyConfigured` 布尔值** |
| `weight` | int | `1` | 同 model 多路由**加权随机**分流，是负载比例不只是优先级；下限 1 |
| `fallbacks` | List\<String\> | `[]` | fallback 路由 id 列表，按声明顺序；**只在首 chunk 前允许切换**；引用 id 必须存在。videos 的 poll/content 请求不走 fallback（任务钉死在创建它的上游） |

> 注意 `real` profile 里有一整条 `routes` 配置（id=`dashscope`，`target-model: qwen-plus`），会**整表覆盖**主配置的 `routes`，不是追加。

### 3.6 `gateway.api-keys[]` 数组元素

发布值（`application.yml:48-53`）：

```yaml
api-keys:
  - id: demo
    token: sk-demo
    name: demo
    quota-tokens: 1000000
    allowed-models: []
```

| 字段 | 类型 | 代码默认 | 说明与约束 |
| --- | --- | --- | --- |
| `id` | String | `demo` | key 标识，用于账本/限流分桶 |
| `token` | String | `sk-demo` | Bearer token 字面量。**生产必须替换** |
| `name` | String | `demo` | 展示名 |
| `quota-tokens` | long | `1_000_000` | 该 key 的配额；准入按估算 token 原子预留、结算按实际 `usage`，并发下可能略超，非硬上限 |
| `allowed-models` | List\<String\> | `[]` | 空 = 不限制；非空且不含请求 model 时返回 403 |

### 3.7 `gateway.videos`（v12 视频任务粘性路由）

| 配置项 | 类型 | 代码默认 | 说明与约束 |
| --- | --- | --- | --- |
| `gateway.videos.sticky-max-entries` | int | `10_000` | 任务 id → 路由 id 粘性映射的容量上限；达到上限先逐出过期项、再逐出最旧插入项 |
| `gateway.videos.sticky-ttl-seconds` | long | `86_400` | 粘性绑定存活时间；过期或网关重启后，poll/content 退化为 videos 协议的通配路由（任务在上游仍可能存在，但不再保证路由正确） |

### 3.8 Redis 分布式状态（可选，仅 `-Predis` 产物）

**故障分支（Chapter-9 §9.2.7）**：`gateway.redis.failure-policy` 显式定义 Redis 不可用时的逐类分支，默认 `fail-closed`——配额预留/结算、认证键读取等账本与授权路径任何读/写/超时都以 503 + Retry-After: 1 拒绝（GovernanceUnavailableException，与容量同一退避提示合同）；`fail-open-limits` 仅额外放行**令牌桶准入读**（本次请求不计入桶，文档声明）。退款回补、熔断计数、粘性路由、语义缓存在两种策略下都降级为「未发生/未命中」并留痕——它们不是授权或账本，降级不构成绕过。恢复后的对账：Redis 计数是派生视图，SQLite 权威账本不因 Redis 故障失真；不存在未声明的全局放行。

| 配置项 | 类型 | 默认 | 说明与约束 |
| --- | --- | --- | --- |
| `gateway.redis.enabled` | boolean | `false` | 显式启用，并需链接 `-Predis` 实现包 |
| `gateway.redis.host` / `port` | String / int | `127.0.0.1` / `6379` | 独立 Redis 服务；端口需 1–65535 |
| `gateway.redis.database` | int | `0` | 非负数据库编号 |
| `gateway.redis.username` / `password` | String | 空 | ACL/凭据仅运行时注入 |
| `gateway.redis.ssl` | boolean | `false` | 使用原生客户端 TLS |
| `gateway.redis.timeout-ms` | int | `2000` | 连接/socket/借用池等待的超时基线，必须为正 |
| `gateway.redis.pool-size` | int | `64` | 连接池上限，必须为正 |
| （常量）Redis key 前缀 | String | `llmgw:` | `GovernancePacks.DEFAULT_REDIS_KEY_PREFIX` |

实现为 Jedis，不再要求 Spring Data。app 边缘保留部分 `spring.data.redis.*` 别名（详见扩展说明），旧 URL 形式必须迁移。默认产物无 Redis 客户端。独立原生 Redis SPI 的多个调用方可共享同一 Redis；这不等同于应用支持多网关副本或 Redis Cluster/Sentinel。固定前缀下，同一 Redis database 视为同一个逻辑网关；独立部署应使用不同 database 或 Redis 实例，避免共享凭据、缓存、账本及路由绑定。

原生 Redis SPI 包提供 `TokenLimiter` / `UsageLedger` / `CircuitBreaker` / `ApiKeyRegistry` / `SemanticCache` / `TaskRouteSticky`；`BudgetLedger` / `RequestLogSink` / `SnapshotStore` 仍是本地实现。当前应用装配保留 SQLite 密钥注册表与累计 token 账本；Redis 不替换这两项权威状态。Redis 往返次数随启用能力和命中路径变化。

v0.4.0的多副本加固：共享熔断在整个冷却期拒绝请求，冷却结束后以 10 秒租约竞争单个探测；探测失败立即重新冷却，成功清理共享状态，失联探测在租约到期后可重试。探测超过 10 秒仍未结束时可能出现下一次探测；这不是无限期独占锁。升级需统一副本版本，旧脚本不识别新增的 `cb:tripped:*` 标记。限流使用 Redis 服务端时间；所有副本必须使用一致的限流参数及凭据策略。启动种子仅新增凭据，已有同 token 的策略冲突会使启动失败，整批校验失败不会发布其中的新凭据。路由、模型目录、策略和管理接口的更新仍作用于单个进程，没有版本化分布式控制面。

当前应用不使用 Redis 密钥注册表或 Redis token 账本；这两项以 SQLite 为权威。以下存储格式说明适用于独立使用原生 Redis SPI 的调用方，不表示应用支持多网关副本共享数据库。

`gateway.auth.hash-keys-at-rest=true` 应用于原生 Redis 密钥实现：`llmgw:keys:sha256` 的字段为 SHA-256(token)，值保留策略及 metadata；`false` 使用旧的 `llmgw:keys` 明文字段。检测到另一种存储模式时启动失败，禁止滚动混用。旧实现即使配置 true 也写明文；已有部署升级时可先在所有副本显式设 false 保持旧模式，或停流量、停止所有副本后备份并离线转换字段至哈希表、核对策略、移除旧表，最后统一启用 true。应用不会自动迁移或删除已有 Redis 数据；历史备份/AOF 中的明文需另行处置。

API key ID 不得使用 `model:` / `group:` 前缀，以免与模型限流、群组预算作用域相撞；Redis 额外禁止 ID `keys`，它与内部用量索引冲突。已有冲突 ID 必须协调改名和迁移归属/用量，不能直接重置账本。Redis 配额及导入用量每个计数、prompt+completion 总和上限为 `2^53-1`，超出时拒绝，避免 Lua 数值舍入。

快照按提供的 ID 替换，保留无关 ID；任一目标仍有在途预留时整批拒绝。Redis 使用一个 Lua 脚本校验并恢复，内存实现使用实例级恢复锁；这是手动诊断恢复，不含预约 ID、幂等结算或崩溃对账，不能当作财务备份。建议停流量后保存、恢复；文件写入/解析失败会报错，缺失、损坏或越界数据不再静默当作成功。

### 3.9 协议转换（`gateway.conversion.*`，T1.11）

### 3.10 金额预算模式（`gateway.billing.*`，ADR-0007/0009）

| 键 | 类型 | 默认 | 说明 |
| --- | --- | --- | --- |
| `gateway.billing.enabled` | bool | `false` | ADR-0007 租户预付费账本开关（billing-sqlite pack） |
| `gateway.billing.strict-budget` | bool | `false` | Chapter-9 §9.2.6（ADR-0009）严格预算模式：token 调用按「输入估算 + 请求显式输出上界」做可证明预留；无显式上界（max_tokens / max_output_tokens / max_completion_tokens）的调用被 400 `strict_budget_requires_output_bound` 拒绝，不静默回软。软预算（默认）沿用估算预留语义，并发下最终消费可能略超额度（预留+结算语义，非超卖竞态） |

### 3.11 客户幂等键（数据面，Chapter-9 §9.4.5）

- 请求头 `Idempotency-Key`（可选）：chat / messages / responses 端点在**认证之后、金额预留之前**判读——重复请求不占配额不预留，也不能借幂等键绕过授权。
- 请求摘要 = 协议 + 模型 + 上游路径 + 请求体（不只正文）。同键同摘要的重入返回 409 `idempotent_request_exists`（错误 reason 携带原 callId/requestId 与状态）；同键异摘要同样 409。
- 重复提交**不重放 SSE**：只返回原调用标识；结果未知（挂账）附 `state=EXISTING_UNKNOWN`，不自动重发。
- 防重窗口默认 24h（冻结于首见）；在途与结果未知的调用不因 TTL 失去保护。终态推进由一次性推进令牌守卫：TTL 后被替换的新调用持有新令牌，迟到的旧终态回调一律忽略。

### 3.12 MCP 网关（`gateway.mcp.*`，Chapter-9 §9.3，ADR-0010）

| 键 | 类型 | 默认 | 说明 |
| --- | --- | --- | --- |
| `gateway.mcp.enabled` | bool | `false` | MCP 网关开关（/mcp/{server} 端点） |
| `gateway.mcp.servers[].name/url/legacy/credential/version` | list | — | 出口白名单：服务器逻辑名、上游 URL、是否 Legacy（单次交换隔离桥接）、上游凭证引用（受控注入，绝不透传调用方 Authorization）、显式工具/服务版本（默认空，仍绑定配置目标指纹） |
| `gateway.mcp.rules[].subject/server/tool/action` | list | — | 授权规则（首条命中生效）：`subject` 主体模式（`prefix*`/`*`）、`server`/`tool` 通配、`action` ∈ allow/deny/require-approval。**默认拒绝**：无匹配规则即 403 |
| `gateway.mcp.allowed-origins` | list | `[]` | Origin 白名单（空 = 不校验） |
| `gateway.mcp.max-body-bytes` | long | `1048576` | 入站报文与上游响应正文的字节上限 |
| `gateway.mcp.upstream-timeout-ms` | long | `30000` | 单次MCP调用的整体截止（含正文；Legacy的initialize/initialized/目标RPC共享） |

合同要点：四步准入（认证 → 协议校验 → 授权 → 转发）；镜像头按 §9.8.1 校验（Mcp-Method 必需且一致；Mcp-Name 仅 tools/call、resources/read、prompts/get 必需并镜像自身参数，其余方法不强制）；`subscriptions/*`、`tasks/*` 默认关闭（403 显式说明）；每次调用写审计（mcp.request / mcp.denied）。

### 3.13 审批工作流（Chapter-9 §9.5.4，ADR-0011）

- 控制面端点：`GET /control/approvals?tenantId=&projectId=`、`GET /control/approvals/{id}`（APPROVAL_READ，观察者可读）、`POST /control/approvals/{id}/decide`、`POST /control/approvals/{id}/revoke`（APPROVAL_DECIDE，按审批自身范围 RBAC；原因必填，写管理审计）。
- 状态机：`PENDING → APPROVED | REJECTED | EXPIRED`，`APPROVED → REVOKED`；全部持久 CAS，并发/重复回调只成功一次。
- MCP高风险工具命中`require-approval`会持久创建审批，返回202、`approvalId`、`approvalPath`和`Location`。查询路径是控制面路径，需要有范围权限的管理会话；工具调用方不能用API key直接读取管理接口。默认有效期15分钟。
- 批准 ≠ 放行：调用方使用原始参数与`X-LLMGW-Approval-Id`头重新调用。待决且绑定一致时返回同一审批202；批准后重新检查当前身份/授权，再按主体、tenant/project、方法、服务器/工具、配置版本与参数SHA-256在同一事务认领一次执行。JSON对象字段顺序不影响参数摘要，数组顺序影响。
- 认领记录持久保留：成功后重提或上游失败/结果未知后重提均409，不自动重发副作用。旧的只读`revalidate`不是执行防重凭据；真正放行使用`ApprovalService.claimExecution`。撤销、过期、换参数/目标/版本返回403，策略已变deny也返回403。
- `servers[].version`用于部署方声明工具/服务器版本，工具升级必须推进版本；空版本仍以服务器名、URL、Legacy、凭据及版本的配置指纹绑定。指纹不能自动感知上游工具schema变化。审批头只在入口消费，不透传给上游。
- 审批超时不降级为只读，拒绝不隐式替换工具/参数，结果未知交由业务查询或对账。数据库新增V17执行认领表；备份与恢复须包含此表，否则不能维持执行防重。

### 3.14 归因关联头（Chapter-9 §9.4.5）

- `X-LLMGW-Session-Id` / `X-LLMGW-Turn-Id`（可选）：净化（可打印 ASCII ≤128，非法剥空）后绑定已认证主体写入审计与账本，并在响应头回写（缺失不回写）。
- 不参与准入与配额；伪造只能污染调用者自己主体的关联记录。缺失记 `unattributed`，网关不编造。

### 3.15 可观测性补充（Chapter-9 §9.6.3）

- 指标 `llmgw.usage{source=reported|estimated|unknown}`：用量证据来源（上游 usage 帧 / 估算 / 挂账）；基数受控，无用户输入入 tag。
- `llmgw.requests` / `llmgw.denied` 维持既有口径；审计事件新增结构化字段：`policyVersion`、`tenantId/projectId`、`callId/attemptId/attempts`、`sessionId/turnId/taskId`、`decision/executionStatus/usageStatus`；拒绝判定新增 `admission.denied` 审计事件（deny 不再只进请求日志）。
- OTel（`-Potel`）span 增加生成式 AI 语义约定属性（Development 状态，属性集固定见 GenAiSpanSink javadoc）：`gen_ai.request.model`、`gen_ai.usage.input_tokens/output_tokens`、`gen_ai.usage.source`（网关扩展）。VT 在请求线程写入。WebFlux 的 JSON 入口通过 Reactor 上下文绑定本次请求，在 HTTP 观测结束前写入，异步计费独立执行。


| 配置项 | 类型 | 代码默认 | 说明与约束 |
| --- | --- | --- | --- |
| `gateway.conversion.continuation-key` | String | `""` | 思考续轮信封（`llmgw1:`）的 HMAC-SHA256 密钥，归运行时（ExtensionContext）所有，codec 不持有。空＝每进程随机 32 字节密钥，续轮 token 仅进程内有效（单实例/开发可用）；生产必须经 env `LLMGW_CONTINUATION_KEY` 注入稳定密钥，使 token 跨重启/多副本可校验。密钥永不写日志、不入仓库 |

仅当路由 `upstream-protocol="chat"` 时启用协议转换；缺省 `""` 仍逐字节透传。转换模块按命名 SPI 发现入口/上游 codec，零发现或同一协议重复发现会在启动 seal 前失败。


---


## 3.1 转发配置项（含v0.5.0安全边界）

### 转发治理（gateway.upstream.*）

| 键 | 类型 | 默认 | 说明 |
|---|---|---|---|
| `connect-timeout-ms` | int | `10000` | TCP 连接超时 |
| `first-byte-timeout-ms` | int | `0`（关） | 流式调用响应头到达超时：悬挂上游在 200 提交前失败，保住 fallback 窗口 |
| `idle-read-timeout-ms` | int | `0`（关） | 从收到响应头开始，以正文读取进展刷新（含未完成 SSE 行和错误体）；不必等待完整行。超过空闲阈值中止流；整体超时仍提供总时长上限 |
| `max-sse-line-bytes` | int | `1048576` | v0.4.0：上游 SSE 单行原始字节上限，CR/LF 不计，必须大于 0；不限制合法长流累计大小 |
| `max-stream-bytes` | long | `268435456`（256MiB） | Chapter-9 §9.2.5：上游 SSE 整条流的累计原始字节上限（所有行合计）；超限 cancel 上游并以带内错误终止。0 = 关闭（不推荐——无累计上界的流会无界消耗内存） |
| `total-deadline-ms` | long | `0`（关） | Chapter-9 §9.2.4：跨 attempt 总截止预算（同路由重试 + fallback 全部计入）。每次真实上游尝试的超时被截断到剩余预算，预算不足以发起有意义的新尝试时停止计划并返回 504 可解释错误。客户端可用绝对 epoch-ms 头 `X-LLMGW-Deadline` 进一步收紧（解析失败或已过期被忽略，绝不作为立即击杀开关） |
| `heartbeat-interval-ms` | int | `0`（关） | SSE comment 心跳帧；仅成功响应头到达后启用。v0.4.0：VT 在请求线程空闲等行时发送，WebFlux 在背压下丢弃多余心跳 tick，真实数据不丢弃 |
| `retry.attempts` | int | `1` | 同路由重试次数；1=关闭（v12 语义） |
| `retry.backoff-base-ms` / `backoff-max-ms` | int | `200` / `2000` | 指数退避 + 全抖动 |

当前工作区的整体 deadline 在持续有 token 的流中也会到期；生成可能超过默认 60s 时需显式增加 `timeout-ms`。心跳不会延长整体期限，重试/回退会分别使用各自的尝试预算。该行为包含在v0.4.0中，历史测量仍按原产物记录。

### 双向 header 透传（gateway.headers.*）

`upstream-allow`（默认 `anthropic-version`/`openai-beta`/`x-request-id`/`traceparent`/
`tracestate`/`baggage`）与 `client-allow`（`x-ratelimit-*`/`retry-after` 等）。尾部
`*` 前缀匹配；`Authorization`/Host/逐跳头/Content-Type 等受保护头**无论配置如何都
不透传**（文件/转写上传体例外：Content-Type 携带 boundary，即使可选白名单为空也保留）。v0.4.0已修复该上传头原先被删除的问题；通过白名单的 `anthropic-version` 替换 provider 默认值，只发送一个版本头。

### 模型目录与预算（gateway.models[] / api-keys[].budget-micro-usd）

`gateway.models[].{model,provider,context-window-tokens,input-price-micro-usd-per-million,output-price-micro-usd-per-million}`；
`*` 条目为未知模型兜底。key 预算为累计微美元，到额即拒 429 `spend budget exceeded`。

### 密钥管理（gateway.keys-store-path）

当前应用的 Key 统一落 SQLite；`gateway.keys-store-path` 指向旧 JSON 导入源，空值仅关闭旧文件导入，不关闭 SQLite 持久化。
新库首次启动导入旧 JSON 与配置 Key，并记录一次性引导标记。之后新增、轮换和吊销通过控制面完成，重启不会以配置恢复已吊销凭据。
默认数据库位于该路径的父目录（路径为空时 `./data/llmgw-control.db`），可用 `LLMGW_CONTROL_DB` 显式指定。
迁移时保持旧 `hash-keys-at-rest` 设置，以正确识别旧明文/摘要及轮换链；导入后的 SQLite 始终仅保存摘要。

### 观测（gateway.observability.request-log-capacity / traceparent）

请求环形日志容量（`GET /admin/requests`）；traceparent/tracestate/baggage 默认
透传上游，使用 `-Potel` 构建后以 `management.opentelemetry.tracing.export.otlp.endpoint` 指定 OTLP/HTTP 收件地址（包含 /v1/traces），采样率由 `management.tracing.sampling.probability` 控制。执行 `python3 bin/smoke-otlp.py` 在本地检查两个引擎实际导出的普通和 SSE 聊天请求及上述四个字段。

### 内容治理（gateway.guardrails.*）

`deny-patterns[]`（正则 vs 提取的 prompt，命中 400）与 `http-url`（外接审核引擎，
POST `{model,prompt}` → `{action,reason}`，不可达或无效响应时返回 503）。

### 语义缓存键（gateway.cache.semantic-*）

`semantic-url` 指向 OpenAI 兼容 `/embeddings`。响应缓存保持租户/协议隔离的请求指纹精确键；
精确未命中时，可在保留模型和非文本参数的分区内做余弦相似度检索。只有受支持的
单条纯文本用户输入允许语义变化。embedder 故障时仅使用精确缓存。
`semantic-bucket-scale` 为兼容保留参数，当前默认治理链不使用分桶签名作响应键。

### 认证与密钥（gateway.auth.*，B1/B5）

| 键 | 默认 | 说明 |
|---|---|---|
| `jwt-secret` | `""` | HS256 JWT 校验密钥；空 = 关闭（仅静态 key） |
| `jwt-issuer` | `""` | 期望的 `iss`（空 = 不限制发行者；提供时必须为字符串） |
| `jwt-audience` | `""` | 期望的 `aud`；配置后必须存在且以字符串或字符串数组精确匹配（区分大小写） |
| `jwt-quota-tokens` | `1000000` | JWT 虚拟 key 的配额 |
| `rotate-overlap-seconds` | `300` | 轮换后旧 token 的宽限窗口 |
| `hash-keys-at-rest` | `true` | key 存储落 SHA-256（明文不落盘） |
| `admin-read-token` | `""` | 审计导出只读 token（仅 `/admin/audit/export` 接受，其他管理接口仍需完整 token） |

`exp` / `nbf` 可以不提供；提供时必须为 NumericDate 数值（支持小数秒），不能用字符串、null 或其他类型绕过校验。到达 `exp` 即过期；到达 `nbf` 才可用。当前不提供时钟偏移宽限。提供的 `iss` / `sub` 必须为字符串；为兼容现有配置，缺失或空白 `sub` 仍映射到 `jwt:anonymous`。

`gateway.auth.jwt-audience` 默认空，保留未启用 audience 校验的部署；面向多个服务共用签发方的部署应显式设置接收方。此选项只补充 HS256 JWT 声明约束，不包含 OIDC discovery、JWKS、公钥轮换或企业 SSO。

`admin-read-token` 的完整配置路径为 `gateway.admin-read-token`。只配置它时仅允许带
`X-Admin-Read-Token` 的审计导出，其他管理数据及写接口返回 401。两种 token 都为空
才进入开放演示模式；生产要求完整管理 token 非空，且与只读 token 不同。

### 限流与预算扩展（B4）

`gateway.model-limits[]`：`{model, tokens-per-second, burst}`，模型匹配 exact > 前缀 > `*`，
每个模型独立 token 桶（429 `model rate limit exceeded`）。
`gateway.group-budgets[]`：`{group, budget-micro-usd}`，组级金额估算预算（演示功能，生产禁用）
（429 `group spend budget exceeded`）。

### 语义缓存相似度（B2）

`gateway.cache.semantic-threshold`（0..1，0 = 关闭）开启余弦相似度检索；
`semantic-vector-capacity`（默认 5000）为进程内向量库容量。Redis 包共享响应缓存，
不共享这个向量索引，也不提供分布式 ANN；跨副本精确命中与语义命中不是同一能力。

### 治理参数热更新

`POST /admin/governance`（JSON 体，null 字段保持现值）原子换表：限流速率/桶容量、
缓存大小/TTL、熔断阈值/冷却。当前应用的路由统一通过 `/control/routes/publish` 发布；旧 `/admin/routes/reload` 对 SQLite 权威路由源返回409。

### 快照自动恢复（gateway.governance.snapshot-auto-restore）

当前应用使用 SQLite 持久累计用量，必须保持 `gateway.governance.snapshot-auto-restore=false`（默认）。
重启直接恢复数据库账本，不能以 JSON 快照覆盖累计用量或在途预留；开启旧自动恢复会阻止启动。
`/admin/snapshot/save` 可导出观测数据，`/admin/snapshot/load` 对此账本返回409。
未知结果通过控制面核对接口处理，核对必须给出原因且不能核销当前在途请求。

## 4. 代码默认 ≠ 随仓库发布值（重要）

`application.yml` 覆盖了部分 Java 字段默认值，其中两项差 **10 倍**。如果你把 `application.yml` 拿掉、或换用自己的配置文件而没显式声明这些项，行为会静默变化：

| 配置项 | `GatewayProperties.java` | `application.yml`（实际生效） | 差异 |
| --- | --- | --- | --- |
| `gateway.governance.rate-limit-tokens-per-second` | `10_000` | `100000` | **10×** |
| `gateway.governance.rate-limit-burst` | `20_000` | `200000` | **10×** |
| `gateway.upstream.executor-threads` | `32` | 未配置 → 实际 `32` | 一致，但**只靠代码兜底**，自建配置时容易漏 |
| 其余所有项 | — | 与代码默认一致 | — |

另外两个「配置为空时的隐式行为」也要记住：

- `gateway.routes` 为空 → 自动生成一条默认路由（`InMemoryRouteConfigSource`）。
- `gateway.api-keys` 为空 → 自动注册 `sk-demo`（`InMemoryApiKeyRegistry`），配额取 `gateway.governance.default-quota-tokens`。

---

## 5. Profile 详解

### 5.1 四个配置文件

| 文件 | 内容 | 何时生效 |
| --- | --- | --- |
| `application.yml` | 主配置，60 行 | 始终 |
| `application-webflux.yml` | `web-application-type: reactive` + `llmgw.engine: webflux` | `--spring.profiles.active=webflux`，或不指定时按 `spring.profiles.default` |
| `application-vt.yml` | `web-application-type: servlet` + `llmgw.engine: vt` | `--spring.profiles.active=vt` |
| `application-real.yml` | `mock.enabled: false` + `type: openai-compatible` + DashScope `base-url` + 一条 `dashscope` 路由 | 需与引擎 profile **组合**：`webflux,real` / `vt,real` |

### 5.2 组合与覆盖规则

```bash
# 只用引擎（默认 mock 上游）
--spring.profiles.active=webflux
--spring.profiles.active=vt

# 引擎 + 真实上游（profile 按书写顺序加载，后者覆盖前者）
--spring.profiles.active=webflux,real
```

`real` 里的 `gateway.mock.enabled: false` 不是可选项：少了它，9090 端口被占用时启动直接失败。`application-real.yml` 文件头注释专门写了这个坑。

### 5.3 为什么 `llmgw.engine` 不能手改

`EngineKindEnvironmentPostProcessor`（注册在 `META-INF/spring.factories`，`Ordered.LOWEST_PRECEDENCE`）在环境准备阶段读取 `llmgw.engine`，调用 `EngineKind.activate()` 写入 `System.getProperty("llmgw.engine")`，供 `DefaultGovernanceChain.engineLabel()` 给指标打标签。手动改成别的值会让指标标签失真（历史上有过恒为 `unknown` 的缺陷，CI 现在有断言）。**只通过 profile 切换引擎**。

---

## 6. 应用读取的环境变量

应用显式读取的控制面相关环境变量（非穷尽）：

| 变量 | 引用位置 | 用途 | 未设置时 |
| --- | --- | --- | --- |
| `LLMGW_ADMIN_TOKEN` | `application.yml:16` → `gateway.admin-token: ${LLMGW_ADMIN_TOKEN:}` | 管理面令牌 | 完整及只读管理 token 都为空 → 管理数据接口开放 |
| `LLMGW_CONTROL_COOKIE_SECURE` | `application.yml` → `gateway.control-cookie-secure: ${LLMGW_CONTROL_COOKIE_SECURE:false}` | 控制面会话 cookie `Secure` 属性 | `false`：纯 HTTP 本地运行可登录；TLS 部署应设 `true` |
| `LLMGW_CONTROL_DB_MAX_BYTES` | `ControlPlaneManagementConfiguration.storageGuard()` | 控制库大小上限 | 512 MiB；超过后管理写入 503 |
| `LLMGW_CONTROL_DB_MIN_FREE_BYTES` | `ControlPlaneManagementConfiguration.storageGuard()` | 控制库所在卷最小剩余空间 | 256 MiB；低于该值管理写入 503 |
| `DASHSCOPE_API_KEY` | `application.yml:21`、`application-real.yml:9`、`GatewayProperties.java:40` | 阿里百炼 / OpenAI 兼容上游密钥 | 空 → 不发 `Authorization` 头 |

`CONTRIBUTING.md` 明确要求：密钥通过 `DASHSCOPE_API_KEY` 注入，**永远不要写进文件**。仓库内无真实凭据。

其余 Spring Boot 标准环境变量（如 `SERVER_PORT`、`GATEWAY_REDIS_HOST`）通过宽松绑定生效——这正是 `run-*.sh` 要显式钉死 `--server.port=8080` 的原因：宿主注入 `SERVER__PORT` 之类变量会把端口抢走（本机实测被抢到 58458）。

---

## 7. 脚本级环境变量（实读汇总）

这些变量**不是应用配置**，只被 `bin/*.sh` / `bench/*` 读取，但对正确使用脚本很关键。默认值均来自脚本内 `${VAR:-default}` 实读。

### 7.1 启动与构建

| 变量 | 默认 | 使用位置 | 说明 |
| --- | --- | --- | --- |
| `PORT` | `8080` | `run-webflux.sh`、`run-vt.sh`、`bin/smoke-*.sh`、`bench-matrix.sh` | 网关端口 |
| `MOCK_PORT` | `9090` | `bin/smoke-*.sh`、`bench-matrix.sh` | mock 上游端口 |
| `GATEWAY_GC_OPTS` | `-XX:MaxGCPauseMillis=10` | `run-webflux.sh:9`、`run-vt.sh:9` | 来自 GC 矩阵实测（最大暂停 11.1ms → 6.6ms，吞吐无损）；设 `GATEWAY_GC_OPTS=""` 可关闭 |
| `JAVA_HOME` | 无（native 编译必填） | `build-native.sh:20-29` | 脚本检查 `$JAVA_HOME/bin/native-image` 可执行 |
| `NATIVE_GC` | 空（默认 Serial GC） | `build-native.sh:15` | `g1` → 选 `-Pnative-g1`（仅 Linux AMD64/AArch64） |
| `BINARY` | 空 | `smoke-stream-errors.sh`、`smoke-observability.sh:51` | 指向 native 二进制时改用该产物启动 |
| `JAVA_BIN` | `java` | `bench-matrix.sh:34` | 指定 java 可执行文件 |
| `JVM_OPTS` | 空 | `bench-matrix.sh:90`、`bench-gc-matrix.sh` | 额外 JVM 参数 |
| `CONTROL_JAR` | `bench/results/v8.1-final.jar` | `run-buffer-microbench.sh:12` | 微基准对照 jar |
| `JDK_JAVA` | `tools/jdk-25*/Contents/Home/bin/java` | `bench-shenandoah.sh:23` | Temurin 25 路径（Shenandoah 实验必须用 Temurin，不用 Oracle GraalVM） |

### 7.2 压测矩阵

| 变量 | 默认 | 使用位置 |
| --- | --- | --- |
| `VUS` | `50` | `bench-matrix.sh:12`、`wrk-baseline.sh:4`、`k6-*.js:28` |
| `DURATION` | `30s`（配对 A/B 为 `20s`） | `bench-matrix.sh:13`、`bench-paired-ab.sh:14`、`k6-*.js:29` |
| `WARMUP_DURATION` | `5s` | `bench-matrix.sh:14` |
| `ROUNDS` | `3` | `bench-matrix.sh:15` |
| `ENGINES` | `webflux vt` | `bench-matrix.sh:39` |
| `GOVS` | `on off` | `bench-matrix.sh:40` |
| `RUNTIMES` | `jvm native` | `bench-matrix.sh:41` |
| `MODES` | `json sse` | `bench-matrix.sh:42` |
| `MOCK_DELAY_MS` | `20` | `bench-matrix.sh:23` → 注入 `--gateway.mock.delay-ms` |
| `MOCK_CHUNK_INTERVAL_MS` | `10` | `bench-matrix.sh:24` → 注入 `--gateway.mock.chunk-interval-ms` |
| `PAYLOAD_BYTES` | `0` | `bench-matrix.sh:28`、`k6-*.js:12`；配对 A/B 必填语义 |
| `BENCH_DEFAULT_QUOTA` | `2000000000` | `bench-matrix.sh:60` → `--gateway.governance.default-quota-tokens` |
| `BENCH_KEY_QUOTA` | `1000000000000` | `bench-matrix.sh:61` → `--gateway.api-keys[0].quota-tokens` |
| `BENCH_LIMIT_QPS` | `2000000000` | `bench-matrix.sh:62` → `--gateway.governance.rate-limit-tokens-per-second` |
| `BENCH_LIMIT_BURST` | `2000000000` | `bench-matrix.sh:63` → `--gateway.governance.rate-limit-burst` |
| `ARM_A` / `ARM_B` | **必填**（`${VAR:?...}`） | `bench-paired-ab.sh:10-11`，基线 jar / 候选 jar |
| `PAIRS` | `4` | `bench-paired-ab.sh:13`、`bench-v9-io-ab.sh:21` |
| `VARIANTS` | `g1 zgc g1-coh g1-pause10 parallel serial` | `bench-gc-matrix.sh:19` |
| `NATIVE_WEBFLUX` / `NATIVE_VT` | `bin/native/llmgw-{webflux,vt}` | `bench-matrix.sh:6-7` |
| `CONNECTIONS` | `200` | `bench/wrk-baseline.sh:6` |
| `BASE_URL` | `http://127.0.0.1:8080` | `k6-json.js:5`、`k6-sse.js:5` |
| `API_KEY` | `sk-demo` | `k6-*.js:6` |
| `ENGINE` / `GOVERNANCE` / `RUNTIME` | `unknown` / `on` / `jvm` | `k6-*.js:7-9`，仅用于结果打标 |

> `BENCH_*` 四个准入阈值是**必须的**：演示默认配额几秒就打满 429，不覆盖的话压测数据全是限流噪声。这是 `bench/README.md` 明确的口径。

### 7.3 回归脚本

| 变量 | 默认 | 使用位置 |
| --- | --- | --- |
| `STREAMS` | `40` | `smoke-hot-reload.sh:15`，并发在途 SSE 路数 |
| `REDIS_PORT` | `6399` | `smoke-redis-cluster.sh:11` |
| `QUOTA` | `60` | `smoke-redis-cluster.sh:15` |
| `N` | `200` | `smoke-redis-cluster.sh:16` |

shell 契约可通过 `LLMGW_TEST_JAR` 固定被测 JAR。Redis 双副本额外使用 `LLMGW_TEST_REDIS_JAR`，需先分别保存默认/Redis 产物；`P1`/`P2` 默认 8080/8081，可选择空闲测试端口。`PORT` 控制主要 shell 契约端口；不可达上游 19999 用于故障注入。

---

## 8. Maven 构建 profile（`llmgw-app/pom.xml`）

| Profile | 作用 | 关键参数 |
| --- | --- | --- |
| `redis` | 加入 `llmgw-governance-redis` + Jedis | 默认 fat jar 不含任何 Redis 类；启用需 `-Predis` 且 `--gateway.redis.enabled=true` |
| `kqueue` | macOS 原生传输实验，加 `netty-transport-classes-kqueue` + native kqueue | classifier 默认 `osx-x86_64`；Apple silicon 用 `-Dllmgw.kqueue.classifier=osx-aarch_64` |
| `native` | GraalVM native-image | `--enable-url-protocols=http,https`、`-H:+ReportExceptionStackTraces`；Spring Boot 只对名字**恰好叫 `native`** 的 profile 自动接线 AOT |
| `native-g1` | 实验性 G1 GC native 构建 | 因为名字不叫 `native`，必须显式声明 `process-aot` / `add-reachability-metadata` / `classesDirectory`，否则 native-image 在 fat jar 上找不到主类 |

根 `pom.xml` 的 properties 也是可覆盖的构建参数：

| 属性 | 默认 | 说明 |
| --- | --- | --- |
| `llmgw.native.profile` | `webflux` | `build-native.sh` 按引擎传入 |
| `llmgw.native.image` | `llmgw` | `build-native.sh` 设为 `llmgw-webflux` / `llmgw-vt` |
| `llmgw.kqueue.classifier` | `osx-x86_64` | Apple silicon 覆盖为 `osx-aarch_64` |
| `java.version` / `maven.compiler.release` | `25` | 不要改，代码用 Java 25 特性 |
| `caffeine.version` / `openai-java.version` / `native-buildtools.version` | `3.3.1` / `4.100.0` / `1.1.18` | 依赖锁定 |

---

## 9. 配置示例配方

### 9.1 本地开发（零配置）

不用写任何东西，直接 `./bin/run-webflux.sh`。等价于：

```yaml
spring.profiles.active: webflux
server.port: 8080
gateway:
  upstream: { type: mock, base-url: "http://127.0.0.1:9090/mock/v1" }
  mock: { enabled: true, port: 9090, delay-ms: 20, chunks: 8, chunk-interval-ms: 10 }
  api-keys: [{ id: demo, token: sk-demo, quota-tokens: 1000000 }]
```

### 9.2 接任意 OpenAI 兼容上游（纯命令行，不改文件）

```bash
export DASHSCOPE_API_KEY='<密钥>'
java -jar llmgw-app/target/llmgw-app.jar \
  --spring.profiles.active=webflux,real \
  --gateway.upstream.base-url=http://127.0.0.1:8000/v1 \
  --gateway.routes[0].target-url=http://127.0.0.1:8000/v1 \
  --gateway.mock.enabled=false \
  --gateway.upstream.timeout-ms=120000
```

`real` profile 自带的 `routes[0].target-model: qwen-plus` 仍会生效（把请求体里的 `model` 改写为 `qwen-plus`）。如果目标服务不认这个模型名，用 `--gateway.routes[0].target-model=` 清空，或直接不用 `real` profile、改成逐项手写配置。`base-url` 与 `routes[0].target-url` 要一起覆盖，否则路由仍指向 DashScope。

### 9.3 生产/共享环境最小安全配置

```bash
export LLMGW_ADMIN_TOKEN="$(openssl rand -hex 24)"
export DASHSCOPE_API_KEY='<上游密钥>'

java -jar <jar> --spring.profiles.active=webflux,real \
  --server.address=127.0.0.1 \
  --server.port=8080 \
  --gateway.admin-token="$LLMGW_ADMIN_TOKEN" \
  --gateway.api-keys[0].id=prod-main \
  --gateway.api-keys[0].token='<强随机 token>' \
  --gateway.api-keys[0].quota-tokens=50000000 \
  --gateway.governance.rate-limit-tokens-per-second=5000 \
  --gateway.governance.rate-limit-burst=10000 \
  --gateway.mock.enabled=false
```

**持久化与配额**：当前应用默认使用单进程 SQLite，持久保存密钥、项目/key 累计 token 额度及预留、租户金额账本、会话、审计、资源目录与已发布路由。累计 token 准入使用原子预留，未知结果跨重启保守占额；估算与实际 usage 的偏差仍可能使最终用量超过预留，不能承诺供应商账单硬封顶。Redis 是可选治理后端，不改变 SQLite 权威或单进程部署范围。

**仍需外部补齐**：TLS/mTLS/WAF/入口防护、日志采集与轮转、持久卷与独立备份域、根密钥保管、告警及恢复演练。生产还须显式设置 `gateway.production=true`，按[生产部署指南](DEPLOYMENT.md#生产配置)配置非演示凭据、关闭 mock，并按[控制面操作](control-plane-operations.md)初始化账号、项目额度与备份；上述命令仅演示参数组合。安全边界见 [SECURITY.md](../SECURITY.md)。

### 9.4 加权路由 + fallback（配置文件形式）

```yaml
gateway:
  routes:
    - id: primary-a
      model: "*"
      target-url: https://provider-a.example.com/v1
      api-key: ${PROVIDER_A_KEY:}
      weight: 3
      fallbacks: [backup]
    - id: primary-b
      model: "*"
      target-url: https://provider-b.example.com/v1
      api-key: ${PROVIDER_B_KEY:}
      weight: 1
      fallbacks: [backup]
    - id: backup
      model: "*"
      target-url: https://backup.example.com/v1
      weight: 1
      fallbacks: []
```

`weight` 是负载比例（3:1），不是优先级；精确 `model` 匹配优先于 `*`；精确 model 的同组路由之间才参与加权。

### 9.5 运行时发布路由

使用`/control/`平台管理员会话，获取当前版本，然后携带当前CSRF和`expectedVersion`提交完整结构化JSON到`POST /control/routes/publish`。字段使用camelCase，供应商凭据使用`secretId`与其`tenantId/projectId`，禁止明文`apiKey`。回滚调用`POST /control/routes/rollback`并追加新版本；冲突返回409后重新读取候选版本。

SQLite提交与审计成功后才激活真实数据面，重启恢复最新已发布版本。旧`POST /admin/routes/reload`对当前权威路由源返回409。完整示例与权限见[控制面操作](control-plane-operations.md)和[OpenAPI](openapi.yaml)。

### 9.6 压测口径（脚本自动注入，不要手写）

```bash
# bench-matrix.sh 实际注入的 CLI 参数（节选）
--gateway.governance.default-quota-tokens=$BENCH_DEFAULT_QUOTA
--gateway.governance.rate-limit-tokens-per-second=$BENCH_LIMIT_QPS
--gateway.governance.rate-limit-burst=$BENCH_LIMIT_BURST
--gateway.api-keys[0].quota-tokens=$BENCH_KEY_QUOTA
--gateway.mock.delay-ms=$MOCK_DELAY_MS
--gateway.mock.chunk-interval-ms=$MOCK_CHUNK_INTERVAL_MS
```

---

## 10. 生效范围与热更新边界

| 配置 / 状态 | 能否运行时热更 | 机制 |
| --- | --- | --- |
| **路由表** | ✅ 能 | `/control/routes/publish`或`rollback`，版本冲突409；持久提交后激活，在途SSE保持原路由 |
| 累计用量账本 | 不能用快照覆盖 | SQLite自动恢复；未知结果通过`/control/quotas/reconcile`核对，不能清除在途 |
| 客户端key | 能 | 首次引导后由`/control/keys`管理；配置/旧JSON不在重启时覆盖已持久状态 |
| rate/burst/cache/circuit 支持字段 | ✅ 能 | `POST /admin/governance` 更新 DynamicGovernanceSettings；不支持的构造期字段仍需重启 |
| `governance-enabled` / `admin-token` / `max-request-bytes` | ❌ 不能 | 启动时绑定 |
| `upstream.*` / `mock.*` / `server.port` | ❌ 不能 | 启动时绑定；mock 是构造期决定是否起服务 |
| 引擎 / profile | ❌ 不能 | profile 决定组件扫描，native 下更是构建期求值 |

> 热替换路由时，在途请求的 fallback 链按**当前表**解析；如果旧 id 被删掉，降级为空链。替换前确认所有在途请求已收尾，或接受这个语义。

---

## 11. 配置校验与常见错误

| 现象 | 原因 | 处理 |
| --- | --- | --- |
| 启动失败，9090 端口被占 | 用 `real` 或自定义上游时忘了 `gateway.mock.enabled=false` | 显式加该参数；`application-real.yml` 已内置 |
| 请求打到 404 / 上游路径重复 | 上游基址与协议端点不匹配 | 通常配置到 `/v1`；已经以正确协议后缀结尾的完整 URL 会复用 |
| 上游返回 401 | `api-key` 为空或仍是字面量 `${...}`；此时网关**不发** `Authorization` 头 | 通过 `DASHSCOPE_API_KEY` 注入真实值 |
| `/admin/routes/reload` 400 | `specs` 为空；`id` 空白/重复；`targetUrl` 非 http(s)；`fallback` 引用了不存在的 id | 按 `AdminController.reloadRoutes` 的校验逐条修；字段名用 camelCase |
| `/admin/routes/reload` 409 | `RouteConfigSource` 只读或不可用 | 当前SQLite权威源不接受旧入口替换；使用/control/routes/publish |
| `/admin/*` 401 | 设置了 `LLMGW_ADMIN_TOKEN` 但请求没带 `X-Admin-Token` | 补头；未设置令牌时是放行 |
| 指标里 `engine=unknown` | `llmgw.engine` 未通过 profile 正确设置 | 用 `--spring.profiles.active=webflux|vt` 启动，别手改 `llmgw.engine` |
| 压测全是 429 | 用了演示默认配额 | 走 `bench-matrix.sh`，或手动注入 `BENCH_*` 四个极大阈值 |
| 端口跑到 58458 之类 | 宿主 `SERVER__PORT` 经宽松绑定抢走了端口 | 用 `bin/run-*.sh`，或显式 `--server.port=8080` |
| 改了 yml 但没生效 | 打进 jar 的 `application.yml` 是构建期资源 | 重新 `./bin/build.sh`；或改用命令行参数（优先级更高、无需重编） |
| native 二进制行为与预期不符 | 配置/引擎在 AOT 构建期已固化 | 按引擎分编；运行期只能传 Spring Boot 支持的参数 |

---

## 12. 安全配置与忽略规则

`.gitignore` 已为敏感文件预留规则：

```
.env / .env.*                # 仅放行 .env.example（该文件实际不存在）
application-local.yml        # 本地覆盖配置
*.pem / *.key / *.p12 / *.jks
data/                        # 快照目录
llmgw-snapshot.json
*.tar.gz / tools/            # 本地 JDK、GraalVM 工具链
bench/results/ / target/ / bin/native/
```

配置层面的硬性要求（`SECURITY.md`）：

1. `LLMGW_ADMIN_TOKEN` 在**任何共享环境**必须设置，否则 `/admin/*` 全员可读写（其中路由替换及快照覆盖仍被SQLite权威源拒绝）。
2. 删除字面量 `sk-demo`，替换 `gateway.api-keys`。
3. 上游密钥通过外部环境或/control/secrets的加密存储注入；`/admin/routes` 只回 `apiKeyConfigured` 布尔值，不回显密钥。
4. 无内建 TLS / mTLS / WAF，传输加密与入口防护由前置反向代理或服务网格承担。
5. 响应头按gateway.headers.client-allow白名单透传，受保护头始终剥离。
6. 配额不是硬上限；累计token治理不是财务硬预算。

---

## 13. 附录：带注释的 `application.yml` 全文

```yaml
spring:
  application:
    name: llmgw
  profiles:
    default: webflux              # 不指定 profile 时用 WebFlux
  threads:
    virtual:
      enabled: true               # 治理旁路虚拟线程依赖

server:
  port: 8080

gateway:
  governance-enabled: true        # false = 纯透传对照
  admin-token: ${LLMGW_ADMIN_TOKEN:}   # 两种管理 token 都为空才不鉴权（仅限本地）
  max-request-bytes: 4194304      # 4MB，超限 413
  upstream:
    type: mock                    # mock | openai-compatible
    base-url: http://127.0.0.1:9090/mock/v1   # 会自动追加 /chat/completions
    api-key: ${DASHSCOPE_API_KEY:}
    timeout-ms: 60000             # 单次上游尝试的整体超时，覆盖正文
    # executor-threads: 32        # 未显式配置，取代码默认 32
  governance:
    default-quota-tokens: 1000000
    rate-limit-tokens-per-second: 100000   # 代码默认 10000，此处覆盖为 10×
    rate-limit-burst: 200000               # 代码默认 20000，此处覆盖为 10×
    cache-max-size: 1000
    cache-ttl-seconds: 300
    snapshot-path: ./data/llmgw-snapshot.json
    circuit-failure-threshold: 5          # <=0 禁用熔断
    circuit-cooldown-ms: 30000
  mock:
    enabled: true                 # 接真实上游必须 false
    port: 9090
    delay-ms: 20
    chunks: 8
    chunk-interval-ms: 10         # 主矩阵：20 + 8×10 ≈ 100ms
  routes:
    - id: mock-primary
      model: "*"
      target-url: http://127.0.0.1:9090/mock/v1
      weight: 1
      fallbacks: []
  api-keys:
    - id: demo
      token: sk-demo              # 生产必须替换
      name: demo
      quota-tokens: 1000000
      allowed-models: []          # 空 = 不限制

management:
  endpoints:
    web:
      exposure:
        include: health,info,metrics,prometheus
```

---

**怎么装、怎么跑、怎么用、坏了怎么修**，见 [USER_GUIDE.md](USER_GUIDE.md)。

## 原生扩展选择补充

`gateway.extension-modules` 是在内建模块后加载的 命名模块名列表，默认空。模块在 seal 前显式替换绑定，未知模块失败。`gateway.tokenizer` 默认 `heuristic`；`jtokkit` 需要 `-Pjtokkit`，配置了但未链接时失败。真实 tokenizer 只作用于支持的文本准入估算；authoritative usage 和媒体单位语义不变。基础类 `GatewayProperties.validate()` 在原生治理入口和 Boot 绑定后均执行，基础不再实现 InitializingBean。

## 单机运行与对账

本地 Maven 应用包固定为 `llmgw-app/target/llmgw-app.jar`。发布包保留版本号。切换 profile 前将上一份包复制到独立目录并记录 SHA-256，使用绝对路径设置 `LLMGW_TEST_JAR`。不要并行写入同一构建目录。

Compose 预留 90 秒停机时间，Spring 每阶段 70 秒。普通 JSON 路由可从总时限 60 秒、连接 5 秒、首响应 15 秒、空闲 20 秒开始试验。长推理和音频应分别测量首响应和最大事件间隔，再调整 gateway.upstream 下的 timeout-ms、connect-timeout-ms、first-byte-timeout-ms、idle-read-timeout-ms。总时限增加时同步调整反向代理和排空窗口。多阶段停机可能超过单阶段时限。

收到重复请求的 409 后，用 call 字段查询 `GET /control/billing/calls/{callId}`（仅平台管理员）。claim 是防重记录，reservation 是实际预留和处置。只有 claim 时不能据此认定已扣费。历史记录缺关联时显示 unlinked，须另查原始凭证。人工结算或释放需提供 reason 和 evidenceRef，例如工单编号，勿填密钥或正文。settle-pending 未传 actualNano 时沿用原始终态证据。账务结案不会清除 unknown 防重记录。

正文表查询和导出在读取时排除到期记录。导出沿用数组，检查 X-LLMGW-EOF，未结束时将 X-LLMGW-Next-Time 和已编码的 X-LLMGW-Next-Id 分别传给 beforeTime、beforeId。返回 413 时提高 maxBytes，最多 4 MiB。超出上限的单行需要受控离线处理。
