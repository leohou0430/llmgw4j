# llmgw4j 部署指南（v0.5.2）

> v0.5.0 使用项目内原生 SPI。内部 API、模块及 Redis 配置升级方式见 [扩展与迁移说明](EXTENSIONS.md)。

当前版本的单进程2CPU/2GiB上传与恢复场景见[本轮修复验证](reviews/2026-11-16-remediation/README.md)。[较早容量审查](verification/capacity/2026-11-11/README.md)保留原产物归属；长生成按[配置说明](CONFIGURATION.md)显式设置整体尝试期限。

当前工作区采用单进程 Java + SQLite 控制面，部署前按 [控制面说明](control-plane-operations.md) 配置数据库持久卷、独占暂存目录、管理员账号及根密钥。Redis profile 仅替换其治理能力，密钥、累计 token 账本与已发布路由仍以本实例 SQLite 为权威；本轮不支持多网关副本共享此库。历史容量报告不能替代当前产物验收。

## TLS 立场

llmgw4j 与 LiteLLM、OneAPI 等应用级网关采取相同立场：**网关进程本身保持纯 HTTP，
TLS 在前置代理终止**。理由：

1. 字节保真是本网关的核心契约——TLS 属于传输层，与 SSE 契约/计费/容错正交，
   交给久经考验的 nginx/Envoy 比自建 JSSE 配置更可靠；
2. 前置代理同时承担 WAF、mTLS 客户端认证、全站限流——这些是 API 网关层的职责
   （见 gap-analysis「自研 vs 采用」一节）；
3. 将证书轮换和 TLS 策略集中在已有入口层。

需要网关进程内 TLS 的部署（如无法引入前置代理），用 Spring Boot 标准配置即可：
`server.ssl.*`（Boot 4 原生支持，无需改代码）。

## 推荐拓扑

```
clients ──HTTPS──> nginx (TLS/WAF/mTLS) ──HTTP──> llmgw4j (:8080) ──HTTPS──> providers
```

### docker compose（nginx 前置 + 网关 + 可选 Redis）

```yaml
services:
  tls:
    image: nginx:alpine
    ports: ["443:443"]
    volumes:
      - ./deploy/nginx.conf:/etc/nginx/conf.d/default.conf:ro
      - ./deploy/certs:/etc/nginx/certs:ro
    depends_on: [gateway]

  gateway:
    build: .
    environment:
      LLMGW_ADMIN_TOKEN: ${LLMGW_ADMIN_TOKEN}
      DASHSCOPE_API_KEY: ${DASHSCOPE_API_KEY}
    # 不对外暴露 8080：仅 nginx 可达
    expose: ["8080"]
```

`deploy/nginx.conf` 最小配置：

```nginx
server {
  listen 443 ssl;
  ssl_certificate     /etc/nginx/certs/fullchain.pem;
  ssl_certificate_key /etc/nginx/certs/privkey.pem;

  # SSE 长连接必须关掉缓冲，否则心跳/流式都会被攒到结束才吐
  location / {
    proxy_pass http://gateway:8080;
    proxy_http_version 1.1;
    proxy_buffering off;
    proxy_cache off;
    proxy_read_timeout 300s;   # 与 gateway.upstream.timeout-ms 对齐
    proxy_set_header Connection "";
  }
}
```

## 本地容器演示

`docker compose up --build` 仅绑定 `127.0.0.1:8080`，保留演示 key 与 mock。
不要将这个演示配置原样转为公网生产部署。

镜像以专用 UID/GID `10001:10001` 运行，JAR 与 `/app` 保持只读权限，
只有 `/app/data`（0700）作为持久可写目录；Java 临时文件仍需要可写的 `/tmp`。
新建 Docker 命名卷会继承该数据目录的所有权。绑定宿主目录或复用旧 root 所有的卷时，
先离线备份，再由宿主/卷管理员将该卷目录及其中的数据库、WAL/SHM和录制文件
移交给 `10001:10001`；不要通过 `chmod 777` 或改回 root 用户绕过权限。
容器可以配合只读根文件系统、`/tmp` tmpfs 与 `/app/data` 数据卷运行。
SQLite JDBC 需要在临时目录解压并加载本地库，`/tmp` tmpfs 应显式配置
`rw,exec,nosuid,nodev`；Docker 默认的 `noexec` tmpfs 会阻止数据库初始化。

本地验证非 root 权限、两引擎 JSON/SSE、控制面登录及持久卷重启：

```sh
docker build -t llmgw-container-test .
python3 bin/smoke-container.py --image llmgw-container-test
```

脚本只创建并清理本次随机命名的容器和数据卷，使用合成管理员身份，不访问真实供应商。

## Redis 治理包

```bash
# override 同时负责编译 Redis profile、启用治理包并配置 Redis 地址。
docker compose -f docker-compose.yml -f docker-compose.redis.yml up --build
# 等价镜像构建：Dockerfile 会实际消费此参数。
docker build --build-arg MAVEN_PROFILES=-Predis -t llmgw4j:redis .
```

