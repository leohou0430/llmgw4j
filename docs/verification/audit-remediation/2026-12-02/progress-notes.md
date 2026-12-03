# F01–F12 修复验收（进行中）

本记录对应[2026-12-01审查](../../../reviews/2026-12-01-full-audit.md)及[修复计划](../../../plans/2026-12-01-audit-remediation.md)。旧审查报告与证据保持其冻结产物归属；本页仅记录本轮实际验证，不沿用旧 JAR 或 native 的通过结果。

## 完成标准

每项必须同时有实现与针对缺陷的回归证据。定向单测不替代完整构建，JVM 不替代 native，mock 不替代真实供应商兼容，单机 Redis 不构成多副本网关承诺。

| 项目 | 要求 | 当前验收状态 |
|---|---|---|
| F01 | 退避遵守逻辑截止，VT 不重复等待；双引擎 JSON/SSE | 新 JAR 双引擎 12 个截止/429/超限场景通过 |
| F02 | VT 保留上游类型，429 重试与上下文超限 fallback | 行为红灯、定向绿灯及新 JAR 双引擎 HTTP 通过 |
| F03 | MCP 正文首字节后停滞仍受整个交换截止约束 | 默认完整构建已覆盖正文停滞、字节上限与关闭回归 |
| F04 | 持久审批、完整绑定、实时准入、单次执行及失败防重 | 新 JAR 双引擎审批创建/决定/重提/执行一次 HTTP 通过 |
| F05 | 同事务累计额度、旧库迁移、历史规模不放大热路径 | 定向与完整默认构建通过；10万/100万历史真实 JDBC 探针通过，见[persistence](persistence/README.md) |
| F06 | 清理全部录制索引，迟到写入不复活 | 本地存储与补充修复后的完整默认构建通过；native待执行 |
| F07 | 单事件/队列字节上限、大文件小堆启动、控制面分页 | 关闭队列残留补充修复已完成；存储30项、控制器6项纳入最终默认构建，见[录制证据](../../recording-bounds/2026-12-02/README.md) |
| F08 | 全归因列版本化摘要、逐行计算、旧摘要损坏拒绝迁移 | 默认完整构建与恢复工具14项通过；实际恢复及 native 待执行 |
| F09 | 任意层级 target 排除及干净镜像编译 | Docker实际上下文探针通过；4处旧class被clean清除，最终JAR及38个项目依赖JAR无哨兵 |
| F10 | 共享 attempt 与计费终态决策，HTTP 适配留在引擎 | 两引擎定向与默认完整构建通过；完整 HTTP 矩阵进行中 |
| F11 | 当前能力矩阵与配置说明一致，不改写历史证据 | 已有当前矩阵；等待最终结果回填 |
| F12 | MCP SSE 完整分帧、多行 data、CRLF 与 RPC id 匹配 | MCP27项协议/传输测试、工作流6项及新 JAR 双引擎 HTTP 通过 |

## 已确认的局部结果

- 模块布局：`PASS=219 FAIL=0`。
- 原生边界：561 Java 文件、57 模块、24 描述文件、37 命名扩展；检查器 6 项测试通过。
- Docker 本地导出探针：根目录、一层及两层子模块的旧 class 哨兵均被排除，源文件保留。此探针使用本仓库 `.dockerignore` 与最小 scratch/COPY Dockerfile，不等于项目完整镜像构建成功。
- 录制模块定向构建：27 项、零失败/错误/跳过，`BUILD SUCCESS`（本地临时日志 `recording-full.log`）。
- 首轮默认 `clean verify`：1504 项、零失败/错误/跳过，Maven耗时3分16秒；Redis条件测试使用本任务独立loopback实例执行，实例已停止。
- 首轮固定默认JAR SHA-256：`81671a3da9531fc7da8c135ea831f01ef971fb4201532700a9d60c78099fb005`。构建期间Java、POM及资源未改变；仅外部`bin/smoke-mcp.py`补齐审批场景，已用最终脚本对固定JAR双引擎执行通过。完整before/after清单及说明保存在本目录。随后关闭复核确证并修复了强制关闭后的待写队列残留，必须重建最终JAR；首轮产物不作为该补充修复的验收。

环境为 macOS x86_64、Oracle GraalVM JDK 25+37.1、Maven 3.9.16。最终验收将另存命令、退出码、产物摘要、源码归属和原始日志；当前 `/tmp/llmgw-remediation-20261201/` 仅为工作日志，不能当作长期证据目录。

## 尚未闭环的要求

完整默认、独立 Redis、jtokkit/otel profile；固定新 JAR 的双引擎契约；新 native 二进制及持久迁移；实际独立存储域恢复；最后逐项复核与兼容说明。上述任一项缺失时，不能把全部修复标为完成。

