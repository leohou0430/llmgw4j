# 计费终态恢复加固验证（2026-11-30，进行中）

本轮围绕终态失败收敛与恢复合同加固：`BillableCall` 终态证据持久化（ADR-0007 任务链）、VT billing-disabled 文件上传 NPE 修复、控制面非法 `actualNano` 400 映射、恢复冒烟终态证据合同、文档同步。本记录随验证推进更新；状态改为"已完成"前所有条目均为实际执行产物，不以计划替代。

## 变更与产物摘要

- `BillableCall.PersistenceException`（继承 `IllegalStateException`）与 `attemptTerminal`/`attemptReleaseUnsubmitted`（返回真实转换结果）；`prepareTerminal` 在账本支持 `TerminalRecovery` 时先持久化完整 `TerminalEvidence` 再结算/释放；`markUnknown` 在终态写失败或计算失败时不再把已知证据降级为 unknown。
- SQLite V14 `billing_terminal_evidence`（reservation_id 主键、完整冻结价、失败诊断、`INSERT ... ON CONFLICT DO NOTHING`；指纹冲突抛异常）。`SqliteBillingLedger` 构造降级只针对**无**终态证据的遗留 reserved；带证据的 reserved 保持 reserved 并进入待核验列表，可按原证据结算、人工核验金额或释放。
- VT `VirtualThreadGatewayController` 文件上传 catch 分支补 `billable != null` 守卫（billing-disabled 时 no-op attempt 路径下 `billable` 为 null）。
- 控制面 `settlePending` 非法 `actualNano` 映射 400（原 `NumberFormatException` 500）。
- 冒烟 `smoke-billing-recovery.py` 新增终态证据合同 6 项：重启保留证据不降级、证据预留保持 reserved、原证据免人工金额结算（2000+1000 token、价格 1M/2M nano → postedNano 4000）、重放幂等、单次扣款且证据清除、占额释放。
- Native 反射缺口修复：`Migrations.all()` 运行时以 `Class.forName` 解析 billing/idempotency/approval 三个 migration holder（persistence 编译期不依赖这些 pack），native 镜像里这三个类无反射元数据时 V10–V14 静默跳过、首个 store bean 因表缺失启动崩溃；`GatewayRuntimeHints` 新增 `registerSqliteMigrations` 注册反射，`ExtensionRuntimeHintsTest` 增加 2 项回归。
- 文档：README 双语全量计数 1230 → 1450（本轮实测口径）；`docs/releases/v0.5.0.md` 迁移目标 V13 → V14；`docs/control-plane-operations.md` 构造降级语义与演练覆盖更新。

## 验证矩阵（本轮会话实际执行）

