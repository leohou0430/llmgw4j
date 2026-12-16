package io.github.leohou0430.llmgw.engine.webflux;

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
import io.github.leohou0430.llmgw.conversion.StreamTranscoder;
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
import io.github.leohou0430.llmgw.core.upstream.ChunkSink;
import io.github.leohou0430.llmgw.core.upstream.CircuitBreaker;
import io.github.leohou0430.llmgw.core.upstream.HeaderListener;
import io.github.leohou0430.llmgw.core.upstream.HeaderPolicy;
import io.github.leohou0430.llmgw.core.upstream.UpstreamRequest;
import io.github.leohou0430.llmgw.core.upstream.UpstreamStatusException;
import io.github.leohou0430.llmgw.core.upstream.UpstreamTimeoutException;
import io.github.leohou0430.llmgw.engine.EngineHeaders;
import io.github.leohou0430.llmgw.idempotency.IdempotencyStore;
import io.github.leohou0430.llmgw.provider.UpstreamProvider;
import io.github.leohou0430.llmgw.recording.RecordedEvent;
import io.github.leohou0430.llmgw.recording.RecordingHandle;
import io.github.leohou0430.llmgw.recording.RecordingOutcome;
import io.github.leohou0430.llmgw.recording.RecordingStart;
import io.github.leohou0430.llmgw.recording.RecordingStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.reactivestreams.Subscription;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.core.io.buffer.DataBufferUtils;
import org.springframework.core.env.MapPropertySource;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.server.reactive.HttpHandler;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.http.server.reactive.MockServerHttpResponse;
import reactor.core.publisher.BaseSubscriber;
import reactor.core.publisher.Mono;
import org.springframework.web.reactive.config.WebFluxConfigurationSupport;
import org.springframework.web.server.adapter.WebHttpHandlerBuilder;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.ConnectException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Audio lifecycle regression at the real WebFlux HTTP seam. The controlled provider,
 * ledger, idempotency store and recording store make submission, money and cleanup
 * observable without depending on the app assembly or a network upstream.
 */
class AudioLifecycleTest {

	private static final String MODEL = "audio-model";

	private static final String TARGET_MODEL = "audio-upstream";

	private static final String BOUNDARY = "----llmgwAudioBoundary9c2f";

	private static final String MULTIPART_TYPE = "multipart/form-data; boundary=" + BOUNDARY;

	private static final byte[] TRANSCRIPTION_RESPONSE = "{\"text\":\"hello from upstream\"}"
		.getBytes(StandardCharsets.UTF_8);

	@TempDir
	static Path directory;

	@Test
	void speechReturnsByteFaithfulMpegAndNeverUsesTheJsonCache() throws Exception {
		byte[] audio = allByteValues();
		try (var fixture = new Fixture(null)) {
			fixture.provider.responseBytes = audio;
			var response = postSpeech(fixture, speechBody("hello"), null);

			assertEquals(HttpStatus.OK, response.getStatusCode());
			assertEquals(MediaType.parseMediaType("audio/mpeg"), response.getHeaders().getContentType());
			assertArrayEquals(audio, bodyBytes(response), "binary audio must survive the full lifecycle");
			assertEquals(1, fixture.provider.calls.get());
			UpstreamRequest sent = fixture.provider.last();
			assertEquals("/audio/speech", sent.path());
			assertEquals(TARGET_MODEL, sent.model());
			assertEquals(0, fixture.chain.cacheLookups.get(), "speech must never read the JSON response cache");
		}
	}

	@Test
	void speechSuccessWithoutBillingCompletesTheIdempotencyClaim() throws Exception {
		try (var fixture = new Fixture(null)) {
			fixture.controller.billingPack(null, null, null);
			fixture.provider.responseBytes = allByteValues();

			var response = postSpeech(fixture, speechBody("billing disabled"), "speech-without-billing");

			assertEquals(HttpStatus.OK, response.getStatusCode());
			assertEquals(InMemoryIdempotencyStore.State.COMPLETED,
					fixture.idempotency.snapshot("speech-without-billing").state);
		}
	}

	@Test
	void transcriptionSuccessWithoutBillingCompletesTheIdempotencyClaim() throws Exception {
		try (var fixture = new Fixture(null)) {
			fixture.controller.billingPack(null, null, null);

			var response = postTranscription(fixture, multipart(pattern(1024, 31), "billing disabled"),
					"transcription-without-billing");

			assertEquals(HttpStatus.OK, response.getStatusCode());
			assertEquals(InMemoryIdempotencyStore.State.COMPLETED,
					fixture.idempotency.snapshot("transcription-without-billing").state);
		}
	}

	@Test
	void transcriptionUnknownFailureWithoutBillingKeepsTheIdempotencyClaimUnknown() throws Exception {
		try (var fixture = new Fixture(null)) {
			fixture.controller.billingPack(null, null, null);
			fixture.provider.failure = new RuntimeException("connection lost after submit");

			var response = postTranscription(fixture, multipart(pattern(1024, 37), "unknown failure"),
					"transcription-unknown-without-billing");

			assertEquals(HttpStatus.BAD_GATEWAY, response.getStatusCode());
			assertEquals(InMemoryIdempotencyStore.State.UNKNOWN,
					fixture.idempotency.snapshot("transcription-unknown-without-billing").state);
		}
	}

	@Test
	void speechIdempotencyRejectsReplayAndDigestConflictsButAcceptsAnotherKey() throws Exception {
		try (var fixture = new Fixture(null)) {
			String firstBody = speechBody("first script");
			assertEquals(HttpStatus.OK, postSpeech(fixture, firstBody, "speech-key").getStatusCode());

			var replay = postSpeech(fixture, firstBody, "speech-key");
			assertEquals(HttpStatus.CONFLICT, replay.getStatusCode());
			assertTrue(replay.getBodyAsString().block().contains("idempotent_request_exists"));
			assertEquals(1, fixture.provider.calls.get(), "a replay must not call the provider twice");
			assertEquals(1, fixture.ledger.reservations.size(), "a replay must not reserve money twice");
			assertEquals(IdempotencyStore.Status.EXISTING_UNKNOWN, fixture.idempotency.lastBeginStatus);

			var differentDigest = postSpeech(fixture, speechBody("different script"), "another-speech-key");
			assertEquals(HttpStatus.OK, differentDigest.getStatusCode());
			assertEquals(2, fixture.provider.calls.get(), "a distinct key and request digest are a new call");

			var conflict = postSpeech(fixture, speechBody("conflicting script"), "speech-key");
			assertEquals(HttpStatus.CONFLICT, conflict.getStatusCode());
			assertEquals(IdempotencyStore.Status.MISMATCH, fixture.idempotency.lastBeginStatus);
			assertEquals(2, fixture.provider.calls.get(), "same key with another digest is a conflict, not a replay");
		}
	}

	@Test
	void transcriptionSameKeyAndSameSpoolReturns409WithoutASecondSubmission() throws Exception {
		byte[] audio = pattern(64_001, 3);
		byte[] spool = multipart(audio, "same prompt");
		try (var fixture = new Fixture(null)) {
			var first = postTranscription(fixture, spool, "transcription-key");
			assertEquals(HttpStatus.OK, first.getStatusCode());
			assertArrayEquals(TRANSCRIPTION_RESPONSE, bodyBytes(first));
			assertArrayEquals(spool, fixture.provider.capturedBody, "the complete spool reaches upstream unchanged");
			assertEquals(spool.length, fixture.provider.capturedLength);

			var replay = postTranscription(fixture, spool, "transcription-key");
			assertEquals(HttpStatus.CONFLICT, replay.getStatusCode());
			assertTrue(replay.getBodyAsString().block().contains("idempotent_request_exists"));
			assertEquals(1, fixture.provider.calls.get());
			assertEquals(1, fixture.ledger.reservations.size());
			assertEquals(IdempotencyStore.Status.EXISTING_UNKNOWN, fixture.idempotency.lastBeginStatus);
		}
	}

	@Test
	void transcriptionSameKeyWithDifferentSameLengthAudioIsAConflictNotAReplay() throws Exception {
		byte[] firstAudio = pattern(4096, 11);
		byte[] otherAudio = pattern(4096, 97);
		assertEquals(firstAudio.length, otherAudio.length);
		byte[] firstSpool = multipart(firstAudio, "same prompt");
		byte[] otherSpool = multipart(otherAudio, "same prompt");
		try (var fixture = new Fixture(null)) {
			assertEquals(HttpStatus.OK, postTranscription(fixture, firstSpool, "audio-key").getStatusCode());

			var conflict = postTranscription(fixture, otherSpool, "audio-key");
			assertEquals(HttpStatus.CONFLICT, conflict.getStatusCode());
			assertEquals(IdempotencyStore.Status.MISMATCH, fixture.idempotency.lastBeginStatus);
			assertEquals(1, fixture.provider.calls.get(), "different audio under the same key must not be replayed");

			var accepted = postTranscription(fixture, otherSpool, "different-audio-key");
			assertEquals(HttpStatus.OK, accepted.getStatusCode());
			assertEquals(2, fixture.provider.calls.get(), "different audio under a new key is a new call");
			assertArrayEquals(otherSpool, fixture.provider.capturedBody);
		}
	}

	@Test
	void transcriptionDigestCoversTheWholeSpoolNotOnlyTheAudioBytes() throws Exception {
		byte[] audio = pattern(2048, 17);
		try (var fixture = new Fixture(null)) {
			assertEquals(HttpStatus.OK,
					postTranscription(fixture, multipart(audio, "first prompt"), "whole-spool-key").getStatusCode());

			var changedMetadata = postTranscription(fixture, multipart(audio, "second prompt"), "whole-spool-key");
			assertEquals(HttpStatus.CONFLICT, changedMetadata.getStatusCode());
			assertEquals(IdempotencyStore.Status.MISMATCH, fixture.idempotency.lastBeginStatus,
					"changing a non-audio spool field must change the digest");
			assertEquals(1, fixture.provider.calls.get());
		}
	}

	@ParameterizedTest(name = "{0} success without duration evidence remains pending-verify")
	@MethodSource("audioEndpoints")
	void successfulAudioWithoutDurationEvidencePendsInsteadOfZeroSettling(AudioEndpoint endpoint) throws Exception {
		byte[] audio = pattern(64_001, 23);
		byte[] spool = multipart(audio, "duration unknown");
		try (var fixture = new Fixture(null)) {
			fixture.meter.speechSecondsBound = 0;
			fixture.controller.recordingStore(fixture.recordings);
			var response = post(fixture, endpoint, spool, "unknown-duration-key");

			if (endpoint == AudioEndpoint.SPEECH) {
				assertEquals(HttpStatus.PAYMENT_REQUIRED, response.getStatusCode());
				assertEquals(0, fixture.provider.calls.get());
				assertTrue(fixture.ledger.reservations.isEmpty());
				assertNull(fixture.idempotency.snapshot("unknown-duration-key"));
				return;
			}
			assertEquals(HttpStatus.OK, response.getStatusCode());
			assertEquals(1, fixture.provider.calls.get());
			assertEquals(1, fixture.ledger.pendingVerifications("tenant").size(),
					"successful HTTP delivery is not duration evidence; the reservation must remain pending");
			assertTrue(fixture.ledger.settledNano.isEmpty(),
					"unknown duration must never become a zero/guessed settlement");
			assertTrue(fixture.ledger.settledTokens.isEmpty());
			assertTrue(fixture.ledger.released.isEmpty(),
					"a submitted successful call must not release its reservation");
			assertFalse(fixture.meter.lastEvidence.known());

			if (endpoint == AudioEndpoint.TRANSCRIPTIONS) {
				assertEquals(audio.length, fixture.meter.lastEstimate.bytes(),
						"admission must estimate from file bytes, not multipart/JSON length");
				assertEquals(0, fixture.meter.lastEstimate.units(), "actual duration is unknown");
				assertEquals(3L * 100_000L, fixture.ledger.reservations.getFirst().amountNano(),
						"64,001 bytes at 32,000 bytes/second estimates three seconds");
				assertArrayEquals(spool, fixture.provider.capturedBody);
				String expectedSpoolSha = sha256(spool);
				assertTrue(
						fixture.recordings.events.stream()
							.anyMatch(event -> event.direction() == RecordedEvent.Direction.REQUEST
									&& event.payload().contains("\"file_bytes\":" + audio.length)
									&& event.payload().contains("\"sha256\":\"" + expectedSpoolSha + "\"")),
						"recording and idempotency must use the SHA-256 of the complete spool");
			}
		}
	}

