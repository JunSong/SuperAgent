package com.superagent.web.companymcp;

import com.superagent.api.ApiPaths;
import com.superagent.api.ApiResponse;
import com.superagent.api.companymcp.CompanyMcpDtos;
import com.superagent.companymcp.CompanyMcpAdminService;
import com.superagent.companymcp.CompanyMcpAiService;
import com.superagent.companymcp.CompanyMcpInvoker;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.superagent.core.companymcp.CompanyMcpCall;
import com.superagent.core.companymcp.CompanyMcpOperation;
import com.superagent.core.companymcp.CompanyMcpSystem;
import com.superagent.web.permission.PermissionController;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * Company built-in MCP administration (docs/superagent-company-mcp.html §14): the systems, their operations (tools)
 * and the call log. Admin-only; every handler checks the role again.
 */
@RestController
public class CompanyMcpController {

    private static final ObjectMapper JSON = new ObjectMapper();

    private final CompanyMcpAdminService admin;
    private final CompanyMcpInvoker invoker;
    private final CompanyMcpAiService ai;

    public CompanyMcpController(CompanyMcpAdminService admin, CompanyMcpInvoker invoker, CompanyMcpAiService ai) {
        this.admin = admin;
        this.invoker = invoker;
        this.ai = ai;
    }

    @GetMapping(ApiPaths.ADMIN_COMPANY_MCP + "/systems")
    public ApiResponse<List<CompanyMcpDtos.System>> systems(Authentication auth) {
        PermissionController.requireAdmin(auth);
        Map<String, List<CompanyMcpOperation>> bySystem = admin.operations(null).stream()
                .collect(Collectors.groupingBy(CompanyMcpOperation::systemId));
        Map<String, CompanyMcpDtos.SystemTestResult> tests = admin.lastTests();
        return ApiResponse.ok(admin.systems().stream()
                .map(s -> system(s, bySystem.getOrDefault(s.id(), List.of()), admin.connectedCount(s.id()),
                        tests.get(s.id()))).toList());
    }

    @PostMapping(ApiPaths.ADMIN_COMPANY_MCP + "/systems")
    public ApiResponse<CompanyMcpDtos.System> createSystem(@RequestBody CompanyMcpDtos.SystemInput body,
                                                           Authentication auth) {
        PermissionController.requireAdmin(auth);
        CompanyMcpSystem saved = admin.saveSystem(null, body, auth.getName());
        return ApiResponse.ok(system(saved, admin.operations(saved.id()), admin.connectedCount(saved.id()), null));
    }

    @PutMapping(ApiPaths.ADMIN_COMPANY_MCP + "/systems/{id}")
    public ApiResponse<CompanyMcpDtos.System> updateSystem(@PathVariable String id,
                                                           @RequestBody CompanyMcpDtos.SystemInput body,
                                                           Authentication auth) {
        PermissionController.requireAdmin(auth);
        CompanyMcpSystem saved = admin.saveSystem(id, body, auth.getName());
        return ApiResponse.ok(system(saved, admin.operations(saved.id()), admin.connectedCount(saved.id()),
                admin.lastTests().get(saved.id())));
    }

    @DeleteMapping(ApiPaths.ADMIN_COMPANY_MCP + "/systems/{id}")
    public ApiResponse<Void> deleteSystem(@PathVariable String id, Authentication auth) {
        PermissionController.requireAdmin(auth);
        admin.deleteSystem(id, auth.getName());
        return ApiResponse.empty();
    }

    /** Every operation (tool) of the company, optionally of one system. */
    @GetMapping(ApiPaths.ADMIN_COMPANY_MCP + "/operations")
    public ApiResponse<List<CompanyMcpDtos.Operation>> allOperations(@RequestParam(required = false) String systemId,
                                                                      Authentication auth) {
        PermissionController.requireAdmin(auth);
        Map<String, String> names = admin.systems().stream()
                .collect(Collectors.toMap(CompanyMcpSystem::id, CompanyMcpSystem::name, (a, b) -> a));
        return ApiResponse.ok(admin.operations(systemId).stream()
                .map(o -> operation(o, names.get(o.systemId()))).toList());
    }