| 验证 | 结果 |
|---|---|
| 跨模块终态回归矩阵 | BillingLifecycleTest 30、WebFlux AudioLifecycleTest 66、VT AudioLifecycleTest 45、SqliteBillingLedgerTest 22、控制面账务 8，共 171 项全过（`/tmp/llmgw-terminal-recovery-tests-32.log`） |
| 全量 `mvn -o clean verify`（#33 修复后最终源码，29 模块聚合行） | 1450 项、0 失败、0 错误、26 条件跳过，BUILD SUCCESS 2026-11-30T22:49（`/tmp/llmgw-terminal-recovery-verify-3.log`） |
| 最终 JAR `sha256` | `d9328e111dfeb063fd16a6de333cfb9046f0849991e806e46c26b7b4e6806777`（固定于 `/tmp/llmgw-terminal-recovery-default.jar`） |
| `smoke-billing.py`（最终 JAR，双引擎） | 24/24（`/tmp/llmgw-terminal-recovery-smoke-final.log`） |
| `smoke-billing-recovery.py --engine webflux`（最终 JAR，独立 APFS 备份域 /dev/disk4s1） | 28/28 |
| `smoke-billing-recovery.py --engine vt`（同上） | 28/28 |
| 项目静态检查（此轮改动后复跑） | `check-module-layout.sh` PASS=219 FAIL=0；`check-native-boundaries.py` 556 文件/57 模块/24 描述符/37 扩展；`test_native_*.py` 6 OK；control recovery 契约检查 12 OK |
| `mvn -o clean verify -Predis` | 1450 项、0 失败，BUILD SUCCESS 2026-11-30T22:59；Redis 模块 26 项为条件测试（`LLMGW_TEST_REDIS_PORT` 未设时跳过，见下行补跑） |
| Redis 单测真实执行（独立实例 6399，`LLMGW_TEST_REDIS_PORT` 导出，`-Dtest` 过滤 + `-am`） | RedisConsistencyTest 20/20、RedisTokenLimiterTest 6/6，0 skipped，BUILD SUCCESS；实例 `shutdown nosave` 清理（`/tmp/llmgw-redis-unit-final.log`） |
| Redis 变体 JAR `sha256` | `de74d57cfcab9aa6acd0f89ec11ca04daae5262ad4bafdff9c09fa6f66966f32`（`-Predis` 构建，固定于 `/tmp/llmgw-redis-final.jar`，替代 v0.5.0 时的旧 `bench/results/v10-redis.jar`） |
| `smoke-redis-recovery.py --jar /tmp/llmgw-redis-final.jar` | 5/5 PASS（共享账本、副本重启、Redis 故障 fail-closed、重连与 Lua 重载、共享文件所有权）（`/tmp/llmgw-redis-smoke-final.log`） |
| `smoke-redis-cluster.sh`（默认 d9328e11 + Redis de74d57c，独立端口段 P1=18080/P2=18081/REDIS=16399/MOCK=19093） | 7/7 PASS（默认 JAR 无 redis 类边界、共享配额准入/拒绝/不超支、双副本快照一致、Redis bucket 封顶）（`/tmp/llmgw-redis-cluster-final.log`） |
| Docker 停止行为（JRE 容器挂载 d9328e11，`exec java` 与项目 Dockerfile 同模式） | health UP → SIGTERM → `Commencing graceful shutdown`/`Graceful shutdown complete`，exitCode=143、无 OOM；同数据卷重启 health UP 后清理容器 |
| `mvn -o clean verify -Predis,jtokkit,otel`（独立 Redis 实例 6399） | 首次运行与 Docker 验证并行，provider-http-jdk 2 项超时竞速失败（`TransportCapacityTest.asyncJsonWholeRequestDeadlineIncludesItsBody`、`BlockingHeartbeatTest.blockedHeartbeatMustNotStarveAnotherRequestsBodyDeadline`：期望 `UpstreamTimeoutException` 实得 `HttpTimeoutException`，JDK 层先于项目 deadline 触发）；单独重跑该模块 51 项全过（`/tmp/llmgw-http-jdk-solo.log`）定性为并行负载 flaky；无并行负载干净重跑 29 模块 1450 项、0 失败、**0 跳过**（Redis 26 项真实执行），BUILD SUCCESS 2026-11-30T23:14（`/tmp/llmgw-combined-verify-final-2.log`） |
| Native webflux/vt 构建与 billing/recovery 冒烟 | 首轮 webflux AOT 构建（bfe106b1，30m38s，`/tmp/llmgw-native-webflux-final.log`）后 billing/recovery 冒烟双双失败：网关未启动，根因为 `SqliteIdempotencyStore` 构造期 `UPDATE idempotency_record` 报 `no such table`——V10–V14 migration 在 native 下静默跳过（见红绿记录第 3 条）。hint 修复 + 回归测试后重建 webflux native（`/tmp/llmgw-native-webflux-rebuild.log`），vt 引擎与双引擎冒烟待执行 |

## 红绿记录

- #33：修复前 `ControlBillingAccessTest` 断言 `ResponseStatusException(400)` 实得 `NumberFormatException`（`/tmp/llmgw-actual-red.log`）；修复后 6/6（`/tmp/llmgw-actual-green-2.log`）。
- VT NPE：修复前全量 verify 在 `FilesStreamingUploadTest` 两用例 `NullPointerException: Cannot invoke "BillableCall.finished()" because "billable" is null`（`/tmp/llmgw-terminal-recovery-verify.log`）；修复后定向 63 项通过（`/tmp/llmgw-vt-upload-npe-2.log`）。
- Native migration 反射：修复前 webflux native（bfe106b1）启动崩溃 `SQLiteException: no such table: idempotency_record`（`/tmp/llmgw-native-diag/startup.log`）——`Migrations.all()` 的三个 `Class.forName` holder 在 native 镜像不可达，`ClassNotFoundException` 被 catch 成 `List.of()` 静默跳过 V10–V14；修复后 `ExtensionRuntimeHintsTest` 2/2（`llmgw-app/target/surefire-reports`，Dec 1 00:00）。JVM 下从无此症状（classpath 有类），属于 native-only 回归，由本轮首次 native billing 冒烟暴露。

## 环境约束与未覆盖范围

- 备份域为 hdiutil SPARSE APFS 镜像（独立 `st_dev`），仅逻辑异设备；物理独立故障域由生产操作者保证。
- 所有冒烟显式 `unset DASHSCOPE_API_KEY`，未发起真实付费调用；T1.18 真实供应商单窗口验收仍缺用户授权与凭据放行。
- VT native 的 extensions 套件与 Python 冒烟未以 AOT 二进制重跑（延续 v0.5.0 已声明限制）。
- 24h 长稳、远端 CI 工作流、Linux amd64 native 未在本机覆盖。
- `TerminalRetryResult.carryNano()` 终态重放返回当前 carry 而非首次结果；pendingVerify 携带证据时 `retryTerminal` 直接返回不重新结算——两者缺专门回归，本轮未改动该语义。