原生 Redis 包提供 `TokenLimiter` / `UsageLedger` / `CircuitBreaker` / `ApiKeyRegistry` /
`SemanticCache` / `TaskRouteSticky` 实现；当前应用仅启用适用的治理替换，Key 与累计 token 账本保持 SQLite 权威。独立 SPI 的共享状态能力不代表应用支持多副本。
Redis 服务使用 AOF 数据卷，但仍需自行定义备份、故障恢复和一致性验证方案。
**金额 `BudgetLedger`、请求日志与快照文件仍为本地实现，不提供分布式财务级预算。**
Redis提供可选限流、熔断和缓存等能力，密钥、累计token账本和发布路由仍以本实例SQLite为权威。部署范围为单进程，不运行多个网关共享SQLite；独立Redis原生SPI的历史迁移说明见配置文档。

## 生产配置

在独立配置文件中显式启用生产模式，并替换整个演示 key 与路由列表：

```yaml
gateway:
  production: true
  governance-enabled: true
  admin-token: ${LLMGW_ADMIN_TOKEN}
  api-keys:
    - id: team-a
      token: ${LLMGW_CLIENT_TOKEN}
      quota-tokens: 1000000
  mock:
    enabled: false
  upstream:
    type: openai-compatible
    base-url: ${LLMGW_UPSTREAM_URL}
    api-key: ${LLMGW_UPSTREAM_KEY}
  routes:
    - id: provider-a
      model: "*"
      target-url: ${LLMGW_UPSTREAM_URL}
      api-key: ${LLMGW_UPSTREAM_KEY}
```

容器将文件挂载到 `/app/config/application.yml`；提供非空强随机管理与客户端凭据、
真实上游地址和密钥。`SPRING_PROFILES_ACTIVE` 仍只选择 `webflux` 或 `vt` 数据面。
不要使用占位演示 key，不要关闭生产治理，也不要启用生产模式禁止的旧
`api-keys[].budget-micro-usd` / `group-budgets[]` 估算预算。租户预付费使用独立的
SQLite 持久账本，配置价格、充值与未知费用对账见[控制面操作](control-plane-operations.md)。
生产校验不是财务对账保证；对供应商最终收费仍须保留对账与告警。

## 生产清单

- [ ] `gateway.production=true`，管理 token 和客户端 key 已配置且不是示例值
- [ ] 前置 TLS、`/admin` 内网隔离，数据面端口不直接暴露公网
- [ ] 明确 token 配额允许估算偏差；没有把旧内存估算预算或持久金额账本当作供应商账单硬封顶
- [ ] 保持单进程部署，数据库、暂存与录制目录由实例独占；启用 Redis 不代表支持多副本共享 SQLite
- [ ] 审核依赖故障时返回 503；缓存、向量检索等优化能力可独立降级
- [ ] 超时结果未知时不自动重复提交付费操作
- [ ] 观测：`-Potel` + OTLP collector；配好指标、告警和审计保留策略
- [ ] 按实际长连接、外部依赖延迟和文件大小做容量测试，不以 mock 性能替代

## 验证与发布

`main` CI 执行默认、Redis 和 Redis/jtokkit/otel 组合 profile 的 clean verify、真实 Redis JUnit、YAML/OpenAPI/模块布局、Python 基准测试，以及双引擎契约、隔离和管理/JWT 鉴权回归。

tag 必须与 Maven 版本一致（本版 `v0.5.2` / `0.5.2`）。推送 tag 后，Release workflow 先验证默认 JAR 及契约，再验证 Redis JAR；随后分别构建 Linux amd64 WebFlux 和 VT native，并运行各自的协议、流式、鉴权、计费与恢复契约。全部通过后才统一发布默认/Redis JAR、两种 native、文档包及 SHA256SUMS。其他平台需自行构建；native 契约不等于性能复测。

```sh
git push origin main
# 等待 main CI 通过后再标记已经验证的 commit
git tag -a v0.5.2 -m 'llmgw4j v0.5.2'
git push origin v0.5.2
gh run list --workflow release.yml
```

[版本说明](releases/v0.5.2.md)列出资产和兼容边界。发布产物下载后校验 SHA256SUMS；日志和 Actions 的 commit SHA 是验收依据，不能只看 tag 存在。本流程不发布容器镜像或 Maven Central；后者需要另行配置签名、命名空间、凭据及部署插件并独立验收。

### 资源和内存限制补充

文件与批任务按持久项目目录授权，同项目多key共享；列表只返回项目目录。创建来源配置固定，文件引用不会跨上游fallback。未知/跨项目404。

默认`gateway.max-response-bytes=4194304`、`gateway.max-concurrent-requests=64`；成功SSE另有单行边界，上传有界暂存，受支持的文件下载流式转发。放宽边界前验证并发总内存、取消与恢复。SQLite持久卷包含WAL/SHM，根密钥单独管理；不能通过共享旧JSON文件获得分布式一致性。

## Linux WebFlux G1 可选构建

在Linux Oracle GraalVM环境，可用已有命令`NATIVE_GC=g1 ./bin/build-native.sh webflux`显式选择G1。默认GC不变。[2C2G验收报告](verification/native-g1/2026-11-12/README.md)中G1相较Serial native的SSE端到端p99降低16.7%，CPU/成功请求与峰值内存增加；两组64连接慢读、恢复与本地TLS通过。该证据只覆盖Linux amd64 WebFlux/default组合的本地SSE，不代表G1 VT/Redis或JSON性能已验收。
