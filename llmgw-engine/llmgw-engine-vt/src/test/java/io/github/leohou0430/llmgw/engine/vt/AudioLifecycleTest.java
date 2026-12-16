package io.github.leohou0430.llmgw.engine.vt;

import io.github.leohou0430.llmgw.billing.BillingAccount;
import io.github.leohou0430.llmgw.billing.BillingInput;
import io.github.leohou0430.llmgw.billing.BillingLedger;
import io.github.leohou0430.llmgw.billing.BillingMeter;
import io.github.leohou0430.llmgw.billing.MeteredQuantity;
import io.github.leohou0430.llmgw.billing.MissingPriceException;
import io.github.leohou0430.llmgw.billing.Price;
import io.github.leohou0430.llmgw.billing.PriceBook;
import io.github.leohou0430.llmgw.billing.ReversalCommand;
import io.github.leohou0430.llmgw.billing.StrictBoundRequiredException;
import io.github.leohou0430.llmgw.billing.Unit;
import io.github.leohou0430.llmgw.billing.UsageEvidence;
import io.github.leohou0430.llmgw.conversion.CapabilityException;
import io.github.leohou0430.llmgw.conversion.ConversionService;
import io.github.leohou0430.llmgw.conversion.DegradationGrant;
import io.github.leohou0430.llmgw.conversion.PreparedConversion;
import io.github.leohou0430.llmgw.core.config.GatewayProperties;
import io.github.leohou0430.llmgw.core.governance.GatewayContext;
import io.github.leohou0430.llmgw.core.governance.GatewayDecision;
import io.github.leohou0430.llmgw.core.governance.GovernanceChain;
import io.github.leohou0430.llmgw.core.protocol.ParsedRequest;
import io.github.leohou0430.llmgw.core.protocol.ProtocolKind;
import io.github.leohou0430.llmgw.core.routing.InMemoryTaskRouteSticky;
import io.github.leohou0430.llmgw.core.routing.Route;
import io.github.leohou0430.llmgw.core.routing.Router;
import io.github.leohou0430.llmgw.core.upstream.ByteStream;
import io.github.leohou0430.llmgw.core.upstream.CircuitBreaker;
import io.github.leohou0430.llmgw.core.upstream.ChunkSink;
import io.github.leohou0430.llmgw.core.upstream.HeaderListener;
import io.github.leohou0430.llmgw.core.upstream.HeaderPolicy;
import io.github.leohou0430.llmgw.core.upstream.UpstreamMethod;
import io.github.leohou0430.llmgw.core.upstream.UpstreamRequest;
import io.github.leohou0430.llmgw.core.upstream.UpstreamStatusException;
import io.github.leohou0430.llmgw.core.upstream.UpstreamTimeoutException;
import io.github.leohou0430.llmgw.engine.BillableCall;
import io.github.leohou0430.llmgw.engine.EngineHeaders;
import io.github.leohou0430.llmgw.engine.IdempotencyGate;
import io.github.leohou0430.llmgw.idempotency.IdempotencyStore;
import io.github.leohou0430.llmgw.provider.UpstreamProvider;
import io.github.leohou0430.llmgw.recording.RecordedEvent;
import io.github.leohou0430.llmgw.recording.RecordingEntry;
import io.github.leohou0430.llmgw.recording.RecordingHandle;
import io.github.leohou0430.llmgw.recording.RecordingOutcome;
import io.github.leohou0430.llmgw.recording.RecordingOwner;
import io.github.leohou0430.llmgw.recording.RecordingStart;
import io.github.leohou0430.llmgw.recording.RecordingStore;
import jakarta.servlet.ReadListener;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.ServletOutputStream;
import jakarta.servlet.WriteListener;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.lang.reflect.Proxy;
import java.net.ConnectException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.Flow;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Audio data-plane lifecycle against controlled providers and recording ledgers. The
 * provider consumes every upstream request body, so multipart assertions exercise the
 * real scanner/spool/replay path rather than inspecting controller internals.
 */
class AudioLifecycleTest {

	private static final String MODEL = "audio-model";

	private static final String TARGET_MODEL = "upstream-audio";

	private static final String TENANT = "tenant";

	private static final String PROJECT = "project";

	private static final String BOUNDARY = "----llmgwAudioBoundary7ma4d9";

	private static final String SPEECH_BODY = "{\"model\":\"audio-model\",\"input\":\"hello audio\","
			+ "\"voice\":\"alloy\",\"response_format\":\"mp3\"}";

	private static final String OTHER_SPEECH_BODY = "{\"model\":\"audio-model\",\"input\":\"different audio\","
			+ "\"voice\":\"alloy\",\"response_format\":\"mp3\"}";

	private static final String CHAT_STREAM_BODY = "{\"model\":\"" + MODEL
			+ "\",\"stream\":true,\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}";

	private static final String CHAT_BODY = "{\"model\":\"" + MODEL
			+ "\",\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}";

	@Test
	void speechReturnsByteFaithfulAudioMpegAndNeverUsesTheJsonCache() throws Exception {
		byte[] audio = binaryAudio();
		try (var fixture = new Fixture()) {
			fixture.chain.cacheHit = Optional.of("cached-json-must-not-be-served");
			fixture.provider.nonStreamBody = new String(audio, StandardCharsets.ISO_8859_1);

			Response response = fixture.speech(SPEECH_BODY, Map.of());

			assertEquals(200, response.status[0]);
			assertEquals("audio/mpeg", response.contentType);
			assertArrayEquals(audio, response.body.toByteArray(), "all 0x00..0xff bytes must survive unchanged");
			assertEquals(1, fixture.provider.requests.size());
			assertEquals(0, fixture.chain.cacheLookups, "speech must bypass the JSON response cache");
			assertTrue(fixture.chain.cached.isEmpty());
			assertEquals("/audio/speech", fixture.provider.requests.get(0).path());
			assertTrue(fixture.provider.requests.get(0).rawJson().contains("\"model\":\"upstream-audio\""));
		}
	}

	@Test
	void speechSuccessWithoutBillingCompletesTheIdempotencyClaim() throws Exception {
		try (var fixture = new Fixture()) {
			fixture.provider.nonStreamBody = new String(binaryAudio(), StandardCharsets.ISO_8859_1);

			Response response = fixture.speech(SPEECH_BODY, Map.of("Idempotency-Key", "speech-without-billing"));

			assertEquals(200, response.status[0]);
			assertEquals(IdempotencyStore.Status.EXISTING_COMPLETED,
					fixture.idem.status(PROJECT, "speech-without-billing"));
		}
	}

	@Test
	void transcriptionSuccessWithoutBillingCompletesTheIdempotencyClaim() throws Exception {
		try (var fixture = new Fixture()) {
			Response response = fixture.transcription(multipart(audioBytes(1024, 31), "billing disabled"),
					Map.of("Idempotency-Key", "transcription-without-billing"));

			assertEquals(200, response.status[0]);
			assertEquals(IdempotencyStore.Status.EXISTING_COMPLETED,
					fixture.idem.status(PROJECT, "transcription-without-billing"));
		}
	}

	@Test
	void transcriptionUnknownFailureWithoutBillingKeepsTheIdempotencyClaimUnknown() throws Exception {
		try (var fixture = new Fixture()) {
			fixture.provider.rawFailure = new RuntimeException("connection lost after submit");

			Response response = fixture.transcription(multipart(audioBytes(1024, 37), "unknown failure"),
					Map.of("Idempotency-Key", "transcription-unknown-without-billing"));

			assertEquals(502, response.status[0]);
			assertEquals(IdempotencyStore.Status.EXISTING_UNKNOWN,
					fixture.idem.status(PROJECT, "transcription-unknown-without-billing"));
		}
	}

	@Test
	void speechRepeatedIdempotencyKeyReturns409WithoutASecondCallOrReservation() throws Exception {
		try (var fixture = new Fixture().enableBilling()) {
			fixture.provider.nonStreamBody = new String(binaryAudio(), StandardCharsets.ISO_8859_1);
			Map<String, String> headers = Map.of("Idempotency-Key", "speech-key");

			Response first = fixture.speech(SPEECH_BODY, headers);
			assertEquals(200, first.status[0], first.text());
			String billingCallId = fixture.ledger.reservations.get(0).id();
			assertPending(fixture.ledger, billingCallId);

			Response repeated = fixture.speech(SPEECH_BODY, headers);

			assertEquals(409, repeated.status[0]);
			assertTrue(repeated.text().contains("idempotent_request_exists"));
			assertTrue(repeated.text().contains("state=EXISTING_UNKNOWN"));
			assertTrue(repeated.text().contains("call=" + billingCallId));
			assertEquals(1, fixture.provider.requests.size(), "a duplicate must not reach the provider again");
			assertEquals(1, fixture.ledger.reserveCalls.size(), "a duplicate must not reserve funds again");
			assertEquals(List.of(IdempotencyStore.Status.FRESH, IdempotencyStore.Status.EXISTING_UNKNOWN),
					fixture.idem.begins);
		}
	}

	@Test
	void speechDifferentDigestsUnderDifferentKeysAreAccepted() throws Exception {
		try (var fixture = new Fixture()) {
			fixture.provider.nonStreamBody = new String(binaryAudio(), StandardCharsets.ISO_8859_1);

			Response first = fixture.speech(SPEECH_BODY, Map.of("Idempotency-Key", "speech-a"));
			Response second = fixture.speech(OTHER_SPEECH_BODY, Map.of("Idempotency-Key", "speech-b"));

			assertEquals(200, first.status[0]);
			assertEquals(200, second.status[0]);
			assertEquals(2, fixture.provider.requests.size());
			assertEquals(List.of(IdempotencyStore.Status.FRESH, IdempotencyStore.Status.FRESH), fixture.idem.begins);
			assertFalse(fixture.idem.digests.get(0).equals(fixture.idem.digests.get(1)));
		}
	}

	@Test
	void speechSameKeyWithADifferentDigestIsA409Mismatch() throws Exception {
		try (var fixture = new Fixture()) {
			fixture.provider.nonStreamBody = new String(binaryAudio(), StandardCharsets.ISO_8859_1);
			Map<String, String> headers = Map.of("Idempotency-Key", "speech-key");

			assertEquals(200, fixture.speech(SPEECH_BODY, headers).status[0]);
			Response mismatch = fixture.speech(OTHER_SPEECH_BODY, headers);

			assertEquals(409, mismatch.status[0]);
			assertTrue(mismatch.text().contains("state=MISMATCH"));
			assertEquals(1, fixture.provider.requests.size());
		}
	}

