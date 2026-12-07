package io.github.leohou0430.llmgw.engine.webflux;

import io.github.leohou0430.llmgw.conversion.DegradationGrant;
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
import io.github.leohou0430.llmgw.engine.EngineHeaders;
import io.github.leohou0430.llmgw.provider.UpstreamProvider;
import io.github.leohou0430.llmgw.recording.RecordedEvent;
import io.github.leohou0430.llmgw.recording.RecordingEntry;
import io.github.leohou0430.llmgw.recording.RecordingHandle;
import io.github.leohou0430.llmgw.recording.RecordingOutcome;
import io.github.leohou0430.llmgw.recording.RecordingOwner;
import io.github.leohou0430.llmgw.recording.RecordingStart;
import io.github.leohou0430.llmgw.recording.RecordingStore;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufAllocator;
import org.junit.jupiter.api.Test;
import org.reactivestreams.Subscription;
import reactor.core.Disposable;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.core.io.buffer.DataBufferUtils;
import org.springframework.core.io.buffer.NettyDataBufferFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.server.reactive.HttpHandler;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.http.server.reactive.MockServerHttpResponse;
import org.springframework.web.reactive.config.WebFluxConfigurationSupport;
import org.springframework.web.server.adapter.WebHttpHandlerBuilder;
import reactor.core.publisher.BaseSubscriber;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * T2.4 seam: the WebFlux Files upload must stream the client multipart body through the
 * scanner+spool (never {@code DataBufferUtils.join} of the whole body), forward it
 * byte-for-byte as a cold {@link ByteStream}, bind the returned file id, map limit
 * violations to 413 and a missing boundary to 400, and render upstream failures as 502.
 * Drives the real controller through the reactive HttpHandler seam, mirroring
 * FilesStreamingDownloadTest.
 */
class FilesStreamingUploadTest {

	private static final String B = "----llmgwBoundary7ma4d9";

	private static byte[] multipart(byte[] fileContent) {
		ByteArrayOutputStream out = new ByteArrayOutputStream();
		out.writeBytes(("--" + B + "\r\n").getBytes(StandardCharsets.UTF_8));
		out.writeBytes(("Content-Disposition: form-data; name=\"purpose\"\r\n\r\n").getBytes(StandardCharsets.UTF_8));
		out.writeBytes("assistants".getBytes(StandardCharsets.UTF_8));
		out.writeBytes(("\r\n--" + B + "\r\n").getBytes(StandardCharsets.UTF_8));
		out.writeBytes(("Content-Disposition: form-data; name=\"file\"; filename=\"a.bin\"\r\n"
				+ "Content-Type: application/octet-stream\r\n\r\n")
			.getBytes(StandardCharsets.UTF_8));
		out.writeBytes(fileContent);
		out.writeBytes(("\r\n--" + B + "--\r\n").getBytes(StandardCharsets.UTF_8));
		return out.toByteArray();
	}

	private static byte[] pattern(int n) {
		byte[] b = new byte[n];
		for (int i = 0; i < n; i++) {
			b[i] = (byte) (i % 251);
		}
		return b;
	}

	@Test
	void cancellingDuringMultipartScanClosesSourceAndRemovesSpool() throws Exception {
		try (var fixture = new Fixture(4 << 20, null, false)) {
			var alloc = new NettyDataBufferFactory(ByteBufAllocator.DEFAULT);
			Sinks.Many<DataBuffer> body = Sinks.many().unicast().onBackpressureBuffer();
			var cancelled = new CountDownLatch(1);
			byte[] partial = ("--" + B + "\r\n"
					+ "Content-Disposition: form-data; name=\"file\"; filename=\"a.bin\"\r\n\r\npartial")
				.getBytes(StandardCharsets.UTF_8);
			assertEquals(Sinks.EmitResult.OK, body.tryEmitNext(alloc.wrap(partial)));
			Flux<DataBuffer> source = body.asFlux().doOnCancel(cancelled::countDown);
			var request = MockServerHttpRequest.post("/v1/files")
				.header("Authorization", "Bearer test-token")
				.header("Content-Type", "multipart/form-data; boundary=" + B)
				.body(source);
			var response = new MockServerHttpResponse();
			Disposable subscription = fixture.handler.handle(request, response).subscribe();
			try {
				awaitSpoolState(fixture, true);
				subscription.dispose();
				assertTrue(cancelled.await(5, TimeUnit.SECONDS), "cancel must close the client body source");
				awaitSpoolState(fixture, false);
				assertEquals(0, fixture.provider.rawCalls.get(), "an incomplete upload must not reach upstream");
			}
			finally {
				body.tryEmitComplete();
				subscription.dispose();
			}
		}
	}

