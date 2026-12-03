# 全仓审查报告：正确性缺口、架构负担与发展路线

审查日期：2026-12-01。起始 HEAD：`a6d7265814fb7c7469e06bdfe3afcbec631e3405`。
对象为当前未提交工作区，不能仅凭 HEAD 复现本轮结果。已有修改不归属于本轮审查；本轮不修改业务代码。

## 判断边界

沿用已接受 ADR-0006：单 Java 进程、SQLite、2CPU/2GiB，覆盖内部团队、共享平台与渠道运营功能；不把缺少集群支持直接列为缺陷。重新选择发展定位的问题尚未收到新答复，不覆盖已有决策。

本轮对全仓建立文件清单，以高风险调用链做深审，包含14个能力域、组合根、配置、构建发布、测试与历史证据。并非对2308个文件逐行人工复核：历史原始测量与生成产物以清单和出处核查为主。结构检查、源码判断、最小实验、完整运行验收分别记录，不相互替代。

## 判断与修复顺序

项目已有值得保留的基础：无框架原生SPI、显式实例资源所有权、双引擎契约、未知结果保守挂账、独立售价版本和持久控制面。近期最有价值的工作是兑现这些已有承诺，并补齐失败路径；现有证据不支持为了竞品功能数量立即更换语言、框架或数据库。

建议按下表推进。P1表示近期可靠性/已承诺功能应修，P2表示容量、完整性或维护性应修。没有发现可在本报告证据范围内定为P0的漏洞；这不构成安全认证。

| 编号 | 优先级 | 问题 | 证据类型 | 最小验收 |
|---|---|---|---|---|
| F01 | P1 | 重试等待绕过总截止时间；VT还叠加两次计划退避 | 双引擎真实HTTP + 源码 | Retry-After超过剩余预算时按截止返回；两引擎等待相同 |
| F02 | P1 | VT流式传输包装异常，丢失429分类 | 源码 + 同场景双引擎行为差异 | 首次429、第二次成功的SSE测试，两引擎恰好两次上游调用 |
| F03 | P1 | MCP正文开始后超时不生效 | 实际exchange方法实验 | flush首字节后停滞仍按配置中断，正常完成不取消transport |
| F04 | P1 | MCP高风险审批未接通审批工作流 | 调用链与ADR-0011对照 | 创建审批→批准→重新准入→执行一次，撤销/变更/过期拒绝 |
| F05 | P2 | 累计token准入反复聚合全部历史 | 原SQL局部实验 + 共享锁分析 | 百万行历史下准入工作量不随已结算历史线性增长 |
| F06 | P2 | 过期录制清理不删除内存路径索引 | 实际存储1000条实验 | 多轮清理后索引回到基线，迟到写入不复活文件 |
| F07 | P2 | 录制读取/重启修复与队列缺少字节预算 | 源码容量路径分析 | 大录制在小堆中分页读取/启动；队列按字节限制 |
| F08 | P2 | 账务归档摘要遗漏归因列 | 实际归档后修改列实验 | 修改任一受保护归档列都校验失败，摘要版本可迁移 |
| F09 | P2 | Docker构建带入子模块target产物 | 最小Docker实际构建 | 任意层级target不进入上下文，脏目录构建不带旧class |
| F10 | P2 | 双引擎重复实现业务生命周期 | 两控制器调用链对照 | 共用attempt/终态决策，HTTP写入/背压保留各适配器 |
| F11 | P2 | 当前能力文档与重试配置注释过时 | 文档和代码对照 | 一份当前矩阵链接验证；历史数字保持原产物归属 |
| F12 | P2 | MCP SSE提取按最后一行而非完整事件解析 | 源码 + SSE规范；复现实验见证据记录 | 多行data、CRLF、空行分帧、匹配RPC响应均正确 |

以上编号覆盖下文发现，未把同一问题在多个模块的表现重复计数。F05/F07/F10属于结构与容量问题，不宣称已有生产事故。

## 本轮已执行