	@Test
	void speechMissingPriceAbortsTheClaimSoTheSameKeyCanRetry() throws Exception {
		try (var fixture = new Fixture().enableBilling()) {
			fixture.prices.current = unpricedPrice();
			Map<String, String> headers = Map.of("Idempotency-Key", "speech-retry");

			Response rejected = fixture.speech(SPEECH_BODY, headers);

			assertEquals(402, rejected.status[0]);
			assertTrue(rejected.text().contains("no customer price"));
			assertTrue(fixture.provider.requests.isEmpty());
			assertEquals(0, fixture.ledger.reserveCalls.size());
			assertNull(fixture.idem.status(PROJECT, "speech-retry"), "the rejected claim must be aborted");

			fixture.prices.current = pricedPrice();
			Response retry = fixture.speech(SPEECH_BODY, headers);

			assertEquals(200, retry.status[0], retry.text());
			assertEquals(1, fixture.provider.requests.size());
			assertEquals(1, fixture.ledger.reserveCalls.size());
			assertEquals(List.of(IdempotencyStore.Status.FRESH, IdempotencyStore.Status.FRESH), fixture.idem.begins);
		}
	}

	@Test
	void transcriptionRepeatedSpoolReturns409WithoutASecondCallOrReservation() throws Exception {
		try (var fixture = new Fixture().enableBilling()) {
			byte[] spool = multipart(audioBytes(32_001, 1), "recognize this");
			Map<String, String> headers = Map.of("Idempotency-Key", "transcription-key");

			Response first = fixture.transcription(spool, headers);

			assertEquals(200, first.status[0]);
			String billingCallId = fixture.ledger.reservations.get(0).id();
			assertPending(fixture.ledger, billingCallId);
			assertArrayEquals(spool, fixture.provider.forwardedBodies.get(0), "the spool must replay byte-for-byte");
			String expectedDigest = transcriptionDigest(spool);
			assertEquals(expectedDigest, fixture.idem.digests.get(0), "the digest must cover the complete spool");

			Response repeated = fixture.transcription(spool, headers);

			assertEquals(409, repeated.status[0]);
			assertTrue(repeated.text().contains("state=EXISTING_UNKNOWN"));
			assertTrue(repeated.text().contains("call=" + billingCallId));
			assertEquals(1, fixture.provider.requests.size());
			assertEquals(1, fixture.provider.forwardedBodies.size());
			assertEquals(1, fixture.ledger.reserveCalls.size());
			assertEquals(expectedDigest, fixture.idem.digests.get(1));
			assertEquals(List.of(IdempotencyStore.Status.FRESH, IdempotencyStore.Status.EXISTING_UNKNOWN),
					fixture.idem.begins);
		}
	}

	@Test
	void transcriptionSameKeyWithDifferentAudioIsMismatchNotDuplicate() throws Exception {
		try (var fixture = new Fixture().enableBilling()) {
			Map<String, String> headers = Map.of("Idempotency-Key", "transcription-key");
			byte[] firstAudio = audioBytes(32_001, 1);
			byte[] differentAudio = audioBytes(32_001, 2);

			assertEquals(200, fixture.transcription(multipart(firstAudio, "same prompt"), headers).status[0]);
			Response mismatch = fixture.transcription(multipart(differentAudio, "same prompt"), headers);

			assertEquals(409, mismatch.status[0]);
			assertTrue(mismatch.text().contains("state=MISMATCH"),
					"different audio under the same key is a conflict, not an idempotent replay");
			assertEquals(1, fixture.provider.requests.size());
			assertEquals(1, fixture.ledger.reserveCalls.size());
			assertFalse(fixture.idem.digests.get(0).equals(fixture.idem.digests.get(1)));
		}
	}

	@Test
	void transcriptionDigestCoversMetadataAsWellAsTheFile() throws Exception {
		try (var fixture = new Fixture()) {
			Map<String, String> headers = Map.of("Idempotency-Key", "transcription-key");
			byte[] audio = audioBytes(1024, 3);

			assertEquals(200, fixture.transcription(multipart(audio, "first prompt"), headers).status[0]);
			Response mismatch = fixture.transcription(multipart(audio, "changed prompt"), headers);

			assertEquals(409, mismatch.status[0]);
			assertTrue(mismatch.text().contains("state=MISMATCH"),
					"identical file bytes with a different spool must not be treated as the same request");
			assertEquals(1, fixture.provider.requests.size());
		}
	}

	@Test
	void transcriptionMissingPriceIsPreUpstreamAndTheClaimCanBeReused() throws Exception {
		try (var fixture = new Fixture().enableBilling()) {
			fixture.prices.current = unpricedPrice();
			byte[] spool = multipart(audioBytes(1024, 4), "retry after pricing");
			Map<String, String> headers = Map.of("Idempotency-Key", "transcription-retry");

			Response rejected = fixture.transcription(spool, headers);

			assertEquals(402, rejected.status[0]);
			assertTrue(rejected.text().contains("no customer price"));
			assertTrue(fixture.provider.requests.isEmpty());
			assertEquals(0, fixture.ledger.reserveCalls.size());
			assertNull(fixture.idem.status(PROJECT, "transcription-retry"));

			fixture.prices.current = pricedPrice();
			Response retry = fixture.transcription(spool, headers);

			assertEquals(200, retry.status[0]);
			assertEquals(1, fixture.provider.requests.size());
			assertEquals(1, fixture.ledger.reserveCalls.size());
			assertEquals(List.of(IdempotencyStore.Status.FRESH, IdempotencyStore.Status.FRESH), fixture.idem.begins);
		}
	}

	@Test
	void transcriptionStrictBudgetWithoutADurationBoundIsPreUpstreamAndReusable() throws Exception {
		try (var fixture = new Fixture().enableBilling()) {
			fixture.properties.getBilling().setStrictBudget(true);
			byte[] spool = multipart(audioBytes(1024, 5), "strict retry");
			Map<String, String> headers = Map.of("Idempotency-Key", "transcription-strict");

			Response rejected = fixture.transcription(spool, headers);

			assertEquals(400, rejected.status[0]);
			assertTrue(rejected.text().contains("strict_budget_requires_duration_bound"));
			assertTrue(fixture.provider.requests.isEmpty());
			assertEquals(0, fixture.ledger.reserveCalls.size());
			assertNull(fixture.idem.status(PROJECT, "transcription-strict"));

			fixture.properties.getBilling().setStrictBudget(false);
			Response retry = fixture.transcription(spool, headers);

			assertEquals(200, retry.status[0]);
			assertEquals(1, fixture.provider.requests.size());
			assertEquals(List.of(IdempotencyStore.Status.FRESH, IdempotencyStore.Status.FRESH), fixture.idem.begins);
		}
	}

	@Test
	void transcriptionInsufficientFundsIsPreUpstreamAndTheClaimCanBeReused() throws Exception {
		try (var fixture = new Fixture().enableBilling()) {
			fixture.ledger.deny = true;
			byte[] spool = multipart(audioBytes(1024, 6), "funded retry");
			Map<String, String> headers = Map.of("Idempotency-Key", "transcription-funds");

			Response rejected = fixture.transcription(spool, headers);

			assertEquals(402, rejected.status[0]);
			assertTrue(rejected.text().contains("billing-insufficient-funds"));
			assertTrue(fixture.provider.requests.isEmpty());
			assertEquals(1, fixture.ledger.reserveCalls.size(), "the amount check runs before any upstream call");
			assertTrue(fixture.ledger.reservations.isEmpty());
			assertNull(fixture.idem.status(PROJECT, "transcription-funds"));

			fixture.ledger.deny = false;
			Response retry = fixture.transcription(spool, headers);

			assertEquals(200, retry.status[0]);
			assertEquals(1, fixture.provider.requests.size());
			assertEquals(2, fixture.ledger.reserveCalls.size());
			assertEquals(List.of(IdempotencyStore.Status.FRESH, IdempotencyStore.Status.FRESH), fixture.idem.begins);
		}
	}

	@Test
	void admissionArithmeticFailureAbortsClaimBeforeUpstreamAndAllowsCorrectedRetry() throws Exception {
		try (var fixture = new Fixture().enableBilling()) {
			fixture.prices.current = tokenPrice();
			fixture.meter.overflowEstimate = true;
			String body = "{\"model\":\"" + MODEL
					+ "\",\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}],\"max_tokens\":" + Long.MAX_VALUE + "}";

			Response rejected = fixture.chat(body, Map.of("Idempotency-Key", "admission-overflow"), new Response());

			assertEquals(400, rejected.status[0]);
			assertTrue(rejected.text().contains("billing_amount_out_of_range"));
			assertTrue(fixture.provider.requests.isEmpty());
			assertTrue(fixture.ledger.reserveCalls.isEmpty());
			assertNull(fixture.idem.status(PROJECT, "admission-overflow"));

			fixture.meter.overflowEstimate = false;
			String corrected = body.replace("\"max_tokens\":" + Long.MAX_VALUE, "\"max_tokens\":16");
			Response retried = fixture.chat(corrected, Map.of("Idempotency-Key", "admission-overflow"), new Response());
			assertEquals(200, retried.status[0], retried.text());
			assertEquals(1, fixture.provider.requests.size());
		}
	}

	@Test
	void transcriptionAdmissionArithmeticFailureAbortsClaimBeforeUpstreamAndAllowsRetry() throws Exception {
		try (var fixture = new Fixture().enableBilling()) {
			fixture.meter.overflowEstimate = true;
			byte[] spool = multipart(audioBytes(1024, 9), "admission overflow");
			Map<String, String> headers = Map.of("Idempotency-Key", "transcription-admission-overflow");

			Response rejected = fixture.transcription(spool, headers);

			assertEquals(400, rejected.status[0]);
			assertTrue(rejected.text().contains("billing_amount_out_of_range"));
			assertTrue(fixture.provider.requests.isEmpty());
			assertTrue(fixture.ledger.reserveCalls.isEmpty());
			assertNull(fixture.idem.status(PROJECT, "transcription-admission-overflow"));

			fixture.meter.overflowEstimate = false;
			Response retried = fixture.transcription(spool, headers);
			assertEquals(200, retried.status[0], retried.text());
			assertEquals(1, fixture.provider.requests.size());
		}
	}

	@Test
	void settlementArithmeticFailureKeepsKnownUsageOutOfPendingVerify() throws Exception {
		try (var fixture = new Fixture().enableBilling()) {
			fixture.prices.current = tokenPrice();
			fixture.meter.overflowExtract = true;
			fixture.provider.nonStreamBody = "{\"usage\":{\"prompt_tokens\":3,\"completion_tokens\":2}}";
			String body = "{\"model\":\"" + MODEL
					+ "\",\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}],\"max_tokens\":16}";

			Response response = fixture.chat(body, Map.of("Idempotency-Key", "settlement-overflow"), new Response());

			assertEquals(502, response.status[0]);
			assertEquals(1, fixture.provider.requests.size());
			String reservationId = fixture.ledger.reservations.getFirst().id();
			assertEquals("reserved", fixture.ledger.states.get(reservationId));
			assertTrue(fixture.ledger.events.stream().noneMatch(event -> event.startsWith("pending:")));
			assertTrue(fixture.ledger.events.stream().noneMatch(event -> event.startsWith("release:")));
			assertTrue(fixture.ledger.events.stream().noneMatch(event -> event.startsWith("settle:")));
			assertTrue(fixture.ledger.events.stream().noneMatch(event -> event.startsWith("settleNano:")));
			assertEquals(IdempotencyStore.Status.EXISTING_UNKNOWN, fixture.idem.status(PROJECT, "settlement-overflow"));
		}
	}

