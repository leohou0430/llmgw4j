package io.github.leohou0430.llmgw.engine.vt;

import io.github.leohou0430.llmgw.core.config.GatewayProperties;
import io.github.leohou0430.llmgw.core.governance.GatewayContext;
import io.github.leohou0430.llmgw.core.governance.GatewayDecision;
import io.github.leohou0430.llmgw.core.governance.GovernanceChain;
import io.github.leohou0430.llmgw.core.protocol.ParsedRequest;
import io.github.leohou0430.llmgw.core.protocol.ProtocolKind;
import io.github.leohou0430.llmgw.core.routing.InMemoryTaskRouteSticky;
import io.github.leohou0430.llmgw.core.routing.Route;
import io.github.leohou0430.llmgw.core.routing.Router;
import io.github.leohou0430.llmgw.core.upstream.ByteChunk;
import io.github.leohou0430.llmgw.core.upstream.ByteStream;
import io.github.leohou0430.llmgw.core.upstream.ChunkSink;
import io.github.leohou0430.llmgw.core.upstream.CircuitBreaker;
import io.github.leohou0430.llmgw.core.upstream.HeaderListener;
import io.github.leohou0430.llmgw.core.upstream.HeaderPolicy;
import io.github.leohou0430.llmgw.core.upstream.UpstreamRequest;
import io.github.leohou0430.llmgw.engine.EngineHeaders;
import io.github.leohou0430.llmgw.provider.UpstreamProvider;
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
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * T2.4 seam: Files binary content download must drain {@code fetchStream} in bounded
 * chunks straight to the servlet output (never a whole byte[]), and an upstream failure
 * before the first byte must surface as a real 502. Drives the real controller dispatch
 * ({@code handleFileContent → handleStickyFetch}) with Proxy servlet stubs, mirroring
 * FileReferenceOwnershipTest.
 */
class FilesStreamingDownloadTest {

	private static byte[] pattern(int n) {
		byte[] b = new byte[n];
		for (int i = 0; i < n; i++) {
			b[i] = (byte) (i % 251);
		}
		return b;
	}

	@Test
	void streamsFileContentInBoundedChunks() throws Exception {
		byte[] payload = pattern(100000);
		var h = new Harness(ByteStream.ofByteArray(payload));
		h.tasks.bind("tenant", "files", "f", "test");
		h.controller.handleFileContent("f", h.request, h.response);
		assertEquals(200, h.status[0]);
		assertEquals("application/octet-stream", h.contentType[0]);
		assertArrayEquals(payload, h.body.toByteArray());
		assertEquals(1, h.streamCalls.get(), "content download must use fetchStream");
		assertEquals(0, h.rawCalls.get(), "content download must not buffer via fetchRaw");
		assertTrue(h.chunkWrites.get() >= 2, "body must arrive in multiple bounded writes");
	}

	@Test
	void mixedCaseAuthorizationAndRequestIdAreUsedForStickyFetch() throws Exception {
		byte[] payload = pattern(32);
		var h = new Harness(ByteStream.ofByteArray(payload),
				Map.of("aUtHoRiZaTiOn", "Bearer mixed-fetch", "x-ReQuEsT-iD", "mixed-fetch-request"));
		h.tasks.bind("tenant", "files", "f", "test");
		h.controller.handleFileContent("f", h.request, h.response);
		assertEquals(200, h.status[0]);
		assertEquals("Bearer mixed-fetch", h.lastToken);
		assertEquals("mixed-fetch-request", h.responseHeaders.get(EngineHeaders.REQUEST_ID));
		assertArrayEquals(payload, h.body.toByteArray());
	}

	@Test
	void upstreamErrorBeforeFirstByteIs502() throws Exception {
		ByteStream.Source failing = new ByteStream.Source() {
			@Override
			public ByteChunk next() throws IOException {
				throw new IOException("upstream gone");
			}

			@Override
			public void close() {
			}
		};
		var h = new Harness(ByteStream.of(failing));
		h.tasks.bind("tenant", "files", "f", "test");
		h.controller.handleFileContent("f", h.request, h.response);
		assertEquals(502, h.status[0]);
		assertEquals(1, h.streamCalls.get());
		assertTrue(h.body.toString(StandardCharsets.UTF_8).contains("error"),
				"pre-commit failure renders a real 502 error envelope, not an empty 200");
	}

