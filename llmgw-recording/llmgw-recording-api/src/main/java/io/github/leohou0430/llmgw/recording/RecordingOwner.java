package io.github.leohou0430.llmgw.recording;

/** Body-free recording identity used to authorize access before any content is read. */
public record RecordingOwner(String callId, String requestId, String tenantId, String projectId, String kind) {
}
