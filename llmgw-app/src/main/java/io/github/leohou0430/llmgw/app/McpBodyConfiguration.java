package io.github.leohou0430.llmgw.app;

import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.MethodParameter;
import org.springframework.core.ResolvableType;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.core.io.buffer.DefaultDataBufferFactory;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.support.WebDataBinderFactory;
import org.springframework.web.context.request.NativeWebRequest;
import org.springframework.web.method.support.HandlerMethodArgumentResolver;
import org.springframework.web.method.support.ModelAndViewContainer;
import org.springframework.web.reactive.BindingContext;
import org.springframework.web.reactive.config.WebFluxConfigurer;
import org.springframework.web.reactive.result.method.annotation.ArgumentResolverConfigurer;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.util.List;

@Configuration(proxyBeanMethods = false)
public class McpBodyConfiguration {

	@Configuration(proxyBeanMethods = false)
	@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.REACTIVE)
	static class ReactiveConfiguration implements WebFluxConfigurer {

		@Override
		public void configureArgumentResolvers(ArgumentResolverConfigurer configurer) {
			configurer.addCustomResolver(new RawBodyResolver());
		}

	}

	@Configuration(proxyBeanMethods = false)
	@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
	static class ServletConfiguration implements WebMvcConfigurer {

		@Override
		public void addArgumentResolvers(List<HandlerMethodArgumentResolver> argumentResolvers) {
			argumentResolvers.add(new RawBodyResolver());
		}

	}

	static final class RawBodyResolver implements HandlerMethodArgumentResolver,
			org.springframework.web.reactive.result.method.HandlerMethodArgumentResolver {

		@Override
		public boolean supportsParameter(MethodParameter parameter) {
			return parameter.getContainingClass() == McpGatewayController.class
					&& parameter.getParameterType() == Flux.class
					&& ResolvableType.forMethodParameter(parameter).getGeneric().resolve() == DataBuffer.class;
		}

		@Override
		public Object resolveArgument(MethodParameter parameter, ModelAndViewContainer mavContainer,
				NativeWebRequest webRequest, WebDataBinderFactory binderFactory) {
			var request = webRequest.getNativeRequest(jakarta.servlet.http.HttpServletRequest.class);
			if (request == null) {
				throw new IllegalStateException("MCP body requires an HttpServletRequest");
			}
			return servletBody(request);
		}

		@Override
		public Mono<Object> resolveArgument(MethodParameter parameter, BindingContext bindingContext,
				ServerWebExchange exchange) {
			return Mono.just(exchange.getRequest().getBody());
		}

		private static Flux<DataBuffer> servletBody(jakarta.servlet.http.HttpServletRequest request) {
			return Flux.<DataBuffer, InputStream>generate(() -> {
				try {
					return request.getInputStream();
				}
				catch (IOException error) {
					throw new UncheckedIOException(error);
				}
			}, (input, sink) -> {
				try {
					byte[] bytes = new byte[8192];
					int count = input.read(bytes);
					if (count < 0) {
						sink.complete();
					}
					else {
						sink.next(DefaultDataBufferFactory.sharedInstance.wrap(ByteBuffer.wrap(bytes, 0, count)));
					}
				}
				catch (IOException error) {
					sink.error(new HttpMessageNotReadableException("cannot read MCP request body", error, null));
				}
				return input;
			}, input -> {
				try {
					input.close();
				}
				catch (IOException error) {
					throw new UncheckedIOException(error);
				}
			}).subscribeOn(Schedulers.boundedElastic());
		}

	}

}
