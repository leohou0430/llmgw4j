package io.github.leohou0430.llmgw.app;

import io.github.leohou0430.llmgw.core.config.GatewayProperties;
import io.github.leohou0430.llmgw.core.governance.ApiKeyRegistry;
import io.github.leohou0430.llmgw.core.governance.AuditSink;
import io.github.leohou0430.llmgw.mcp.McpGatewayService;
import io.github.leohou0430.llmgw.mcp.McpHttpRequest;
import io.github.leohou0430.llmgw.mcp.McpHttpResponse;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.web.server.servlet.context.ServletWebServerApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.core.io.buffer.DefaultDataBufferFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.web.reactive.server.WebTestClient;
import reactor.core.publisher.Flux;

import java.io.ByteArrayInputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class McpGatewayControllerTest {

	private static final DefaultDataBufferFactory BUFFERS = new DefaultDataBufferFactory();

	private static final ApiKeyRegistry.ApiKey KEY = new ApiKeyRegistry.ApiKey("key-1", "test", 0, java.util.Set.of(),
			0, "", 0, Map.of("llmgw.tenantId", "tenant-1", "llmgw.projectId", "project-1"));

	@Test
	void oversizedDownstreamBodyIsRejectedBeforeSubscriptionAndStopsChunkedRead() {
		GatewayProperties properties = new GatewayProperties();
		properties.getMcp().setEnabled(true);
		properties.getMcp().setMaxBodyBytes(8);
		RecordingGateway gateway = new RecordingGateway();
		WebTestClient client = WebTestClient.bindToController(controller(properties, gateway, new RecordingKeys()))
			.argumentResolvers(configurer -> configurer.addCustomResolver(new McpBodyConfiguration.RawBodyResolver()))
			.build();

		AtomicInteger subscriptions = new AtomicInteger();
		Flux<DataBuffer> declaredTooLarge = Flux.defer(() -> {
			subscriptions.incrementAndGet();
			return Flux.error(new AssertionError("an oversized Content-Length must not subscribe to the body"));
		});
		client.post()
			.uri("/mcp/tools")
			.header(HttpHeaders.AUTHORIZATION, "Bearer valid")
			.header(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE)
			.header(HttpHeaders.CONTENT_LENGTH, "9")
			.body(declaredTooLarge, DataBuffer.class)
			.exchange()
			.expectStatus()
			.isEqualTo(413)
			.expectHeader()
			.contentType(MediaType.APPLICATION_JSON)
			.expectBody(String.class)
			.isEqualTo(
					"{\"jsonrpc\":\"2.0\",\"error\":{\"code\":-32600,\"message\":\"request body exceeds mcp.max-body-bytes\"}}");
		assertEquals(0, subscriptions.get());
		assertEquals(0, gateway.calls.get());

		AtomicInteger produced = new AtomicInteger();
		Flux<DataBuffer> chunkedTooLarge = Flux.generate(sink -> {
			if (produced.incrementAndGet() == 1) {
				sink.next(BUFFERS.wrap(new byte[9]));
			}
			else {
				sink.error(new AssertionError("the body must be cancelled after the first over-limit chunk"));
			}
		});
		client.post()
			.uri("/mcp/tools")
			.header(HttpHeaders.AUTHORIZATION, "Bearer valid")
			.header(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE)
			.body(chunkedTooLarge, DataBuffer.class)
			.exchange()
			.expectStatus()
			.isEqualTo(413)
			.expectBody(String.class)
			.isEqualTo(
					"{\"jsonrpc\":\"2.0\",\"error\":{\"code\":-32600,\"message\":\"request body exceeds mcp.max-body-bytes\"}}");
		assertEquals(1, produced.get());
		assertEquals(0, gateway.calls.get());
	}

	@Test
	void authenticationAndForwardingRunOnBoundedElastic() {
		GatewayProperties properties = new GatewayProperties();
		properties.getMcp().setEnabled(true);
		RecordingGateway gateway = new RecordingGateway();
		RecordingKeys keys = new RecordingKeys();
		WebTestClient client = WebTestClient.bindToController(controller(properties, gateway, keys))
			.argumentResolvers(configurer -> configurer.addCustomResolver(new McpBodyConfiguration.RawBodyResolver()))
			.build();

		client.post()
			.uri("/mcp/tools")
			.header(HttpHeaders.AUTHORIZATION, "Bearer valid")
			.header(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE)
			.bodyValue("{}")
			.exchange()
			.expectStatus()
			.isOk();

		assertTrue(keys.lookupThread.get().startsWith("boundedElastic-"), keys.lookupThread.get());
		assertTrue(gateway.handleThread.get().startsWith("boundedElastic-"), gateway.handleThread.get());
	}

	@Test
	void servletRuntimeBindsReactiveBodyAndEnforcesDeclaredLimit() throws Exception {
		var application = new SpringApplicationBuilder(ServletConfiguration.class).web(WebApplicationType.SERVLET)
			.profiles("vt");
		var context = (ServletWebServerApplicationContext) application
			.properties("spring.main.web-application-type=servlet", "spring.main.banner-mode=off",
					"logging.level.root=INFO", "gateway.mcp.enabled=true", "gateway.mcp.max-body-bytes=8")
			.run("--server.port=0");
		try {
			assertEquals(8, context.getBean(GatewayProperties.class).getMcp().getMaxBodyBytes());
			var gateway = context.getBean(RecordingGateway.class);
			var keys = context.getBean(RecordingKeys.class);
			var client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
			var uri = URI.create("http://127.0.0.1:" + context.getWebServer().getPort() + "/mcp/tools");

			var accepted = client.send(HttpRequest.newBuilder(uri)
				.timeout(Duration.ofSeconds(5))
				.header(HttpHeaders.AUTHORIZATION, "Bearer valid")
				.header(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE)
				.POST(HttpRequest.BodyPublishers.ofString("{}"))
				.build(), HttpResponse.BodyHandlers.ofString());
			assertEquals(200, accepted.statusCode(), accepted.body());
			assertEquals("{}", accepted.body());
			assertEquals("{}", new String(gateway.lastBody.get(), StandardCharsets.UTF_8));
			assertTrue(keys.lookupThread.get().toLowerCase(java.util.Locale.ROOT).contains("boundedelastic"),
					keys.lookupThread.get());
			assertTrue(gateway.handleThread.get().toLowerCase(java.util.Locale.ROOT).contains("boundedelastic"),
					gateway.handleThread.get());

			var rejected = client.send(HttpRequest.newBuilder(uri)
				.timeout(Duration.ofSeconds(5))
				.header(HttpHeaders.AUTHORIZATION, "Bearer valid")
				.header(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE)
				.POST(HttpRequest.BodyPublishers.ofString("123456789"))
				.build(), HttpResponse.BodyHandlers.ofString());
			assertEquals(413, rejected.statusCode());
			assertEquals(1, gateway.calls.get());

			var chunked = client.send(HttpRequest.newBuilder(uri)
				.timeout(Duration.ofSeconds(5))
				.header(HttpHeaders.AUTHORIZATION, "Bearer valid")
				.header(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE)
				.POST(HttpRequest.BodyPublishers
					.ofInputStream(() -> new ByteArrayInputStream("123456789".getBytes(StandardCharsets.UTF_8))))
				.build(), HttpResponse.BodyHandlers.ofString());
			assertEquals(413, chunked.statusCode());
			assertEquals(1, gateway.calls.get());
		}
		finally {
			context.close();
		}
	}

	@Configuration(proxyBeanMethods = false)
	@EnableAutoConfiguration
	@Import({ McpGatewayController.class, GatewayConfiguration.class })
	static class ServletConfiguration {

		@Bean
		RecordingKeys apiKeys() {
			return new RecordingKeys();
		}

		@Bean
		AuditSink audit() {
			return new NoAudit();
		}

		@Bean
		RecordingGateway gateway() {
			return new RecordingGateway();
		}

		@Bean
		ObjectProvider<McpGatewayService> gatewayProvider(RecordingGateway gateway) {
			return provider(gateway);
		}

	}

	private static McpGatewayController controller(GatewayProperties properties, McpGatewayService gateway,
			ApiKeyRegistry apiKeys) {
		return new McpGatewayController(provider(gateway), apiKeys, new NoAudit(), properties);
	}

	private static <T> ObjectProvider<T> provider(T value) {
		return new ObjectProvider<>() {
			@Override
			public T getObject() {
				return value;
			}
		};
	}

	private static final class RecordingKeys implements ApiKeyRegistry {

		private final AtomicReference<String> lookupThread = new AtomicReference<>();

		@Override
		public Optional<ApiKey> find(String token) {
			lookupThread.set(Thread.currentThread().getName());
			return "valid".equals(token) ? Optional.of(KEY) : Optional.empty();
		}

		@Override
		public java.util.Collection<ApiKey> all() {
			return List.of(KEY);
		}

	}

	private static final class NoAudit implements AuditSink {

		@Override
		public void emit(AuditEvent event) {
		}

		@Override
		public List<AuditEvent> recent(int limit) {
			return List.of();
		}

	}

	private static final class RecordingGateway implements McpGatewayService {

		private final AtomicInteger calls = new AtomicInteger();

		private final AtomicReference<String> handleThread = new AtomicReference<>();

		private final AtomicReference<byte[]> lastBody = new AtomicReference<>();

		@Override
		public McpHttpResponse handle(McpHttpRequest request) {
			handleThread.set(Thread.currentThread().getName());
			lastBody.set(request.body());
			calls.incrementAndGet();
			return McpHttpResponse.of(200, MediaType.APPLICATION_JSON_VALUE, "{}".getBytes(StandardCharsets.UTF_8));
		}

	}

}
