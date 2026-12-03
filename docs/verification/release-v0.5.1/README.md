# v0.5.1 发布验证记录

## 取消测试同步竞态

首次 CI [47123782360](https://github.com/leohou0430/llmgw4j/actions/runs/47123782360) 在 Redis profile 的 WebfluxConversionTest:443 失败。发布流程 47123849996 已取消，尚未创建 Release。

原测试等待 closeEntered（入口），却立刻断言 closeCalls（退出前更新）。只在测试夹具 closeEntered 后插入 200ms park 的诊断探针，复现相同失败；等待 closed 完成信号后，保留相同探针通过。移除探针后执行完整模块测试。另等待 chain.finalized，避免结算断言与 doFinally 竞争；所有原有精确计数和正常完成不取消断言保留。

诊断命令：`mvn -B -pl llmgw-engine/llmgw-engine-webflux -am -Dtest=WebfluxConversionTest#streamClientCancellationBeforeTerminalClosesConversionAndCancelsUpstreamOnce -Dsurefire.failIfNoSpecifiedTests=false test`。首次探针命令因格式门禁未执行测试，格式修正后才得到下列失败/成功。

| 场景 | 结果摘要 | 原始日志 SHA256 |
|---|---|---|
| cancel-baseline | BUILD SUCCESS | `443c1a9ed9110970aa5ee5401cfbd10c28e740920980cc78f6ee705467b4ebd0` |
| cancel-repro | BUILD FAILURE | `269b44a3c643e5bd6bc94e4bac75776c6089b5a9aa9dedea9d3fad287a0ba9d2` |
| cancel-probe-fixed | BUILD SUCCESS | `26b93569ecb744a0359a42e22a1183e0cf9ad3d9ba672d79178be0f1e2e06929` |

移除探针后完整 WebFlux 模块及 reactor 依赖 `mvn -B -pl llmgw-engine/llmgw-engine-webflux -am test`：BUILD SUCCESS；WebFlux 模块 XML 汇总 tests/failures/errors/skipped = [126, 0, 0, 0]。
