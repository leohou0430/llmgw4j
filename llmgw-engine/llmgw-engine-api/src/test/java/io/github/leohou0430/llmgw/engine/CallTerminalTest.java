package io.github.leohou0430.llmgw.engine;

import io.github.leohou0430.llmgw.billing.BillingAccount;
import io.github.leohou0430.llmgw.billing.BillingInput;
import io.github.leohou0430.llmgw.billing.BillingLedger;
import io.github.leohou0430.llmgw.billing.BillingMeter;
import io.github.leohou0430.llmgw.billing.MeteredQuantity;
import io.github.leohou0430.llmgw.billing.MissingPriceException;
import io.github.leohou0430.llmgw.billing.Price;
import io.github.leohou0430.llmgw.billing.PriceBook;
import io.github.leohou0430.llmgw.billing.ReversalCommand;
import io.github.leohou0430.llmgw.billing.Unit;
import io.github.leohou0430.llmgw.billing.UsageEvidence;
import io.github.leohou0430.llmgw.core.governance.GatewayContext;
import io.github.leohou0430.llmgw.core.protocol.ParsedRequest;
import io.github.leohou0430.llmgw.core.protocol.ProtocolKind;
import io.github.leohou0430.llmgw.core.upstream.CircuitOpenException;
import io.github.leohou0430.llmgw.idempotency.IdempotencyStore;
import org.junit.jupiter.api.Test;

import java.net.ConnectException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Shared billing + idempotency terminal matrix for both HTTP engines. */
class CallTerminalTest {

	private static final ParsedRequest CHAT = new ParsedRequest("{}", ProtocolKind.CHAT, "model", false, "", 10, 1,
			null);

	@Test
	void settleCompletesClaimForKnownUnknownAndDisabledBilling() {
		var fixture = new Fixture();
		var known = fixture.open("known");
		var attempt = known.call().beginAttempt("route-a", "");
		attempt.markSubmitted(null);

		assertTrue(known.terminal().settle(fixture.meter, attempt, ProtocolKind.CHAT, CHAT, UsageEvidence.known(3, 2)));

		assertEquals("settled", fixture.ledger.states.get(known.callId()));
		assertTrue(fixture.ledger.events.contains("settleNano:" + known.callId() + ":5000"));
		var knownEntry = fixture.store.entry("project", "known");
		assertEquals(IdempotencyStore.Status.EXISTING_COMPLETED, knownEntry.status);
		assertTrue(knownEntry.outcomeKnown);
		assertEquals(known.callId(), knownEntry.callId);

		var unknown = fixture.open("unknown");
		var unknownAttempt = unknown.call().beginAttempt("route-a", "");
		unknownAttempt.markSubmitted(null);
		assertFalse(unknown.terminal()
			.settle(fixture.meter, unknownAttempt, ProtocolKind.CHAT, CHAT, UsageEvidence.unknown()));
		assertEquals("pendingVerify", fixture.ledger.states.get(unknown.callId()));
		var unknownEntry = fixture.store.entry("project", "unknown");
		assertEquals(IdempotencyStore.Status.EXISTING_UNKNOWN, unknownEntry.status);
		assertFalse(unknownEntry.outcomeKnown);

		var gate = IdempotencyGate.enter(fixture.store, "project", "disabled", "digest", "req-disabled");
		var disabled = BillableCall.open(null, null, null, BillingInput.tokenCall("chat", 10, 10), "tenant", "project",
				"model", false, gate);
		var disabledAttempt = disabled.beginAttempt("route-a", "");
		assertTrue(new CallTerminal(disabled, gate).settle(null, disabledAttempt, ProtocolKind.CHAT, CHAT,
				UsageEvidence.unknown()));
		assertNull(disabled.billingCallId());
		assertTrue(fixture.store.entry("project", "disabled").outcomeKnown);
	}

