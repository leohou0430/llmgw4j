package io.github.leohou0430.llmgw.app;

import io.github.leohou0430.llmgw.billing.BillingLedger;
import io.github.leohou0430.llmgw.billing.ReversalCommand;
import io.github.leohou0430.llmgw.billing.TerminalRecovery;
import io.github.leohou0430.llmgw.identity.Account;
import io.github.leohou0430.llmgw.identity.Action;
import io.github.leohou0430.llmgw.identity.Target;
import io.github.leohou0430.llmgw.identity.local.RequestAuthorizer;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.CookieValue;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * /control/billing 族（任务6）：账户、充值、冲正、预留/对账。账务写 （BILLING_MANAGE）仅平台管理员；读（BILLING_READ）按真实
 * scope——租户/ 项目角色只读本租户/项目，观察者只读。每个账务写都记录管理审计。
 */
@RestController
@RequestMapping("/control/billing")
public class ControlBillingController {

	private final BillingLedger ledger;

	private final RequestAuthorizer authorizer;

	private final AuditLog audit;

	private final io.github.leohou0430.llmgw.idempotency.IdempotencyStore store;

	@org.springframework.beans.factory.annotation.Autowired
	public ControlBillingController(org.springframework.beans.factory.ObjectProvider<BillingLedger> ledgerProvider,
			RequestAuthorizer authorizer, AuditLog audit,
			io.github.leohou0430.llmgw.idempotency.IdempotencyStore store) {
		this.ledger = ledgerProvider.getIfAvailable();
		this.authorizer = authorizer;
		this.audit = audit;
		this.store = store;
	}

	public ControlBillingController(org.springframework.beans.factory.ObjectProvider<BillingLedger> ledgerProvider,
			RequestAuthorizer authorizer, AuditLog audit) {
		this(ledgerProvider, authorizer, audit, null);
	}

	private BillingLedger ledgerOr501() {
		if (ledger == null) {
			throw new ResponseStatusException(HttpStatus.NOT_IMPLEMENTED,
					"billing pack is not enabled (gateway.billing.enabled=false)");
		}
		return ledger;
	}

	private Account account(String sid) {
		return ControlAccess.account(authorizer, sid);
	}

	private void require(String sid, Action action, Target target) {
		ControlAccess.require(authorizer, sid, null, false, action, target);
	}

	@GetMapping("/calls/{callId}")
	public Map<String, Object> call(@PathVariable("callId") String callId,
			@CookieValue(name = "llmgw_sid", required = false) String sid) {
		ControlAccess.platform(authorizer, sid);
		var result = new LinkedHashMap<String, Object>();
		if (store != null)
			store.lookup(callId).ifPresent(claim -> result.put("claim", claim));
		if (ledger != null)
			ledger.disposition(callId).ifPresent(disposition -> result.put("reservation", disposition));
		if (result.isEmpty())
			throw new ResponseStatusException(HttpStatus.NOT_FOUND, "call not found");
		result.put("callId", callId);
		return result;
	}

	@GetMapping("/accounts/{tenantId}")
	public Map<String, Object> account(@PathVariable("tenantId") String tenantId,
			@CookieValue(name = "llmgw_sid", required = false) String sid) {
		var account = account(sid);
		require(sid, Action.BILLING_READ, new Target(tenantId, account.scope().projectId()));
		return ledgerOr501().account(tenantId).<Map<String, Object>>map(a -> {
			Map<String, Object> out = new LinkedHashMap<>();
			out.put("tenantId", a.tenantId());
			out.put("currency", a.currency());
			out.put("balanceNano", a.balanceNano());
			out.put("overdraftNano", a.overdraftNano());
			out.put("carryNano", a.carryNano());
			return out;
		}).orElseGet(() -> Map.of("tenantId", tenantId, "exists", false));
	}