    @GetMapping(ApiPaths.ADMIN_COMPANY_MCP + "/systems/{id}/operations")
    public ApiResponse<List<CompanyMcpDtos.Operation>> operations(@PathVariable String id, Authentication auth) {
        PermissionController.requireAdmin(auth);
        CompanyMcpSystem system = admin.systems().stream().filter(s -> s.id().equals(id)).findFirst().orElse(null);
        String systemName = system == null ? null : system.name();
        return ApiResponse.ok(admin.operations(id).stream().map(o -> operation(o, systemName)).toList());
    }

    @PostMapping(ApiPaths.ADMIN_COMPANY_MCP + "/systems/{id}/operations")
    public ApiResponse<CompanyMcpDtos.Operation> createOperation(@PathVariable String id,
                                                                @RequestBody CompanyMcpDtos.OperationInput body,
                                                                Authentication auth) {
        PermissionController.requireAdmin(auth);
        CompanyMcpOperation saved = admin.saveOperation(null, id, body, auth.getName());
        return ApiResponse.ok(operation(saved, systemName(saved.systemId())));
    }

    @PutMapping(ApiPaths.ADMIN_COMPANY_MCP + "/operations/{id}")
    public ApiResponse<CompanyMcpDtos.Operation> updateOperation(@PathVariable String id,
                                                                @RequestBody CompanyMcpDtos.OperationInput body,
                                                                Authentication auth) {
        PermissionController.requireAdmin(auth);
        CompanyMcpOperation saved = admin.saveOperation(id, null, body, auth.getName());
        return ApiResponse.ok(operation(saved, systemName(saved.systemId())));
    }

    @DeleteMapping(ApiPaths.ADMIN_COMPANY_MCP + "/operations/{id}")
    public ApiResponse<Void> deleteOperation(@PathVariable String id, Authentication auth) {
        PermissionController.requireAdmin(auth);
        admin.deleteOperation(id, auth.getName());
        return ApiResponse.empty();
    }

    /** Every operation of the company as the model sees it, with its risk and whether it is enabled. */
    @GetMapping(ApiPaths.ADMIN_COMPANY_MCP + "/tools")
    public ApiResponse<List<CompanyMcpDtos.Tool>> tools(@RequestParam(required = false) String systemId,
                                                        Authentication auth) {
        PermissionController.requireAdmin(auth);
        Map<String, String> names = admin.systems().stream()
                .collect(Collectors.toMap(CompanyMcpSystem::id, CompanyMcpSystem::name, (a, b) -> a));
        return ApiResponse.ok(admin.operations(systemId).stream().map(o -> new CompanyMcpDtos.Tool(o.key(),
                o.description() == null || o.description().isBlank() ? o.name() : o.description(),
                CompanyMcpInvoker.toolDef(o).path("inputSchema").toString(), o.risk(), o.enabled(), o.systemId(),
                names.get(o.systemId()))).toList());
    }

    /** Reads an OpenAPI / Swagger document for a system and lists the operations it could import. */
    @PostMapping(ApiPaths.ADMIN_COMPANY_MCP + "/systems/{id}/openapi/preview")
    public ApiResponse<CompanyMcpDtos.OpenApiPreview> previewOpenApi(@PathVariable String id,
                                                                     @RequestBody CompanyMcpDtos.OpenApiRequest body,
                                                                     Authentication auth) {
        PermissionController.requireAdmin(auth);
        return ApiResponse.ok(admin.previewOpenApi(id, body == null ? null : body.content(),
                body == null ? null : body.url()));
    }

    /** Adds the chosen operations as tools of the system (new names only; drafts unless enabled in the input). */
    @PostMapping(ApiPaths.ADMIN_COMPANY_MCP + "/systems/{id}/openapi/import")
    public ApiResponse<CompanyMcpDtos.OpenApiImportResult> importOpenApi(@PathVariable String id,
                                                                         @RequestBody CompanyMcpDtos.OpenApiImport body,
                                                                         Authentication auth) {
        PermissionController.requireAdmin(auth);
        return ApiResponse.ok(admin.importOpenApi(id, body == null ? List.of() : body.operations(),
                body != null && Boolean.TRUE.equals(body.overwrite()), auth.getName()));
    }

    /** Every system and its tools as YAML or JSON; credentials are never included. */
    @GetMapping(ApiPaths.ADMIN_COMPANY_MCP + "/config/export")
    public ApiResponse<CompanyMcpDtos.ConfigDocument> exportConfig(@RequestParam(required = false) String format,
                                                                   Authentication auth) {
        PermissionController.requireAdmin(auth);
        return ApiResponse.ok(admin.exportConfig(format));
    }