	@Test
	void settleTerminalWriteAndArithmeticFailuresMarkClaimUnknownAndRethrow() {
		var writeFailure = new Fixture();
		var writeSession = writeFailure.open("write-failure");
		var writeAttempt = writeSession.call().beginAttempt("route-a", "");
		writeAttempt.markSubmitted(null);
		writeFailure.ledger.failSettleNano = true;

		assertThrows(BillableCall.PersistenceException.class, () -> writeSession.terminal()
			.settle(writeFailure.meter, writeAttempt, ProtocolKind.CHAT, CHAT, UsageEvidence.known(3, 2)));
		assertEquals("reserved", writeFailure.ledger.states.get(writeSession.callId()));
		assertEquals(IdempotencyStore.Status.EXISTING_UNKNOWN,
				writeFailure.store.entry("project", "write-failure").status);

		var arithmeticFailure = new Fixture();
		var arithmeticSession = arithmeticFailure.open("arithmetic-failure");
		var arithmeticAttempt = arithmeticSession.call().beginAttempt("route-a", "");
		arithmeticAttempt.markSubmitted(null);
		arithmeticFailure.meter.overflowExtract = true;

		assertThrows(ArithmeticException.class, () -> arithmeticSession.terminal()
			.settle(arithmeticFailure.meter, arithmeticAttempt, ProtocolKind.CHAT, CHAT, UsageEvidence.known(3, 2)));
		assertEquals("reserved", arithmeticFailure.ledger.states.get(arithmeticSession.callId()));
		assertEquals(IdempotencyStore.Status.EXISTING_UNKNOWN,
				arithmeticFailure.store.entry("project", "arithmetic-failure").status);
		assertTrue(arithmeticFailure.ledger.events.stream().noneMatch(event -> event.startsWith("pending:")));
	}

	@Test
	void releaseSuccessReleasesReservationAndCompletesClaim() {
		var fixture = new Fixture();
		var session = fixture.open("cache-hit");

		assertTrue(session.terminal().releaseSuccess("cache hit"));

		assertEquals("released", fixture.ledger.states.get(session.callId()));
		assertTrue(fixture.ledger.events.contains("release:" + session.callId() + ":cache hit"));
		assertEquals(IdempotencyStore.Status.EXISTING_COMPLETED, fixture.store.entry("project", "cache-hit").status);

		var failed = fixture.open("cache-release-failure");
		fixture.ledger.failRelease = true;
		assertThrows(BillableCall.PersistenceException.class, () -> failed.terminal().releaseSuccess("cache hit"));
		assertEquals("reserved", fixture.ledger.states.get(failed.callId()));
		assertEquals(IdempotencyStore.Status.EXISTING_UNKNOWN,
				fixture.store.entry("project", "cache-release-failure").status);
	}