	@ParameterizedTest(name = "{0} upstream failure remains pending and is never auto-replayed")
	@MethodSource("audioEndpoints")
	void submittedUpstreamFailurePendsAndUnknownOutcomeBlocksRetry(AudioEndpoint endpoint) throws Exception {
		byte[] spool = multipart(pattern(4096, 29), "failure probe");
		try (var fixture = new Fixture(null)) {
			fixture.provider.failure = new IllegalStateException("upstream connection lost");
			var failed = post(fixture, endpoint, spool, "unknown-outcome-key");
			assertEquals(HttpStatus.BAD_GATEWAY, failed.getStatusCode());
			assertEquals(1, fixture.provider.calls.get());
			assertEquals(1, fixture.ledger.pendingVerifications("tenant").size());
			assertTrue(fixture.ledger.pendingReasons.getFirst().contains("upstream"));
			assertTrue(fixture.ledger.settledNano.isEmpty());
			assertTrue(fixture.ledger.released.isEmpty());
			assertEquals(IdempotencyStore.Status.FRESH, fixture.idempotency.lastBeginStatus);
			assertEquals(InMemoryIdempotencyStore.State.UNKNOWN,
					fixture.idempotency.snapshot("unknown-outcome-key").state);

			fixture.provider.failure = null;
			var retry = post(fixture, endpoint, spool, "unknown-outcome-key");
			assertEquals(HttpStatus.CONFLICT, retry.getStatusCode());
			assertEquals(IdempotencyStore.Status.EXISTING_UNKNOWN, fixture.idempotency.lastBeginStatus);
			assertEquals(1, fixture.provider.calls.get(),
					"an unknown submitted outcome must not be automatically resent");
			assertEquals(1, fixture.ledger.reservations.size());
		}
	}

	@ParameterizedTest(name = "{0} recording returns the server callId")
	@MethodSource("audioEndpoints")
	void recordingReturnsServerCallIdAndKeepsClientRequestIdAsCorrelation(AudioEndpoint endpoint) throws Exception {
		byte[] spool = multipart(pattern(1024, 31), "recording probe");
		try (var fixture = new Fixture(null)) {
			fixture.controller.recordingStore(fixture.recordings);
			var response = fixture.post(endpoint.path(),
					endpoint == AudioEndpoint.SPEECH ? speechBody("record me").getBytes(StandardCharsets.UTF_8) : spool,
					endpoint == AudioEndpoint.SPEECH ? MediaType.APPLICATION_JSON
							: MediaType.parseMediaType(MULTIPART_TYPE),
					Map.of(EngineHeaders.REQUEST_ID, "client-correlation"), null);

			assertEquals(HttpStatus.OK, response.getStatusCode());
			String callId = response.getHeaders().getFirst(EngineHeaders.CALL_ID);
			assertEquals("server-call-1", callId);
			assertNotEquals("client-correlation", callId);
			assertEquals(1, fixture.recordings.starts.size());
			assertEquals("client-correlation", fixture.recordings.starts.getFirst().requestId());
			assertEquals(endpoint.wireName(), fixture.recordings.starts.getFirst().kind());
			assertEquals(List.of(RecordedEvent.Direction.REQUEST, RecordedEvent.Direction.RESPONSE),
					fixture.recordings.events.stream().map(RecordedEvent::direction).toList());
		}
	}

	@ParameterizedTest(name = "{0} rejects {1} before upstream and releases the idempotency claim")
	@MethodSource("admissionCases")
	void monetaryAdmissionRejectionIsPreUpstreamAndTheClaimCanBeReused(AudioEndpoint endpoint,
			AdmissionRejection rejection) throws Exception {
		byte[] spool = multipart(pattern(8192, 37), "admission probe");
		try (var fixture = new Fixture(null)) {
			int expectedStatus;
			String expectedReason;
			switch (rejection) {
				case MISSING_PRICE -> {
					fixture.prices.missing = true;
					expectedStatus = 402;
					expectedReason = "no customer price";
				}
				case STRICT_BUDGET -> {
					fixture.properties.getBilling().setStrictBudget(true);
					expectedStatus = 400;
					expectedReason = "strict_budget_requires";
				}
				case INSUFFICIENT_FUNDS -> {
					fixture.ledger.deny = true;
					expectedStatus = 402;
					expectedReason = "billing-insufficient-funds";
				}
				default -> throw new AssertionError(rejection);
			}

			var rejected = post(fixture, endpoint, spool, "retry-after-rejection");
			assertEquals(expectedStatus, rejected.getStatusCode().value());
			assertTrue(rejected.getBodyAsString().block().contains(expectedReason));
			assertEquals(0, fixture.provider.calls.get(), "money rejection must happen before provider submission");
			assertNull(fixture.idempotency.snapshot("retry-after-rejection"),
					"a pre-submission rejection must abort the placeholder so the key can be retried");

			fixture.prices.missing = false;
			fixture.properties.getBilling().setStrictBudget(false);
			fixture.ledger.deny = false;
			var retried = post(fixture, endpoint, spool, "retry-after-rejection");
			assertEquals(HttpStatus.OK, retried.getStatusCode());
			assertEquals(1, fixture.provider.calls.get());
		}
	}

	@Test
	void admissionArithmeticFailureAbortsClaimBeforeUpstreamAndAllowsCorrectedRetry() throws Exception {
		try (var fixture = new Fixture(null)) {
			fixture.meter.overflowEstimate = true;
			String body = "{\"model\":\"" + MODEL
					+ "\",\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}],\"max_tokens\":" + Long.MAX_VALUE + "}";

			var rejected = fixture.post("/v1/chat/completions", body.getBytes(StandardCharsets.UTF_8),
					MediaType.APPLICATION_JSON, Map.of(), "admission-overflow");

			assertEquals(HttpStatus.BAD_REQUEST, rejected.getStatusCode());
			assertTrue(rejected.getBodyAsString().block().contains("billing_amount_out_of_range"));
			assertEquals(0, fixture.provider.calls.get());
			assertTrue(fixture.ledger.reservations.isEmpty());
			assertNull(fixture.idempotency.snapshot("admission-overflow"));

			fixture.meter.overflowEstimate = false;
			fixture.provider.responseBytes = "{\"usage\":{\"prompt_tokens\":3,\"completion_tokens\":2}}"
				.getBytes(StandardCharsets.UTF_8);
			String corrected = body.replace("\"max_tokens\":" + Long.MAX_VALUE, "\"max_tokens\":16");
			var retried = fixture.post("/v1/chat/completions", corrected.getBytes(StandardCharsets.UTF_8),
					MediaType.APPLICATION_JSON, Map.of(), "admission-overflow");
			assertEquals(HttpStatus.OK, retried.getStatusCode());
			assertEquals(1, fixture.provider.calls.get());
		}
	}

	@Test
	void transcriptionAdmissionArithmeticFailureAbortsClaimBeforeUpstreamAndAllowsRetry() throws Exception {
		byte[] spool = multipart(pattern(1024, 47), "admission overflow");
		try (var fixture = new Fixture(null)) {
			fixture.meter.overflowEstimate = true;

			var rejected = postTranscription(fixture, spool, "transcription-admission-overflow");

			assertEquals(HttpStatus.BAD_REQUEST, rejected.getStatusCode());
			assertTrue(rejected.getBodyAsString().block().contains("billing_amount_out_of_range"));
			assertEquals(0, fixture.provider.calls.get());
			assertTrue(fixture.ledger.reservations.isEmpty());
			assertNull(fixture.idempotency.snapshot("transcription-admission-overflow"));

			fixture.meter.overflowEstimate = false;
			var retried = postTranscription(fixture, spool, "transcription-admission-overflow");
			assertEquals(HttpStatus.OK, retried.getStatusCode());
			assertEquals(1, fixture.provider.calls.get());
		}
	}

	@Test
	void settlementArithmeticFailureKeepsKnownUsageOutOfPendingVerify() throws Exception {
		try (var fixture = new Fixture(null)) {
			fixture.meter.overflowExtract = true;
			fixture.provider.responseBytes = "{\"usage\":{\"prompt_tokens\":3,\"completion_tokens\":2}}"
				.getBytes(StandardCharsets.UTF_8);
			String body = "{\"model\":\"" + MODEL
					+ "\",\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}],\"max_tokens\":16}";

			var response = fixture.post("/v1/chat/completions", body.getBytes(StandardCharsets.UTF_8),
					MediaType.APPLICATION_JSON, Map.of(), "settlement-overflow");

			assertEquals(HttpStatus.BAD_GATEWAY, response.getStatusCode());
			assertEquals(1, fixture.provider.calls.get());
			String reservationId = fixture.ledger.reservations.getFirst().id();
			assertEquals(RecordingLedger.State.RESERVED, fixture.ledger.states.get(reservationId));
			assertTrue(fixture.ledger.pendingReasons.isEmpty());
			assertTrue(fixture.ledger.released.isEmpty());
			assertTrue(fixture.ledger.settledNano.isEmpty());
			assertTrue(fixture.ledger.settledTokens.isEmpty());
			assertEquals(InMemoryIdempotencyStore.State.UNKNOWN,
					fixture.idempotency.snapshot("settlement-overflow").state());
		}
	}

	@Test
	void transcriptionConversionRouteFailsClosedBeforeBillingOrUpstreamAndAbortsTheClaim() throws Exception {
		var conversion = new ControlledConversion();
		byte[] spool = multipart(pattern(1024, 41), "conversion probe");
		try (var fixture = new Fixture(conversion)) {
			var rejected = postTranscription(fixture, spool, "conversion-key");
			assertEquals(HttpStatus.BAD_REQUEST, rejected.getStatusCode());
			assertTrue(rejected.getBodyAsString().block().contains("multipart protocol conversion is unavailable"));
			assertEquals(0, fixture.provider.calls.get());
			assertEquals(0, conversion.prepareCalls.get(), "multipart conversion must be rejected, not attempted");
			assertTrue(fixture.ledger.reservations.isEmpty(), "conversion rejection precedes billing admission");
			assertNull(fixture.idempotency.snapshot("conversion-key"));

			conversion.applies = false;
			var retried = postTranscription(fixture, spool, "conversion-key");
			assertEquals(HttpStatus.OK, retried.getStatusCode());
			assertEquals(1, fixture.provider.calls.get());
		}
	}

	@Test
	void speechConversionRejectionReleasesTheUnsubmittedReservationAndAbortsTheClaim() throws Exception {
		var conversion = new ControlledConversion();
		conversion.prepareFailure = new CapabilityException(CapabilityException.INVALID_VALUE, 400, "voice",
				"unsupported");
		try (var fixture = new Fixture(conversion)) {
			var rejected = postSpeech(fixture, speechBody("cannot convert"), "speech-conversion-key");
			assertEquals(HttpStatus.BAD_REQUEST, rejected.getStatusCode());
			assertEquals(0, fixture.provider.calls.get());
			assertEquals(1, fixture.ledger.reservations.size());
			assertEquals(List.of("conversion rejected before upstream"), fixture.ledger.released);
			assertNull(fixture.idempotency.snapshot("speech-conversion-key"));

			conversion.prepareFailure = null;
			var retried = postSpeech(fixture, speechBody("cannot convert"), "speech-conversion-key");
			assertEquals(HttpStatus.OK, retried.getStatusCode());
			assertEquals(1, fixture.provider.calls.get());
			await(conversion.prepared.closed, "successful speech conversion close");
			assertEquals(1, conversion.prepared.closeCalls.get());
		}
	}

