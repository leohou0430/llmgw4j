package io.github.leohou0430.llmgw.engine;

import io.github.leohou0430.llmgw.billing.BillingMeter;
import io.github.leohou0430.llmgw.billing.UsageEvidence;
import io.github.leohou0430.llmgw.core.governance.GatewayContext;
import io.github.leohou0430.llmgw.core.protocol.ParsedRequest;
import io.github.leohou0430.llmgw.core.protocol.ProtocolKind;
import io.github.leohou0430.llmgw.core.upstream.CircuitOpenException;

/**
 * Native billing and idempotency terminal policy shared by both HTTP engines.
 *
 * <p>
 * Every call ends in one of three accounting states: unsubmitted (reservation released
 * and key claim aborted), submitted with unknown outcome (reservation pending
 * verification and key claim unknown), or submitted with known outcome (settled/released
 * and key claim completed). The HTTP adapters keep cancellation, response writing and
 * scheduling; this class owns how those events map to {@link BillableCall} and
 * {@link IdempotencyGate}.
 * </p>
 */
public final class CallTerminal {

	public enum FailurePath {

		ALREADY_FINISHED, PROVEN_NOT_DELIVERED, SUBMITTED_UNKNOWN, CIRCUIT_OPEN, DEADLINE_EXCEEDED, PRE_SUBMIT

	}

	/**
	 * @param path decision branch taken by {@link #fail}
	 * @param released whether an unsubmitted reservation was actually released
	 */
	public record FailureResult(FailurePath path, boolean released) {

		public boolean preSubmit() {
			return path == FailurePath.PRE_SUBMIT;
		}

	}

	/** Failure labels; the classification order itself lives only in {@link #fail}. */
	public record FailureReasons(String notDelivered, String earlierSubmittedPrefix, String submittedUnknownPrefix,
			String circuitOpen, String deadline, String preSubmit) {

		public static FailureReasons request() {
			return new FailureReasons("upstream failure proven not delivered",
					"earlier upstream attempt may have been delivered", "upstream failure, submit state unknown",
					"circuit open before upstream commit", null, "request setup failed before upstream commit");
		}

		public static FailureReasons transcription() {
			return new FailureReasons("transcription upstream proven not delivered",
					"earlier upstream attempt may have been delivered", "transcription upstream outcome unknown",
					"circuit open before upstream", null, "transcription request setup failed before upstream commit");
		}

		public static FailureReasons responseSetup() {
			return new FailureReasons("upstream failure proven not delivered",
					"earlier upstream attempt may have been delivered",
					"response setup failed before upstream completion", "circuit open before upstream commit", null,
					"response setup failed before upstream commit");
		}

	}

	private final BillableCall call;

	private final IdempotencyGate gate;

	public CallTerminal(BillableCall call, IdempotencyGate gate) {
		this.call = call;
		this.gate = gate;
	}

	public static CallTerminal of(BillableCall call, IdempotencyGate gate) {
		return new CallTerminal(call, gate);
	}

	/**
	 * Successful response backed by a real upstream attempt. Billing terminal failures
	 * are propagated after marking the idempotency outcome unknown.
	 */
	public boolean settle(BillingMeter meter, BillableAttempt attempt, ProtocolKind kind, ParsedRequest parsed,
			UsageEvidence evidence) {
		boolean evidenceKnown = evidence != null && evidence.known();
		try {
			CallLifecycle.completeMeasured(call, meter, attempt, kind, parsed, evidence);
		}
		catch (BillableCall.PersistenceException | ArithmeticException failure) {
			completeGate(false);
			throw failure;
		}
		boolean known = !call.enabled() || (call.finished() ? call.terminalKnown() : evidenceKnown);
		completeGate(known);
		return known;
	}

	/**
	 * Successful response without a billable attempt (cache hit or no submitted attempt).
	 */
	public boolean releaseSuccess(String reason) {
		try {
			call.releaseUnsubmitted(reason);
		}
		catch (BillableCall.PersistenceException | ArithmeticException failure) {
			completeGate(false);
			throw failure;
		}
		boolean known = call.terminalKnown();
		completeGate(known);
		return known;
	}

	/**
	 * Stream terminal (complete, truncated, cancelled or failed). Terminal persistence
	 * and calculation failures collapse to an unknown idempotency outcome instead of
	 * failing the already delivered stream.
	 */
	public boolean finishStream(BillingMeter meter, ProtocolKind kind, ParsedRequest parsed, GatewayContext context,
			boolean protocolComplete, String reason) {
		boolean known;
		try {
			known = CallLifecycle.finishStream(call, meter, kind, parsed, context, protocolComplete, reason);
		}
		catch (BillableCall.PersistenceException | ArithmeticException failure) {
			known = false;
		}
		boolean outcome = call.finished() ? call.terminalKnown() : known;
		completeGate(outcome);
		return outcome;
	}

