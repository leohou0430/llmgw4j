package io.github.leohou0430.llmgw.app;

import io.github.leohou0430.llmgw.identity.Action;
import io.github.leohou0430.llmgw.identity.Account;
import io.github.leohou0430.llmgw.identity.Role;
import io.github.leohou0430.llmgw.identity.Subject;
import io.github.leohou0430.llmgw.identity.Target;
import io.github.leohou0430.llmgw.identity.local.RbacAuthorizationService;
import io.github.leohou0430.llmgw.identity.local.RequestAuthorizer;
import io.github.leohou0430.llmgw.recording.RecordingEntry;
import io.github.leohou0430.llmgw.recording.RecordingOwner;
import io.github.leohou0430.llmgw.recording.RecordingPage;
import io.github.leohou0430.llmgw.recording.RecordingStore;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.CookieValue;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * /control/recordings（任务6）：正文记录元数据与正文。RECORDING_READ 按记录实际 owner（观察者仅元数据）；正文读取走
 * BODY_READ（三级管理员可见且审计），导出走 BODY_EXPORT（仅平台管理员）。
 */
@RestController
@RequestMapping("/control/recordings")
public class ControlRecordingController {

	private final RequestAuthorizer authorizer;

	private final AuditLog audit;

	private final RbacAuthorizationService rbac = new RbacAuthorizationService();

	private final RecordingStore recordings;

	public ControlRecordingController(ObjectProvider<RecordingStore> recordingsProvider, RequestAuthorizer authorizer,
			AuditLog audit) {
		this.recordings = recordingsProvider.getIfAvailable();
		this.authorizer = authorizer;
		this.audit = audit;
	}

	private Account account(String sid) {
		return ControlAccess.account(authorizer, sid);
	}

	private RecordingStore recordingsOr501() {
		if (recordings == null) {
			throw new ResponseStatusException(HttpStatus.NOT_IMPLEMENTED,
					"recording pack is not enabled (gateway.recording.enabled=false)");
		}
		return recordings;
	}

	private void requireRead(Account account, Action action, Target target) {
		if (!rbac.decide(new Subject(account.role(), account.scope()), action, target).allowed()) {
			throw new ResponseStatusException(HttpStatus.FORBIDDEN, action + " not allowed for this role/scope");
		}
	}

	private RecordingOwner requireOwner(Account account, String callId, Action action) {
		RecordingOwner owner = recordingsOr501().owner(callId)
			.orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "recording not found"));
		requireRead(account, action, new Target(owner.tenantId(), owner.projectId()));
		return owner;
	}

	private RecordingEntry requireEntry(Account account, String callId, Action action) {
		requireOwner(account, callId, action);
		return recordingsOr501().find(callId)
			.orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "recording not found"));
	}

	/** 元数据（RECORDING_READ：观察者可见）：归属、行数、大小、终态——不含正文。 */
	@GetMapping("/{callId}")
	public Map<String, Object> meta(@PathVariable("callId") String callId,
			@CookieValue(name = "llmgw_sid", required = false) String sid) {
		var account = account(sid);
		RecordingEntry entry = requireEntry(account, callId, Action.RECORDING_READ);
		Map<String, Object> out = new LinkedHashMap<>();
		out.put("callId", entry.callId());
		out.put("requestId", entry.requestId());
		out.put("tenantId", entry.tenantId());
		out.put("projectId", entry.projectId());
		out.put("kind", entry.kind());
		out.put("eventLines", entry.eventLines());
		out.put("outcome", entry.outcome());
		out.put("bytes", entry.bytes());
		return out;
	}

	/** Java调用兼容入口；HTTP调用走带游标的有界页。 */
	public List<Map<String, Object>> body(String callId, String sid) {
		return bodyPage(callId, sid, 0, 65536).getBody();
	}

	/** 正文数组形状保持不变；响应头明确告知下一页字节偏移与是否到达末尾。 */
	@GetMapping("/{callId}/body")
	public ResponseEntity<List<Map<String, Object>>> bodyPage(@PathVariable("callId") String callId,
			@CookieValue(name = "llmgw_sid", required = false) String sid,
			@RequestParam(defaultValue = "0") long offset, @RequestParam(defaultValue = "65536") int maxBytes) {
		var account = account(sid);
		RecordingOwner owner = requireOwner(account, callId, Action.BODY_READ);
		audit.record(account.id(), owner.tenantId(), owner.projectId(), "BODY_READ",
				"recording " + callId + " offset=" + offset + " maxBytes=" + maxBytes);
		RecordingPage page = readPage(callId, offset, maxBytes);
		List<Map<String, Object>> lines = page.content()
			.lines()
			.filter(l -> l.contains("\"t\":\"event\""))
			.map(l -> Map.<String, Object>of("line", l))
			.toList();
		return ResponseEntity.ok()
			.header("X-LLMGW-Next-Offset", Long.toString(page.nextOffset()))
			.header("X-LLMGW-EOF", Boolean.toString(page.endOfFile()))
			.body(lines);
	}

	/** Java调用兼容入口，同样返回第一页和明确的后续游标。 */
	public Map<String, Object> export(String callId, String sid) {
		return exportPage(callId, sid, 0, 65536);
	}

	/** 导出仍仅平台管理员，每页均依据真实owner授权并记录审计。 */
	@GetMapping("/{callId}/export")
	public Map<String, Object> exportPage(@PathVariable("callId") String callId,
			@CookieValue(name = "llmgw_sid", required = false) String sid,
			@RequestParam(defaultValue = "0") long offset, @RequestParam(defaultValue = "65536") int maxBytes) {
		var account = account(sid);
		if (account.role() != Role.PLATFORM_ADMIN) {
			throw new ResponseStatusException(HttpStatus.FORBIDDEN, "recording export is platform-admin only");
		}
		RecordingOwner owner = requireOwner(account, callId, Action.BODY_EXPORT);
		audit.record(account.id(), owner.tenantId(), owner.projectId(), "BODY_EXPORT",
				"recording " + callId + " offset=" + offset + " maxBytes=" + maxBytes);
		RecordingPage page = readPage(callId, offset, maxBytes);
		return Map.of("callId", callId, "content", page.content(), "nextOffset", page.nextOffset(), "eof",
				page.endOfFile());
	}

	private RecordingPage readPage(String callId, long offset, int maxBytes) {
		if (offset < 0 || maxBytes < 1 || maxBytes > 1048576) {
			throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
					"offset >= 0 and maxBytes between 1 and 1048576 required");
		}
		try {
			return recordingsOr501().readPage(callId, offset, maxBytes)
				.orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "recording not found"));
		}
		catch (IllegalArgumentException invalidPage) {
			throw new ResponseStatusException(HttpStatus.BAD_REQUEST, invalidPage.getMessage());
		}
		catch (UnsupportedOperationException unsupported) {
			throw new ResponseStatusException(HttpStatus.NOT_IMPLEMENTED,
					"recording store does not support bounded pages");
		}
	}

}