	@Test
	void finishStreamCoversKnownUnknownTruncatedCancelAndTerminalFailure() {
		var fixture = new Fixture();
		var completeKnown = fixture.open("complete-known");
		var attempt = completeKnown.call().beginAttempt("route-a", "");
		attempt.markSubmitted(null);
		var knownContext = context();
		knownContext.setPromptTokens(3);
		knownContext.setCompletionTokens(2);
		assertTrue(completeKnown.terminal()
			.finishStream(fixture.meter, ProtocolKind.CHAT, CHAT, knownContext, true, "stream completed"));
		assertEquals("settled", fixture.ledger.states.get(completeKnown.callId()));
		assertEquals(IdempotencyStore.Status.EXISTING_COMPLETED,
				fixture.store.entry("project", "complete-known").status);

		var completeUnknown = fixture.open("complete-unknown");
		var unknownAttempt = completeUnknown.call().beginAttempt("route-a", "");
		unknownAttempt.markSubmitted(null);
		assertFalse(completeUnknown.terminal()
			.finishStream(fixture.meter, ProtocolKind.CHAT, CHAT, context(), true, "stream completed"));
		assertEquals("pendingVerify", fixture.ledger.states.get(completeUnknown.callId()));
		assertEquals(IdempotencyStore.Status.EXISTING_UNKNOWN,
				fixture.store.entry("project", "complete-unknown").status);

		var cancelKnown = fixture.open("cancel-known");
		var cancelAttempt = cancelKnown.call().beginAttempt("route-a", "");
		cancelAttempt.markSubmitted(null);
		var cancelContext = context();
		cancelContext.setPromptTokens(4);
		cancelContext.setCompletionTokens(2);
		assertTrue(cancelKnown.terminal()
			.finishStream(fixture.meter, ProtocolKind.CHAT, CHAT, cancelContext, false, "stream CANCEL"));
		assertEquals("settled", fixture.ledger.states.get(cancelKnown.callId()));
		assertEquals(IdempotencyStore.Status.EXISTING_COMPLETED, fixture.store.entry("project", "cancel-known").status);

		var cancelUnknown = fixture.open("cancel-unknown");
		var cancelUnknownAttempt = cancelUnknown.call().beginAttempt("route-a", "");
		cancelUnknownAttempt.markSubmitted(null);
		assertFalse(cancelUnknown.terminal()
			.finishStream(fixture.meter, ProtocolKind.CHAT, CHAT, context(), false, "stream CANCEL"));
		assertEquals("pendingVerify", fixture.ledger.states.get(cancelUnknown.callId()));
		assertEquals(IdempotencyStore.Status.EXISTING_UNKNOWN, fixture.store.entry("project", "cancel-unknown").status);

		var noAttempt = fixture.open("no-attempt");
		assertTrue(noAttempt.terminal()
			.finishStream(fixture.meter, ProtocolKind.CHAT, CHAT, context(), false, "stream ended before attempt"));
		assertEquals("released", fixture.ledger.states.get(noAttempt.callId()));
		assertEquals(IdempotencyStore.Status.EXISTING_COMPLETED, fixture.store.entry("project", "no-attempt").status);

		var persistenceFailure = fixture.open("finish-write-failure");
		var failureAttempt = persistenceFailure.call().beginAttempt("route-a", "");
		failureAttempt.markSubmitted(null);
		fixture.ledger.failSettleNano = true;
		var failureContext = context();
		failureContext.setPromptTokens(3);
		failureContext.setCompletionTokens(2);
		assertFalse(persistenceFailure.terminal()
			.finishStream(fixture.meter, ProtocolKind.CHAT, CHAT, failureContext, true, "stream completed"));
		assertEquals("reserved", fixture.ledger.states.get(persistenceFailure.callId()));
		assertEquals(IdempotencyStore.Status.EXISTING_UNKNOWN,
				fixture.store.entry("project", "finish-write-failure").status);
		assertTrue(fixture.ledger.events.stream()
			.noneMatch(event -> event.startsWith("pending:" + persistenceFailure.callId() + ":")));
	}

	@Test
	void failProvenNotDeliveredReleasesOrPreservesAnEarlierSubmittedAttempt() {
		var fixture = new Fixture();
		var single = fixture.open("connect-failure");
		var submitted = single.call().beginAttempt("route-a", "");
		submitted.markSubmitted(null);
		var singleResult = single.terminal()
			.fail(new RuntimeException(new ConnectException("refused")), submitted,
					CallTerminal.FailureReasons.request());
		assertEquals(CallTerminal.FailurePath.PROVEN_NOT_DELIVERED, singleResult.path());
		assertTrue(singleResult.released());
		assertFalse(submitted.submitted());
		assertEquals("released", fixture.ledger.states.get(single.callId()));
		assertTrue(fixture.ledger.events
			.contains("release:" + single.callId() + ":upstream failure proven not delivered"));
		assertEquals(IdempotencyStore.Status.EXISTING_COMPLETED,
				fixture.store.entry("project", "connect-failure").status);

		var earlier = fixture.open("earlier-submitted");
		var first = earlier.call().beginAttempt("route-a", "");
		first.markSubmitted(null);
		var second = earlier.call().beginAttempt("route-b", "");
		second.markSubmitted(null);
		var earlierResult = earlier.terminal()
			.fail(new RuntimeException(new ConnectException("refused")), second, CallTerminal.FailureReasons.request());
		assertEquals(CallTerminal.FailurePath.PROVEN_NOT_DELIVERED, earlierResult.path());
		assertFalse(earlierResult.released());
		assertFalse(second.submitted());
		assertEquals("pendingVerify", fixture.ledger.states.get(earlier.callId()));
		assertTrue(fixture.ledger.events.contains("pending:" + earlier.callId()
				+ ":earlier upstream attempt may have been delivered: java.net.ConnectException: refused"));
		assertEquals(IdempotencyStore.Status.EXISTING_UNKNOWN,
				fixture.store.entry("project", "earlier-submitted").status);
		assertTrue(fixture.ledger.events.stream()
			.noneMatch(event -> event.startsWith("release:" + earlier.callId() + ":")));
	}

