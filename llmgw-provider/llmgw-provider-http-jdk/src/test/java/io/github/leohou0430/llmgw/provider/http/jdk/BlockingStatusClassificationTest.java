package io.github.leohou0430.llmgw.provider.http.jdk;

import com.sun.net.httpserver.HttpServer;
import io.github.leohou0430.llmgw.core.config.GatewayProperties;
import io.github.leohou0430.llmgw.core.upstream.UpstreamRequest;
import io.github.leohou0430.llmgw.core.upstream.UpstreamStatusException;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class BlockingStatusClassificationTest {

	@Test
	void rateLimitKeepsItsStatusAndRetryAfterForTheRetryPlanner() throws Exception {
		assertStatus(429, "rate limited");
	}

	@Test
	void contextOverflowKeepsItsStatusForFallbackClassification() throws Exception {
		assertStatus(400, "context_length_exceeded");
	}

	private void assertStatus(int status, String detail) throws Exception {
		HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
		server.createContext("/", exchange -> {
			exchange.getRequestBody().readAllBytes();
			byte[] body = detail.getBytes(StandardCharsets.UTF_8);
			exchange.getResponseHeaders().set("Retry-After", "7");
			exchange.sendResponseHeaders(status, body.length);
			try (var output = exchange.getResponseBody()) {
				output.write(body);
			}
		});
		server.start();
		try (var upstream = new JdkHttpUpstream(new GatewayProperties())) {
			var request = new UpstreamRequest("{}", "http://127.0.0.1:" + server.getAddress().getPort(), "", "m", true,
					5000);
			var error = assertThrows(UpstreamStatusException.class, () -> upstream.streamRawBlocking(request, line -> {
				throw new AssertionError("error body must not be forwarded as SSE");
			}));
			assertEquals(status, error.status());
			assertEquals(7000, error.retryAfterMs());
		}
		finally {
			server.stop(0);
		}
	}

}