	@Test
	void transcriptionSuccessWithoutDurationEvidencePendsInsteadOfZeroSettling() throws Exception {
		try (var fixture = new Fixture().enableBilling()) {
			byte[] audio = audioBytes(32_001, 7);
			byte[] spool = multipart(audio, "successful transcription");

			Response response = fixture.transcription(spool, Map.of("Idempotency-Key", "transcription-success"));

			assertEquals(200, response.status[0]);
			assertEquals("{\"text\":\"recognized\"}", response.text());
			assertEquals(1, fixture.provider.requests.size());
			UpstreamRequest sent = fixture.provider.requests.get(0);
			assertEquals("/audio/transcriptions", sent.path());
			assertEquals(UpstreamMethod.POST, sent.method());
			assertEquals(spool.length, sent.bodyLength());
			assertEquals("multipart/form-data; boundary=" + BOUNDARY, sent.passHeaders().get("Content-Type"));
			assertArrayEquals(spool, fixture.provider.forwardedBodies.get(0));

			BillingInput admitted = fixture.meter.estimates.get(0);
			assertEquals("transcriptions", admitted.kind());
			assertEquals(0, admitted.units(), "unknown actual duration must not be invented");
			assertEquals(audio.length, admitted.bytes(), "the reservation uses file bytes, not JSON length");
			assertEquals(2_000_000L, fixture.ledger.reserveCalls.get(0).estimateNano(),
					"32,001 file bytes estimate two seconds at the frozen price");
			AudioMeter.Extraction extraction = fixture.meter.extractions.get(0);
			assertFalse(extraction.evidence.known());
			assertEquals(0, extraction.auxQuantity);
			assertEquals(Unit.SECONDS, extraction.auxUnit);

			String billingCallId = fixture.ledger.reservations.get(0).id();
			assertPending(fixture.ledger, billingCallId);
			assertEquals(IdempotencyStore.Status.EXISTING_UNKNOWN,
					fixture.idem.status(PROJECT, "transcription-success"));
			assertEquals(billingCallId, fixture.idem.billingCallId(PROJECT, "transcription-success"));
		}
	}

	@Test
	void transcriptionSubmittedUpstreamFailurePendsAndCannotBeRetried() throws Exception {
		try (var fixture = new Fixture().enableBilling()) {
			fixture.provider.rawFailure = new IllegalStateException("upstream connection closed");
			byte[] spool = multipart(audioBytes(1024, 8), "failure path");
			Map<String, String> headers = Map.of("Idempotency-Key", "transcription-failure");

			Response failed = fixture.transcription(spool, headers);

			assertEquals(502, failed.status[0]);
			assertEquals(1, fixture.provider.requests.size());
			assertArrayEquals(spool, fixture.provider.forwardedBodies.get(0));
			String billingCallId = fixture.ledger.reservations.get(0).id();
			assertPending(fixture.ledger, billingCallId);
			assertTrue(fixture.ledger.events.stream()
				.filter(e -> e.startsWith("pending:"))
				.anyMatch(e -> e.contains("transcription upstream outcome unknown")));

			Response repeated = fixture.transcription(spool, headers);

			assertEquals(409, repeated.status[0]);
			assertTrue(repeated.text().contains("state=EXISTING_UNKNOWN"));
			assertEquals(1, fixture.provider.requests.size(), "an unknown submitted outcome must never auto-replay");
			assertEquals(1, fixture.ledger.reserveCalls.size());
		}
	}

	@Test
	void transcriptionCircuitOpenReleasesTheUnsubmittedReservation() throws Exception {
		CircuitBreaker open = new CircuitBreaker() {
			public boolean allow(Route route) {
				return false;
			}

			public void recordSuccess(Route route) {
			}

			public void recordFailure(Route route) {
			}
		};
		try (var fixture = new Fixture(null, open).enableBilling()) {
			Response response = fixture.transcription(multipart(audioBytes(1024, 9), "circuit open"),
					Map.of("Idempotency-Key", "transcription-open"));

			assertEquals(502, response.status[0]);
			assertTrue(fixture.provider.requests.isEmpty(), "an open circuit must fail before provider contact");
			assertEquals(1, fixture.ledger.reservations.size());
			String billingCallId = fixture.ledger.reservations.get(0).id();
			assertEquals("released", fixture.ledger.states.get(billingCallId));
			assertTrue(fixture.ledger.events.contains("release:circuit open before upstream"));
			assertFalse(fixture.ledger.events.stream().anyMatch(e -> e.startsWith("pending:")));
			assertEquals(IdempotencyStore.Status.EXISTING_COMPLETED,
					fixture.idem.status(PROJECT, "transcription-open"));
		}
	}

	@Test
	void transcriptionConversionRouteFailsClosedBeforeUpstreamAndTheClaimCanBeReused() throws Exception {
		var conversion = new AppliesConversion();
		try (var fixture = new Fixture(conversion).enableBilling()) {
			byte[] spool = multipart(audioBytes(1024, 10), "conversion retry");
			Map<String, String> headers = Map.of("Idempotency-Key", "transcription-conversion");

			Response rejected = fixture.transcription(spool, headers);

			assertEquals(400, rejected.status[0]);
			assertTrue(rejected.text().contains("multipart protocol conversion is unavailable"));
			assertTrue(fixture.provider.requests.isEmpty());
			assertEquals(0, conversion.prepareCalls.get(), "multipart conversion must be rejected, not prepared");
			assertEquals(0, fixture.ledger.reserveCalls.size());
			assertNull(fixture.idem.status(PROJECT, "transcription-conversion"));

			conversion.applies = false;
			Response retry = fixture.transcription(spool, headers);

			assertEquals(200, retry.status[0]);
			assertEquals(1, fixture.provider.requests.size());
			assertEquals(List.of(IdempotencyStore.Status.FRESH, IdempotencyStore.Status.FRESH), fixture.idem.begins);
		}
	}

	@Test
	void headerPolicyFailureAfterAdmissionReleasesReservationClaimAndRecording() throws Exception {
		HeaderPolicy failingHeaders = new HeaderPolicy() {
			public Map<String, String> toUpstream(ProtocolKind kind, Map<String, String> values) {
				throw new IllegalStateException("header policy unavailable");
			}

			public List<String> toClient(Map<String, List<String>> values) {
				return List.of();
			}
		};
		try (var fixture = new Fixture(null, failingHeaders).enableBilling()) {
			var recording = new RecordingStoreStub();
			fixture.controller.recordingStore(recording);

			Response response = fixture.speech(SPEECH_BODY, Map.of("Idempotency-Key", "header-failure"));

			assertEquals(502, response.status[0]);
			assertTrue(fixture.provider.requests.isEmpty());
			assertEquals(1, fixture.ledger.reserveCalls.size());
			assertTrue(fixture.ledger.events.stream().anyMatch(event -> event.startsWith("release:")));
			assertNull(fixture.idem.status(PROJECT, "header-failure"));
			assertEquals(List.of(RecordingOutcome.INCOMPLETE), recording.outcomes);
		}
	}

	@Test
	void ledgerReleaseFailureStillClosesRecordingAndFinishesPipeline() throws Exception {
		HeaderPolicy failingHeaders = new HeaderPolicy() {
			public Map<String, String> toUpstream(ProtocolKind kind, Map<String, String> values) {
				throw new IllegalStateException("header policy unavailable");
			}

			public List<String> toClient(Map<String, List<String>> values) {
				return List.of();
			}
		};
		try (var fixture = new Fixture(null, failingHeaders).enableBilling()) {
			fixture.ledger.failRelease = true;
			var recording = new RecordingStoreStub();
			fixture.controller.recordingStore(recording);

			assertThrows(IllegalStateException.class,
					() -> fixture.speech(SPEECH_BODY, Map.of("Idempotency-Key", "release-failure")));
			assertEquals(List.of(RecordingOutcome.INCOMPLETE), recording.outcomes);
			assertEquals(List.of(false), fixture.chain.finished);
			assertEquals(IdempotencyStore.Status.EXISTING_UNKNOWN, fixture.idem.status(PROJECT, "release-failure"));
			assertTrue(fixture.provider.requests.isEmpty());
		}
	}

	@Test
	void cacheHitReleaseFailureKeepsReservationUnknownAndClosesRecording() throws Exception {
		try (var fixture = new Fixture().enableBilling()) {
			fixture.prices.current = tokenPrice();
			fixture.ledger.failRelease = true;
			fixture.chain.cacheHit = Optional
				.of("{\"choices\":[{\"message\":{\"role\":\"assistant\",\"content\":\"cached\"}}],\"id\":\"cached-1\"}");
			var recording = new RecordingStoreStub();
			fixture.controller.recordingStore(recording);

			assertThrows(BillableCall.PersistenceException.class,
					() -> fixture.chat(CHAT_BODY, Map.of("Idempotency-Key", "cache-release-failure"), new Response()));

			String billingCallId = fixture.ledger.reservations.getFirst().id();
			assertEquals("reserved", fixture.ledger.states.get(billingCallId));
			assertEquals(IdempotencyStore.Status.EXISTING_UNKNOWN,
					fixture.idem.status(PROJECT, "cache-release-failure"));
			assertEquals(List.of(RecordingOutcome.INCOMPLETE), recording.outcomes);
			assertEquals(List.of(false), fixture.chain.finished);
			assertTrue(fixture.provider.requests.isEmpty());
		}
	}

	@Test
	void knownUsageSettlementRetriesTheSameEvidenceAfterALedgerFailure() throws Exception {
		try (var fixture = new Fixture().enableBilling()) {
			fixture.prices.current = tokenPrice();
			fixture.ledger.failSettleOnce = true;
			fixture.provider.nonStreamBody = "{\"choices\":[{\"message\":{\"content\":\"hi\"}}],"
					+ "\"usage\":{\"prompt_tokens\":3,\"completion_tokens\":2}}";

			Response response = fixture.chat(CHAT_BODY, Map.of("Idempotency-Key", "settle-retry"), new Response());

			assertEquals(200, response.status[0], response.text());
			String billingCallId = fixture.ledger.reservations.getFirst().id();
			assertEquals("settled", fixture.ledger.states.get(billingCallId));
			assertEquals(1, fixture.ledger.events.stream().filter(event -> event.startsWith("settleNano:")).count());
			assertFalse(fixture.ledger.events.stream().anyMatch(event -> event.startsWith("pending:")));
			assertEquals(IdempotencyStore.Status.EXISTING_COMPLETED, fixture.idem.status(PROJECT, "settle-retry"));
		}
	}