	@GetMapping("/reserved/{tenantId}")
	public Map<String, Object> reserved(@PathVariable("tenantId") String tenantId,
			@CookieValue(name = "llmgw_sid", required = false) String sid) {
		var account = account(sid);
		require(sid, Action.BILLING_READ, new Target(tenantId, account.scope().projectId()));
		return Map.of("tenantId", tenantId, "reservedNano", ledgerOr501().reservedNano(tenantId));
	}

	/** 租户的待核验预留（重启恢复视角）。 */
	@GetMapping("/reservations/{tenantId}/pending")
	public List<Map<String, Object>> pending(@PathVariable("tenantId") String tenantId,
			@CookieValue(name = "llmgw_sid", required = false) String sid) {
		var account = account(sid);
		require(sid, Action.BILLING_READ, new Target(tenantId, account.scope().projectId()));
		String projectId = account.scope().projectId();
		return ledgerOr501().pendingVerifications(tenantId)
			.stream()
			.filter(r -> projectId.isBlank() || r.projectId().equals(projectId))
			.map(r -> {
				Map<String, Object> out = new LinkedHashMap<>();
				out.put("id", r.id());
				out.put("projectId", r.projectId());
				out.put("model", r.model());
				out.put("priceVersion", r.priceVersion());
				out.put("amountNano", r.amountNano());
				if (ledgerOr501() instanceof TerminalRecovery recovery) {
					recovery.terminalEvidence(r.id()).ifPresent(evidence -> {
						out.put("outcome", evidence.outcome());
						out.put("usageKnown", evidence.usage().known());
						out.put("actualNano", evidence.actualNano());
						out.put("calculationRequired", evidence.calculationRequired());
						out.put("failureStage", evidence.failureStage());
					});
				}
				return out;
			})
			.toList();
	}

	/** 幂等充值（凭证号防重）；负金额等价手工冲正（受控冲正走 /reverse）。 */
	@PostMapping("/recharge")
	public Map<String, Object> recharge(@RequestBody Map<String, Object> body,
			@CookieValue(name = "llmgw_sid", required = false) String sid,
			@RequestHeader(name = "X-CSRF-Token", required = false) String csrf) {
		var account = account(sid);
		String tenantId = String.valueOf(body.get("tenantId"));
		ControlAccess.require(authorizer, sid, csrf, true, Action.BILLING_MANAGE, new Target(tenantId, ""));
		long amountNano = Long.parseLong(String.valueOf(body.get("amountNano")));
		String voucherNo = String.valueOf(body.get("voucherNo"));
		String detail = "recharge " + amountNano + " nano voucher=" + voucherNo;
		var result = audit.change(account.id(), tenantId, "", "BILLING_MANAGE", detail,
				() -> ledgerOr501().recharge(tenantId, amountNano, voucherNo, account.id()));
		Map<String, Object> out = new LinkedHashMap<>();
		out.put("entryId", result.entryId());
		out.put("tenantId", result.tenantId());
		out.put("amountNano", result.amountNano());
		out.put("voucherNo", result.voucherNo());
		out.put("alreadyRecorded", result.alreadyRecorded());
		return out;
	}

	/** 受控冲正（第十一项确认）：引用原充值流水整笔负入账，禁跨租户/重复冲正。 */
	@PostMapping("/reverse")
	public Map<String, Object> reverse(@RequestBody Map<String, Object> body,
			@CookieValue(name = "llmgw_sid", required = false) String sid,
			@RequestHeader(name = "X-CSRF-Token", required = false) String csrf) {
		var account = account(sid);
		String tenantId = String.valueOf(body.get("tenantId"));
		ControlAccess.require(authorizer, sid, csrf, true, Action.BILLING_MANAGE, new Target(tenantId, ""));
		String originalEntryId = String.valueOf(body.get("originalEntryId"));
		String reason = String.valueOf(body.get("reason"));
		String operationId = String.valueOf(body.get("operationId"));
		String detail = "reverse entry=" + originalEntryId + " op=" + operationId + " reason=" + reason;
		var result = audit.change(account.id(), tenantId, "", "BILLING_MANAGE", detail, () -> ledgerOr501()
			.reverse(new ReversalCommand(originalEntryId, tenantId, account.id(), reason, operationId)));
		Map<String, Object> out = new LinkedHashMap<>();
		out.put("entryId", result.entryId());
		out.put("amountNano", result.amountNano());
		out.put("operationId", result.voucherNo());
		out.put("alreadyRecorded", result.alreadyRecorded());
		return out;
	}

