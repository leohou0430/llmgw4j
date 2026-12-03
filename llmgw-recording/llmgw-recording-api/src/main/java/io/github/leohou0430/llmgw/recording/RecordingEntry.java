package io.github.leohou0430.llmgw.recording;

/** Persistent recording identity and owner, with body-free metadata for authorization. */
public record RecordingEntry(String callId, String requestId, String tenantId, String projectId, String kind,
		long eventLines, String outcome, long bytes) {
}
