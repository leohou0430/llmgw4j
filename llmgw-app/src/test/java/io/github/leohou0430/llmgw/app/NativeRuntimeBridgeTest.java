package io.github.leohou0430.llmgw.app;

import io.github.leohou0430.llmgw.core.config.GatewayProperties;
import io.github.leohou0430.llmgw.core.governance.TokenLimiter;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.boot.context.properties.ConfigurationPropertiesBindingPostProcessor;
import org.springframework.core.env.MapPropertySource;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class NativeRuntimeBridgeTest {

	@TempDir
	Path folder;

	private AnnotationConfigApplicationContext context(Map<String, Object> properties) {
		var c = new AnnotationConfigApplicationContext();
		c.getEnvironment()
			.getPropertySources()
			.remove(org.springframework.core.env.StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME);
		c.getEnvironment()
			.getPropertySources()
			.remove(org.springframework.core.env.StandardEnvironment.SYSTEM_PROPERTIES_PROPERTY_SOURCE_NAME);
		var values = new HashMap<String, Object>(properties);
		values.put("gateway.keys-store-path", folder.resolve("keys.json").toString());
		c.getEnvironment().getPropertySources().addFirst(new MapPropertySource("test", values));
		ConfigurationPropertiesBindingPostProcessor.register(c);
		c.register(GatewayConfiguration.class, GatewayRuntimeConfiguration.class);
		return c;
	}

	@Test
	void configuredNamedModuleReplacesTheExportedNativeService() {
		try (var c = context(Map.of("gateway.extension-modules[0]", "test-policy"))) {
			c.refresh();
			assertInstanceOf(TestPolicyModule.DenyLimiter.class, c.getBean(TokenLimiter.class));
		}
	}

	@Test
	void unknownConfiguredModuleFailsStartup() {
		try (var c = context(Map.of("gateway.extension-modules[0]", "missing-module"))) {
			assertThrows(RuntimeException.class, c::refresh);
		}
	}

	@Test
	void legacyTlsAndTimeoutAreMappedUnlessCanonicalValuesAreProvided() {
		try (var c = context(Map.of("spring.data.redis.ssl.enabled", "true", "spring.data.redis.timeout", "3s"))) {
			c.refresh();
			var p = c.getBean(GatewayProperties.class);
			assertTrue(p.getRedis().isSsl());
			assertEquals(3000, p.getRedis().getTimeoutMs());
		}
		try (var c = context(Map.of("spring.data.redis.ssl.enabled", "true", "gateway.redis.ssl", "false"))) {
			c.refresh();
			assertFalse(c.getBean(GatewayProperties.class).getRedis().isSsl());
		}
	}

	@Test
	void optionalExportsRetainDefinitionsWhenDisabledDuringAot() {
		try (var c = context(Map.of())) {
			c.refreshForAotProcessing(new org.springframework.aot.hint.RuntimeHints());
			assertTrue(c.containsBeanDefinition("recordingStore"), "runtime recording switch needs an AOT definition");
			assertTrue(c.containsBeanDefinition("mcpGatewayService"), "runtime MCP switch needs an AOT definition");
			for (String bean : java.util.List.of("billingLedger", "priceBook", "billingMeter"))
				assertTrue(c.containsBeanDefinition(bean), bean + " runtime billing switch needs an AOT definition");
		}
	}

	@Test
	void disabledOptionalExportsDoNotResolveMissingNativeBindings() {
		try (var c = context(Map.of())) {
			c.refresh();
			assertNull(c.getBeanProvider(io.github.leohou0430.llmgw.recording.RecordingStore.class).getIfAvailable());
			assertNull(c.getBeanProvider(io.github.leohou0430.llmgw.mcp.McpGatewayService.class).getIfAvailable());
		}
	}

	@Test
	void enabledOptionalExportsAreTheNativeGraphInstances() {
		String previous = System.getProperty("llmgw.recording.directory");
		System.setProperty("llmgw.recording.directory", folder.resolve("recordings").toString());
		try (var c = context(Map.of("gateway.recording.enabled", "true", "gateway.mcp.enabled", "true"))) {
			c.refresh();
			var nativeGraph = c.getBean(io.github.leohou0430.llmgw.core.extension.ExtensionContext.class);
			assertSame(nativeGraph.get(io.github.leohou0430.llmgw.recording.RecordingStore.class),
					c.getBean(io.github.leohou0430.llmgw.recording.RecordingStore.class));
			assertSame(nativeGraph.get(io.github.leohou0430.llmgw.mcp.McpGatewayService.class),
					c.getBean(io.github.leohou0430.llmgw.mcp.McpGatewayService.class));
		}
		finally {
			if (previous == null)
				System.clearProperty("llmgw.recording.directory");
			else
				System.setProperty("llmgw.recording.directory", previous);
		}
	}

	@Test
	void defaultOffAotRetainsBothEngineRecordingInjectionPoints() throws Exception {
		for (var engine : Map
			.of("webflux", io.github.leohou0430.llmgw.engine.webflux.WebfluxGatewayController.class, "vt",
					io.github.leohou0430.llmgw.engine.vt.VirtualThreadGatewayController.class)
			.entrySet()) {
			try (var c = context(Map.of())) {
				c.getEnvironment().setActiveProfiles(engine.getKey());
				c.register(engine.getValue());
				var files = new org.springframework.aot.generate.InMemoryGeneratedFiles();
				var generation = new org.springframework.aot.generate.DefaultGenerationContext(
						new org.springframework.aot.generate.ClassNameGenerator(
								org.springframework.javapoet.ClassName.get(NativeRuntimeBridgeTest.class)),
						files);
				new org.springframework.context.aot.ApplicationContextAotGenerator().processAheadOfTime(c, generation);
				generation.writeGeneratedContent();
				StringBuilder source = new StringBuilder();
				for (var file : files.getGeneratedFiles(org.springframework.aot.generate.GeneratedFiles.Kind.SOURCE)
					.values()) {
					try (var input = file.getInputStream()) {
						source.append(new String(input.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8));
					}
				}
				assertTrue(java.util.regex.Pattern.compile("(?s)forMethod\\([^;]*\"recordingStore\"")
					.matcher(source)
					.find(), engine.getKey() + " AOT must retain optional recording setter resolution");
				assertTrue(
						java.util.regex.Pattern.compile("(?s)forMethod\\([^;]*\"billingPack\"").matcher(source).find(),
						engine.getKey() + " AOT must retain the three-argument billing setter resolution");
			}
		}
	}

	@Test
	void disabledBillingDoesNotExportEvenExplicitlyLoadedNativeBillingModule() {
		try (var c = context(Map.of("gateway.extension-modules[0]", "billing-sqlite"))) {
			c.refresh();
			assertTrue(c.getBean(io.github.leohou0430.llmgw.core.extension.ExtensionContext.class)
				.contains(io.github.leohou0430.llmgw.billing.BillingLedger.class));
			assertNull(c.getBeanProvider(io.github.leohou0430.llmgw.billing.BillingLedger.class).getIfAvailable());
			assertNull(c.getBeanProvider(io.github.leohou0430.llmgw.billing.PriceBook.class).getIfAvailable());
			assertNull(c.getBeanProvider(io.github.leohou0430.llmgw.billing.BillingMeter.class).getIfAvailable());
		}
	}

	@Test
	void enabledBillingExportsTheNativeGraphInstances() {
		try (var c = context(Map.of("gateway.billing.enabled", "true"))) {
			c.refresh();
			var graph = c.getBean(io.github.leohou0430.llmgw.core.extension.ExtensionContext.class);
			for (Class<?> type : java.util.List.of(io.github.leohou0430.llmgw.billing.BillingLedger.class,
					io.github.leohou0430.llmgw.billing.PriceBook.class,
					io.github.leohou0430.llmgw.billing.BillingMeter.class))
				assertSame(graph.get(type), c.getBean(type));
		}
	}

	@Test
	void disabledMcpAndRecordingDoNotExportExplicitNativeBindings() {
		var properties = new GatewayProperties();
		try (var graph = new io.github.leohou0430.llmgw.core.extension.ExtensionContext()) {
			graph.external(GatewayProperties.class, properties);
			graph.external(io.github.leohou0430.llmgw.mcp.McpSettings.class,
					GatewayRuntimeConfiguration.mcpSettings(properties));
			graph.loadModule("mcp-default");
			graph.loadModule("recording-local");
			graph.seal();
			assertTrue(graph.contains(io.github.leohou0430.llmgw.mcp.McpGatewayService.class));
			assertTrue(graph.contains(io.github.leohou0430.llmgw.recording.RecordingStore.class));
			var bridge = new GatewayRuntimeConfiguration();
			assertNull(bridge.mcpGatewayService(graph));
			assertNull(bridge.recordingStore(graph));
		}
	}

}