    /** What importing this configuration document would change; nothing is saved. */
    @PostMapping(ApiPaths.ADMIN_COMPANY_MCP + "/config/preview")
    public ApiResponse<CompanyMcpDtos.ConfigPreview> previewConfig(@RequestBody CompanyMcpDtos.ConfigContent body,
                                                                   Authentication auth) {
        PermissionController.requireAdmin(auth);
        return ApiResponse.ok(admin.previewConfig(body == null ? null : body.content()));
    }

    /** Applies a configuration document: creates what is missing, updates what differs. */
    @PostMapping(ApiPaths.ADMIN_COMPANY_MCP + "/config/import")
    public ApiResponse<CompanyMcpDtos.ConfigImportResult> importConfig(@RequestBody CompanyMcpDtos.ConfigContent body,
                                                                       Authentication auth) {
        PermissionController.requireAdmin(auth);
        return ApiResponse.ok(admin.importConfig(body == null ? null : body.content(), auth.getName()));
    }

    /** Reads one curl example into a candidate operation for the system. */
    @PostMapping(ApiPaths.ADMIN_COMPANY_MCP + "/systems/{id}/curl/preview")
    public ApiResponse<CompanyMcpDtos.OpenApiPreview> previewCurl(@PathVariable String id,
                                                                  @RequestBody CompanyMcpDtos.OpenApiRequest body,
                                                                  Authentication auth) {
        PermissionController.requireAdmin(auth);
        return ApiResponse.ok(admin.previewCurl(id, body == null ? null : body.content()));
    }

    /** AI drafts of tools for a system from pasted / linked material, or an instruction to adjust current drafts. */
    @PostMapping(ApiPaths.ADMIN_COMPANY_MCP + "/systems/{id}/ai/tools")
    public ApiResponse<CompanyMcpDtos.AiToolsResult> aiTools(@PathVariable String id,
                                                              @RequestBody CompanyMcpDtos.AiToolsRequest body,
                                                              Authentication auth) {
        PermissionController.requireAdmin(auth);
        return ApiResponse.ok(ai.proposeTools(id, body == null ? null : body.content(),
                body == null ? null : body.url(), body == null ? null : body.instruction(),
                body == null ? null : body.current(), auth.getName()));
    }

    /** AI's proposed fix for one tool after a test call went wrong (nothing is saved; the admin applies it). */
    @PostMapping(ApiPaths.ADMIN_COMPANY_MCP + "/operations/{id}/ai/fix")
    public ApiResponse<CompanyMcpDtos.AiFix> aiFix(@PathVariable String id,
                                                    @RequestBody(required = false) CompanyMcpDtos.AiFixRequest body,
                                                    Authentication auth) {
        PermissionController.requireAdmin(auth);
        var args = body == null || body.arguments() == null ? JSON.createObjectNode()
                : JSON.valueToTree(body.arguments());
        return ApiResponse.ok(ai.diagnose(id, args, body == null ? null : body.httpStatus(),
                body == null ? null : body.error(), body == null ? null : body.body(), auth.getName()));
    }

    /** AI-generated sample arguments for a tool's test call. */
    @PostMapping(ApiPaths.ADMIN_COMPANY_MCP + "/operations/{id}/ai/sample-args")
    public ApiResponse<CompanyMcpDtos.AiArgs> aiSampleArgs(@PathVariable String id, Authentication auth) {
        PermissionController.requireAdmin(auth);
        return ApiResponse.ok(ai.sampleArgs(id, auth.getName()));
    }

    /** "测试连接": one request with no side effect to the system's address, through the same checks as a real call. */
    @PostMapping(ApiPaths.ADMIN_COMPANY_MCP + "/systems/{id}/test")
    public ApiResponse<CompanyMcpDtos.SystemTestResult> testSystem(@PathVariable String id,
                                                                   @RequestBody(required = false) CompanyMcpDtos.SystemTestRequest body,
                                                                   Authentication auth) {
        PermissionController.requireAdmin(auth);
        return ApiResponse.ok(invoker.testConnection(id, body == null ? null : body.path(), auth.getName()));
    }

    /** Fetches a gRPC system's descriptors from its reflection service and stores them for its operations. */
    @PostMapping(ApiPaths.ADMIN_COMPANY_MCP + "/systems/{id}/grpc/reflect")
    public ApiResponse<CompanyMcpDtos.GrpcReflection> grpcReflect(@PathVariable String id,
                                                                  @RequestBody(required = false)
                                                                  Map<String, String> body,
                                                                  Authentication auth) {
        PermissionController.requireAdmin(auth);
        return ApiResponse.ok(admin.reflectGrpc(id, body == null ? null : body.get("service"), auth.getName()));
    }

