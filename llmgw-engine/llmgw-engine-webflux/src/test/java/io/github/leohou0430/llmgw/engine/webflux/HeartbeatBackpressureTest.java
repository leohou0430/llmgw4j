package io.github.leohou0430.llmgw.engine.webflux;

import io.github.leohou0430.llmgw.core.config.GatewayProperties;
import io.github.leohou0430.llmgw.core.upstream.ChunkSink;
import io.github.leohou0430.llmgw.core.upstream.HeaderListener;
import io.github.leohou0430.llmgw.core.upstream.UpstreamRequest;
import io.github.leohou0430.llmgw.provider.UpstreamProvider;
import java.util.Map;
import java.util.concurrent.Flow;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.reactivestreams.Subscription;
import reactor.core.publisher.BaseSubscriber;
import reactor.core.publisher.Flux;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

class HeartbeatBackpressureTest {

	@Test
	void slowDownstreamDropsHeartbeatTicksInsteadOfFailingTheStream() throws Exception {
		var properties = new GatewayProperties();
		properties.getUpstream().setHeartbeatIntervalMs(1);
		var cancelled = new AtomicInteger();
		var provider = new UpstreamProvider() {
			public String id() {
				return "idle";
			}

			public Flow.Publisher<String> streamRaw(UpstreamRequest request, HeaderListener listener) {
				return subscriber -> {
					subscriber.onSubscribe(new Flow.Subscription() {
						public void request(long n) {
						}

						public void cancel() {
							cancelled.incrementAndGet();
						}
					});
					listener.onHeaders(200, Map.of());
				};
			}

			public void streamRawBlocking(UpstreamRequest request, ChunkSink sink) {
				throw new UnsupportedOperationException();
			}

			public String completeRaw(UpstreamRequest request, HeaderListener listener) {
				throw new UnsupportedOperationException();
			}
		};
		var controller = new WebfluxGatewayController(null, null, provider, null, properties, null, null);
		var method = WebfluxGatewayController.class.getDeclaredMethod("upstreamLines", UpstreamRequest.class,
				HeaderListener.class);
		method.setAccessible(true);
		@SuppressWarnings("unchecked")
		var lines = (Flux<String>) method.invoke(controller,
				new UpstreamRequest("{}", "http://unused", "", "m", true, 5000), HeaderListener.none());
		var errors = new LinkedBlockingQueue<Throwable>();
		var values = new LinkedBlockingQueue<String>();
		var consumer = new BaseSubscriber<String>() {
			@Override
			protected void hookOnSubscribe(Subscription subscription) {
			}

			@Override
			protected void hookOnNext(String line) {
				values.add(line);
			}

			@Override
			protected void hookOnError(Throwable error) {
				errors.add(error);
			}
		};
		lines.subscribe(consumer);
		try {
			assertNull(errors.poll(1, TimeUnit.SECONDS),
					"lack of downstream demand must not turn a timer tick into a stream error");
			consumer.request(1);
			assertEquals(": keep-alive\n\n", values.poll(1, TimeUnit.SECONDS));
		}
		finally {
			consumer.cancel();
		}
		awaitCancellation(cancelled, "cancel after a dropped heartbeat tick");
	}

	@Test
	void heartbeatMergePrefetchesOnlyOneUpstreamLineWithoutSocketDemand() throws Exception {
		var properties = new GatewayProperties();
		properties.getUpstream().setHeartbeatIntervalMs(1);
		var requested = new java.util.concurrent.atomic.AtomicLong();
		var provider = new UpstreamProvider() {
			public String id() {
				return "demand-probe";
			}

			public Flow.Publisher<String> streamRaw(UpstreamRequest request, HeaderListener listener) {
				return subscriber -> {
					subscriber.onSubscribe(new Flow.Subscription() {
						public void request(long n) {
							requested.addAndGet(n);
						}

						public void cancel() {
						}
					});
					listener.onHeaders(200, Map.of());
				};
			}

			public void streamRawBlocking(UpstreamRequest request, ChunkSink sink) {
				throw new UnsupportedOperationException();
			}

			public String completeRaw(UpstreamRequest request, HeaderListener listener) {
				throw new UnsupportedOperationException();
			}
		};
		var controller = new WebfluxGatewayController(null, null, provider, null, properties, null, null);
		var method = WebfluxGatewayController.class.getDeclaredMethod("upstreamLines", UpstreamRequest.class,
				HeaderListener.class);
		method.setAccessible(true);
		@SuppressWarnings("unchecked")
		var lines = (Flux<String>) method.invoke(controller,
				new UpstreamRequest("{}", "http://unused", "", "m", true, 5000), HeaderListener.none());
		var consumer = new BaseSubscriber<String>() {
			protected void hookOnSubscribe(Subscription subscription) {
			}
		};
		lines.subscribe(consumer);
		try {
			assertEquals(1, requested.get());
		}
		finally {
			consumer.cancel();
		}
	}

	/**
	 * Cancellation propagates through the heartbeat merge asynchronously, so a
	 * synchronous read of the upstream cancel counter is racy under a loaded suite. Poll
	 * briefly and fail with the actual count.
	 */
	private static void awaitCancellation(AtomicInteger cancelled, String description) throws InterruptedException {
		long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
		while (cancelled.get() < 1 && System.nanoTime() < deadline) {
			Thread.sleep(10);
		}
		assertEquals(1, cancelled.get(), description + " must cancel the upstream exactly once");
	}

}