	private static void awaitSpoolState(Fixture fixture, boolean expected) throws Exception {
		long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
		while (fixture.hasSpoolFiles() != expected && System.nanoTime() < deadline) {
			Thread.sleep(10);
		}
		assertEquals(expected, fixture.hasSpoolFiles(), "unexpected spool state");
	}

	@Test
	void streamsUploadByteFaithfulAndBindsResourceId() {
		byte[] body = multipart(pattern(40000));
		try (var fixture = new Fixture(4 << 20, null, false)) {
			var response = fixture.post(body, "multipart/form-data; boundary=" + B);
			assertEquals(HttpStatus.OK, response.getStatusCode());
			assertEquals(1, fixture.provider.rawCalls.get(), "upload must POST via fetchRaw exactly once");
			assertArrayEquals(body, fixture.provider.capturedBody,
					"upstream body is byte-for-byte the client multipart");
			assertEquals(body.length, fixture.provider.capturedLength,
					"Content-Length is the exact spooled byte count");
			assertTrue(fixture.provider.chunks.get() >= 2,
					"body must be forwarded in multiple bounded chunks, not one buffer");
			assertTrue(response.getBodyAsString().block(Duration.ofSeconds(5)).contains("\"id\":\"f\""));
			assertEquals("test", fixture.tasks.resolve("tenant", "files", "f"),
					"returned file id is sticky-bound to the route");
		}
	}

	@Test
	void oversizedMultipartIs413AndSkipsUpstream() {
		byte[] body = multipart(pattern(40000));
		try (var fixture = new Fixture(100, null, false)) { // whole-multipart bound = 100
															// bytes
			var response = fixture.post(body, "multipart/form-data; boundary=" + B);
			assertEquals(413, response.getStatusCode().value());
			assertEquals(0, fixture.provider.rawCalls.get(), "an over-limit body must never reach the upstream");
		}
	}

	@Test
	void missingBoundaryIs400() {
		try (var fixture = new Fixture(4 << 20, null, false)) {
			var response = fixture.post(multipart(pattern(10)), "multipart/form-data");
			assertEquals(HttpStatus.BAD_REQUEST, response.getStatusCode());
			assertEquals(0, fixture.provider.rawCalls.get());
		}
	}

	@Test
	void upstreamErrorIs502() throws Exception {
		try (var fixture = new Fixture(4 << 20, null, true)) {
			var recording = new RecordingStoreStub();
			fixture.controller.recordingStore(recording);
			var response = fixture.post(multipart(pattern(10)), "multipart/form-data; boundary=" + B);
			assertEquals(HttpStatus.BAD_GATEWAY, response.getStatusCode());
			assertTrue(response.getBodyAsString().block(Duration.ofSeconds(5)).contains("error"));
			assertTrue(recording.closed.await(5, TimeUnit.SECONDS), "file recording closes after upstream failure");
			assertEquals(List.of(RecordingOutcome.INCOMPLETE), recording.outcomes);
		}
	}

	@Test
	void governanceRejectIs403AndSkipsUpstream() {
		try (var fixture = new Fixture(4 << 20, GatewayDecision.deny(403, "denied"), false)) {
			var response = fixture.post(multipart(pattern(10)), "multipart/form-data; boundary=" + B);
			assertEquals(HttpStatus.FORBIDDEN, response.getStatusCode());
			assertEquals(0, fixture.provider.rawCalls.get());
		}
	}

	@Test
	void synchronousGovernanceFailureStillReleasesTheUploadSpool() throws Exception {
		var failure = new IllegalStateException("governance unavailable");
		try (var fixture = new Fixture(4 << 20, null, false, Map.of(), failure)) {
			fixture.post(multipart(pattern(1024)), "multipart/form-data; boundary=" + B);
			awaitSpoolState(fixture, false);
			assertEquals(0, fixture.provider.rawCalls.get());
		}
	}

