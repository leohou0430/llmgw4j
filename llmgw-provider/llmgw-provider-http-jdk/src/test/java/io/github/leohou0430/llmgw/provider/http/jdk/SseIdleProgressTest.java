package io.github.leohou0430.llmgw.provider.http.jdk;

import com.sun.net.httpserver.HttpServer;
import io.github.leohou0430.llmgw.core.config.GatewayProperties;
import io.github.leohou0430.llmgw.core.upstream.HeaderListener;
import io.github.leohou0430.llmgw.core.upstream.UpstreamMethod;
import io.github.leohou0430.llmgw.core.upstream.UpstreamRequest;
import io.github.leohou0430.llmgw.core.upstream.UpstreamStatusException;
import io.github.leohou0430.llmgw.core.upstream.UpstreamTimeoutException;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

class SseIdleProgressTest {

	@Test
	void asyncIdleReadTracksBytesInsideAnUnfinishedLine() throws Exception {
		verify(false, 200, false);
	}

	@Test
	void blockingIdleReadTracksBytesInsideAnUnfinishedLine() throws Exception {
		verify(true, 200, false);
	}

	@Test
	void asyncSlowErrorBodyUsesReadProgress() throws Exception {
		verify(false, 503, false);
	}

	@Test
	void blockingSlowErrorBodyUsesReadProgress() throws Exception {
		verify(true, 503, false);
	}

	@Test
	void asyncPartialLineThatStopsStillTimesOut() throws Exception {
		verify(false, 200, true);
	}

	@Test
	void blockingPartialLineThatStopsStillTimesOut() throws Exception {
		verify(true, 200, true);
	}

	@Test
	void asyncPureHeartbeatStillTimesOutWithoutOutputProgress() throws Exception {
		verifyPureHeartbeat(false);
	}

	@Test
	void blockingPureHeartbeatStillTimesOutWithoutOutputProgress() throws Exception {
		verifyPureHeartbeat(true);
	}

	@Test
	void emptyBatchesDoNotRefreshReadActivityOrCancelNormalCompletion() {
		var readActivity = new AtomicLong(1);
		var outputActivity = new AtomicLong(1);
		var cancels = new AtomicInteger();
		var decoder = new SseLineDecoder(new Flow.Subscriber<String>() {
			public void onSubscribe(Flow.Subscription subscription) {
				subscription.request(Long.MAX_VALUE);
			}

			public void onNext(String line) {
			}

			public void onError(Throwable error) {
				fail(error);
			}

			public void onComplete() {
			}
		}, readActivity::set, outputActivity::set);
		decoder.onSubscribe(new Flow.Subscription() {
			public void request(long n) {
			}

			public void cancel() {
				cancels.incrementAndGet();
			}
		});
		decoder.onNext(List.of());
		decoder.onNext(List.of(ByteBuffer.allocate(0)));
		assertEquals(1, readActivity.get());
		assertEquals(1, outputActivity.get());
		var bytes = ByteBuffer.wrap(new byte[] { 'x' }).asReadOnlyBuffer();
		decoder.onNext(List.of(bytes));
		assertNotEquals(1, readActivity.get());
		assertEquals(1, outputActivity.get(), "non-data bytes must not count as output");
		assertEquals(0, bytes.position());
		decoder.onComplete();
		decoder.getBody().toCompletableFuture().join();
		assertEquals(0, cancels.get(), "normal completion must not cancel transport");
	}

