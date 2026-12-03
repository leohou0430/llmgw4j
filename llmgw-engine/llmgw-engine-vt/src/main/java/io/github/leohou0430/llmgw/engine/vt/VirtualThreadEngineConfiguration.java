package io.github.leohou0430.llmgw.engine.vt;

import io.github.leohou0430.llmgw.engine.MaintenanceGate;
import io.github.leohou0430.llmgw.engine.AbstractEngineConfiguration;
import io.github.leohou0430.llmgw.engine.EngineKind;
import io.github.leohou0430.llmgw.engine.EngineProfiles;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.core.Ordered;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;

@Configuration
@Profile(EngineProfiles.VT)
public class VirtualThreadEngineConfiguration extends AbstractEngineConfiguration {

	@Bean
	public FilterRegistrationBean<VirtualThreadMaintenanceFilter> recoveryMaintenanceFilter(
			ObjectProvider<MaintenanceGate> maintenanceGates) {
		var registration = new FilterRegistrationBean<VirtualThreadMaintenanceFilter>(
				new VirtualThreadMaintenanceFilter(maintenanceGates.getIfAvailable()));
		registration.setOrder(Ordered.HIGHEST_PRECEDENCE);
		registration.addUrlPatterns("/v1/*", "/v1beta/*", "/mcp", "/mcp/*");
		return registration;
	}

	public VirtualThreadEngineConfiguration() {
		super(EngineKind.VT);
	}

}
