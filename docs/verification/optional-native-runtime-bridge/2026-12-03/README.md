# 可选原生图 HTTP 导出的 AOT 运行时开关

本轮修复 MCP 与录制在默认关闭配置构建 native 后，启动参数开启仍无 HTTP 导出的阻断。Spring 在 AOT 阶段计算 ConditionalOnProperty，原实现会删除这两个 Bean 定义；运行时原生 ExtensionContext 虽加载了命名模块，HTTP 桥和引擎仍拿不到服务。

## 行为红灯

`optional-native-bridge-red.log.txt`：NativeRuntimeBridgeTest 6 项、1 失败、0 错误，断言为默认关闭的 AOT 上下文必须保留 recordingStore 定义。不是格式或编译失败。主任务另保存实际 native MCP 404 和录制缺 Call-Id 的集成红灯。

## 修复与定向绿灯

只移除两个 HTTP 导出工厂上的构建期属性条件。Bean 定义始终保留，启动时通过对应运行时功能开关与已组合原生图的 contains 判断是否返回实际实例；功能关闭或未装配模块则返回 null，由 Spring 作为空导出处理。没有实现扫描、替代治理实例或原生包对 Spring 的依赖。

`optional-native-bridge-green.log.txt`：7 项全绿、0 失败/错误/跳过、BUILD SUCCESS，总 22.130 秒，格式门禁执行。测试覆盖关闭状态安全、开启后导出与原生图实例同一性、默认关闭时 AOT 定义保留，并分别使用真实 ApplicationContextAotGenerator 生成两引擎代码，确认 recordingStore 可选 setter resolver 保留。无需修改引擎注入 API。

使用 Maven 串行锁脚本，命令为 `python3 /tmp/llmgw-remediation-20261201/locked-mvn.py -pl llmgw-app -am test -Dtest=NativeRuntimeBridgeTest -Dsurefire.failIfNoSpecifiedTests=false`。本目录源码摘要固定实际测试的桥与测试文件；完整 JVM/native 产物由主任务重新构建归属，不能用此单元绿灯替代 native smoke。

## 范围

开关指进程启动参数，不提供运行中热切换。最终追加同类 billing 三个导出修复（见下节），五个导出均保留原有运行时开关语义。实际 native 验收还应验证启用录制后的 Call-Id、owner 元数据及正文/export 分页。

## 追加控制面回归

`optional-native-bridge-targeted.log.txt`：NativeRuntimeBridgeTest 7、ControlRecordingControllerTest 6、ExtensionRuntimeHintsTest 2、McpGatewayControllerTest 3，共 18 项全绿、0 失败/错误/跳过，BUILD SUCCESS，总 26.838 秒。MCP 控制器包含双引擎上下文；未改变 MCP 生产服务或脚本。`git diff --check` 通过。

## 追加 billing 与严格关闭语义

`billing-native-bridge-red.log.txt`：9 项、1 失败、0 错误，默认关闭的 AOT 上下文缺 billingLedger 定义。移除三个构建期条件后，运行时显式检查 billing.enabled && contains，再导出同一原生实例；enabled=false 即便 extension-modules 显式加载 billing-sqlite，也不向 HTTP/引擎导出 ledger、price、meter。三个 billing 工厂增加 GatewayProperties 参数，仅涉及 Spring HTTP 桥，未修改领域 API；仓内无直接 Java 调用者。

`billing-native-bridge-green.log.txt` 为此阶段 27 项全绿（24.085 秒），包括开启实例同一性、关闭且原生绑定存在时不导出，以及真实 AOT 两引擎三参数 billingPack setter resolver 保留。

`optional-flags-red.log.txt`：10 项、1 失败、0 错误，false 加显式 mcp-default（预置 McpSettings）时仍导出了 DefaultMcpGatewayService。这进一步验证了仅 contains 不足以保留旧条件语义。最终 MCP/recording 工厂还检查原生图绑定的 GatewayProperties 对应功能开关；保留这两个原有单参数 Java 签名。测试同时覆盖 false 加显式 recording-local。显式模块加载只授权原生组装，不授权开启 HTTP/引擎功能。

## 最终冻结验收

`optional-native-all-flags-green.log.txt` 对应最终五导出源码：28 项、0 失败/错误/跳过，BUILD SUCCESS，32.126 秒（Bridge 10、BillingAccess 6、RecordingController 6、Hints 2、McpController 3、BillingBind 1）。格式门禁执行，git diff --check 通过。源码摘要已更新至本次最终测试的文件内容。此后生产源码冻结；完整 default/profile/native smoke 由主任务重建执行。