	@ParameterizedTest(name = "{0} releases admission resources when response assembly throws")
	@EnumSource(SetupFailure.class)
	void synchronousSetupFailureReleasesReservationAbortsClaimAndClosesRecording(SetupFailure failure)
			throws Exception {
		ControlledConversion conversion = failure == SetupFailure.STREAM_TRANSCODER ? new ControlledConversion() : null;
		try (var fixture = new Fixture(conversion)) {
			fixture.controller.recordingStore(fixture.recordings);
			String path = "/v1/audio/speech";
			byte[] body = speechBody("synchronous setup failure").getBytes(StandardCharsets.UTF_8);
			MediaType contentType = MediaType.APPLICATION_JSON;
			switch (failure) {
				case HEADER_POLICY -> fixture.headerFailure = new IllegalStateException("header policy failed");
				case FORWARD_PLAN -> fixture.planFailure = new IllegalStateException("forward planning failed");
				case RECORDING_OPEN -> fixture.recordings.onOpen = () -> {
					throw new IllegalStateException("recording open failed");
				};
				case RECORDING_APPEND ->
					fixture.recordings.appendFailure = new IllegalStateException("recording append failed");
				case TRANSCRIPTION_RECORDING_OPEN -> {
					fixture.recordings.onOpen = () -> {
						throw new IllegalStateException("transcription recording open failed");
					};
					path = "/v1/audio/transcriptions";
					body = multipart(pattern(1024, 43), "synchronous setup failure");
					contentType = MediaType.parseMediaType(MULTIPART_TYPE);
				}
				case TRANSCRIPTION_RECORDING_APPEND -> {
					fixture.recordings.appendFailure = new IllegalStateException(
							"transcription recording append failed");
					path = "/v1/audio/transcriptions";
					body = multipart(pattern(1024, 43), "synchronous setup failure");
					contentType = MediaType.parseMediaType(MULTIPART_TYPE);
				}
				case STREAM_TRANSCODER -> {
					conversion.prepared.transcoderFailure = new IllegalStateException("transcoder creation failed");
					path = "/v1/chat/completions";
					body = chatStreamBody().getBytes(StandardCharsets.UTF_8);
					contentType = MediaType.APPLICATION_JSON;
				}
			}

			var response = fixture.post(path, body, contentType, Map.of(), "sync-setup-key");

			assertEquals(HttpStatus.BAD_GATEWAY, response.getStatusCode());
			assertEquals(0, fixture.provider.calls.get(), "setup failure must happen before upstream submission");
			assertEquals(1, fixture.ledger.reservations.size());
			assertEquals(RecordingLedger.State.RELEASED,
					fixture.ledger.states.get(fixture.ledger.reservations.getFirst().id()),
					"an unsubmitted reservation must not remain held");
			assertNull(fixture.idempotency.snapshot("sync-setup-key"),
					"a pre-submission failure must abort the INFLIGHT claim so the key can be retried");
			assertEquals(failure == SetupFailure.RECORDING_OPEN || failure == SetupFailure.TRANSCRIPTION_RECORDING_OPEN
					? 0 : 1, fixture.recordings.closes.get(), "an opened recording must be closed");
			assertEquals(List.of(false), fixture.chain.finished);
			if (conversion != null) {
				assertEquals(1, conversion.prepared.closeCalls.get(), "the prepared conversion must be closed");
			}
		}
	}

	@ParameterizedTest(name = "{0} keeps the claim unknown when the release also fails")
	@EnumSource(value = SetupFailure.class, names = { "RECORDING_OPEN", "RECORDING_APPEND",
			"TRANSCRIPTION_RECORDING_OPEN", "TRANSCRIPTION_RECORDING_APPEND" })
	void recordingInitializationAndReleaseFailuresKeepReservationUnknownAndCloseOpenedRecording(SetupFailure failure)
			throws Exception {
		try (var fixture = new Fixture(null)) {
			fixture.controller.recordingStore(fixture.recordings);
			fixture.ledger.failRelease = true;
			String path = "/v1/audio/speech";
			byte[] body = speechBody("recording release failure").getBytes(StandardCharsets.UTF_8);
			MediaType contentType = MediaType.APPLICATION_JSON;
			switch (failure) {
				case RECORDING_OPEN -> fixture.recordings.onOpen = () -> {
					throw new IllegalStateException("recording open failed");
				};
				case RECORDING_APPEND ->
					fixture.recordings.appendFailure = new IllegalStateException("recording append failed");
				case TRANSCRIPTION_RECORDING_OPEN -> {
					fixture.recordings.onOpen = () -> {
						throw new IllegalStateException("transcription recording open failed");
					};
					path = "/v1/audio/transcriptions";
					body = multipart(pattern(1024, 47), "recording release failure");
					contentType = MediaType.parseMediaType(MULTIPART_TYPE);
				}
				case TRANSCRIPTION_RECORDING_APPEND -> {
					fixture.recordings.appendFailure = new IllegalStateException(
							"transcription recording append failed");
					path = "/v1/audio/transcriptions";
					body = multipart(pattern(1024, 47), "recording release failure");
					contentType = MediaType.parseMediaType(MULTIPART_TYPE);
				}
				default -> throw new AssertionError("unexpected setup failure " + failure);
			}

			var response = fixture.post(path, body, contentType, Map.of(), "recording-release-failure");

			assertEquals(HttpStatus.BAD_GATEWAY, response.getStatusCode());
			assertEquals(0, fixture.provider.calls.get());
			String reservationId = fixture.ledger.reservations.getFirst().id();
			assertEquals(RecordingLedger.State.RESERVED, fixture.ledger.states.get(reservationId));
			assertEquals(InMemoryIdempotencyStore.State.UNKNOWN,
					fixture.idempotency.snapshot("recording-release-failure").state());
			assertEquals(List.of(false), fixture.chain.finished);
			assertEquals(failure == SetupFailure.RECORDING_OPEN || failure == SetupFailure.TRANSCRIPTION_RECORDING_OPEN
					? 0 : 1, fixture.recordings.closes.get());
			if (failure == SetupFailure.RECORDING_APPEND || failure == SetupFailure.TRANSCRIPTION_RECORDING_APPEND) {
				await(fixture.recordings.closed, "failed release recording close");
				assertEquals(List.of(RecordingOutcome.INCOMPLETE), fixture.recordings.outcomes);
			}
		}
	}

	@Test
	void cacheHitReleaseFailureKeepsReservationUnknownAndClosesRecording() throws Exception {
		try (var fixture = new Fixture(null)) {
			fixture.controller.recordingStore(fixture.recordings);
			fixture.ledger.failRelease = true;
			fixture.chain.cacheHit = Optional
				.of("{\"choices\":[{\"message\":{\"role\":\"assistant\",\"content\":\"cached\"}}],\"id\":\"cached-1\"}");
			byte[] requestBody = ("{\"model\":\"" + MODEL + "\",\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}")
				.getBytes(StandardCharsets.UTF_8);

			var response = fixture.post("/v1/chat/completions", requestBody, MediaType.APPLICATION_JSON, Map.of(),
					"cache-release-failure");

			assertEquals(HttpStatus.BAD_GATEWAY, response.getStatusCode());
			assertEquals(1, fixture.chain.cacheLookups.get());
			assertEquals(0, fixture.provider.calls.get());
			String reservationId = fixture.ledger.reservations.getFirst().id();
			assertEquals(RecordingLedger.State.RESERVED, fixture.ledger.states.get(reservationId));
			assertEquals(InMemoryIdempotencyStore.State.UNKNOWN,
					fixture.idempotency.snapshot("cache-release-failure").state());
			assertEquals(List.of(false), fixture.chain.finished);
			await(fixture.recordings.closed, "cache release failure recording close");
			assertEquals(List.of(RecordingOutcome.INCOMPLETE), fixture.recordings.outcomes);
		}
	}

	@Test
	void speechUpstreamErrorResponseKeepsRecordingIncomplete() throws Exception {
		try (var fixture = new Fixture(null)) {
			fixture.controller.recordingStore(fixture.recordings);
			fixture.provider.failure = new RuntimeException("speech upstream gone");

			var response = postSpeech(fixture, speechBody("upstream failure"), "speech-upstream-error-key");

			assertEquals(HttpStatus.BAD_GATEWAY, response.getStatusCode());
			await(fixture.recordings.closed, "speech error recording close");
			assertEquals(1, fixture.provider.calls.get());
			assertEquals(List.of(RecordingOutcome.INCOMPLETE), fixture.recordings.outcomes);
		}
	}

	@Test
	void submittedAttemptBeforeUndeliveredFallbackKeepsTheReservationPendingVerify() throws Exception {
		try (var fixture = new Fixture(null)) {
			fixture.fallbacks = List.of(new Route("audio-fallback", "*", MODEL, TARGET_MODEL, "http://unused",
					"sk-test", "", 1, List.of(), ""));
			fixture.provider.firstFailure = new UpstreamStatusException(429, "rate limited");
			fixture.provider.failure = new RuntimeException(new ConnectException("refused"));
			byte[] body = ("{\"model\":\"" + MODEL + "\",\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}")
				.getBytes(StandardCharsets.UTF_8);

			var response = fixture.post("/v1/chat/completions", body, MediaType.APPLICATION_JSON, Map.of(),
					"submitted-before-undelivered-fallback");

			assertEquals(HttpStatus.BAD_GATEWAY, response.getStatusCode());
			assertEquals(2, fixture.provider.calls.get());
			String billingCallId = fixture.ledger.reservations.getFirst().id();
			assertEquals(RecordingLedger.State.PENDING_VERIFY, fixture.ledger.states.get(billingCallId));
			assertFalse(fixture.ledger.pendingReasons.isEmpty());
			assertEquals(InMemoryIdempotencyStore.State.UNKNOWN,
					fixture.idempotency.snapshot("submitted-before-undelivered-fallback").state);
		}
	}

	@Test
	void submittedStreamAttemptBeforeUndeliveredFallbackKeepsTheReservationPendingVerify() throws Exception {
		try (var fixture = new Fixture(null)) {
			fixture.controller.recordingStore(fixture.recordings);
			fixture.fallbacks = List.of(new Route("audio-fallback", "*", MODEL, TARGET_MODEL, "http://unused",
					"sk-test", "", 1, List.of(), ""));
			fixture.provider.firstFailure = new UpstreamStatusException(429, "rate limited");
			fixture.provider.failure = new RuntimeException(new ConnectException("refused"));

			var response = fixture.post("/v1/chat/completions", chatStreamBody().getBytes(StandardCharsets.UTF_8),
					MediaType.APPLICATION_JSON, Map.of(), "submitted-stream-before-undelivered-fallback");

			assertEquals(HttpStatus.BAD_GATEWAY, response.getStatusCode());
			assertEquals(2, fixture.provider.calls.get());
			await(fixture.recordings.closed, "fallback stream recording close");
			String billingCallId = fixture.ledger.reservations.getFirst().id();
			assertEquals(RecordingLedger.State.PENDING_VERIFY, fixture.ledger.states.get(billingCallId));
			assertFalse(fixture.ledger.pendingReasons.isEmpty());
			assertEquals(InMemoryIdempotencyStore.State.UNKNOWN,
					fixture.idempotency.snapshot("submitted-stream-before-undelivered-fallback").state);
		}
	}

	@Test
	void jsonUpstreamErrorResponseKeepsRecordingIncomplete() throws Exception {
		try (var fixture = new Fixture(null)) {
			fixture.controller.recordingStore(fixture.recordings);
			fixture.provider.failure = new RuntimeException("json upstream gone");

			var response = fixture
				.post("/v1/chat/completions",
						("{\"model\":\"" + MODEL + "\",\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}")
							.getBytes(StandardCharsets.UTF_8),
						MediaType.APPLICATION_JSON, Map.of(), "json-upstream-error-key");

			assertEquals(HttpStatus.BAD_GATEWAY, response.getStatusCode());
			await(fixture.recordings.closed, "json error recording close");
			assertEquals(1, fixture.provider.calls.get());
			assertEquals(List.of(RecordingOutcome.INCOMPLETE), fixture.recordings.outcomes);
		}
	}

	@Test
	void transcriptionUpstreamErrorResponseKeepsRecordingIncomplete() throws Exception {
		byte[] spool = multipart(pattern(1024, 12), "upstream failure");
		try (var fixture = new Fixture(null)) {
			fixture.controller.recordingStore(fixture.recordings);
			fixture.provider.failure = new RuntimeException("transcription upstream gone");

			var response = postTranscription(fixture, spool, "transcription-upstream-error-key");

			assertEquals(HttpStatus.BAD_GATEWAY, response.getStatusCode());
			await(fixture.recordings.closed, "transcription error recording close");
			assertEquals(1, fixture.provider.calls.get());
			assertEquals(List.of(RecordingOutcome.INCOMPLETE), fixture.recordings.outcomes);
		}
	}

	@Test
	void failedSpeechResponseWriteKeepsRecordingIncomplete() throws Exception {
		try (var fixture = new Fixture(null)) {
			fixture.controller.recordingStore(fixture.recordings);
			var response = failingResponse(fixture);

			assertThrows(RuntimeException.class,
					() -> fixture.handler
						.handle(MockServerHttpRequest.post("/v1/audio/speech")
							.contentType(MediaType.APPLICATION_JSON)
							.header("Authorization", "Bearer test-token")
							.body(Mono.just(response.bufferFactory()
								.wrap(speechBody("audio lifecycle").getBytes(StandardCharsets.UTF_8)))), response)
						.block(Duration.ofSeconds(10)));

			await(fixture.chain.finalized, "speech write failure settlement");
			await(fixture.recordings.closed, "speech recording close");
			assertEquals(1, fixture.provider.calls.get());
			assertEquals(List.of(RecordingOutcome.INCOMPLETE), fixture.recordings.outcomes);
			assertEquals(List.of(false), fixture.chain.finished);
		}
	}

