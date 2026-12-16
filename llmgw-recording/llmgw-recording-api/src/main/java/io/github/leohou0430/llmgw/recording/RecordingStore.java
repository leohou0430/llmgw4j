package io.github.leohou0430.llmgw.recording;

import java.util.Optional;

/**
 * 正文记录存储（任务5）：失败显式健康闸门——写失败后新调用在提交前被拒绝 （抛 IllegalStateException），在途调用继续且终态为
 * INCOMPLETE；不静默吞 异常、不无界排队。
 */
public interface RecordingStore {

	/**
	 * 打开一次调用的记录句柄。健康闸门关闭（近期写失败）时抛 IllegalStateException：新调用提交前拒绝。
	 */
	RecordingHandle open(RecordingStart start);

	/** 按服务端 callId 查询不含正文的归属与元数据；调用方须先通过 owner 授权。 */
	Optional<RecordingEntry> find(String callId);

	/** 只读 owner 索引，不读取正文；正文访问必须先据此授权并审计。 */
	Optional<RecordingOwner> owner(String callId);

	/** 有界完整读取兼容入口，超限必须显式失败；大记录使用readPage。调用方必须先按实际owner授权。 */
	Optional<String> read(String callId);

	/**
	 * 按完整JSONL行读取有界页。offset必须为0、文件末尾或上一页返回的nextOffset；不允许切开UTF-8/JSON行。
	 * maxBytes限制页的UTF-8字节数；单行超过该值时显式拒绝，调用方可增大页上限后重试。 未实现分页的外部存储默认拒绝，禁止退回无界read。
	 */
	default Optional<RecordingPage> readPage(String callId, long offset, int maxBytes) {
		throw new UnsupportedOperationException("recording store does not implement bounded pages");
	}

	/** 健康闸门状态（管理面可见）。 */
	boolean healthy();

	/** 保留策略清理：只删过期正文，不触碰账务/审计/未知预留。 */
	int purgeExpired();

	default long droppedEvents() {
		return 0;
	}

}