	@Test
	void outputProgressTracksOnlyDataPayloadAcrossPartialLines() {
		var reads = new AtomicInteger();
		var outputs = new AtomicInteger();
		var cancels = new AtomicInteger();
		var awaitingDataPayload = new AtomicBoolean();
		var decoder = new SseLineDecoder(new Flow.Subscriber<String>() {
			public void onSubscribe(Flow.Subscription subscription) {
				subscription.request(Long.MAX_VALUE);
			}

			public void onNext(String line) {
			}

			public void onError(Throwable error) {
				fail(error);
			}

			public void onComplete() {
			}
		}, ignored -> reads.incrementAndGet(), ignored -> outputs.incrementAndGet(), awaitingDataPayload);
		decoder.onSubscribe(new Flow.Subscription() {
			public void request(long n) {
			}

			public void cancel() {
				cancels.incrementAndGet();
			}
		});

		feed(decoder, ": ping\n\n");
		feed(decoder, "\n \t\n\n");
		feed(decoder, "event: message\nid: 7\nretry: 10\n");
		assertEquals(3, reads.get());
		assertEquals(0, outputs.get(), "comments, blanks and non-data fields are not output");
		assertFalse(awaitingDataPayload.get(), "non-data lines cannot borrow raw-read activity");

		feed(decoder, "da");
		assertTrue(awaitingDataPayload.get(), "an unresolved data prefix may borrow raw-read activity");
		feed(decoder, "ta:");
		feed(decoder, " ");
		assertEquals(6, reads.get());
		assertEquals(0, outputs.get(), "the field prefix and optional separator are not payload");
		assertTrue(awaitingDataPayload.get(), "read activity may bridge the wait for the first non-whitespace payload");
		feed(decoder, "{\"ok\":");
		feed(decoder, "true}");
		assertEquals(8, reads.get());
		assertEquals(2, outputs.get(), "payload bytes count before the line ends");
		feed(decoder, " \t");
		assertEquals(9, reads.get());
		assertEquals(2, outputs.get(), "whitespace after payload does not refresh output progress");
		assertFalse(awaitingDataPayload.get(), "a started data payload cannot borrow read activity");
		feed(decoder, "\n\n");
		feed(decoder, "data: \t  \n");
		assertFalse(awaitingDataPayload.get(), "whitespace-only payload cannot borrow read activity");
		feed(decoder, "data");
		assertTrue(awaitingDataPayload.get(), "a valueless data field is still an unresolved prefix");
		feed(decoder, "\n");
		assertFalse(awaitingDataPayload.get());
		assertEquals(13, reads.get());
		assertEquals(2, outputs.get(), "whitespace-only and valueless data lines are not output");
		feed(decoder, "data: [DONE]");
		feed(decoder, "\n\n");
		feed(decoder, ": par");
		feed(decoder, "tial\n\n");
		assertEquals(17, reads.get());
		assertEquals(3, outputs.get());

		decoder.onComplete();
		decoder.getBody().toCompletableFuture().join();
		assertEquals(0, cancels.get(), "normal completion must not cancel transport");
	}

	private static void feed(SseLineDecoder decoder, String value) {
		byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
		var buffer = ByteBuffer.wrap(new byte[bytes.length + 2]);
		buffer.position(1);
		buffer.put(bytes);
		buffer.limit(bytes.length + 1);
		buffer.position(1);
		var readOnly = buffer.asReadOnlyBuffer();
		decoder.onNext(List.of(readOnly));
		assertEquals(1, readOnly.position(), "decoding must preserve the caller's buffer position");
	}