	@Test
	void failedJsonResponseWriteKeepsRecordingIncomplete() throws Exception {
		try (var fixture = new Fixture(null)) {
			fixture.controller.recordingStore(fixture.recordings);
			fixture.provider.responseBytes = "{\"usage\":{\"prompt_tokens\":3,\"completion_tokens\":2}}"
				.getBytes(StandardCharsets.UTF_8);
			String body = "{\"model\":\"" + MODEL + "\",\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}";
			var response = failingResponse(fixture);

			assertThrows(RuntimeException.class, () -> fixture.handler
				.handle(MockServerHttpRequest.post("/v1/chat/completions")
					.contentType(MediaType.APPLICATION_JSON)
					.header("Authorization", "Bearer test-token")
					.body(Mono.just(response.bufferFactory().wrap(body.getBytes(StandardCharsets.UTF_8)))), response)
				.block(Duration.ofSeconds(10)));

			await(fixture.chain.finalized, "json write failure settlement");
			await(fixture.recordings.closed, "json recording close");
			assertEquals(1, fixture.provider.calls.get());
			assertEquals(List.of(RecordingOutcome.INCOMPLETE), fixture.recordings.outcomes);
			assertEquals(List.of(false), fixture.chain.finished);
		}
	}

	@Test
	void transcriptionReplayPreparationFailureReleasesAndAbortsBeforeProvider() throws Exception {
		byte[] spool = multipart(pattern(1024, 13), "replay failure");
		try (var fixture = new Fixture(null)) {
			var recording = new RecordingStoreStub();
			recording.onOpen = fixture.controller::close;
			fixture.controller.recordingStore(recording);

			var response = postTranscription(fixture, spool, "transcription-replay-failure");

			assertEquals(HttpStatus.BAD_GATEWAY, response.getStatusCode());
			assertTrue(fixture.provider.requests.isEmpty(), "local replay preparation must not reach the provider");
			String billingCallId = fixture.ledger.reservations.getFirst().id();
			assertEquals(RecordingLedger.State.RELEASED, fixture.ledger.states.get(billingCallId));
			assertNull(fixture.idempotency.snapshot("transcription-replay-failure"),
					"a pre-submit failure must abort the idempotency claim");
			await(recording.closed, "transcription replay failure recording close");
			assertEquals(List.of(RecordingOutcome.INCOMPLETE), recording.outcomes);
		}
	}

	@Test
	void transcriptionConnectFailureReleasesBecauseNonDeliveryIsProven() throws Exception {
		byte[] spool = multipart(pattern(1024, 29), "connect failure");
		try (var fixture = new Fixture(null)) {
			fixture.provider.failure = new RuntimeException(new ConnectException("refused"));

			var response = postTranscription(fixture, spool, "transcription-connect-failure");

			assertEquals(HttpStatus.BAD_GATEWAY, response.getStatusCode());
			assertEquals(1, fixture.provider.calls.get());
			String billingCallId = fixture.ledger.reservations.getFirst().id();
			assertEquals(RecordingLedger.State.RELEASED, fixture.ledger.states.get(billingCallId));
			assertEquals(InMemoryIdempotencyStore.State.COMPLETED,
					fixture.idempotency.snapshot("transcription-connect-failure").state);
		}
	}

	@Test
	void failedTranscriptionResponseWriteKeepsRecordingIncomplete() throws Exception {
		try (var fixture = new Fixture(null)) {
			fixture.controller.recordingStore(fixture.recordings);
			var response = failingResponse(fixture);

			assertThrows(RuntimeException.class,
					() -> fixture.handler.handle(
							MockServerHttpRequest.post("/v1/audio/transcriptions")
								.contentType(MediaType.parseMediaType(MULTIPART_TYPE))
								.header("Authorization", "Bearer test-token")
								.body(Mono.just(
										response.bufferFactory().wrap(multipart(pattern(1024, 12), "write failure")))),
							response)
						.block(Duration.ofSeconds(10)));

			await(fixture.chain.finalized, "transcription write failure settlement");
			await(fixture.recordings.closed, "transcription recording close");
			assertEquals(1, fixture.provider.calls.get());
			assertEquals(List.of(RecordingOutcome.INCOMPLETE), fixture.recordings.outcomes);
			assertEquals(List.of(false), fixture.chain.finished);
		}
	}

	private static MockServerHttpResponse failingResponse(Fixture fixture) {
		fixture.chain.finalized = new CountDownLatch(1);
		var response = new MockServerHttpResponse();
		response.setWriteHandler(body -> Mono.create(sink -> body.subscribe(new BaseSubscriber<DataBuffer>() {
			@Override
			protected void hookOnSubscribe(Subscription subscription) {
				sink.onCancel(subscription::cancel);
				subscription.request(1);
			}

			@Override
			protected void hookOnNext(DataBuffer buffer) {
				DataBufferUtils.release(buffer);
				sink.error(new IOException("client closed during terminal write"));
			}

			@Override
			protected void hookOnComplete() {
				sink.success();
			}

			@Override
			protected void hookOnError(Throwable error) {
				sink.error(error);
			}
		})));
		return response;
	}

	@Test
	void streamTerminalAccountingAndRecordingRunOffTheNettyCompletionThread() throws Exception {
		try (var fixture = new Fixture(null)) {
			fixture.controller.recordingStore(fixture.recordings);
			fixture.provider.streamLines = List.of("data: {\"choices\":[{\"delta\":{\"content\":\"hi\"}}],"
					+ "\"usage\":{\"prompt_tokens\":3,\"completion_tokens\":2}}\n\n", "data: [DONE]\n\n");
			var response = fixture.post("/v1/chat/completions", chatStreamBody().getBytes(StandardCharsets.UTF_8),
					MediaType.APPLICATION_JSON, Map.of(), "stream-thread-key");

			assertEquals(HttpStatus.OK, response.getStatusCode());
			assertTrue(response.getBodyAsString().block().contains("[DONE]"));
			await(fixture.recordings.closed, "stream recording close");
			assertBoundedElastic(fixture.ledger.terminalThreads, "stream billing");
			assertBoundedElastic(fixture.idempotency.terminalThreads, "stream idempotency");
			assertBoundedElastic(fixture.recordings.finishThreads, "stream recording finish");
			assertBoundedElastic(fixture.recordings.closeThreads, "stream recording close");
			assertEquals(List.of(RecordingOutcome.COMPLETE), fixture.recordings.outcomes);
			assertEquals(0, fixture.provider.streamCancels.get(), "normal EOF must not cancel the transport");
		}
	}

	@Test
	void permanentStreamSettlementFailureKeepsReservationAndCompletesRecordingCleanup() throws Exception {
		try (var fixture = new Fixture(null)) {
			fixture.controller.recordingStore(fixture.recordings);
			fixture.ledger.failSettlement = true;
			fixture.provider.streamLines = List.of("data: {\"choices\":[{\"delta\":{\"content\":\"hi\"}}],"
					+ "\"usage\":{\"prompt_tokens\":3,\"completion_tokens\":2}}\n\n", "data: [DONE]\n\n");
			var response = fixture.post("/v1/chat/completions", chatStreamBody().getBytes(StandardCharsets.UTF_8),
					MediaType.APPLICATION_JSON, Map.of(), "stream-settlement-failure");

			assertEquals(HttpStatus.OK, response.getStatusCode());
			assertTrue(response.getBodyAsString().block().contains("[DONE]"));
			await(fixture.recordings.closed, "failed settlement recording close");
			String billingCallId = fixture.ledger.reservations.getFirst().id();
			assertEquals(RecordingLedger.State.RESERVED, fixture.ledger.states.get(billingCallId));
			assertTrue(fixture.ledger.pendingReasons.isEmpty());
			assertTrue(fixture.ledger.released.isEmpty());
			assertEquals(InMemoryIdempotencyStore.State.UNKNOWN,
					fixture.idempotency.snapshot("stream-settlement-failure").state);
			assertEquals(List.of(RecordingOutcome.COMPLETE), fixture.recordings.outcomes);
			assertEquals(0, fixture.provider.streamCancels.get(), "normal EOF must not cancel the transport");
		}
	}

	@Test
	void permanentCompletionSettlementFailureKeepsReservationAndKeepsRecordingIncomplete() throws Exception {
		try (var fixture = new Fixture(null)) {
			fixture.controller.recordingStore(fixture.recordings);
			fixture.ledger.failSettlement = true;
			fixture.provider.responseBytes = "{\"usage\":{\"prompt_tokens\":3,\"completion_tokens\":2}}"
				.getBytes(StandardCharsets.UTF_8);
			byte[] body = ("{\"model\":\"" + MODEL + "\",\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}")
				.getBytes(StandardCharsets.UTF_8);

			var response = fixture.post("/v1/chat/completions", body, MediaType.APPLICATION_JSON, Map.of(),
					"completion-settlement-failure");

			assertEquals(HttpStatus.BAD_GATEWAY, response.getStatusCode());
			await(fixture.recordings.closed, "completion settlement failure recording close");
			String billingCallId = fixture.ledger.reservations.getFirst().id();
			assertEquals(RecordingLedger.State.RESERVED, fixture.ledger.states.get(billingCallId));
			assertTrue(fixture.ledger.pendingReasons.isEmpty());
			assertTrue(fixture.ledger.released.isEmpty());
			assertEquals(InMemoryIdempotencyStore.State.UNKNOWN,
					fixture.idempotency.snapshot("completion-settlement-failure").state);
			assertEquals(List.of(RecordingOutcome.INCOMPLETE), fixture.recordings.outcomes);
			assertEquals(List.of(false), fixture.chain.finished);
		}
	}

	@Test
	void streamSettlementArithmeticFailureKeepsReservationAndCompletesIdempotencyAndRecording() throws Exception {
		try (var fixture = new Fixture(null)) {
			fixture.controller.recordingStore(fixture.recordings);
			fixture.meter.overflowExtract = true;
			fixture.provider.streamLines = List.of("data: {\"choices\":[{\"delta\":{\"content\":\"hi\"}}],"
					+ "\"usage\":{\"prompt_tokens\":3,\"completion_tokens\":2}}\n\n", "data: [DONE]\n\n");
			var response = fixture.post("/v1/chat/completions", chatStreamBody().getBytes(StandardCharsets.UTF_8),
					MediaType.APPLICATION_JSON, Map.of(), "stream-settlement-arithmetic-failure");

			assertEquals(HttpStatus.OK, response.getStatusCode());
			assertTrue(response.getBodyAsString().block().contains("[DONE]"));
			await(fixture.recordings.closed, "arithmetic failure recording close");
			String billingCallId = fixture.ledger.reservations.getFirst().id();
			assertEquals(RecordingLedger.State.RESERVED, fixture.ledger.states.get(billingCallId));
			assertTrue(fixture.ledger.pendingReasons.isEmpty());
			assertTrue(fixture.ledger.released.isEmpty());
			assertEquals(InMemoryIdempotencyStore.State.UNKNOWN,
					fixture.idempotency.snapshot("stream-settlement-arithmetic-failure").state);
			assertEquals(List.of(RecordingOutcome.COMPLETE), fixture.recordings.outcomes);
			assertEquals(0, fixture.provider.streamCancels.get(), "normal EOF must not cancel the transport");
		}
	}

	@Test
	void completionSuccessWithoutBillingOrUsageCompletesTheIdempotencyClaim() throws Exception {
		try (var fixture = new Fixture(null)) {
			fixture.controller.recordingStore(fixture.recordings);
			fixture.controller.billingPack(null, null, null);
			fixture.provider.responseBytes = "{}".getBytes(StandardCharsets.UTF_8);
			byte[] body = ("{\"model\":\"" + MODEL + "\",\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}")
				.getBytes(StandardCharsets.UTF_8);

			var response = fixture.post("/v1/chat/completions", body, MediaType.APPLICATION_JSON, Map.of(),
					"complete-without-billing");

			assertEquals(HttpStatus.OK, response.getStatusCode());
			await(fixture.recordings.closed, "billing-disabled completion recording close");
			assertEquals(InMemoryIdempotencyStore.State.COMPLETED,
					fixture.idempotency.snapshot("complete-without-billing").state);
		}
	}