## 补充修复后的最新产物

`default-verified.log.txt`：完整`clean verify`再次通过，1504项、零失败/错误/跳过。构建期间源码清单完全一致，见`default-verified-source-before.json`与`default-verified-source-after.json`。最终默认JAR SHA-256为`b742a148579d926f47baa20ee46996ffe14c423cec6790295bd64bc1607f81c3`。

`dirty-build-green.json`记录根目录、core、provider子模块及app的四处旧class哨兵已被clean清除；检查最终fat JAR及其中38个项目依赖JAR均无哨兵。最终JAR的完整HTTP矩阵仍在运行，随后按顺序执行Redis、jtokkit、otel、组合profile与两个独立引擎的native构建/HTTP/恢复；尚未执行完毕的阶段不计通过。

## 最终默认产物的 HTTP 与恢复闭环

固定 b742a148 产物的16组命令已全部通过，见`default-verified-smokes.json`与对应原始日志。其中流式67项、扩展54项、加固46项均零失败；多协议及VT/WebFlux独立逻辑APFS存储域恢复也通过。原扩展VT启动失败保存在`default-verified-smokes-failed.json`，缺少当时网关启动日志，原因未确定；独立VT重跑27项及完整双引擎重跑54项通过，不以重跑推断原失败原因。脚本现已补启动失败日志及可选状态保留。

独立总体只读复核覆盖F01–F12，未发现需再次解冻生产代码的明确问题；README历史测量误链、当前矩阵入口及未发布V17范围已修正。可选profile及native仍在执行，不计通过。

## 可选 profile 已完成结果

Redis与jtokkit各自独立`clean verify`均为1504项、零失败/错误/跳过，源码清单在构建前后完全一致。原始日志、统计与SHA-256已保存为`redis-verified.*`和`jtokkit-verified.*`；每次构建使用本任务独立临时Redis实例并已清理。otel、组合profile及native仍待最终结果。

## 全部 JVM profile 构建通过

默认、Redis、jtokkit、otel、Redis/jtokkit/otel组合分别独立clean verify，全部1504项、零失败/错误/跳过，构建前后源码一致。各产物摘要与统计见`profile-results.json`及各原始日志。WebFlux及VT native尚未验收完成。

## WebFlux native 构建通过

本机GraalVM25的WebFlux native构建成功，构建期间源码一致。二进制SHA-256：`7854ba6ef6307dafc1865450bceeba066a6e9cbefe12eeaaf7548b55fed6a9bd`，构建日志及源码清单已保存。native构建使用`-DskipTests`，不把编译阶段视为JUnit通过；JVM完整测试另有证据。此二进制的运行契约正在执行，VT native尚待构建。

## AOT 运行时开关补充修复后的复验

初次native运行确认MCP与录制桥被构建时条件删除，后续核查覆盖同类计费三导出。五个工厂现保留AOT定义，并以启动时flag和原生绑定共同决定导出；关闭时显式加载模块也不会开启功能。实际AOT生成及相关28项定向测试通过，见[桥接修复证据](../../optional-native-runtime-bridge/2026-12-03/README.md)。新增录制HTTP合同已用旧JAR双引擎通过、旧native取得红灯；新完整构建、profile和native将以`*-aot-fixed`产物记录重新归属，前文旧产物结果不覆盖本补充修复。

补充修复后的默认产物：完整默认构建1511项全绿；固定SHA-256 `30a046d751b6ce28256ef9898353217e61078e909850e3386ded81f902630950` 的流式错误/取消67项已重新通过。其余场景与新profile/native仍以最终进度为准，不沿用旧产物完成状态。

AOT补充修复后的固定默认JAR已完成全部16组HTTP/恢复命令：流式67、扩展54、加固46、多协议56均零失败，两个引擎恢复各28/28通过。包含运行时录制数据面/控制面与分页合同，详情见`default-aot-fixed-smokes.json`及原始日志。新的profile/native仍待结果。

## WebFlux native 完整运行通过

AOT桥修复后的native SHA-256 `4a3a68ab5fe4570d42008f37b2032577cf53171410b2b6e7d3f12dbeedc4cba1` 已通过全部14组运行命令，包括MCP持久审批、运行时录制/控制面分页、计费、租户、流式34项、扩展、加固23项、多协议和独立逻辑存储域恢复28项。见`native-webflux-aot-fixed-smokes.json`及原始日志。正常响应夹具的等待从300ms改为200ms，避免恰等于300ms空闲预算；超时配置及停滞拒绝断言不变，原失败与修正后结果保留在`native-heartbeat-red/`。VT native仍在构建，不能据此宣称双引擎native完成。
