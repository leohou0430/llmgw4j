package io.github.leohou0430.llmgw.recording;

import java.util.Objects;

/**
 * 打开一次调用的记录上下文。{@code requestId} 仅用于关联客户端请求；存储自行生成不可冒用的 callId。
 *
 * @param requestId 客户端请求关联标识
 * @param tenantId 租户（真实 scope）
 * @param projectId 项目
 * @param kind 协议种类（wire name）
 */
public record RecordingStart(String requestId, String tenantId, String projectId, String kind) {
	public RecordingStart {
		Objects.requireNonNull(requestId, "requestId");
		Objects.requireNonNull(tenantId, "tenantId");
		Objects.requireNonNull(projectId, "projectId");
		Objects.requireNonNull(kind, "kind");
	}
}
