package io.github.leohou0430.llmgw.app;

import io.github.leohou0430.llmgw.identity.Action;
import io.github.leohou0430.llmgw.identity.Target;
import io.github.leohou0430.llmgw.identity.local.RequestAuthorizer;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.CookieValue;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Map;

@RestController
@RequestMapping("/control/recovery")
public class ControlRecoveryController {

	private final RequestAuthorizer authorizer;

	private final RecoveryGate gate;

	private final AuditLog audit;

	public ControlRecoveryController(RequestAuthorizer authorizer, RecoveryGate gate, AuditLog audit) {
		this.authorizer = authorizer;
		this.gate = gate;
		this.audit = audit;
	}

	@PostMapping("/open")
	public Map<String, Object> open(@CookieValue(name = "llmgw_sid", required = false) String sid,
			@RequestHeader(name = "X-CSRF-Token", required = false) String csrf, @RequestBody OpenBody body) {
		ControlAccess.platform(authorizer, sid);
		ControlAccess.require(authorizer, sid, csrf, true, Action.RECOVERY_OPEN, new Target("", ""));
		if (body == null || body.reconciliationEvidence() == null || body.reconciliationEvidence().isBlank())
			throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "reconciliation evidence required");
		String evidence = body.reconciliationEvidence().strip();
		String evidenceDigest;
		try {
			evidenceDigest = HexFormat.of()
				.formatHex(MessageDigest.getInstance("SHA-256").digest(evidence.getBytes(StandardCharsets.UTF_8)));
		}
		catch (NoSuchAlgorithmException impossible) {
			throw new IllegalStateException(impossible);
		}
		audit.record(ControlAccess.account(authorizer, sid).id(), "", "", "recovery.open",
				"evidenceSha256=" + evidenceDigest);
		gate.open(evidence);
		return Map.of("maintenance", gate.isMaintenance());
	}

	public record OpenBody(String reconciliationEvidence) {
	}

}
