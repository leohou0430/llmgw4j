package io.github.leohou0430.llmgw.mcp.defaultgate;

import io.github.leohou0430.llmgw.approval.ApprovalService;
import io.github.leohou0430.llmgw.mcp.McpAccessPolicy;
import io.github.leohou0430.llmgw.mcp.McpGatewayService;
import io.github.leohou0430.llmgw.mcp.McpHttpRequest;
import io.github.leohou0430.llmgw.mcp.McpHttpResponse;
import io.github.leohou0430.llmgw.mcp.McpProtocol;
import io.github.leohou0430.llmgw.mcp.McpServerDef;
import io.github.leohou0430.llmgw.mcp.McpSettings;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.ArrayList;
import java.util.TreeMap;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.net.http.HttpTimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.TimeUnit;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * MCP 网关默认实现（Chapter-9 §9.3）。四步准入在转发前全部完成：
 *
 * <ol>
 * <li><b>认证</b>——由统一入口完成，{@link McpHttpRequest} 携带稳定主体；
 * 逐请求元数据（{@code params._meta}、镜像头）不构成身份证明（§9.3.3）。</li>
 * <li><b>协议校验</b>——JSON-RPC 结构、Modern 必需元数据（协议版本 + clientCapabilities，允许空对象）、HTTP
 * 镜像头一致性（§9.8.1）； 报文上限与 Origin 校验构成入口边界。</li>
 * <li><b>授权</b>——默认拒绝；{@code tools/list} 按同一授权谓词过滤可见 清单（减少模型误选），{@code tools/call}
 * 独立再次鉴权（§9.3.5）。</li>
 * <li><b>转发</b>——按上游 RPC 重构出口请求：不透传下游 Cookie/会话标识/ 内部路由头/调用方凭证；上游凭证仅来自
 * {@link McpServerDef#credential()}； 镜像头按上游请求重新生成（§9.3.6）。</li>
 * </ol>
 *
 * <p>
 * 桥接：Modern 下游 → Legacy 上游采用<b>单次交换隔离</b>——每次下游交换 内先完成上游 initialize/initialized 握手再发目标
 * RPC，会话标识不跨请求 保留（代价是重复握手，换来网关不长期持有上游协议会话）。Legacy 下游 → Modern 上游的反向路径未声明支持。
 */
public final class DefaultMcpGatewayService implements McpGatewayService, AutoCloseable {

	private static final JsonMapper MAPPER = JsonMapper.builder().build();

	/** Legacy 桥接使用的上游协议基线（initialize 握手代际）。 */
	private static final String LEGACY_BRIDGE_VERSION = "2025-06-18";

	private final McpSettings settings;

	private final McpAccessPolicy policy;

	private final HttpClient http;

	private final ApprovalService approvals;

	public static final String APPROVAL_HEADER = "X-LLMGW-Approval-Id";

	private final AtomicBoolean closed = new AtomicBoolean();

	private final Set<CompletableFuture<?>> inFlight = ConcurrentHashMap.newKeySet();

	public DefaultMcpGatewayService(McpSettings settings, McpAccessPolicy policy) {
		this(settings, policy, null);
	}

	public DefaultMcpGatewayService(McpSettings settings, McpAccessPolicy policy, ApprovalService approvals) {
		this.settings = settings;
		this.policy = policy;
		this.approvals = approvals;
		this.http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
	}

	@Override
	public McpHttpResponse handle(McpHttpRequest request) {
		if (closed.get()) {
			return jsonRpcError(502, -32603, "mcp gateway is closed");
		}
		if (!"POST".equalsIgnoreCase(request.httpMethod())) {
			return jsonRpcError(405, -32600, "MCP gateway accepts POST only");
		}
		McpServerDef server = resolveServer(request.path());
		if (server == null) {
			return jsonRpcError(404, -32600, "unknown mcp server route");
		}
		JsonNode message;
		try {
			message = MAPPER.readTree(request.body());
		}
		catch (RuntimeException e) {
			return jsonRpcError(400, -32700, "invalid json: " + e.getMessage());
		}
		McpHttpResponse protocolFailure = validateProtocol(request, message);
		if (protocolFailure != null) {
			return protocolFailure;
		}
		String method = message.path("method").asString("");
		JsonNode params = message.path("params");

		for (String prefix : McpProtocol.DISABLED_METHOD_PREFIXES) {
			if (method.startsWith(prefix)) {
				return jsonRpcError(403, -32600,
						"mcp extension '" + method + "' is disabled by default; enable explicitly");
			}
		}

		// 第三步：授权（默认拒绝；tools/list 过滤与 tools/call 独立鉴权）。
		String toolName = targetedName(method, params);
		McpAccessPolicy.McpDecision decision = policy.check(new McpAccessPolicy.McpAccessQuery(request.subjectRef(),
				request.tenantId(), request.projectId(), method, server.name(), toolName, params.toString()));
		if (decision.type() == McpAccessPolicy.McpDecision.Type.DENY) {
			return jsonRpcError(403, -32600, decision.reason());
		}
		String approvalId = request.firstHeader(APPROVAL_HEADER);
		if (decision.type() == McpAccessPolicy.McpDecision.Type.REQUIRE_APPROVAL || approvalId != null) {
			return approvedForward(server, request, message, method, toolName, approvalId);
		}
		return forward(server, request, message, method, toolName);
	}

	@Override
	public void close() {
		if (closed.compareAndSet(false, true)) {
			inFlight.forEach(future -> future.cancel(true));
			http.shutdownNow();
		}
	}

	// ------------------------------------------------------------------
	// 第二步协议校验（认证已在 McpHttpRequest 组装前完成）：
	// ------------------------------------------------------------------

	/** 返回 null = 校验通过；否则为 4xx JSON-RPC error 响应。 */
	private McpHttpResponse validateProtocol(McpHttpRequest request, JsonNode message) {
		String contentType = request.firstHeader("Content-Type");
		if (contentType == null || !contentType.toLowerCase(Locale.ROOT).contains("application/json")) {
			return jsonRpcError(400, -32600, "Content-Type must include application/json");
		}
		String accept = request.firstHeader("Accept");
		String loweredAccept = accept == null ? "" : accept.toLowerCase(Locale.ROOT);
		if (!loweredAccept.contains("application/json") && !loweredAccept.contains("text/event-stream")) {
			return jsonRpcError(400, -32600, "Accept must include application/json or text/event-stream");
		}
		if (request.body().length > settings.maxBodyBytes()) {
			// 实现额外设定的报文上限（配置来源：mcp settings maxBodyBytes）。
			return jsonRpcError(400, -32600, "mcp body exceeds " + settings.maxBodyBytes() + " bytes");
		}
		String origin = request.firstHeader("Origin");
		if (origin != null && !settings.allowedOrigins().isEmpty() && !settings.allowedOrigins().contains(origin)) {
			return jsonRpcError(403, -32600, "origin not allowed");
		}
		if (!message.isObject() || !"2.0".equals(message.path("jsonrpc").asString(""))) {
			return jsonRpcError(400, -32600, "jsonrpc 2.0 object required");
		}
		String method = message.path("method").asString("");
		if (method.isBlank()) {
			return jsonRpcError(400, -32600, "method is required");
		}
		JsonNode params = message.path("params");
		if (!params.isObject()) {
			return jsonRpcError(400, -32602, "params object required");
		}
		JsonNode meta = params.path("_meta");
		if (!meta.isObject()) {
			return jsonRpcError(400, -32602,
					"params._meta required with io.modelcontextprotocol/protocolVersion and clientCapabilities");
		}
		String declaredVersion = meta.path(McpProtocol.META_PROTOCOL_VERSION).asString("");
		if (!McpProtocol.SUPPORTED_VERSIONS.contains(declaredVersion)) {
			return jsonRpcError(400, -32602, "unsupported mcp protocol version '" + declaredVersion + "'; supported: "
					+ McpProtocol.SUPPORTED_VERSIONS);
		}
		if (!meta.has(McpProtocol.META_CLIENT_CAPABILITIES)) {
			return jsonRpcError(400, -32602,
					"params._meta.io.modelcontextprotocol/clientCapabilities required (may be an empty object)");
		}
		// 镜像头：与正文一致；头部可辅助轻量分类与路由，最终执行前必须
		// 验证其与正文一致，避免头部鉴权和正文执行面对不同对象（§9.3.3）。
		String headerVersion = request.firstHeader(McpProtocol.HEADER_PROTOCOL_VERSION);
		if (headerVersion == null || !headerVersion.equals(declaredVersion)) {
			return jsonRpcError(400, -32602, McpProtocol.HEADER_PROTOCOL_VERSION
					+ " header must be present and match params._meta protocol version");
		}
		String headerMethod = request.firstHeader(McpProtocol.HEADER_METHOD);
		if (headerMethod == null || !headerMethod.equals(method)) {
			return jsonRpcError(400, -32602, McpProtocol.HEADER_METHOD + " header must match the JSON-RPC method");
		}
		if (McpProtocol.NAME_MIRROR_METHODS.contains(method)) {
			String expected = targetedName(method, params);
			String headerName = request.firstHeader(McpProtocol.HEADER_NAME);
			if (expected == null || expected.isBlank() || headerName == null || !headerName.equals(expected)) {
				return jsonRpcError(400, -32602,
						McpProtocol.HEADER_NAME + " header must mirror the request's own target parameter");
			}
		}
		// 其余方法不强制要求名称镜像，也不把所有名称字段解释为 params.name。
		return null;
	}

	/** 具名请求的目标参数：tools/call 与 prompts/get 取 params.name，resources/read 取 params.uri。 */
	private static String targetedName(String method, JsonNode params) {
		if ("resources/read".equals(method)) {
			String uri = params.path("uri").asString("");
			return uri.isBlank() ? null : uri;
		}
		if (McpProtocol.NAME_MIRROR_METHODS.contains(method)) {
			String name = params.path("name").asString("");
			return name.isBlank() ? null : name;
		}
		return null;
	}

	// ------------------------------------------------------------------
	// 第四步：转发（Modern 直发 / Legacy 单次交换桥接）：
	// ------------------------------------------------------------------

	private McpHttpResponse forward(McpServerDef server, McpHttpRequest request, JsonNode message, String method,
			String toolName) {
		try {
			long deadline = System.nanoTime()
					+ java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(settings.upstreamTimeoutMs());
			if (server.legacy()) {
				return bridgeLegacy(server, request, message, method, toolName, deadline);
			}
			McpHttpResponse upstream = exchange(server, MAPPER.writeValueAsBytes(message), method, toolName, null,
					deadline);
			if (upstream.status() != 200) {
				return upstream;
			}
			if (!message.has("id"))
				return McpHttpResponse.of(202, "application/json", new byte[0]);
			JsonNode envelope = parseUpstreamBody(upstream.body());
			if ("tools/list".equals(method) && envelope != null && envelope.isObject()) {
				return filterToolList(envelope, request.subjectRef(), request.tenantId(), request.projectId(),
						server.name());
			}
			return McpHttpResponse.of(200, "application/json", upstream.body());
		}
		catch (IOException e) {
			return jsonRpcError(502, -32603, "mcp upstream unreachable: " + e.getMessage());
		}
		catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			return jsonRpcError(502, -32603, "mcp upstream interrupted");
		}
	}

	/** tools/list 按授权谓词过滤：可见 = 可调用（tools/call 仍独立再验）。 */
	private McpHttpResponse filterToolList(JsonNode envelope, String subjectRef, String tenantId, String projectId,
			String serverName) {
		JsonNode tools = envelope.path("result").path("tools");
		if (!tools.isArray()) {
			return McpHttpResponse.of(200, "application/json", MAPPER.writeValueAsBytes(envelope));
		}
		ObjectNode filtered = MAPPER.createObjectNode();
		filtered.setAll((ObjectNode) envelope);
		ArrayNode kept = MAPPER.createArrayNode();
		for (JsonNode tool : tools) {
			String name = tool.path("name").asString("");
			McpAccessPolicy.McpDecision visible = policy.check(new McpAccessPolicy.McpAccessQuery(subjectRef, tenantId,
					projectId, "tools/call", serverName, name, ""));
			if (visible.type() == McpAccessPolicy.McpDecision.Type.ALLOW) {
				kept.add(tool);
			}
		}
		ObjectNode resultNode = filtered.withObject("result");
		resultNode.set("tools", kept);
		return McpHttpResponse.of(200, "application/json", MAPPER.writeValueAsBytes(filtered));
	}

	/**
	 * Legacy 桥接（单次交换隔离）：initialize → notifications/initialized → 目标
	 * RPC；上游会话标识仅在本次交换内使用，结束后丢弃。
	 */
	private McpHttpResponse bridgeLegacy(McpServerDef server, McpHttpRequest request, JsonNode message, String method,
			String toolName, long deadline) {
		try {
			ObjectNode initialize = MAPPER.createObjectNode();
			initialize.put("jsonrpc", "2.0").put("id", 1).put("method", "initialize");
			ObjectNode initParams = initialize.putObject("params");
			initParams.put("protocolVersion", LEGACY_BRIDGE_VERSION);
			initParams.putObject("capabilities");
			initParams.putObject("clientInfo").put("name", McpProtocol.BRIDGE_CLIENT_NAME).put("version", "0.5.0");
			McpHttpResponse handshake = exchange(server, MAPPER.writeValueAsBytes(initialize), "initialize", null, null,
					deadline);
			if (handshake.status() != 200) {
				return jsonRpcError(502, -32603, "legacy upstream initialize failed");
			}
			String session = firstValue(handshake.headers(), McpProtocol.HEADER_LEGACY_SESSION);

			ObjectNode initialized = MAPPER.createObjectNode();
			initialized.put("jsonrpc", "2.0").put("method", "notifications/initialized");
			exchange(server, MAPPER.writeValueAsBytes(initialized), "notifications/initialized", null, session,
					deadline);

			McpHttpResponse upstream = exchange(server, MAPPER.writeValueAsBytes(message), method, toolName, session,
					deadline);
			if (upstream.status() != 200) {
				return upstream;
			}
			if (!message.has("id"))
				return McpHttpResponse.of(202, "application/json", new byte[0]);
			JsonNode envelope = parseUpstreamBody(upstream.body());
			if ("tools/list".equals(method) && envelope != null && envelope.isObject()) {
				return filterToolList(envelope, request.subjectRef(), request.tenantId(), request.projectId(),
						server.name());
			}
			return McpHttpResponse.of(200, "application/json", upstream.body());
		}
		catch (IOException e) {
			return jsonRpcError(502, -32603, "legacy upstream unreachable: " + e.getMessage());
		}
		catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			return jsonRpcError(502, -32603, "legacy upstream interrupted");
		}
	}

	/** 重构出口请求：仅带网关生成的头与上游凭证，绝不透传下游报文细节。 */
	private McpHttpResponse exchange(McpServerDef server, byte[] body, String method, String toolName,
			String legacySession, long deadline) throws IOException, InterruptedException {
		long remaining = deadline - System.nanoTime();
		if (remaining <= 0)
			throw new HttpTimeoutException("mcp exchange deadline exceeded");
		HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(server.url()))
			.timeout(Duration.ofNanos(remaining))
			.header("Content-Type", "application/json")
			.header("Accept", "application/json, text/event-stream")
			.header(McpProtocol.HEADER_PROTOCOL_VERSION,
					server.legacy() ? LEGACY_BRIDGE_VERSION : McpProtocol.PROTOCOL_VERSION)
			.header(McpProtocol.HEADER_METHOD, method)
			.POST(HttpRequest.BodyPublishers.ofByteArray(body));
		if (toolName != null && !toolName.isBlank() && McpProtocol.NAME_MIRROR_METHODS.contains(method)) {
			builder.header(McpProtocol.HEADER_NAME, toolName);
		}
		if (!server.credential().isBlank()) {
			builder.header("Authorization", "Bearer " + server.credential());
		}
		if (legacySession != null && !legacySession.isBlank()) {
			builder.header(McpProtocol.HEADER_LEGACY_SESSION, legacySession);
		}
		HttpResponse<byte[]> response;
		CompletableFuture<HttpResponse<byte[]>> pending;
		try {
			pending = http.sendAsync(builder.build(), info -> boundedBody(settings.maxBodyBytes()));
		}
		catch (RuntimeException unavailable) {
			throw new IOException("mcp transport unavailable", unavailable);
		}
		inFlight.add(pending);
		try {
			if (closed.get())
				pending.cancel(true);
			remaining = deadline - System.nanoTime();
			if (remaining <= 0)
				throw new TimeoutException();
			response = pending.get(remaining, TimeUnit.NANOSECONDS);
		}
		catch (TimeoutException timeout) {
			pending.cancel(true);
			throw new HttpTimeoutException("mcp upstream request timed out");
		}
		catch (InterruptedException interrupted) {
			pending.cancel(true);
			throw interrupted;
		}
		catch (ExecutionException failure) {
			Throwable cause = failure.getCause();
			if (cause instanceof IOException io)
				throw io;
			throw new IOException("mcp upstream exchange failed", cause);
		}
		catch (java.util.concurrent.CancellationException cancelled) {
			throw new IOException("mcp transport closed", cancelled);
		}
		finally {
			inFlight.remove(pending);
		}

		if (response.statusCode() >= 300) {
			return jsonRpcError(502, -32603, "mcp upstream error: HTTP " + response.statusCode());
		}
		var headers = new java.util.LinkedHashMap<String, List<String>>();
		headers.put("Content-Type", List.of("application/json"));
		response.headers()
			.firstValue(McpProtocol.HEADER_LEGACY_SESSION)
			.ifPresent(session -> headers.put(McpProtocol.HEADER_LEGACY_SESSION, List.of(session)));
		JsonNode expectedId = MAPPER.readTree(body).get("id");
		return new McpHttpResponse(200, headers, extractResult(response, response.body(), expectedId));
	}

	private static HttpResponse.BodySubscriber<byte[]> boundedBody(long max) {
		return new HttpResponse.BodySubscriber<>() {
			private final HttpResponse.BodySubscriber<byte[]> delegate = HttpResponse.BodySubscribers.ofByteArray();

			private java.util.concurrent.Flow.Subscription subscription;

			private long bytes;

			private boolean terminal;

			@Override
			public java.util.concurrent.CompletionStage<byte[]> getBody() {
				return delegate.getBody();
			}

			@Override
			public void onSubscribe(java.util.concurrent.Flow.Subscription value) {
				this.subscription = value;
				delegate.onSubscribe(value);
			}

			@Override
			public void onNext(List<java.nio.ByteBuffer> chunks) {
				if (terminal)
					return;
				for (var chunk : chunks) {
					if (chunk.remaining() > max - bytes) {
						terminal = true;
						subscription.cancel();
						delegate.onError(new IOException("mcp upstream response exceeds " + max + " bytes"));
						return;
					}
					bytes += chunk.remaining();
				}
				delegate.onNext(chunks);
			}

			@Override
			public void onError(Throwable error) {
				if (!terminal) {
					terminal = true;
					delegate.onError(error);
				}
			}

			@Override
			public void onComplete() {
				if (!terminal) {
					terminal = true;
					delegate.onComplete();
				}
			}
		};
	}

	/** SSE以空行分帧，同一事件的data行按换行拼接；只返回请求对应的JSON-RPC结果。 */
	private static byte[] extractResult(HttpResponse<byte[]> response, byte[] body, JsonNode expectedId)
			throws IOException {
		if (expectedId == null)
			return new byte[0];
		String contentType = response.headers().firstValue("Content-Type").orElse("").toLowerCase(Locale.ROOT);
		List<String> candidates = new ArrayList<>();
		if (contentType.contains("text/event-stream")) {
			StringBuilder event = new StringBuilder();
			for (String line : new String(body, StandardCharsets.UTF_8).split("\r\n|\r|\n", -1)) {
				if (line.isEmpty()) {
					if (!event.isEmpty()) {
						candidates.add(event.substring(0, event.length() - 1));
						event.setLength(0);
					}
				}
				else if (line.equals("data") || line.startsWith("data:")) {
					String value = line.equals("data") ? "" : line.substring(5);
					if (value.startsWith(" "))
						value = value.substring(1);
					event.append(value).append('\n');
				}
			}
		}
		else
			candidates.add(new String(body, StandardCharsets.UTF_8));
		JsonNode selected = null;
		for (String candidate : candidates) {
			JsonNode envelope;
			try {
				envelope = MAPPER.readTree(candidate);
			}
			catch (RuntimeException invalid) {
				throw new IOException("invalid mcp upstream JSON", invalid);
			}
			if (envelope != null && envelope.isObject() && "2.0".equals(envelope.path("jsonrpc").asString(""))
					&& expectedId.equals(envelope.get("id")) && envelope.has("result") != envelope.has("error")) {
				if (selected != null)
					throw new IOException("multiple mcp responses for request id");
				selected = envelope;
			}
		}
		if (selected == null)
			throw new IOException("missing matching mcp response id");
		return MAPPER.writeValueAsBytes(selected);
	}

	private JsonNode parseUpstreamBody(byte[] body) {
		try {
			return MAPPER.readTree(body);
		}
		catch (RuntimeException e) {
			return null;
		}
	}

	private McpHttpResponse approvedForward(McpServerDef server, McpHttpRequest request, JsonNode message,
			String method, String toolName, String approvalId) {
		if (approvals == null)
			return jsonRpcError(503, -32603, "approval workflow unavailable");
		if (request.subjectRef().isBlank() || request.tenantId().isBlank() || request.projectId().isBlank())
			return jsonRpcError(403, -32600, "approval requires an attributed subject");
		String kind = "mcp:" + method;
		String target = server.name() + "/" + (toolName == null ? "" : toolName);
		String version = digest(
				List.of(server.name(), server.url(), server.legacy(), server.credential(), server.version()));
		String paramsDigest = digest(canonical(message.path("params")));
		long now = System.currentTimeMillis();
		if (approvalId == null || approvalId.isBlank()) {
			var approval = approvals.submit(request.subjectRef(), request.tenantId(), request.projectId(), kind, target,
					version, paramsDigest, "high", 15 * 60_000L, now);
			return pendingApproval(approval.id(), target);
		}
		var binding = new ApprovalService.ExecutionRequest(approvalId, request.subjectRef(), request.tenantId(),
				request.projectId(), kind, target, version, paramsDigest);
		var current = approvals.get(approvalId).orElse(null);
		if (current != null && current.state() == ApprovalService.State.PENDING && now <= current.expiresAtEpochMs()
				&& bindingMatches(binding, current)) {
			return pendingApproval(current.id(), target);
		}
		var claimed = approvals.claimExecution(binding, now);
		if (claimed == ApprovalService.ExecutionDecision.INVALID)
			return jsonRpcError(403, -32600, "approval is not valid for this execution");
		if (claimed == ApprovalService.ExecutionDecision.ALREADY_CLAIMED)
			return jsonRpcError(409, -32600, "approval execution already claimed; do not resubmit unknown outcomes");
		return forward(server, request, message, method, toolName);
	}

	private static boolean bindingMatches(ApprovalService.ExecutionRequest binding, ApprovalService.Approval approval) {
		return approval.subjectRef().equals(binding.subjectRef()) && approval.tenantId().equals(binding.tenantId())
				&& approval.projectId().equals(binding.projectId())
				&& approval.targetKind().equals(binding.targetKind())
				&& approval.targetName().equals(binding.targetName())
				&& approval.toolVersion().equals(binding.toolVersion())
				&& approval.paramsDigest().equals(binding.paramsDigest());
	}

	private static McpHttpResponse pendingApproval(String id, String target) {
		String location = "/control/approvals/" + id;
		ObjectNode body = MAPPER.createObjectNode();
		body.put("approvalRequired", true)
			.put("approvalId", id)
			.put("approvalPath", location)
			.put("approvalTarget", target)
			.put("note", "approval pending; resubmit with " + APPROVAL_HEADER);
		return new McpHttpResponse(202,
				Map.of("Content-Type", List.of("application/json"), "Location", List.of(location)),
				MAPPER.writeValueAsBytes(body));
	}

	private static Object canonical(JsonNode node) {
		if (node.isObject()) {
			Map<String, Object> sorted = new TreeMap<>();
			node.properties().forEach(entry -> sorted.put(entry.getKey(), canonical(entry.getValue())));
			return sorted;
		}
		if (node.isArray()) {
			List<Object> values = new ArrayList<>();
			node.forEach(value -> values.add(canonical(value)));
			return values;
		}
		return node;
	}

	private static String digest(Object value) {
		try {
			return HexFormat.of()
				.formatHex(MessageDigest.getInstance("SHA-256").digest(MAPPER.writeValueAsBytes(value)));
		}
		catch (NoSuchAlgorithmException impossible) {
			throw new IllegalStateException(impossible);
		}
	}

	private McpServerDef resolveServer(String path) {
		String serverName = "";
		if (path != null && path.startsWith("/mcp/")) {
			serverName = path.substring("/mcp/".length());
			int slash = serverName.indexOf('/');
			if (slash >= 0) {
				serverName = serverName.substring(0, slash);
			}
		}
		for (McpServerDef def : settings.servers()) {
			if (def.name().equals(serverName)) {
				return def;
			}
		}
		return null;
	}

	private static McpHttpResponse jsonRpcError(int status, int code, String message) {
		ObjectNode error = MAPPER.createObjectNode();
		error.put("jsonrpc", "2.0");
		ObjectNode body = error.putObject("error");
		body.put("code", code).put("message", message == null ? "" : message);
		return McpHttpResponse.of(status, "application/json", MAPPER.writeValueAsBytes(error));
	}

	private static String firstValue(Map<String, List<String>> headers, String name) {
		for (Map.Entry<String, List<String>> entry : headers.entrySet()) {
			if (entry.getKey().equalsIgnoreCase(name) && !entry.getValue().isEmpty()) {
				return entry.getValue().getFirst();
			}
		}
		return null;
	}

}
