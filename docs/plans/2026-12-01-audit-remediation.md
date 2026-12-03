# F01–F12 全部修复执行计划

> 实施者：测试先行。先运行能暴露缺陷的回归，再修改实现，最后验证兼容与失败路径。用户已授权按审查结论全部修复；不自动提交、推送或发布。

目标：修复[审查报告](../reviews/2026-12-01-full-audit.md)的全部12项，保留既有单进程SQLite、原生SPI与双引擎边界。

架构：在engine-api共享attempt等待、状态和计费终态决策；HTTP框架仍只在适配器。MCP通过approval-api显式组装审批，正文超时与SSE解析保持JDK实现。账本累计值与明细同事务，录制提供按字节有界的写入和分页读取，历史归档摘要用版本化迁移。

技术：JDK25、Maven、JUnit、SQLite；测试使用独立临时目录与本任务Redis。保留工作区原有修改与旧审查证据。

## 1. F01/F02/F10：双引擎调用生命周期

- 文件：engine-api/ForwardingPolicy、BillableCall及新增共享生命周期；两GatewayController；provider-http-jdk/JdkHttpUpstream；对应JUnit及双引擎shell契约。
- 写失败测试：Retry-After超出预算不等待；计划退避不重复；VT保留429/context-overflow异常类型；提交未知/已知终态的共享决策。
- 红灯：定向运行engine-api与provider测试，随后双引擎429→成功与超限→fallback契约。
- 实现：统一最终延迟和预算判定，等待可取消；保留正常完成语义；小步抽出业务状态决策，HTTP写入/背压留在适配器。
- 绿灯：`mvn -B -pl llmgw-engine/llmgw-engine-api,llmgw-provider/llmgw-provider-http-jdk -am test`及双引擎契约。

## 2. F03/F04/F12：MCP完整链路

- 文件：mcp-api/default、approval-api/sqlite、MCP组合与HTTP桥、对应JUnit与smoke-mcp。
- 失败测试：flush首字节后的停滞；多data行/CRLF/响应id匹配；审批创建/批准/撤销/过期/参数变化/并发防重。
- 实现：整个交换受截止与响应字节上限控制；按SSE事件组帧；审批返回标识/查询路径，重新执行时校验主体、目标、版本、摘要与实时授权，持久执行声明防止重复副作用。
- 绿灯：`mvn -B -pl llmgw-mcp/llmgw-mcp-default,llmgw-approval/llmgw-approval-sqlite -am test`与双引擎MCP契约。迁移与native hints同步覆盖。

## 3. F05/F08：持久账本及归档

- 文件：persistence-sqlite/SqliteUsageLedger、Migrations；billing-sqlite/BillingArchiveService及迁移；相关测试。
- 失败测试：旧库累计重建、预留/结算/未知对账一致、事务回滚；修改任一受保护归档列拒绝，旧摘要迁移与损坏拒绝。
- 实现：同事务维护key/project累计行，历史仅用于迁移与核验；版本化完整字段摘要，逐行MessageDigest，语义无歧义。
- 绿灯：`mvn -B -pl llmgw-persistence/llmgw-persistence-sqlite,llmgw-billing/llmgw-billing-sqlite -am test`；10万/100万历史规模验证与恢复契约。

## 4. F06/F07：录制有界生命周期

- 文件：recording-api/local、ControlRecordingController、对应测试与配置说明。
- 失败测试：多轮过期清理索引归零且迟到写入不复活；字节上限与截断终态；大文件元数据/尾修复/分页读取；关闭与实例隔离。
- 实现：写锁下清理状态，队列总字节和单事件限制；有界尾修复和流式元数据统计；正文/导出按分页或流式输出，权限审计保持不变。
- 绿灯：`mvn -B -pl llmgw-recording/llmgw-recording-local -am test`及应用录制权限测试、小堆大文件探针。

## 5. F09/F11：构建及当前文档

- 文件：.dockerignore、Dockerfile、application.yml及Retry注释、docs当前能力矩阵、README中当前能力入口。
- 实现：递归排除target、干净镜像构建；配置注释匹配安全重试；历史gap与测量保留原归属，当前矩阵明确透传/认证方言/转换与测试证据。
- 验证：最小Docker上下文哨兵；模块布局、原生边界与OpenAPI/YAML检查。

## 6. 集成、独立复核及交付

- 各任务记录红/绿命令与实际结果；共享工作区的Maven测试串行加锁，避免clean/编译覆盖其他任务产物。
- 合并审查每个F编号的实现与验收，不以新测试数量替代行为覆盖。
- 默认、独立Redis、jtokkit/otel分别verify；固定JAR摘要后运行双引擎流式、扩展、加固、租户、管理、JWT、MCP、计费恢复契约。
- 涉及AOT/反射注册或新持久类型时验证native；保存新证据，不改写审查时历史日志。
- 交付F01–F12闭环表、迁移/配置兼容说明与未覆盖范围。未通过的要求保持未完成，继续修复。
