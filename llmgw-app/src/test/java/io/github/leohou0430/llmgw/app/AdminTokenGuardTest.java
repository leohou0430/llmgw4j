package io.github.leohou0430.llmgw.app;

import io.github.leohou0430.llmgw.control.AdminTokenDecision;
import io.github.leohou0430.llmgw.control.AdminTokenMode;
import io.github.leohou0430.llmgw.control.local.DefaultAdminTokenPolicy;
import io.github.leohou0430.llmgw.control.local.RestrictedNetworks;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AdminTokenGuardTest {

	private static AdminTokenGuard guard(AdminTokenMode mode, String networks, boolean configured) {
		return new AdminTokenGuard(new DefaultAdminTokenPolicy(), mode, new RestrictedNetworks(networks), configured);
	}

	@Test
	void disabledDeniesLoopbackWhenTokenConfigured() {
		AdminTokenDecision decision = guard(AdminTokenMode.DISABLED, "", true).evaluate("127.0.0.1");

		assertFalse(decision.allowed());
		assertFalse(decision.emergencyPlatform());
	}

	@Test
	void migrationAllowsLoopbackAsEmergency() {
		AdminTokenDecision decision = guard(AdminTokenMode.MIGRATION, "", true).evaluate("127.0.0.1");

		assertTrue(decision.allowed());
		assertTrue(decision.emergencyPlatform());
	}

	@Test
	void migrationAllowsRestrictedNetworkButRejectsPublic() {
		AdminTokenGuard guard = guard(AdminTokenMode.MIGRATION, "10.1.0.0/16", true);

		assertTrue(guard.evaluate("10.1.2.3").allowed());
		assertFalse(guard.evaluate("203.0.113.5").allowed());
	}

	@Test
	void unconfiguredDemoOnlyAllowsLoopback() {
		AdminTokenGuard guard = guard(AdminTokenMode.DISABLED, "", false);

		for (String address : new String[] { "127.0.0.1", "::1", "::ffff:127.0.0.1" }) {
			AdminTokenDecision decision = guard.evaluate(address);
			assertTrue(decision.allowed(), address);
			assertFalse(decision.emergencyPlatform(), address);
		}
		for (String address : new String[] { "203.0.113.5", null }) {
			AdminTokenDecision decision = guard.evaluate(address);
			assertFalse(decision.allowed(), address);
			assertFalse(decision.emergencyPlatform(), address);
		}
	}

}
