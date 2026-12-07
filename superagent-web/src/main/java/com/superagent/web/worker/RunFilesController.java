package com.superagent.web.worker;

import com.superagent.api.ApiPaths;
import com.superagent.api.ApiResponse;
import com.superagent.core.tenant.TenantContext;
import com.superagent.files.FileMcpTools;
import com.superagent.files.FileService;
import com.superagent.files.FileUploads;
import com.superagent.core.file.FileUploadStore;
import com.superagent.runtime.mcp.McpGrants;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.core.io.Resource;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;

/**
 * A run's files, for the file MCP of the Worker it runs on (v0.4 §3): {@code file_pull} downloads one the run's user
 * can see, {@code file_push} uploads one it made. Authenticated by the run's own token, as the control plane's MCP is
 * (so the same rules as Files itself); {@code run} is the Worker's run, for its log.
 */
@RestController
public class RunFilesController {

    private final McpGrants grants;
    private final FileMcpTools files;
    private final FileUploads uploads;

    public RunFilesController(McpGrants grants, FileMcpTools files, FileUploads uploads) {
        this.grants = grants;
        this.files = files;
        this.uploads = uploads;
    }

    /** Where an upload in parts is: the next part starts at {@code received}. */
    public record UploadState(String id, long size, long received) {
        static UploadState of(FileUploadStore.Upload u) {
            return new UploadState(u.id(), u.size(), u.received());
        }
    }

    @GetMapping(ApiPaths.RUN_FILES + "/{fileId}")
    public ResponseEntity<Resource> pull(@PathVariable String run, @PathVariable String fileId,
                                         @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String auth) {
        McpGrants.Grant grant = grant(auth);
        if (grant == null) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).build();
        }
        FileService.Content c = TenantContext.call(grants.companyOf(grant), () -> files.pull(grant, fileId));
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION,
                        ContentDisposition.attachment().filename(c.name(), StandardCharsets.UTF_8).build().toString())
                .contentType(MediaType.APPLICATION_OCTET_STREAM)
                .body(c.resource());
    }

    @PostMapping(ApiPaths.RUN_FILES)
    public ResponseEntity<ApiResponse<String>> push(@PathVariable String run, @RequestParam String name,
                                                    @RequestParam(value = "replace_id", required = false) String replaceId,
                                                    @RequestParam(required = false) String tags,
                                                    @RequestParam(required = false) String folder,
                                                    @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String auth,
                                                    HttpServletRequest request) throws IOException {
        McpGrants.Grant grant = grant(auth);
        if (grant == null) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).build();
        }
        List<String> tagList = tags(tags);
        var body = request.getInputStream();
        String said = TenantContext.call(grants.companyOf(grant),
                () -> files.push(grant, name, body, replaceId, tagList, folder));
        return ResponseEntity.ok(ApiResponse.ok(said));
    }

    @PostMapping(ApiPaths.RUN_UPLOADS)
    public ResponseEntity<ApiResponse<UploadState>> startUpload(@PathVariable String run, @RequestParam long size,
                                                                @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String auth) {
        return inRun(auth, grant -> UploadState.of(uploads.start(grant, size)));
    }

    @GetMapping(ApiPaths.RUN_UPLOADS + "/{upload}")
    public ResponseEntity<ApiResponse<UploadState>> upload(@PathVariable String run, @PathVariable String upload,
                                                           @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String auth) {
        return inRun(auth, grant -> UploadState.of(uploads.status(grant, upload)));
    }

    @PutMapping(ApiPaths.RUN_UPLOADS + "/{upload}")
    public ResponseEntity<ApiResponse<UploadState>> part(@PathVariable String run, @PathVariable String upload,
                                                         @RequestParam long offset,
                                                         @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String auth,
                                                         HttpServletRequest request) throws IOException {
        var body = request.getInputStream();
        return inRun(auth, grant -> UploadState.of(uploads.append(grant, upload, offset, body)));
    }

    @PostMapping(ApiPaths.RUN_UPLOADS + "/{upload}/finish")
    public ResponseEntity<ApiResponse<String>> finishUpload(@PathVariable String run, @PathVariable String upload,
                                                            @RequestParam String name,
                                                            @RequestParam(value = "replace_id", required = false) String replaceId,
                                                            @RequestParam(required = false) String tags,
                                                            @RequestParam(required = false) String folder,
                                                            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String auth) {
        return inRun(auth, grant -> uploads.finish(grant, upload, name, replaceId, tags(tags), folder));
    }

    /** {@code work} as the run's user in the run's company; without the run's token, 401. */
    private <T> ResponseEntity<ApiResponse<T>> inRun(String auth, java.util.function.Function<McpGrants.Grant, T> work) {
        McpGrants.Grant grant = grant(auth);
        if (grant == null) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).build();
        }
        return ResponseEntity.ok(ApiResponse.ok(TenantContext.call(grants.companyOf(grant), () -> work.apply(grant))));
    }

    private static List<String> tags(String tags) {
        return tags == null ? null : Arrays.asList(tags.split("[,，、;；\n]"));
    }

    private McpGrants.Grant grant(String auth) {
        String token = auth != null && auth.startsWith("Bearer ") ? auth.substring(7).strip() : null;
        return grants.find(token).orElse(null);
    }
}