	@Test
	void completionTimeoutWithoutBillingKeepsTheIdempotencyClaimUnknown() throws Exception {
		try (var fixture = new Fixture(null)) {
			fixture.controller.recordingStore(fixture.recordings);
			fixture.controller.billingPack(null, null, null);
			fixture.provider.failure = new UpstreamTimeoutException("no response headers");
			byte[] body = ("{\"model\":\"" + MODEL + "\",\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}")
				.getBytes(StandardCharsets.UTF_8);

			var response = fixture.post("/v1/chat/completions", body, MediaType.APPLICATION_JSON, Map.of(),
					"complete-timeout-without-billing");

			assertEquals(HttpStatus.BAD_GATEWAY, response.getStatusCode());
			await(fixture.recordings.closed, "billing-disabled completion timeout recording close");
			assertEquals(InMemoryIdempotencyStore.State.UNKNOWN,
					fixture.idempotency.snapshot("complete-timeout-without-billing").state);
		}
	}

	@Test
	void streamTimeoutWithoutBillingKeepsTheIdempotencyClaimUnknown() throws Exception {
		try (var fixture = new Fixture(null)) {
			fixture.controller.recordingStore(fixture.recordings);
			fixture.controller.billingPack(null, null, null);
			fixture.provider.failure = new UpstreamTimeoutException("no response headers");

			var response = fixture.post("/v1/chat/completions", chatStreamBody().getBytes(StandardCharsets.UTF_8),
					MediaType.APPLICATION_JSON, Map.of(), "stream-timeout-without-billing");

			assertEquals(HttpStatus.BAD_GATEWAY, response.getStatusCode());
			await(fixture.recordings.closed, "billing-disabled stream timeout recording close");
			assertEquals(InMemoryIdempotencyStore.State.UNKNOWN,
					fixture.idempotency.snapshot("stream-timeout-without-billing").state);
		}
	}

	@Test
	void streamDoneWithoutUsagePendsAndRecordsIdempotencyUnknown() throws Exception {
		try (var fixture = new Fixture(null)) {
			fixture.controller.recordingStore(fixture.recordings);
			fixture.provider.streamLines = List.of("data: {\"choices\":[{\"delta\":{\"content\":\"hi\"}}]}\n\n",
					"data: [DONE]\n\n");

			var response = fixture.post("/v1/chat/completions", chatStreamBody().getBytes(StandardCharsets.UTF_8),
					MediaType.APPLICATION_JSON, Map.of(), "stream-done-no-usage-key");

			assertEquals(HttpStatus.OK, response.getStatusCode());
			assertTrue(response.getBodyAsString().block().contains("[DONE]"));
			await(fixture.recordings.closed, "stream recording close");
			assertEquals(RecordingLedger.State.PENDING_VERIFY,
					fixture.ledger.states.get(fixture.ledger.reservations.getFirst().id()));
			assertTrue(fixture.ledger.settledNano.isEmpty());
			assertTrue(fixture.ledger.settledTokens.isEmpty());
			assertTrue(fixture.ledger.released.isEmpty());
			assertFalse(fixture.meter.lastEvidence.known());
			assertEquals(InMemoryIdempotencyStore.State.UNKNOWN,
					fixture.idempotency.snapshot("stream-done-no-usage-key").state);
			assertEquals(List.of(RecordingOutcome.COMPLETE), fixture.recordings.outcomes);
			assertEquals(0, fixture.provider.streamCancels.get(), "normal EOF must not cancel the transport");
		}
	}

	@Test
	void streamFailureBeforeFirstBytePendsBecauseTheRequestMayHaveBeenSent() throws Exception {
		try (var fixture = new Fixture(null)) {
			fixture.controller.recordingStore(fixture.recordings);
			fixture.provider.failure = new UpstreamTimeoutException("no response headers");

			var response = fixture.post("/v1/chat/completions", chatStreamBody().getBytes(StandardCharsets.UTF_8),
					MediaType.APPLICATION_JSON, Map.of(), "stream-header-timeout");

			assertEquals(HttpStatus.BAD_GATEWAY, response.getStatusCode());
			assertEquals(1, fixture.provider.calls.get());
			await(fixture.recordings.closed, "timed-out stream recording close");
			assertEquals(RecordingLedger.State.PENDING_VERIFY,
					fixture.ledger.states.get(fixture.ledger.reservations.getFirst().id()));
			assertTrue(fixture.ledger.released.isEmpty());
			assertEquals(InMemoryIdempotencyStore.State.UNKNOWN,
					fixture.idempotency.snapshot("stream-header-timeout").state);
		}
	}

	@Test
	void streamConnectFailureStillReleasesBecauseNonDeliveryIsProven() throws Exception {
		try (var fixture = new Fixture(null)) {
			fixture.controller.recordingStore(fixture.recordings);
			fixture.provider.failure = new RuntimeException(new ConnectException("refused"));

			var response = fixture.post("/v1/chat/completions", chatStreamBody().getBytes(StandardCharsets.UTF_8),
					MediaType.APPLICATION_JSON, Map.of(), "stream-connect-failure");

			assertEquals(HttpStatus.BAD_GATEWAY, response.getStatusCode());
			assertEquals(1, fixture.provider.calls.get());
			await(fixture.recordings.closed, "connect-failed stream recording close");
			assertEquals(RecordingLedger.State.RELEASED,
					fixture.ledger.states.get(fixture.ledger.reservations.getFirst().id()));
			assertFalse(fixture.ledger.released.isEmpty());
			assertEquals(InMemoryIdempotencyStore.State.COMPLETED,
					fixture.idempotency.snapshot("stream-connect-failure").state);
		}
	}

	@Test
	void completionTimeoutBeforeResponsePendsBecauseTheRequestMayHaveBeenSent() throws Exception {
		try (var fixture = new Fixture(null)) {
			fixture.controller.recordingStore(fixture.recordings);
			fixture.provider.failure = new UpstreamTimeoutException("no response headers");
			byte[] body = ("{\"model\":\"" + MODEL + "\",\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}")
				.getBytes(StandardCharsets.UTF_8);

			var response = fixture.post("/v1/chat/completions", body, MediaType.APPLICATION_JSON, Map.of(),
					"complete-header-timeout");

			assertEquals(HttpStatus.BAD_GATEWAY, response.getStatusCode());
			assertEquals(1, fixture.provider.calls.get());
			await(fixture.recordings.closed, "timed-out completion recording close");
			assertEquals(RecordingLedger.State.PENDING_VERIFY,
					fixture.ledger.states.get(fixture.ledger.reservations.getFirst().id()));
			assertTrue(fixture.ledger.released.isEmpty());
			assertEquals(InMemoryIdempotencyStore.State.UNKNOWN,
					fixture.idempotency.snapshot("complete-header-timeout").state);
		}
	}

	@Test
	void completionConnectFailureStillReleasesBecauseNonDeliveryIsProven() throws Exception {
		try (var fixture = new Fixture(null)) {
			fixture.controller.recordingStore(fixture.recordings);
			fixture.provider.failure = new RuntimeException(new ConnectException("refused"));
			byte[] body = ("{\"model\":\"" + MODEL + "\",\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}")
				.getBytes(StandardCharsets.UTF_8);

			var response = fixture.post("/v1/chat/completions", body, MediaType.APPLICATION_JSON, Map.of(),
					"complete-connect-failure");

			assertEquals(HttpStatus.BAD_GATEWAY, response.getStatusCode());
			assertEquals(1, fixture.provider.calls.get());
			await(fixture.recordings.closed, "connect-failed completion recording close");
			assertEquals(RecordingLedger.State.RELEASED,
					fixture.ledger.states.get(fixture.ledger.reservations.getFirst().id()));
			assertFalse(fixture.ledger.released.isEmpty());
			assertEquals(InMemoryIdempotencyStore.State.COMPLETED,
					fixture.idempotency.snapshot("complete-connect-failure").state);
		}
	}

	@ParameterizedTest(name = "{0} after DONE onNext with known usage={1} keeps recording incomplete")
	@MethodSource("terminalWriteFailures")
	void downstreamFailureAfterDoneBufferOnNextKeepsRecordingIncomplete(TerminalWriteFailure failure,
			boolean usageKnown) throws Exception {
		try (var fixture = new Fixture(null)) {
			fixture.controller.recordingStore(fixture.recordings);
			fixture.provider.honorDemand = true;
			fixture.provider.holdOpen = true;
			fixture.provider.streamLines = List.of(
					"data: {\"choices\":[{\"delta\":{\"content\":\"hi\"}}]"
							+ (usageKnown ? ",\"usage\":{\"prompt_tokens\":3,\"completion_tokens\":2}" : "") + "}\n\n",
					"data: [DONE]\n\n");
			String key = "stream-done-write-" + failure.name().toLowerCase(Locale.ROOT) + "-" + usageKnown;
			var request = MockServerHttpRequest.post("/v1/chat/completions")
				.contentType(MediaType.APPLICATION_JSON)
				.header("Authorization", "Bearer test-token")
				.header("Idempotency-Key", key)
				.body(chatStreamBody());
			var response = new MockServerHttpResponse();
			var deliveredBuffers = new AtomicInteger();
			var doneBufferDelivered = new CountDownLatch(1);
			response.setWriteHandler(body -> Mono.create(sink -> body.subscribe(new BaseSubscriber<DataBuffer>() {
				@Override
				protected void hookOnSubscribe(Subscription subscription) {
					sink.onCancel(subscription::cancel);
					subscription.request(1);
				}

				@Override
				protected void hookOnNext(DataBuffer buffer) {
					DataBufferUtils.release(buffer);
					if (deliveredBuffers.incrementAndGet() == 1) {
						request(1);
						return;
					}
					doneBufferDelivered.countDown();
					if (failure == TerminalWriteFailure.ERROR) {
						sink.error(new IOException("client closed during DONE write"));
						cancel();
					}
				}

				@Override
				protected void hookOnComplete() {
					sink.success();
				}

				@Override
				protected void hookOnError(Throwable error) {
					sink.error(error);
				}
			})));
			if (failure == TerminalWriteFailure.CANCEL) {
				var subscription = fixture.handler.handle(request, response).subscribe();
				try {
					assertTrue(doneBufferDelivered.await(5, TimeUnit.SECONDS), "DONE buffer reaches onNext");
				}
				finally {
					subscription.dispose();
				}
			}
			else {
				assertThrows(RuntimeException.class,
						() -> fixture.handler.handle(request, response).block(Duration.ofSeconds(10)));
				assertTrue(doneBufferDelivered.await(5, TimeUnit.SECONDS), "DONE buffer reaches onNext before error");
			}

			await(fixture.chain.finalized, "failed stream settlement");
			await(fixture.recordings.closed, "failed stream recording close");
			assertEquals(2, deliveredBuffers.get());
			assertEquals(1, fixture.provider.streamCancels.get(), "downstream failure reaches the transport");
			assertEquals(usageKnown ? RecordingLedger.State.SETTLED : RecordingLedger.State.PENDING_VERIFY,
					fixture.ledger.states.get(fixture.ledger.reservations.getFirst().id()));
			assertEquals(usageKnown, fixture.meter.lastEvidence.known());
			assertEquals(usageKnown ? InMemoryIdempotencyStore.State.COMPLETED : InMemoryIdempotencyStore.State.UNKNOWN,
					fixture.idempotency.snapshot(key).state);
			assertEquals(List.of(RecordingOutcome.INCOMPLETE), fixture.recordings.outcomes);
			assertEquals(List.of(false), fixture.chain.finished);
		}
	}

	private static Stream<Arguments> terminalWriteFailures() {
		return Stream.of(Arguments.of(TerminalWriteFailure.CANCEL, true),
				Arguments.of(TerminalWriteFailure.CANCEL, false), Arguments.of(TerminalWriteFailure.ERROR, true),
				Arguments.of(TerminalWriteFailure.ERROR, false));
	}

