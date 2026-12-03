# 2026-12-01 审查证据

对应报告：[全仓审查](../2026-12-01-full-audit.md)。本目录记录当前工作区的审查证据，不覆盖既有历史测量。

- `inventory.tsv`：2308个现存源码/配置/文档/测试及夹具的SHA-256清单，不含本轮报告及本目录；“列入清单”不表示逐行人工复核。
- `default-maven.log.txt`：默认增量verify；1451项、26项跳过。
- `optional-maven.log.txt`：独立Redis下redis,jtokkit,otel clean verify；1451项、零跳过。
- `redis-only-maven.log.txt`：另一独立Redis下redis clean verify；1451项、零跳过。
- `smoke-results.json`与各脚本日志：固定默认JAR的实际契约结果。初次流错误套件exit 2是端口前置拒绝，不计为契约通过；另有rerun日志与结果：PASS=67 FAIL=0，exit 0。原始日志以.log.txt保存，避免被仓库*.log规则忽略。
- `deadline-results.json`：固定默认JAR、本地持续429/Retry-After:5、两次尝试、2秒总截止的四个真实HTTP结果。VT流式69ms/502体现异常分类差异，不能解释为它正确执行了2秒截止。
- `probe-observations.json`：从本轮工具控制台转录的局部实验结果；不冒充原始独立实验文件。
- `backoff-probe.txt`、`mcp-sse-probe.txt`：从固定fat JAR提取依赖执行实际方法的输出。
- `manifest.json`：本目录其他文件的SHA-256，不自包含。不是签名或防恶意改写证明。

固定默认JAR的SHA-256：`540f66c99341643ca5342340edbd5218bc789e4f60bb7dfe37c8a2887bcd22ab`。它位于`/tmp/llmgw-audit-20261201/llmgw-app-0.5.0.jar`，140MiB产物未纳入仓库；临时目录可能被系统清理。

环境为本机GraalVM JDK 25、Maven 3.9.16、macOS x86_64，SQL局部实验使用Python SQLite 3.54.1。本轮不是Linux 2C2G压测、native验收、异机恢复或真实供应商互通证明。探针不修改业务源码；临时数据库、录制目录、Docker导出目录均随实验清理。
