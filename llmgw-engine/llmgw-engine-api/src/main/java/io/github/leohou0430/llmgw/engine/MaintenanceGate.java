package io.github.leohou0430.llmgw.engine;

/** Engine-independent recovery state supplied by the application assembly. */
@FunctionalInterface
public interface MaintenanceGate {

	boolean isMaintenance();

	static boolean isDataPath(String path) {
		return path != null && (path.equals("/v1") || path.startsWith("/v1/") || path.equals("/v1beta")
				|| path.startsWith("/v1beta/") || path.equals("/mcp") || path.startsWith("/mcp/"));
	}

}
