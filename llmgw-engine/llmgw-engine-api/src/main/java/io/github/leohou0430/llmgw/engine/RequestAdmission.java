package io.github.leohou0430.llmgw.engine;

import java.util.function.Supplier;

import io.github.leohou0430.llmgw.billing.BillingInput;
import io.github.leohou0430.llmgw.billing.BillingLedger;
import io.github.leohou0430.llmgw.billing.BillingMeter;
import io.github.leohou0430.llmgw.billing.MissingPriceException;
import io.github.leohou0430.llmgw.billing.PriceBook;
import io.github.leohou0430.llmgw.billing.StrictBoundRequiredException;
import io.github.leohou0430.llmgw.core.governance.GatewayDecision;
import io.github.leohou0430.llmgw.core.protocol.ParsedRequest;
import io.github.leohou0430.llmgw.core.protocol.ProtocolKind;
import io.github.leohou0430.llmgw.idempotency.IdempotencyStore;

/** Both HTTP engines must check ownership before claiming a key or reserving funds. */
public record RequestAdmission(IdempotencyGate gate, BillableCall call, GatewayDecision rejection) {
	public static RequestAdmission enter(boolean ownsFiles, GatewayDecision decision, ProtocolKind kind, String body,
			String key, String requestId, IdempotencyStore store, BillingLedger ledger, PriceBook prices,
			BillingMeter meter, boolean strict) {
		if (!ownsFiles) {
			return reject(null, 404, "referenced file not found on this route");
		}
		return admit(decision, kind, body, key, requestId, store, ledger, prices, meter, strict, false,
				() -> billingInput(kind, decision.parsed(), body));
	}

	/** Multipart fingerprints use the digest, but billing uses verified file bytes. */
	public static RequestAdmission transcription(GatewayDecision decision, String digest, long fileBytes,
			boolean conversionRequested, String key, String requestId, IdempotencyStore store, BillingLedger ledger,
			PriceBook prices, BillingMeter meter, boolean strict) {
		return admit(decision, ProtocolKind.TRANSCRIPTIONS, digest, key, requestId, store, ledger, prices, meter,
				strict, conversionRequested, () -> new BillingInput(ProtocolKind.TRANSCRIPTIONS.wireName(),
						Math.max(1, decision.parsed().estimatedTokens()), 0, 0, fileBytes));
	}

	private static RequestAdmission admit(GatewayDecision decision, ProtocolKind kind, String body, String key,
			String requestId, IdempotencyStore store, BillingLedger ledger, PriceBook prices, BillingMeter meter,
			boolean strict, boolean conversionRequested, Supplier<BillingInput> input) {
		String project = decision.projectId().isBlank() ? decision.keyId() : decision.projectId();
		IdempotencyGate gate = null;
		try {
			if (store != null && key != null && !key.isBlank()) {
				gate = IdempotencyGate.enter(store, project, key,
						IdempotencyGate.digest(kind.wireName(), decision.model(), kind.upstreamPath(), body),
						requestId);
				if (gate.isDuplicate()) {
					return reject(null, 409, gate.conflict());
				}
			}
			if (conversionRequested) {
				return reject(gate, 400, "multipart protocol conversion is unavailable");
			}
			var call = BillableCall.open(ledger, prices, meter, input.get(),
					decision.tenantId().isBlank() ? decision.keyId() : decision.tenantId(), project, decision.model(),
					strict, gate);
			return call == null ? reject(gate, 402, "billing-insufficient-funds")
					: new RequestAdmission(gate, call, null);
		}
		catch (MissingPriceException missing) {
			return reject(gate, 402, missing.getMessage());
		}
		catch (StrictBoundRequiredException missing) {
			return reject(gate, 400, (kind == ProtocolKind.TRANSCRIPTIONS ? "strict_budget_requires_duration_bound: "
					: "strict_budget_requires_output_bound: ") + missing.getMessage());
		}
		catch (ArithmeticException overflow) {
			return reject(gate, 400, "billing_amount_out_of_range: " + overflow.getMessage());
		}
		catch (RuntimeException failure) {
			// Storage commit status may be unknown. Never remove the claim or dispatch.
			return unavailable();
		}
	}

	private static RequestAdmission reject(IdempotencyGate gate, int status, String reason) {
		if (gate != null) {
			try {
				gate.abort();
			}
			catch (RuntimeException uncertainAbort) {
				// A rejection handler can itself lose the store acknowledgement.
				return unavailable();
			}
		}
		return new RequestAdmission(null, null, GatewayDecision.deny(status, reason));
	}

	private static RequestAdmission unavailable() {
		return new RequestAdmission(null, null, GatewayDecision.deny(503, "admission storage unavailable"));
	}

	private static BillingInput billingInput(ProtocolKind kind, ParsedRequest parsed, String rawJson) {
		java.util.OptionalLong bound = EngineRoutes.outputBoundTokens(parsed);
		if (isTokenKind(kind) && bound.isPresent()) {
			return BillingInput.tokenCallBounded(kind.wireName(), Math.max(1, parsed.estimatedTokens()),
					bound.getAsLong());
		}
		boolean audio = kind == ProtocolKind.SPEECH || kind == ProtocolKind.TRANSCRIPTIONS;
		return new BillingInput(kind.wireName(), Math.max(1, parsed.estimatedTokens()), 1024,
				audio ? parsed.units() : Math.max(1, parsed.units()),
				kind == ProtocolKind.SPEECH ? 0 : rawJson.length());
	}

	/** Metered-by-token protocols subject to the strict output bound. */
	private static boolean isTokenKind(ProtocolKind kind) {
		return kind == ProtocolKind.CHAT || kind == ProtocolKind.RESPONSES || kind == ProtocolKind.MESSAGES
				|| kind == ProtocolKind.EMBEDDINGS || kind == ProtocolKind.RERANK || kind == ProtocolKind.GEMINI;
	}

}