	@Test
	void interruptedDownloadCancelsUpstreamExactlyOnce() throws Exception {
		AtomicInteger cancels = new AtomicInteger();
		AtomicInteger closes = new AtomicInteger();
		CountDownLatch subscribed = new CountDownLatch(1);
		Flow.Publisher<ByteBuffer> pending = subscriber -> subscriber.onSubscribe(new Flow.Subscription() {
			@Override
			public void request(long n) {
				subscribed.countDown();
			}

			@Override
			public void cancel() {
				cancels.incrementAndGet();
				closes.incrementAndGet();
			}
		});
		var h = new Harness(pending);
		h.tasks.bind("tenant", "files", "f", "test");
		AtomicReference<Throwable> failure = new AtomicReference<>();
		Thread download = new Thread(() -> {
			try {
				h.controller.handleFileContent("f", h.request, h.response);
			}
			catch (Throwable t) {
				failure.set(t);
			}
		}, "vt-download-interrupt");
		download.start();
		try {
			assertTrue(subscribed.await(5, TimeUnit.SECONDS), "download must reach the upstream subscription");
			download.interrupt();
			download.join(5000);
			assertFalse(download.isAlive(), "interrupt must end the blocked download");
			assertNull(failure.get(), "the controller must translate interruption into its response path");
			assertEquals(1, cancels.get(), "interrupt must cancel the live upstream subscription exactly once");
			assertEquals(1, closes.get(), "cancellation must release the source exactly once");
		}
		finally {
			download.interrupt();
			download.join(5000);
		}
	}

	@Test
	void clientDisconnectCancelsUpstreamAndClosesSourceOnce() throws Exception {
		AtomicInteger closes = new AtomicInteger();
		ByteStream.Source source = new ByteStream.Source() {
			private int n;

			@Override
			public ByteChunk next() {
				if (n++ >= 5) {
					return null;
				}
				return new ByteChunk(ByteBuffer.wrap(pattern(16)));
			}

			@Override
			public void close() {
				closes.incrementAndGet();
			}
		};
		var h = new Harness(ByteStream.of(source), true);
		h.tasks.bind("tenant", "files", "f", "test");
		h.controller.handleFileContent("f", h.request, h.response);
		assertEquals(1, h.streamCalls.get());
		assertEquals(1, closes.get(), "client disconnect must release the upstream source exactly once");
	}

	static final class Harness {

		final int[] status = { 0 };

		final String[] contentType = { null };

		final ByteArrayOutputStream body = new ByteArrayOutputStream();

		final Map<String, String> responseHeaders = new LinkedHashMap<>();

		volatile String lastToken;

		final AtomicInteger chunkWrites = new AtomicInteger();

		final AtomicInteger streamCalls = new AtomicInteger();

		final AtomicInteger rawCalls = new AtomicInteger();

		final InMemoryTaskRouteSticky tasks = new InMemoryTaskRouteSticky(10, 60);

		final VirtualThreadGatewayController controller;

		final HttpServletRequest request;

		final HttpServletResponse response;

		final boolean disconnect;

		volatile boolean committed;

		Harness(ByteStream download) {
			this((Flow.Publisher<ByteBuffer>) download, false);
		}

		Harness(Flow.Publisher<ByteBuffer> download) {
			this(download, false);
		}

		Harness(ByteStream download, boolean disconnect) {
			this((Flow.Publisher<ByteBuffer>) download, disconnect);
		}

		Harness(Flow.Publisher<ByteBuffer> download, Map<String, String> extraHeaders) {
			this(download, false, extraHeaders);
		}

		Harness(Flow.Publisher<ByteBuffer> download, boolean disconnect) {
			this(download, disconnect, Map.of());
		}