	@Test
	void filesUploadStripsDegradationGrantEvenWhenTheCustomPolicyPassesIt() {
		try (var fixture = new Fixture(4 << 20, null, false, Map.of(DegradationGrant.HEADER, "thinking.display_raw"),
				null)) {
			var response = fixture.post(multipart(pattern(1024)), "multipart/form-data; boundary=" + B,
					Map.of(DegradationGrant.HEADER, "thinking.display_raw"));

			assertEquals(HttpStatus.OK, response.getStatusCode());
			assertTrue(
					fixture.provider.lastRequest.passHeaders()
						.keySet()
						.stream()
						.noneMatch(name -> name.equalsIgnoreCase(DegradationGrant.HEADER)),
					"the gateway-only degradation grant must never reach a FILES upstream");
		}
	}

	@Test
	void successfulFileUploadRecordsCompleteAfterResponseWrite() throws Exception {
		try (var fixture = new Fixture(4 << 20, null, false)) {
			var recording = new RecordingStoreStub();
			fixture.controller.recordingStore(recording);

			var response = fixture.post(multipart(pattern(16)), "multipart/form-data; boundary=" + B);

			assertEquals(HttpStatus.OK, response.getStatusCode());
			assertTrue(recording.closed.await(5, TimeUnit.SECONDS), "file recording closes after response completion");
			assertEquals("files-call-1", response.getHeaders().getFirst(EngineHeaders.CALL_ID));
			assertEquals(1, recording.starts.size());
			assertEquals("files", recording.starts.getFirst().kind());
			assertEquals("tenant", recording.starts.getFirst().tenantId());
			assertEquals(List.of(RecordingOutcome.COMPLETE), recording.outcomes);
			assertTrue(
					recording.events.stream().anyMatch(event -> event.direction() == RecordedEvent.Direction.REQUEST));
			assertTrue(
					recording.events.stream().anyMatch(event -> event.direction() == RecordedEvent.Direction.RESPONSE));
		}
	}

	@Test
	void failedFileResponseWriteRecordsIncomplete() throws Exception {
		try (var fixture = new Fixture(4 << 20, null, false)) {
			var recording = new RecordingStoreStub();
			fixture.controller.recordingStore(recording);
			var response = failingResponse();
			var request = MockServerHttpRequest.post("/v1/files")
				.header("Authorization", "Bearer test-token")
				.header("Content-Type", "multipart/form-data; boundary=" + B)
				.body(Mono.just(response.bufferFactory().wrap(multipart(pattern(16)))));

			assertThrows(RuntimeException.class,
					() -> fixture.handler.handle(request, response).block(Duration.ofSeconds(10)));

			assertTrue(recording.closed.await(5, TimeUnit.SECONDS), "file recording closes after write failure");
			assertEquals(1, fixture.provider.rawCalls.get());
			assertEquals(1, recording.starts.size());
			assertEquals(List.of(RecordingOutcome.INCOMPLETE), recording.outcomes);
		}
	}

