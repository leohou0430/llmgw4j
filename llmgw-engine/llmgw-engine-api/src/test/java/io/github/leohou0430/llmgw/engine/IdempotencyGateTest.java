package io.github.leohou0430.llmgw.engine;

import io.github.leohou0430.llmgw.idempotency.IdempotencyStore;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class IdempotencyGateTest {

	private static final String SCOPE = "project-1";

	private static final String KEY = "request-1";

	private static final String DIGEST = "digest-1";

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
			return new BeginResult(Status.FRESH, null, null, nowEpochMs + ttlMs, "token-1");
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