	@Test
	void failSubmittedAttemptKeepsReservationAndMarksClaimUnknown() {
		var fixture = new Fixture();
		var session = fixture.open("submitted-unknown");
		var attempt = session.call().beginAttempt("route-a", "");
		attempt.markSubmitted(null);

		var result = session.terminal()
			.fail(new IllegalStateException("upstream reset"), attempt, CallTerminal.FailureReasons.request());

		assertEquals(CallTerminal.FailurePath.SUBMITTED_UNKNOWN, result.path());
		assertFalse(result.released());
		assertEquals("pendingVerify", fixture.ledger.states.get(session.callId()));
		assertTrue(fixture.ledger.events
			.contains("pending:" + session.callId() + ":upstream failure, submit state unknown: upstream reset"));
		assertEquals(IdempotencyStore.Status.EXISTING_UNKNOWN,
				fixture.store.entry("project", "submitted-unknown").status);
		assertTrue(fixture.ledger.events.stream()
			.noneMatch(event -> event.startsWith("release:") || event.startsWith("settle")));
	}

	@Test
	void failCircuitAndDeadlineReleaseBeforeSubmission() {
		var fixture = new Fixture();
		var circuit = fixture.open("circuit-open");
		var circuitResult = circuit.terminal()
			.fail(new CircuitOpenException("route-a"), null, CallTerminal.FailureReasons.request());
		assertEquals(CallTerminal.FailurePath.CIRCUIT_OPEN, circuitResult.path());
		assertTrue(circuitResult.released());
		assertEquals("released", fixture.ledger.states.get(circuit.callId()));
		assertTrue(
				fixture.ledger.events.contains("release:" + circuit.callId() + ":circuit open before upstream commit"));
		assertEquals(IdempotencyStore.Status.EXISTING_COMPLETED, fixture.store.entry("project", "circuit-open").status);

		var deadline = fixture.open("deadline");
		var exceeded = new ForwardingPolicy.DeadlineExceededException(0, 2);
		var deadlineResult = deadline.terminal().fail(exceeded, null, CallTerminal.FailureReasons.request());
		assertEquals(CallTerminal.FailurePath.DEADLINE_EXCEEDED, deadlineResult.path());
		assertTrue(deadlineResult.released());
		assertEquals("released", fixture.ledger.states.get(deadline.callId()));
		assertTrue(fixture.ledger.events.contains("release:" + deadline.callId() + ":" + exceeded.getMessage()));
		assertEquals(IdempotencyStore.Status.EXISTING_COMPLETED, fixture.store.entry("project", "deadline").status);
	}

	@Test
	void failPreSubmitReleasesAndAbortsOrKeepsUnknownWhenReleaseFails() {
		var fixture = new Fixture();
		var released = fixture.open("setup-failure");
		var result = released.terminal()
			.fail(new IllegalStateException("header policy"), null, CallTerminal.FailureReasons.request());
		assertEquals(CallTerminal.FailurePath.PRE_SUBMIT, result.path());
		assertTrue(result.released());
		assertTrue(result.preSubmit());
		assertEquals("released", fixture.ledger.states.get(released.callId()));
		assertNull(fixture.store.entry("project", "setup-failure"));
		assertEquals(1, fixture.store.aborts);

		var failedRelease = fixture.open("release-failure");
		fixture.ledger.failRelease = true;
		var failed = failedRelease.terminal()
			.fail(new IllegalStateException("header policy"), null, CallTerminal.FailureReasons.request());
		assertEquals(CallTerminal.FailurePath.PRE_SUBMIT, failed.path());
		assertFalse(failed.released());
		assertEquals("reserved", fixture.ledger.states.get(failedRelease.callId()));
		assertEquals(IdempotencyStore.Status.EXISTING_UNKNOWN,
				fixture.store.entry("project", "release-failure").status);
		assertEquals(1, fixture.store.aborts);
	}