	private static MockServerHttpResponse failingResponse() {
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
				sink.error(new IOException("client closed during upload response write"));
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

	/**
	 * Streaming proof: with a whole-body join every client DataBuffer stays alive until
	 * the last one arrives; with the bounded spool bridge each buffer is released before
	 * the next is requested, so peak live buffers stay small.
	 */
	@Test
	void clientBuffersAreReleasedIncrementallyNotRetainedWhole() {
		byte[] body = multipart(pattern(40000));
		var alloc = new NettyDataBufferFactory(ByteBufAllocator.DEFAULT);
		List<ByteBuf> emitted = Collections.synchronizedList(new ArrayList<>());
		AtomicInteger maxLive = new AtomicInteger();
		int slice = 512;
		List<byte[]> slices = new ArrayList<>();
		for (int off = 0; off < body.length; off += slice) {
			slices.add(Arrays.copyOfRange(body, off, Math.min(body.length, off + slice)));
		}
		Flux<DataBuffer> clientBody = Flux.fromIterable(slices).map(bytes -> {
			var buffer = (org.springframework.core.io.buffer.NettyDataBuffer) alloc.wrap(bytes);
			emitted.add(buffer.getNativeBuffer());
			return (DataBuffer) buffer;
		}).doOnNext(buffer -> {
			int live = 0;
			for (ByteBuf b : emitted) {
				if (b.refCnt() > 0) {
					live++;
				}
			}
			maxLive.accumulateAndGet(live, Math::max);
		});
		try (var fixture = new Fixture(4 << 20, null, false)) {
			var response = fixture.post(clientBody, "multipart/form-data; boundary=" + B);
			assertEquals(HttpStatus.OK, response.getStatusCode());
			assertTrue(maxLive.get() <= 8, "peak live client buffers must stay bounded, was " + maxLive.get()
					+ " (whole-body join retains all)");
			for (ByteBuf b : emitted) {
				assertEquals(0, b.refCnt(), "every client buffer must be released exactly once");
			}
		}
	}

	static final class RecordingStoreStub implements RecordingStore {

		final List<RecordingStart> starts = new CopyOnWriteArrayList<>();

		final List<RecordedEvent> events = new CopyOnWriteArrayList<>();

		final List<RecordingOutcome> outcomes = new CopyOnWriteArrayList<>();

		final CountDownLatch closed = new CountDownLatch(1);

		@Override
		public RecordingHandle open(RecordingStart start) {
			starts.add(start);
			return new RecordingHandle() {
				private final AtomicBoolean terminal = new AtomicBoolean();

				@Override
				public String callId() {
					return "files-call-" + starts.size();
				}

				@Override
				public void append(RecordedEvent event) {
					events.add(event);
				}

				@Override
				public void finish(RecordingOutcome outcome) {
					if (terminal.compareAndSet(false, true)) {
						outcomes.add(outcome);
					}
				}

				@Override
				public void close() {
					finish(RecordingOutcome.INCOMPLETE);
					closed.countDown();
				}
			};
		}

		@Override
		public Optional<RecordingEntry> find(String callId) {
			return Optional.empty();
		}

		@Override
		public Optional<RecordingOwner> owner(String callId) {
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

	/**
	 * Captures the forwarded body by draining the cold ByteStream on the calling thread.
	 */
	static final class CapturingProvider implements UpstreamProvider {

		final AtomicInteger rawCalls = new AtomicInteger();

		volatile byte[] capturedBody = new byte[0];

		volatile long capturedLength;

		volatile UpstreamRequest lastRequest;

		final AtomicInteger chunks = new AtomicInteger();

		volatile boolean failUpstream;

		CapturingProvider(boolean failUpstream) {
			this.failUpstream = failUpstream;
		}

		@Override
		public String id() {
			return "upload";
		}

		@Override
		public Flow.Publisher<String> streamRaw(UpstreamRequest req, HeaderListener l) {
			throw new UnsupportedOperationException();
		}

		@Override
		public void streamRawBlocking(UpstreamRequest req, ChunkSink sink) {
			throw new UnsupportedOperationException();
		}

		@Override
		public String completeRaw(UpstreamRequest req, HeaderListener l) {
			throw new UnsupportedOperationException();
		}

		@Override
		public Flow.Publisher<ByteBuffer> fetchStream(UpstreamRequest req) {
			throw new UnsupportedOperationException();
		}

		@Override
		public byte[] fetchRaw(UpstreamRequest req) {
			rawCalls.incrementAndGet();
			lastRequest = req;
			capturedLength = req.bodyLength();
			ByteArrayOutputStream out = new ByteArrayOutputStream();
			CountDownLatch done = new CountDownLatch(1);
			req.body().subscribe(new Flow.Subscriber<>() {
				Flow.Subscription s;

				@Override
				public void onSubscribe(Flow.Subscription s) {
					this.s = s;
					s.request(Long.MAX_VALUE);
				}

				@Override
				public void onNext(ByteBuffer b) {
					chunks.incrementAndGet();
					byte[] t = new byte[b.remaining()];
					b.get(t);
					out.writeBytes(t);
				}

				@Override
				public void onError(Throwable t) {
					done.countDown();
				}

				@Override
				public void onComplete() {
					done.countDown();
				}
			});
			try {
				assertTrue(done.await(5, TimeUnit.SECONDS), "body stream completes");
			}
			catch (InterruptedException e) {
				throw new RuntimeException(e);
			}
			capturedBody = out.toByteArray();
			if (failUpstream) {
				throw new RuntimeException("upstream gone");
			}
			return "{\"id\":\"f\",\"object\":\"file\"}".getBytes(StandardCharsets.UTF_8);
		}

	}

	@Configuration(proxyBeanMethods = false)
	static class WebConfig extends WebFluxConfigurationSupport {

	}

	static class Fixture implements AutoCloseable {

		final CapturingProvider provider;

		final InMemoryTaskRouteSticky tasks = new InMemoryTaskRouteSticky(10, 60);

		final AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext();

		final HttpHandler handler;

		final WebfluxGatewayController controller;

		final Path spoolRoot;

		Fixture(long maxRequestBytes, GatewayDecision decision, boolean failUpstream) {
			this(maxRequestBytes, decision, failUpstream, Map.of(), null);
		}

		Fixture(long maxRequestBytes, GatewayDecision decision, boolean failUpstream, Map<String, String> policyHeaders,
				RuntimeException governanceFailure) {
			provider = new CapturingProvider(failUpstream);
			spoolRoot = Path.of(System.getProperty("java.io.tmpdir"), "llmgw-files-upload-" + UUID.randomUUID());
			var properties = new GatewayProperties();
			properties.setMaxConcurrentRequests(10);
			properties.setMaxRequestBytes(maxRequestBytes);
			var route = new Route("test", "*", "", "http://unused", "", 1, List.of());
			var router = new Router() {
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
					return List.of();
				}

				public List<Route> all() {
					return List.of(route);
				}
			};
			var chain = new GovernanceChain() {
				public GatewayDecision enter(String token, ParsedRequest request, Route target) {
					if (governanceFailure != null) {
						throw governanceFailure;
					}
					return decision != null ? decision : GatewayDecision.allow("tenant", request, target);
				}

				public Optional<String> lookupCache(String key, ParsedRequest request) {
					return Optional.empty();
				}

				public void cache(String key, ParsedRequest request, String body) {
				}

				public void finish(GatewayContext context, boolean success) {
				}

				public Map<String, Object> snapshot() {
					return Map.of();
				}
			};
			var headers = new HeaderPolicy() {
				public Map<String, String> toUpstream(ProtocolKind kind, Map<String, String> values) {
					return policyHeaders;
				}

				public List<String> toClient(Map<String, List<String>> values) {
					return List.of();
				}
			};
			context.getEnvironment().setActiveProfiles("webflux");
			context.getEnvironment()
				.getPropertySources()
				.addFirst(new org.springframework.core.env.MapPropertySource("files-upload-spool",
						Map.of("llmgw.spool-directory", spoolRoot.toString())));
			context.registerBean(GatewayProperties.class, () -> properties);
			context.register(WebConfig.class, WebfluxEngineConfiguration.class);
			controller = new WebfluxGatewayController(chain, router, provider, CircuitBreaker.noop(), properties,
					headers, tasks);
			context.registerBean(WebfluxGatewayController.class, () -> controller);
			context.refresh();
			handler = WebHttpHandlerBuilder.applicationContext(context).build();
		}

		MockServerHttpResponse post(byte[] body, String contentType) {
			return post(body, contentType, Map.of());
		}

		MockServerHttpResponse post(byte[] body, String contentType, Map<String, String> headers) {
			var alloc = new NettyDataBufferFactory(ByteBufAllocator.DEFAULT);
			var request = MockServerHttpRequest.post("/v1/files")
				.header("Authorization", "Bearer test-token")
				.header("Content-Type", contentType);
			headers.forEach(request::header);
			var response = new MockServerHttpResponse();
			handler.handle(request.body(Flux.just(alloc.wrap(body))), response).block(Duration.ofSeconds(10));
			return response;
		}

		MockServerHttpResponse post(Flux<DataBuffer> body, String contentType) {
			var response = new MockServerHttpResponse();
			handler
				.handle(MockServerHttpRequest.post("/v1/files")
					.header("Authorization", "Bearer test-token")
					.header("Content-Type", contentType)
					.body(body), response)
				.block(Duration.ofSeconds(10));
			return response;
		}

		boolean hasSpoolFiles() throws IOException {
			Path spools = spoolRoot.resolve("webflux");
			if (!Files.exists(spools)) {
				return false;
			}
			try (var paths = Files.walk(spools)) {
				return paths.filter(Files::isRegularFile)
					.anyMatch(path -> !path.getFileName().toString().equals(".owner.lock"));
			}
			catch (UncheckedIOException error) {
				if (error.getCause() instanceof NoSuchFileException) {
					return false;
				}
				throw error;
			}
		}

		public void close() {
			context.close();
			if (!Files.exists(spoolRoot)) {
				return;
			}
			try (var paths = Files.walk(spoolRoot)) {
				for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) {
					Files.deleteIfExists(path);
				}
			}
			catch (IOException ignored) {
				// Best-effort test cleanup; assertions run before fixture close.
			}
		}

	}

}