	/** 待核验按人工核实结算（actualNano 来自核实证据）。 */
	@PostMapping("/reservations/{reservationId}/settle-pending")
	public Map<String, Object> settlePending(@PathVariable("reservationId") String reservationId,
			@RequestBody Map<String, Object> body, @CookieValue(name = "llmgw_sid", required = false) String sid,
			@RequestHeader(name = "X-CSRF-Token", required = false) String csrf) {
		var account = account(sid);
		ControlAccess.require(authorizer, sid, csrf, true, Action.BILLING_MANAGE, new Target("", ""));
		boolean manual = body.containsKey("actualNano");
		long actualNano;
		try {
			actualNano = manual ? Long.parseLong(String.valueOf(body.get("actualNano"))) : 0;
		}
		catch (NumberFormatException invalid) {
			throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "actualNano must be a long");
		}
		if (actualNano < 0) {
			throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "actualNano must be non-negative");
		}
		var current = ledgerOr501();
		if (!manual && !(current instanceof TerminalRecovery)) {
			throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "actualNano is required for this ledger");
		}
		if (!manual && current instanceof TerminalRecovery recovery
				&& recovery.terminalEvidence(reservationId)
					.filter(io.github.leohou0430.llmgw.billing.TerminalEvidence::calculationRequired)
					.isPresent()) {
			throw new ResponseStatusException(HttpStatus.CONFLICT, "actualNano requires verified manual evidence");
		}
		String reason = manual ? evidence(body) : String.valueOf(body.getOrDefault("reason", "original evidence"));
		String detail = "settle-pending " + reservationId
				+ (manual ? " actual=" + actualNano + " " + reason : " original-evidence");
		Map<String, Object> result = audit.change(account.id(), "", "", "BILLING_MANAGE", detail, () -> {
			if (manual) {
				var settled = current.settlePending(reservationId, actualNano, reason, account.id());
				return Map.of("reservationId", settled.reservationId(), "status", "settled", "postedNano",
						settled.postedNano(), "carryNano", settled.carryNano());
			}
			var retried = ((TerminalRecovery) current).retryTerminal(reservationId, reason, account.id());
			return Map.of("reservationId", retried.reservationId(), "status", retried.status(), "postedNano",
					retried.postedNano(), "carryNano", retried.carryNano());
		});
		return result;
	}

	static String evidence(Map<String, Object> body) {
		if (!(body.get("reason") instanceof String reason) || reason.isBlank() || reason.length() > 512
				|| !(body.get("evidenceRef") instanceof String ref) || ref.isBlank() || ref.length() > 256
				|| reason.chars().anyMatch(Character::isISOControl) || ref.chars().anyMatch(Character::isISOControl)) {
			throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "reason and evidenceRef are required");
		}
		return "evidence=" + ref.strip() + " reason=" + reason.strip();
	}

	/** 待核验确认失败不收费：释放预留。 */
	@PostMapping("/reservations/{reservationId}/release-pending")
	public Map<String, Object> releasePending(@PathVariable("reservationId") String reservationId,
			@RequestBody Map<String, Object> body, @CookieValue(name = "llmgw_sid", required = false) String sid,
			@RequestHeader(name = "X-CSRF-Token", required = false) String csrf) {
		var account = account(sid);
		ControlAccess.require(authorizer, sid, csrf, true, Action.BILLING_MANAGE, new Target("", ""));
		String reason = evidence(body);
		String detail = "release-pending " + reservationId + " reason=" + reason;
		audit.change(account.id(), "", "", "BILLING_MANAGE", detail, () -> {
			ledgerOr501().releasePending(reservationId, reason, account.id());
			return true;
		});
		return Map.of("reservationId", reservationId, "released", true);
	}

}
