package io.github.leohou0430.llmgw.engine.webflux;

import io.github.leohou0430.llmgw.core.config.GatewayProperties;
import io.github.leohou0430.llmgw.core.governance.GatewayContext;
import io.github.leohou0430.llmgw.core.governance.GatewayDecision;
import io.github.leohou0430.llmgw.core.governance.GovernanceChain;
import io.github.leohou0430.llmgw.core.protocol.ParsedRequest;
import io.github.leohou0430.llmgw.core.protocol.ProtocolCodec;
import io.github.leohou0430.llmgw.core.protocol.ProtocolKind;
import io.github.leohou0430.llmgw.core.routing.Route;
import io.github.leohou0430.llmgw.core.routing.Router;
import io.github.leohou0430.llmgw.core.routing.TaskRouteSticky;
import io.github.leohou0430.llmgw.core.upstream.ChunkSink;
import io.github.leohou0430.llmgw.core.upstream.CircuitBreaker;
import io.github.leohou0430.llmgw.core.upstream.HeaderListener;
import io.github.leohou0430.llmgw.core.upstream.HeaderPolicy;
import io.github.leohou0430.llmgw.core.upstream.UpstreamRequest;
import io.github.leohou0430.llmgw.core.upstream.UpstreamStatusException;
import io.github.leohou0430.llmgw.provider.UpstreamProvider;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.server.reactive.HttpHandler;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.http.server.reactive.MockServerHttpResponse;
import org.springframework.web.reactive.HandlerResult;
import org.springframework.web.reactive.config.WebFluxConfigurationSupport;
import org.springframework.web.reactive.result.method.annotation.RequestMappingHandlerAdapter;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.adapter.WebHttpHandlerBuilder;
import reactor.core.publisher.Mono;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Flow;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

class CapacityAdmissionTest {

	static final String BODY = "{\"model\":\"m\",\"messages\":[{\"role\":\"user\",\"content\":\"hello\"}]}";
	static final String OK = "{\"choices\":[{\"message\":{\"content\":\"ok\"}}],\"usage\":{\"completion_tokens\":1}}";

	@Test
	void saturatedRequestsSkipArgumentResolutionAndKeepTheSlotUntilBodyCompletion() throws Exception {
		try (var fixture = new Fixture()) {
			var first = fixture.start();
			assertTrue(fixture.provider.started.await(2, TimeUnit.SECONDS));
			assertFalse(first.isDone(), "handler result must not release the slot while the upstream body is pending");
			var denied = fixture.request("/v1/chat/completions", BODY);
			assertEquals(HttpStatus.SERVICE_UNAVAILABLE, denied.getStatusCode());
			assertEquals("1", denied.getHeaders().getFirst("Retry-After"));
			assertEquals(ProtocolCodec.errorJson("gateway request capacity exceeded"),
					denied.getBodyAsString().block());
			assertEquals(1, fixture.adapter().calls.get(),
					"capacity rejection must precede Spring argument resolution");
			assertEquals(1, fixture.provider.calls.get());
			fixture.provider.pending.complete(OK);
			first.get(2, TimeUnit.SECONDS);
			fixture.awaitCapacity();
			assertEquals(HttpStatus.OK, fixture.request("/v1/chat/completions", BODY).getStatusCode());
			assertEquals(2, fixture.provider.calls.get());
		}
	}

	@Test
	void cancellationReleasesTheSlotAndCancelsTheUpstream() throws Exception {
		try (var fixture = new Fixture()) {
			var first = fixture.start();
			assertTrue(fixture.provider.started.await(2, TimeUnit.SECONDS));
			first.cancel(true);
			// started fires inside the provider, before its future is returned to the
			// reactive bridge. Cancellation may reach that future after cancel() returns.
			assertThrows(CancellationException.class, () -> fixture.provider.pending.get(2, TimeUnit.SECONDS));
			fixture.awaitCapacity();
			assertEquals(HttpStatus.OK, fixture.request("/v1/chat/completions", BODY).getStatusCode());
		}
	}

	@Test
	void invalidBodyReleasesCapacityAndUnknownRoutesStay404() {
		try (var fixture = new Fixture()) {
			assertEquals(HttpStatus.BAD_REQUEST, fixture.request("/v1/chat/completions", "{bad").getStatusCode());
			var first = fixture.start();
			try {
				assertTrue(fixture.provider.started.await(2, TimeUnit.SECONDS));
				assertEquals(HttpStatus.NOT_FOUND, fixture.request("/v1/not-an-endpoint", BODY).getStatusCode());
				assertEquals(HttpStatus.OK,
						fixture.request(HttpMethod.GET, "/admin/capacity-probe", "").getStatusCode());
				assertEquals(HttpStatus.METHOD_NOT_ALLOWED, fixture.request("/v1/models", BODY).getStatusCode());
			}
			catch (InterruptedException error) {
				Thread.currentThread().interrupt();
				fail(error);
			}
			finally {
				first.cancel(true);
			}
			fixture.awaitCapacity();
			assertEquals(HttpStatus.OK, fixture.request("/v1/chat/completions", BODY).getStatusCode());
		}
	}

