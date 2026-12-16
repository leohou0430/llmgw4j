package io.github.leohou0430.llmgw.engine;

import io.github.leohou0430.llmgw.core.governance.GatewayDecision;
import io.github.leohou0430.llmgw.core.protocol.ParsedRequest;
import io.github.leohou0430.llmgw.core.protocol.ProtocolKind;
import io.github.leohou0430.llmgw.idempotency.IdempotencyStore;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class IdempotencyGateTest {

	private static final String SCOPE = "project-1";

	private static final String KEY = "request-1";

	private static final String DIGEST = "digest-1";

	private RequestAdmission transcription(FlakyStore store) {
		var parsed = new ParsedRequest("", ProtocolKind.TRANSCRIPTIONS, "audio", false, "", 1, 0, null);
		return RequestAdmission.transcription(GatewayDecision.allow(SCOPE, parsed, null), DIGEST, 4096, true, KEY, "id",
				store, null, null, null, false);
	}

	@Test
	void unknownTranscriptionPrecedesConversionRejectionAndKeepsClaim() {
		var store = new FlakyStore();
		store.status = IdempotencyStore.Status.EXISTING_UNKNOWN;
		assertEquals(409, transcription(store).rejection().status());
		assertEquals(0, store.aborts);
	}

	@Test
	void unsupportedConversionReleasesOnlyFreshClaim() {
		var store = new FlakyStore();
		store.failNext = false;
		assertEquals(400, transcription(store).rejection().status());
		assertEquals(1, store.aborts);
	}

	@Test
	void uncertainAbortFailsClosedWithoutResubmission() {
		var store = new FlakyStore();
		assertEquals(503, transcription(store).rejection().status());
		assertEquals(0, store.aborts);
	}

	@Test
	void fileDenialPrecedesEvenAClaimWithABrokenStore() {
		var result = RequestAdmission.enter(false, null, null, null, KEY, "id", new FlakyStore(), null, null, null,
				false);
		assertEquals(404, result.rejection().status());
	}

	@Test
	void completeCanRetryAfterStoreFailureAndThenClosesOnce() {
		var store = new FlakyStore();

		var gate = IdempotencyGate.enter(store, SCOPE, KEY, DIGEST, "request-id-1");

		assertThrows(IllegalStateException.class, () -> gate.complete(false, "billing-call-1"));
		gate.complete(false, "billing-call-1");
		gate.complete(false, "billing-call-1");

		assertEquals(1, store.completions);
		assertEquals("token-1", store.beginToken);
		assertEquals("billing-call-1", store.billingCallId);
		assertEquals("request-id-1", store.requestId);
		assertEquals(false, store.outcomeKnown);
	}

	@Test
	void abortCanRetryAfterStoreFailureAndThenClosesOnce() {
		var store = new FlakyStore();

		var gate = IdempotencyGate.enter(store, SCOPE, KEY, DIGEST, "request-id-1");

		assertThrows(IllegalStateException.class, gate::abort);
		gate.abort();
		gate.abort();

		assertEquals(1, store.aborts);
		assertEquals("token-1", store.beginToken);
	}

	private static final class FlakyStore implements IdempotencyStore {

		private Status status = Status.FRESH;

		private boolean failNext = true;

		private int completions;

		private int aborts;

		private String beginToken;

		private String billingCallId;

		private String requestId;

		private boolean outcomeKnown;

		@Override
		public BeginResult begin(String scopeKey, String idempotencyKey, String requestDigest, long ttlMs,
				long nowEpochMs) {
			return new BeginResult(status, null, null, nowEpochMs + ttlMs, "token-1");
		}

		@Override
		public void complete(String scopeKey, String idempotencyKey, String requestDigest, String beginToken,
				String billingCallId, String requestId, boolean outcomeKnown, long nowEpochMs) {
			failIfNeeded();
			completions++;
			this.beginToken = beginToken;
			this.billingCallId = billingCallId;
			this.requestId = requestId;
			this.outcomeKnown = outcomeKnown;
		}

		@Override
		public void abort(String scopeKey, String idempotencyKey, String requestDigest, String beginToken) {
			failIfNeeded();
			aborts++;
			this.beginToken = beginToken;
		}

		@Override
		public int purgeExpired(long nowEpochMs) {
			return 0;
		}

		private void failIfNeeded() {
			if (failNext) {
				failNext = false;
				throw new IllegalStateException("store write failed");
			}
		}

	}

}