	@Test
	void cancellationAfterDoneSeenButBeforeDoneWritePendsAndKeepsRecordingIncomplete() throws Exception {
		try (var fixture = new Fixture(null)) {
			fixture.controller.recordingStore(fixture.recordings);
			fixture.provider.honorDemand = true;
			fixture.provider.holdOpen = true;
			fixture.provider.streamLines = List.of("data: {\"choices\":[{\"delta\":{\"content\":\"hi\"}}]}\n\n",
					"data: [DONE]\n\n");
			fixture.chain.finalized = new CountDownLatch(1);
			var request = MockServerHttpRequest.post("/v1/chat/completions")
				.contentType(MediaType.APPLICATION_JSON)
				.header("Authorization", "Bearer test-token")
				.header("Idempotency-Key", "stream-done-cancel-key")
				.body(chatStreamBody());
			var response = new MockServerHttpResponse();
			var deliveredBuffers = new AtomicInteger();
			var firstBufferDelivered = new CountDownLatch(1);
			response.setWriteHandler(body -> Mono.create(sink -> body.subscribe(new BaseSubscriber<DataBuffer>() {
				@Override
				protected void hookOnSubscribe(Subscription subscription) {
					sink.onCancel(subscription::cancel);
					subscription.request(1);
				}

				@Override
				protected void hookOnNext(DataBuffer buffer) {
					deliveredBuffers.incrementAndGet();
					DataBufferUtils.release(buffer);
					firstBufferDelivered.countDown();
				}

				@Override
				protected void hookOnComplete() {
					sink.success();
				}

				@Override
				protected void hookOnError(Throwable error) {
					sink.error(error);
				}
			})));
			var subscription = fixture.handler.handle(request, response).subscribe();
			try {
				assertTrue(firstBufferDelivered.await(5, TimeUnit.SECONDS), "first data buffer delivered");
				assertTrue(fixture.provider.doneFrameDelivered.await(5, TimeUnit.SECONDS),
						"the upstream terminator is processed");
				assertEquals(1, deliveredBuffers.get(), "the DONE buffer must still be withheld from the client");
			}
			finally {
				subscription.dispose();
			}

			await(fixture.chain.finalized, "cancelled stream settlement");
			await(fixture.recordings.closed, "cancelled stream recording close");
			assertEquals(1, fixture.provider.streamCancels.get(), "client cancellation reaches the transport");
			assertEquals(RecordingLedger.State.PENDING_VERIFY,
					fixture.ledger.states.get(fixture.ledger.reservations.getFirst().id()));
			assertEquals(InMemoryIdempotencyStore.State.UNKNOWN,
					fixture.idempotency.snapshot("stream-done-cancel-key").state);
			assertEquals(List.of(RecordingOutcome.INCOMPLETE), fixture.recordings.outcomes);
		}
	}

	@Test
	void cancellationBeforeDoneWriteStillSettlesAuthoritativeUsage() throws Exception {
		try (var fixture = new Fixture(null)) {
			fixture.controller.recordingStore(fixture.recordings);
			fixture.provider.honorDemand = true;
			fixture.provider.holdOpen = true;
			fixture.provider.streamLines = List.of("data: {\"choices\":[{\"delta\":{\"content\":\"hi\"}}],"
					+ "\"usage\":{\"prompt_tokens\":3,\"completion_tokens\":2}}\n\n", "data: [DONE]\n\n");
			fixture.chain.finalized = new CountDownLatch(1);
			var request = MockServerHttpRequest.post("/v1/chat/completions")
				.contentType(MediaType.APPLICATION_JSON)
				.header("Authorization", "Bearer test-token")
				.header("Idempotency-Key", "stream-known-usage-cancel-key")
				.body(chatStreamBody());
			var response = new MockServerHttpResponse();
			var firstBufferDelivered = new CountDownLatch(1);
			response.setWriteHandler(body -> Mono.create(sink -> body.subscribe(new BaseSubscriber<DataBuffer>() {
				@Override
				protected void hookOnSubscribe(Subscription subscription) {
					sink.onCancel(subscription::cancel);
					subscription.request(1);
				}

				@Override
				protected void hookOnNext(DataBuffer buffer) {
					DataBufferUtils.release(buffer);
					firstBufferDelivered.countDown();
				}

				@Override
				protected void hookOnComplete() {
					sink.success();
				}

				@Override
				protected void hookOnError(Throwable error) {
					sink.error(error);
				}
			})));
			var subscription = fixture.handler.handle(request, response).subscribe();
			try {
				assertTrue(firstBufferDelivered.await(5, TimeUnit.SECONDS), "first data buffer delivered");
				assertTrue(fixture.provider.doneFrameDelivered.await(5, TimeUnit.SECONDS),
						"the upstream terminator is processed");
			}
			finally {
				subscription.dispose();
			}

			await(fixture.chain.finalized, "cancelled stream settlement");
			await(fixture.recordings.closed, "cancelled stream recording close");
			assertEquals(1, fixture.provider.streamCancels.get(), "client cancellation reaches the transport");
			assertEquals(RecordingLedger.State.SETTLED,
					fixture.ledger.states.get(fixture.ledger.reservations.getFirst().id()));
			assertEquals(InMemoryIdempotencyStore.State.COMPLETED,
					fixture.idempotency.snapshot("stream-known-usage-cancel-key").state);
			assertEquals(List.of(RecordingOutcome.INCOMPLETE), fixture.recordings.outcomes);
		}
	}

	@Test
	void transcriptionTerminalAccountingAndRecordingRunOffTheNettyCompletionThread() throws Exception {
		byte[] spool = multipart(pattern(4096, 43), "terminal thread probe");
		try (var fixture = new Fixture(null)) {
			fixture.controller.recordingStore(fixture.recordings);
			var response = postTranscription(fixture, spool, "transcription-thread-key");

			assertEquals(HttpStatus.OK, response.getStatusCode());
			await(fixture.recordings.closed, "transcription recording close");
			assertBoundedElastic(fixture.ledger.terminalThreads, "transcription billing");
			assertBoundedElastic(fixture.idempotency.terminalThreads, "transcription idempotency");
			assertBoundedElastic(fixture.recordings.finishThreads, "transcription recording finish");
			assertBoundedElastic(fixture.recordings.closeThreads, "transcription recording close");
		}
	}

	@Test
	void streamCancellationFinalizesOffTheNettyCancelThreadAndCancelsTransport() throws Exception {
		try (var fixture = new Fixture(null)) {
			fixture.controller.recordingStore(fixture.recordings);
			fixture.provider.streamLines = List.of("data: {\"choices\":[{\"delta\":{\"content\":\"hi\"}}]}\n\n");
			fixture.provider.holdOpen = true;
			fixture.chain.finalized = new CountDownLatch(1);
			var request = MockServerHttpRequest.post("/v1/chat/completions")
				.contentType(MediaType.APPLICATION_JSON)
				.header("Authorization", "Bearer test-token")
				.header("Idempotency-Key", "stream-cancel-key")
				.body(chatStreamBody());
			var response = new MockServerHttpResponse();
			var subscription = new AtomicReference<reactor.core.Disposable>();
			subscription.set(fixture.handler.handle(request, response).subscribe());
			assertTrue(fixture.provider.streamEntered.await(5, TimeUnit.SECONDS), "upstream stream starts");
			assertTrue(fixture.provider.firstFrameDelivered.await(5, TimeUnit.SECONDS), "first frame delivered");

			Thread cancelThread = Thread.ofPlatform().name("netty-cancel-test").unstarted(subscription.get()::dispose);
			cancelThread.start();
			cancelThread.join(5000);

			await(fixture.chain.finalized, "cancelled stream settlement");
			await(fixture.recordings.closed, "cancelled stream recording close");
			assertEquals(1, fixture.provider.streamCancels.get(), "client cancellation reaches the transport");
			assertEquals(RecordingLedger.State.PENDING_VERIFY,
					fixture.ledger.states.get(fixture.ledger.reservations.getFirst().id()));
			assertEquals(InMemoryIdempotencyStore.State.UNKNOWN,
					fixture.idempotency.snapshot("stream-cancel-key").state);
			assertBoundedElastic(fixture.ledger.terminalThreads, "cancelled stream billing");
			assertBoundedElastic(fixture.idempotency.terminalThreads, "cancelled stream idempotency");
			assertBoundedElastic(fixture.recordings.closeThreads, "cancelled stream recording close");
		}
	}

	private static Stream<Arguments> audioEndpoints() {
		return Arrays.stream(AudioEndpoint.values()).map(Arguments::of);
	}

	private static Stream<Arguments> admissionCases() {
		return Arrays.stream(AudioEndpoint.values())
			.flatMap(endpoint -> Arrays.stream(AdmissionRejection.values())
				.map(rejection -> Arguments.of(endpoint, rejection)));
	}

	private static MockServerHttpResponse postSpeech(Fixture fixture, String body, String key) {
		return fixture.post("/v1/audio/speech", body.getBytes(StandardCharsets.UTF_8), MediaType.APPLICATION_JSON,
				Map.of(), key);
	}

	private static MockServerHttpResponse postTranscription(Fixture fixture, byte[] spool, String key) {
		return fixture.post("/v1/audio/transcriptions", spool, MediaType.parseMediaType(MULTIPART_TYPE), Map.of(), key);
	}

	private static MockServerHttpResponse post(Fixture fixture, AudioEndpoint endpoint, byte[] spool, String key) {
		if (endpoint == AudioEndpoint.SPEECH) {
			return postSpeech(fixture, speechBody("audio lifecycle"), key);
		}
		return postTranscription(fixture, spool, key);
	}

	private static String speechBody(String input) {
		return "{\"model\":\"" + MODEL + "\",\"input\":\"" + input + "\",\"voice\":\"alloy\","
				+ "\"response_format\":\"mp3\"}";
	}

	private static String chatStreamBody() {
		return "{\"model\":\"" + MODEL + "\",\"stream\":true,"
				+ "\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}";
	}

	private static void await(CountDownLatch event, String description) {
		try {
			assertTrue(event.await(5, TimeUnit.SECONDS), description + " must complete");
		}
		catch (InterruptedException error) {
			Thread.currentThread().interrupt();
			throw new AssertionError(error);
		}
	}

	private static void assertBoundedElastic(List<String> threads, String operation) {
		assertFalse(threads.isEmpty(), operation + " must be observed");
		assertTrue(threads.stream().allMatch(name -> name.startsWith("boundedElastic-")),
				operation + " must run on boundedElastic, observed " + threads);
	}

	private static byte[] multipart(byte[] audio, String prompt) {
		ByteArrayOutputStream out = new ByteArrayOutputStream();
		out.writeBytes(("--" + BOUNDARY + "\r\n").getBytes(StandardCharsets.UTF_8));
		out.writeBytes("Content-Disposition: form-data; name=\"model\"\r\n\r\n".getBytes(StandardCharsets.UTF_8));
		out.writeBytes(MODEL.getBytes(StandardCharsets.UTF_8));
		out.writeBytes(("\r\n--" + BOUNDARY + "\r\n").getBytes(StandardCharsets.UTF_8));
		out.writeBytes("Content-Disposition: form-data; name=\"prompt\"\r\n\r\n".getBytes(StandardCharsets.UTF_8));
		out.writeBytes(prompt.getBytes(StandardCharsets.UTF_8));
		out.writeBytes(("\r\n--" + BOUNDARY + "\r\n").getBytes(StandardCharsets.UTF_8));
		out.writeBytes(("Content-Disposition: form-data; name=\"file\"; filename=\"audio.wav\"\r\n"
				+ "Content-Type: audio/wav\r\n\r\n")
			.getBytes(StandardCharsets.UTF_8));
		out.writeBytes(audio);
		out.writeBytes(("\r\n--" + BOUNDARY + "--\r\n").getBytes(StandardCharsets.UTF_8));
		return out.toByteArray();
	}

	private static byte[] pattern(int length, int seed) {
		byte[] bytes = new byte[length];
		for (int i = 0; i < length; i++) {
			bytes[i] = (byte) ((i + seed) % 251);
		}
		return bytes;
	}

	private static byte[] allByteValues() {
		byte[] bytes = new byte[256];
		for (int i = 0; i < bytes.length; i++) {
			bytes[i] = (byte) i;
		}
		return bytes;
	}

	private static String sha256(byte[] bytes) throws Exception {
		return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
	}

	private enum AudioEndpoint {

		SPEECH("/v1/audio/speech", "speech"), TRANSCRIPTIONS("/v1/audio/transcriptions", "transcriptions");

		private final String path;

		private final String wireName;

		AudioEndpoint(String path, String wireName) {
			this.path = path;
			this.wireName = wireName;
		}

		String path() {
			return path;
		}

		String wireName() {
			return wireName;
		}

	}

	private enum AdmissionRejection {

		MISSING_PRICE, STRICT_BUDGET, INSUFFICIENT_FUNDS

	}

	private enum SetupFailure {

		HEADER_POLICY, FORWARD_PLAN, RECORDING_OPEN, RECORDING_APPEND, TRANSCRIPTION_RECORDING_OPEN,
		TRANSCRIPTION_RECORDING_APPEND, STREAM_TRANSCODER

	}

