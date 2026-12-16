# 2026-12-13 单机网关修复验证

基于 a5a9326 工作区。保留[原审查](../reviews/2026-12-12-gateway-review.md)作为修复前证据。实际应用产物按 profile 分别保存后计算 SHA-256。

| Maven verify | 执行通过 | 跳过 | 应用 JAR SHA-256 |
|---|---:|---:|---|
| 默认 | 1493 | 26 | 6e322cd4a7e1c7c273afa1b99f9dff691f18661f566e4801e200bbffcbdc86c1 |
| redis | 1519 | 0 | 37f1c24f80d6e598e29aa31634d6ff043beb778bd5522f7d29d66a8d70c883af |
| jtokkit,otel | 1493 | 26 | 3dad5c0edd4b9046d526a9c6f9df4d03802330e87c66352d39a192c43a197e41 |

默认和 jtokkit,otel 跳过的 26 项 Redis 用例在独立本地 Redis 实例执行。模块布局 236 项、原生边界、6 项 Python 边界测试、Java 风格门禁、OpenAPI、CI、发布与 Compose YAML 通过。

外部回归用 LLMGW_TEST_JAR 固定默认包。计费 24、Gemini 18、流式 67、扩展 54、加固 46 项通过，租户隔离、管理鉴权、JWT、控制面通过。初次并行运行发生暂存目录占用及启动等待超时，隔离暂存目录、端口并使用 -XX:TieredStopAtLevel=1 重跑受影响的构建和脚本后通过。未用于性能测量。

执行 python3 bin/smoke-billing-recovery.py --restart-only --engine vt 和 webflux，各 34 项通过。用真实请求摘要构造占位后、预留后、提交后、结算后未更新幂等记录四类数据库状态，再重启查询，验证人工凭证释放后仍防重。未逐点杀进程。临时卷创建未完成，未跑独立异盘恢复。未验证真实供应商、OTLP 接收、容器停机、Native 和生产负载。磁盘空间阈值只做准入保护，硬限额由部署卷提供。

## 补测结果（2026-12-13 启动）

上节为首轮记录。以下外部场景使用上表默认包（6e322cd4），另列修复后的验证，未用历史二进制替代本次 Native 产物。

### 真实上游和进程退出

real 配置经 VT、WebFlux 分别向 DashScope qwen-plus 发送一条合成短提示，最多 4 个输出 token。均返回非空 choices，单次往返约 2.73 和 2.54 秒。未验证真实工具调用、长流或上游账单。

在测试副本编译暂停点，外部进程在到达目标后发送 SIGKILL，验证退出码为 -9。发送后场景由模拟上游实际收完请求并暂停响应。随后使用未插桩默认包打开原库、提交同键并检查上游次数及数据库。两个引擎各四个断点全部通过，均返回 409、幂等状态 unknown，保留调用号。

| 中断点 | 含重试的累计上游次数 | 重启后预留 | 余额（nano-CNY） |
|---|---:|---|---:|
| 幂等占位提交后 | 0 | 无 | 10000000 |
| 费用预留提交后 | 0 | pendingVerify | 10000000 |
| 上游收到请求后 | 1 | pendingVerify | 10000000 |
| 结算后、幂等终态前 | 1 | settled | 9999000 |

### 容器、备份和负载

以 Dockerfile 运行阶段和首轮固定 JAR 构建镜像。两引擎各启动两次，非 root、只读根文件系统、管理员重新登录、JSON/SSE 与数据卷持久化检查均通过。容器内以磁盘文件系统为源、/dev/shm 为不同文件系统的临时目标执行 smoke-billing-recovery.py，各 40/40。覆盖同盘拒绝、校验和篡改拒绝、恢复余额、维护模式和凭证处置。内存卷在退出后即丢失，不能据此承诺异机或独立物理磁盘灾备。

