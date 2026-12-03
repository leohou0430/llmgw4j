package io.github.leohou0430.llmgw.engine.vt;

import io.github.leohou0430.llmgw.core.protocol.ProtocolCodec;
import io.github.leohou0430.llmgw.engine.EngineHeaders;
import io.github.leohou0430.llmgw.engine.EngineReasons;
import io.github.leohou0430.llmgw.engine.MaintenanceGate;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.nio.charset.StandardCharsets;

final class VirtualThreadMaintenanceFilter extends OncePerRequestFilter {

	private final MaintenanceGate gate;

	VirtualThreadMaintenanceFilter(MaintenanceGate gate) {
		this.gate = gate;
	}

	@Override
	protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
			throws ServletException, IOException {
		if (gate != null && gate.isMaintenance() && MaintenanceGate.isDataPath(request.getRequestURI())) {
			response.setStatus(HttpServletResponse.SC_SERVICE_UNAVAILABLE);
			response.setHeader(EngineHeaders.RETRY_AFTER, "1");
			response.setContentType("application/json");
			response.setCharacterEncoding(StandardCharsets.UTF_8.name());
			response.getWriter().write(ProtocolCodec.errorJson(EngineReasons.RECOVERY_MAINTENANCE));
			return;
		}
		chain.doFilter(request, response);
	}

}