	@Test
	void permanentCompletionSettlementFailureKeepsReservationAndReturns502() throws Exception {
		try (var fixture = new Fixture().enableBilling()) {
			fixture.prices.current = tokenPrice();
			fixture.ledger.failSettlement = true;
			fixture.provider.nonStreamBody = "{\"choices\":[{\"message\":{\"content\":\"hi\"}}],"
					+ "\"usage\":{\"prompt_tokens\":3,\"completion_tokens\":2}}";
			var recording = new RecordingStoreStub();
			fixture.controller.recordingStore(recording);

			Response response = fixture.chat(CHAT_BODY,
					Map.of("Idempotency-Key", "completion-permanent-settlement-failure"), new Response());

			assertEquals(502, response.status[0]);
			assertEquals(1, fixture.provider.requests.size());
			String billingCallId = fixture.ledger.reservations.getFirst().id();
			assertEquals("reserved", fixture.ledger.states.get(billingCallId));
			assertTrue(fixture.ledger.events.stream().noneMatch(event -> event.startsWith("pending:")));
			assertTrue(fixture.ledger.events.stream().noneMatch(event -> event.startsWith("release:")));
			assertEquals(IdempotencyStore.Status.EXISTING_UNKNOWN,
					fixture.idem.status(PROJECT, "completion-permanent-settlement-failure"));
			assertEquals(List.of(RecordingOutcome.INCOMPLETE), recording.outcomes);
			assertEquals(List.of(false), fixture.chain.finished);
		}
	}

	@Test
	void streamDoneWriteRecordsCompleteAndSettlesKnownUsage() throws Exception {
		try (var fixture = new Fixture().enableBilling()) {
			fixture.prices.current = tokenPrice();
			var recording = new RecordingStoreStub();
			fixture.controller.recordingStore(recording);
			fixture.provider.streamLines = List.of("data: {\"choices\":[{\"delta\":{\"content\":\"hi\"}}],"
					+ "\"usage\":{\"prompt_tokens\":3,\"completion_tokens\":2}}\n\n", "data: [DONE]\n\n");

			Response response = fixture.chat(CHAT_STREAM_BODY, Map.of("Idempotency-Key", "stream-done"),
					new Response());

			assertEquals(200, response.status[0]);
			assertTrue(response.text().contains("data: [DONE]"));
			assertEquals(1, fixture.provider.requests.size());
			String billingCallId = fixture.ledger.reservations.getFirst().id();
			assertEquals("settled", fixture.ledger.states.get(billingCallId));
			assertEquals(List.of("settleNano:1000"),
					fixture.ledger.events.stream().filter(event -> event.startsWith("settleNano:")).toList());
			assertEquals(IdempotencyStore.Status.EXISTING_COMPLETED, fixture.idem.status(PROJECT, "stream-done"));
			assertEquals(List.of(RecordingOutcome.COMPLETE), recording.outcomes);
			assertEquals(List.of(true), fixture.chain.finished);
		}
	}

	@Test
	void streamSettlementArithmeticFailureKeepsReservationAndCompletesIdempotencyAndRecording() throws Exception {
		try (var fixture = new Fixture().enableBilling()) {
			fixture.prices.current = tokenPrice();
			fixture.meter.overflowExtract = true;
			var recording = new RecordingStoreStub();
			fixture.controller.recordingStore(recording);
			fixture.provider.streamLines = List.of("data: {\"choices\":[{\"delta\":{\"content\":\"hi\"}}],"
					+ "\"usage\":{\"prompt_tokens\":3,\"completion_tokens\":2}}\n\n", "data: [DONE]\n\n");

			Response response = fixture.chat(CHAT_STREAM_BODY,
					Map.of("Idempotency-Key", "stream-settlement-arithmetic-failure"), new Response());

			assertEquals(200, response.status[0]);
			assertTrue(response.text().contains("data: [DONE]"));
			String billingCallId = fixture.ledger.reservations.getFirst().id();
			assertEquals("reserved", fixture.ledger.states.get(billingCallId));
			assertTrue(fixture.ledger.events.stream().noneMatch(event -> event.startsWith("pending:")));
			assertTrue(fixture.ledger.events.stream().noneMatch(event -> event.startsWith("release:")));
			assertTrue(fixture.ledger.events.stream().noneMatch(event -> event.startsWith("settleNano:")));
			assertEquals(IdempotencyStore.Status.EXISTING_UNKNOWN,
					fixture.idem.status(PROJECT, "stream-settlement-arithmetic-failure"));
			assertEquals(List.of(RecordingOutcome.COMPLETE), recording.outcomes);
			assertEquals(List.of(true), fixture.chain.finished);
		}
	}

	@Test
	void completionSuccessWithoutBillingOrUsageCompletesTheIdempotencyClaim() throws Exception {
		try (var fixture = new Fixture()) {
			Response response = fixture.chat(CHAT_BODY, Map.of("Idempotency-Key", "complete-without-billing"),
					new Response());

			assertEquals(200, response.status[0]);
			assertEquals(IdempotencyStore.Status.EXISTING_COMPLETED,
					fixture.idem.status(PROJECT, "complete-without-billing"));
		}
	}

	@Test
	void completionTimeoutWithoutBillingKeepsTheIdempotencyClaimUnknown() throws Exception {
		try (var fixture = new Fixture()) {
			fixture.provider.nonStreamFailure = new UpstreamTimeoutException("no response headers");

			Response response = fixture.chat(CHAT_BODY, Map.of("Idempotency-Key", "complete-timeout-without-billing"),
					new Response());

			assertEquals(502, response.status[0]);
			assertEquals(IdempotencyStore.Status.EXISTING_UNKNOWN,
					fixture.idem.status(PROJECT, "complete-timeout-without-billing"));
		}
	}

	@Test
	void streamTimeoutWithoutBillingKeepsTheIdempotencyClaimUnknown() throws Exception {
		try (var fixture = new Fixture()) {
			fixture.provider.streamFailure = new UpstreamTimeoutException("no response headers");

			Response response = fixture.chat(CHAT_STREAM_BODY,
					Map.of("Idempotency-Key", "stream-timeout-without-billing"), new Response());

			assertEquals(502, response.status[0]);
			assertEquals(IdempotencyStore.Status.EXISTING_UNKNOWN,
					fixture.idem.status(PROJECT, "stream-timeout-without-billing"));
		}
	}

	@Test
	void streamClientDisconnectBeforeUsagePendsAndKeepsClaimUnknown() throws Exception {
		try (var fixture = new Fixture().enableBilling()) {
			fixture.prices.current = tokenPrice();
			var recording = new RecordingStoreStub();
			fixture.controller.recordingStore(recording);
			fixture.provider.streamLines = List.of("data: {\"choices\":[{\"delta\":{\"content\":\"hi\"}}]}\n\n");
			var response = new Response();
			response.failWriteContaining = "choices";

			fixture.chat(CHAT_STREAM_BODY, Map.of("Idempotency-Key", "stream-disconnect-unknown"), response);

			assertEquals(200, response.status[0]);
			assertEquals(1, fixture.provider.requests.size());
			String billingCallId = fixture.ledger.reservations.getFirst().id();
			assertPending(fixture.ledger, billingCallId);
			assertEquals(IdempotencyStore.Status.EXISTING_UNKNOWN,
					fixture.idem.status(PROJECT, "stream-disconnect-unknown"));
			assertEquals(List.of(RecordingOutcome.INCOMPLETE), recording.outcomes);
			assertEquals(List.of(false), fixture.chain.finished);
		}
	}

	@Test
	void streamClientDisconnectAfterUsageSettlesKnownUsageAndKeepsRecordingIncomplete() throws Exception {
		try (var fixture = new Fixture().enableBilling()) {
			fixture.prices.current = tokenPrice();
			var recording = new RecordingStoreStub();
			fixture.controller.recordingStore(recording);
			fixture.provider.streamLines = List.of("data: {\"choices\":[{\"delta\":{\"content\":\"hi\"}}],"
					+ "\"usage\":{\"prompt_tokens\":3,\"completion_tokens\":2}}\n\n", "data: [DONE]\n\n");
			var response = new Response();
			response.failWriteContaining = "choices";

			fixture.chat(CHAT_STREAM_BODY, Map.of("Idempotency-Key", "stream-disconnect-known"), response);

			assertEquals(200, response.status[0]);
			assertEquals(1, fixture.provider.requests.size());
			String billingCallId = fixture.ledger.reservations.getFirst().id();
			assertEquals("settled", fixture.ledger.states.get(billingCallId));
			assertEquals(List.of("settleNano:1000"),
					fixture.ledger.events.stream().filter(event -> event.startsWith("settleNano:")).toList());
			assertEquals(IdempotencyStore.Status.EXISTING_COMPLETED,
					fixture.idem.status(PROJECT, "stream-disconnect-known"));
			assertEquals(List.of(RecordingOutcome.INCOMPLETE), recording.outcomes);
			assertEquals(List.of(false), fixture.chain.finished);
		}
	}

	@Test
	void permanentStreamSettlementFailureKeepsReservationAndCompletesRecording() throws Exception {
		try (var fixture = new Fixture().enableBilling()) {
			fixture.prices.current = tokenPrice();
			fixture.ledger.failSettlement = true;
			var recording = new RecordingStoreStub();
			fixture.controller.recordingStore(recording);
			fixture.provider.streamLines = List.of("data: {\"choices\":[{\"delta\":{\"content\":\"hi\"}}],"
					+ "\"usage\":{\"prompt_tokens\":3,\"completion_tokens\":2}}\n\n", "data: [DONE]\n\n");

			Response response = fixture.chat(CHAT_STREAM_BODY,
					Map.of("Idempotency-Key", "stream-permanent-settlement-failure"), new Response());

			assertEquals(200, response.status[0]);
			assertTrue(response.text().contains("data: [DONE]"));
			String billingCallId = fixture.ledger.reservations.getFirst().id();
			assertEquals("reserved", fixture.ledger.states.get(billingCallId));
			assertTrue(fixture.ledger.events.stream().noneMatch(event -> event.startsWith("pending:")));
			assertTrue(fixture.ledger.events.stream().noneMatch(event -> event.startsWith("release:")));
			assertEquals(IdempotencyStore.Status.EXISTING_UNKNOWN,
					fixture.idem.status(PROJECT, "stream-permanent-settlement-failure"));
			assertEquals(List.of(RecordingOutcome.COMPLETE), recording.outcomes);
			assertEquals(List.of(true), fixture.chain.finished);
		}
	}