| 检查 | 结果 | 能证明的范围 |
|---|---|---|
| `bash bin/check-module-layout.sh` | PASS=219 FAIL=0 | 脚本定义的模块布局约束 |
| `python3 bin/check-native-boundaries.py` | 通过：556 Java 文件、57 模块、24 描述文件、37 命名扩展 | 源码及扩展声明的静态边界 |
| `python3 -m unittest discover -s bin -p 'test_native_*.py'` | 6 项通过 | 边界检查器自身的回归用例 |
| `mvn -B verify` | BUILD SUCCESS，5分01秒 | 增量验证；按日志模块结果汇总1451项、26项跳过，不能当作零跳过验收；两次独立Redis构建补足零跳过证据 |
| OpenAPI 与 CI/release/Compose YAML 检查 | 5个文件通过 | 结构和检查器定义的公共契约约束 |

环境：GraalVM JDK 25+37.1，Maven 3.9.16，macOS x86_64。原始日志与验证摘要已复制到[证据目录](2026-12-01-full-audit-evidence/README.md)，由manifest.json记录摘要；不依赖临时日志长期存在。

## 结构与文档证据（F05、F11）

1. **累计 token 准入的工作量随历史增长。** `SqliteUsageLedger.tryReserve` 对 key 和 project 分别调用 `total`，后者对 `token_reservation` 全部匹配历史执行 SUM；`snapshotScope` 亦聚合历史。每次准入不是常数工作量，索引只缩小匹配集合。`SqliteContext` 所有读写还共用一个锁和连接，因此长聚合会阻塞其他数据库操作。本轮 Python SQLite 3.54.1 内存库局部实验，使用原SQL、key/project索引、单key/project已结算历史、每规模7次：1000行两次SUM中位0.793ms，10万行45.579ms，100万行612.486ms（481.293–640.006ms）。实验在共享开发机运行，**不是JDBC性能、整网关吞吐或2C2G容量证据**。建议以同事务累计值将热路径变为固定工作量，历史用于重建与校验；先补当前JDBC/管理并发基准，不能删历史改变累计配额。
2. **当前入口链接到过时的能力差距。** README 将 `docs/gap-analysis.md` 作为能力对照入口，而后者仍描述无持久金额账本、无完整 RBAC、files/batches 列表 501 和上传整包缓冲。当前 README 已宣称这些领域的新实现。建议保留历史测量及旧产物归属，另建当前能力矩阵，逐项链接版本、代码与验证，避免直接覆盖历史数据。
3. **配置注释与安全重试语义不一致。** `application.yml` 的 retry 注释称 5xx/408/429 和 transport failures 可重试，而 `ForwardingPolicy` 已采用更保守的提交结果判断。应按实际分类写出何时停止、何时同路由重试、何时跳 fallback，避免运营人员以错误预期调高次数。

## 运行问题与功能缺口（F03、F04、F06、F08）

**MCP 正文读取截止时间。** `DefaultMcpGatewayService.exchange` 使用请求 timeout，然后 `BodyHandlers.ofInputStream()` 和 `readNBytes`，未见正文阶段的独立截止与取消控制。JDK 25 最小实验（本轮运行，临时程序）中服务端立即发送响应头、2200ms 后发送 1 字节正文；请求 timeout=500ms，正文读取在 1200ms 时仍未结束，最终约 2164ms 完成。这证明该JDK API组合不能单独提供正文截止；实际服务方法的追加实验如下。

已有 `stalledResponseBodyHonorsConfiguredTimeout` 用例本轮通过（0.218秒），但服务端发头后未写入及flush正文，不能证明正文开始后仍受截止保护。追加实验通过反射调用**本轮实际类的exchange方法**，本地HttpServer读取请求后立即发送并flush正文首字节，再停滞4000ms；配置1000ms超时，flush后2000ms仍未完成，最终返回200。此实验确认生产调用方法的正文阶段没有有效截止；首次采用200ms超时的实验在正文前返回502，未将其误记为正文阶段成功。

