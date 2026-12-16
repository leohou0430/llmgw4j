# 当前能力与兼容边界

本页替代历史差距表作为当前能力入口。历史性能、旧版本缺陷与测量仍保留在[历史差距分析](gap-analysis.md)及各原始产物目录，不追溯改写。

当前修复范围见[执行计划](plans/2026-12-01-audit-remediation.md)。本页描述能力边界；完整实现与验证结果以[本轮修复验收记录](verification/audit-remediation/2026-12-02/README.md)为准，尚未通过的新增回归不能视为已验收。

## 协议与供应商

| 能力 | 当前边界 | 验证入口 |
|---|---|---|
| Chat、Responses、Messages | 同协议字节透传；有条件启用跨协议语义转换，不把不同协议字段静默抹平 | `smoke-multi-protocol.sh`、`smoke-conversion-sdk.py`、两引擎conversion测试 |
| images、videos、embeddings、rerank、audio-speech | 分协议转发与计量；SSE与二进制响应的生命周期分别处理 | `smoke-v13-extensions.sh`、AudioLifecycleTest |
| Gemini | provider认证方言及/v1beta原生入口；跨协议转换限已声明Chat能力子集，保留交错图文；不支持流式工具和思考增量，拒绝无法关联的重复工具 ID 和工具调用后的文本 | `smoke-gemini.py`与gemini codec测试 |
| 文件与转录上传 | 有界扫描与落盘暂存，上传体不作整包内存join；服务端限制仍有效 | 两引擎FilesStreamingUploadTest、上传限制测试 |
| 文件/批任务 | 项目目录、分页、归属授权、创建来源固定；未知归属不猜测上游 | `smoke-tenant-isolation.py`、catalog测试 |
| 实际供应商兼容 | 测试夹具和mock通过不等于全部供应商/SDK真实互通 | `smoke-sdk-compatibility.py`与单独记录的live-provider证据 |

“字节透传”指保持请求/响应的协议载荷；“认证方言”指按路由生成上游认证头；“语义转换”指显式codec转换及能力/降级校验。这三者不能用一个“支持某供应商”标签混称。

## 治理与持久化

| 能力 | 当前边界 | 验证入口 |
|---|---|---|
| API key与JWT | 持久key摘要、轮换/吊销、TTL；内置JWT为HS256，其他算法不自动支持 | `smoke-admin-auth.py`、`smoke-jwt-auth.py`、SqliteApiKeyRegistryTest |
| 控制面身份 | 本地账号、session、CSRF、平台/租户/项目角色及scope；没有宣称OIDC/JWKS/SSO | `smoke-control-plane.py`、控制面权限测试 |
| Token累计额度 | SQLite项目/key原子预留、已知结算、未知保守占额与授权对账；不同于每秒token桶 | SqliteUsageLedgerTest与规模验证 |
| 金额账本 | 租户预付费、独立售价版本、估算预留/权威结算、未知挂账、冲正与恢复证据 | `smoke-billing.py`、`smoke-billing-recovery.py`、BillingLifecycleTest |
| 严格预算档位 | 要求可证明的请求输出上界；未知计量拒绝，不把预留准入承诺成最终欠款硬封顶 | BillingMeterTest、严格预算回归 |
| 客户幂等键 | 同scope同键防重复提交，新占位返回稳定调用标识，历史无标识时显示 unlinked；不重放SSE；在途/未知不因TTL丢保护 | IdempotencyGateTest、SqliteIdempotencyStoreTest |
| MCP审批 | 默认拒绝；高风险策略须持久审批、绑定参数/版本、重新授权并单次执行；批准不等于立即转发 | MCP/approval工作流回归及`smoke-mcp.py`，以本轮验收为准 |
| Redis | 可选限流/缓存/熔断等治理后端；应用持久权威仍是单进程SQLite | 独立Redis profile测试；不是多网关副本支持证明 |

重试只接受明确429拒绝或可证明未送达的连接阶段失败。普通5xx、请求超时和连接重置的提交结果不明，停止自动重发；明确上下文超限可跳过同路由尝试选择兼容fallback。重试等待必须受逻辑调用剩余预算约束。两引擎均由`smoke-retry-deadline.py`验证429、上下文超限和总截止语义。

## 录制、观测与运维

本地JSONL录制与数据库加密载荷是不同存储路径；凭据加密不代表本地录制正文已加密。正文读取和导出必须按实际owner授权、写审计，并使用有界分页。录制队列超限必须留下INCOMPLETE，不能宣称完整录制。

默认Compose是loopback演示。生产显式启用`gateway.production=true`、关闭mock、替换demo key，TLS终止及安全cookie按[部署说明](DEPLOYMENT.md)配置。单副本SQLite、原生SPI与两HTTP引擎的边界保持不变；HA、跨节点发布与企业身份联邦需要新的整体设计。

## 测量归属

旧跨网关RPS、历史native和真实供应商记录仅证明对应冻结产物。新修复不自动继承旧性能成绩；profile、JAR SHA、场景、断言与未覆盖范围均须在新验收中记录。

## 本轮升级兼容

v0.6.0 整合此前未单独发布的 v0.5.3 候选修复与 v0.6.0 准入/终态统一，SQLite schema 保持 V17：V15 累计 token 值、V16 完整归档摘要、V17 审批执行声明。升级前保留旧二进制与经校验的数据库备份；回退应恢复匹配的旧库，不能让旧二进制直接写入新库。旧 V1 摘要未保护字段的历史真实性不能追溯。人工结算/释放需提供 reason 与 evidenceRef；正文导出使用游标头分页并排除到期行；新幂等占位保存稳定调用标识，历史缺关联记录显示 unlinked；录制保留与磁盘余量由新配置控制。

录制正文与导出改为有界分页，见[分页合同](recording-storage.md)；旧原生read超过1MiB显式拒绝。MCP工具版本应由部署者在语义变更时推进；已声明执行的审批即使结果未知也不能自动再次执行。v0.6.0 的默认/组合/Redis 验证与产物摘要见[终态决策验证记录](verification/2026-12-16-terminal-policy.md)。
