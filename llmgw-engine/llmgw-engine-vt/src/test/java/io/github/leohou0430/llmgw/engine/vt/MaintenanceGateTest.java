package io.github.leohou0430.llmgw.engine.vt;

import io.github.leohou0430.llmgw.core.protocol.ProtocolCodec;
import io.github.leohou0430.llmgw.engine.EngineKind;
import io.github.leohou0430.llmgw.engine.MaintenanceGate;
import jakarta.servlet.FilterChain;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import java.nio.charset.StandardCharsets;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;

class MaintenanceGateTest {

	@Test
	void closedGateDoesNotReadTheBodyOrContinueTheChain() throws Exception {
		var filter = new VirtualThreadMaintenanceFilter(() -> true);
		var request = new MockHttpServletRequest("POST", "/v1/audio/transcriptions") {
			@Override
			public jakarta.servlet.ServletInputStream getInputStream() {
				throw new IllegalStateException("body must not be read");
			}
		};
		request.setContentType("multipart/form-data; boundary=b");
		var response = new MockHttpServletResponse();
		var calls = new AtomicInteger();
		filter.doFilter(request, response, (req, res) -> calls.incrementAndGet());
		assertEquals(503, response.getStatus());
		assertEquals("1", response.getHeader("Retry-After"));
		assertEquals(ProtocolCodec.errorJson("gateway is in recovery maintenance"),
				response.getContentAsString(StandardCharsets.UTF_8));
		assertEquals(0, calls.get());
	}

	@Test
	void filterRegistrationCoversMcpPaths() {
		String previousEngine = System.getProperty(EngineKind.SYSTEM_PROPERTY);
		try {
			var beans = new DefaultListableBeanFactory();
			beans.registerSingleton("maintenanceGate", (MaintenanceGate) () -> true);
			var registration = new VirtualThreadEngineConfiguration()
				.recoveryMaintenanceFilter(beans.getBeanProvider(MaintenanceGate.class));
			assertEquals(Set.of("/v1/*", "/v1beta/*", "/mcp", "/mcp/*"), Set.copyOf(registration.getUrlPatterns()));
		}
		finally {
			if (previousEngine == null) {
				System.clearProperty(EngineKind.SYSTEM_PROPERTY);
			}
			else {
				System.setProperty(EngineKind.SYSTEM_PROPERTY, previousEngine);
			}
		}
	}

	@Test
	void mcpCannotBypassTheMaintenanceGate() throws Exception {
		var filter = new VirtualThreadMaintenanceFilter(() -> true);
		var response = new MockHttpServletResponse();
		var calls = new AtomicInteger();
		filter.doFilter(new MockHttpServletRequest("POST", "/mcp/demo"), response,
				(req, res) -> calls.incrementAndGet());
		assertEquals(503, response.getStatus());
		assertEquals("1", response.getHeader("Retry-After"));
		assertEquals(0, calls.get());
	}

	@Test
	void healthAndControlBypassTheGateAndInstancesAreIndependent() throws Exception {
		var closed = new VirtualThreadMaintenanceFilter(() -> true);
		var open = new VirtualThreadMaintenanceFilter(() -> false);
		var calls = new AtomicInteger();
		FilterChain chain = (req, res) -> calls.incrementAndGet();
		for (String path : new String[] { "/actuator/health", "/admin/snapshot", "/control/recordings/call" }) {
			var response = new MockHttpServletResponse();
			closed.doFilter(new MockHttpServletRequest("GET", path), response, chain);
			assertEquals(200, response.getStatus());
		}
		var response = new MockHttpServletResponse();
		open.doFilter(new MockHttpServletRequest("POST", "/v1/chat/completions"), response, chain);
		assertEquals(200, response.getStatus());
		assertEquals(4, calls.get());
	}

	@Test
	void openingTheGateRestoresDataPlaneTraffic() throws Exception {
		var state = new boolean[] { true };
		MaintenanceGate gate = () -> state[0];
		var filter = new VirtualThreadMaintenanceFilter(gate);
		var calls = new AtomicInteger();
		FilterChain chain = (req, res) -> calls.incrementAndGet();
		var request = new MockHttpServletRequest("POST", "/v1/chat/completions");
		request.setContent(new byte[0]);
		var denied = new MockHttpServletResponse();
		filter.doFilter(request, denied, chain);
		assertEquals(503, denied.getStatus());
		state[0] = false;
		var response = new MockHttpServletResponse();
		filter.doFilter(request, response, chain);
		assertEquals(200, response.getStatus());
		assertEquals(1, calls.get());
	}

}
