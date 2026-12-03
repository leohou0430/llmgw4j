# F01–F12 修复最终验收

完成日期：2026-12-03。对象是包含既有未提交修改的当前工作树；不以HEAD代替源码清单。本轮没有提交、推送或发布。原[审查报告](../../../reviews/2026-12-01-full-audit.md)及冻结证据未改写。

## 修复闭环

下表12项全部完成。实际源码、失败回归、最终构建和真实HTTP验证共同支撑结论；单测数量不是功能覆盖的替代。

| 编号 | 最终行为 | 主要证据入口 |
|---|---|---|
| F01 | 退避前检查剩余预算，VT只等待一次最终延迟 | [default-aot-fixed-smoke-retry-deadline.py.log.txt](default-aot-fixed-smoke-retry-deadline.py.log.txt) |
| F02 | VT保留有类型上游异常；429与上下文超限双引擎调用次数正确 | [native-vt-aot-fixed-smoke-retry-deadline.py.log.txt](native-vt-aot-fixed-smoke-retry-deadline.py.log.txt) |
| F03 | MCP正文全过程截止、限额及正常完成/取消/关闭回归 | [mcp/mcp-freeze-green.log.txt](mcp/mcp-freeze-green.log.txt) |
| F04 | 持久审批、完整绑定、实时准入与单次claim，失败后不清claim | [native-vt-aot-fixed-smoke-mcp.py.log.txt](native-vt-aot-fixed-smoke-mcp.py.log.txt) |
| F05 | V15同事务三维累计、旧库重建及真实JDBC十万/百万规模 | [persistence/README.md](persistence/README.md) |
| F06 | 清理全部索引、阻止迟到写入复活 | [../../recording-bounds/2026-12-02/README.md](../../recording-bounds/2026-12-02/README.md) |
| F07 | 队列/事件字节预算、有界启动与完整行分页、关闭退款与最终资源释放 | [native-vt-aot-fixed-smoke-control-plane.py.log.txt](native-vt-aot-fixed-smoke-control-plane.py.log.txt) |
| F08 | V16完整13列版本化流式摘要；旧摘要损坏拒绝升级 | [persistence/README.md](persistence/README.md) |
| F09 | 递归排除target、干净编译、上下文与最终JAR哨兵检查 | [dirty-build-aot-fixed-check.json](dirty-build-aot-fixed-check.json) |
| F10 | 共享attempt/计量终态决策，HTTP写入与背压留在适配器 | [default-aot-fixed.log.txt](default-aot-fixed.log.txt) |
| F11 | 当前矩阵、配置与未发布V17口径一致，历史性能保持原归属 | [../../../current-capabilities.md](../../../current-capabilities.md) |
| F12 | MCP按SSE事件分帧、多data/CRLF与RPC id匹配 | [mcp/mcp-freeze-green.log.txt](mcp/mcp-freeze-green.log.txt) |

补充修复：native实际运行暴露MCP/录制桥被构建期条件删除，并追查到计费三导出。五个导出均保留AOT定义，以启动时flag与原生绑定共同决定实例；关闭时显式加载模块也不开启功能。真实AOT生成及28项定向回归见[桥接证据](../../optional-native-runtime-bridge/2026-12-03/README.md)，最终两native已验证开启路径，默认构建/HTTP覆盖关闭路径。

## 完整构建与产物

每次使用本任务独立loopback Redis，均已停止并清理。统计顺序为测试/失败/错误/跳过；不是把五次执行当成7555个不同测试。每个构建前后源码清单一致。

| profile | 测试/失败/错误/跳过 | JAR SHA-256 |
|---|---|---|
| default | 1511 / 0 / 0 / 0 | `30a046d751b6ce28256ef9898353217e61078e909850e3386ded81f902630950` |
| redis | 1511 / 0 / 0 / 0 | `b018199d5500a3ff0fb6662b88e961271693d22a2f27e15114330f30731846b8` |
| jtokkit | 1511 / 0 / 0 / 0 | `a27bb7d40879bd2791e6dee384ae68b1c384ed821a617529fdaf71761e295c30` |
| otel | 1511 / 0 / 0 / 0 | `63581a537b3c8d017103d1431b76fd062ceb48563c9ba4e98111da38bcae8a34` |
| combined | 1511 / 0 / 0 / 0 | `0f712bb60c3ec3535ce5e8ee1d6b04834ce77aa293b04421495034880a93116f` |

最终默认JAR已恢复至工作区`llmgw-app/target/llmgw-app-0.5.0.jar`，与固定测试产物摘要相同。构建命令、完整日志及源码前后清单见对应`*-aot-fixed.json`、`.log.txt`与`-source-*.json`。