	@Test
	void streamDoneWithoutUsagePendsAndRecordsIdempotencyUnknown() throws Exception {
		try (var fixture = new Fixture().enableBilling()) {
			fixture.prices.current = tokenPrice();
			var recording = new RecordingStoreStub();
			fixture.controller.recordingStore(recording);
			fixture.provider.streamLines = List.of("data: {\"choices\":[{\"delta\":{\"content\":\"hi\"}}]}\n\n",
					"data: [DONE]\n\n");

			Response response = fixture.chat(CHAT_STREAM_BODY, Map.of("Idempotency-Key", "stream-done-no-usage"),
					new Response());

			assertEquals(200, response.status[0]);
			assertTrue(response.text().contains("data: [DONE]"));
			String billingCallId = fixture.ledger.reservations.getFirst().id();
			assertPending(fixture.ledger, billingCallId);
			assertEquals(IdempotencyStore.Status.EXISTING_UNKNOWN,
					fixture.idem.status(PROJECT, "stream-done-no-usage"));
			assertFalse(fixture.meter.extractions.isEmpty());
			assertFalse(fixture.meter.extractions.getLast().evidence().known());
			assertEquals(List.of(RecordingOutcome.COMPLETE), recording.outcomes);
		}
	}

	@Test
	void streamFailureBeforeFirstBytePendsBecauseTheRequestMayHaveBeenSent() throws Exception {
		try (var fixture = new Fixture().enableBilling()) {
			fixture.prices.current = tokenPrice();
			fixture.provider.streamFailure = new UpstreamTimeoutException("no response headers");

			Response response = fixture.chat(CHAT_STREAM_BODY, Map.of("Idempotency-Key", "stream-header-timeout"),
					new Response());

			assertEquals(502, response.status[0]);
			assertEquals(1, fixture.provider.requests.size());
			String billingCallId = fixture.ledger.reservations.getFirst().id();
			assertPending(fixture.ledger, billingCallId);
			assertEquals(IdempotencyStore.Status.EXISTING_UNKNOWN,
					fixture.idem.status(PROJECT, "stream-header-timeout"));
		}
	}

	@Test
	void streamConnectFailureStillReleasesBecauseNonDeliveryIsProven() throws Exception {
		try (var fixture = new Fixture().enableBilling()) {
			fixture.prices.current = tokenPrice();
			fixture.provider.streamFailure = new RuntimeException(new ConnectException("refused"));

			Response response = fixture.chat(CHAT_STREAM_BODY, Map.of("Idempotency-Key", "stream-connect-failure"),
					new Response());

			assertEquals(502, response.status[0]);
			assertEquals(1, fixture.provider.requests.size());
			String billingCallId = fixture.ledger.reservations.getFirst().id();
			assertEquals("released", fixture.ledger.states.get(billingCallId));
			assertEquals(IdempotencyStore.Status.EXISTING_COMPLETED,
					fixture.idem.status(PROJECT, "stream-connect-failure"));
		}
	}

	@Test
	void completionTimeoutBeforeResponsePendsBecauseTheRequestMayHaveBeenSent() throws Exception {
		try (var fixture = new Fixture().enableBilling()) {
			fixture.prices.current = tokenPrice();
			fixture.provider.nonStreamFailure = new UpstreamTimeoutException("no response headers");

			Response response = fixture.chat(CHAT_BODY, Map.of("Idempotency-Key", "complete-header-timeout"),
					new Response());

			assertEquals(502, response.status[0]);
			assertEquals(1, fixture.provider.requests.size());
			String billingCallId = fixture.ledger.reservations.getFirst().id();
			assertPending(fixture.ledger, billingCallId);
			assertEquals(IdempotencyStore.Status.EXISTING_UNKNOWN,
					fixture.idem.status(PROJECT, "complete-header-timeout"));
		}
	}

	@Test
	void completionConnectFailureStillReleasesBecauseNonDeliveryIsProven() throws Exception {
		try (var fixture = new Fixture().enableBilling()) {
			fixture.prices.current = tokenPrice();
			fixture.provider.nonStreamFailure = new RuntimeException(new ConnectException("refused"));

			Response response = fixture.chat(CHAT_BODY, Map.of("Idempotency-Key", "complete-connect-failure"),
					new Response());

			assertEquals(502, response.status[0]);
			assertEquals(1, fixture.provider.requests.size());
			String billingCallId = fixture.ledger.reservations.getFirst().id();
			assertEquals("released", fixture.ledger.states.get(billingCallId));
			assertEquals(IdempotencyStore.Status.EXISTING_COMPLETED,
					fixture.idem.status(PROJECT, "complete-connect-failure"));
		}
	}

	@Test
	void submittedAttemptBeforeUndeliveredFallbackKeepsTheReservationPendingVerify() throws Exception {
		try (var fixture = new Fixture().enableBilling()) {
			fixture.prices.current = tokenPrice();
			fixture.fallbacks = List.of(new Route("audio-fallback", "*", MODEL, TARGET_MODEL, "http://unused",
					"sk-test", "", 1, List.of(), ""));
			fixture.provider.firstFailure = new UpstreamStatusException(429, "rate limited");
			fixture.provider.nonStreamFailure = new RuntimeException(new ConnectException("refused"));

			Response response = fixture.chat(CHAT_BODY,
					Map.of("Idempotency-Key", "submitted-before-undelivered-fallback"), new Response());

			assertEquals(502, response.status[0]);
			assertEquals(2, fixture.provider.requests.size());
			String billingCallId = fixture.ledger.reservations.getFirst().id();
			assertEquals("pendingVerify", fixture.ledger.states.get(billingCallId));
			assertEquals(1L, fixture.ledger.events.stream().filter(event -> event.startsWith("pending:")).count());
			assertEquals(IdempotencyStore.Status.EXISTING_UNKNOWN,
					fixture.idem.status(PROJECT, "submitted-before-undelivered-fallback"));
		}
	}

	@Test
	void submittedStreamAttemptBeforeUndeliveredFallbackKeepsTheReservationPendingVerify() throws Exception {
		try (var fixture = new Fixture().enableBilling()) {
			fixture.prices.current = tokenPrice();
			fixture.fallbacks = List.of(new Route("audio-fallback", "*", MODEL, TARGET_MODEL, "http://unused",
					"sk-test", "", 1, List.of(), ""));
			fixture.provider.firstFailure = new UpstreamStatusException(429, "rate limited");
			fixture.provider.streamFailure = new RuntimeException(new ConnectException("refused"));

			Response response = fixture.chat(CHAT_STREAM_BODY,
					Map.of("Idempotency-Key", "submitted-stream-before-undelivered-fallback"), new Response());

			assertEquals(502, response.status[0]);
			assertEquals(2, fixture.provider.requests.size());
			String billingCallId = fixture.ledger.reservations.getFirst().id();
			assertPending(fixture.ledger, billingCallId);
			assertEquals(IdempotencyStore.Status.EXISTING_UNKNOWN,
					fixture.idem.status(PROJECT, "submitted-stream-before-undelivered-fallback"));
		}
	}

	@Test
	void doneWriteFailureWithoutUsagePendsAndKeepsRecordingIncomplete() throws Exception {
		try (var fixture = new Fixture().enableBilling()) {
			fixture.prices.current = tokenPrice();
			var recording = new RecordingStoreStub();
			fixture.controller.recordingStore(recording);
			fixture.provider.streamLines = List.of("data: {\"choices\":[{\"delta\":{\"content\":\"hi\"}}]}\n\n",
					"data: [DONE]\n\n");
			var response = new Response();
			response.failWriteContaining = "data: [DONE]";

			fixture.chat(CHAT_STREAM_BODY, Map.of("Idempotency-Key", "stream-done-write-unknown"), response);

			assertEquals(1, fixture.provider.requests.size());
			assertFalse(response.text().contains("data: [DONE]"));
			String billingCallId = fixture.ledger.reservations.getFirst().id();
			assertPending(fixture.ledger, billingCallId);
			assertEquals(IdempotencyStore.Status.EXISTING_UNKNOWN,
					fixture.idem.status(PROJECT, "stream-done-write-unknown"));
			assertEquals(List.of(RecordingOutcome.INCOMPLETE), recording.outcomes);
			assertEquals(List.of(false), fixture.chain.finished);
		}
	}

	@Test
	void doneWriteFailureWithKnownUsageSettlesAndKeepsRecordingIncomplete() throws Exception {
		try (var fixture = new Fixture().enableBilling()) {
			fixture.prices.current = tokenPrice();
			var recording = new RecordingStoreStub();
			fixture.controller.recordingStore(recording);
			fixture.provider.streamLines = List.of("data: {\"choices\":[{\"delta\":{\"content\":\"hi\"}}],"
					+ "\"usage\":{\"prompt_tokens\":3,\"completion_tokens\":2}}\n\n", "data: [DONE]\n\n");
			var response = new Response();
			response.failWriteContaining = "data: [DONE]";

			fixture.chat(CHAT_STREAM_BODY, Map.of("Idempotency-Key", "stream-done-write-known"), response);

			assertEquals(1, fixture.provider.requests.size());
			assertFalse(response.text().contains("data: [DONE]"));
			String billingCallId = fixture.ledger.reservations.getFirst().id();
			assertEquals("settled", fixture.ledger.states.get(billingCallId));
			assertEquals(List.of("settleNano:1000"),
					fixture.ledger.events.stream().filter(event -> event.startsWith("settleNano:")).toList());
			assertEquals(IdempotencyStore.Status.EXISTING_COMPLETED,
					fixture.idem.status(PROJECT, "stream-done-write-known"));
			assertEquals(List.of(RecordingOutcome.INCOMPLETE), recording.outcomes);
			assertEquals(List.of(false), fixture.chain.finished);
		}
	}

	@Test
	void speechWriteFailureKeepsRecordingIncomplete() throws Exception {
		try (var fixture = new Fixture()) {
			var recording = new RecordingStoreStub();
			fixture.controller.recordingStore(recording);
			fixture.provider.nonStreamBody = new String(binaryAudio(), StandardCharsets.ISO_8859_1);
			var response = new Response();
			response.failAllWrites = true;

			fixture.speech(SPEECH_BODY, Map.of(), response);

			assertEquals(1, fixture.provider.requests.size());
			assertEquals(List.of(RecordingOutcome.INCOMPLETE), recording.outcomes);
			assertEquals(List.of(false), fixture.chain.finished);
		}
	}

