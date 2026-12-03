package io.github.leohou0430.llmgw.billing;

import java.util.Optional;

/** 账本的持久终态恢复能力；不支持该能力的实现保持原有 BillingLedger 合同。 */
public interface TerminalRecovery {

	void recordTerminalEvidence(TerminalEvidence evidence);

	Optional<TerminalEvidence> terminalEvidence(String reservationId);

	/** 按首次落盘的原证据重试；已提交的终态只返回首次结果，不再次入账。 */
	TerminalRetryResult retryTerminal(String reservationId, String reason, String operatorId);

	record TerminalRetryResult(String reservationId, String status, long postedNano, long carryNano) {
	}

}
