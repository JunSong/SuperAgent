package com.superagent.api.companymcp;

import java.time.Instant;
import java.util.List;

/** The company built-in MCP administration API (docs/superagent-company-mcp.html). */
public final class CompanyMcpDtos {

    private CompanyMcpDtos() {
    }

    /**
     * A system as the admin page shows it; the credential is never returned, only whether one is set.
     * {@code connectedCount}: how many employees have connected their own token (personal auth methods).
     */
    public record System(String id, String name, String description, String category, String baseUrl,
                         String authMethod, boolean credentialSet, String configJson, boolean enabled,
                         int operationCount, int enabledOperationCount, String updatedBy, Instant updatedAt,
                         int connectedCount, SystemTestResult lastTest,
                         /** Resource type: http | grpc | mysql | postgresql | kafka | sql. */
                         String type) {
    }

    /** The result of "测试连接" (also the latest one shown on the systems list). */
    public record SystemTestResult(boolean ok, Integer httpStatus, String message, long durationMs, Instant testedAt) {
    }

    /** {@code path}: optional path under the system's address to probe instead of the address itself. */
    public record SystemTestRequest(String path) {
    }

    /** What a gRPC reflection fetch found: the services the server exposes and the descriptor size stored. */
    public record GrpcReflection(List<String> services, int descriptorLength) {
    }

    /**
     * A system as an employee sees it on the Connectors page: whether they need to connect their own token and
     * whether they have. Never the address, operations or rules; the credential itself is never returned.
     */
    public record Connection(String id, String name, String description, String category, String authMethod,
                             boolean needsAuthorization, boolean authorized, String account, boolean enabled,
                             Instant updatedAt, boolean oauthConfigured) {
    }

    /**
     * A blank credential keeps the stored one while the address and authentication method stay the same.
     * {@code type}: the resource type an administrator picked (http / grpc / mysql / postgresql / kafka); null keeps
     * the protocol the config states (older callers).
     */
    public record SystemInput(String name, String description, String category, String baseUrl, String authMethod,
                              String credential, String configJson, Boolean enabled, String type) {

        public SystemInput(String name, String description, String category, String baseUrl, String authMethod,
                           String credential, String configJson, Boolean enabled) {
            this(name, description, category, baseUrl, authMethod, credential, configJson, enabled, null);
        }
    }

    /** An operation (in the first version, a tool). */
    public record Operation(String id, String systemId, String systemName, String key, String name,
                            String description, String method, String path, String paramsSchema,
                            String responseConfig, String risk, boolean enabled, String createdBy,
                            String updatedBy, Instant createdAt, Instant updatedAt) {
    }

    public record OperationInput(String key, String name, String description, String method, String path,
                                 String paramsSchema, String responseConfig, String risk, Boolean enabled) {
    }

    /** One call of a tool. */
    public record Call(String id, String systemId, String operationId, String tool, String userId, String agentId,
                       String runKind, boolean allowed, String reason, String status, Integer httpStatus,
                       long durationMs, String paramsDigest, Instant createdAt, String confirmedBy) {
    }

    /** A page of the call log, newest first, with what paging needs. */
    public record CallPage(List<Call> items, long total, int page, int size) {
    }

    /** A write / destructive call waiting for its initiator to confirm it (§5.10). */
    public record Confirmation(String id, String systemId, String systemName, String operationId, String tool,
                               String operationName, String method, String path, String risk, String paramsDigest,
                               String requester, String agentId, String taskId, String status, Instant createdAt,
                               Instant expiresAt) {
    }

    /** What the model sees for one tool. */
    public record Tool(String name, String description, String inputSchemaJson, String risk, boolean enabled,
                       String systemId, String systemName) {
    }

    public record OperationList(List<Operation> operations) {
    }

    /** Where an OpenAPI / Swagger document comes from: pasted text, or an address the server fetches. */
    public record OpenApiRequest(String content, String url) {
    }

    /** One operation found in an OpenAPI document (or proposed by AI), with the tool name and risk for it. */
    public record OpenApiOperation(String key, String name, String description, String method, String path,
                                   String paramsSchema, String risk, boolean existing, String reason) {
    }

    public record OpenApiPreview(List<OpenApiOperation> operations, List<String> warnings) {
    }

    /** The operations the administrator chose to import; existing names are skipped unless {@code overwrite}. */
    public record OpenApiImport(List<OperationInput> operations, Boolean overwrite) {
    }

    public record OpenApiImportResult(int imported, int skipped) {
    }

    /** A test call of one tool with the arguments the administrator filled in; it takes the same path as a real call. */
    /** {@code confirm}: the administrator clicked "确认执行" for a write / destructive tool (required for them). */
    public record DebugRequest(java.util.Map<String, Object> arguments, Boolean confirm) {
    }

    public record DebugResult(boolean ok, Integer httpStatus, String body, String error, long durationMs) {
    }

    /** AI auto-configuration (docs/superagent-company-mcp.html §15): material or an instruction to propose tools. */
    public record AiToolsRequest(String content, String url, String instruction, List<OperationInput> current) {
    }

    public record AiToolsResult(List<OpenApiOperation> operations, List<String> warnings) {
    }

    /** What the last debug call gave, for AI diagnosis. */
    public record AiFixRequest(java.util.Map<String, Object> arguments, Integer httpStatus, String error,
                               String body) {
    }

    /** AI's proposed fix for one tool: the reason and the fields to use (what it didn't change stays the same). */
    public record AiFix(String reason, String method, String path, String paramsSchema, String responseConfig) {
    }

    public record AiArgs(java.util.Map<String, Object> arguments) {
    }

    /** A configuration document (systems and their tools) as YAML or JSON; credentials are never included. */
    public record ConfigDocument(String format, String content) {
    }

    public record ConfigContent(String content) {
    }

    /** What importing a configuration document would change: per system and tool, create / update / same. */
    public record ConfigPreview(int version, List<ConfigSystemDiff> systems, List<String> warnings) {
    }

    public record ConfigSystemDiff(String name, String action, List<ConfigOperationDiff> operations) {
    }

    public record ConfigOperationDiff(String key, String action) {
    }

    public record ConfigImportResult(int systemsCreated, int systemsUpdated, int operationsCreated,
                                     int operationsUpdated, List<String> warnings) {
    }
}
