package io.github.leohou0430.llmgw.engine;

import io.github.leohou0430.llmgw.billing.BillingMeter;
import io.github.leohou0430.llmgw.billing.MeteredQuantity;
import io.github.leohou0430.llmgw.billing.Unit;
import io.github.leohou0430.llmgw.billing.UsageEvidence;
import io.github.leohou0430.llmgw.core.governance.GatewayContext;
import io.github.leohou0430.llmgw.core.protocol.ParsedRequest;
import io.github.leohou0430.llmgw.core.protocol.ProtocolKind;
import io.github.leohou0430.llmgw.core.routing.Route;

/** Native business decisions shared by both HTTP adapters; state belongs to the call. */
public final class CallLifecycle {

	private CallLifecycle() {
	}

	public static BillableAttempt beginAttempt(BillableCall call, String routeId, GatewayContext context) {
		BillableAttempt attempt = call.beginAttempt(routeId, "");
		context.incrementAttemptCount();
		context.markUpstreamStart();
		return attempt;
	}

	public static void selectFinalAttempt(BillableCall call, BillableAttempt attempt, Route route,
			GatewayContext context) {
		context.setServedModel(EngineRoutes.servedModel(route, context.model()));
		if (attempt != null) {
			call.selectFinalAttempt(attempt.attemptId());
			context.setFinalAttemptId(attempt.attemptId());
		}
	}

	public static void failedAttempt(BillableAttempt attempt, Throwable error) {
		if (attempt != null && ForwardingPolicy.provenNotDelivered(error)) {
			attempt.markNotSubmitted();
		}
	}

	public static void completeMeasured(BillableCall call, BillingMeter meter, BillableAttempt attempt,
			ProtocolKind kind, ParsedRequest parsed, UsageEvidence evidence) {
		if (!call.enabled() || call.finished()) {
			return;
		}
		if (meter == null) {
			attempt.complete(evidence, BillableCall.OUTCOME_SETTLED);
			return;
		}
		Unit unit = meter.unitFor(kind.wireName());
		if (unit != Unit.TOKENS && parsed.units() > 0) {
			evidence = UsageEvidence.known(0, 0);
		}
		MeteredQuantity actual;
		try {
			actual = meter.extract(call.frozenPrice(), evidence, parsed.units(), unit);
		}
		catch (ArithmeticException failure) {
			attempt.calculationFailed(evidence, kind.wireName(), parsed.units(), unit, BillableCall.OUTCOME_SETTLED,
					failure);
			throw failure;
		}
		if (actual.quality() == MeteredQuantity.Quality.UNKNOWN) {
			attempt.complete(UsageEvidence.unknown(), BillableCall.OUTCOME_SETTLED);
		}
		else {
			attempt.completeNano(actual.nano(), BillableCall.OUTCOME_SETTLED);
		}
	}

	/**
	 * Completion without authoritative usage is unknown, even after a clean terminator.
	 */
	public static boolean finishStream(BillableCall call, BillingMeter meter, ProtocolKind kind, ParsedRequest parsed,
			GatewayContext context, boolean protocolComplete, String reason) {
		if (call.finished()) {
			return call.terminalKnown();
		}
		BillableAttempt attempt = call.lastSubmittedAttempt();
		boolean usageKnown = context.reportedPromptTokensRaw() >= 0 && context.reportedCompletionTokensRaw() >= 0;
		if (!call.enabled()) {
			return attempt == null || protocolComplete || usageKnown;
		}
		if (attempt == null) {
			call.releaseUnsubmitted(reason);
			return call.terminalKnown();
		}
		if (protocolComplete || usageKnown) {
			completeMeasured(call, meter, attempt, kind, parsed, usageKnown
					? UsageEvidence.known(context.reportedPromptTokensRaw(), context.reportedCompletionTokensRaw())
					: UsageEvidence.unknown());
			return usageKnown;
		}
		attempt.markUnknown(reason);
		return false;
	}

}