	@Test
	void failAfterTerminalOnlyClosesGateFromRecordedOutcome() {
		var fixture = new Fixture();
		var session = fixture.open("already-finished");
		var attempt = session.call().beginAttempt("route-a", "");
		attempt.markSubmitted(null);
		assertTrue(
				session.terminal().settle(fixture.meter, attempt, ProtocolKind.CHAT, CHAT, UsageEvidence.known(3, 2)));

		var result = session.terminal()
			.fail(new IllegalStateException("late failure"), attempt, CallTerminal.FailureReasons.request());

		assertEquals(CallTerminal.FailurePath.ALREADY_FINISHED, result.path());
		assertEquals("settled", fixture.ledger.states.get(session.callId()));
		assertEquals(IdempotencyStore.Status.EXISTING_COMPLETED,
				fixture.store.entry("project", "already-finished").status);
		assertEquals(1, fixture.store.completions);
	}

	@Test
	void finishIfPendingHandlesSubmittedUnsubmittedAndFinishedCalls() {
		var fixture = new Fixture();
		var submitted = fixture.open("pending-submitted");
		var attempt = submitted.call().beginAttempt("route-a", "");
		attempt.markSubmitted(null);
		submitted.terminal().finishIfPending("client cancelled after admission", "client cancelled before upstream");
		assertEquals("pendingVerify", fixture.ledger.states.get(submitted.callId()));
		assertTrue(
				fixture.ledger.events.contains("pending:" + submitted.callId() + ":client cancelled after admission"));
		assertEquals(IdempotencyStore.Status.EXISTING_UNKNOWN,
				fixture.store.entry("project", "pending-submitted").status);

		var unsubmitted = fixture.open("pending-unsubmitted");
		unsubmitted.terminal().finishIfPending("client cancelled after admission", "client cancelled before upstream");
		assertEquals("released", fixture.ledger.states.get(unsubmitted.callId()));
		assertNull(fixture.store.entry("project", "pending-unsubmitted"));
		assertEquals(1, fixture.store.aborts);

		var finished = fixture.open("pending-finished");
		var finishedAttempt = finished.call().beginAttempt("route-a", "");
		finishedAttempt.markSubmitted(null);
		assertTrue(finished.terminal()
			.settle(fixture.meter, finishedAttempt, ProtocolKind.CHAT, CHAT, UsageEvidence.known(3, 2)));
		finished.terminal().finishIfPending("unused", "unused");
		assertEquals("settled", fixture.ledger.states.get(finished.callId()));
		assertEquals(IdempotencyStore.Status.EXISTING_COMPLETED,
				fixture.store.entry("project", "pending-finished").status);
	}

	@Test
	void terminalWriteFailureIsNotOverwrittenByFallbackPendingAttempt() {
		var fixture = new Fixture();
		var session = fixture.open("terminal-write-failure");
		var attempt = session.call().beginAttempt("route-a", "");
		attempt.markSubmitted(null);
		fixture.ledger.failSettleNano = true;

		assertThrows(BillableCall.PersistenceException.class, () -> session.terminal()
			.settle(fixture.meter, attempt, ProtocolKind.CHAT, CHAT, UsageEvidence.known(3, 2)));
		session.terminal().finishIfPending("fallback would pend", "fallback would release");

		assertEquals("reserved", fixture.ledger.states.get(session.callId()));
		assertTrue(fixture.ledger.events.stream().noneMatch(event -> event.startsWith("pending:")));
		assertTrue(fixture.ledger.events.stream().noneMatch(event -> event.startsWith("release:")));
		assertEquals(IdempotencyStore.Status.EXISTING_UNKNOWN,
				fixture.store.entry("project", "terminal-write-failure").status);
	}

	private static GatewayContext context() {
		return new GatewayContext("key", "model", "route-a", true, 10);
	}

	private record Session(BillableCall call, IdempotencyGate gate, CallTerminal terminal, String callId) {
	}

	private static final class Fixture {

		final Ledger ledger = new Ledger();

		final Meter meter = new Meter();

		final Store store = new Store();

		final PriceBook prices = new PriceBook() {

			private final Price price = new Price(7, "model", 1_000_000, 2_000_000, 0);

			@Override
			public Price freeze(String model) {
				if (!price.model().equals(model)) {
					throw new MissingPriceException(model, 0);
				}
				return price;
			}

			@Override
			public Optional<Price> priceFor(String model, long version) {
				return price.model().equals(model) && price.version() == version ? Optional.of(price)
						: Optional.empty();
			}

			@Override
			public List<Price> all() {
				return List.of(price);
			}

		};

