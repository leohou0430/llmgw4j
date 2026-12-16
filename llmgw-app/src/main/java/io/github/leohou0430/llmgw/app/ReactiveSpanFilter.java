package io.github.leohou0430.llmgw.app;

import java.util.concurrent.atomic.AtomicReference;

import io.github.leohou0430.llmgw.core.config.GatewayProperties;
import io.github.leohou0430.llmgw.core.governance.GatewayContext;
import io.github.leohou0430.llmgw.engine.webflux.WebfluxGatewayController.RequestObserver;
import io.github.leohou0430.llmgw.governance.inmemory.DefaultGovernanceChain;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.http.server.reactive.observation.ServerRequestObservationContext;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilter;
import org.springframework.web.server.WebFilterChain;
import reactor.core.publisher.Mono;

@Component
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.REACTIVE)
final class ReactiveSpanFilter implements WebFilter {

	private final GatewayProperties properties;

	ReactiveSpanFilter(GatewayProperties properties) {
		this.properties = properties;
	}

	@Override
	public Mono<Void> filter(ServerWebExchange exchange, WebFilterChain chain) {
		var observation = ServerRequestObservationContext.findCurrent(exchange.getAttributes());
		if (observation.isEmpty() || !properties.isGovernanceEnabled()) {
			return chain.filter(exchange);
		}
		var request = new AtomicReference<GatewayContext>();
		RequestObserver observer = request::set;
		return chain.filter(exchange)
			.contextWrite(view -> view.put(RequestObserver.class, observer))
			.doOnSuccess(ignored -> tag(observation.get(), request.get(),
					exchange.getResponse().getStatusCode() == null
							|| !exchange.getResponse().getStatusCode().isError()))
			.doOnError(error -> tag(observation.get(), request.get(), false))
			.doOnCancel(() -> tag(observation.get(), request.get(), false));
	}

	private static void tag(ServerRequestObservationContext observation, GatewayContext request, boolean success) {
		if (request != null) {
			try {
				GenAiSpanBridge.tag(observation, DefaultGovernanceChain.spanSnapshot(request, success));
			}
			catch (RuntimeException ignored) {
				// Telemetry must never change the response or settlement.
			}
		}
	}

}
