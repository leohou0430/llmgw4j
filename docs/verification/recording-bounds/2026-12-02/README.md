# F06/F07 录制有界生命周期验证

本次修改基于已有脏工作区，保留原有录制owner、权限和终态回归。新合同见[录制存储与分页](../../../recording-storage.md)。不改写2026-12-01审查时的原始证据。

## 红灯

- `recording-red.log.txt`：原实现17项中4失败、0错误，分别证明terminalFiles清理遗漏、单事件无字节限制、旧read无上限、64MiB文件在24MiB堆启动OOM。
- `recording-controller-red.log.txt`：4项中1失败、0错误，明确暴露控制器仍调用whole-recording read。
- `recording-late-close-red.log.txt`：顺序关闭后旧handle仍可增加已停止writer的排队字节。
- `recording-enqueue-race-red.log.txt`：受控offer闩锁停住append后，close提前越过closed切换，真实并发断言失败。不是只靠顺序关闭测试推断并发安全。
- `recording-eventual-close-red.log.txt`：writer超过关闭等待窗口后才退出，原实现目录锁不释放，等待重开超时。

## 绿灯

`python3 /tmp/llmgw-remediation-20261201/locked-mvn.py -B -pl llmgw-recording/llmgw-recording-local -am test`：BUILD SUCCESS；LocalRecordingStoreTest 23项和Sanitizer 7项全部通过，0失败/错误/跳过，格式与基础依赖门禁均执行；总31.246秒。原始日志为`recording-full-final.log.txt`。

覆盖：完整UTF-8/JSONL分页、无重复/漏行、非法offset及页过小拒绝、队列总字节（包含已出队但阻塞的写入）、单事件丢弃INCOMPLETE、清理与迟到队列不复活、关闭/实例隔离、最终目录所有权释放、有界重启修复及大文件元数据读取。大文件探针为64MiB稀疏旧录制文件、子JVM `-Xmx24m`，只证明这条恢复/元数据路径的内存上界，不代表2C2G整服务长稳。

控制器已出现6项零失败的成功定向记录，保存原Surefire XML；其中包括body数组+分页头、export游标、权限/审计及参数拒绝。最后一次定向复验被并行任务的ControlApprovalController.get尚缺失在testCompile阶段阻挡，原日志保留，须由全仓default集成验证最终确认；不将该编译失败算成录制行为通过。

`python3 bin/check-openapi.py docs/openapi.yaml`与限定文件`git diff --check`通过。验证为本机JDK25/Maven JVM；完整profile、真实HTTP双引擎、native由主任务集成验证，不在此提前声明。

## 兼容与限制

HTTP body保留数组形状但改成默认64KiB页，分页头必须使用；export保留content并增加nextOffset/eof。旧原生read超过1MiB显式失败。旧超大单行不能偷偷进入控制面堆，超过最大1MiB页的历史行需受控离线处理。元数据使用有界内存流式扫描，时间成本仍随文件长度增长。

队列入队与终态后备写入同close共享store生命周期锁；writer不获取该锁。close不持writeLock等待writer。超时期间保留目录锁，writer完成所有写入后以AtomicBoolean幂等释放锁/channel，避免早释放造成双实例并写，也避免晚完成永久占锁。

## 追加：关闭超时后队列引用与字节退款

只读实际类探针先证明：writer在writeLock上被阻塞、另有两项payload待处理时，close超时后shutdownNow，writer最终停止仍保留queue.size=2、queuedBytes=131（事件先行与终态先行均复现）。原输出为`recording-close-queue-probe.txt`，未改源码即取得证据。

慢writer回归随后扩展为至少三事件，并在实际ExecutorService terminated后检查queue.isEmpty及queuedBytes归零。`recording-queue-cleanup-red.log.txt`记录1项1失败0错误，明确为停止writer仍保留payload引用。最小修复在drainLoop finally、释放目录所有权前逐项poll清空队列，并逐项扣还相应payload字节；没有用set(0)掩盖引用残留。

`recording-queue-cleanup-green.log.txt`为追加修复后的最新限定模块全量验证：BUILD SUCCESS，LocalRecordingStoreTest 23项 + Sanitizer 7项，0失败/错误/跳过，31.264秒，格式门禁执行；`recording-queue-cleanup-format.log.txt`保存限定模块格式处理结果。原有未完成录制重启INCOMPLETE回归仍通过。此后生产源码冻结，最终default/native产物由主任务重建并单独归属。