		Session open(String key) {
			var gate = IdempotencyGate.enter(store, "project", key, "digest", "request-" + key);
			var call = BillableCall.open(ledger, prices, meter, BillingInput.tokenCall("chat", 10, 10), "tenant",
					"project", "model", false, gate);
			return new Session(call, gate, new CallTerminal(call, gate), call.billingCallId());
		}

	}

	private static final class Ledger implements BillingLedger {

		final List<String> events = new ArrayList<>();

		final Map<String, Reservation> reservations = new LinkedHashMap<>();

		final Map<String, String> states = new LinkedHashMap<>();

		boolean deny;

		boolean failRelease;

		boolean failSettleNano;

		private int sequence;

		@Override
		public Reservation reserve(String tenantId, String projectId, String model, long priceVersion,
				long estimateNano) {
			return reserveLinked("res-" + (++sequence), tenantId, projectId, model, priceVersion, estimateNano);
		}

		@Override
		public Reservation reserveLinked(String id, String tenantId, String projectId, String model, long priceVersion,
				long estimateNano) {
			if (deny) {
				return null;
			}
			Reservation reservation = new Reservation(id, tenantId, projectId, model, priceVersion, estimateNano);
			reservations.put(id, reservation);
			states.put(id, "reserved");
			events.add("reserve:" + id);
			return reservation;
		}

		@Override
		public SettleResult settle(String reservationId, long actualInputTokens, long actualOutputTokens,
				Price frozen) {
			if (failSettleNano) {
				throw new IllegalStateException("ledger write failed");
			}
			return settleNano(reservationId, (actualInputTokens + actualOutputTokens) * 1000);
		}

		@Override
		public SettleResult settleNano(String reservationId, long actualNano) {
			if (failSettleNano) {
				throw new IllegalStateException("ledger write failed");
			}
			events.add("settleNano:" + reservationId + ":" + actualNano);
			states.put(reservationId, "settled");
			return new SettleResult(reservationId, actualNano, 0);
		}

		@Override
		public void markPendingVerify(String reservationId, String reason) {
			events.add("pending:" + reservationId + ":" + reason);
			states.put(reservationId, "pendingVerify");
		}

		@Override
		public void release(String reservationId, String reason, String operatorId) {
			if (failRelease) {
				throw new IllegalStateException("ledger write failed");
			}
			events.add("release:" + reservationId + ":" + reason);
			states.put(reservationId, "released");
		}

		@Override
		public SettleResult settlePending(String reservationId, long actualNano, String reason, String operatorId) {
			events.add("settlePending:" + reservationId + ":" + actualNano);
			states.put(reservationId, "settled");
			return new SettleResult(reservationId, actualNano, 0);
		}

		@Override
		public void releasePending(String reservationId, String reason, String operatorId) {
			events.add("releasePending:" + reservationId + ":" + reason);
			states.put(reservationId, "released");
		}

		@Override
		public List<Reservation> pendingVerifications(String tenantId) {
			return reservations.values()
				.stream()
				.filter(reservation -> "pendingVerify".equals(states.get(reservation.id())))
				.toList();
		}

		@Override
		public RechargeResult recharge(String tenantId, long amountNano, String voucherNo, String operatorId) {
			throw new UnsupportedOperationException();
		}

		@Override
		public RechargeResult reverse(ReversalCommand command) {
			throw new UnsupportedOperationException();
		}

		@Override
		public Optional<BillingAccount> account(String tenantId) {
			return Optional.empty();
		}

		@Override
		public long reservedNano(String tenantId) {
			return reservations.values()
				.stream()
				.filter(reservation -> "reserved".equals(states.get(reservation.id()))
						|| "pendingVerify".equals(states.get(reservation.id())))
				.mapToLong(Reservation::amountNano)
				.sum();
		}

		@Override
		public void setOverdraft(String tenantId, long overdraftNano) {
		}

		@Override
		public void setProjectSublimit(String tenantId, String projectId, long limitNano) {
		}