建议P1修复：覆盖正文阶段截止、关闭InputStream和取消transport，保证正常完成不触发取消；Legacy桥接还应明确三个交换共享总截止还是各自计时。回归须等待“首字节已flush”的闩锁后再检查截止，不以冷启动耗尽请求超时替代正文停滞场景。

**MCP审批没有接通已接受的工作流（P1）。** ADR-0011明确首版触发点为MCP的require-approval，提交应返回审批标识与查询路径，执行前重新准入。当前`DefaultMcpGatewayService.handle:107`仅调用`approvalPending`返回固定202，返回体只有approvalRequired/approvalTarget/note；构造函数也未接收ApprovalService，MCP与数据面中没有submit/revalidate调用。当前测试只验证202和零次上游调用。结果是安全拒绝保持成立，但管理员没有待审批记录可决定，批准后也没有恢复执行路径。建议通过approval-api显式构造组装，持久创建主体/目标/版本/参数摘要绑定的审批，返回approvalId/location，重新调用时校验有效审批及当前身份/授权，副作用另以执行标识防重；补“提交→列表可见→批准→执行一次→参数变化/撤销/过期拒绝”端到端测试。避免通过把策略改成allow绕过工作流。

**录制过期清理遗漏内存索引（P2）。** `LocalRecordingStore.purgeExpired:467`删除文件、recordings和owner元数据，但从未删除`terminalFiles`中的Path。本轮调用实际LocalRecordingStore，创建并完成1000条录制，等待终态写入，清理返回purged=1000，`terminalFiles.size()`仍为1000。每次调用均留下路径，七天保留策略不能限制该集合的生命周期。建议在写锁保护下同步删除终态索引，覆盖清理与迟到写入的并发；测试重复若干轮创建/完成/清理后内存索引回到基线。

**归档摘要未保护完整归因信息（P2）。** `BillingArchiveService.digestOf:127`只选择id、tenant_id、status、amount_nano、settled_nano，未包括project_id、model、price_version、时间、原因与operator_id。本轮通过实际archiveBefore和verifyDigest建立归档后，直接修改项目、模型、价格版本和操作人，verifyDigest仍通过。此项是内部归档校验覆盖不足，**不等于能绕过备份文件整体SHA-256，也不声称可防恶意数据库管理员同时重写摘要**。建议采用有版本、无歧义的字段编码覆盖所有需要恢复核验的列，逐行更新MessageDigest，避免把全部历史拼进StringBuilder；对归因列和摘要版本分别测试。

## 双引擎、存储与构建的补充证据

### F01：总截止时间没有覆盖重试等待

`WebfluxGatewayController.streamAttempts:1479`与`completeAttempts:1623`直接按effectiveDelay创建Mono.delay；VT的`streamWithPlan:1707`与`completeWithPlan:1796`先sleepBefore，再checkBeforeAttempt。没有在等待前将延迟与剩余预算比较。上游要求等待5秒时，配置2秒总截止仍先等5秒再发现预算耗尽。

固定JAR、本地上游持续返回429和`Retry-After: 5`、两次尝试、配置退避0、total-deadline-ms=2000：VT非流式5271ms后504；WebFlux非流式5368ms、流式5115ms后504。VT流式在69ms返回502，原因另见F02。原始结果见证据目录`deadline-results.json`。这不是性能对比，而是截止契约反例。

此外`effectiveDelayMs`已包含计划延迟，但VT的`sleepBefore:1845`再做`attempt.delayBeforeMs()+extraDelayMs`。例如计划100ms、effectiveDelay100ms，代码会等待200ms；带Retry-After则又附加一次计划退避。固定JAR中实际sleepBefore探针传入planned=120/effective=120，测得268ms，输出见`backoff-probe.txt`（包括调度开销，不作为精确计时基准）。应传递一个最终延迟，等待前对照remainingMs，无法资助下一次尝试时立即结束；等待本身也应可取消。双引擎应以同一组时钟/上游场景校验，不能只断言最终返回504。

### F02：VT流式丢失有类型的上游状态异常