| native | SHA-256 | 运行结果 |
|---|---|---|
| WebFlux | `4a3a68ab5fe4570d42008f37b2032577cf53171410b2b6e7d3f12dbeedc4cba1` | 14组命令全部通过 |
| VT | `9304339a07ee8fe69e56b22c70f8d07183e2cad73a34747fc7d8a4681f004423` | 14组命令全部通过 |

native编译使用`-DskipTests`，不把编译算作JUnit通过；完整JUnit另列。两镜像分别按引擎profile构建，源码前后一致，运行时启用MCP、录制及计费的真实HTTP验证均通过。

## 运行与结构验证

- 最终默认JAR：16组命令全部通过；流式67、扩展54、加固46、多协议56均零失败，覆盖双引擎。另含截止/429/超限、SSE行限、MCP、控制面、JWT、Gemini、计费、租户、管理鉴权及两引擎恢复。
- 每个native：14组命令全部通过；单引擎流式34、扩展27、加固23、多协议28，恢复各28/28。MCP审批及录制分页的开启路径、未知挂账与控制面权限均实际执行。
- 恢复使用独立逻辑APFS镜像（不同st_dev），是同宿主物理存储上的逻辑故障域；不能当作异机或物理独立灾备证明。
- 模块布局PASS=219 FAIL=0；原生边界562 Java文件/57模块/24描述文件/37命名扩展；边界检查器6项通过。OpenAPI、CI/release、Compose与application.yml共6文件通过。
- 恢复工具14项、验收夹具77项、跨网关解析器8项通过，原始日志保留。测试中拒绝命令行假密钥的stderr属于预期负例。
- F05真实JDBC百万历史：固定两查找中位0.061ms、reserve+settle中位1.942ms，128MiB堆；仅开发机局部实验，不是整网关吞吐或2C2G容量承诺。
- F07的64MiB历史文件在24MiB子JVM中完成启动/元数据探针；扫描时间仍随文件长度增长，不宣称常数时间。

## 失败记录与证据归属

初次native的MCP关闭红灯与生成AOT源码见`native-mcp-red/`；修复后新native完整通过。心跳正常夹具原等待300ms恰等于300ms空闲预算，实际正文确认超时；改为预算内200ms，产品超时配置及停滞拒绝断言未变。新夹具在最终JAR双引擎、两native均通过，见`heartbeat-fixture-jvm-final.log.txt`与`native-heartbeat-red/`。

VT原生流式曾因mock端口BindException中止，见`native-vt-port-red/`；本机临时端口范围49152–65535，改用范围外经绑定检查的空闲端口后，同一二进制14组全过，未终止其他服务。早期JVM扩展启动失败缺少当时网关日志，原因不追溯推断；原失败及完整重跑结果均保留。文件名含green的中间失败不计通过，详见MCP子目录说明。

仅外部心跳测试夹具在最终Java产物构建后调整；没有修改被测Java/资源/POM。完成核验对这一明确的非打包脚本差异单独记录，且最终脚本实际运行通过，未用旧源码产物替代新实现。中间过程见`progress-notes.md`，其中未完成状态是当时记录，最终状态以本页为准。

## 升级与兼容

- 工作树schema为V17，尚未发布。V15累计、V16摘要、V17持久执行claim随应用升级；回退应恢复匹配的旧二进制与旧库备份，不让旧程序写新库。
- V1摘要未覆盖字段的迁移前真实性不可追溯；不能声称检测旧遗漏列的历史篡改，或抵抗能同时改写摘要的数据库管理员。
- 录制HTTP正文/导出改为分页，必须使用游标/EOF；旧原生read超过1MiB拒绝，历史超过1MiB的单行需受控离线处理，见[分页合同](../../../recording-storage.md)。正文目录不因数据库凭据加密而自动加密。
- MCP高风险调用批准后须带审批ID重新准入；配置版本/目标/参数变化使旧审批失效，失败或未知执行结果不能自动重发。工具语义变化应推进配置version，未宣称自动发现上游schema升级。

## 资源与覆盖边界

本任务创建的Redis均已关闭；诊断目录已清理；备份镜像已卸载并删除；测试网关均已停止。清理与工作区默认JAR恢复见`resource-cleanup-final.json`。未操作其他服务或既有工作区修改。

环境：macOS x86_64、Oracle GraalVM JDK25、Maven3.9.16。本轮没有重测Linux native、真实付费供应商、物理独立/异机灾备、24h长稳或整网关容量；没有自动运行远端发布。单进程SQLite边界保留，不把Redis或本次修复宣称为多副本HA。