	@Test
	void upstreamFailureDoesNotAdvertiseCapacityRetry() {
		try (var fixture = new Fixture()) {
			fixture.provider.pending.completeExceptionally(new UpstreamStatusException(503, "unavailable"));
			var response = fixture.request("/v1/chat/completions", BODY);
			assertEquals(HttpStatus.BAD_GATEWAY, response.getStatusCode());
			assertNull(response.getHeaders().getFirst("Retry-After"));
			assertEquals(HttpStatus.OK, fixture.request("/v1/chat/completions", BODY).getStatusCode());
		}
	}

	@Test
	void synchronousAdapterFailureDoesNotLeakCapacity() {
		try (var fixture = new Fixture()) {
			fixture.adapter().failNext = true;
			assertEquals(HttpStatus.BAD_REQUEST, fixture.request("/v1/chat/completions", BODY).getStatusCode());
			fixture.provider.pending.complete(OK);
			assertEquals(HttpStatus.OK, fixture.request("/v1/chat/completions", BODY).getStatusCode());
		}
	}

	@Test
	void applicationContextsHaveIndependentCapacity() throws Exception {
		try (var one = new Fixture(); var two = new Fixture()) {
			var first = one.start();
			assertTrue(one.provider.started.await(2, TimeUnit.SECONDS));
			try {
				two.provider.pending.complete(OK);
				assertEquals(HttpStatus.OK, two.request("/v1/chat/completions", BODY).getStatusCode());
				assertEquals(HttpStatus.SERVICE_UNAVAILABLE, one.request("/v1/chat/completions", BODY).getStatusCode());
			}
			finally {
				first.cancel(true);
			}
		}
	}

	@Test
	void maintenanceRejectsBeforeBodyResolutionAndLeavesControlRoutesAvailable() {
		try (var fixture = new Fixture()) {
			var gate = new io.github.leohou0430.llmgw.engine.MaintenanceGate() {
				public boolean isMaintenance() {
					return true;
				}
			};
			fixture.admission().maintenanceGate(gate);
			var denied = fixture.request("/v1/chat/completions", "{bad");
			assertEquals(HttpStatus.SERVICE_UNAVAILABLE, denied.getStatusCode());
			assertEquals("1", denied.getHeaders().getFirst("Retry-After"));
			assertEquals(ProtocolCodec.errorJson("gateway is in recovery maintenance"),
					denied.getBodyAsString().block());
			assertEquals(0, fixture.adapter().calls.get());
			assertEquals(0, fixture.provider.calls.get());
			var mcpDenied = fixture.request("/mcp/demo", "{}");
			assertEquals(HttpStatus.SERVICE_UNAVAILABLE, mcpDenied.getStatusCode());
			assertEquals("1", mcpDenied.getHeaders().getFirst("Retry-After"));
			assertEquals(0, fixture.adapter().calls.get());
			assertEquals(HttpStatus.OK, fixture.request(HttpMethod.GET, "/admin/capacity-probe", "").getStatusCode());
			assertTrue(fixture.slots.tryAcquire());
			fixture.slots.release();
		}
	}

	@Test
	void maintenanceGateIsInstanceScoped() {
		try (var one = new Fixture(); var two = new Fixture()) {
			one.admission().maintenanceGate(() -> true);
			assertEquals(HttpStatus.SERVICE_UNAVAILABLE, one.request("/v1/chat/completions", BODY).getStatusCode());
			two.provider.pending.complete(OK);
			assertEquals(HttpStatus.OK, two.request("/v1/chat/completions", BODY).getStatusCode());
		}
	}

	@RestController
	static class ProbeAdminController {

		@GetMapping("/admin/capacity-probe")
		@ResponseStatus(HttpStatus.OK)
		public Mono<String> state() {
			return Mono.just("up");
		}

	}

	@Configuration(proxyBeanMethods = false)
	static class WebConfig extends WebFluxConfigurationSupport {

		@Override
		protected RequestMappingHandlerAdapter createRequestMappingHandlerAdapter() {
			return new CountingAdapter();
		}

	}