	@Test
	void jsonWriteFailureKeepsRecordingIncomplete() throws Exception {
		try (var fixture = new Fixture()) {
			var recording = new RecordingStoreStub();
			fixture.controller.recordingStore(recording);
			fixture.provider.nonStreamBody = "{\"usage\":{\"prompt_tokens\":3,\"completion_tokens\":2}}";
			var response = new Response();
			response.failWriteContaining = "prompt_tokens";

			fixture.chat(CHAT_BODY, Map.of(), response);

			assertEquals(1, fixture.provider.requests.size());
			assertEquals(List.of(RecordingOutcome.INCOMPLETE), recording.outcomes);
			assertEquals(List.of(false), fixture.chain.finished);
		}
	}

	@Test
	void speechRecordingReturnsTheServerCallIdAndPreservesRequestCorrelation() throws Exception {
		try (var fixture = new Fixture()) {
			var recording = new RecordingStoreStub();
			fixture.controller.recordingStore(recording);
			fixture.provider.nonStreamBody = new String(binaryAudio(), StandardCharsets.ISO_8859_1);

			Response response = fixture.speech(SPEECH_BODY, Map.of(EngineHeaders.REQUEST_ID, "client-request"));

			assertEquals(200, response.status[0]);
			assertEquals("server-call-1", response.responseHeaders.get(EngineHeaders.CALL_ID));
			assertEquals("client-request", recording.starts.get(0).requestId());
			assertEquals("speech", recording.starts.get(0).kind());
			assertEquals(List.of(RecordingOutcome.COMPLETE), recording.outcomes);
			assertEquals(2, recording.events.size());
		}
	}

	@Test
	void transcriptionReplayPreparationFailureReleasesAndAbortsBeforeProvider() throws Exception {
		try (var fixture = new Fixture().enableBilling()) {
			fixture.prices.current = tokenPrice();
			var recording = new RecordingStoreStub();
			recording.onOpen = fixture.controller::close;
			fixture.controller.recordingStore(recording);

			Response response = fixture.transcription(multipart(audioBytes(1024, 13), "replay failure"),
					Map.of("Idempotency-Key", "transcription-replay-failure"));

			assertEquals(502, response.status[0]);
			assertTrue(fixture.provider.requests.isEmpty(), "local replay preparation must not reach the provider");
			String billingCallId = fixture.ledger.reservations.getFirst().id();
			assertEquals("released", fixture.ledger.states.get(billingCallId));
			assertNull(fixture.idem.status(PROJECT, "transcription-replay-failure"),
					"a pre-submit failure must abort the idempotency claim");
			assertEquals(List.of(RecordingOutcome.INCOMPLETE), recording.outcomes);
		}
	}

	@Test
	void transcriptionWriteFailureKeepsRecordingIncomplete() throws Exception {
		try (var fixture = new Fixture()) {
			var recording = new RecordingStoreStub();
			fixture.controller.recordingStore(recording);
			var response = new Response();
			response.failAllWrites = true;

			fixture.transcription(multipart(audioBytes(1024, 12), "write failure"), Map.of(), response);

			assertEquals(1, fixture.provider.requests.size());
			assertEquals(List.of(RecordingOutcome.INCOMPLETE), recording.outcomes);
			assertEquals(List.of(false), fixture.chain.finished);
		}
	}

	@Test
	void transcriptionRecordingReturnsTheServerCallIdAndDigestMetadata() throws Exception {
		try (var fixture = new Fixture()) {
			var recording = new RecordingStoreStub();
			fixture.controller.recordingStore(recording);
			byte[] audio = audioBytes(1024, 11);

			Response response = fixture.transcription(multipart(audio, "recorded transcription"),
					Map.of(EngineHeaders.REQUEST_ID, "client-request"));

			assertEquals(200, response.status[0]);
			assertEquals("server-call-1", response.responseHeaders.get(EngineHeaders.CALL_ID));
			assertEquals("client-request", recording.starts.get(0).requestId());
			assertEquals("transcriptions", recording.starts.get(0).kind());
			assertEquals(List.of(RecordingOutcome.COMPLETE), recording.outcomes);
			assertEquals(RecordedEvent.Direction.REQUEST, recording.events.get(0).direction());
			assertTrue(recording.events.get(0).payload().contains("\"file_bytes\":1024"));
			assertTrue(recording.events.get(0).payload().contains("\"sha256\":\""));
			assertEquals(RecordedEvent.Direction.RESPONSE, recording.events.get(1).direction());
		}
	}

	private static void assertPending(RecordingLedger ledger, String reservationId) {
		assertEquals("pendingVerify", ledger.states.get(reservationId));
		assertEquals(1, ledger.events.stream().filter(e -> e.startsWith("pending:")).count());
		assertFalse(ledger.events.stream().anyMatch(e -> e.startsWith("settle:")));
		assertFalse(ledger.events.stream().anyMatch(e -> e.startsWith("settleNano:")));
		assertFalse(ledger.events.stream().anyMatch(e -> e.startsWith("release:")));
	}

	private static Price pricedPrice() {
		return new Price(7, MODEL, 0, 0, 0, 0, 0, 1_000_000);
	}

	private static Price tokenPrice() {
		return new Price(7, MODEL, 1_000_000, 2_000_000, 0, 0, 0, 1_000_000);
	}

	private static Price unpricedPrice() {
		return new Price(7, MODEL, 0, 0, 0, 0, 0, 0);
	}

	private static byte[] binaryAudio() {
		byte[] bytes = new byte[1024];
		for (int i = 0; i < bytes.length; i++) {
			bytes[i] = (byte) i;
		}
		return bytes;
	}

	private static byte[] audioBytes(int length, int seed) {
		byte[] bytes = new byte[length];
		for (int i = 0; i < bytes.length; i++) {
			bytes[i] = (byte) (i * 31 + seed);
		}
		return bytes;
	}

	private static byte[] multipart(byte[] audio, String prompt) throws IOException {
		ByteArrayOutputStream out = new ByteArrayOutputStream();
		out.writeBytes(("--" + BOUNDARY + "\r\n").getBytes(StandardCharsets.UTF_8));
		out.writeBytes("Content-Disposition: form-data; name=\"model\"\r\n\r\n".getBytes(StandardCharsets.UTF_8));
		out.writeBytes(MODEL.getBytes(StandardCharsets.UTF_8));
		out.writeBytes(("\r\n--" + BOUNDARY + "\r\n").getBytes(StandardCharsets.UTF_8));
		out.writeBytes("Content-Disposition: form-data; name=\"prompt\"\r\n\r\n".getBytes(StandardCharsets.UTF_8));
		out.writeBytes(prompt.getBytes(StandardCharsets.UTF_8));
		out.writeBytes(("\r\n--" + BOUNDARY + "\r\n").getBytes(StandardCharsets.UTF_8));
		out.writeBytes(("Content-Disposition: form-data; name=\"file\"; filename=\"sample.wav\"\r\n"
				+ "Content-Type: audio/wav\r\n\r\n")
			.getBytes(StandardCharsets.UTF_8));
		out.writeBytes(audio);
		out.writeBytes(("\r\n--" + BOUNDARY + "--\r\n").getBytes(StandardCharsets.UTF_8));
		return out.toByteArray();
	}

	private static String sha256(byte[] bytes) throws Exception {
		return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
	}

	private static String transcriptionDigest(byte[] spool) throws Exception {
		return IdempotencyGate.digest(ProtocolKind.TRANSCRIPTIONS.wireName(), MODEL,
				ProtocolKind.TRANSCRIPTIONS.upstreamPath(), sha256(spool));
	}

	// ---------- controlled upstream ----------

	private static final class ControlledProvider implements UpstreamProvider {

		final List<UpstreamRequest> requests = new ArrayList<>();

		final List<byte[]> forwardedBodies = new ArrayList<>();

		volatile String nonStreamBody = "{}";

		volatile RuntimeException nonStreamFailure;

		volatile RuntimeException firstFailure;

		volatile byte[] rawBody = "{\"text\":\"recognized\"}".getBytes(StandardCharsets.UTF_8);

		volatile RuntimeException rawFailure;

		volatile List<String> streamLines = List.of();

		volatile RuntimeException streamFailure;

		public String id() {
			return "controlled-audio";
		}

		public String completeRaw(UpstreamRequest request, HeaderListener listener) {
			requests.add(request);
			listener.onHeaders(200, Map.of());
			RuntimeException upstreamFailure = requests.size() == 1 && firstFailure != null ? firstFailure
					: nonStreamFailure;
			if (upstreamFailure != null) {
				throw upstreamFailure;
			}
			return nonStreamBody;
		}

		public byte[] fetchRaw(UpstreamRequest request) {
			requests.add(request);
			assertNotNull(request.body(), "multipart requests must carry the spooled byte stream");
			byte[] forwarded = drain(request.body());
			assertEquals(request.bodyLength(), forwarded.length);
			forwardedBodies.add(forwarded);
			if (rawFailure != null) {
				throw rawFailure;
			}
			return rawBody;
		}

		private static byte[] drain(ByteStream body) {
			ByteArrayOutputStream out = new ByteArrayOutputStream();
			AtomicReference<Throwable> failure = new AtomicReference<>();
			body.subscribe(new Flow.Subscriber<>() {
				public void onSubscribe(Flow.Subscription subscription) {
					subscription.request(Long.MAX_VALUE);
				}

				public void onNext(ByteBuffer buffer) {
					byte[] chunk = new byte[buffer.remaining()];
					buffer.get(chunk);
					out.writeBytes(chunk);
				}

				public void onError(Throwable error) {
					failure.set(error);
				}

				public void onComplete() {
				}
			});
			assertNull(failure.get(), () -> "upstream body drain failed: " + failure.get());
			return out.toByteArray();
		}

		public void streamRawBlocking(UpstreamRequest request, ChunkSink sink) {
			requests.add(request);
			sink.onHeaders(200, Map.of());
			RuntimeException upstreamFailure = requests.size() == 1 && firstFailure != null ? firstFailure
					: streamFailure;
			if (upstreamFailure != null) {
				throw upstreamFailure;
			}
			for (String line : streamLines) {
				sink.onChunk(line);
			}
			sink.onDone();
		}

		public Flow.Publisher<String> streamRaw(UpstreamRequest request, HeaderListener listener) {
			throw new UnsupportedOperationException();
		}

	}

	// ---------- billing fixtures ----------

	private static final class RecordingLedger implements BillingLedger {

		record ReserveCall(String tenantId, String projectId, String model, long priceVersion, long estimateNano) {
		}

		final List<String> events = new ArrayList<>();

		final List<ReserveCall> reserveCalls = new ArrayList<>();

		final List<BillingLedger.Reservation> reservations = new ArrayList<>();

		final Map<String, String> states = new LinkedHashMap<>();

		boolean deny;

		boolean failRelease;

		boolean failSettleOnce;

