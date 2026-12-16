# v0.6.0-SNAPSHOT 统一终态决策验证

基于 a5a9326 与工作区修改，承接[上一轮共享准入验证](2026-12-14-v0.6.0-admission.md)。本轮验证使用 JDK 25.0.3，测试进程参数为 `-XX:TieredStopAtLevel=1 -XX:ActiveProcessorCount=2`，不用于性能测量；所有本轮产物与日志位于 `target/v060-terminal/`（不进 Git）。

## 代码变化

- 新增 engine-api `CallTerminal`，把已提交、未提交、结果未知三种终态的计费与幂等决策收敛到一处：
  - 成功有上游尝试：按证据结算/挂账并完成占位；
  - 成功无上游尝试（缓存命中或未提交）：释放预留并完成占位；
  - 流式终态：按协议终止与用量证据结算、挂账或释放，终态持久化/计算失败折叠为 unknown；
  - 请求失败：按“已终态 → 证明未送达 → 已有已提交尝试 → 熔断/截止前耗尽 → 提交前失败”的顺序判定；提交前失败在释放成功时撤销占位，释放结果不确定时保持占位 unknown；
  - 取消/兜底：已提交尝试转待核验，未提交尝试释放并撤销或保留 unknown。
- VT 与 WebFlux 控制器在准入后创建 `CallTerminal`，删除两套重复的计费与幂等终态分支；HTTP 适配层仍保留各自的取消、响应写出与线程/调度语义。转写上传与主调用使用同一策略，仅传入不同上下文标签。
- 新增 `CallTerminalTest` 11 项：覆盖结算/挂账/释放、终态写入与算术失败、证明未送达且保留更早已提交尝试、熔断/截止、提交前释放失败、终态后迟到失败、取消兜底及禁用计费。
- VT 新增 4 项断流/故障注入回归（提交后断流无用量、断流前已有权威用量、流式与非流式永久结算写入失败）；WebFlux 新增 1 项非流式永久结算写入失败回归，既有流取消与流式永久结算失败用例保留。

## 构建与测试

按默认、`-Pjtokkit,otel`、`-Predis` 顺序执行离线 Maven verify，每次成功后单独保存应用 JAR 以固定后续外部契约的被测包。Redis 使用本次独立回环随机端口实例，构建后已确认关闭。

| profile | 通过 | 跳过 | 应用 JAR SHA-256 |
|---|---:|---:|---|
| 默认 | 1512 | 26 | `37a005752427218bbea20a1d733e8e8854119f6462ed1cb9ed7d58c6ba158a8b` |
| jtokkit,otel | 1512 | 26 | `f29117fc7ceddcd989e9cba8fca2bb2df3db177a176cad55a7831f364c687cd5` |
| redis | 1538 | 0 | `de16b3a7b4b99d3626056d4d35885f4b53cd97e8ba90203d24158db2d3b9f011` |

默认与组合 profile 的 26 项跳过为需 `LLMGW_TEST_REDIS_PORT` 的 Redis 用例，已在独立实例下全部执行。组合包已核对含 `jtokkit`、micrometer OTel tracing 桥与 OTLP exporter；Redis 包含 Jedis。日志见 `target/v060-terminal/default.log`、`otel.log`、`redis.log`。

模块布局 236 项通过；原生边界检查通过（567 个模块 Java 文件、57 个模块、24 个描述文件、37 个命名扩展）；6 项 Python 原生检查通过；生产与测试源码 Checkstyle 及 spring-javaformat 校验通过。

## 双引擎外部契约

使用 `LLMGW_TEST_JAR=<默认 JAR>` 固定默认包 `37a00575…`，双引擎结果如下：

| 回归 | 结果 |
|---|---|
| `smoke-billing.py` | 24/24 |
| `smoke-billing-recovery.py --restart-only --engine vt / webflux` | 各 34/34 |
| `smoke-stream-errors.sh` | 67/67 |
| `smoke-v13-extensions.sh` | 54/54 |
| `smoke-v13-hardening.sh` | 46/46 |
| `smoke-tenant-isolation.py` | webflux、vt 通过 |
| `smoke-admin-auth.py` | webflux、vt 的 protected/read-only/demo 通过 |
| `smoke-jwt-auth.py` | webflux、vt 通过 |
| `smoke-control-plane.py` | webflux、vt 通过，输出记录的产物摘要与默认包一致 |

日志见 `target/v060-terminal/smoke-*.log`。

## 未覆盖范围

本轮未调用真实供应商，未做 OTLP 实际收件、容器停机、Native/AOT 重建、异盘备份恢复或性能压测；外部契约只固定默认 JAR，未用 profile 包重跑。上述范围仍以对应历史或后续独立验证为准。
