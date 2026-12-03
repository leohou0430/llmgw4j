package io.github.leohou0430.llmgw.billing;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

/** 已知终态在首次账本写入前落盘的证据；失败诊断字段不参与证据指纹。 */
public record TerminalEvidence(String reservationId, String tenantId, String projectId, String model, String attemptId,
		String routeId, String sourceVersion, String upstreamRequestId, boolean submitted, String outcome,
		UsageEvidence usage, Long actualNano, String protocol, long units, Unit unit, Price frozen, String failureStage,
		String failureType, String failureMessage, long updatedAt) {

	public TerminalEvidence {
		if (outcome == null || usage == null || frozen == null) {
			throw new IllegalArgumentException("terminal outcome, usage and frozen price are required");
		}
	}

	public boolean calculationRequired() {
		return actualNano == null && protocol != null;
	}

	public String fingerprint() {
		String canonical = String.join("|", reservationId, tenantId, projectId, model, attemptId, value(routeId),
				value(sourceVersion), value(upstreamRequestId), Boolean.toString(submitted), outcome,
				Boolean.toString(usage.known()), Long.toString(usage.inputTokens()),
				Long.toString(usage.outputTokens()), value(actualNano), value(protocol), Long.toString(units),
				value(unit), Long.toString(frozen.version()), frozen.model(),
				Long.toString(frozen.inputNanoPerMillion()), Long.toString(frozen.outputNanoPerMillion()),
				Long.toString(frozen.frozenAt()), Long.toString(frozen.nanoPerImage()),
				Long.toString(frozen.nanoPerTask()), Long.toString(frozen.nanoPerSecond()));
		try {
			return HexFormat.of()
				.formatHex(MessageDigest.getInstance("SHA-256").digest(canonical.getBytes(StandardCharsets.UTF_8)));
		}
		catch (NoSuchAlgorithmException impossible) {
			throw new IllegalStateException(impossible);
		}
	}

	private static String value(Object value) {
		return value == null ? "<null>" : value.toString();
	}

}