		boolean failSettlement;

		public BillingLedger.Reservation reserve(String tenantId, String projectId, String model, long priceVersion,
				long estimateNano) {
			reserveCalls.add(new ReserveCall(tenantId, projectId, model, priceVersion, estimateNano));
			if (deny) {
				return null;
			}
			events.add("reserve:" + estimateNano + ":v" + priceVersion);
			var reservation = new BillingLedger.Reservation("billing-" + (reservations.size() + 1), tenantId, projectId,
					model, priceVersion, estimateNano);
			reservations.add(reservation);
			states.put(reservation.id(), "reserved");
			return reservation;
		}

		public BillingLedger.SettleResult settle(String reservationId, long actualInputTokens, long actualOutputTokens,
				Price frozen) {
			if (failSettlement) {
				throw new IllegalStateException("ledger write failed");
			}
			events.add("settle:" + actualInputTokens + ":" + actualOutputTokens);
			states.put(reservationId, "settled");
			return new BillingLedger.SettleResult(reservationId, 0, 0);
		}

		public BillingLedger.SettleResult settleNano(String reservationId, long actualNano) {
			if (failSettleOnce) {
				failSettleOnce = false;
				throw new IllegalStateException("ledger write failed");
			}
			if (failSettlement) {
				throw new IllegalStateException("ledger write failed");
			}
			events.add("settleNano:" + actualNano);
			states.put(reservationId, "settled");
			return new BillingLedger.SettleResult(reservationId, actualNano, 0);
		}

		public void markPendingVerify(String reservationId, String reason) {
			events.add("pending:" + reason);
			states.put(reservationId, "pendingVerify");
		}

		public void release(String reservationId, String reason, String operatorId) {
			if (failRelease) {
				throw new IllegalStateException("ledger write failed");
			}
			events.add("release:" + reason);
			states.put(reservationId, "released");
		}

		public BillingLedger.SettleResult settlePending(String reservationId, long actualNano, String reason,
				String operatorId) {
			events.add("settlePending:" + actualNano);
			states.put(reservationId, "settled");
			return new BillingLedger.SettleResult(reservationId, actualNano, 0);
		}

		public void releasePending(String reservationId, String reason, String operatorId) {
			events.add("releasePending:" + reason);
			states.put(reservationId, "released");
		}

		public List<BillingLedger.Reservation> pendingVerifications(String tenantId) {
			return reservations.stream()
				.filter(r -> r.tenantId().equals(tenantId) && "pendingVerify".equals(states.get(r.id())))
				.toList();
		}

		public BillingLedger.RechargeResult recharge(String tenantId, long amountNano, String voucherNo,
				String operatorId) {
			return new BillingLedger.RechargeResult("recharge", tenantId, amountNano, voucherNo, false);
		}

		public BillingLedger.RechargeResult reverse(ReversalCommand command) {
			return new BillingLedger.RechargeResult("reverse", command.tenantId(), -1, command.operationId(), false);
		}

		public Optional<BillingAccount> account(String tenantId) {
			return Optional.empty();
		}

		public long reservedNano(String tenantId) {
			return reservations.stream()
				.filter(r -> r.tenantId().equals(tenantId)
						&& ("reserved".equals(states.get(r.id())) || "pendingVerify".equals(states.get(r.id()))))
				.mapToLong(BillingLedger.Reservation::amountNano)
				.sum();
		}

		public void setOverdraft(String tenantId, long overdraftNano) {
		}

		public void setProjectSublimit(String tenantId, String projectId, long limitNano) {
		}

		public Optional<Long> projectSublimit(String projectId) {
			return Optional.empty();
		}

	}

	private static final class StubPriceBook implements PriceBook {

		Price current = pricedPrice();

		public Price freeze(String model) {
			return current;
		}

		public Optional<Price> priceFor(String model, long version) {
			return current.version() == version ? Optional.of(current) : Optional.empty();
		}

		public List<Price> all() {
			return List.of(current);
		}

	}

	/** Mirrors the audio unit rules without depending on the billing-sqlite module. */
	private static final class AudioMeter implements BillingMeter {

		record Extraction(UsageEvidence evidence, long auxQuantity, Unit auxUnit) {
		}

		final List<BillingInput> estimates = new ArrayList<>();

		final List<Extraction> extractions = new ArrayList<>();

		long speechSecondsBound = 1;

		boolean overflowEstimate;

		boolean overflowExtract;

		public Unit unitFor(String kind) {
			return "speech".equals(kind) || "transcriptions".equals(kind) ? Unit.SECONDS : Unit.TOKENS;
		}

		public MeteredQuantity estimate(Price frozen, BillingInput input) {
			estimates.add(input);
			if (overflowEstimate) {
				throw new ArithmeticException("billing amount exceeds long range");
			}
			Unit unit = unitFor(input.kind());
			if (unit == Unit.TOKENS) {
				if (frozen.inputNanoPerMillion() == 0 && frozen.outputNanoPerMillion() == 0) {
					throw new MissingPriceException(frozen.model(), frozen.version());
				}
				long inputTokens = Math.max(1, input.estimatedInputTokens());
				long outputTokens = input.estimatedOutputTokens() > 0 ? input.estimatedOutputTokens() : 1024;
				return tokens(inputTokens, outputTokens, frozen, MeteredQuantity.Quality.ESTIMATED);
			}
			if (frozen.nanoPerSecond() == 0) {
				throw new MissingPriceException(frozen.model(), frozen.version());
			}
			if (input.units() > 0) {
				return seconds(input.units(), frozen);
			}
			if (input.bytes() <= 0) {
				return "speech".equals(input.kind()) && speechSecondsBound > 0 ? seconds(speechSecondsBound, frozen)
						: MeteredQuantity.unknown(Unit.SECONDS);
			}
			long seconds = Math.max(1, (input.bytes() + 31_999) / 32_000);
			return seconds(seconds, frozen);
		}

		public MeteredQuantity worstCase(Price frozen, BillingInput input) {
			Unit unit = unitFor(input.kind());
			if ((unit == Unit.SECONDS && input.units() <= 0) || (unit == Unit.TOKENS && !input.outputBoundExplicit())) {
				throw new StrictBoundRequiredException(frozen.model());
			}
			return estimate(frozen, input);
		}

		public MeteredQuantity extract(Price frozen, UsageEvidence evidence, long auxQuantity, Unit auxUnit) {
			extractions.add(new Extraction(evidence, auxQuantity, auxUnit));
			if (overflowExtract) {
				throw new ArithmeticException("billing amount exceeds long range");
			}
			if (!evidence.known()) {
				return MeteredQuantity.unknown(auxUnit);
			}
			if (auxUnit == Unit.TOKENS) {
				return tokens(evidence.inputTokens(), evidence.outputTokens(), frozen,
						MeteredQuantity.Quality.AUTHORITATIVE);
			}
			if (auxQuantity <= 0) {
				return MeteredQuantity.unknown(auxUnit);
			}
			return seconds(auxQuantity, frozen);
		}

		private static MeteredQuantity tokens(long inputTokens, long outputTokens, Price frozen,
				MeteredQuantity.Quality quality) {
			long raw = (inputTokens * frozen.inputNanoPerMillion() + outputTokens * frozen.outputNanoPerMillion()
					+ 999_999) / 1_000_000;
			long nano = (raw + 999) / 1000 * 1000;
			return new MeteredQuantity(Unit.TOKENS, inputTokens + outputTokens, nano, quality);
		}

		private static MeteredQuantity seconds(long quantity, Price frozen) {
			long nano = (quantity * frozen.nanoPerSecond() + 999) / 1000 * 1000;
			return new MeteredQuantity(Unit.SECONDS, quantity, nano, MeteredQuantity.Quality.ESTIMATED);
		}

	}

	// ---------- idempotency fixture ----------

	private static final class RecordingIdempotencyStore implements IdempotencyStore {

		private static final class Entry {

			final String digest;

			final String token;

			final long expiresAt;

			Status status;

			String billingCallId;

			String requestId;

			Entry(String digest, String token, long expiresAt) {
				this.digest = digest;
				this.token = token;
				this.expiresAt = expiresAt;
				status = Status.FRESH;
			}

		}

		final Map<String, Entry> entries = new LinkedHashMap<>();

		final List<Status> begins = new ArrayList<>();

		final List<String> digests = new ArrayList<>();

		private int tokens;

		private static String key(String scope, String idempotencyKey) {
			return scope + "\u0000" + idempotencyKey;
		}

		public BeginResult begin(String scopeKey, String idempotencyKey, String requestDigest, long ttlMs,
				long nowEpochMs) {
			String key = key(scopeKey, idempotencyKey);
			Entry entry = entries.get(key);
			if (entry != null && entry.status == Status.EXISTING_COMPLETED && nowEpochMs >= entry.expiresAt) {
				entries.remove(key);
				entry = null;
			}
			digests.add(requestDigest);
			if (entry == null) {
				String token = "idem-token-" + (++tokens);
				entry = new Entry(requestDigest, token, nowEpochMs + ttlMs);
				entries.put(key, entry);
				begins.add(Status.FRESH);
				return new BeginResult(Status.FRESH, null, null, entry.expiresAt, token);
			}
			Status observed = entry.digest.equals(requestDigest) ? entry.status : Status.MISMATCH;
			begins.add(observed);
			return BeginResult.observed(observed, entry.billingCallId, entry.requestId, entry.expiresAt);
		}

		public void complete(String scopeKey, String idempotencyKey, String requestDigest, String beginToken,
				String billingCallId, String requestId, boolean outcomeKnown, long nowEpochMs) {
			Entry entry = entries.get(key(scopeKey, idempotencyKey));
			if (entry == null || entry.status != Status.FRESH || !entry.digest.equals(requestDigest)
					|| !entry.token.equals(beginToken)) {
				return;
			}
			entry.status = outcomeKnown ? Status.EXISTING_COMPLETED : Status.EXISTING_UNKNOWN;
			entry.billingCallId = billingCallId;
			entry.requestId = requestId;
		}

		public void abort(String scopeKey, String idempotencyKey, String requestDigest, String beginToken) {
			String key = key(scopeKey, idempotencyKey);
			Entry entry = entries.get(key);
			if (entry != null && entry.status == Status.FRESH && entry.digest.equals(requestDigest)
					&& entry.token.equals(beginToken)) {
				entries.remove(key);
			}
		}

		public int purgeExpired(long nowEpochMs) {
			int removed = 0;
			var iterator = entries.entrySet().iterator();
			while (iterator.hasNext()) {
				Entry entry = iterator.next().getValue();
				if (entry.status == Status.EXISTING_COMPLETED && nowEpochMs >= entry.expiresAt) {
					iterator.remove();
					removed++;
				}
			}
			return removed;
		}

