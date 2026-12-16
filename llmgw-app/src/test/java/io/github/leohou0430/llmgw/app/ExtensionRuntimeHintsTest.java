package io.github.leohou0430.llmgw.app;

import org.junit.jupiter.api.Test;
import org.springframework.aot.hint.RuntimeHints;
import io.github.leohou0430.llmgw.core.config.GatewayProperties;
import io.github.leohou0430.llmgw.core.protocol.DefaultProtocols;
import io.github.leohou0430.llmgw.governance.inmemory.DefaultGovernanceModule;
import io.github.leohou0430.llmgw.provider.http.jdk.JdkHttpModule;
import io.github.leohou0430.llmgw.provider.openai.OpenAiAuthenticator;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

class ExtensionRuntimeHintsTest {

	@Test
	void namedExtensionsAndPlainConfigurationAreIncludedInAotHints() {
		var hints = new RuntimeHints();
		new GatewayRuntimeHints.Registrar().registerHints(hints, getClass().getClassLoader());
		for (var type : new Class<?>[] { DefaultProtocols.Chat.class, DefaultGovernanceModule.class,
				JdkHttpModule.class, OpenAiAuthenticator.class, GatewayProperties.Redis.class,
				ControlRecoveryController.OpenBody.class,
				io.github.leohou0430.llmgw.idempotency.IdempotencyStore.Claim.class,
				io.github.leohou0430.llmgw.billing.BillingLedger.Disposition.class }) {
			assertNotNull(hints.reflection().getTypeHint(type), type.getName());
		}
		assertNull(hints.reflection()
			.getTypeHint(
					org.springframework.aot.hint.TypeReference.of("org.apache.dubbo.common.json.impl.FastJson2Impl")));
	}

	@Test
	void sqliteMigrationHoldersResolvedByNameAtRuntimeAreInAotHints() {
		var hints = new RuntimeHints();
		new GatewayRuntimeHints.Registrar().registerHints(hints, getClass().getClassLoader());
		for (String name : new String[] { "io.github.leohou0430.llmgw.billing.sqlite.BillingMigrations",
				"io.github.leohou0430.llmgw.idempotency.sqlite.IdempotencyMigrations",
				"io.github.leohou0430.llmgw.approval.sqlite.ApprovalMigrations" }) {
			assertNotNull(hints.reflection().getTypeHint(org.springframework.aot.hint.TypeReference.of(name)), name);
		}
	}

}
