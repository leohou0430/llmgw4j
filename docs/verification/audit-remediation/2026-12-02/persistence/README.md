# F05 / F08：累计 token 热路径与完整归档摘要

日期：2026-12-02。对应全仓审查 F05/F08。保留既有工作区修改；本次没有提交或发布。

## 实现与兼容

- V15创建`token_usage_total`，按key、project、project×key三维维护累计占额和可见用量摘要。旧`token_reservation`保留不删，迁移以原规则一次重建；INSERT/UPDATE/DELETE触发器与预留、结算、未知标记、对账在同一事务提交或回滚。整数类型和非负CHECK拒绝SQLite溢出提升REAL。运行时`used/projectUsed/snapshot`不再聚合预留历史；准入仍检查历史ID防重。active集合只在提交后推进。
- V16新增`billing_archive_watermark.digest_version`。旧V1摘要先按原格式重新验证，同时核对高水位/行数；损坏拒绝升级。验证后改为V2完整13列摘要：固定版本前缀、逐字段UTF-8长度前缀（null=-1，空字符串=0），按id排序逐行送MessageDigest，区分分隔符、换行、空/NULL。新增归档前先验证既有归档，防止增量归档静默重签已有损坏。
- V1历史没有保护的列，其迁移前真实性无法由V1摘要反推。V16仅在验证旧保护范围后为当前数据建立更完整基线；不能据此宣称追溯检测旧版未覆盖列或抵抗可同时改写摘要的数据库管理员。
- `control_schema.py`共享备份/恢复版本门禁：最高V17；V15要求累计表/三条触发器，V16用与Java相同编码核验完整归档，V17要求审批执行表。V14备份仍可恢复并由应用升级；不要让旧二进制写V15+库，回退须恢复旧产物与旧库备份。最高V17的审批迁移由MCP工作包交付。

## 红绿证据

命令均通过`python3 /tmp/llmgw-remediation-20261201/locked-mvn.py`执行（该包装只串行加锁后调用mvn）。

1. 红：`-B -pl llmgw-persistence/llmgw-persistence-sqlite,llmgw-billing/llmgw-billing-sqlite -am -Dspring-javaformat.skip=true -Dtest=SqliteUsageLedgerTest,BillingArchiveServiceTest -Dsurefire.failIfNoSpecifiedTests=false test`。迁移期待15但原库为11、禁止hot path SUM的连接guard捕获原聚合。
2. 红：归档定向测试证实原实现不检测归因列变化、无digest_version，损坏旧摘要可被跳过；见archive-red.log.txt。最初一次测试编译的assertEquals泛型歧义已修正后才记录真实红灯。
3. 绿：`-B -pl llmgw-persistence/llmgw-persistence-sqlite,llmgw-billing/llmgw-billing-sqlite -am test`。BUILD SUCCESS，persistence42项、billing59项（含归档20项），零失败/跳过；总时长19.525秒。上游core等依赖测试亦通过，具体范围见完整日志。
4. 恢复工具：新V17恢复测试先因上限14失败；`python3 -m unittest discover -s bin -p 'test_control_recovery.py'`最终14项通过。Java/Python共用固定golden摘要`5d1e41dee41742e4663f61e3fda3e180f6bbeef85cefe3c982085df8cf738894`验证Unicode、换行、分隔符、NULL与空字符串编码一致；实际数据变更拒绝。

## 实际 JDBC 规模实验

源码：`bench/micro/TokenQuotaScale.java`，使用本轮编译的core/persistence-api/persistence-sqlite类与本地sqlite-jdbc/slf4j依赖，通过JDK25源码启动器运行；参数`-Xmx128m --enable-native-access=ALL-UNNAMED`。JDBC驱动实际报告3.53.4.0。每个规模用独立临时SQLite文件，先在V15前插入一个key/project的已结算历史，再升级并检查累计与summary；临时库完成后删除。

| 已结算历史行 | V15迁移 ms | 原两次历史SUM中位 ms（7次） | 两次固定累计查找中位 ms（200次，50次预热） | 真实reserve+settle中位 ms（100次，10次预热） |
|---:|---:|---:|---:|---:|
| 100000 | 269.839 | 45.338 | 0.107 | 2.306 |
| 1000000 | 4163.799 | 660.226 | 0.061 | 1.942 |

最后一列包含两次写事务及触发器，和只读列不是同一操作。测试额外验证累计消耗不变及110次新调用只推进请求数。开发机存在共享负载；这些是局部JDBC规模证据，不是整网关吞吐、Linux 2C2G容量或严格p99承诺。迁移成本随旧历史规模增长，但只在升级时发生。代码guard测试同时证明热路径不能再偷偷落回对token_reservation的SUM。

## 证据边界

`source-sha256.json`冻结本域源码，日志文件以.log.txt保存避免gitignore。父任务负责完整默认/Redis/jtokkit/otel、双引擎、恢复smoke与native集成；本目录只证明本域测试和局部实验。未重写审查时历史数据。