	static class CountingAdapter extends RequestMappingHandlerAdapter {

		final AtomicInteger calls = new AtomicInteger();

		volatile boolean failNext;

		@Override
		public Mono<HandlerResult> handle(ServerWebExchange exchange, Object handler) {
			calls.incrementAndGet();
			if (failNext) {
				failNext = false;
				throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
			}
			return super.handle(exchange, handler);
		}

	}

	static class PendingProvider implements UpstreamProvider {

		final AtomicInteger calls = new AtomicInteger();

		final CountDownLatch started = new CountDownLatch(1);

		final CompletableFuture<String> pending = new CompletableFuture<>();

		public String id() {
			return "pending";
		}

		public Flow.Publisher<String> streamRaw(UpstreamRequest request, HeaderListener listener) {
			throw new UnsupportedOperationException();
		}

		public void streamRawBlocking(UpstreamRequest request, ChunkSink sink) {
			throw new UnsupportedOperationException();
		}

		public String completeRaw(UpstreamRequest request, HeaderListener listener) {
			throw new UnsupportedOperationException();
		}

		public CompletableFuture<String> completeRawAsync(UpstreamRequest request, HeaderListener listener) {
			int count = calls.incrementAndGet();
			started.countDown();
			return count == 1 ? pending : CompletableFuture.completedFuture(OK);
		}

	}

	static class Fixture implements AutoCloseable {

		final PendingProvider provider = new PendingProvider();

		final AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext();

		final HttpHandler handler;

		final Semaphore slots;

		Fixture() {
			var properties = new GatewayProperties();
			properties.setMaxConcurrentRequests(1);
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
					return GatewayDecision.allow("tenant", request, target);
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
					return Map.of();
				}

				public List<String> toClient(Map<String, List<String>> values) {
					return List.of();
				}
			};
			var tasks = new TaskRouteSticky() {
				public void bind(String task, String routeId) {
				}

				public String resolve(String task) {
					return null;
				}
			};
			context.getEnvironment().setActiveProfiles("webflux");
			context.registerBean(GatewayProperties.class, () -> properties);
			context.register(WebConfig.class, WebfluxEngineConfiguration.class);
			context.registerBean(ProbeAdminController.class);
			context.registerBean(WebfluxGatewayController.class, () -> new WebfluxGatewayController(chain, router,
					provider, CircuitBreaker.noop(), properties, headers, tasks));
			context.getEnvironment()
				.getPropertySources()
				.addFirst(new org.springframework.core.env.MapPropertySource("spool-instance",
						java.util.Map.of("llmgw.spool-directory",
								java.nio.file.Path
									.of(System.getProperty("java.io.tmpdir"),
											"llmgw-capacity-" + java.util.UUID.randomUUID())
									.toString())));
			context.refresh();
			handler = WebHttpHandlerBuilder.applicationContext(context).build();
			slots = (Semaphore) org.springframework.test.util.ReflectionTestUtils
				.getField(context.getBean(WebfluxCapacityAdmission.class), "requests");
		}

		WebfluxCapacityAdmission admission() {
			return context.getBean(WebfluxCapacityAdmission.class);
		}

		CountingAdapter adapter() {
			return (CountingAdapter) context.getBean(RequestMappingHandlerAdapter.class);
		}

		CompletableFuture<Void> start() {
			return handler
				.handle(MockServerHttpRequest.post("/v1/chat/completions")
					.contentType(MediaType.APPLICATION_JSON)
					.body(BODY), new MockServerHttpResponse())
				.toFuture();
		}

		MockServerHttpResponse request(String path, String body) {
			return request(HttpMethod.POST, path, body);
		}

		MockServerHttpResponse request(HttpMethod method, String path, String body) {
			var response = new MockServerHttpResponse();
			handler
				.handle(MockServerHttpRequest.method(method, path).contentType(MediaType.APPLICATION_JSON).body(body),
						response)
				.block(Duration.ofSeconds(2));
			if (method == HttpMethod.POST && path.equals("/v1/chat/completions")
					&& response.getHeaders().getFirst("Retry-After") == null)
				awaitCapacity();
			return response;
		}

		void awaitCapacity() {
			// This white-box capacity fixture waits for the actual permit, not a
			// response-complete signal that precedes doFinally. A leak still fails.
			try {
				assertTrue(slots.tryAcquire(2, TimeUnit.SECONDS), "request capacity must be released");
				slots.release();
			}
			catch (InterruptedException error) {
				Thread.currentThread().interrupt();
				throw new AssertionError(error);
			}
		}

		public void close() {
			provider.pending.cancel(true);
			context.close();
		}

	}

}