| 模拟上游场景 | VT | WebFlux |
|---|---|---|
| JVM 12 并发，JSON 和 SSE 各半 | 240/240，客户端 P95 459 ms | 240/240，客户端 P95 763 ms |
| Docker 限制 2 CPU、2 GiB，12 并发，84 JSON + 12 SSE | 96/96，10.72 s | 96/96，11.56 s |
| 首行后执行 docker stop -t 90 | 收到 [DONE]，7.36 s | 收到 [DONE]，10.69 s |

两次停机均退出 143，未触发 OOM。以上为短时本地验证，启用 TieredStopAtLevel=1，宿主同时执行构建。没有生产流量回放或持续容量测量，不作为生产吞吐承诺。

## 补测中发现的问题与复验（2026-12-14）

1. 首轮 OTel 包只有追踪桥和导出器，两个引擎均未向本地 HTTP 收集器投递。补入 Spring Boot 的 micrometer-tracing-opentelemetry 自动配置，保留 OtelTracer 桥，直接注入 ObservationRegistry。第一次收到数据后仍缺模型字段，定位到治理回调已切换线程。将观测写入提前到切换前，账务和审计仍由原执行器处理。
2. 新增 `bin/smoke-otlp.py`，由 CI 的组合 profile 构建后执行。用下面的 jtokkit,otel 包在本地接收 /v1/traces，检查 Protobuf 类型、服务名和聊天路径。VT 收到 945 字节，模型、输入和输出 token、用量来源四个字段名均存在。WebFlux 收到 413 字节，聊天路径存在，未见模型字段。WebFlux 异步回调没有当前 observation 时仍按既有文档降级。检查只断言字段存在，未解码数值或验证外部平台入库。
3. VT 原生包首轮仅 30/34，四次调用详情查询均失败。为 Claim 和 Disposition 两个嵌套响应记录补充 GatewayRuntimeHints 注册与单测。隔离副本使用 GraalVM JDK 25、macOS x86_64 和 -Ob 快速编译。执行 `LLMGW_TEST_JAR=/绝对路径/llmgw-vt python3 bin/smoke-billing-recovery.py --binary --engine vt --restart-only`，修复后 34/34，SHA-256 为 `5ce4bf09cffe4278a9419b83f6f97789c7a19b307707fccc3e74b686c97454f7`。本项验证原库重启，不含原生包异盘恢复和发布优化性能。
4. Redis 构建中出现模拟上游发完终帧再断开时客户端未读完缓冲区的偶发失败。仅修改 MockUpstreamDeepSeekTest 的采集方式，改用 BodySubscribers.ofByteArrayConsumer 逐块保留字节后统一解码。保留 200、异常断开、终帧及解码语义断言。终帧后断开和中途断流各复跑 50 次，100/100 通过。

### 修复后 Maven 验证

| 配置 | 通过 | 跳过 | JAR SHA-256 |
|---|---:|---:|---|
| 默认 | 1493 | 26 | 16c9a5a03f191cc748923f1507100b0237fa612c102fb1820f0e8aa695348510 |
| jtokkit,otel | 1493 | 26 | e41f65cc8d70ebffe6f1325aa739e0e569067dfd909576fccb741c43c578f078 |
| redis | 1519 | 0 | a5f8fd3c1142047f7eafcd424c3ec98203a9eaef506be12439e946a71d455264 |

默认和追踪构建在测试采集方式改动前完成。Redis 使用独立临时实例，复跑后已关闭。布局 236 项、原生边界、Python 原生检查 6 项、OpenAPI 与工作流和 Compose YAML 均通过。真实供应商、强制退出、容器和负载数据属于上节标注的首轮默认包，未将这些结果重算为新包成绩。

### WebFlux 原生复验

首次构建跨夜中断，复用隔离副本的 AOT 输出及 Maven 生成的 native-image 参数继续编译。使用相同脚本并指定 --binary --engine webflux --restart-only，34/34 通过，包含四项重启后调用详情查询。WebFlux Native SHA-256 为 `6f5eb944d8b84a281fcd65c23ad4b9f2faf923442ed716e9310d68676ab6ee51`。两个原生包共 68/68。