`JdkHttpUpstream.streamRawBlocking:448`抛UpstreamStatusException，随后在catch(RuntimeException)中调用BlockingDeadline.failure；其`:508`在没有超时原因时统一返回new IllegalStateException(error)。`ForwardingPolicy.retryable`和context-overflow分支检查顶层UpstreamStatusException，因而无法识别包装后的429或上下文超限。

F01相同上游条件下，VT流式直接502，而WebFlux进入重试等待；错误文本仍带429，易让仅检查消息的测试误以为分类正确。最小修复是在未触发watchdog时保留原异常类型，并只在传输边界规范化必要的包装；不能为了恢复重试把所有5xx/普通超时标记为安全重发。补429→成功与context-overflow→fallback的双引擎SSE契约，验证上游调用次数、提交状态及无拼流。

### F07：录制容量约束没有覆盖读取与队列总字节

`LocalRecordingStore.repairFile:164`启动时readAllBytes，再构造String；`find:332`为元数据读取整个文件，`read:358`也是readString。控制面body/export再构建完整响应对象。大录制的管理查询和重启修复需要与文件体积成比例的堆，元数据查看也会付出同样成本。队列只限制1024条，不限制总字节；上游单行可达1MiB，且JSON转义、sanitize和字符串复制还会放大占用。

当前上游默认maxStreamBytes=256MiB，**不等于录制读取的堆预算**；配置为0还允许无总流字节上限。此项是源码可见的容量风险，本轮未做2GiB OOM或长稳复现。建议追加队列总字节预算与单条截断标记，元数据计数随写入维护或流式统计，启动从文件尾做有界扫描，导出分页/流式处理；先按真实录制规模验证峰值堆和启动时间。不能只加大-Xmx掩盖增长。

### F09：Docker忽略规则遗漏任意深度target