		@Override
		public Optional<Long> projectSublimit(String projectId) {
			return Optional.empty();
		}

	}

	private static final class Meter implements BillingMeter {

		boolean overflowExtract;

		@Override
		public Unit unitFor(String kind) {
			return Unit.TOKENS;
		}

		@Override
		public MeteredQuantity estimate(Price frozen, BillingInput input) {
			return new MeteredQuantity(Unit.TOKENS, input.estimatedInputTokens() + input.estimatedOutputTokens(), 1000,
					MeteredQuantity.Quality.ESTIMATED);
		}

		@Override
		public MeteredQuantity extract(Price frozen, UsageEvidence evidence, long auxQuantity, Unit auxUnit) {
			if (overflowExtract) {
				throw new ArithmeticException("billing amount exceeds long range");
			}
			if (!evidence.known()) {
				return MeteredQuantity.unknown(auxUnit);
			}
			long tokens = evidence.inputTokens() + evidence.outputTokens();
			return new MeteredQuantity(auxUnit, tokens, tokens * 1000, MeteredQuantity.Quality.AUTHORITATIVE);
		}

	}

	private static final class Store implements IdempotencyStore {

		private final Map<String, Entry> entries = new LinkedHashMap<>();

		int aborts;

		int completions;

		Entry entry(String scope, String key) {
			return entries.get(key(scope, key));
		}

		@Override
		public BeginResult begin(String scopeKey, String idempotencyKey, String requestDigest, long ttlMs,
				long nowEpochMs) {
			return claim(scopeKey, idempotencyKey, requestDigest, ttlMs, nowEpochMs, null, null);
		}

		@Override
		public BeginResult claim(String scopeKey, String idempotencyKey, String requestDigest, long ttlMs,
				long nowEpochMs, String callId, String requestId) {
			String key = key(scopeKey, idempotencyKey);
			Entry entry = entries.get(key);
			if (entry == null) {
				entry = new Entry(requestDigest, "token-" + (entries.size() + 1));
				entry.callId = callId;
				entry.requestId = requestId;
				entries.put(key, entry);
				return new BeginResult(Status.FRESH, callId, requestId, nowEpochMs + ttlMs, entry.token);
			}
			if (!entry.digest.equals(requestDigest)) {
				return BeginResult.observed(Status.MISMATCH, entry.callId, entry.requestId, entry.expiresAtEpochMs);
			}
			return BeginResult.observed(entry.status, entry.callId, entry.requestId, entry.expiresAtEpochMs);
		}

		@Override
		public void complete(String scopeKey, String idempotencyKey, String requestDigest, String beginToken,
				String billingCallId, String requestId, boolean outcomeKnown, long nowEpochMs) {
			Entry entry = entries.get(key(scopeKey, idempotencyKey));
			if (entry == null || entry.status != Status.FRESH || !entry.digest.equals(requestDigest)
					|| !entry.token.equals(beginToken)) {
				return;
			}
			completions++;
			entry.status = outcomeKnown ? Status.EXISTING_COMPLETED : Status.EXISTING_UNKNOWN;
			entry.outcomeKnown = outcomeKnown;
			if (billingCallId != null) {
				entry.callId = billingCallId;
			}
			entry.requestId = requestId;
		}

		@Override
		public void abort(String scopeKey, String idempotencyKey, String requestDigest, String beginToken) {
			Entry entry = entries.get(key(scopeKey, idempotencyKey));
			if (entry != null && entry.status == Status.FRESH && entry.digest.equals(requestDigest)
					&& entry.token.equals(beginToken)) {
				entries.remove(key(scopeKey, idempotencyKey));
				aborts++;
			}
		}

		@Override
		public int purgeExpired(long nowEpochMs) {
			return 0;
		}

		private static String key(String scope, String key) {
			return scope + "\u0000" + key;
		}

		private static final class Entry {

			final String digest;

			final String token;

			final long expiresAtEpochMs = Long.MAX_VALUE;

			Status status = Status.FRESH;

			String callId;

			String requestId;

			boolean outcomeKnown;

			Entry(String digest, String token) {
				this.digest = digest;
				this.token = token;
			}

		}

	}

}
