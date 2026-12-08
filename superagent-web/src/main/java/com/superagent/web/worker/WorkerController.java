package com.superagent.web.worker;

import com.superagent.api.ApiPaths;
import com.superagent.api.ApiResponse;
import com.superagent.api.worker.RegistrationTokenDto;
import com.superagent.api.worker.RegistrationTokenStatusDto;
import com.superagent.api.worker.WorkerDto;
import com.superagent.core.worker.Worker;
import com.superagent.worker.hub.WorkerRegistry;
import com.superagent.worker.hub.WorkerService;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/** The platform's Workers, for the platform operator's admins (the service checks). */
@RestController
public class WorkerController {

    private final WorkerService workers;
    private final WorkerRegistry registry;
    private final com.superagent.core.user.UserStore users;

    public WorkerController(WorkerService workers, WorkerRegistry registry, com.superagent.core.user.UserStore users) {
        this.workers = workers;
        this.registry = registry;
        this.users = users;
    }

    @GetMapping(ApiPaths.WORKERS)
    public ApiResponse<List<WorkerDto>> list() {
        List<String> online = registry.online();
        return ApiResponse.ok(workers.list().stream().map(w -> dto(w, online.contains(w.id()))).toList());
    }

    /** When the registration token in use was made (never the token itself). */
    @GetMapping(ApiPaths.WORKERS + "/registration-token")
    public ApiResponse<RegistrationTokenStatusDto> registrationToken() {
        return ApiResponse.ok(new RegistrationTokenStatusDto(workers.registrationTokenCreatedAt().orElse(null)));
    }

    /** A new registration token for Workers to register with; the one before stops working. */
    @PostMapping(ApiPaths.WORKERS + "/registration-token")
    public ApiResponse<RegistrationTokenDto> newRegistrationToken(Authentication auth) {
        return ApiResponse.ok(new RegistrationTokenDto(workers.newRegistrationToken(auth.getName())));
    }

    @PostMapping(ApiPaths.WORKERS + "/{id}/drain")
    public ApiResponse<Void> drain(@PathVariable String id) {
        workers.drain(id);
        return ApiResponse.ok(null);
    }

    @PostMapping(ApiPaths.WORKERS + "/{id}/resume")
    public ApiResponse<Void> resume(@PathVariable String id) {
        workers.resume(id);
        return ApiResponse.ok(null);
    }

    @PostMapping(ApiPaths.WORKERS + "/{id}/revoke")
    public ApiResponse<Void> revoke(@PathVariable String id) {
        workers.revoke(id);
        return ApiResponse.ok(null);
    }

    /** Whose computer a personal one is: the employee's name in its company. */
    private String owner(Worker w) {
        if (!w.personal() || w.companyId() == null || w.ownerId() == null) {
            return null;
        }
        return com.superagent.core.tenant.TenantContext.call(w.companyId(), () -> users.findById(w.ownerId())
                .map(u -> u.displayName() != null && !u.displayName().isBlank() ? u.displayName() : u.username())
                .orElse(w.ownerId()));
    }

    WorkerDto dto(Worker w, boolean online) {
        return new WorkerDto(w.id(), w.kind().name(), w.name(), w.state().name(), online, w.isolation(), w.capacity(),
                registry.running(w.id()), w.version(), w.info(), w.lastSeenAt(), w.createdAt(),
                registry.lastBeat(w.id()).filter(h -> h.memoryTotal() != null || h.cpu() != null || h.diskTotal() != null)
                        .map(h -> new WorkerDto.Load(h.cpu(), h.memoryFree(), h.memoryTotal(), h.diskFree(), h.diskTotal(), h.idle()))
                        .orElse(null), w.companyId(), owner(w));
    }
}