		Harness(Flow.Publisher<ByteBuffer> download, boolean disconnect, Map<String, String> extraHeaders) {
			this.disconnect = disconnect;
			Map<String, String> headers = new LinkedHashMap<>();
			headers.put("Authorization", "Bearer test-token");
			extraHeaders.forEach((name, value) -> {
				headers.keySet().removeIf(existing -> existing.equalsIgnoreCase(name));
				headers.put(name, value);
			});
			var servletIn = new ServletInputStream() {
				final ByteArrayInputStream in = new ByteArrayInputStream(new byte[0]);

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
			request = (HttpServletRequest) Proxy.newProxyInstance(getClass().getClassLoader(),
					new Class<?>[] { HttpServletRequest.class }, (proxy, method, args) -> switch (method.getName()) {
						case "getInputStream" -> servletIn;
						case "getHeader" -> headers.get((String) args[0]);
						case "getHeaderNames" -> Collections.enumeration(headers.keySet());
						default -> defaultValue(method.getReturnType());
					});

			var servletOut = new ServletOutputStream() {
				public void write(int b) {
					committed = true;
					body.write(b);
				}

				@Override
				public void write(byte[] b, int off, int len) throws IOException {
					if (disconnect && chunkWrites.get() >= 1) {
						throw new IOException("client gone");
					}
					committed = true;
					chunkWrites.incrementAndGet();
					body.write(b, off, len);
				}

				public boolean isReady() {
					return true;
				}

				public void setWriteListener(WriteListener listener) {
				}
			};
			response = (HttpServletResponse) Proxy.newProxyInstance(getClass().getClassLoader(),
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
							contentType[0] = (String) args[0];
							yield null;
						}
						case "getOutputStream" -> servletOut;
						case "isCommitted" -> committed;
						default -> defaultValue(method.getReturnType());
					});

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
				public GatewayDecision enter(String token, ParsedRequest req, Route target) {
					lastToken = token;
					return GatewayDecision.allow("tenant", req, target);
				}

				public Optional<String> lookupCache(String key, ParsedRequest req) {
					return Optional.empty();
				}

				public void cache(String key, ParsedRequest req, String responseBody) {
				}

				public void finish(GatewayContext context, boolean success) {
				}

				public Map<String, Object> snapshot() {
					return Map.of();
				}
			};
			var headerPolicy = new HeaderPolicy() {
				public Map<String, String> toUpstream(ProtocolKind kind, Map<String, String> values) {
					return Map.of();
				}

				public List<String> toClient(Map<String, List<String>> values) {
					return List.of();
				}
			};
			var provider = new UpstreamProvider() {
				public String id() {
					return "stream";
				}

				public Flow.Publisher<String> streamRaw(UpstreamRequest req, HeaderListener listener) {
					throw new UnsupportedOperationException();
				}

				public void streamRawBlocking(UpstreamRequest req, ChunkSink sink) {
					throw new UnsupportedOperationException();
				}

				public String completeRaw(UpstreamRequest req, HeaderListener listener) {
					throw new UnsupportedOperationException();
				}

				@Override
				public byte[] fetchRaw(UpstreamRequest req) {
					rawCalls.incrementAndGet();
					throw new UnsupportedOperationException("content must stream");
				}

				@Override
				public Flow.Publisher<ByteBuffer> fetchStream(UpstreamRequest req) {
					streamCalls.incrementAndGet();
					return download;
				}
			};
			var properties = new GatewayProperties();
			properties.setMaxConcurrentRequests(10);
			controller = new VirtualThreadGatewayController(chain, router, provider, CircuitBreaker.noop(), properties,
					headerPolicy, tasks);
		}

	}

	private static Object defaultValue(Class<?> type) {
		if (!type.isPrimitive())
			return null;
		if (type == boolean.class)
			return false;
		if (type == int.class)
			return 0;
		if (type == long.class)
			return 0L;
		if (type == short.class)
			return (short) 0;
		if (type == byte.class)
			return (byte) 0;
		if (type == char.class)
			return (char) 0;
		if (type == float.class)
			return 0f;
		if (type == double.class)
			return 0d;
		return null;
	}

}