`.dockerignore:1`仅有`target/`；Dockerfile的COPY . .会接收子模块target，随后执行`mvn ... verify`而不是clean verify。按[Docker官方匹配规则](https://docs.docker.com/build/concepts/context/#matching)，任意目录层级应显式使用`**`。

本轮以当前完整.dockerignore创建临时最小上下文，放入根target和两层子模块target，用FROM scratch/COPY . /实际构建并导出。根target被排除，`llmgw-core/target/classes/Old.class`与`llmgw-provider/llmgw-provider-http-jdk/target/classes/Old.class`均进入结果。没有运行项目镜像构建，也没有声称当前发布JAR含恶意/过期类。建议`**/target/`并采用干净构建；回归用脏工作区放置哨兵旧class，断言构建上下文及最终jar均不含它。依赖缓存应缓存Maven仓库，避免缓存项目编译结果作为源码的替代品。

### F10：业务生命周期仍由两个HTTP控制器分别编排

WebFlux控制器2355行、VT控制器2331行；行数只用于定位，问题在于两者均实现attempt开启/提交/最终选择、流失败计费、幂等终态、usage注入、重试和资源创建。F01/F02已提供两路径漂移的具体例子，现有共享ForwardingPolicy/BillableCall还未完全封装调用生命周期。

建议从最小的attempt状态转换和终态决策开始下沉到engine-api的JDK契约，提供明确的“未提交/已提交未知/已知完成”结果；让适配器只处理HTTP提交时点、取消、DataBuffer/Servlet写入与背压。不要抽出一个带Reactor/Servlet类型的公共大控制器，也不要一次重写全部4686行。每迁移一条路径都以双引擎相同失败场景回归；不预估无证据的删行或性能收益。

### F12：MCP SSE按最后一行data提取会破坏合法事件

`DefaultMcpGatewayService.extractResult:344`按换行split后不断覆盖lastData，没有按空行组帧和拼接同一事件的data字段。合法事件如下（同一JSON对象跨两行，事件末尾有空行）：

```text
data: {"jsonrpc":"2.0","id":1,
data: "result":{"ok":true}}

```

使用固定JAR中的实际extractResult方法，结果为`"result":{"ok":true}}`，丢失对象前半段。forward在非tools/list路径仍可能以200 application/json返回这些无效字节。两次最初的探针因本地Maven缓存中的旧依赖路径不存在而失败，不计入证据；最终实验从固定fat JAR提取依赖成功，输出保存在`mcp-sse-probe.txt`。

建议复用或增加小型、框架中立的SSE事件解码，支持多data行与CRLF，并选择请求对应的JSON-RPC响应；畸形或缺失响应返回502，不把任意最后一行包装成成功JSON。依据[WHATWG SSE解析规则](https://html.spec.whatwg.org/multipage/server-sent-events.html#parsing-an-event-stream)与[本项目声明版本的MCP传输](https://modelcontextprotocol.io/specification/2026-07-28/basic/transports/streamable-http)。未把旧版initialize握手强加到Modern下游；ADR-0010的协议边界继续保留。

## 产物与验证

固定默认JAR：`/tmp/llmgw-audit-20261201/llmgw-app-0.5.0.jar`，SHA-256 `540f66c99341643ca5342340edbd5218bc789e4f60bb7dfe37c8a2887bcd22ab`。默认smoke通过LLMGW_TEST_JAR指向该文件，避免可选profile clean重建覆盖被测产物。

`-Predis,jtokkit,otel clean verify`成功：1451项、零失败/错误/跳过，5分29秒；单独`-Predis clean verify`也成功：1451项、零失败/错误/跳过，3分35秒。两个Redis均为本任务独立loopback随机端口、关闭持久化、临时目录，已由创建进程停止并清理。

固定默认JAR的扩展、加固、租户隔离、管理鉴权、JWT、控制面、MCP、Gemini、heartbeat/deadline、SSE行限制和计费smoke均exit 0。流错误套件首次因默认BAD_URL端口已有HTTP监听被前置检查拒绝（exit 2，未执行契约）；已另选三个空闲端口重跑，PASS=67 FAIL=0、exit 0（双引擎），最终结果见证据目录。没有终止或修改其他任务占用的服务。

另外：恢复工具12项、版本化验收夹具77项、跨网关证据解析8项Python测试通过。验收工具输出中的“禁止命令行密钥”报错属于预期拒绝测试，不是该套件失败。以上不替代异机恢复与当前版本长稳。

## 本轮在线参考与适用边界

- [LiteLLM 生产指南](https://docs.litellm.ai/docs/proxy/prod)：说明多实例协调和数据库写入压力。对本项目的启示是度量账本写路径与治理存储成本；不据此要求单机项目立即引入 PostgreSQL/Redis，也不套用其吞吐数字。
- [Bifrost 官方仓库](https://github.com/maximhq/bifrost)：提供多供应商、虚拟 key、预算、MCP 等对照方向。后续应逐项区分 OSS 与企业能力，README 性能宣传不作为本项目排名证据。
- [Higress token 管理](https://higress.ai/en/docs/ai/scene-guide/token-management/)：将消费者认证、token 限流与 quota 组合。对照时需区分速率、累计配额及金额账本，不能用一个“预算”术语混称。
- [JDK 25 HttpRequest.Builder](https://docs.oracle.com/en/java/javase/25/docs/api/java.net.http/java/net/http/HttpRequest.Builder.html)：用于核查请求 timeout 契约；正文行为另以本机实验验证。

## 开源项目对照：借鉴具体做法

以下为2026-12-01在线查阅的官方滚动资料，只比较明确声明的设计和能力，不作竞品安全认证或性能排名；OSS仓库、企业版和托管平台能力应分别核实。

| 对照对象 | 有用的参考 | 本仓库应采用的行动 | 保持的边界 |
|---|---|---|---|
| [LiteLLM生产指南](https://docs.litellm.ai/docs/proxy/prod)及[请求链路](https://docs.litellm.ai/docs/proxy/architecture) | 请求链中的认证、路由、用量持久化，以及多实例与存储压力说明 | 给账本准入、终态写入、未知积压、数据库等待分别建立可观测指标与规模测试 | 不为单副本先引入整套外部服务；不把异步支出统计当严格金额上界 |
| [Bifrost](https://github.com/maximhq/bifrost) | 模块化网关、provider、治理及MCP组合 | 学习“核心契约小、HTTP组合清楚”的交付方式，用场景矩阵说明每种能力实际接通程度 | 不把宣传的模型数量、微秒开销或企业功能当成本项目验收指标 |
| [Portkey Gateway](https://github.com/Portkey-AI/gateway) | provider配置、重试/回退与guardrail组合 | 给路由发布增加可解释的静态预览：最终URL/模型/认证方言、转换或降级、重试分类、截止预算 | 预览不显示凭据；不为了更高成功率扩大未知提交的重试 |
| [Higress token管理](https://higress.ai/en/docs/ai/scene-guide/token-management/) | 消费者认证、速率限制与累计quota分工 | 将速率、累计token、金额预留三种拒绝分别展示，错误与运行手册给出不同恢复步骤 | Redis只能说明部分治理共享，不能据此宣称全控制面多副本一致 |
| [New API](https://github.com/QuantumNous/new-api) | 渠道、访问控制、用量与成本运营闭环 | 学习管理员“创建项目→发key→测试路由→查用量→解释拒绝”的操作路径，优先让已有能力可查可恢复 | 运营体验不等于财务硬封顶；维持已接受的预付费与未知挂账语义 |

## 配置与工程优化建议

这些为建议，未写入运行配置，也未推翻当前loopback演示默认值。

| 配置面 | 建议 | 验收方式 |
|---|---|---|
| 生产启动 | 提供单独生产示例，显式production=true、关闭mock、替换demo key、显式路由与凭据引用；TLS控制面启用Secure cookie | 用生产模式启动测试逐项删除必需项，应清楚失败；不以演示Compose证明生产部署 |
| 时间预算 | 区分connect、首字节、空闲进度、单attempt与逻辑call截止；先修F01/F03，再给出场景化样例 | 慢响应头、首字节后停滞、持续心跳无进度、Retry-After、取消分别验证 |
| 容量 | max-concurrent-requests=64仅是默认值；按平均请求时长、正文/队列字节、连接与SQLite等待校准 | 2C2G中混合长流、上传、控制面查询，记录堆/RSS、拒绝率、p99、WAL与临时文件；不据旧短压测调高上限 |
| 录制 | 默认关闭继续保留；开启前声明正文保留、脱敏边界、目录权限与磁盘预算，区分本地JSONL和加密载荷存储 | 控制面授权测试之外，检查磁盘原文、清理、字节预算和重启；不能用“凭据加密”概括所有录制文件 |
| 账本与归档 | 热路径累计值和历史明细分工；归档逐行摘要、迁移有版本；未知结果不按TTL直接释放 | 对比归档前后余额/累计/在途；大历史下验证并发准入；强制恢复和重复操作保持幂等 |
| 镜像 | 修F09；固定基础镜像版本/摘要，采用非root用户并处理data卷权限；Maven仓库缓存与源码构建分离 | 干净/脏工作区构建均通过，运行时只需写声明目录；镜像构建属于后续验证，本轮仅跑了忽略规则探针 |
| CI证据 | 对新失败模式补契约，将命令、profile、产物SHA、断言数及跳过原因存成机器可读摘要 | 本地、CI、release都能定位同一产物；保留当前release的双引擎native门禁，不复用旧产物成绩 |
| 文档 | 当前能力矩阵与历史测量分开，避免同一“支持”混称字节透传、认证方言、语义转换和真实SDK互通 | 每个支持项明确协议/客户端/provider组合、限制、验证日期和产物 |

## 后续发展路线（建议，尚未作为新ADR接受）

**方向：可嵌入、可解释、可恢复的Java单机LLM治理网关。** 服务Java团队这一定位，比同时追赶所有渠道运营、Agent平台与通用入口代理功能更有区分度。保留两引擎与native能力作为可验证的工程特色，但产品承诺首先是身份、协议、截止、账本与资源归属一致。

| 阶段 | 工作包与依赖 | 交付退出条件 |
|---|---|---|
| 近期可靠性版本（如0.5.x） | F01–F04、F06、F09、F11；补MCP SSE多行契约F12。先兑现已声明能力，保持现有API与部署边界 | 双引擎故障矩阵覆盖超时/429/上下文超限/取消/终态持久失败；审批闭环可操作；profile检查与固定产物契约通过 |
| 下一阶段：单机持续运行（如0.6） | F05/F07/F08；明确容量、RPO/RTO、保留策略和故障运行手册，补告警 | 10万/100万账本历史测试；至少24小时代表性混合负载；磁盘满、重启、根密钥丢失/恢复、异机恢复演练有原始记录。24小时为建议验收时长，不是本轮已完成的证明 |
| 再下一阶段：精选兼容与Java交付 | 小步推进F10；选择真实用户最常用的客户端×协议×provider组合，提供嵌入式组合示例与独立进程包 | 每个承诺组合验证工具调用、usage缺失、长流、取消、错误映射及显式降级；同一原生图能在两HTTP适配器运行，基础jar保持无Spring/Reactor |
| 条件满足后：企业身份/HA | 若集中离职停权成为硬需求，再做OIDC/JWKS；若恢复停机窗口不能接受，再整体设计共享持久权威、配额原子性、路由传播、资源来源和滚动迁移 | 先形成真实部署需求与故障模型ADR，再选存储及协调方案；禁止只加Redis/副本数后宣布HA |

暂缓把自适应价格/延迟路由、更多协议端点和Agent订阅/Tasks当作近期默认目标。它们分别需要可信观测、明确兼容需求与新的授权/取消语义。已有的安全重试、显式降级、未知挂账和资源固定来源应作为后续功能必须保持的不变量。

## 审查覆盖与未验证范围

[文件清单](2026-12-01-full-audit-evidence/inventory.tsv)记录2308个现存tracked/untracked文件的类别、字节和SHA-256，排除本轮审查产物自身；其中420项main源码/资源、229项test、68项构建配置、106项脚本/基准夹具、1470项docs及15项其他。被gitignore排除的target/.git/CodeGraph缓存不作为源码审查对象；被删文件不计入现存清单。

| 范围 | 本轮深审重点 | 证据强度 |
|---|---|---|
| core、扩展、配置、tokenizer | 命名发现/replace/seal/关闭、协议边界、默认估算与真实用量分工 | 源码、结构门禁、JVM与扩展契约 |
| governance内存/Redis | 准入、quota、缓存隔离、故障策略、热路径存储 | 源码、独立Redis零跳过测试、租户/加固契约；未跑长稳 |
| engine、provider | 双引擎attempt、SSE、deadline、状态分类、取消与资源释放 | 源码、双引擎契约、F01/F02反例；原始字节与所有异常交错未形式化证明 |
| billing、idempotency、approval | 预留/终态/恢复证据、摘要、CAS、推进所有权、审批接入 | 源码、JVM/计费契约与局部探针；异机恢复未在本轮实跑 |
| identity、control、app | session/CSRF/RBAC、项目scope、控制面发布、管理迁移 | 源码、管理/JWT/租户/控制面实际契约；未做外部渗透或浏览器UX走查 |
| catalog、recording | 来源固定、目录分页、owner检查、保留与读写内存 | 源码、文件/租户/JVM契约与1000条清理探针；未做大文件小堆故障注入 |
| conversion、Gemini、MCP | codec装配、显式降级、续轮项目绑定、MCP认证/授权/桥接 | 源码、JVM与Gemini/MCP契约；MCP新增反例；未付费调用真实供应商 |
| 构建、部署、文档、bench | POM/CI/release/Compose/Docker、能力声明与原始测量归属 | 配置阅读、Python门禁和Docker忽略探针；没有重新排名竞品或重建项目native/完整镜像 |

本轮未修改业务代码、未提交、未推送或发布，也没有把建议写成已接受的ADR。原有CONTEXT/ADR已给出所需领域术语与定位，没有新达成共识的术语需要另建词汇表。后续实施应先选上述工作包，再对新的不可逆取舍逐项确认；这些未实施建议不影响本次审查报告的交付范围。