	private enum TerminalWriteFailure {

		CANCEL, ERROR

	}

	// ---------- controlled provider ----------

	private static final class CapturingProvider implements UpstreamProvider {

		final List<UpstreamRequest> requests = new CopyOnWriteArrayList<>();

		final AtomicInteger calls = new AtomicInteger();

		volatile byte[] responseBytes = allByteValues();

		volatile RuntimeException failure;

		volatile RuntimeException firstFailure;

		volatile byte[] capturedBody = new byte[0];

		volatile long capturedLength;

		volatile List<String> streamLines = List.of();

		volatile boolean holdOpen;

		volatile boolean honorDemand;

		final AtomicInteger streamCancels = new AtomicInteger();

		final CountDownLatch streamEntered = new CountDownLatch(1);

		final CountDownLatch firstFrameDelivered = new CountDownLatch(1);

		final CountDownLatch doneFrameDelivered = new CountDownLatch(1);

		UpstreamRequest last() {
			return requests.get(requests.size() - 1);
		}

		@Override
		public String id() {
			return "audio-controlled";
		}

		@Override
		public Flow.Publisher<String> streamRaw(UpstreamRequest request, HeaderListener listener) {
			requests.add(request);
			int call = calls.incrementAndGet();
			streamEntered.countDown();
			List<String> lines = streamLines;
			RuntimeException upstreamFailure = call == 1 && firstFailure != null ? firstFailure : failure;
			boolean stayOpen = holdOpen;
			return subscriber -> subscriber.onSubscribe(new Flow.Subscription() {
				private final AtomicBoolean started = new AtomicBoolean();

				private final AtomicLong demand = new AtomicLong();

				private volatile boolean cancelled;

				@Override
				public void request(long n) {
					if (n <= 0) {
						throw new IllegalArgumentException("non-positive demand");
					}
					demand.addAndGet(n);
					if (!started.compareAndSet(false, true)) {
						return;
					}
					boolean demandDriven = honorDemand;
					Thread.ofPlatform().name("netty-completion-test").unstarted(() -> {
						listener.onHeaders(200, Map.of());
						int index = 0;
						while (index < lines.size()) {
							if (demandDriven) {
								synchronized (this) {
									while (!cancelled && index >= demand.get()) {
										try {
											wait();
										}
										catch (InterruptedException error) {
											Thread.currentThread().interrupt();
											return;
										}
									}
								}
							}
							if (cancelled) {
								return;
							}
							String line = lines.get(index++);
							subscriber.onNext(line);
							firstFrameDelivered.countDown();
							if (line.contains("[DONE]")) {
								doneFrameDelivered.countDown();
							}
						}
						if (cancelled || stayOpen) {
							return;
						}
						if (upstreamFailure != null) {
							subscriber.onError(upstreamFailure);
						}
						else {
							subscriber.onComplete();
						}
					}).start();
				}

				@Override
				public void cancel() {
					synchronized (this) {
						cancelled = true;
						notifyAll();
					}
					streamCancels.incrementAndGet();
				}
			});
		}

		@Override
		public void streamRawBlocking(UpstreamRequest request, ChunkSink sink) {
			throw new UnsupportedOperationException();
		}

		@Override
		public String completeRaw(UpstreamRequest request, HeaderListener listener) {
			requests.add(request);
			int call = calls.incrementAndGet();
			listener.onHeaders(200, Map.of());
			RuntimeException upstreamFailure = call == 1 && firstFailure != null ? firstFailure : failure;
			if (upstreamFailure != null) {
				throw upstreamFailure;
			}
			return new String(responseBytes, StandardCharsets.ISO_8859_1);
		}

		@Override
		public byte[] fetchRaw(UpstreamRequest request) {
			requests.add(request);
			calls.incrementAndGet();
			capturedLength = request.bodyLength();
			capturedBody = capture(request.body());
			if (failure != null) {
				throw failure;
			}
			return TRANSCRIPTION_RESPONSE;
		}

		@Override
		public CompletableFuture<byte[]> fetchRawAsync(UpstreamRequest request) {
			var result = new CompletableFuture<byte[]>();
			Thread.ofPlatform().name("netty-completion-test").unstarted(() -> {
				try {
					result.complete(fetchRaw(request));
				}
				catch (Throwable error) {
					result.completeExceptionally(error);
				}
			}).start();
			return result;
		}

		private static byte[] capture(ByteStream body) {
			ByteArrayOutputStream out = new ByteArrayOutputStream();
			CountDownLatch done = new CountDownLatch(1);
			AtomicReference<Throwable> failure = new AtomicReference<>();
			body.subscribe(new Flow.Subscriber<>() {
				@Override
				public void onSubscribe(Flow.Subscription subscription) {
					subscription.request(Long.MAX_VALUE);
				}

				@Override
				public void onNext(ByteBuffer buffer) {
					byte[] bytes = new byte[buffer.remaining()];
					buffer.get(bytes);
					out.writeBytes(bytes);
				}

				@Override
				public void onError(Throwable throwable) {
					failure.set(throwable);
					done.countDown();
				}

				@Override
				public void onComplete() {
					done.countDown();
				}
			});
			try {
				assertTrue(done.await(5, TimeUnit.SECONDS), "the spooled body stream completes");
			}
			catch (InterruptedException error) {
				Thread.currentThread().interrupt();
				throw new AssertionError(error);
			}
			if (failure.get() != null) {
				throw new IllegalStateException("could not read spooled body", failure.get());
			}
			return out.toByteArray();
		}

	}

	// ---------- controlled billing pack ----------

	private static final class RecordingLedger implements BillingLedger {

		final List<Reservation> reservations = new CopyOnWriteArrayList<>();

		final List<String> pendingReasons = new CopyOnWriteArrayList<>();

		final List<Long> settledNano = new CopyOnWriteArrayList<>();

		final List<String> settledTokens = new CopyOnWriteArrayList<>();

		final List<String> released = new CopyOnWriteArrayList<>();

		final List<String> terminalThreads = new CopyOnWriteArrayList<>();

		final Map<String, State> states = new ConcurrentHashMap<>();

		final AtomicInteger ids = new AtomicInteger();

		volatile boolean deny;

		volatile boolean failSettlement;

		volatile boolean failRelease;

		@Override
		public synchronized Reservation reserve(String tenantId, String projectId, String model, long priceVersion,
				long estimateNano) {
			if (deny) {
				return null;
			}
			Reservation reservation = new Reservation("billing-call-" + ids.incrementAndGet(), tenantId, projectId,
					model, priceVersion, estimateNano);
			reservations.add(reservation);
			states.put(reservation.id(), State.RESERVED);
			return reservation;
		}

		@Override
		public SettleResult settle(String reservationId, long actualInputTokens, long actualOutputTokens,
				Price frozen) {
			if (failSettlement) {
				throw new IllegalStateException("ledger write failed");
			}
			terminalThreads.add(Thread.currentThread().getName());
			settledTokens.add(actualInputTokens + ":" + actualOutputTokens);
			states.put(reservationId, State.SETTLED);
			return new SettleResult(reservationId, 0, 0);
		}

		@Override
		public SettleResult settleNano(String reservationId, long actualNano) {
			if (failSettlement) {
				throw new IllegalStateException("ledger write failed");
			}
			terminalThreads.add(Thread.currentThread().getName());
			settledNano.add(actualNano);
			states.put(reservationId, State.SETTLED);
			return new SettleResult(reservationId, actualNano, 0);
		}

		@Override
		public void markPendingVerify(String reservationId, String reason) {
			terminalThreads.add(Thread.currentThread().getName());
			pendingReasons.add(reason);
			states.put(reservationId, State.PENDING_VERIFY);
		}

		@Override
		public void release(String reservationId, String reason, String operatorId) {
			terminalThreads.add(Thread.currentThread().getName());
			if (failRelease) {
				throw new IllegalStateException("ledger write failed");
			}
			if (states.put(reservationId, State.RELEASED) == State.RESERVED) {
				released.add(reason);
			}
		}

		@Override
		public SettleResult settlePending(String reservationId, long actualNano, String reason, String operatorId) {
			terminalThreads.add(Thread.currentThread().getName());
			states.put(reservationId, State.SETTLED);
			return new SettleResult(reservationId, actualNano, 0);
		}

		@Override
		public void releasePending(String reservationId, String reason, String operatorId) {
			terminalThreads.add(Thread.currentThread().getName());
			states.put(reservationId, State.RELEASED);
		}

		@Override
		public List<Reservation> pendingVerifications(String tenantId) {
			return reservations.stream()
				.filter(reservation -> reservation.tenantId().equals(tenantId)
						&& states.get(reservation.id()) == State.PENDING_VERIFY)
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
			return 0;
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

		private enum State {

			RESERVED, SETTLED, PENDING_VERIFY, RELEASED

		}

	}

	private static final class AudioPriceBook implements PriceBook {

		volatile boolean missing;

		private final Price priced = new Price(7, MODEL, 0, 0, 1, 0, 0, 100_000);

		private final Price unpriced = new Price(7, MODEL, 0, 0, 1, 0, 0, 0);

		@Override
		public Price freeze(String model) {
			return missing ? unpriced : priced;
		}

		@Override
		public Optional<Price> priceFor(String model, long version) {
			return Optional.of(freeze(model));
		}

		@Override
		public List<Price> all() {
			return List.of(freeze(MODEL));
		}

	}

	/** Mirrors the audio rules without adding a test dependency on billing-sqlite. */
	private static final class AudioMeter implements BillingMeter {

		private static final long BYTES_PER_SECOND = 32_000;

		volatile BillingInput lastEstimate;

		volatile UsageEvidence lastEvidence;

		volatile long speechSecondsBound = 1;

		volatile boolean overflowEstimate;

		volatile boolean overflowExtract;

		@Override
		public Unit unitFor(String kind) {
			return "speech".equals(kind) || "transcriptions".equals(kind) ? Unit.SECONDS : Unit.TOKENS;
		}

		@Override
		public MeteredQuantity estimate(Price frozen, BillingInput input) {
			lastEstimate = input;
			if (overflowEstimate) {
				throw new ArithmeticException("billing amount exceeds long range");
			}
			if (frozen.nanoPerSecond() == 0) {
				throw new MissingPriceException(frozen.model(), frozen.version());
			}
			if (input.units() > 0) {
				return estimated(input.units(), frozen.nanoPerSecond());
			}
			if (input.bytes() <= 0) {
				return "speech".equals(input.kind()) && speechSecondsBound > 0
						? estimated(speechSecondsBound, frozen.nanoPerSecond()) : MeteredQuantity.unknown(Unit.SECONDS);
			}
			long seconds = Math.max(1, (input.bytes() + BYTES_PER_SECOND - 1) / BYTES_PER_SECOND);
			return estimated(seconds, frozen.nanoPerSecond());
		}

		@Override
		public MeteredQuantity worstCase(Price frozen, BillingInput input) {
			if (input.units() <= 0) {
				throw new StrictBoundRequiredException(frozen.model());
			}
			return estimate(frozen, input);
		}

		@Override
		public MeteredQuantity extract(Price frozen, UsageEvidence evidence, long auxQuantity, Unit auxUnit) {
			lastEvidence = evidence;
			if (overflowExtract) {
				throw new ArithmeticException("billing amount exceeds long range");
			}
			if (!evidence.known()) {
				return MeteredQuantity.unknown(auxUnit);
			}
			return new MeteredQuantity(auxUnit, auxQuantity, roundMicro(auxQuantity * frozen.nanoPerSecond()),
					MeteredQuantity.Quality.AUTHORITATIVE);
		}

		private static MeteredQuantity estimated(long seconds, long nanoPerSecond) {
			return new MeteredQuantity(Unit.SECONDS, seconds, roundMicro(seconds * nanoPerSecond),
					MeteredQuantity.Quality.ESTIMATED);
		}

		private static long roundMicro(long nano) {
			return (nano + 999) / 1000 * 1000;
		}

	}

	// ---------- controlled idempotency store ----------

	private static final class InMemoryIdempotencyStore implements IdempotencyStore {

		private final Map<String, Entry> entries = new ConcurrentHashMap<>();

		final AtomicInteger aborts = new AtomicInteger();

		final List<String> terminalThreads = new CopyOnWriteArrayList<>();

		volatile Status lastBeginStatus;

