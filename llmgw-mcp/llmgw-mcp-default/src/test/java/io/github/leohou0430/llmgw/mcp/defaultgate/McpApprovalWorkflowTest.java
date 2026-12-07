package io.github.leohou0430.llmgw.mcp.defaultgate;

import io.github.leohou0430.llmgw.approval.sqlite.SqliteApprovalService;
import io.github.leohou0430.llmgw.mcp.McpAccessPolicy;
import io.github.leohou0430.llmgw.mcp.McpHttpRequest;
import io.github.leohou0430.llmgw.mcp.McpHttpResponse;
import io.github.leohou0430.llmgw.mcp.McpRule;
import io.github.leohou0430.llmgw.mcp.McpServerDef;
import io.github.leohou0430.llmgw.mcp.McpSettings;
import io.github.leohou0430.llmgw.persistence.sqlite.Migrations;
import io.github.leohou0430.llmgw.persistence.sqlite.SchemaMigrator;
import io.github.leohou0430.llmgw.persistence.sqlite.SqliteContext;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.json.JsonMapper;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class McpApprovalWorkflowTest {

	@TempDir
	Path directory;

	private static final JsonMapper JSON = JsonMapper.builder().build();

	private static McpSettings settings(DefaultMcpGatewayServiceTest.FakeUpstream upstream, String version) {
		return new McpSettings(List.of(new McpServerDef("tools", upstream.url(), false, "secret", version)),
				List.of(new McpRule("user-1", "tools", "*", "require-approval")), 0, List.of(), 5000);
	}

	private static McpHttpRequest request(String approval, String arguments) {
		var headers = new LinkedHashMap<String, List<String>>();
		headers.put("Content-Type", List.of("application/json"));
		headers.put("Accept", List.of("application/json"));
		headers.put("MCP-Protocol-Version", List.of("2026-07-28"));
		headers.put("Mcp-Method", List.of("tools/call"));
		headers.put("Mcp-Name", List.of("refund"));
		if (approval != null)
			headers.put(DefaultMcpGatewayService.APPROVAL_HEADER, List.of(approval));
		String body = "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/call\",\"params\":{\"_meta\":{"
				+ "\"io.modelcontextprotocol/protocolVersion\":\"2026-07-28\",\"io.modelcontextprotocol/clientCapabilities\":{}},"
				+ "\"name\":\"refund\",\"arguments\":" + arguments + "}}";
		return new McpHttpRequest("POST", "/mcp/tools", headers, body.getBytes(java.nio.charset.StandardCharsets.UTF_8),
				"user-1", "tenant-1", "project-1");
	}

	private static String approvalId(McpHttpResponse response) {
		assertEquals(202, response.status());
		String id = JSON.readTree(response.body()).path("approvalId").asString();
		assertFalse(id.isBlank());
		assertEquals(List.of("/control/approvals/" + id), response.headers().get("Location"));
		return id;
	}

	@Test
	void pendingApprovalCanBeDecidedAndExecutedOnlyOnceAcrossRestart() throws Exception {
		var upstream = new DefaultMcpGatewayServiceTest.FakeUpstream(false);
		try (var db = new SqliteContext(directory.resolve("workflow.db"), 1000)) {
			new SchemaMigrator(db).migrate(Migrations.all());
			var approvals = new SqliteApprovalService(db);
			var config = settings(upstream, "release-1");
			String id;
			try (var gateway = new DefaultMcpGatewayService(config, new ConfiguredMcpAccessPolicy(config), approvals)) {
				id = approvalId(gateway.handle(request(null, "{\"amount\":7}")));
				assertEquals(1, approvals.pending("tenant-1").size());
				assertEquals(0, upstream.received.size());
				assertEquals(id, approvalId(gateway.handle(request(id, "{\"amount\":7}"))));
				approvals.decide(id, true, "admin", "approved", System.currentTimeMillis());
				assertEquals(403, gateway.handle(request(id, "{\"amount\":8}")).status());
				assertEquals(200, gateway.handle(request(id, "{\"amount\":7}")).status());
				assertEquals(409, gateway.handle(request(id, "{\"amount\":7}")).status());
				assertEquals(1, upstream.received.size());
				assertNull(upstream.received.getFirst().firstHeader(DefaultMcpGatewayService.APPROVAL_HEADER));
			}
			try (var restarted = new DefaultMcpGatewayService(config, new ConfiguredMcpAccessPolicy(config),
					new SqliteApprovalService(db))) {
				assertEquals(409, restarted.handle(request(id, "{\"amount\":7}")).status());
				assertEquals(1, upstream.received.size());
			}
		}
		finally {
			upstream.close();
		}
	}

	@Test
	void concurrentApprovedResubmissionsExecuteOnlyOnce() throws Exception {
		var upstream = new DefaultMcpGatewayServiceTest.FakeUpstream(false);
		try (var db = new SqliteContext(directory.resolve("concurrent.db"), 1000)) {
			new SchemaMigrator(db).migrate(Migrations.all());
			var approvals = new SqliteApprovalService(db);
			var config = settings(upstream, "");
			try (var gateway = new DefaultMcpGatewayService(config, new ConfiguredMcpAccessPolicy(config), approvals);
					var executor = Executors.newVirtualThreadPerTaskExecutor()) {
				String id = approvalId(gateway.handle(request(null, "{}")));
				approvals.decide(id, true, "admin", "approved", System.currentTimeMillis());
				var calls = new ArrayList<Future<McpHttpResponse>>();
				for (int i = 0; i < 12; i++)
					calls.add(executor.submit(() -> gateway.handle(request(id, "{}"))));
				int successful = 0;
				for (var call : calls) {
					int status = call.get().status();
					if (status == 200)
						successful++;
					else
						assertEquals(409, status);
				}
				assertEquals(1, successful);
				assertEquals(1, upstream.received.size());
			}
		}
		finally {
			upstream.close();
		}
	}

	@Test
	void revokedChangedVersionAndChangedPolicyRejectBeforeExecution() throws Exception {
		var upstream = new DefaultMcpGatewayServiceTest.FakeUpstream(false);
		try (var db = new SqliteContext(directory.resolve("binding.db"), 1000)) {
			new SchemaMigrator(db).migrate(Migrations.all());
			var approvals = new SqliteApprovalService(db);
			var config = settings(upstream, "v1");
			var allowed = new AtomicBoolean(true);
			McpAccessPolicy policy = query -> allowed.get()
					? McpAccessPolicy.McpDecision.requireApproval("tools/refund")
					: McpAccessPolicy.McpDecision.deny("withdrawn");
			try (var gateway = new DefaultMcpGatewayService(config, policy, approvals)) {
				String id = approvalId(gateway.handle(request(null, "{}")));
				approvals.decide(id, true, "admin", "approved", System.currentTimeMillis());
				var changed = settings(upstream, "v2");
				try (var gatewayV2 = new DefaultMcpGatewayService(changed, policy, approvals)) {
					assertEquals(403, gatewayV2.handle(request(id, "{}")).status());
				}
				allowed.set(false);
				assertEquals(403, gateway.handle(request(id, "{}")).status());
				allowed.set(true);
				approvals.revoke(id, "admin", "withdrawn", System.currentTimeMillis());
				assertEquals(403, gateway.handle(request(id, "{}")).status());
				assertTrue(upstream.received.isEmpty());
			}
		}
		finally {
			upstream.close();
		}
	}

	@Test
	void claimedExecutionIsNotRetriedAfterUpstreamFailureOrPolicyRelaxation() throws Exception {
		var upstream = new DefaultMcpGatewayServiceTest.FakeUpstream(false);
		upstream.targetResponse = "{\"jsonrpc\":\"2.0\",\"id\":9,\"result\":{}}";
		try (var db = new SqliteContext(directory.resolve("unknown.db"), 1000)) {
			new SchemaMigrator(db).migrate(Migrations.all());
			var approvals = new SqliteApprovalService(db);
			var config = settings(upstream, "v1");
			try (var gateway = new DefaultMcpGatewayService(config, new ConfiguredMcpAccessPolicy(config), approvals)) {
				String id = approvalId(gateway.handle(request(null, "{}")));
				approvals.decide(id, true, "admin", "approved", System.currentTimeMillis());
				assertEquals(502, gateway.handle(request(id, "{}")).status());
				assertEquals(409, gateway.handle(request(id, "{}")).status());
				try (var relaxed = new DefaultMcpGatewayService(config, query -> McpAccessPolicy.McpDecision.allow(),
						approvals)) {
					assertEquals(409, relaxed.handle(request(id, "{}")).status());
				}
				assertEquals(1, upstream.received.size());
			}
		}
		finally {
			upstream.close();
		}
	}

	@Test
	void expiredForeignSubjectAndChangedServerConfigurationCannotExecute() throws Exception {
		var upstream = new DefaultMcpGatewayServiceTest.FakeUpstream(false);
		try (var db = new SqliteContext(directory.resolve("expired.db"), 1000)) {
			new SchemaMigrator(db).migrate(Migrations.all());
			var approvals = new SqliteApprovalService(db);
			var config = settings(upstream, "v1");
			try (var gateway = new DefaultMcpGatewayService(config, new ConfiguredMcpAccessPolicy(config), approvals)) {
				String id = approvalId(gateway.handle(request(null, "{}")));
				approvals.decide(id, true, "admin", "approved", System.currentTimeMillis());
				var original = request(id, "{}");
				var foreign = new McpHttpRequest(original.httpMethod(), original.path(), original.headers(),
						original.body(), "user-1", "tenant-2", "project-1");
				assertEquals(403, gateway.handle(foreign).status());
				for (var changed : List.of(
						new McpServerDef("tools", upstream.url() + "?changed", false, "secret", "v1"),
						new McpServerDef("tools", upstream.url(), false, "new-secret", "v1"),
						new McpServerDef("tools", upstream.url(), true, "secret", "v1"))) {
					var revised = new McpSettings(List.of(changed), config.rules(), 0, List.of(), 5000);
					try (var changedGateway = new DefaultMcpGatewayService(revised,
							new ConfiguredMcpAccessPolicy(revised), approvals)) {
						assertEquals(403, changedGateway.handle(original).status());
					}
				}
				db.transaction(connection -> {
					try (var update = connection
						.prepareStatement("UPDATE approval_record SET expires_at=0 WHERE id=?")) {
						update.setString(1, id);
						update.executeUpdate();
					}
					return null;
				});
				assertEquals(403, gateway.handle(request(id, "{}")).status());
				assertTrue(upstream.received.isEmpty());
			}
		}
		finally {
			upstream.close();
		}
	}

	@Test
	void legacyFourArgumentConfigurationKeepsBlankVersionApprovalBinding() throws Exception {
		var upstream = new DefaultMcpGatewayServiceTest.FakeUpstream(false);
		try (var db = new SqliteContext(directory.resolve("compatible.db"), 1000)) {
			new SchemaMigrator(db).migrate(Migrations.all());
			var approvals = new SqliteApprovalService(db);
			var config = settings(upstream, "");
			try (var gateway = new DefaultMcpGatewayService(config, new ConfiguredMcpAccessPolicy(config), approvals)) {
				String id = approvalId(gateway.handle(request(null, "{}")));
				approvals.decide(id, true, "admin", "approved", System.currentTimeMillis());
				var compatible = new McpSettings(List.of(new McpServerDef("tools", upstream.url(), false, "secret")),
						config.rules(), 0, List.of(), 5000);
				try (var olderConfiguration = new DefaultMcpGatewayService(compatible,
						new ConfiguredMcpAccessPolicy(compatible), approvals)) {
					assertEquals(200, olderConfiguration.handle(request(id, "{}")).status());
				}
			}
		}
		finally {
			upstream.close();
		}
	}

}
