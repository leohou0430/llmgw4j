# 供应链与 native 复验

本轮沿用 2026-12-07 开始的审查，执行日志保留实际时间戳。此前
`docs/verification/stack-kit/2026-12-07/` 是历史证据，未将其测量改写为本轮结果。

## 依赖漏洞

历史默认包的 Tomcat 11.0.27 扫描命中 9 条告警：2 Critical、6 High、1 Medium，
High 门禁返回 2。编号、组件和旧制品摘要见 [before-fix.json](before-fix.json)。
扫描器分级与厂商影响评级不同，不代表这 9 条都可通过当前配置利用。

根 POM 将 Tomcat 暂时覆盖为 11.0.29，保留 Spring Boot 4.1.2。
[Apache 官方公告](https://tomcat.apache.org/security-11.html)列出修复与影响版本；
核对时 Boot 4.1.3 的 BOM 仍管理 11.0.27，单独升级 Boot 不能关闭这些告警。

Tomcat 修复后三种实际分发包均通过 High/Critical 门禁；最终交叉核对还发现可选配置的
两项 Medium：JSON-java 的 [GHSA-ghc9-756g-vrcv](https://github.com/advisories/GHSA-ghc9-756g-vrcv)
和 OpenTelemetry 的 [GHSA-ccrj-gw8r-854m](https://github.com/advisories/GHSA-ccrj-gw8r-854m)。
它们在 Redis/组合包分别出现 1/2 次，原报告保留于 `before-optional/`，不能将门禁通过误写为零匹配。
已将 JSON-java 锁定到 20260719，OpenTelemetry BOM 家族对齐到 1.67.0，两种可选配置重新构建及扫描通过，所有未抑制匹配（包括 Medium）均为 0。

每包另有 1 条
`CVE-2026-133325` 的 VEX 不适用判断。这不是“没有任何已知 CVE”的声明。
厂商表示该问题涉及集群 TLS-PSK，修复版 11.0.30 尚未发布；检查的包不含
`org/apache/catalina/tribes/` 或 `org/apache/catalina/ha/` 类。

VEX 是未签名的本地适用性判断，只适用于该 CVE 与 tomcat-embed-core 11.0.29。
脚本核对版本并检查应用类、每个嵌套 JAR 和 multi-release 路径，发现集群代码即失败。
各包的 `summary.json` 将证据绑定到实际 JAR SHA-256；版本或组件变化必须重新评估。

## SBOM

| 配置 | 实际嵌套 JAR 数 | 漏洞门禁 | 单项 VEX |
| --- | ---: | --- | ---: |
| 默认 | 147 | 通过 | 1 |
| Redis | 153 | 通过 | 1 |
| Redis / jtokkit / otel | 173 | 通过 | 1 |
| 容器内实际默认 JAR | 147 | 通过 | 1 |

每个配置目录包含 Maven 原始解析图 `resolved.cdx.json`、与实际包对齐的
`runtime.cdx.json`、Grype 报告和工具下载校验记录。两类 SBOM 均通过官方
CycloneDX 1.6 JSON Schema 校验；运行时清单只列实际分发归档，不伪造过滤后的依赖边。
实际嵌套归档摘要优先于源码 POM 中的声明版本。

本轮曾发现只靠 JAR 自动识别会误认部分 Kotlin/OpenAI Maven 坐标，故使用 Maven
坐标与实际字节摘要交叉核对。未知外部归档、摘要不符和缺失许可证声明均失败。
Boot 注入的 jarmode-tools 按官方制品摘要单独核验，不能仅凭文件名推定身份。

## 许可证与声明

所有实际组件均有许可证声明；全文随 SBOM 保留。各配置的 `notices/index.json`
映射原始 LICENSE、NOTICE、COPYING 材料及摘要；正文按内容去重保存，不改写原始字节。
本轮修正了将 Swagger 的 `License.class` 误收为许可证的提取缺陷，并覆盖回归。

需要保留上游多许可证声明的组件包括 Logback（EPL-2.0 / LGPL-2.1-only）及
Jakarta Annotation（EPL-2.0 / GPL-2.0-with-classpath-exception）；Redis/组合包还包含
以 Public Domain 命名的声明。没有将这些声明统一改写为 Apache-2.0。
本检查核对依赖身份、声明与随包材料，不认证许可证兼容性或完整法律合规。

## 验证状态

三种配置的 `clean verify` 各 1511 项 JUnit 全部通过，无失败、错误或跳过；
产物摘要见 [jvm-builds.json](jvm-builds.json)。模块布局、原生边界与工作流 YAML 检查通过。
Python 共 128 项检查全部通过，包含 11 项供应链与工具安装回归；另用真实 Grype 验证
缺失数据库会返回非零并记录为未验证，见 [invalid-db-control.json](invalid-db-control.json)。

修复后 Docker 镜像从源码构建成功，双引擎均通过非 root、只读文件系统、JSON/SSE、登录和
重启持久化检查，见 [container/runtime.json](container/runtime.json)。首次构建因 Maven Central
TLS 握手失败而中断，重试成功；保留两次日志，不将首次失败改写为成功。
镜像内提取的 JAR 已按实际摘要再次扫描，清单与宿主机默认包分开保存。

JVM 的 10 组双引擎契约全部通过，另补验 retry-deadline 与 sse-line-limit 两组，均绑定本轮默认包。
升级后的组合包另通过双引擎观测契约，合计 13 组 JVM 契约。
两种引擎的 macOS native 构建成功，并各通过 11 组实际二进制回归（共 22 组）：
流式错误、多协议、heartbeat/retry deadline、SSE 行长、观测、控制平面、JWT、MCP、Gemini、账本。
构建平台、二进制摘要及逐组结果见 [native/platform.json](native/platform.json) 和
[native/results.json](native/results.json)；JVM 结果见 [jvm/results.json](jvm/results.json)。
当前默认 JAR 与两个稳定 native 副本的摘要见 [selected-artifacts.json](selected-artifacts.json)。

## 范围

漏洞库版本、构建时间与摘要来源保存在每包报告中。本轮固定同一数据库进行修复前后对比，
不声称覆盖未来披露的问题。数据库无效、来源缺失或扫描失败不会当作通过。
最后两项修复只改变可选依赖的管理版本；默认包的 157 个解析坐标、147 个实际归档摘要均保持不变，
见 [optional-default-invariance.json](optional-default-invariance.json)。故保留此前默认 JAR、容器和 native
运行回归的真实结果；Redis/组合包则采用修复后各 1511 项测试和新制品摘要，不覆盖修复前结果。

这里只核验应用 Maven 依赖；容器基础 OS 包、构建工具链和生产环境另属检查范围。
这些 JVM 包清单不能替代 native 二进制的实际链接组成清单。native 验证为本机 macOS
构建与运行，未以此宣称 Linux native 已通过。
没有提交、推送或发布本轮改动，也没有执行线上迁移。
