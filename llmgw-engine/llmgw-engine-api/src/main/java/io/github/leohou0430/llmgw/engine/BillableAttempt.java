package io.github.leohou0430.llmgw.engine;

import io.github.leohou0430.llmgw.billing.Unit;
import io.github.leohou0430.llmgw.billing.UsageEvidence;

/**
 * 单次真实上游尝试的计费句柄。由 {@link BillableCall#beginAttempt} 分配， 只能属于创建它的 call（构造私有）；生命周期方法全部回调
 * call 推进账本， 终态推进与结算幂等由 call 与账本状态机共同保证。
 */
public final class BillableAttempt {

	private final BillableCall owner;

	private final String attemptId;

	private final String routeId;

	private final String sourceVersion;

	private volatile boolean submitted;

	private volatile String upstreamRequestId;

	private volatile UsageEvidence terminalEvidence;

	private volatile String terminalOutcome;

	private volatile Long terminalNano;

	private volatile boolean terminalWriteFailed;

	private volatile boolean terminalCalculationFailed;

	private volatile String terminalProtocol;

	private volatile long terminalUnits;

	private volatile Unit terminalUnit;

	BillableAttempt(BillableCall owner, String attemptId, String routeId, String sourceVersion) {
		this.owner = owner;
		this.attemptId = attemptId;
		this.routeId = routeId;
		this.sourceVersion = sourceVersion;
	}

	public String attemptId() {
		return attemptId;
	}

	public String routeId() {
		return routeId;
	}

	public String sourceVersion() {
		return sourceVersion;
	}

	/** 上游请求是否已发出（此后失败不得静默释放，须挂账或按证据结算）。 */
	public boolean submitted() {
		return submitted;
	}

	public String upstreamRequestId() {
		return upstreamRequestId;
	}

	/** 上游请求已发出（此后失败不得静默释放，须挂账或按证据结算）。 */
	public void markSubmitted(String upstreamRequestId) {
		synchronized (owner) {
			owner.requireSubmittable(this);
			this.upstreamRequestId = upstreamRequestId;
			this.submitted = true;
		}
	}

	/** Restore the pre-send state only after the transport proves non-delivery. */
	public void markNotSubmitted() {
		synchronized (owner) {
			if (owner.finished()) {
				return;
			}
			this.upstreamRequestId = null;
			this.submitted = false;
		}
	}

	/** 终态推进：outcome 取值见 {@link BillableCall} 集中合法值表。 */
	public void complete(UsageEvidence evidence, String outcome) {
		synchronized (owner) {
			terminalEvidence = evidence;
			terminalOutcome = outcome;
			terminalNano = null;
			try {
				owner.completeAttempt(this, evidence, outcome);
				terminalWriteFailed = false;
			}
			catch (BillableCall.PersistenceException failure) {
				terminalWriteFailed = true;
				throw failure;
			}
			catch (ArithmeticException failure) {
				terminalCalculationFailed = true;
				throw failure;
			}
		}
	}

	/** 非 token 单位终态（八类协议）：金额已由计量器按冻结价算好，账本按金额结算。 */
	public void completeNano(long actualNano, String outcome) {
		synchronized (owner) {
			terminalEvidence = null;
			terminalOutcome = outcome;
			terminalNano = actualNano;
			try {
				owner.completeNanoAttempt(this, actualNano, outcome);
				terminalWriteFailed = false;
			}
			catch (BillableCall.PersistenceException failure) {
				terminalWriteFailed = true;
				throw failure;
			}
			catch (ArithmeticException failure) {
				terminalCalculationFailed = true;
				throw failure;
			}
		}
	}

	/** 按最后一次终态证据重试；没有证据时失败。 */
	public void retryTerminal() {
		synchronized (owner) {
			if (terminalCalculationFailed) {
				throw new IllegalStateException("terminal amount requires verified actualNano");
			}
			if (terminalNano != null) {
				completeNano(terminalNano, terminalOutcome);
			}
			else if (terminalOutcome != null) {
				complete(terminalEvidence, terminalOutcome);
			}
			else {
				throw new IllegalStateException("no terminal evidence to retry");
			}
		}
	}

	/** 已知终态证据的金额计算失败：保留证据与预留，禁止通用未知兜底降级。 */
	public void calculationFailed(UsageEvidence evidence, String protocol, long units, Unit unit, String outcome,
			ArithmeticException failure) {
		synchronized (owner) {
			terminalEvidence = evidence;
			terminalOutcome = outcome;
			terminalProtocol = protocol;
			terminalUnits = units;
			terminalUnit = unit;
			terminalCalculationFailed = true;
			try {
				owner.persistCalculationFailure(this, evidence, protocol, units, unit, outcome, failure);
			}
			catch (BillableCall.PersistenceException persistenceFailure) {
				failure.addSuppressed(persistenceFailure);
			}
		}
	}

	/** 结果未知（已提交但未收到完整响应）：挂账待核验，跨重启保留。 */
	public void markUnknown(String reason) {
		synchronized (owner) {
			if (terminalWriteFailed || terminalCalculationFailed) {
				return;
			}
			owner.markUnknownAttempt(this, reason);
		}
	}

}