		Status status(String scope, String idempotencyKey) {
			Entry entry = entries.get(key(scope, idempotencyKey));
			return entry == null ? null : entry.status;
		}

		String billingCallId(String scope, String idempotencyKey) {
			Entry entry = entries.get(key(scope, idempotencyKey));
			return entry == null ? null : entry.billingCallId;
		}

	}

	// ---------- recording and conversion fixtures ----------

	private static final class RecordingStoreStub implements RecordingStore {

		final List<RecordingStart> starts = new ArrayList<>();

		final List<RecordedEvent> events = new ArrayList<>();

		final List<RecordingOutcome> outcomes = new ArrayList<>();

		Runnable onOpen = () -> {
		};

		public RecordingHandle open(RecordingStart start) {
			onOpen.run();
			starts.add(start);
			String callId = "server-call-" + starts.size();
			return new RecordingHandle() {
				private boolean terminal;

				public String callId() {
					return callId;
				}

				public void append(RecordedEvent event) {
					events.add(event);
				}

				public void finish(RecordingOutcome outcome) {
					if (!terminal) {
						terminal = true;
						outcomes.add(outcome);
					}
				}

				public void close() {
					finish(RecordingOutcome.INCOMPLETE);
				}
			};
		}

		public Optional<RecordingEntry> find(String callId) {
			return Optional.empty();
		}

		public Optional<RecordingOwner> owner(String callId) {
			return Optional.empty();
		}

		public Optional<String> read(String callId) {
			return Optional.empty();
		}

		public boolean healthy() {
			return true;
		}

		public int purgeExpired() {
			return 0;
		}

	}

	private static final class AppliesConversion implements ConversionService {

		volatile boolean applies = true;

		final AtomicInteger prepareCalls = new AtomicInteger();

		public boolean applies(Route route) {
			return applies;
		}

		public PreparedConversion prepare(ParsedRequest parsed, Route route, String tenantId, String projectId,
				DegradationGrant grant) {
			prepareCalls.incrementAndGet();
			throw new AssertionError("multipart conversion must be rejected before prepare");
		}

		@Override
		public String errorJson(ProtocolKind kind, CapabilityException error) {
			return io.github.leohou0430.llmgw.core.protocol.ProtocolCodec.errorJson(error.getMessage());
		}

	}

	// ---------- servlet/controller harness ----------

	private static final class RecordingChain implements GovernanceChain {

		record Cached(String keyId, String body) {
		}

		final List<Cached> cached = new ArrayList<>();

		final List<Boolean> finished = new ArrayList<>();

		volatile Optional<String> cacheHit = Optional.empty();

		int cacheLookups;

		public GatewayDecision enter(String token, ParsedRequest request, Route target) {
			return GatewayDecision.allow("key", request, target).withScope(TENANT, PROJECT);
		}

		public Optional<String> lookupCache(String key, ParsedRequest request) {
			cacheLookups++;
			return cacheHit;
		}

		public void cache(String key, ParsedRequest request, String body) {
			cached.add(new Cached(key, body));
		}

		public void finish(GatewayContext context, boolean success) {
			finished.add(success);
		}

		public Map<String, Object> snapshot() {
			return Map.of();
		}

	}

	private static HeaderPolicy defaultHeaderPolicy() {
		return new HeaderPolicy() {
			public Map<String, String> toUpstream(ProtocolKind kind, Map<String, String> values) {
				Map<String, String> out = new LinkedHashMap<>(values);
				out.remove("Authorization");
				out.remove("authorization");
				out.remove("Content-Length");
				out.remove("content-length");
				out.remove("Host");
				out.remove("host");
				return out;
			}

			public List<String> toClient(Map<String, List<String>> values) {
				return List.of();
			}
		};
	}

	private static final class Fixture implements AutoCloseable {

		final ControlledProvider provider = new ControlledProvider();

		final RecordingChain chain = new RecordingChain();

		final RecordingLedger ledger = new RecordingLedger();

		final StubPriceBook prices = new StubPriceBook();

		final AudioMeter meter = new AudioMeter();

		final RecordingIdempotencyStore idem = new RecordingIdempotencyStore();

		final GatewayProperties properties = new GatewayProperties();

		volatile List<Route> fallbacks = List.of();

		final VirtualThreadGatewayController controller;

		Fixture() {
			this(null, CircuitBreaker.noop());
		}

		Fixture(ConversionService conversion) {
			this(conversion, CircuitBreaker.noop());
		}

		Fixture(ConversionService conversion, CircuitBreaker breaker) {
			this(conversion, breaker, defaultHeaderPolicy());
		}

		Fixture(ConversionService conversion, HeaderPolicy headerPolicy) {
			this(conversion, CircuitBreaker.noop(), headerPolicy);
		}

		Fixture(ConversionService conversion, CircuitBreaker breaker, HeaderPolicy headerPolicy) {
			properties.setMaxConcurrentRequests(10);
			properties.getUpstream().setHeartbeatIntervalMs(0);
			Route route = new Route("audio-route", "*", MODEL, TARGET_MODEL, "http://unused", "sk-test", "", 1,
					List.of(), "");
			Router router = new Router() {
				public Route resolve(String model) {
					return route;
				}

				public Route resolve(ProtocolKind kind, String model) {
					return route;
				}

				public Route byId(String id) {
					return route;
				}

				public List<Route> fallbacks(Route primary) {
					return fallbacks;
				}

				public List<Route> all() {
					return List.of(route);
				}
			};
			controller = new VirtualThreadGatewayController(chain, router, provider, breaker, properties, headerPolicy,
					new InMemoryTaskRouteSticky(10, 60), conversion);
			controller.idempotencyStore(idem);
		}

		Fixture enableBilling() {
			properties.getBilling().setEnabled(true);
			controller.billingPack(ledger, prices, meter);
			return this;
		}

		Response speech(String json, Map<String, String> headers) throws IOException {
			return speech(json, headers, new Response());
		}

		Response speech(String json, Map<String, String> headers, Response response) throws IOException {
			Map<String, String> allHeaders = new LinkedHashMap<>(headers);
			allHeaders.put("Authorization", "Bearer test-token");
			controller.handleSpeech(request(json.getBytes(StandardCharsets.UTF_8), "application/json", allHeaders),
					response.proxy);
			return response;
		}

		Response chat(String json, Map<String, String> headers, Response response) throws IOException {
			Map<String, String> allHeaders = new LinkedHashMap<>(headers);
			allHeaders.put("Authorization", "Bearer test-token");
			controller.handleChat(request(json.getBytes(StandardCharsets.UTF_8), "application/json", allHeaders),
					response.proxy);
			return response;
		}

		Response transcription(byte[] body, Map<String, String> headers) throws IOException {
			return transcription(body, headers, new Response());
		}

		Response transcription(byte[] body, Map<String, String> headers, Response response) throws IOException {
			String contentType = "multipart/form-data; boundary=" + BOUNDARY;
			Map<String, String> allHeaders = new LinkedHashMap<>(headers);
			allHeaders.put("Authorization", "Bearer test-token");
			allHeaders.put("Content-Type", contentType);
			controller.handleTranscriptions(request(body, contentType, allHeaders), response.proxy);
			return response;
		}

		private static HttpServletRequest request(byte[] body, String contentType, Map<String, String> headers) {
			var servletIn = new ServletInputStream() {
				final ByteArrayInputStream in = new ByteArrayInputStream(body);

				public int read() {
					return in.read();
				}

				public boolean isFinished() {
					return in.available() == 0;
				}

				public boolean isReady() {
					return true;
				}

				public void setReadListener(ReadListener listener) {
				}
			};
			return (HttpServletRequest) Proxy.newProxyInstance(Fixture.class.getClassLoader(),
					new Class<?>[] { HttpServletRequest.class }, (proxy, method, args) -> switch (method.getName()) {
						case "getInputStream" -> servletIn;
						case "getContentType" -> contentType;
						case "getContentLengthLong" -> (long) body.length;
						case "getContentLength" -> body.length;
						case "getHeader" -> header(headers, (String) args[0]);
						case "getHeaderNames" -> Collections.enumeration(headers.keySet());
						default -> defaultValue(method.getReturnType());
					});
		}

		public void close() {
			controller.close();
		}

	}

	private static final class Response {

		final int[] status = { 0 };

		final Map<String, String> responseHeaders = new LinkedHashMap<>();

		final ByteArrayOutputStream body = new ByteArrayOutputStream();

		volatile String contentType;

		volatile boolean committed;

		volatile String failWriteContaining;

		volatile boolean failAllWrites;

		final HttpServletResponse proxy;

		Response() {
			var servletOut = new ServletOutputStream() {
				public void write(int b) {
					committed = true;
					body.write(b);
				}

				@Override
				public void write(byte[] b, int off, int len) throws IOException {
					committed = true;
					if (failAllWrites || (failWriteContaining != null
							&& new String(b, off, len, StandardCharsets.UTF_8).contains(failWriteContaining))) {
						throw new IOException("client closed during terminal write");
					}
					body.write(b, off, len);
				}

				public boolean isReady() {
					return true;
				}

				public void setWriteListener(WriteListener listener) {
				}
			};
			proxy = (HttpServletResponse) Proxy.newProxyInstance(Response.class.getClassLoader(),
					new Class<?>[] { HttpServletResponse.class }, (proxy, method, args) -> switch (method.getName()) {
						case "setStatus" -> {
							status[0] = (Integer) args[0];
							yield null;
						}
						case "getStatus" -> status[0];
						case "setHeader" -> {
							responseHeaders.put((String) args[0], (String) args[1]);
							yield null;
						}
						case "setContentType" -> {
							contentType = (String) args[0];
							yield null;
						}
						case "getOutputStream" -> servletOut;
						case "flushBuffer" -> {
							committed = true;
							yield null;
						}
						case "isCommitted" -> committed;
						default -> defaultValue(method.getReturnType());
					});
		}

		String text() {
			return body.toString(StandardCharsets.UTF_8);
		}

	}

	private static String header(Map<String, String> headers, String name) {
		for (Map.Entry<String, String> entry : headers.entrySet()) {
			if (entry.getKey().equalsIgnoreCase(name)) {
				return entry.getValue();
			}
		}
		return null;
	}

	private static Object defaultValue(Class<?> type) {
		if (!type.isPrimitive()) {
			return null;
		}
		if (type == boolean.class) {
			return false;
		}
		if (type == int.class) {
			return 0;
		}
		if (type == long.class) {
			return 0L;
		}
		if (type == short.class) {
			return (short) 0;
		}
		if (type == byte.class) {
			return (byte) 0;
		}
		if (type == char.class) {
			return (char) 0;
		}
		if (type == float.class) {
			return 0f;
		}
		if (type == double.class) {
			return 0d;
		}
		return null;
	}

}
