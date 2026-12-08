package com.superagent.web.worker;

import com.superagent.api.ApiPaths;
import com.superagent.api.ApiResponse;
import com.superagent.api.settings.PersonalWorkerSettingsDto;
import com.superagent.api.worker.BindingCodeDto;
import com.superagent.api.worker.MyComputersDto;
import com.superagent.worker.hub.PersonalWorkerSettings;
import com.superagent.worker.hub.WorkerRegistry;
import com.superagent.worker.hub.WorkerService;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * v0.4 §7: an employee's own computers as personal Workers (their "My computer" page), and the company's switch for
 * them (admins, under settings).
 */
@RestController
public class MyComputersController {

    private final WorkerService workers;
    private final WorkerRegistry registry;
    private final PersonalWorkerSettings personal;
    private final WorkerController shown;
    private final com.superagent.worker.hub.WorkerProgram program;
    private final com.superagent.platform.provider.ProviderService providers;
    private final com.superagent.platform.settings.SettingsService settings;

    public MyComputersController(WorkerService workers, WorkerRegistry registry, PersonalWorkerSettings personal,
                                 WorkerController shown, com.superagent.worker.hub.WorkerProgram program,
                                 com.superagent.platform.provider.ProviderService providers,
                                 com.superagent.platform.settings.SettingsService settings) {
        this.workers = workers;
        this.registry = registry;
        this.personal = personal;
        this.shown = shown;
        this.program = program;
        this.providers = providers;
        this.settings = settings;
    }

    @GetMapping(ApiPaths.MY_COMPUTERS)
    public ApiResponse<MyComputersDto> mine(Authentication auth) {
        List<String> online = registry.online();
        List<com.superagent.core.worker.Worker> mine = workers.mine(auth.getName()).stream()
                .filter(w -> w.state() != com.superagent.core.worker.Worker.State.REVOKED).toList();
        java.util.Map<String, com.superagent.api.worker.ComputerOptionsDto> options = new java.util.LinkedHashMap<>();
        mine.forEach(w -> {
            WorkerService.PersonalOptions o = workers.options(w.id());
            options.put(w.id(), new com.superagent.api.worker.ComputerOptionsDto(o.idleOnly(), o.maxRuns(), o.reviewModel(),
                    com.superagent.worker.hub.WorkspacePlacement.modelsOn(w)));
        });
        return ApiResponse.ok(new MyComputersDto(personal.allowed(), mine.stream().map(w -> shown.dto(w, online.contains(w.id()))).toList(),
                own(auth.getName()), personal.offlineWaitMinutes(), options, program.file().isPresent(), settings.publicUrl(),
                wanted()));
    }

    /** The CLIs the company's models run on (each once: a vendor reached through another's CLI is that CLI), then git. */
    private List<MyComputersDto.Cli> wanted() {
        java.util.Map<String, MyComputersDto.Cli> out = new java.util.LinkedHashMap<>();
        providers.list().stream()
                .map(p -> com.superagent.core.provider.ProviderCatalog.find(p.key())).flatMap(java.util.Optional::stream)
                .filter(e -> e.cli() != null)
                .forEach(e -> out.putIfAbsent(e.cli(), new MyComputersDto.Cli(e.cli(), e.name(), e.installCommand())));
        out.putIfAbsent("git", new MyComputersDto.Cli("git", "Git", null)); // coding tasks; the system's own installer
        return List.copyOf(out.values());
    }

    /**
     * The Worker program, for the employee's own computer (v0.4 §7): the one this server runs, so the same version.
     * Only while the company lets employees connect their computers.
     */
    @GetMapping(ApiPaths.MY_COMPUTERS + "/worker.jar")
    public org.springframework.http.ResponseEntity<org.springframework.core.io.Resource> download() {
        if (!personal.allowed()) {
            throw new com.superagent.core.error.ForbiddenException("你的公司还没开放接入个人电脑");
        }
        java.nio.file.Path file = program.file().orElseThrow(() -> new com.superagent.core.error.NotFoundException(
                "这台服务器上没有 Worker 程序（不是按发布包部署的）：请管理员按 README 用发布包部署"));
        return org.springframework.http.ResponseEntity.ok()
                .header(org.springframework.http.HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"superagent-worker.jar\"")
                .contentType(org.springframework.http.MediaType.APPLICATION_OCTET_STREAM)
                .body(new org.springframework.core.io.FileSystemResource(file));
    }

    /** Its owner's choices for one of their computers: only while idle, at most how many at once. */
    @PutMapping(ApiPaths.MY_COMPUTERS + "/{id}/options")
    public ApiResponse<com.superagent.api.worker.ComputerOptionsDto> options(@PathVariable String id,
            @RequestBody com.superagent.api.worker.ComputerOptionsDto request, Authentication auth) {
        WorkerService.PersonalOptions o = workers.setMyOptions(auth.getName(), id,
                new WorkerService.PersonalOptions(request.idleOnly(), request.maxRuns(), request.reviewModel()));
        return ApiResponse.ok(new com.superagent.api.worker.ComputerOptionsDto(o.idleOnly(), o.maxRuns(), o.reviewModel(), List.of()));
    }

    /** How long the employee's tasks wait for their computer before running in the cloud. */
    @PutMapping(ApiPaths.MY_COMPUTERS + "/offline-wait")
    public ApiResponse<MyComputersDto> offlineWait(@RequestBody com.superagent.api.worker.OfflineWaitDto request, Authentication auth) {
        personal.setOwnOfflineWait(auth.getName(), request.minutes());
        return mine(auth);
    }

    private Integer own(String user) {
        java.util.OptionalInt own = personal.ownOfflineWait(user);
        return own.isPresent() ? own.getAsInt() : null;
    }

    /** A binding code for one more of the employee's computers. */
    @PostMapping(ApiPaths.MY_COMPUTERS + "/binding-code")
    public ApiResponse<BindingCodeDto> bindingCode(Authentication auth) {
        WorkerService.BindingCode c = workers.newBindingCode(auth.getName());
        return ApiResponse.ok(new BindingCodeDto(c.code(), c.expiresAt()));
    }

    @DeleteMapping(ApiPaths.MY_COMPUTERS + "/{id}")
    public ApiResponse<Void> remove(@PathVariable String id, Authentication auth) {
        workers.removeMine(auth.getName(), id);
        return ApiResponse.ok(null);
    }

    @GetMapping(ApiPaths.SETTINGS + "/personal-workers")
    public ApiResponse<PersonalWorkerSettingsDto> settings() {
        return ApiResponse.ok(new PersonalWorkerSettingsDto(personal.allowed(), personal.offlineWaitMinutes(),
                personal.defaultRunOn(), personal.companyPays()));
    }

    @PutMapping(ApiPaths.SETTINGS + "/personal-workers")
    public ApiResponse<PersonalWorkerSettingsDto> update(@RequestBody PersonalWorkerSettingsDto request) {
        personal.setAllowed(request.allowed());
        if (request.offlineWaitMinutes() != null) {
            personal.setOfflineWaitMinutes(request.offlineWaitMinutes());
        }
        if (request.defaultRunOn() != null) {
            personal.setDefaultRunOn(request.defaultRunOn());
        }
        if (request.companyPays() != null) {
            personal.setCompanyPays(request.companyPays());
        }
        return settings();
    }
}