	/**
	 * Rejection before any upstream attempt: release the reservation if it was never
	 * submitted; abort the claim when release succeeded, otherwise keep the outcome
	 * unknown so a possible write failure cannot be retried blindly.
	 */
	public boolean releasePreSubmit(String reason) {
		boolean released = BillableCall.attemptReleaseUnsubmitted(call, reason);
		if (gate != null) {
			if (released) {
				gate.abort();
			}
			else {
				gate.complete(call.finished() ? call.terminalKnown() : false, call.billingCallId());
			}
		}
		return released;
	}

	/**
	 * Terminal decision for a thrown request failure. The branch order is the shared
	 * contract:
	 * <ol>
	 * <li>already terminal -> complete the claim from its recorded outcome;</li>
	 * <li>proven not delivered -> clear the latest attempt and release, preserving an
	 * earlier submitted attempt as unknown;</li>
	 * <li>a submitted attempt exists -> keep the reservation and mark the outcome
	 * unknown;</li>
	 * <li>circuit open or deadline exhausted before submission -> release;</li>
	 * <li>other setup failure before submission -> release and abort the claim so the key
	 * can be reused.</li>
	 * </ol>
	 */
	public FailureResult fail(Throwable error, BillableAttempt latestAttempt, FailureReasons reasons) {
		if (call.finished()) {
			completeGate(call.terminalKnown());
			return new FailureResult(FailurePath.ALREADY_FINISHED, false);
		}
		String detail = error.getMessage();
		if (ForwardingPolicy.provenNotDelivered(error)) {
			if (latestAttempt != null) {
				latestAttempt.markNotSubmitted();
			}
			BillableAttempt earlier = call.lastSubmittedAttempt();
			if (earlier != null) {
				BillableCall
					.attemptTerminal(() -> earlier.markUnknown(reasons.earlierSubmittedPrefix() + ": " + detail));
			}
			boolean released = releaseNotDelivered(reasons.notDelivered());
			return new FailureResult(FailurePath.PROVEN_NOT_DELIVERED, released);
		}
		BillableAttempt submitted = call.lastSubmittedAttempt();
		if (submitted != null) {
			markSubmittedUnknown(submitted, reasons.submittedUnknownPrefix() + ": " + detail);
			return new FailureResult(FailurePath.SUBMITTED_UNKNOWN, false);
		}
		if (error instanceof CircuitOpenException) {
			boolean released = releaseNotDelivered(reasons.circuitOpen());
			return new FailureResult(FailurePath.CIRCUIT_OPEN, released);
		}
		if (error instanceof ForwardingPolicy.DeadlineExceededException) {
			String reason = reasons.deadline() == null ? detail : reasons.deadline();
			boolean released = releaseNotDelivered(reason);
			return new FailureResult(FailurePath.DEADLINE_EXCEEDED, released);
		}
		boolean released = releasePreSubmit(reasons.preSubmit());
		return new FailureResult(FailurePath.PRE_SUBMIT, released);
	}

	/**
	 * Final fallback for an unfinished call (cancellation or pipeline unwind): a
	 * submitted attempt becomes pending verification; an unsubmitted reservation is
	 * released and its claim aborted or marked unknown if the release cannot be
	 * confirmed.
	 */
	public boolean finishIfPending(String submittedReason, String unsubmittedReason) {
		if (call.finished()) {
			completeGate(call.terminalKnown());
			return false;
		}
		BillableAttempt submitted = call.lastSubmittedAttempt();
		if (submitted != null) {
			markSubmittedUnknown(submitted, submittedReason);
			return false;
		}
		return releasePreSubmit(unsubmittedReason);
	}

	private boolean releaseNotDelivered(String reason) {
		boolean released = BillableCall.attemptReleaseUnsubmitted(call, reason);
		completeGate(call.finished() ? call.terminalKnown() : released);
		return released;
	}

	private void markSubmittedUnknown(BillableAttempt submitted, String reason) {
		BillableCall.attemptTerminal(() -> submitted.markUnknown(reason));
		completeGate(false);
	}

	private void completeGate(boolean known) {
		if (gate != null) {
			gate.complete(known, call.billingCallId());
		}
	}

}