    /** A test call of one tool with the arguments filled in on the debug panel; the same path as a real call. */
    @PostMapping(ApiPaths.ADMIN_COMPANY_MCP + "/operations/{id}/debug")
    public ApiResponse<CompanyMcpDtos.DebugResult> debug(@PathVariable String id,
                                                         @RequestBody(required = false) CompanyMcpDtos.DebugRequest body,
                                                         Authentication auth) {
        PermissionController.requireAdmin(auth);
        var args = body == null || body.arguments() == null ? JSON.createObjectNode() : JSON.valueToTree(body.arguments());
        boolean confirm = body != null && Boolean.TRUE.equals(body.confirm());
        return ApiResponse.ok(invoker.debug(id, args, auth.getName(), confirm));
    }

    /** One page of the call log, newest first; any filter and the time window are optional. */
    @GetMapping(ApiPaths.ADMIN_COMPANY_MCP + "/calls")
    public ApiResponse<CompanyMcpDtos.CallPage> calls(@RequestParam(required = false) String systemId,
                                                      @RequestParam(required = false) String tool,
                                                      @RequestParam(required = false) String userId,
                                                      @RequestParam(required = false) String status,
                                                      @RequestParam(required = false) String from,
                                                      @RequestParam(required = false) String to,
                                                      @RequestParam(defaultValue = "1") int page,
                                                      @RequestParam(defaultValue = "50") int size,
                                                      Authentication auth) {
        PermissionController.requireAdmin(auth);
        var result = admin.queryCalls(new com.superagent.core.companymcp.CompanyMcpCallQuery(
                blank(systemId), blank(tool), blank(userId), blank(status), instant(from), instant(to), page, size));
        return ApiResponse.ok(new CompanyMcpDtos.CallPage(result.items().stream()
                .map(CompanyMcpController::call).toList(), result.total(), result.page(), result.size()));
    }

    private static String blank(String v) {
        return v == null || v.isBlank() ? null : v.strip();
    }

    private static java.time.Instant instant(String iso) {
        if (iso == null || iso.isBlank()) {
            return null;
        }
        try {
            return java.time.Instant.parse(iso.strip());
        } catch (RuntimeException e) {
            throw new org.springframework.web.server.ResponseStatusException(
                    org.springframework.http.HttpStatus.BAD_REQUEST, "Time must be an ISO instant");
        }
    }

    private String systemName(String systemId) {
        return admin.systems().stream().filter(s -> s.id().equals(systemId)).map(CompanyMcpSystem::name)
                .findFirst().orElse(null);
    }

    private static CompanyMcpDtos.System system(CompanyMcpSystem s, List<CompanyMcpOperation> ops, int connected,
                                                CompanyMcpDtos.SystemTestResult lastTest) {
        return new CompanyMcpDtos.System(s.id(), s.name(), s.description(), s.category(), s.baseUrl(),
                s.authMethod(), s.credentialCipher() != null && !s.credentialCipher().isBlank(),
                CompanyMcpAdminService.visibleConfig(s), s.enabled(), ops.size(),
                (int) ops.stream().filter(CompanyMcpOperation::enabled).count(),
                s.updatedBy(), s.updatedAt(), connected, lastTest,
                com.superagent.companymcp.CompanyMcpProtocols.typeOf(s));
    }

    private static CompanyMcpDtos.Operation operation(CompanyMcpOperation o, String systemName) {
        return new CompanyMcpDtos.Operation(o.id(), o.systemId(), systemName, o.key(), o.name(), o.description(),
                o.method(), o.path(), o.paramsSchema(), o.responseConfig(), o.risk(), o.enabled(), o.createdBy(),
                o.updatedBy(), o.createdAt(), o.updatedAt());
    }

    private static CompanyMcpDtos.Call call(CompanyMcpCall c) {
        return new CompanyMcpDtos.Call(c.id(), c.systemId(), c.operationId(), c.tool(), c.userId(), c.agentId(),
                c.runKind(), c.allowed(), c.reason(), c.status(), c.httpStatus(), c.durationMs(), c.paramsDigest(),
                c.createdAt(), c.confirmedBy());
    }
}