		@Override
		public synchronized BeginResult begin(String scopeKey, String idempotencyKey, String requestDigest, long ttlMs,
				long nowEpochMs) {
			String key = key(scopeKey, idempotencyKey);
			Entry current = entries.get(key);
			if (current == null || (current.state == State.COMPLETED && nowEpochMs >= current.expiresAtEpochMs)) {
				Entry fresh = new Entry(requestDigest, State.INFLIGHT, null, null, nowEpochMs + ttlMs,
						"token-" + UUID.randomUUID());
				entries.put(key, fresh);
				lastBeginStatus = Status.FRESH;
				return new BeginResult(Status.FRESH, null, null, fresh.expiresAtEpochMs, fresh.beginToken);
			}
			if (!current.digest.equals(requestDigest)) {
				lastBeginStatus = Status.MISMATCH;
				return BeginResult.observed(Status.MISMATCH, current.billingCallId, current.requestId,
						current.expiresAtEpochMs);
			}
			Status status = switch (current.state) {
				case INFLIGHT -> Status.EXISTING_INFLIGHT;
				case COMPLETED -> Status.EXISTING_COMPLETED;
				case UNKNOWN -> Status.EXISTING_UNKNOWN;
			};
			lastBeginStatus = status;
			return BeginResult.observed(status, current.billingCallId, current.requestId, current.expiresAtEpochMs);
		}

		@Override
		public synchronized void complete(String scopeKey, String idempotencyKey, String requestDigest,
				String beginToken, String billingCallId, String requestId, boolean outcomeKnown, long nowEpochMs) {
			terminalThreads.add(Thread.currentThread().getName());
			Entry entry = entries.get(key(scopeKey, idempotencyKey));
			if (entry == null || entry.state != State.INFLIGHT || !entry.digest.equals(requestDigest)
					|| !entry.beginToken.equals(beginToken)) {
				return;
			}
			entries.put(key(scopeKey, idempotencyKey),
					new Entry(entry.digest, outcomeKnown ? State.COMPLETED : State.UNKNOWN, billingCallId, requestId,
							entry.expiresAtEpochMs, entry.beginToken));
		}

		@Override
		public synchronized void abort(String scopeKey, String idempotencyKey, String requestDigest,
				String beginToken) {
			terminalThreads.add(Thread.currentThread().getName());
			Entry entry = entries.get(key(scopeKey, idempotencyKey));
			if (entry != null && entry.state == State.INFLIGHT && entry.digest.equals(requestDigest)
					&& entry.beginToken.equals(beginToken)) {
				entries.remove(key(scopeKey, idempotencyKey));
				aborts.incrementAndGet();
			}
		}

		@Override
		public synchronized int purgeExpired(long nowEpochMs) {
			int removed = 0;
			for (Map.Entry<String, Entry> item : entries.entrySet()) {
				if (item.getValue().state == State.COMPLETED && nowEpochMs >= item.getValue().expiresAtEpochMs) {
					entries.remove(item.getKey());
					removed++;
				}
			}
			return removed;
		}

		Entry snapshot(String idempotencyKey) {
			return entries.get(key("tenant", idempotencyKey));
		}

		private static String key(String scopeKey, String idempotencyKey) {
			return scopeKey + "\n" + idempotencyKey;
		}

		private record Entry(String digest, State state, String billingCallId, String requestId, long expiresAtEpochMs,
				String beginToken) {
		}

		private enum State {

			INFLIGHT, COMPLETED, UNKNOWN

		}

	}

	// ---------- controlled recording store ----------

	private static final class RecordingStoreStub implements RecordingStore {

		final List<RecordingStart> starts = new CopyOnWriteArrayList<>();

		final List<RecordedEvent> events = new CopyOnWriteArrayList<>();

		final AtomicInteger handles = new AtomicInteger();

		final AtomicInteger closes = new AtomicInteger();

		final CountDownLatch closed = new CountDownLatch(1);

		final List<String> finishThreads = new CopyOnWriteArrayList<>();

		final List<String> closeThreads = new CopyOnWriteArrayList<>();

		final List<RecordingOutcome> outcomes = new CopyOnWriteArrayList<>();

		Runnable onOpen = () -> {
		};

		volatile RuntimeException appendFailure;

		@Override
		public RecordingHandle open(RecordingStart start) {
			onOpen.run();
			starts.add(start);
			String callId = "server-call-" + handles.incrementAndGet();
			return new RecordingHandle() {
				private final AtomicBoolean terminal = new AtomicBoolean();

				@Override
				public String callId() {
					return callId;
				}

				@Override
				public void append(RecordedEvent event) {
					if (appendFailure != null) {
						throw appendFailure;
					}
					events.add(event);
				}

				@Override
				public void finish(RecordingOutcome outcome) {
					if (terminal.compareAndSet(false, true)) {
						outcomes.add(outcome);
						finishThreads.add(Thread.currentThread().getName());
					}
				}

				@Override
				public void close() {
					finish(RecordingOutcome.INCOMPLETE);
					closeThreads.add(Thread.currentThread().getName());
					closes.incrementAndGet();
					closed.countDown();
				}
			};
		}

		@Override
		public Optional<io.github.leohou0430.llmgw.recording.RecordingEntry> find(String callId) {
			return Optional.empty();
		}

		@Override
		public Optional<io.github.leohou0430.llmgw.recording.RecordingOwner> owner(String callId) {
			return Optional.empty();
		}

		@Override
		public Optional<String> read(String callId) {
			return Optional.empty();
		}

		@Override
		public boolean healthy() {
			return true;
		}

		@Override
		public int purgeExpired() {
			return 0;
		}

	}

	// ---------- controlled conversion ----------

	private static final class ControlledConversion implements ConversionService {

		volatile boolean applies = true;

		volatile RuntimeException prepareFailure;

		final AtomicInteger prepareCalls = new AtomicInteger();

		final FakePrepared prepared = new FakePrepared();

		@Override
		public boolean applies(Route route) {
			return applies;
		}

		@Override
		public PreparedConversion prepare(ParsedRequest parsed, Route route, String tenantId, String projectId,
				DegradationGrant grant) {
			prepareCalls.incrementAndGet();
			if (prepareFailure != null) {
				throw prepareFailure;
			}
			return prepared;
		}

		@Override
		public String errorJson(ProtocolKind kind, CapabilityException error) {
			return "{\"error\":{\"message\":\"conversion rejected\",\"type\":\"invalid_request_error\"}}";
		}

	}

	private static final class FakePrepared implements PreparedConversion {

		final AtomicInteger closeCalls = new AtomicInteger();

		final CountDownLatch closed = new CountDownLatch(1);

		volatile RuntimeException transcoderFailure;

		@Override
		public String upstreamJson() {
			return speechBody("converted");
		}

		@Override
		public String upstreamPath() {
			return "/audio/speech";
		}

		@Override
		public String transcodeResponse(String upstreamJson) {
			return upstreamJson;
		}

		@Override
		public StreamTranscoder newStreamTranscoder() {
			if (transcoderFailure != null) {
				throw transcoderFailure;
			}
			throw new UnsupportedOperationException();
		}

		@Override
		public void close() {
			closeCalls.incrementAndGet();
			closed.countDown();
		}

	}

	// ---------- HTTP harness ----------

	@Configuration(proxyBeanMethods = false)
	static class WebConfig extends WebFluxConfigurationSupport {

	}

	private static final class RecordingChain implements GovernanceChain {

		final List<Boolean> finished = new CopyOnWriteArrayList<>();

		final AtomicInteger cacheLookups = new AtomicInteger();

		volatile CountDownLatch finalized = new CountDownLatch(1);

		volatile Optional<String> cacheHit = Optional.empty();

		@Override
		public GatewayDecision enter(String token, ParsedRequest request, Route target) {
			return GatewayDecision.allow("tenant", request, target).withScope("tenant", "tenant");
		}

		@Override
		public Optional<String> lookupCache(String key, ParsedRequest request) {
			cacheLookups.incrementAndGet();
			return cacheHit;
		}

		@Override
		public void cache(String key, ParsedRequest request, String body) {
		}

		@Override
		public void finish(GatewayContext context, boolean success) {
			finished.add(success);
			finalized.countDown();
		}

		@Override
		public Map<String, Object> snapshot() {
			return Map.of();
		}

	}

	private static byte[] bodyBytes(MockServerHttpResponse response) {
		DataBuffer joined = java.util.Objects
			.requireNonNull(DataBufferUtils.join(response.getBody()).block(Duration.ofSeconds(2)));
		byte[] bytes = new byte[joined.readableByteCount()];
		joined.read(bytes);
		DataBufferUtils.release(joined);
		return bytes;
	}

	private static final class Fixture implements AutoCloseable {

		final CapturingProvider provider = new CapturingProvider();

		final RecordingLedger ledger = new RecordingLedger();

		final AudioPriceBook prices = new AudioPriceBook();

		final AudioMeter meter = new AudioMeter();

		final InMemoryIdempotencyStore idempotency = new InMemoryIdempotencyStore();

		final RecordingStoreStub recordings = new RecordingStoreStub();

		final RecordingChain chain = new RecordingChain();

		final GatewayProperties properties = new GatewayProperties();

		volatile RuntimeException headerFailure;

		volatile RuntimeException planFailure;

		volatile List<Route> fallbacks = List.of();

		final AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext();

		final HttpHandler handler;

		final WebfluxGatewayController controller;

		final Path spoolRoot;

		Fixture(ConversionService conversion) throws IOException {
			this.spoolRoot = directory.resolve("audio-spool-" + UUID.randomUUID());
			properties.setMaxConcurrentRequests(10);
			properties.getBilling().setEnabled(true);
			properties.getUpstream().setHeartbeatIntervalMs(0);
			properties.getUpstream().getRetry().setAttempts(1);

			Route route = new Route("audio-route", "*", MODEL, TARGET_MODEL, "http://unused", "sk-test", "", 1,
					List.of(), "");
			Router router = new Router() {
				@Override
				public Route resolve(String model) {
					return route;
				}

				@Override
				public Route resolve(ProtocolKind kind, String model) {
					return route;
				}

				@Override
				public Route byId(String id) {
					return route;
				}

				@Override
				public List<Route> fallbacks(Route primary) {
					if (planFailure != null) {
						throw planFailure;
					}
					return fallbacks;
				}

				@Override
				public List<Route> all() {
					return List.of(route);
				}
			};
			HeaderPolicy headers = new HeaderPolicy() {
				@Override
				public Map<String, String> toUpstream(ProtocolKind kind, Map<String, String> values) {
					if (headerFailure != null) {
						throw headerFailure;
					}
					return Map.copyOf(values);
				}

				@Override
				public List<String> toClient(Map<String, List<String>> values) {
					return List.of();
				}
			};

			context.getEnvironment().setActiveProfiles("webflux");
			context.getEnvironment()
				.getPropertySources()
				.addFirst(new MapPropertySource("audio-test", Map.of("llmgw.spool-directory", spoolRoot.toString())));
			context.registerBean(GatewayProperties.class, () -> properties);
			context.register(WebConfig.class, WebfluxEngineConfiguration.class);
			controller = new WebfluxGatewayController(chain, router, provider, CircuitBreaker.noop(), properties,
					headers, new InMemoryTaskRouteSticky(10, 60), conversion);
			controller.billingPack(ledger, prices, meter);
			controller.idempotencyStore(idempotency);
			context.registerBean(WebfluxGatewayController.class, () -> controller);
			context.refresh();
			handler = WebHttpHandlerBuilder.applicationContext(context).build();
		}

		MockServerHttpResponse post(String path, byte[] body, MediaType contentType, Map<String, String> headers,
				String idempotencyKey) {
			chain.finalized = new CountDownLatch(1);
			var request = MockServerHttpRequest.post(path)
				.header("Authorization", "Bearer test-token")
				.contentType(contentType);
			headers.forEach(request::header);
			if (idempotencyKey != null) {
				request.header("Idempotency-Key", idempotencyKey);
			}
			var response = new MockServerHttpResponse();
			handler.handle(request.body(Mono.just(response.bufferFactory().wrap(body))), response)
				.block(Duration.ofSeconds(10));
			try {
				assertTrue(chain.finalized.await(5, TimeUnit.SECONDS), "request lifecycle settles");
			}
			catch (InterruptedException error) {
				Thread.currentThread().interrupt();
				throw new AssertionError(error);
			}
			return response;
		}

		@Override
		public void close() throws IOException {
			context.close();
			try (var paths = Files.walk(spoolRoot)) {
				for (Path path : paths.sorted(java.util.Comparator.reverseOrder()).toList()) {
					Files.deleteIfExists(path);
				}
			}
		}

	}

}