	private void verifyPureHeartbeat(boolean blocking) throws Exception {
		try (var workers = Executors.newVirtualThreadPerTaskExecutor()) {
			var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
			server.setExecutor(workers);
			server.createContext("/", exchange -> {
				exchange.sendResponseHeaders(200, 0);
				try (var out = exchange.getResponseBody()) {
					for (int i = 0; i < 12; i++) {
						out.write(": ping\n\n".getBytes(StandardCharsets.UTF_8));
						out.flush();
						Thread.sleep(100);
					}
				}
				catch (InterruptedException error) {
					Thread.currentThread().interrupt();
				}
				catch (java.io.IOException cancelled) {
					// Expected when the idle deadline aborts the upstream.
				}
				finally {
					exchange.close();
				}
			});
			server.start();
			var properties = new GatewayProperties();
			properties.getUpstream().setIdleReadTimeoutMs(250);
			properties.getUpstream().setHeartbeatIntervalMs(0);
			try (var client = new JdkHttpUpstream(properties)) {
				var request = new UpstreamRequest("{}", "http://127.0.0.1:" + server.getAddress().getPort(), "", "m",
						true, 3000, "/", UpstreamMethod.POST);
				var result = new CompletableFuture<String>();
				long started = System.nanoTime();
				if (blocking)
					workers.execute(() -> {
						try {
							var body = new StringBuilder();
							client.streamRawBlocking(request, body::append);
							result.complete(body.toString());
						}
						catch (Throwable error) {
							result.completeExceptionally(error);
						}
					});
				else
					client.streamRaw(request, HeaderListener.none()).subscribe(new Flow.Subscriber<>() {
						final StringBuilder body = new StringBuilder();

						public void onSubscribe(Flow.Subscription subscription) {
							subscription.request(Long.MAX_VALUE);
						}

						public void onNext(String line) {
							body.append(line);
						}

						public void onError(Throwable error) {
							result.completeExceptionally(error);
						}

						public void onComplete() {
							result.complete(body.toString());
						}
					});
				Throwable error = assertThrows(ExecutionException.class, () -> result.get(3, TimeUnit.SECONDS));
				while (error.getCause() != null)
					error = error.getCause();
				assertInstanceOf(UpstreamTimeoutException.class, error);
				assertEquals("upstream idle read timeout", error.getMessage());
				long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
				assertTrue(elapsedMs < 1000, "heartbeats must not extend the output-idle budget: " + elapsedMs + "ms");
			}
			finally {
				server.stop(0);
			}
		}
	}

	private void verify(boolean blocking, int status, boolean stalled) throws Exception {
		String expected = status == 200 ? "data: [DONE]\n\n" : "unavailable";
		try (var workers = Executors.newVirtualThreadPerTaskExecutor()) {
			var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
			server.setExecutor(workers);
			server.createContext("/", exchange -> {
				exchange.sendResponseHeaders(status, 0);
				try (var out = exchange.getResponseBody()) {
					for (byte value : expected.getBytes(StandardCharsets.UTF_8)) {
						out.write(value);
						out.flush();
						Thread.sleep(stalled ? 600 : 50);
					}
				}
				catch (InterruptedException error) {
					Thread.currentThread().interrupt();
				}
				finally {
					exchange.close();
				}
			});
			server.start();
			var properties = new GatewayProperties();
			properties.getUpstream().setIdleReadTimeoutMs(250);
			properties.getUpstream().setHeartbeatIntervalMs(0);
			try (var client = new JdkHttpUpstream(properties)) {
				var request = new UpstreamRequest("{}", "http://127.0.0.1:" + server.getAddress().getPort(), "", "m",
						true, 5000, "/", UpstreamMethod.POST);
				var result = new CompletableFuture<String>();
				if (blocking)
					workers.execute(() -> {
						try {
							var body = new StringBuilder();
							client.streamRawBlocking(request, body::append);
							result.complete(body.toString());
						}
						catch (Throwable error) {
							result.completeExceptionally(error);
						}
					});
				else
					client.streamRaw(request, HeaderListener.none()).subscribe(new Flow.Subscriber<>() {
						final StringBuilder body = new StringBuilder();

						public void onSubscribe(Flow.Subscription s) {
							s.request(Long.MAX_VALUE);
						}

						public void onNext(String line) {
							body.append(line);
						}

						public void onError(Throwable error) {
							result.completeExceptionally(error);
						}

						public void onComplete() {
							result.complete(body.toString());
						}
					});
				if (status == 200 && !stalled) {
					assertEquals(expected, result.get(3, TimeUnit.SECONDS),
							"continuous incoming bytes must not count as idle while waiting for LF");
				}
				else {
					Throwable error = assertThrows(ExecutionException.class, () -> result.get(3, TimeUnit.SECONDS));
					while (error.getCause() != null)
						error = error.getCause();
					if (stalled) {
						assertInstanceOf(UpstreamTimeoutException.class, error);
						assertEquals("upstream idle read timeout", error.getMessage());
					}
					else
						assertEquals(503, assertInstanceOf(UpstreamStatusException.class, error).status());
				}
			}
			finally {
				server.stop(0);
			}
		}
	}

}
