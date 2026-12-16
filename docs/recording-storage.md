# 本地录制的容量与分页合同

`recording-local` 仍按调用写入独立JSONL和owner元数据，调用标识由服务端生成。录制正文并不因供应商凭据或SQLite载荷加密而自动加密；目录权限限制为当前OS用户。开启录制前应配置宿主磁盘的访问与备份策略。

默认写队列最多1024项，并同时限制待处理序列化字节为16MiB（包括已出队但尚未完成的磁盘写入）。单事件的序列化UTF-8 JSONL行最多64KiB。任一上限导致事件丢弃时，`droppedEvents()`增加，该调用终态必须为`INCOMPLETE`；不会把丢失事件的记录声明为`COMPLETE`。这些默认限制由`LocalRecordingStore`构造参数明确设置，额外构造函数可用于原生扩展组装；不读取隐式全局治理配置。

启动修复使用固定大小后向块扫描，保留最后一条完整事件，移除坏尾及尾前的旧终态后补`INCOMPLETE`，不会整文件读入堆。元数据统计逐块扫描每行的有限前缀，即使历史存在巨型单行也不会通过`readLine`分配整行；读取成本仍随文件长度线性增长，该修复约束峰值内存而不宣称元数据查询为常数时间。保留清理与写入共用锁，删除正文、owner和终态路径索引；清理后的迟到队列项不可重新创建文件。最终入队与终态后备写入共用store生命周期锁，关闭切换后旧handle不能再增加队列或写入；关闭等待超时仍保留目录所有权，writer真正退出时先清空并逐项退款未消费队列，再幂等释放文件锁和channel，不允许两个实例同时写同一目录。

## 正文与导出分页

- `GET /control/recordings/{callId}/body?offset=0&maxBytes=65536` 保留原有事件数组响应形状，数组中每项仍为`{line: ...}`。新增`X-LLMGW-Next-Offset`与`X-LLMGW-EOF`响应头；若EOF为false，使用返回的字节偏移继续读取，即使该页恰好没有事件（例如只有终态行）也应检查EOF。
- `GET /control/recordings/{callId}/export?offset=0&maxBytes=65536` 保留`callId`与`content`字段，增加`nextOffset`和`eof`。每次获取的是有界页，不再承诺单个响应包含整个文件。
- `offset`是原文件的UTF-8字节偏移，只允许0、文件末尾或完整JSONL行之后的位置；不能使用字符数量或在多字节字符中间定位。返回页始终包含完整行，因此不会切开JSON或UTF-8。EOF只表示当前文件快照的末尾，不表示调用终态已完成；查看元数据outcome区分OPEN/COMPLETE/INCOMPLETE。
- `maxBytes`默认64KiB，允许1..1048576。下一完整行不能放入当前页时先返回已完成行，调用方继续下一页；第一行本身超过本页上限则返回400，明确提示增大上限。历史单行超过1MiB不进入控制面堆，需通过受控离线工具迁移/处理，不静默截断成成功页。
- 原生`RecordingStore.readPage`返回`RecordingPage(content,nextOffset,endOfFile)`。旧`read()`只兼容不超过1MiB的完整记录，超限显式失败，不能将第一页当作完整结果。

每页读取都先解析会话和实际owner授权，再写`BODY_READ`或`BODY_EXPORT`审计；BODY_EXPORT仍仅平台管理员，观察者仍不可读正文。未实现有界分页的自定义`RecordingStore`默认拒绝，不退回无界`read()`。

## 单机保留与磁盘保护

录制默认关闭。可配置 gateway.recording.directory、retention-ms（默认 604800000）与 min-free-bytes（默认 67108864）。Compose 目录为 /app/data/recordings。剩余空间不足时拒绝新录制，硬容量限制需由宿主卷配额提供。终态录制到期后不可读，在途文件不删除。运行时启动 5 秒后开始维护，每轮结束 30 秒后再执行，逐轮检查最多 256 个终态候选，SQLite 正文每轮最多删除 256 行。监测 llmgw.retention.deleted、llmgw.retention.failures、llmgw.payload.oldest.expired.ms 和 llmgw.recording.dropped。到期与磁盘物理回收之间可能有延迟。
